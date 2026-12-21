package io.gluonify.plasma.provenance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.provenance.Provenance.Target;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Provenance statement version 2: fixed vectors with the key of test 1 of RFC 8032 (shared with gluonify-chamber through
 * {@code provenance-v2-vectors.json}), the unchanged version-1 vector, separate signature domains, strict reading, the creation form, the expiry
 * bounds and {@link Provenance#bindingMismatch}.
 *
 * @author David CABILLIC
 */
class ProvenanceStatementV2Test {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);
    private static final String UUID = "0f8c4d2e-5b6a-4c3d-9e8f-1a2b3c4d5e6f";
    private static final String OTHER_UUID = "1a2b3c4d-0000-4000-8000-000000000001";
    private static final Instant AT = Instant.parse("2026-12-21T10:00:00Z");
    private static final Instant EXPIRES = Instant.parse("2026-12-21T10:15:00Z");
    private static final Duration HOUR = Duration.ofHours(1);
    private static final String V2_UPDATE_TEXT = """
            gluonify-provenance 2
            app shop
            organization acme
            identity 0f8c4d2e-5b6a-4c3d-9e8f-1a2b3c4d5e6f
            artifact amd64 %s
            artifact arm64 %s
            key bup-2026
            signed-at 2026-12-21T10:00:00Z
            expires-at 2026-12-21T10:15:00Z
            """.formatted(SHA_A, SHA_B);

    static ProvenanceStatement update() {

        return new ProvenanceStatement("shop", Map.of("arm64", SHA_B, "amd64", SHA_A), null, "bup-2026", AT).bound("acme", UUID, EXPIRES);
    }

    static ProvenanceStatement creation() {

        return new ProvenanceStatement("shop", null, "sha256:" + SHA_A, "bup-1a2b3c4d5e6f", AT).bound(null, ProvenanceStatement.CREATION, AT.plus(HOUR));
    }

    static JsonNode vectors() throws Exception {

        try (InputStream in = ProvenanceStatementV2Test.class.getResourceAsStream("/provenance/provenance-v2-vectors.json")) {
            return JSON.readTree(in);
        }
    }

    @Test
    void canonicalBytesOfVersion2() {

        assertEquals(V2_UPDATE_TEXT, new String(update().canonicalBytes(), StandardCharsets.UTF_8));
        assertEquals(update(), ProvenanceStatement.parse(V2_UPDATE_TEXT.getBytes(StandardCharsets.UTF_8)));
        final ProvenanceStatement s = update();
        assertEquals(2, s.version());
        assertEquals("acme", s.organization());
        assertEquals(UUID, s.identity());
        assertEquals(EXPIRES, s.expiresAt());
    }

    @Test
    void version1VectorUnchanged() {

        final ProvenanceStatement v1 = ProvenanceTest.statement();
        assertEquals(1, v1.version());
        assertNull(v1.organization());
        assertNull(v1.identity());
        assertNull(v1.expiresAt());
        assertEquals(ProvenanceTest.VECTOR, Provenance.sign(v1, ProvenanceTest.vectorPrivate()), "version-1 bytes and token are byte-identical");
        assertEquals(v1, new ProvenanceStatement("shop", v1.artifacts(), null, "bup-2026", v1.signedAt(), 1, null, null, null));
    }

    @TestFactory
    List<DynamicTest> sharedVectors() throws Exception {

        final JsonNode doc = vectors();
        final JsonNode key = doc.get("key");
        assertEquals(ProvenanceTest.SEED, key.get("seedHex").asString());
        assertEquals(ProvenanceTest.PUB, key.get("publicHex").asString());
        final List<DynamicTest> out = new ArrayList<>();
        for (JsonNode v : doc.get("vectors")) {
            out.add(DynamicTest.dynamicTest(v.get("name").asString(), () -> check(v)));
        }
        assertEquals(3, out.size());
        return out;
    }

    private static void check(final JsonNode v) {

        final ProvenanceStatement s = fromFields(v);
        assertEquals(v.get("statement").asString(), new String(s.canonicalBytes(), StandardCharsets.UTF_8));
        final String token = v.get("token").asString();
        assertEquals(token, Provenance.sign(s, ProvenanceTest.vectorPrivate()), "Ed25519 is deterministic");
        assertEquals(s, Provenance.verify(token, ProvenanceTest.vectorPublic()).statement());
        assertEquals(v.get("key").asString(), Provenance.claimedKeyId(token));
    }

    private static ProvenanceStatement fromFields(final JsonNode v) {

        final Map<String, String> artifacts = new TreeMap<>();
        if (v.has("artifacts")) {
            v.get("artifacts").properties().forEach(e -> artifacts.put(e.getKey(), e.getValue().asString()));
        }
        final String image = v.has("image") ? v.get("image").asString() : null;
        final ProvenanceStatement s = new ProvenanceStatement(v.get("app").asString(), artifacts, image, v.get("key").asString(),
                Instant.parse(v.get("signedAt").asString()));
        if (v.get("version").asInt() == 1) {
            return s;
        }
        return s.bound(v.get("organization").asString(), v.get("identity").asString(), Instant.parse(v.get("expiresAt").asString()));
    }

    @Test
    void separateSignatureDomains() {

        final String v1 = new String(ProvenanceTest.statement().canonicalBytes(), StandardCharsets.UTF_8);
        final byte[] v1AsV2 = v1.replace(ProvenanceStatement.MAGIC, ProvenanceStatement.MAGIC_V2).getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> ProvenanceStatement.parse(v1AsV2), "a version-1 statement is not read as version 2");
        final byte[] v2AsV1 = V2_UPDATE_TEXT.replace(ProvenanceStatement.MAGIC_V2, ProvenanceStatement.MAGIC).getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> ProvenanceStatement.parse(v2AsV1), "a version-2 statement is not read as version 1");
        final String bindingDropped = V2_UPDATE_TEXT.replace("organization acme\nidentity " + UUID + "\n", "").replace("expires-at 2026-12-21T10:15:00Z\n", "");
        final byte[] noBinding = bindingDropped.getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> ProvenanceStatement.parse(noBinding), "version 2 without its binding lines");
        final byte[] v3 = V2_UPDATE_TEXT.replace("provenance 2", "provenance 3").getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> ProvenanceStatement.parse(v3));
    }

    @Test
    void forgedVersionRefusedBySignature() {

        final String token = Provenance.sign(ProvenanceTest.statement(), ProvenanceTest.vectorPrivate());
        final byte[] bound = ProvenanceTest.statement().bound("acme", UUID, ProvenanceTest.AT.plus(HOUR)).canonicalBytes();
        final String forged = Base64.getUrlEncoder().withoutPadding().encodeToString(bound) + token.substring(token.indexOf('.'));
        final var key = ProvenanceTest.vectorPublic();
        assertThrows(IllegalArgumentException.class, () -> Provenance.verify(forged, key), "a version-1 signature does not cover a version-2 statement");
    }

    @Test
    void strictReading() {

        for (String bad : new String[] {
            V2_UPDATE_TEXT.replace("organization acme\nidentity " + UUID, "identity " + UUID + "\norganization acme"),
            V2_UPDATE_TEXT.replace("organization acme", "organization Acme"),
            V2_UPDATE_TEXT.replace("organization acme", "organization "),
            V2_UPDATE_TEXT.replace("organization acme", "organization _unassigned"),
            V2_UPDATE_TEXT.replace("organization acme", "org acme"),
            V2_UPDATE_TEXT.replace(UUID, UUID.toUpperCase(java.util.Locale.ROOT)),
            V2_UPDATE_TEXT.replace(UUID, "shop"),
            V2_UPDATE_TEXT.replace("identity " + UUID, "identity  " + UUID),
            V2_UPDATE_TEXT.replace("expires-at 2026-12-21T10:15:00Z", "expires-at 2026-12-21T10:15:00.5Z"),
            V2_UPDATE_TEXT.replace("expires-at 2026-12-21T10:15:00Z", "expires-at soon"),
            V2_UPDATE_TEXT.replace("expires-at 2026-12-21T10:15:00Z\n", ""),
            V2_UPDATE_TEXT.replace("expires-at 2026-12-21T10:15:00Z", "expiry 2026-12-21T10:15:00Z"),
            V2_UPDATE_TEXT.replace("key bup-2026\nsigned-at 2026-12-21T10:00:00Z\nexpires-at 2026-12-21T10:15:00Z",
                    "key bup-2026\nexpires-at 2026-12-21T10:15:00Z\nsigned-at 2026-12-21T10:00:00Z"),
            V2_UPDATE_TEXT + "extra\n",
            V2_UPDATE_TEXT.substring(0, V2_UPDATE_TEXT.length() - 1),
            V2_UPDATE_TEXT.replace("\n", "\r\n")}) {
            final byte[] input = bad.getBytes(StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class, () -> ProvenanceStatement.parse(input), bad);
        }
    }

    @Test
    void extremeSigningDateNeverThrowsADateTimeException() {

        final String text = V2_UPDATE_TEXT.replace("signed-at 2026-12-21T10:00:00Z", "signed-at +1000000000-12-31T23:59:58Z")
                .replace("expires-at 2026-12-21T10:15:00Z", "expires-at +1000000000-12-31T23:59:59Z");
        final ProvenanceStatement s = ProvenanceStatement.parse(text.getBytes(StandardCharsets.UTF_8));
        assertEquals(Instant.parse("+1000000000-12-31T23:59:58Z"), s.signedAt(), "the validity is compared without adding to signed-at");
        final String token = Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8)) + "." + "A".repeat(86);
        assertEquals("bup-2026", Provenance.claimedKeyId(token));
        final String beyond = text.replace("expires-at +1000000000-12-31T23:59:59Z", "expires-at +1000000001-01-01T00:00:00Z");
        final byte[] beyondBytes = beyond.getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> ProvenanceStatement.parse(beyondBytes), "an instant out of range is unreadable");
        final String beyondToken = Base64.getUrlEncoder().withoutPadding().encodeToString(beyondBytes) + "." + "A".repeat(86);
        assertNull(Provenance.claimedKeyId(beyondToken));
    }

    @Test
    void injectionInBindingFieldsRefused() {

        for (String bad : new String[] {"acme\u0000", "acm\u00e9", "acme\n", "\u0430cme", "acme ", "ac:me"}) {
            final byte[] org = V2_UPDATE_TEXT.replace("organization acme", "organization " + bad).getBytes(StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class, () -> ProvenanceStatement.parse(org), bad);
            final byte[] id = V2_UPDATE_TEXT.replace("identity " + UUID, "identity " + UUID.replace("0f8c", bad.substring(0, 4))).getBytes(StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class, () -> ProvenanceStatement.parse(id), bad);
            final ProvenanceStatement base = ProvenanceTest.statement();
            final Instant expires = base.signedAt().plus(HOUR);
            assertThrows(IllegalArgumentException.class, () -> base.bound(bad, UUID, expires), bad);
            final String identity = UUID + bad;
            assertThrows(IllegalArgumentException.class, () -> base.bound("acme", identity, expires), bad);
        }
        final byte[] trailing = V2_UPDATE_TEXT.replace("identity " + UUID, "identity " + UUID + "\n").getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> ProvenanceStatement.parse(trailing));
    }

    @Test
    void creationForm() {

        final ProvenanceStatement s = creation();
        assertEquals("-", s.organization());
        assertEquals("-", s.identity());
        assertEquals(s, ProvenanceStatement.parse(s.canonicalBytes()));
        assertTrue(new String(s.canonicalBytes(), StandardCharsets.UTF_8).contains("organization -\nidentity -\nimage sha256:"));
    }

    @Test
    void expiryBounds() {

        final ProvenanceStatement base = ProvenanceTest.statement();
        final Instant signed = base.signedAt();
        assertEquals(signed.plusSeconds(1), base.bound("acme", UUID, signed.plusSeconds(1)).expiresAt(), "one second is enough");
        assertEquals(signed.plus(ProvenanceStatement.MAX_VALIDITY), base.bound("acme", UUID, signed.plus(ProvenanceStatement.MAX_VALIDITY)).expiresAt());
        assertEquals(signed.plusSeconds(60), base.bound("acme", UUID, signed.plusMillis(60_999)).expiresAt(), "truncated to the second");
        final Instant equal = signed.plusMillis(500);
        assertThrows(IllegalArgumentException.class, () -> base.bound("acme", UUID, equal), "not after signed-at once truncated");
        final Instant before = signed.minusSeconds(1);
        assertThrows(IllegalArgumentException.class, () -> base.bound("acme", UUID, before));
        final Instant tooLate = signed.plus(ProvenanceStatement.MAX_VALIDITY).plusSeconds(1);
        assertThrows(IllegalArgumentException.class, () -> base.bound("acme", UUID, tooLate));
        assertThrows(IllegalArgumentException.class, () -> base.bound("acme", UUID, null));
    }

    @Test
    void bindingFieldsValidated() {

        final ProvenanceStatement base = ProvenanceTest.statement();
        final Instant expires = base.signedAt().plus(HOUR);
        assertThrows(IllegalArgumentException.class, () -> base.bound("Acme", UUID, expires));
        assertThrows(IllegalArgumentException.class, () -> base.bound("acme", null, expires));
        assertThrows(IllegalArgumentException.class, () -> base.bound("acme", "shop", expires));
        final Map<String, String> arts = base.artifacts();
        final Instant at = base.signedAt();
        assertThrows(IllegalArgumentException.class, () -> new ProvenanceStatement("shop", arts, null, "k", at, 1, "acme", null, null), "version 1 binds nothing");
        assertThrows(IllegalArgumentException.class, () -> new ProvenanceStatement("shop", arts, null, "k", at, 1, null, UUID, null));
        assertThrows(IllegalArgumentException.class, () -> new ProvenanceStatement("shop", arts, null, "k", at, 1, null, null, expires));
        assertThrows(IllegalArgumentException.class, () -> new ProvenanceStatement("shop", arts, null, "k", at, 3, "acme", UUID, expires));
        assertThrows(IllegalArgumentException.class, () -> new ProvenanceStatement("shop", arts, null, "k", at, 2, null, UUID, expires));
    }

    @Test
    void sizeStaysUnderTheBound() {

        final Map<String, String> arts = new TreeMap<>();
        for (int i = 0; i < 16; i++) {
            final String two = "%02d".formatted(i);
            arts.put("x".repeat(14) + two + "-" + "y".repeat(14) + two, SHA_A);
        }
        final ProvenanceStatement big = new ProvenanceStatement("a".repeat(42), arts, null, "k".repeat(63), AT).bound("o".repeat(40), UUID, EXPIRES);
        assertTrue(big.canonicalBytes().length <= ProvenanceStatement.MAX_BYTES, "length " + big.canonicalBytes().length);
        assertEquals(big, ProvenanceStatement.parse(big.canonicalBytes()));
    }

    @Test
    void bindingOfAnUpdate() {

        final ProvenanceStatement s = update();
        final Instant now = AT.plusSeconds(60);
        assertNull(Provenance.bindingMismatch(s, Target.updating("acme", UUID), now, HOUR));
        assertEquals("the statement is for another organization", Provenance.bindingMismatch(s, Target.updating("other", UUID), now, HOUR));
        assertEquals("the statement is for another organization", Provenance.bindingMismatch(s, Target.updating(null, UUID), now, HOUR));
        assertEquals("the statement is for another application identity", Provenance.bindingMismatch(s, Target.updating("acme", OTHER_UUID), now, HOUR));
        assertEquals("the application has no identity to bind to", Provenance.bindingMismatch(s, Target.updating("acme", null), now, HOUR));
        assertEquals("the statement is for another application identity", Provenance.bindingMismatch(s, Target.creating("acme"), now, HOUR),
                "a uuid token cannot create: the name was deleted and is being recreated");
    }

    @Test
    void bindingOfACreation() {

        final ProvenanceStatement s = creation();
        final Instant now = AT.plusSeconds(60);
        assertNull(Provenance.bindingMismatch(s, Target.creating(null), now, HOUR));
        assertNull(Provenance.bindingMismatch(s, new Target(null, UUID, true), now, HOUR), "the drawn uuid may be passed; the creation form binds");
        assertEquals("the statement is for another organization", Provenance.bindingMismatch(s, Target.creating("acme"), now, HOUR));
        final String reason = Provenance.bindingMismatch(s, Target.updating(null, UUID), now, HOUR);
        assertTrue(reason.contains("creation form"), "identity - on an update: " + reason);
        assertEquals("-", Target.creating(null).organization());
    }

    @Test
    void expiryAndValidity() {

        final ProvenanceStatement s = update();
        final Target t = Target.updating("acme", UUID);
        assertNull(Provenance.bindingMismatch(s, t, EXPIRES, HOUR), "the last second is still valid");
        assertEquals("the statement has expired", Provenance.bindingMismatch(s, t, EXPIRES.plusSeconds(1), HOUR));
        assertNull(Provenance.bindingMismatch(s, t, AT, Duration.ofMinutes(15)), "exactly the maximum");
        assertEquals("the statement is valid for longer than allowed", Provenance.bindingMismatch(s, t, AT, Duration.ofMinutes(14)));
        final ProvenanceStatement day = ProvenanceTest.statement().bound("acme", UUID, ProvenanceTest.AT.plus(ProvenanceStatement.MAX_VALIDITY));
        assertEquals("the statement is valid for longer than allowed", Provenance.bindingMismatch(day, t, ProvenanceTest.AT, HOUR),
                "the format admits 24 h, Higgs its own maximum");
    }

    @Test
    void version1HasNoBinding() {

        final String reason = Provenance.bindingMismatch(ProvenanceTest.statement(), Target.updating("acme", UUID), AT, HOUR);
        assertNotNull(reason, "fails closed");
        assertTrue(reason.contains("version 1"), reason);
    }

    @Test
    void bindingArgumentsRequired() {

        final ProvenanceStatement s = update();
        final Target t = Target.updating("acme", UUID);
        assertThrows(IllegalArgumentException.class, () -> Provenance.bindingMismatch(null, t, AT, HOUR));
        assertThrows(IllegalArgumentException.class, () -> Provenance.bindingMismatch(s, null, AT, HOUR));
        assertThrows(IllegalArgumentException.class, () -> Provenance.bindingMismatch(s, t, null, HOUR));
        assertThrows(IllegalArgumentException.class, () -> Provenance.bindingMismatch(s, t, AT, null));
        final Duration zero = Duration.ZERO;
        assertThrows(IllegalArgumentException.class, () -> Provenance.bindingMismatch(s, t, AT, zero));
        final Duration negative = Duration.ofMinutes(-1);
        assertThrows(IllegalArgumentException.class, () -> Provenance.bindingMismatch(s, t, AT, negative));
    }

    @Test
    void claimedKeyOnBothVersions() {

        assertEquals("bup-2026", Provenance.claimedKeyId(ProvenanceTest.VECTOR));
        assertEquals("bup-1a2b3c4d5e6f", Provenance.claimedKeyId(Provenance.sign(creation(), ProvenanceTest.vectorPrivate())));
    }
}
