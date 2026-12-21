package io.gluonify.plasma.provenance;

import io.gluonify.plasma.access.AppRoles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Provenance token: {@code base64url(canonical bytes of the statement) "." base64url(64-byte Ed25519 signature)}, without padding. A single string, carried
 * as is by {@code AppSpec.provenance} (Raft state, version history, rollback), {@code DeployRequest.provenance}, the stack configuration or a
 * {@code .sig} file. Signing and verification by the JDK ({@code Ed25519}), without dependencies.
 *
 * @author David CABILLIC
 */
public final class Provenance {
    private static final String UNREADABLE_TOKEN = "provenance: unreadable token";
    private static final String ED25519 = "Ed25519";
    private static final String UNREADABLE_PRIVATE_KEY = "provenance: unreadable Ed25519 private key";
    private Provenance() {}

    /** Maximum length of a token (statement of at most 2048 bytes, signature of 64). */
    public static final int MAX_TOKEN = 2840;
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{8,2800}\\.[A-Za-z0-9_-]{86}");
    private static final Pattern ARTIFACT_SHA = Pattern.compile("#sha256=([0-9a-fA-F]{64})$");
    private static final Pattern IMAGE_DIGEST = Pattern.compile("@(sha256:[0-9a-f]{64})$");

    /** Decoded token: statement (read only after verification, see {@link #verify}), signed bytes and signature. */
    public record Signed(ProvenanceStatement statement, byte[] statementBytes, byte[] signature) {
        @Override
        public boolean equals(final Object other) {
            return other instanceof Signed s && Objects.equals(statement, s.statement) && Arrays.equals(statementBytes, s.statementBytes)
                    && Arrays.equals(signature, s.signature);
        }

        @Override
        public int hashCode() {
            return Objects.hash(statement, Arrays.hashCode(statementBytes), Arrays.hashCode(signature));
        }

        @Override
        public String toString() {
            return "Signed[statement=" + statement + ", statementBytes=" + Arrays.toString(statementBytes) + ", signature=" + Arrays.toString(signature) + "]";
        }
    }

    /** Valid shape of a token (without verifying the signature): this is what {@code AppSpec} checks. */
    public static boolean wellFormed(final String token) {
        return token != null && token.length() <= MAX_TOKEN && TOKEN.matcher(token).matches();
    }

    /** Signs the statement with an Ed25519 private key and returns the token. */
    public static String sign(final ProvenanceStatement s, final PrivateKey key) {
        byte[] b = s.canonicalBytes();
        try {
            Signature sig = Signature.getInstance(ED25519);
            sig.initSign(key);
            sig.update(b);
            Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
            return enc.encodeToString(b) + "." + enc.encodeToString(sig.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("provenance: signing impossible (Ed25519 key expected)", e);
        }
    }

    /** Splits the token without verifying anything; the statement is NOT read here (it is read only after the signature). */
    static byte[][] split(final String token) {
        if (!wellFormed(token)) throw new IllegalArgumentException(UNREADABLE_TOKEN);
        int dot = token.indexOf('.');
        try {
            Base64.Decoder dec = Base64.getUrlDecoder();
            byte[] b = dec.decode(token.substring(0, dot));
            byte[] s = dec.decode(token.substring(dot + 1));
            if (s.length != 64 || b.length > ProvenanceStatement.MAX_BYTES) throw new IllegalArgumentException(UNREADABLE_TOKEN);
            return new byte[][] {b, s};
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(UNREADABLE_TOKEN);
        }
    }

    /**
     * Key identifier claimed by the token (either statement version), read WITHOUT verification (to choose the public key); never to be used for a
     * decision. Null if unreadable.
     *
     * @param token the token
     * @return the claimed key identifier, or null
     */
    public static String claimedKeyId(final String token) {
        try {
            return ProvenanceStatement.parse(split(token)[0]).keyId();
        } catch (IllegalArgumentException | java.time.DateTimeException e) {
            return null;
        }
    }

    /** Verifies the signature with {@code key}, then reads the statement. {@link IllegalArgumentException} if the token is unreadable or the signature is wrong. */
    public static Signed verify(final String token, final PublicKey key) {
        byte[][] p = split(token);
        boolean ok;
        try {
            Signature sig = Signature.getInstance(ED25519);
            sig.initVerify(key);
            sig.update(p[0]);
            ok = sig.verify(p[1]);
        } catch (GeneralSecurityException e) {
            ok = false;
        }
        if (!ok) throw new IllegalArgumentException("provenance: invalid signature");
        return new Signed(ProvenanceStatement.parse(p[0]), p[0], p[1]);
    }

    /**
     * Does the statement cover exactly the deliverables of the application {@code app}? Identical name; with executables: each architecture of the specification
     * has the same digest in the statement (the statement may list others); without executables: the image is designated by the same digest. Returns the reason for
     * the refusal, or null.
     */
    public static String mismatch(final ProvenanceStatement s, final String app, final Map<String, String> artifacts, final String image) {
        if (!s.app().equals(app)) return "the statement is for another application";
        if (artifacts != null && !artifacts.isEmpty()) {
            for (var e : artifacts.entrySet()) {
                String sha = artifactSha256(e.getValue());
                if (sha == null) return "executable " + e.getKey() + " without #sha256= digest";
                if (!sha.equals(s.artifacts().get(e.getKey()))) return "digest of executable " + e.getKey() + " not covered by the statement";
            }
            return null;
        }
        String d = imageDigest(image);
        if (d == null) return "image without digest (@sha256:…)";
        if (!d.equals(s.imageDigest())) return "digest of the image not covered by the statement";
        return null;
    }

    /**
     * The application a version-2 statement is presented for, as Higgs knows it when it checks the request.
     *
     * @param organization the organization of the resulting specification (the stored one for an update, the body's for a creation), null or
     *                     {@value AppRoles#NO_ORGANIZATION} when none; kept as its segment
     * @param identity     the uuid of the existing application for an update (null when it has none: refused); ignored for a creation
     * @param creation     true when no application exists under the name: the request creates it
     * @author David CABILLIC
     */
    public record Target(String organization, String identity, boolean creation) {

        /** Normalises the organization to its segment. */
        public Target {
            organization = AppRoles.organizationSegment(organization);
        }

        /**
         * Target of a request that creates the application.
         *
         * @param organization the body's organization, null when none
         * @return the target
         */
        public static Target creating(final String organization) {
            return new Target(organization, null, true);
        }

        /**
         * Target of a request that changes an existing application.
         *
         * @param organization its stored organization, null when none
         * @param identity     its uuid
         * @return the target
         */
        public static Target updating(final String organization, final String identity) {
            return new Target(organization, identity, false);
        }
    }

    /**
     * Does a version-2 statement bind to the application it is presented for (provenance.md § 5, rule 2)? Checked in this order: the organization, the
     * identity ({@value ProvenanceStatement#CREATION} only for a creation, the existing uuid for an update), the expiry, and the validity against the
     * caller's maximum. Pure: the caller supplies the state and the clock, and applies the exemption of stored tokens (rule 1) and the version-1 rules
     * itself; a version-1 statement is always refused here, so that calling this for one fails closed. The reasons never carry the values.
     *
     * <p><b>Preconditions of the caller</b>: it has already refused a {@code signed-at} in the future (Higgs: more than its allowed skew ahead), since
     * this check only bounds {@code expires-at - signed-at} and {@code now} arrives moved back; and it caps {@code maxValidity} itself (Higgs: at most
     * 1 h, decision D4; the format admits {@link ProvenanceStatement#MAX_VALIDITY}, 24 h).
     *
     * @param statement   the verified statement
     * @param target      the application it is presented for
     * @param now         the instant of the check, already moved back by the caller's allowed clock skew
     * @param maxValidity the longest {@code expires-at - signed-at} the caller accepts, capped by the caller (Higgs: {@code gluonify.higgs.provenance.max-validity}, at most 1 h)
     * @return the reason for the refusal, or null when the statement binds
     * @throws IllegalArgumentException when an argument is missing or {@code maxValidity} is not positive
     */
    public static String bindingMismatch(final ProvenanceStatement statement, final Target target, final Instant now, final Duration maxValidity) {
        if (statement == null || target == null || now == null || maxValidity == null || maxValidity.isNegative() || maxValidity.isZero()) {
            throw new IllegalArgumentException("provenance: binding check without statement, target, instant or positive maximum validity");
        }
        if (statement.version() != ProvenanceStatement.V2) return "a statement of version 1 binds no organization, identity nor expiry";
        if (!statement.organization().equals(target.organization())) return "the statement is for another organization";
        String identity = identityMismatch(statement.identity(), target);
        if (identity != null) return identity;
        if (statement.expiresAt().isBefore(now)) return "the statement has expired";
        if (Duration.between(statement.signedAt(), statement.expiresAt()).compareTo(maxValidity) > 0) return "the statement is valid for longer than allowed";
        return null;
    }

    private static String identityMismatch(final String identity, final Target target) {
        boolean creationForm = ProvenanceStatement.CREATION.equals(identity);
        if (target.creation()) return creationForm ? null : "the statement is for another application identity";
        if (creationForm) return "the creation form (identity -) is only accepted when the request creates the application";
        if (target.identity() == null) return "the application has no identity to bind to";
        return identity.equals(target.identity()) ? null : "the statement is for another application identity";
    }

    /** SHA-256 (lowercase) of an executable reference {@code url#sha256=<hex>}, or null. */
    public static String artifactSha256(final String ref) {
        if (ref == null) return null;
        Matcher m = ARTIFACT_SHA.matcher(ref);
        return m.find() ? m.group(1).toLowerCase(java.util.Locale.ROOT) : null;
    }

    /** Digest {@code sha256:<hex>} of an image designated by {@code repository@sha256:<hex>}, or null (tag only). */
    public static String imageDigest(final String image) {
        if (image == null) return null;
        Matcher m = IMAGE_DIGEST.matcher(image.trim());
        return m.find() ? m.group(1) : null;
    }

    /** True if both specifications run the same bytes: same architectures and same digests, or same image (the URLs may differ). */
    public static boolean sameDeliverable(final Map<String, String> a1, final String i1, final Map<String, String> a2, final String i2) {
        boolean bin1 = a1 != null && !a1.isEmpty();
        boolean bin2 = a2 != null && !a2.isEmpty();
        if (bin1 != bin2) return false;
        if (bin1) {
            if (!a1.keySet().equals(a2.keySet())) return false;
            for (Map.Entry<String, String> e : a1.entrySet()) {
                String s1 = artifactSha256(e.getValue());
                if (s1 == null || !s1.equals(artifactSha256(a2.get(e.getKey())))) return false;
            }
            return true;
        }
        return Objects.equals(i1 == null ? null : i1.trim(), i2 == null ? null : i2.trim());
    }

    // ------------------------------------------------------------------ keys

    /** Ed25519 public key: SubjectPublicKeyInfo in Base64 (DER) or PEM "PUBLIC KEY". */
    public static PublicKey publicKey(final String text) {
        try {
            String b64 = text.replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", "").replaceAll("\\s", "");
            return KeyFactory.getInstance(ED25519).generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(b64)));
        } catch (GeneralSecurityException | IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("provenance: unreadable Ed25519 public key");
        }
    }

    /** Ed25519 private key: PEM "PRIVATE KEY" (PKCS#8, as produced by {@code openssl genpkey -algorithm ed25519}). The content appears in no message. */
    public static PrivateKey privateKey(final String pem) {
        try {
            String b64 = pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", "");
            return KeyFactory.getInstance(ED25519).generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(b64)));
        } catch (GeneralSecurityException | IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException(UNREADABLE_PRIVATE_KEY);
        }
    }

    /** Reads a private key from a file (PEM PKCS#8); only the path appears in the error. */
    public static PrivateKey readPrivateKey(final Path file) throws IOException {
        String pem = Files.readString(file, StandardCharsets.US_ASCII);
        try {
            return privateKey(pem);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("provenance: unreadable Ed25519 private key in " + file);
        }
    }

    /** Public key of an Ed25519 private key (Base64 of the DER SubjectPublicKeyInfo), to declare in {@code gluonify.higgs.provenance.trusted-keys.<id>}. */
    public static String publicKeyBase64(final PublicKey k) {
        return Base64.getEncoder().encodeToString(k.getEncoded());
    }

    /**
     * Public part of an Ed25519 private key (the JDK has no direct call: the key pair is regenerated from the 32-byte seed of the PKCS#8 encoding, RFC 8410), so that a
     * signer can name and check its key without a separate public key file.
     *
     * @param k Ed25519 private key (PKCS#8 as produced by {@code openssl genpkey -algorithm ed25519})
     * @return the matching public key
     */
    public static PublicKey publicKeyOf(final PrivateKey k) {
        byte[] der = k.getEncoded();
        try {
            if (der == null || der.length < 48 || der[der.length - 34] != 0x04 || der[der.length - 33] != 0x20) throw new IllegalArgumentException(UNREADABLE_PRIVATE_KEY);
            byte[] seed = Arrays.copyOfRange(der, der.length - 32, der.length);
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance(ED25519);
            g.initialize(java.security.spec.NamedParameterSpec.ED25519, new SeedRandom(seed));
            return g.generateKeyPair().getPublic();
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(UNREADABLE_PRIVATE_KEY, e);
        } finally {
            if (der != null) Arrays.fill(der, (byte) 0);
        }
    }

    /** Source that hands out a given seed once: the generator reads exactly the 32 bytes of the private key from it. */
    private static final class SeedRandom extends java.security.SecureRandom {
        private static final long serialVersionUID = 1L;
        private final byte[] seed;

        SeedRandom(final byte[] seed) {
            super();
            this.seed = seed;
        }

        @Override
        public void nextBytes(final byte[] bytes) {
            if (bytes.length != seed.length) throw new IllegalStateException("provenance: unexpected seed request");
            System.arraycopy(seed, 0, bytes, 0, seed.length);
            Arrays.fill(seed, (byte) 0);
        }
    }

    /**
     * Identifier derived from a public key: {@code <prefix>-<first 12 hexadecimal digits of the SHA-256 of its DER>} (for example {@code bup-1a2b3c4d5e6f}), so that a
     * key swap needs no separate identifier setting and the same key always gets the same identifier.
     *
     * @param prefix prefix of the identifier (the kind of the key, {@code bup}), {@code [a-z0-9]+}
     * @param k      Ed25519 public key
     * @return the identifier, valid for {@link ProvenanceStatement#KEY_ID}
     */
    public static String derivedKeyId(final String prefix, final PublicKey k) {
        if (prefix == null || !prefix.matches("[a-z0-9]{1,40}")) throw new IllegalArgumentException("provenance: invalid key identifier prefix");
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(k.getEncoded());
            return prefix + "-" + java.util.HexFormat.of().formatHex(d, 0, 6);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("provenance: SHA-256 unavailable", e);
        }
    }
}
