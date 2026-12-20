package io.gluonify.plasma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.gluonify.plasma.ws.Msg;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The application identity of an image pin (round 70): {@link Msg.ImagePin#identity()}, the state identity of the application the agent resolved the digest
 * for, so that the control-plane tells the pin of a deleted application from the pin of the application recreated under its name. Fixture
 * {@code ws/state-pins-identity.json} (one pin with an identity, one without); additive both ways, tolerant on read, strict on write.
 *
 * @author David CABILLIC
 */
class ImagePinIdentityContractTest {

    private static final String SHOP_UUID = "0b6f7c1e-0000-4000-8000-000000000001";

    private static final String SHOP = "shop";

    private static final String BLOG = "blog";

    private static final String SHOP_IMAGE = "registry.example.org/shop:1.0";

    private static final String SHOP_DIGEST = "sha256:" + "1".repeat(64);

    private static final String BLOG_IMAGE = "registry.example.org/blog:2.0";

    private static final String BLOG_DIGEST = "sha256:" + "2".repeat(64);

    private static final String IDENTITY_KEY = "\"identity\"";

    /** The identity of the shop pin as the fixture writes it. */
    private static final String SHOP_IDENTITY_TEXT = "," + IDENTITY_KEY + ":\"" + SHOP_UUID + "\"";

    /** Same reading rule as the agent's and the control-plane's channel (Quarkus' mapper): unknown properties are ignored. */
    private static final JsonMapper LENIENT = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    private final JsonMapper json = JsonMapper.builder().build();

    private static String fixture() throws IOException {

        try (InputStream in = ImagePinIdentityContractTest.class.getResourceAsStream("/ws/state-pins-identity.json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Msg.Desired desired(final Map<String, Msg.ImagePin> pins) {

        return new Msg.Desired(List.of(), List.of(), "lab", Map.of(), Map.of(), null, List.of(), null, List.of(), null, Map.of(), pins, null);
    }

    private static String pinText(final String image, final String digest, final String identityTail) {

        return "{\"image\":\"" + image + "\",\"digest\":\"" + digest + "\"" + identityTail + "}";
    }

    private Msg.State readState(final String text) {

        return assertInstanceOf(Msg.State.class, json.readValue(text, Msg.class));
    }

    @Test
    void theFixtureIsWrittenBackByteForByte() throws IOException {

        final String text = fixture();
        final Msg.State read = readState(text);
        assertEquals(new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST, SHOP_UUID), read.pins().get(SHOP));
        assertNull(read.pins().get(BLOG).identity(), "a pin without identity");
        assertEquals(new Msg.ImagePin(BLOG_IMAGE, BLOG_DIGEST), read.pins().get(BLOG));
        assertEquals(text, json.writeValueAsString(read) + "\n");
    }

    @Test
    void aPinOfAnOlderAgentReadsWithoutIdentityAndWritesBackUnchanged() throws IOException {

        final String older = fixture().replace(SHOP_IDENTITY_TEXT, "");
        assertFalse(older.contains(IDENTITY_KEY), older);
        final Msg.State read = readState(older);
        assertNull(read.pins().get(SHOP).identity());
        assertEquals(new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST), read.pins().get(SHOP));
        assertEquals(older, json.writeValueAsString(read) + "\n", "an older agent's state reads and writes as before");
    }

    @Test
    void anOlderControlPlaneReadsTheStateAndIgnoresTheIdentity() throws IOException {

        final PreviousMsg.State older = assertInstanceOf(PreviousMsg.State.class, LENIENT.readValue(fixture(), PreviousMsg.class));
        assertEquals(Map.of(SHOP, new PreviousImagePin(SHOP_IMAGE, SHOP_DIGEST), BLOG, new PreviousImagePin(BLOG_IMAGE, BLOG_DIGEST)), older.pins());
        assertEquals(List.of("shop-0", "blog-0"), older.running(), "the rest of the heartbeat is intact");
    }

    @Test
    void anAbsentIdentityIsNotWritten() {

        final String plain = json.writeValueAsString(new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST));
        assertEquals(pinText(SHOP_IMAGE, SHOP_DIGEST, ""), plain, "the form an older peer writes");
        final String marked = json.writeValueAsString(Msg.ImagePin.of(SHOP_IMAGE, SHOP_DIGEST, SHOP_UUID));
        assertTrue(marked.endsWith(SHOP_IDENTITY_TEXT + "}"), marked);
    }

    @Test
    void theConstructorOfTwoComponentsIsKept() {

        final Msg.ImagePin pin = new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST);
        assertNull(pin.identity());
        assertEquals(new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST, null), pin);
        assertEquals(SHOP_DIGEST, pin.digest());
        assertEquals(SHOP_IMAGE, pin.image());
    }

    @Test
    void aBlankOrMalformedIdentityReadsAsAbsent() {

        final Msg.ImagePin plain = new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST);
        assertEquals(plain, new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST, " "), "blank");
        assertEquals(plain, new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST, ""), "empty");
        assertEquals(plain, new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST, "../x"), "a path");
        assertEquals(plain, new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST, "Shop"), "uppercase");
        assertEquals(plain, new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST, Instance.LEGACY_MARK), "the agent's pre-upgrade mark");
        assertEquals(plain, new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST, "x".repeat(Instance.STATE_IDENTITY_MAX_LENGTH + 1)), "too long");
        assertEquals("platform:gdown", new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST, "platform:gdown").identity(), "a platform identity is an identity");
    }

    @Test
    void oneBadPinNeverDropsTheReport() {

        final String text = "{\"t\":\"state\",\"running\":[\"shop-0\",\"blog-0\"],\"ready\":[],\"pins\":{"
                + "\"shop\":" + pinText(SHOP_IMAGE, SHOP_DIGEST, SHOP_IDENTITY_TEXT) + ","
                + "\"blog\":" + pinText(BLOG_IMAGE, BLOG_DIGEST, "," + IDENTITY_KEY + ":\"Bad/Identity\"") + "},"
                + "\"purged\":[\"" + SHOP_UUID + "\"]}";
        final Msg.State read = readState(text);
        assertEquals(new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST, SHOP_UUID), read.pins().get(SHOP), "the good pin is intact");
        assertEquals(new Msg.ImagePin(BLOG_IMAGE, BLOG_DIGEST), read.pins().get(BLOG), "the bad identity reads as absent");
        assertEquals(List.of("shop-0", "blog-0"), read.running());
        assertEquals(List.of(SHOP_UUID), read.purged());
    }

    @Test
    void theWriterRefusesAMalformedIdentity() {

        final String path = "a/b";
        assertThrows(IllegalArgumentException.class, () -> Msg.ImagePin.of(SHOP_IMAGE, SHOP_DIGEST, path), "a path separator");
        final String legacy = Instance.LEGACY_MARK + "-1734600000";
        assertThrows(IllegalArgumentException.class, () -> Msg.ImagePin.of(SHOP_IMAGE, SHOP_DIGEST, legacy), "a retired pre-upgrade uid");
        assertNull(Msg.ImagePin.of(SHOP_IMAGE, SHOP_DIGEST, null).identity(), "a replica without identity");
        assertNull(Msg.ImagePin.of(SHOP_IMAGE, SHOP_DIGEST, " ").identity(), "blank is absent, as for Instance.withIdentity");
        assertEquals(new Msg.ImagePin(SHOP_IMAGE, SHOP_DIGEST, SHOP_UUID), Msg.ImagePin.of(SHOP_IMAGE, SHOP_DIGEST, SHOP_UUID));
    }

    @Test
    void aClusterPinWithIdentityTravelsInTheDesiredState() {

        final Map<String, Msg.ImagePin> pins = new LinkedHashMap<>();
        pins.put(SHOP, Msg.ImagePin.of(SHOP_IMAGE, SHOP_DIGEST, SHOP_UUID));
        pins.put(BLOG, new Msg.ImagePin(BLOG_IMAGE, BLOG_DIGEST));
        final String text = json.writeValueAsString(desired(pins));
        assertEquals(desired(pins), json.readValue(text, Msg.class));
        final PreviousMsg.Desired older = assertInstanceOf(PreviousMsg.Desired.class, LENIENT.readValue(text, PreviousMsg.class));
        assertEquals(new PreviousImagePin(SHOP_IMAGE, SHOP_DIGEST), older.pins().get(SHOP), "an older agent reads the cluster pin and ignores the identity");
        assertEquals("lab", older.envName());
    }

    /**
     * An image pin as a peer built before round 70 reads it.
     *
     * @param image  image string
     * @param digest manifest digest
     * @author David CABILLIC
     */
    record PreviousImagePin(String image, String digest) {
    }

    /** The agent protocol, reduced to its pins, as an agent or a control-plane built before round 70 reads it. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes({@JsonSubTypes.Type(value = PreviousMsg.Desired.class, name = "desired"), @JsonSubTypes.Type(value = PreviousMsg.State.class, name = "state")})
    sealed interface PreviousMsg {

        /**
         * The former desired state, reduced.
         *
         * @param envName environment
         * @param pins    cluster pins
         */
        record Desired(String envName, Map<String, PreviousImagePin> pins) implements PreviousMsg {
        }

        /**
         * The former state, reduced.
         *
         * @param running running instances
         * @param pins    pins resolved by the node
         */
        record State(List<String> running, Map<String, PreviousImagePin> pins) implements PreviousMsg {
        }
    }
}
