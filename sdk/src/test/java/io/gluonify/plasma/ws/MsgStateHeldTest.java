package io.gluonify.plasma.ws;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code held} field of {@link Msg.State}: the fixtures {@code ws/state-held.json} (new agent) and {@code ws/state-previous.json} (an agent built before
 * the field), the round trip, and the reading of each shape by the other side's older code.
 *
 * @author David CABILLIC
 */
class MsgStateHeldTest {

    private static final String HELD_INSTANCE = "conf-0";

    private final JsonMapper json = JsonMapper.builder().build();

    private static String fixture(final String name) throws IOException {

        try (InputStream in = MsgStateHeldTest.class.getResourceAsStream("/ws/" + name + ".json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void theHeldFixtureIsWrittenBackByteForByte() throws IOException {

        final String text = fixture("state-held");
        final Msg msg = json.readValue(text, Msg.class);
        assertEquals(text, json.writeValueAsString(msg) + "\n");
    }

    @Test
    void heldNamesTheCauseOfEachHeldInstance() throws IOException {

        final Msg.State state = assertInstanceOf(Msg.State.class, json.readValue(fixture("state-held"), Msg.class));
        assertEquals(Map.of(HELD_INSTANCE, Msg.HELD_EXIT_78), state.held());
        assertEquals("exit-78", Msg.HELD_EXIT_78);
    }

    @Test
    void aStateFromAPreviousAgentReadsWithNothingHeld() throws IOException {

        final Msg.State state = assertInstanceOf(Msg.State.class, json.readValue(fixture("state-previous"), Msg.class));
        assertTrue(state.held().isEmpty());
        assertEquals("exited with status 78", state.failures().get(HELD_INSTANCE));
        assertEquals(0.4, state.startups().get("shop-0").total());
        assertEquals("v3", state.host().x86Level());
    }

    @Test
    void theOldestStateShapeStillReads() {

        final Msg.State state = assertInstanceOf(Msg.State.class, json.readValue("{\"t\":\"state\",\"running\":[],\"ready\":[]}", Msg.class));
        assertTrue(state.held().isEmpty());
        assertTrue(state.pins().isEmpty());
    }

    @Test
    void aNewWriterOnlyAddsTheHeldField() throws IOException {

        final String previous = fixture("state-previous");
        final Msg msg = json.readValue(previous, Msg.class);
        assertEquals(previous.strip().replaceFirst("}$", ",\"held\":{}}"), json.writeValueAsString(msg));
    }

    @Test
    void nullHeldReadsAsEmpty() {

        final Msg.State state = assertInstanceOf(Msg.State.class, json.readValue("{\"t\":\"state\",\"running\":[],\"ready\":[],\"held\":null}", Msg.class));
        assertTrue(state.held().isEmpty());
        assertTrue(new Msg.State(List.of(), List.of(), Map.of(), Map.of(), Map.of(), null, Map.of(), Map.of(), null).held().isEmpty());
    }

    @Test
    void theCompatibilityConstructorsHoldNothing() {

        assertTrue(new Msg.State(List.of(), List.of(), Map.of(), Map.of(), Map.of(), null, Map.of(), Map.of()).held().isEmpty());
        assertTrue(new Msg.State(List.of(), List.of(), Map.of(), Map.of(), Map.of(), null, Map.of()).held().isEmpty());
        assertTrue(new Msg.State(List.of(), List.of()).held().isEmpty());
    }

    @Test
    void heldCannotBeChangedAfterConstruction() {

        final Map<String, String> source = new HashMap<>(Map.of(HELD_INSTANCE, Msg.HELD_EXIT_78));
        final Msg.State state = new Msg.State(List.of(), List.of(), Map.of(), Map.of(), Map.of(), null, Map.of(), Map.of(), source);
        source.clear();
        assertEquals(Map.of(HELD_INSTANCE, Msg.HELD_EXIT_78), state.held());
        final Map<String, String> held = state.held();
        assertThrows(UnsupportedOperationException.class, held::clear);
    }

    @Test
    void anOlderControlPlaneReadsTheNewStateAndIgnoresHeld() throws IOException {

        // Higgs and Strange read Msg with the Quarkus mapper, whose quarkus.jackson.fail-on-unknown-properties defaults to false.
        final JsonMapper quarkusLike = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        final PreviousMsg.State state = assertInstanceOf(PreviousMsg.State.class, quarkusLike.readValue(fixture("state-held"), PreviousMsg.class));
        assertEquals(List.of("shop-0"), state.running());
        assertEquals("exited with status 78", state.failures().get(HELD_INSTANCE));
        assertTrue(state.pins().isEmpty());
    }

    /** The agent protocol as a control-plane built before {@code held} reads it. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes(@JsonSubTypes.Type(value = PreviousMsg.State.class, name = "state"))
    sealed interface PreviousMsg {

        /**
         * The former state, with its eight components.
         *
         * @param running     running instances
         * @param ready       ready instances
         * @param generations generations
         * @param metrics     measurements
         * @param failures    failure texts
         * @param host        host
         * @param startups    startup times
         * @param pins        image digests
         */
        record State(List<String> running, List<String> ready, Map<String, Long> generations, Map<String, Double> metrics, Map<String, String> failures,
                     Msg.Host host, Map<String, Msg.Startup> startups, Map<String, Msg.ImagePin> pins) implements PreviousMsg {
        }
    }
}
