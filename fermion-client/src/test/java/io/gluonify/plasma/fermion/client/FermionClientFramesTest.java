package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.gluonify.plasma.fermion.FermionMsg;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

/**
 * Messages over 65,536 bytes, against a server with fermion's limits: 50 MB for a message, 65,536 bytes for a frame, past which it cuts the connection.
 *
 * @author David CABILLIC
 */
@QuarkusTest
class FermionClientFramesTest {

    private static final int MANY = 60;

    private static final int LARGE = 1_400_000;

    @Inject
    FermionClient client;

    @Inject
    ObjectMapper mapper;

    @BeforeEach
    void connected() {

        FakeFermionServer.accepting = true;
        FakeFermionServer.dropAll();
        final int before = FakeFermionServer.sessions;
        Waits.until("a new connection", () -> FakeFermionServer.sessions > before && client.isConnected(), Duration.ofSeconds(20));
        Waits.stable(FakeFermionServer.FRAMES::size, Duration.ofMillis(300), Duration.ofSeconds(10));
        FakeFermionServer.FRAMES.clear();
    }

    private static <T extends FermionMsg> List<T> received(final Class<T> type) {

        return FakeFermionServer.FRAMES.stream().map(FakeFermionServer.Frame::msg).filter(type::isInstance).map(type::cast).toList();
    }

    private static void await(final String what, final Class<? extends FermionMsg> type, final int count) {

        Waits.until(what, () -> received(type).size() >= count, Duration.ofSeconds(20));
    }

    private void end(final String taskId, final String text) {

        final FermionMsg.Result result = FermionMsg.Result.ok(new FermionMsg.Command("c-" + taskId, null, "A", Map.of(), "S", taskId), Map.of("text", text));
        client.sendResult(result, mapper.writeValueAsString(result));
    }

    @ParameterizedTest
    @ValueSource(ints = {60_000, 70_000, 200_000, 3_000_000})
    void aLargeResultArrivesWithoutLosingTheConnection(final int size) {

        final int session = FakeFermionServer.sessions;
        final String text = "x\u20ac".repeat(size / 4);
        end("t-" + size, text);
        await("the result", FermionMsg.Result.class, 1);
        assertEquals(text, received(FermionMsg.Result.class).getFirst().payload().get("text"));
        assertEquals(session, FakeFermionServer.sessions);
    }

    @ParameterizedTest
    @ValueSource(ints = {70_000, 200_000})
    void aLargeStartArrivesWithoutLosingTheConnection(final int size) {

        final int session = FakeFermionServer.sessions;
        final String text = "x".repeat(size);
        client.startWorkflow("w", "s-" + size, Map.of("text", text));
        await("the start", FermionMsg.Start.class, 1);
        assertEquals(text, received(FermionMsg.Start.class).getFirst().payload().get("text"));
        assertEquals(session, FakeFermionServer.sessions);
    }

    @Test
    void theAcknowledgementOfACancelIsSent() {

        FakeFermionServer.send(mapper, new FermionMsg.Cancel("c-gone", "S", "A", "deleted", false, "t-gone"));
        await("the acknowledgement", FermionMsg.Result.class, 1);
        assertEquals("t-gone", received(FermionMsg.Result.class).getFirst().taskId());
    }

    @Test
    void aSettingThatMakesFramesTooLargeIsAWarning() {

        try (CapturedWarnings warnings = new CapturedWarnings(FrameLimit.class)) {
            FrameLimit.check(Optional.empty());
            FrameLimit.check(Optional.of(FrameLimit.BYTES));
            assertEquals(List.of(), warnings.with("frame-limit"));
            FrameLimit.check(Optional.of(4_194_304));
            assertEquals(1, warnings.with("client.max-frame-size=4194304: a message over 65536 bytes").size());
        }
    }

    @Test
    void manyLargeResultsDoNotStopTheConnection() {

        final String text = "x".repeat(LARGE);
        IntStream.range(0, MANY).forEach(i -> end("t-many-" + i, text));
        await("every result", FermionMsg.Result.class, MANY);
        assertEquals(MANY, received(FermionMsg.Result.class).size());
    }

    @Test
    void manyLargeCommandsDoNotStopTheConnection() {

        final String text = "x".repeat(LARGE);
        for (int i = 0; i < MANY; i++) {
            FakeFermionServer.send(mapper, new FermionMsg.Command("c-in-" + i, "g1", "NONE", Map.of("text", text), "S", "t-in-" + i));
        }
        await("an answer to each", FermionMsg.Result.class, MANY);
        assertEquals(MANY, received(FermionMsg.Result.class).size());
    }

    @Test
    void aFrameOfAnotherThreadDoesNotCutAMessageInTwo() {

        final int session = FakeFermionServer.sessions;
        final String text = "x".repeat(LARGE);
        final String beat = mapper.writeValueAsString(FermionMsg.Progress.of(new FermionMsg.Command("c-beat", null, "A", Map.of(), "S", "t-beat"), null));
        final Thread beats = Thread.ofPlatform().start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                client.sendProgress(beat);
            }
        });
        try {
            IntStream.range(0, 5).forEach(i -> end("t-beside-" + i, text));
        }
        finally {
            beats.interrupt();
        }
        await("every result", FermionMsg.Result.class, 5);
        assertEquals(session, FakeFermionServer.sessions, "the connection holds");
    }
}
