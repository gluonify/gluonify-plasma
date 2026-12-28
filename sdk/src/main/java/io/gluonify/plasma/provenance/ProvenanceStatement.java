package io.gluonify.plasma.provenance;

import io.gluonify.plasma.access.AppRoles;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Signed provenance statement (gluonify-codex/provenance.md): "the key {@code keyId} attests, at {@code signedAt}, that the application {@code app} may run these
 * executables (SHA-256 digest per architecture) and/or this image (OCI manifest digest)".
 *
 * <p><b>Canonical bytes</b> (UTF-8, line ending {@code \n}, lines in this order, architectures sorted):
 * <pre>
 * gluonify-provenance 1
 * app shop
 * artifact amd64 &lt;hexadecimal sha256, 64 lowercase&gt;
 * artifact arm64 &lt;…&gt;
 * image sha256:&lt;64 lowercase&gt;
 * key bup-2026
 * signed-at 2026-10-11T20:00:00Z
 * </pre>
 * At least one {@code artifact} line or the {@code image} line. The {@code gluonify-provenance 1} header separates this signature domain from the other uses of the same keys
 * (release manifest in JSON, {@code gluonify-file 1} claims of {@code GzipSignature}). Parsing ({@link #parse}) is strict: the bytes read back must be
 * exactly the canonical bytes of the statement obtained.
 *
 * <p><b>Version 2</b> (round 84, decision of the user of 2026-12-21) binds the statement to the application identity, its organization and an expiry, in
 * a separate signature domain (header {@code gluonify-provenance 2}: a version-1 statement is never read as version 2, nor the reverse):
 * <pre>
 * gluonify-provenance 2
 * app shop
 * organization acme                  ("-": attached to no organization)
 * identity 0f8c4d2e-…                ("-": only for the request that creates the application)
 * artifact amd64 &lt;…&gt;                 (zero or more, sorted)
 * image sha256:&lt;…&gt;                   (without executables only)
 * key bup-1a2b3c4d5e6f
 * signed-at 2026-12-21T10:00:00Z
 * expires-at 2026-12-21T10:15:00Z    (after signed-at, at most {@link #MAX_VALIDITY} later)
 * </pre>
 * Higgs checks the binding with {@link Provenance#bindingMismatch}. A version-1 statement has {@link #version()} 1 and null {@link #organization()},
 * {@link #identity()} and {@link #expiresAt()}.
 *
 * @param app          application name
 * @param artifacts    SHA-256 per architecture (sorted, unmodifiable)
 * @param imageDigest  {@code sha256:} digest of the image, null with executables
 * @param keyId        identifier of the signing key
 * @param signedAt     signing instant, to the second
 * @param version      1 or 2
 * @param organization version 2: organization identifier or {@value AppRoles#NO_ORGANIZATION}; version 1: null
 * @param identity     version 2: application uuid or {@value #CREATION} (creation form); version 1: null
 * @param expiresAt    version 2: end of validity for a first acceptance, to the second; version 1: null
 * @author David CABILLIC
 */
public record ProvenanceStatement(String app, Map<String, String> artifacts, String imageDigest, String keyId, Instant signedAt, int version,
        String organization, String identity, Instant expiresAt) {
    private static final String UNREADABLE_STATEMENT = "provenance: unreadable statement";
    /** Header of a version-1 statement. */
    public static final String MAGIC = "gluonify-provenance 1";
    /** Header of a version-2 statement. */
    public static final String MAGIC_V2 = "gluonify-provenance 2";
    /** Version of a statement without binding. */
    public static final int V1 = 1;
    /** Version of a statement bound to an organization, an identity and an expiry. */
    public static final int V2 = 2;
    /** {@code identity} of the creation form: the application does not exist yet, its uuid is drawn by Higgs (decision D3). */
    public static final String CREATION = "-";
    /** Longest validity the format admits ({@code expires-at - signed-at}); Higgs applies its own, shorter maximum. */
    public static final Duration MAX_VALIDITY = Duration.ofHours(24);
    static final Pattern APP_PATTERN = Pattern.compile("[a-z0-9]([-a-z0-9]{0,40}[a-z0-9])?");
    static final Pattern ARCH = Pattern.compile("[a-z0-9]{1,16}(-[a-z0-9]{1,16})?");
    static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
    /** Identifier of a trusted key (that of {@code gluonify.higgs.provenance.trusted-keys.<id>}). */
    public static final Pattern KEY_ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,62}");
    /** Maximum size of the canonical bytes (a real statement is under 500). */
    public static final int MAX_BYTES = 2048;

    /**
     * Validates the statement; instants are truncated to the second.
     *
     * @throws IllegalArgumentException when a field is invalid, or the binding fields do not match the version
     */
    public ProvenanceStatement {
        if (app == null || !APP_PATTERN.matcher(app).matches()) throw new IllegalArgumentException("provenance: invalid application name");
        artifacts = checkedArtifacts(artifacts);
        if (imageDigest != null && !DIGEST.matcher(imageDigest).matches()) throw new IllegalArgumentException("provenance: invalid image digest (sha256:<64 hex>)");
        if (artifacts.isEmpty() && imageDigest == null) throw new IllegalArgumentException("provenance: neither executable nor image");
        if (keyId == null || !KEY_ID.matcher(keyId).matches()) throw new IllegalArgumentException("provenance: invalid key identifier");
        if (signedAt == null) throw new IllegalArgumentException("provenance: signing date missing");
        signedAt = signedAt.truncatedTo(ChronoUnit.SECONDS);
        expiresAt = checkedBinding(version, organization, identity, signedAt, expiresAt);
    }

    /**
     * Version-1 statement (no binding): the form every signer used before round 84, and the one release and local keys keep.
     *
     * @param app         application name
     * @param artifacts   SHA-256 per architecture
     * @param imageDigest {@code sha256:} digest of the image, null with executables
     * @param keyId       identifier of the signing key
     * @param signedAt    signing instant
     * @throws IllegalArgumentException when a field is invalid
     */
    public ProvenanceStatement(final String app, final Map<String, String> artifacts, final String imageDigest, final String keyId, final Instant signedAt) {
        this(app, artifacts, imageDigest, keyId, signedAt, V1, null, null, null);
    }

    /** Checks the binding fields against the version and returns the expiry truncated to the second (null for version 1). */
    private static Instant checkedBinding(final int version, final String organization, final String identity, final Instant signedAt, final Instant expiresAt) {
        if (version == V1) {
            if (organization != null || identity != null || expiresAt != null) throw new IllegalArgumentException("provenance: a version-1 statement has no binding");
            return null;
        }
        if (version != V2) throw new IllegalArgumentException("provenance: unknown statement version");
        if (!AppRoles.validOrganization(organization)) throw new IllegalArgumentException("provenance: invalid organization");
        if (identity == null || !(CREATION.equals(identity) || AppRoles.UUID.matcher(identity).matches())) {
            throw new IllegalArgumentException("provenance: invalid application identity");
        }
        if (expiresAt == null) throw new IllegalArgumentException("provenance: expiry date missing");
        Instant expires = expiresAt.truncatedTo(ChronoUnit.SECONDS);
        if (!expires.isAfter(signedAt) || Duration.between(signedAt, expires).compareTo(MAX_VALIDITY) > 0) {
            throw new IllegalArgumentException("provenance: expiry must follow the signing date by at most " + MAX_VALIDITY.toHours() + " h");
        }
        return expires;
    }

    private static Map<String, String> checkedArtifacts(final Map<String, String> given) {
        TreeMap<String, String> a = new TreeMap<>();
        if (given != null) for (var e : given.entrySet()) {
            if (e.getKey() == null || !ARCH.matcher(e.getKey()).matches()) throw new IllegalArgumentException("provenance: invalid architecture");
            if (e.getValue() == null || !SHA.matcher(e.getValue()).matches()) throw new IllegalArgumentException("provenance: invalid SHA-256 digest for " + e.getKey());
            a.put(e.getKey(), e.getValue());
        }
        if (a.size() > 16) throw new IllegalArgumentException("provenance: too many architectures");
        return Collections.unmodifiableMap(a);
    }

    /**
     * Signed bytes; those of a version-1 statement are unchanged since 2026-10-11.
     *
     * @return the canonical bytes
     */
    public byte[] canonicalBytes() {
        boolean bound = version == V2;
        StringBuilder sb = new StringBuilder(bound ? MAGIC_V2 : MAGIC).append('\n').append("app ").append(app).append('\n');
        if (bound) sb.append("organization ").append(organization).append('\n').append("identity ").append(identity).append('\n');
        for (var e : artifacts.entrySet()) sb.append("artifact ").append(e.getKey()).append(' ').append(e.getValue()).append('\n');
        if (imageDigest != null) sb.append("image ").append(imageDigest).append('\n');
        sb.append("key ").append(keyId).append('\n').append("signed-at ").append(signedAt).append('\n');
        if (bound) sb.append("expires-at ").append(expiresAt).append('\n');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * The same deliverables, key and signing instant, bound (version 2) to an application identity, its organization and an expiry.
     *
     * @param organization organization of the application, null or {@value AppRoles#NO_ORGANIZATION} when it is attached to none
     * @param identity     uuid of the application, or {@value #CREATION} for the request that creates it
     * @param expiresAt    end of validity, after {@link #signedAt()} by at most {@link #MAX_VALIDITY}
     * @return the version-2 statement
     * @throws IllegalArgumentException when a binding field is invalid
     */
    public ProvenanceStatement bound(final String organization, final String identity, final Instant expiresAt) {
        return new ProvenanceStatement(app, artifacts, imageDigest, keyId, signedAt, V2, AppRoles.organizationSegment(organization), identity, expiresAt);
    }

    /**
     * Strict parsing of either version: any unexpected line, any different order or spacing is rejected (the bytes must be canonical).
     *
     * @param bytes the statement bytes
     * @return the statement
     * @throws IllegalArgumentException when the bytes are not a canonical statement
     */
    public static ProvenanceStatement parse(final byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) throw new IllegalArgumentException(UNREADABLE_STATEMENT);
        String[] l = new String(bytes, StandardCharsets.UTF_8).split("\n", -1);
        boolean bound = l[0].equals(MAGIC_V2);
        int minimum = bound ? 9 : 6;
        if (!(bound || l[0].equals(MAGIC)) || l.length < minimum || !l[l.length - 1].isEmpty()) throw new IllegalArgumentException(UNREADABLE_STATEMENT);
        Lines in = new Lines(l);
        String app = in.next("app");
        String organization = bound ? in.next("organization") : null;
        String identity = bound ? in.next("identity") : null;
        Map<String, String> arts = in.artifacts();
        String image = in.image();
        int tail = bound ? 4 : 3;
        if (in.remaining() != tail) throw new IllegalArgumentException(UNREADABLE_STATEMENT);
        String key = in.next("key");
        Instant at = instant(in.next("signed-at"), "provenance: unreadable signing date");
        Instant expires = bound ? instant(in.next("expires-at"), "provenance: unreadable expiry date") : null;
        ProvenanceStatement s = new ProvenanceStatement(app, arts, image, key, at, bound ? V2 : V1, organization, identity, expires);
        if (!java.util.Arrays.equals(s.canonicalBytes(), bytes)) throw new IllegalArgumentException("provenance: non-canonical statement");
        return s;
    }

    /**
     * Cursor over the lines of a statement being parsed (the header already checked).
     *
     * @author David CABILLIC
     */
    private static final class Lines {
        private final String[] text;
        private int at = 1;

        Lines(final String[] text) {
            this.text = text;
        }

        /** The value of the next line, which must be {@code <key> <value>}. */
        String next(final String key) {
            return value(text[at++], key);
        }

        /** The {@code artifact} lines from here, each architecture once. */
        Map<String, String> artifacts() {
            Map<String, String> arts = new TreeMap<>();
            while (at < text.length && text[at].startsWith("artifact ")) {
                String[] p = text[at++].split(" ", -1);
                if (p.length != 3 || arts.put(p[1], p[2]) != null) throw new IllegalArgumentException("provenance: unreadable artifact line");
            }
            return arts;
        }

        /** The {@code image} line here, if any. */
        String image() {
            return at < text.length && text[at].startsWith("image ") ? next("image") : null;
        }

        /** Lines left, the final empty one included. */
        int remaining() {
            return text.length - at;
        }

        private static String value(final String line, final String key) {
            if (!line.startsWith(key + " ")) throw new IllegalArgumentException("provenance: line \"" + key + "\" expected");
            String v = line.substring(key.length() + 1);
            if (v.isEmpty() || v.contains(" ")) throw new IllegalArgumentException("provenance: invalid value for \"" + key + "\"");
            return v;
        }
    }

    private static Instant instant(final String text, final String error) {
        try {
            return Instant.parse(text);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException(error);
        }
    }

    /**
     * Statement of an application's deliverables, as they appear in its specification: SHA-256 read from {@code url#sha256=<hex>} of each executable, digest
     * {@code @sha256:<hex>} of the image. A deliverable without a digest (executable without {@code #sha256=}, image designated by a tag) cannot be signed.
     */
    public static ProvenanceStatement of(final String app, final Map<String, String> artifacts, final String image, final String keyId, final Instant signedAt) {
        Map<String, String> shas = new TreeMap<>();
        if (artifacts != null) for (var e : artifacts.entrySet()) {
            String sha = Provenance.artifactSha256(e.getValue());
            if (sha == null) throw new IllegalArgumentException("provenance: executable " + e.getKey() + " without #sha256= digest");
            shas.put(e.getKey(), sha);
        }
        String digest = null;
        if (image != null && !image.isBlank() && (artifacts == null || artifacts.isEmpty())) {
            digest = Provenance.imageDigest(image);
            if (digest == null) throw new IllegalArgumentException("provenance: image without digest (@sha256:…): a tag cannot be signed");
        }
        return new ProvenanceStatement(app, shas, digest, keyId, signedAt);
    }
}
