package io.gluonify.plasma.ws;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code expected} and {@code copies} fields of {@link Msg.Store}: the fixtures {@code ws/desired-store-expected.json} (new control-plane) and
 * {@code ws/desired-store-previous.json} (one built before the fields), each read by the other side.
 *
 * @author David CABILLIC
 */
class MsgStoreTest {

    private static final String PREVIOUS = "desired-store-previous";
    private static final String EXPECTED = "desired-store-expected";
    private static final String FIRST = "http://10.0.0.2:20001";
    private static final String SECOND = "http://10.0.0.3:20001";
    private static final String TOKEN = "made-up";

    private final JsonMapper json = JsonMapper.builder().build();

    private static String fixture(final String name) throws IOException {

        try (InputStream in = MsgStoreTest.class.getResourceAsStream("/ws/" + name + ".json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private Msg.Store store(final String name) throws IOException {

        return assertInstanceOf(Msg.Desired.class, json.readValue(fixture(name), Msg.class)).store();
    }

    @Test
    void theTwoArgumentConstructorKnowsNoExpectedNode() {

        final Msg.Store store = new Msg.Store(List.of(FIRST), TOKEN);
        assertEquals(List.of(FIRST), store.urls());
        assertEquals(TOKEN, store.token());
        assertNull(store.expected());
        assertNull(store.copies());
        assertEquals("{\"urls\":[\"" + FIRST + "\"],\"token\":\"" + TOKEN + "\"}", json.writeValueAsString(store));
    }

    @Test
    void aMessageOfAnOlderControlPlaneReadsWithBothFieldsNull() throws IOException {

        assertEquals(new Msg.Store(List.of(FIRST, SECOND), TOKEN), store(PREVIOUS));
    }

    @Test
    void theExpectedNodesAreRead() throws IOException {

        final Msg.Store store = store(EXPECTED);
        assertEquals(List.of(FIRST, SECOND), store.urls());
        assertEquals(2, store.copies());
        assertEquals(List.of(new Msg.StoreNode(FIRST, FIRST, true), new Msg.StoreNode(SECOND, "http://10.0.0.3:20000", false),
                new Msg.StoreNode("http://10.0.0.4:20001", null, null)), store.expected());
    }

    @Test
    void bothFixturesAreWrittenBackByteForByte() throws IOException {

        for (final String name : List.of(PREVIOUS, EXPECTED)) {
            final String text = fixture(name);
            assertEquals(text, json.writeValueAsString(json.readValue(text, Msg.class)) + "\n", name);
        }
    }

    @Test
    void anExplicitNullIsReadAsAnAbsentField() {

        assertEquals(new Msg.StoreNode(FIRST, FIRST, null),
                json.readValue("{\"url\":\"" + FIRST + "\",\"rank\":\"" + FIRST + "\",\"filled\":null}", Msg.StoreNode.class));
        assertEquals(new Msg.Store(List.of(), null), json.readValue("{\"urls\":[],\"token\":null,\"expected\":null,\"copies\":null}", Msg.Store.class));
    }

    @Test
    void anEmptyListIsNotTheSameAsNoAnswer() {

        final Msg.Store none = json.readValue(json.writeValueAsString(new Msg.Store(List.of(), null, List.of(), 2)), Msg.Store.class);
        assertTrue(none.expected().isEmpty());
        assertEquals(2, none.copies());
    }

    @Test
    void anOlderAgentReadsTheNewMessageAndIgnoresTheFields() throws IOException {

        // Higgs and Strange read Msg with the Quarkus mapper, whose quarkus.jackson.fail-on-unknown-properties defaults to false.
        final JsonMapper quarkusLike = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        final PreviousMsg.Desired desired = assertInstanceOf(PreviousMsg.Desired.class, quarkusLike.readValue(fixture(EXPECTED), PreviousMsg.class));
        assertEquals(new PreviousMsg.Store(List.of(FIRST, SECOND), TOKEN), desired.store());
    }

    /** The control-plane's message as an agent built before the two fields reads it. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes(@JsonSubTypes.Type(value = PreviousMsg.Desired.class, name = "desired"))
    sealed interface PreviousMsg {

        /**
         * The former store, with its two components.
         *
         * @param urls  Ready storage nodes
         * @param token Access token
         */
        record Store(List<String> urls, String token) {
        }

        /**
         * The part of the desired state this test reads.
         *
         * @param store Storage nodes
         */
        record Desired(Store store) implements PreviousMsg {
        }
    }
}
