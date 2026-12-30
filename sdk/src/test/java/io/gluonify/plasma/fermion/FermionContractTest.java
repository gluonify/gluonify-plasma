package io.gluonify.plasma.fermion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The extensions E1 to E4 of the Fermion protocol: the shared fixtures ({@code fermion/*.json}, read byte for byte by the Python twin), the
 * round trip of the new records, and the masking of the new fields by a node that does not know them.
 *
 * @author David CABILLIC
 */
class FermionContractTest {

    private static final String RUN = "AGENT_RUN_L0_EDGE";
    private static final String TASK_ID = "5f0c9a52-3d7e-4b1e-9a43-2b8c1d0e7f61";
    private static final String EXECUTION_ID = "0b6f2c1e-8d44-4c7a-b1f9-6a2e5d3c9b80";

    private final JsonMapper json = JsonMapper.builder().build();

    private static String fixture(final String name) throws IOException {

        return resource("/fermion/" + name + ".json");
    }

    /**
     * The frame with a {@code code}, apart from the shared fixtures: the Python and Rust kits compare that directory with theirs, and do not know the field yet.
     */
    private static String errorCode() throws IOException {

        return resource("/fermion-java/error-code.json");
    }

    private static String resource(final String path) throws IOException {

        try (InputStream in = FermionContractTest.class.getResourceAsStream(path)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"auth", "hello", "hello-plain", "start", "command", "result", "result-interrupted", "progress", "progress-heartbeat",
            "done", "cancel", "error", "command-task-id", "done-execution-id", "error-execution-id", "result-task-id", "progress-task-id",
            "cancel-task-id"})
    void everyFixtureIsWrittenBackByteForByte(final String name) throws IOException {

        final String text = fixture(name);
        final FermionMsg msg = json.readValue(text, FermionMsg.class);
        assertEquals(text, json.writeValueAsString(msg) + "\n", name);
    }

    @Test
    void doneCarriesTheFinalStateOfTheWorkflow() throws IOException {

        final FermionMsg.Done done = assertInstanceOf(FermionMsg.Done.class, json.readValue(fixture("done"), FermionMsg.class));
        assertEquals("q-1", done.correlationId());
        assertEquals("ask-question", done.workflow());
        assertEquals("8080", done.payload().get("answer"));
        assertTrue(new FermionMsg.Done("c", null, "w", null).payload().isEmpty());
        assertFalse(json.writeValueAsString(new FermionMsg.Done("c", null, "w", null)).contains("globalTransactionId"));
    }

    @Test
    void commandCarriesTheTaskEntryWhenFermionSendsIt() throws IOException {

        final FermionMsg.Command command = assertInstanceOf(FermionMsg.Command.class, json.readValue(fixture("command-task-id"), FermionMsg.class));
        assertEquals(TASK_ID, command.taskId());
        assertEquals("Task_Run", command.stepId());
        assertEquals(command, json.readValue(json.writeValueAsString(command), FermionMsg.class), "round trip");
    }

    @Test
    void commandWithoutTaskEntryReadsAsNullAndWritesItsFormerJson() throws IOException {

        final FermionMsg.Command old = assertInstanceOf(FermionMsg.Command.class, json.readValue(fixture("command"), FermionMsg.class));
        assertNull(old.taskId(), "a fermion before taskId sends none");
        assertEquals(old, new FermionMsg.Command("c-1", "run-7", RUN, old.payload(), "Task_Run"), "the five-argument constructor");
        assertNull(new FermionMsg.Command("c", null, RUN, null).taskId(), "the four-argument constructor");
        assertTrue(new FermionMsg.Command("c", null, RUN, null).payload().isEmpty());
        assertEquals("{\"t\":\"command\",\"correlationId\":\"c\",\"action\":\"" + RUN + "\",\"payload\":{},\"stepId\":\"s\"}",
                json.writeValueAsString(new FermionMsg.Command("c", null, RUN, Map.of(), "s", null)), "a null taskId is left out");
    }

    @Test
    void resultProgressAndCancelCarryTheTaskEntryWhenTheSenderEchoesIt() throws IOException {

        final FermionMsg.Result result = assertInstanceOf(FermionMsg.Result.class, json.readValue(fixture("result-task-id"), FermionMsg.class));
        assertEquals(TASK_ID, result.taskId());
        assertEquals("Task_Run", result.stepId());
        final FermionMsg.Progress progress = assertInstanceOf(FermionMsg.Progress.class, json.readValue(fixture("progress-task-id"), FermionMsg.class));
        assertEquals(TASK_ID, progress.taskId());
        assertEquals(Map.of("phase", "gate"), progress.data());
        final FermionMsg.Cancel cancel = assertInstanceOf(FermionMsg.Cancel.class, json.readValue(fixture("cancel-task-id"), FermionMsg.class));
        assertEquals(TASK_ID, cancel.taskId());
        assertFalse(cancel.resumable());
        assertEquals(cancel, json.readValue(json.writeValueAsString(cancel), FermionMsg.class), "round trip");
    }

    @Test
    void resultProgressAndCancelWithoutTaskEntryReadAsNullAndWriteTheirFormerJson() throws IOException {

        final FermionMsg.Result result = assertInstanceOf(FermionMsg.Result.class, json.readValue(fixture("result"), FermionMsg.class));
        assertNull(result.taskId(), "a node before taskId echoes none");
        assertEquals(result, new FermionMsg.Result("c-1", "run-7", RUN, true, null, null, result.payload(), "Task_Run"), "the eight-argument constructor");
        assertNull(new FermionMsg.Result("c", null, RUN, true, null, null, null).taskId(), "the seven-argument constructor");
        final FermionMsg.Progress progress = assertInstanceOf(FermionMsg.Progress.class, json.readValue(fixture("progress"), FermionMsg.class));
        assertNull(progress.taskId());
        assertEquals(progress, new FermionMsg.Progress("c-1", "run-7", RUN, "Task_Run", "gate", progress.data()), "the six-argument constructor");
        final FermionMsg.Cancel cancel = assertInstanceOf(FermionMsg.Cancel.class, json.readValue(fixture("cancel"), FermionMsg.class));
        assertNull(cancel.taskId(), "a fermion before taskId sends none");
        assertEquals(cancel, new FermionMsg.Cancel("c-1", "Task_Run", RUN, "kill switch", true), "the five-argument constructor");
        assertEquals("{\"t\":\"result\",\"correlationId\":\"c\",\"action\":\"" + RUN + "\",\"success\":true,\"payload\":{},\"stepId\":\"s\"}",
                json.writeValueAsString(new FermionMsg.Result("c", null, RUN, true, null, null, null, "s", null)), "a null taskId is left out");
        assertEquals("{\"t\":\"progress\",\"correlationId\":\"c\",\"action\":\"" + RUN + "\",\"stepId\":\"s\"}",
                json.writeValueAsString(new FermionMsg.Progress("c", null, RUN, "s", null, null, null)));
        assertEquals("{\"t\":\"cancel\",\"correlationId\":\"c\",\"action\":\"" + RUN + "\",\"reason\":\"r\",\"resumable\":false}",
                json.writeValueAsString(new FermionMsg.Cancel("c", null, RUN, "r", false, null)));
    }

    @Test
    void theAnswersToACommandEchoItsTaskEntry() {

        final FermionMsg.Command command = new FermionMsg.Command("c", "g", RUN, Map.of(), "Task_Run", TASK_ID);
        assertEquals(TASK_ID, FermionMsg.Result.ok(command, Map.of()).taskId());
        assertEquals(TASK_ID, FermionMsg.Result.failure(command, "boom", "TRANSIENT").taskId());
        assertEquals(TASK_ID, FermionMsg.Progress.of(command, "beat").taskId());
        assertEquals(TASK_ID, FermionMsg.Progress.of(command, null, Map.of("phase", "gate")).taskId());
        final FermionMsg.Command former = new FermionMsg.Command("c", "g", RUN, Map.of(), "Task_Run");
        assertNull(FermionMsg.Result.ok(former, Map.of()).taskId(), "nothing to echo from a fermion before taskId");
        assertNull(FermionMsg.Progress.of(former, null).taskId());
        assertNull(FermionMsg.Result.ok("c", RUN, Map.of()).taskId());
        assertNull(FermionMsg.Result.failure("c", RUN, "boom", null).taskId());
    }

    @Test
    void theAcknowledgementOfACancelEchoesItsTaskEntry() {

        final FermionMsg.Result ack = FermionMsg.Result.interrupted(new FermionMsg.Cancel("c", "Task_Run", RUN, "superseded", false, TASK_ID));
        assertFalse(ack.success());
        assertEquals(FermionMsg.Cancel.INTERRUPTED, ack.errorKind());
        assertEquals("superseded", ack.error());
        assertEquals("Task_Run", ack.stepId());
        assertEquals(TASK_ID, ack.taskId());
        assertNull(FermionMsg.Result.interrupted(new FermionMsg.Cancel("c", null, RUN, "deleted", true)).taskId());
    }

    @Test
    void anEarlierPeerIgnoresTheEchoedTaskEntry() throws IOException {

        final EarlierMsg result = json.readValue(fixture("result-task-id"), EarlierMsg.class);
        assertEquals("Task_Run", assertInstanceOf(EarlierMsg.Result.class, result).stepId(), "a fermion before the echo reads the result");
        final EarlierMsg progress = json.readValue(fixture("progress-task-id"), EarlierMsg.class);
        assertEquals("gate", assertInstanceOf(EarlierMsg.Progress.class, progress).message());
        final EarlierMsg cancel = json.readValue(fixture("cancel-task-id"), EarlierMsg.class);
        assertEquals("Task_Run", assertInstanceOf(EarlierMsg.Cancel.class, cancel).stepId(), "a node before the echo stops the task by its step");
    }

    @Test
    void theEndOfAWorkflowCarriesItsRunWhenFermionSendsIt() throws IOException {

        final FermionMsg.Done done = assertInstanceOf(FermionMsg.Done.class, json.readValue(fixture("done-execution-id"), FermionMsg.class));
        assertEquals(EXECUTION_ID, done.executionId());
        assertEquals("8080", done.payload().get("answer"));
        final FermionMsg.Error error = assertInstanceOf(FermionMsg.Error.class, json.readValue(fixture("error-execution-id"), FermionMsg.class));
        assertEquals(EXECUTION_ID, error.executionId());
        assertEquals("workflow inactive", error.message());
    }

    @Test
    void theEndOfAWorkflowWithoutRunReadsAsNullAndWritesItsFormerJson() throws IOException {

        final FermionMsg.Done done = assertInstanceOf(FermionMsg.Done.class, json.readValue(fixture("done"), FermionMsg.class));
        assertNull(done.executionId(), "a fermion before executionId sends none");
        assertEquals(done, new FermionMsg.Done("q-1", "run-7", "ask-question", done.payload()), "the four-argument constructor");
        final FermionMsg.Error error = assertInstanceOf(FermionMsg.Error.class, json.readValue(fixture("error"), FermionMsg.class));
        assertNull(error.executionId());
        assertEquals(error, new FermionMsg.Error("q-1", "workflow inactive"), "the two-argument constructor");
        assertEquals("{\"t\":\"done\",\"correlationId\":\"c\",\"workflow\":\"w\",\"payload\":{}}",
                json.writeValueAsString(new FermionMsg.Done("c", null, "w", null, null)), "a null executionId is left out");
        assertEquals("{\"t\":\"error\",\"message\":\"bad token\"}", json.writeValueAsString(new FermionMsg.Error(null, "bad token", null)),
                "a connection refusal names no run");
    }

    @Test
    void theErrorThatEndsAConnectionSaysHow() throws IOException {

        final FermionMsg.Error error = assertInstanceOf(FermionMsg.Error.class, json.readValue(errorCode(), FermionMsg.class));
        assertEquals(errorCode(), json.writeValueAsString(error) + "\n", "written back byte for byte");
        assertEquals("SIGN_IN_REFUSED", error.code());
        assertNull(error.correlationId());
        final EarlierMsg.Error earlier = assertInstanceOf(EarlierMsg.Error.class, json.readValue(errorCode(), EarlierMsg.class));
        assertEquals("token refused", earlier.message(), "a node built before the code ignores it");
    }

    @Test
    void theErrorOfAnEarlierFermionHasNoCodeAndIsWrittenBackWithoutOne() throws IOException {

        for (final String former : List.of("{\"t\":\"error\",\"message\":\"token refused\"}", fixture("error").strip(), fixture("error-execution-id").strip())) {
            final FermionMsg.Error error = assertInstanceOf(FermionMsg.Error.class, json.readValue(former, FermionMsg.class));
            assertNull(error.code());
            assertEquals(former, json.writeValueAsString(error));
            assertEquals(error, new FermionMsg.Error(error.correlationId(), error.message(), error.executionId()), "the three-argument constructor");
        }
    }

    @Test
    void cancelSaysWhetherTheWorkIsResumable() throws IOException {

        final FermionMsg.Cancel cancel = assertInstanceOf(FermionMsg.Cancel.class, json.readValue(fixture("cancel"), FermionMsg.class));
        assertTrue(cancel.resumable());
        assertEquals("Task_Run", cancel.stepId());
        assertEquals("interrupted", FermionMsg.Cancel.INTERRUPTED);
        final FermionMsg.Result ack = assertInstanceOf(FermionMsg.Result.class, json.readValue(fixture("result-interrupted"), FermionMsg.class));
        assertEquals(FermionMsg.Cancel.INTERRUPTED, ack.errorKind());
    }

    @Test
    void progressKeepsItsFormerConstructorsAndDropsEmptyData() {

        final FermionMsg.Command command = new FermionMsg.Command("c", "g", RUN, Map.of(), "Task_Run");
        assertNull(FermionMsg.Progress.of(command, "beat").data());
        assertNull(FermionMsg.Progress.of(command, null, Map.of()).data(), "an empty event is a plain heartbeat");
        assertEquals(Map.of("phase", "gate"), FermionMsg.Progress.of(command, null, Map.of("phase", "gate")).data());
        assertNull(new FermionMsg.Progress("c", "g", RUN, "s", "m").data());
        assertFalse(json.writeValueAsString(FermionMsg.Progress.of(command, null)).contains("data"));
    }

    @Test
    void helloWithoutCapacityKeepsItsFormerJson() {

        final FermionMsg.Hello plain = new FermionMsg.Hello("a", "n", null, null, null);
        assertNull(plain.capacity());
        assertNull(new FermionMsg.Hello("a", "n", null, null, null, new NodeCapacity(null, null)).capacity(), "an empty capacity is no capacity");
        assertEquals("{\"t\":\"hello\",\"appId\":\"a\",\"nodeId\":\"n\",\"skills\":[],\"usedWorkflows\":[]}", json.writeValueAsString(plain));
    }

    @Test
    void helloCarriesTheMatrixVersionOnlyWhenAnnounced() {

        final FermionMsg.Hello announced = new FermionMsg.Hello("tracker", "0", null, null, null, null, " 0.9.5 ");
        assertEquals("0.9.5", announced.matrix());
        final String text = json.writeValueAsString(announced);
        assertEquals("{\"t\":\"hello\",\"appId\":\"tracker\",\"nodeId\":\"0\",\"skills\":[],\"usedWorkflows\":[],\"matrix\":\"0.9.5\"}", text);
        assertEquals(announced, json.readValue(text, FermionMsg.class), "round trip");
        assertNull(new FermionMsg.Hello("a", "n", null, null, null, null, "  ").matrix(), "a blank version is no announcement");
        assertNull(new FermionMsg.Hello("a", "n", null, null, null, null).matrix(), "the former constructor announces nothing");
        assertFalse(json.writeValueAsString(new FermionMsg.Hello("a", "n", null, null, null)).contains("matrix"), "the former JSON");
    }

    @Test
    void anOlderNodeHelloWithoutMatrixIsReadAndALaterFieldIsIgnored() throws IOException {

        final FermionMsg.Hello old = assertInstanceOf(FermionMsg.Hello.class, json.readValue(fixture("hello-plain"), FermionMsg.class));
        assertNull(old.matrix(), "a node built before the field announces nothing");
        final FermionMsg.Hello later = assertInstanceOf(FermionMsg.Hello.class,
                json.readValue("{\"t\":\"hello\",\"appId\":\"a\",\"nodeId\":\"n\",\"matrix\":\"1.0.0\",\"later\":{\"x\":1}}", FermionMsg.class));
        assertEquals("1.0.0", later.matrix());
    }

    @Test
    void anEarlierFermionIgnoresTheMatrixVersion() {

        final String text = json.writeValueAsString(new FermionMsg.Hello("tracker", "0", null, null, null, null, "0.9.5"));
        assertEquals("tracker", assertInstanceOf(EarlierMsg.Hello.class, json.readValue(text, EarlierMsg.class)).appId());
    }

    @Test
    void skillRequirementsAreSortedAndOptional() {

        final SkillDescriptor skill = new SkillDescriptor(RUN, List.of(), List.of(), List.of(), "PT12H", Map.of("model", 1, "heavy", 1));
        assertEquals(List.of("heavy", "model"), List.copyOf(skill.requires().keySet()));
        assertEquals(Map.of("heavy", 1, "model", 1), skill.requirements());
        final SkillDescriptor none = new SkillDescriptor(RUN, List.of(), List.of(), List.of(), null, Map.of());
        assertNull(none.requires());
        assertTrue(none.requirements().isEmpty());
        assertFalse(json.writeValueAsString(none).contains("requires"));
    }

    @Test
    void anEarlierNodeMasksTheNewFieldsAndRefusesOnlyTheNewFrames() throws IOException {

        final EarlierMsg progress = json.readValue(fixture("progress"), EarlierMsg.class);
        assertEquals("gate", assertInstanceOf(EarlierMsg.Progress.class, progress).message());
        final EarlierMsg hello = json.readValue(fixture("hello"), EarlierMsg.class);
        assertEquals("superposition", assertInstanceOf(EarlierMsg.Hello.class, hello).appId());
        final EarlierMsg command = json.readValue(fixture("command-task-id"), EarlierMsg.class);
        assertEquals("Task_Run", assertInstanceOf(EarlierMsg.Command.class, command).stepId(), "a node before taskId ignores it");
        final String done = fixture("done");
        assertThrows(JacksonException.class, () -> json.readValue(done, EarlierMsg.class), "an earlier node logs a read error and goes on");
    }

    /** The protocol as an earlier peer reads it: one record per frame, with only the fields it knew. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes({@JsonSubTypes.Type(value = EarlierMsg.Hello.class, name = "hello"), @JsonSubTypes.Type(value = EarlierMsg.Progress.class, name = "progress"),
            @JsonSubTypes.Type(value = EarlierMsg.Command.class, name = "command"), @JsonSubTypes.Type(value = EarlierMsg.Result.class, name = "result"),
            @JsonSubTypes.Type(value = EarlierMsg.Cancel.class, name = "cancel"),
            @JsonSubTypes.Type(value = EarlierMsg.Error.class, name = "error")})
    sealed interface EarlierMsg {

        /**
         * The former announcement.
         *
         * @param appId  application
         * @param nodeId node
         */
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Hello(String appId, String nodeId) implements EarlierMsg {
        }

        /**
         * The former heartbeat.
         *
         * @param correlationId instance
         * @param message       free text
         */
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Progress(String correlationId, String message) implements EarlierMsg {
        }

        /**
         * The refusal as a node built before {@code code} reads it.
         *
         * @param correlationId instance
         * @param message       why
         * @param executionId   run of the execution
         */
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Error(String correlationId, String message, String executionId) implements EarlierMsg {
        }

        /**
         * The order to run a task as a node built before {@code taskId} reads it.
         *
         * @param correlationId instance
         * @param stepId        step
         */
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Command(String correlationId, String stepId) implements EarlierMsg {
        }

        /**
         * The end of a task as a fermion built before the echoed {@code taskId} reads it.
         *
         * @param correlationId instance
         * @param success       whether the task succeeded
         * @param stepId        step
         */
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Result(String correlationId, boolean success, String stepId) implements EarlierMsg {
        }

        /**
         * The order to stop a task as a node built before the echoed {@code taskId} reads it.
         *
         * @param correlationId instance
         * @param stepId        step
         * @param resumable     whether the work may be resumed
         */
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Cancel(String correlationId, String stepId, boolean resumable) implements EarlierMsg {
        }
    }

    @Test
    void capacityParsesItsConfigurationForm() {

        final NodeCapacity capacity = NodeCapacity.of(Map.of("heavy", 1, "claude", 3), List.of("23:30-07:00", "sat,Sun 00:00-00:00"), null);
        assertEquals(List.of("claude", "heavy"), List.copyOf(capacity.slots().keySet()));
        assertEquals("23:30-07:00", capacity.closed().get(0).toString());
        assertEquals("SAT,SUN 00:00-00:00", capacity.closed().get(1).toString());
        assertEquals(NodeCapacity.Window.DEFAULT_ZONE, capacity.closed().get(0).zone());
        assertFalse(capacity.isEmpty());
        assertTrue(new NodeCapacity(Map.of(), List.of()).isEmpty());
        assertFalse(json.writeValueAsString(capacity).contains("empty"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"23:30", "7-8", "25:00-07:00", "XYZ 01:00-02:00", "23:30-07:00 extra"})
    void capacityRefusesAMalformedWindow(final String window) {

        final List<String> windows = List.of(window);
        final Map<String, Integer> slots = Map.of();
        assertThrows(IllegalArgumentException.class, () -> NodeCapacity.of(slots, windows, null), window);
    }

    @Test
    void capacityRefusesANegativeSlotAndAnUnknownZone() {

        final Map<String, Integer> negative = Map.of("heavy", -1);
        final List<String> none = List.of();
        final List<String> night = List.of("23:00-01:00");
        assertThrows(IllegalArgumentException.class, () -> NodeCapacity.of(negative, none, null));
        assertThrows(IllegalArgumentException.class, () -> NodeCapacity.of(Map.of(), night, "Mars/Olympus"));
        assertThrows(IllegalArgumentException.class, () -> NodeCapacity.Window.parse(null, null));
    }

    @Test
    void aWindowCrossingMidnightClosesBothEvenings() {

        final NodeCapacity.Window night = NodeCapacity.Window.parse("23:30-07:00", "UTC");
        assertTrue(night.contains(Instant.parse("2026-10-20T23:30:00Z")));
        assertTrue(night.contains(Instant.parse("2026-10-21T06:59:00Z")));
        assertFalse(night.contains(Instant.parse("2026-10-21T07:00:00Z")));
        assertFalse(night.contains(Instant.parse("2026-10-21T12:00:00Z")));
        assertFalse(night.contains(Instant.parse("2026-10-20T23:29:00Z")));
    }

    @Test
    void aWindowRestrictedToDaysStartsOnlyOnThem() {

        // 2026-10-26 is a Monday: the bench night starts at 00:00 that day.
        final NodeCapacity.Window bench = NodeCapacity.Window.parse("MON 00:00-06:00", "UTC");
        assertTrue(bench.contains(Instant.parse("2026-10-26T03:00:00Z")));
        assertFalse(bench.contains(Instant.parse("2026-10-27T03:00:00Z")));
        final NodeCapacity.Window weekendNight = NodeCapacity.Window.parse("SUN 22:00-02:00", "UTC");
        assertTrue(weekendNight.contains(Instant.parse("2026-10-26T01:00:00Z")), "the window started on Sunday evening");
        assertFalse(weekendNight.contains(Instant.parse("2026-10-27T01:00:00Z")));
        final NodeCapacity.Window wholeSaturday = NodeCapacity.Window.parse("SAT 00:00-00:00", "UTC");
        assertTrue(wholeSaturday.contains(Instant.parse("2026-10-24T12:00:00Z")));
        assertFalse(wholeSaturday.contains(Instant.parse("2026-10-25T12:00:00Z")));
    }

    @Test
    void aWindowUsesItsZone() {

        final NodeCapacity paris = NodeCapacity.of(Map.of(), List.of("23:30-07:00"), null);
        // 22:00 UTC is 00:00 in Paris on 2026-10-20 (summer time until 2026-10-25).
        assertTrue(paris.closedAt(Instant.parse("2026-10-20T22:00:00Z")));
        assertFalse(paris.closedAt(Instant.parse("2026-10-20T20:00:00Z")));
    }
}
