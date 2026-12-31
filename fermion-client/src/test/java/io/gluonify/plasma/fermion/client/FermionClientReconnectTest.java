package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.fermion.FermionMsg;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * A task that spans a reconnection, against the fake fermion: its heartbeats and its result go through the connection the client holds now,
 * not the one its command came on, and a resent command of a task still running here does not start it again.
 *
 * @author David CABILLIC
 */
@QuarkusTest
class FermionClientReconnectTest {

    @Inject
    FermionClient client;

    @Inject
    ObjectMapper mapper;

    static void await(final String what, final BooleanSupplier condition) {

        Waits.until(what, condition, Duration.ofSeconds(20));
    }

    @BeforeEach
    void connected() {

        FakeFermionServer.accepting = true;
        await("client connected", () -> client.isConnected() && !FakeFermionServer.OPEN.isEmpty());
        Waits.stable(FakeFermionServer.FRAMES::size, Duration.ofMillis(300), Duration.ofSeconds(10));
        FakeFermionServer.FRAMES.clear();
    }

    @AfterEach
    void released() {

        TestBeans.Wait.GATE.countDown();
        FakeFermionServer.accepting = true;
    }

    private static <T extends FermionMsg> List<T> received(final Class<T> type, final int fromSession) {

        return FakeFermionServer.FRAMES.stream().filter(f -> f.session() >= fromSession).map(FakeFermionServer.Frame::msg).filter(type::isInstance)
                .map(type::cast).toList();
    }

    private static FermionMsg.Command waiting(final String correlationId, final String taskId) {

        return new FermionMsg.Command(correlationId, "g1", "WAIT", Map.of(), "Task_Wait", taskId);
    }

    @Test
    void theAnswerToAPingOfARealConnectionReachesTheClient() {

        client.startWorkflow("w", "c-ping", Map.of());
        await("a ping sent after the start is answered", () -> client.startsInDoubt() == 0);
        assertTrue(client.isConnected());
    }

    @Test
    void aResultProducedDuringAnOutageArrivesAfterTheReconnection() throws Exception {

        final CountDownLatch gate = new CountDownLatch(1);
        final CountDownLatch ended = new CountDownLatch(1);
        TestBeans.Wait.GATE = gate;
        TestBeans.Wait.ENDED = ended;
        FakeFermionServer.send(mapper, waiting("r1", "t-outage"));
        await("the task beats", () -> received(FermionMsg.Progress.class, 0).stream().anyMatch(p -> "t-outage".equals(p.taskId())));
        FakeFermionServer.accepting = false;
        FakeFermionServer.dropAll();
        await("client notices the cut", () -> !client.isConnected());
        gate.countDown();
        assertTrue(ended.await(10, TimeUnit.SECONDS), "the task ends during the outage");
        final int session = FakeFermionServer.sessions + 1;
        FakeFermionServer.accepting = true;
        await("the result after the reconnection", () -> received(FermionMsg.Result.class, session).stream().anyMatch(r -> "t-outage".equals(r.taskId())));
        final FermionMsg.Result result = received(FermionMsg.Result.class, session).getFirst();
        assertTrue(result.success());
        assertEquals("r1", result.correlationId());
        assertEquals("Task_Wait", result.stepId());
        final List<FermionMsg> order = FakeFermionServer.FRAMES.stream().filter(f -> f.session() >= session).map(FakeFermionServer.Frame::msg).toList();
        assertTrue(order.indexOf(result) > order.stream().filter(FermionMsg.Hello.class::isInstance).findFirst().map(order::indexOf).orElseThrow(),
                "the result follows the hello");
    }

    @Test
    void aRunningTaskBeatsOnTheNewConnectionRightAfterTheHello() {

        TestBeans.Wait.GATE = new CountDownLatch(1);
        FakeFermionServer.send(mapper, waiting("r2", "t-beat"));
        await("the task beats", () -> received(FermionMsg.Progress.class, 0).stream().anyMatch(p -> "t-beat".equals(p.taskId())));
        final int before = FakeFermionServer.sessions;
        FakeFermionServer.dropAll();
        await("new session", () -> FakeFermionServer.sessions > before && client.isConnected());
        final int session = FakeFermionServer.sessions;
        await("a heartbeat on the new connection", () -> received(FermionMsg.Progress.class, session).stream().anyMatch(p -> "t-beat".equals(p.taskId())));
        final FermionMsg.Progress beat = received(FermionMsg.Progress.class, session).getFirst();
        assertEquals("r2", beat.correlationId());
        assertEquals("Task_Wait", beat.stepId());
        TestBeans.Wait.GATE.countDown();
        await("the result on the new connection", () -> received(FermionMsg.Result.class, session).stream().anyMatch(r -> "t-beat".equals(r.taskId())));
    }

    @Test
    void aResentCommandOfATaskStillRunningHereDoesNotRunItTwice() {

        TestBeans.Wait.GATE = new CountDownLatch(1);
        TestBeans.Wait.RUNS.remove("t-twice");
        FakeFermionServer.send(mapper, waiting("r3", "t-twice"));
        await("the task runs", () -> TestBeans.Wait.RUNS.containsKey("t-twice"));
        FakeFermionServer.send(mapper, waiting("r3", "t-twice"));
        await("the resend is answered by a heartbeat", () -> received(FermionMsg.Progress.class, 0).stream().anyMatch(p -> "t-twice".equals(p.taskId())));
        TestBeans.Wait.GATE.countDown();
        await("one result", () -> received(FermionMsg.Result.class, 0).stream().anyMatch(r -> "t-twice".equals(r.taskId())));
        Waits.holds("a single result", () -> received(FermionMsg.Result.class, 0).size() == 1, Duration.ofMillis(500));
        assertEquals(1, TestBeans.Wait.RUNS.get("t-twice").get(), "the handler ran once");
    }

    @Test
    void anErrorWithoutAnInstanceThatFermionDoesNotFollowByACloseCostsOneReconnection() {

        final int before = FakeFermionServer.sessions;
        FakeFermionServer.dropAll();
        await("a connection fermion said nothing on", () -> FakeFermionServer.sessions > before && client.isConnected());
        final int silent = FakeFermionServer.sessions;
        FakeFermionServer.send(mapper, new FermionMsg.Error(null, "unknown workflow"));
        await("the next one", () -> FakeFermionServer.sessions > silent && client.isConnected());
        TestBeans.Wait.GATE = new CountDownLatch(0);
        FakeFermionServer.send(mapper, waiting("r4", "t-after"));
        await("a result goes out", () -> !received(FermionMsg.Result.class, silent + 1).isEmpty());
        assertEquals(List.of("t-after"), received(FermionMsg.Result.class, silent + 1).stream().map(FermionMsg.Result::taskId).toList(), "the new connection takes the results");
        assertEquals(silent + 1, FakeFermionServer.sessions, "one reconnection, no more");
    }

    @Test
    void aStartSentBeforeTheSignInIsRefusedArrivesOnTheNextConnection() {

        final int before = FakeFermionServer.sessions;
        FakeFermionServer.dropAll();
        await("a connection fermion said nothing on", () -> FakeFermionServer.sessions > before && client.isConnected());
        final int silent = FakeFermionServer.sessions;
        client.startWorkflow("w", "s-refused", Map.of());
        await("the start arrives", () -> !received(FermionMsg.Start.class, silent).isEmpty());
        FakeFermionServer.send(mapper, new FermionMsg.Error(null, "the name is taken", null, "SIGN_IN_REFUSED"));
        await("the start arrives again", () -> !received(FermionMsg.Start.class, silent + 1).isEmpty());
        assertEquals(List.of("s-refused"), received(FermionMsg.Start.class, silent + 1).stream().map(FermionMsg.Start::correlationId).toList());
    }
}
