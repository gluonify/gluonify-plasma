package io.gluonify.plasma.fermion.client;

import static io.gluonify.plasma.fermion.client.PlainFermionFixtures.config;
import static io.gluonify.plasma.fermion.client.PlainFermionFixtures.instance;
import static org.junit.jupiter.api.Assertions.*;

import io.gluonify.plasma.fermion.FermionMsg;
import io.quarkus.websockets.next.WebSocketClientConnection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** The channel's client side without a server: frames in, answers out, heartbeats and progress events, cancellation, and the refusals of unusable frames. */
class FermionClientEndpointPlainGapsTest {
    final ObjectMapper mapper = JsonMapper.builder().build();
    final PlainFermionFixtures.Link link = new PlainFermionFixtures.Link("c-1");
    final List<SkillHandler> handlers = new ArrayList<>();
    final PlainFermionFixtures.Link[] next = {link};
    final FermionClient client = PlainFermionFixtures.client(Map.of("url", Optional.of("ws://localhost:1")), next, new CopyOnWriteArrayList<>(), mapper, () -> "tok");

    /** A handler that runs {@code body}. */
    static SkillHandler handler(final String action, final Body body) {
        return new SkillHandler() {
            @Override
            public String action() {
                return action;
            }

            @Override
            public Map<String, Object> handle(final TaskContext context) throws Exception {
                return body.run(context);
            }
        };
    }

    @FunctionalInterface
    interface Body {
        Map<String, Object> run(TaskContext context) throws Exception;
    }

    FermionClientEndpoint endpoint(final Duration heartbeat, final SkillHandler... skills) {
        final FermionClientEndpoint e = new FermionClientEndpoint();
        final SkillHandlerRegistry registry = new SkillHandlerRegistry();
        registry.handlers = instance(List.of(skills));
        registry.index();
        e.registry = registry;
        e.client = client;
        e.mapper = mapper;
        e.config = config(Map.of("heartbeatInterval", heartbeat));
        if (!client.isConnected()) {
            client.connect();
            link.sent.clear();
        }
        return e;
    }

    /** Runs a command: no immediate answer, its result goes out through the client's connection. */
    FermionMsg.Result ran(final FermionClientEndpoint e, final String frame) {
        assertNull(e.onMessage(frame, link.connection()), "a result goes through the client, not as the answer");
        return results().getLast();
    }

    /** The results sent on the link, in order. */
    List<FermionMsg.Result> results() {
        return sent(FermionMsg.Result.class);
    }

    <T extends FermionMsg> List<T> sent(final Class<T> type) {
        return link.sent.stream().map(f -> mapper.readValue(f, FermionMsg.class)).filter(type::isInstance).map(type::cast).toList();
    }

    String command(final String action, final String stepId) throws Exception {
        return mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", action, Map.of("k", "v"), stepId));
    }

    /** The answer to the frame just read: sent on its connection by the client, not returned. */
    FermionMsg.Result answer(final String returned) throws Exception {
        assertNull(returned);
        return assertInstanceOf(FermionMsg.Result.class, mapper.readValue(link.sent.getLast(), FermionMsg.class));
    }

    // --- frames that are not commands ---

    @Test
    void anUnreadableFrameIsDroppedWithoutAnAnswer() {
        final FermionClientEndpoint e = endpoint(Duration.ZERO);
        assertNull(e.onMessage("not json", link.connection()));
        assertNull(e.onMessage("{\"type\":\"unknown-type\"}", link.connection()));
    }

    @Test
    void errorsAndDoneFramesReachTheCallbacks() throws Exception {
        final FermionClientEndpoint e = endpoint(Duration.ZERO);
        final List<String> seen = new CopyOnWriteArrayList<>();
        client.onWorkflowError((id, message) -> seen.add("error " + id + " " + message));
        client.onWorkflowDone((id, payload) -> seen.add("done " + id + " " + payload));
        assertNull(e.onMessage(mapper.writeValueAsString(new FermionMsg.Error("c-9", "workflow missing")), link.connection()));
        assertNull(e.onMessage(mapper.writeValueAsString(new FermionMsg.Done("c-9", null, "w", Map.of("n", 1))), link.connection()));
        assertEquals(List.of("error c-9 workflow missing", "done c-9 {n=1}"), seen);
    }

    @Test
    void theRunOfTheExecutionReachesTheMessageCallbacks() throws Exception {
        final FermionClientEndpoint e = endpoint(Duration.ZERO);
        final List<String> seen = new CopyOnWriteArrayList<>();
        client.onWorkflowErrorMessage(error -> seen.add("error " + error.correlationId() + " " + error.executionId()));
        client.onWorkflowDoneMessage(done -> seen.add("done " + done.correlationId() + " " + done.executionId()));
        assertNull(e.onMessage(mapper.writeValueAsString(new FermionMsg.Error("c-9", "abandoned", "run-1")), link.connection()));
        assertNull(e.onMessage(mapper.writeValueAsString(new FermionMsg.Done("c-9", null, "w", Map.of(), "run-2")), link.connection()));
        assertEquals(List.of("error c-9 run-1", "done c-9 run-2"), seen);
    }

    @Test
    void framesThatOnlyANodeSendsAreIgnored() throws Exception {
        final FermionClientEndpoint e = endpoint(Duration.ZERO);
        for (final FermionMsg unexpected : List.<FermionMsg>of(new FermionMsg.Auth("t"), new FermionMsg.Start("w", "c", null, Map.of(), null),
                FermionMsg.Result.ok(new FermionMsg.Command("c", null, "a", Map.of(), null), Map.of()), FermionMsg.Progress.of(new FermionMsg.Command("c", null, "a", Map.of(), null), null))) {
            assertNull(e.onMessage(mapper.writeValueAsString(unexpected), link.connection()), unexpected.getClass().getSimpleName());
        }
    }

    // --- commands ---

    @Test
    void aCommandIsRunAndAnsweredWithItsVariables() throws Exception {
        final FermionClientEndpoint e = endpoint(Duration.ZERO, handler("ECHO", c -> Map.of("echo", c.getString("k"))));
        final FermionMsg.Result r = ran(e, command("ECHO", "Task_1"));
        assertTrue(r.success());
        assertEquals(Map.of("echo", "v"), r.payload());
        assertEquals("Task_1", r.stepId());
    }

    @Test
    void theTaskEntryOfACommandReachesTheHandler() throws Exception {
        final List<String> entries = new CopyOnWriteArrayList<>();
        final FermionClientEndpoint e = endpoint(Duration.ZERO, handler("ECHO", c -> {
            entries.add(String.valueOf(c.taskId()));
            return Map.of();
        }));
        final String withEntry = mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "ECHO", Map.of(), "Task_1", "task-1"));
        assertTrue(ran(e, withEntry).success());
        assertTrue(ran(e, command("ECHO", "Task_1")).success());
        assertEquals(List.of("task-1", "null"), entries, "a fermion before taskId gives none");
    }

    @Test
    void aCommandWithoutHandlerFailsWithNoHandler() throws Exception {
        final FermionMsg.Result r = ran(endpoint(Duration.ZERO), command("UNKNOWN", null));
        assertFalse(r.success());
        assertEquals("NO_HANDLER", r.errorKind());
        assertTrue(r.error().contains("No handler for action UNKNOWN"), r.error());
    }

    @Test
    void failuresCarryTheirKindOrTheirTypeWhenTheyHaveNoMessage() throws Exception {
        final FermionClientEndpoint e = endpoint(Duration.ZERO,
                handler("KIND", c -> {
                    throw new SkillFailureException("STORAGE", "disk is gone");
                }),
                handler("PLAIN", c -> {
                    throw new java.io.IOException("plain failure");
                }),
                handler("SILENT", c -> {
                    throw new IllegalStateException();
                }));
        final FermionMsg.Result kind = ran(e, command("KIND", null));
        assertEquals("STORAGE", kind.errorKind());
        assertEquals("disk is gone", kind.error());
        final FermionMsg.Result plain = ran(e, command("PLAIN", null));
        assertNull(plain.errorKind());
        assertEquals("plain failure", plain.error());
        final FermionMsg.Result silent = ran(e, command("SILENT", null));
        assertEquals("java.lang.IllegalStateException", silent.error(), "no message: the exception type tells what happened");
    }

    // --- progress events and heartbeats ---

    @Test
    void progressEventsAreSentWhileTheConnectionIsOpenAndDroppedOtherwise() throws Exception {
        final FermionClientEndpoint e = endpoint(Duration.ZERO, handler("WORK", c -> {
            c.progress(Map.of("phase", "one"));
            link.open = false;
            c.progress(Map.of("phase", "dropped: closed"));
            link.open = true;
            link.sendFailures = 1;
            c.progress(Map.of("phase", "dropped: send failed"));
            c.progress(Map.of("phase", "two"));
            return Map.of();
        }));
        assertTrue(ran(e, command("WORK", null)).success());
        final List<Object> phases = sent(FermionMsg.Progress.class).stream().map(p -> p.data().get("phase")).toList();
        assertEquals(List.of("one", "two"), phases);
    }

    @Test
    void withoutAConnectionProgressIsDroppedAndTheResultQueued() throws Exception {
        final FermionClientEndpoint e = endpoint(Duration.ZERO, handler("WORK", c -> {
            c.progress(Map.of("phase", "nowhere"));
            return Map.of("done", true);
        }));
        link.open = false;
        assertNull(e.onMessage(command("WORK", null), link.connection()));
        assertTrue(link.sent.isEmpty());
        assertEquals(1, client.queuedResultCount(), "kept for the next connection");
    }

    @Test
    void aRunningTaskSendsHeartbeatsEvenWhenOneSendFails() throws Exception {
        final CountDownLatch beats = new CountDownLatch(2);
        final FermionClientEndpoint e = endpoint(Duration.ofMillis(20), handler("LONG", c -> {
            assertTrue(beats.await(30, TimeUnit.SECONDS), "two heartbeats arrive while the task runs");
            return Map.of();
        }));
        link.sendFailures = 1;
        link.onSend = s -> beats.countDown();
        assertTrue(ran(e, command("LONG", null)).success());
        assertEquals(link.sent.size() - 1, sent(FermionMsg.Progress.class).size(), "heartbeats, then the result");
    }

    @Test
    void noHeartbeatIsScheduledForAnInvalidIntervalOrWithoutConnection() throws Exception {
        for (final Duration every : new Duration[]{Duration.ZERO, Duration.ofSeconds(-1)}) {
            final FermionClientEndpoint e = endpoint(every, handler("QUICK", c -> Map.of()));
            assertTrue(ran(e, command("QUICK", null)).success());
        }
        final FermionClientEndpoint noConnection = endpoint(Duration.ofMillis(10), handler("QUICK", c -> Map.of()));
        link.open = false;
        assertNull(noConnection.onMessage(command("QUICK", null), link.connection()));
        assertTrue(sent(FermionMsg.Progress.class).isEmpty());
        assertEquals(1, client.queuedResultCount());
    }

    // --- cancellation ---

    @Test
    void aCancelOfATaskThatDoesNotRunHereIsAcknowledgedAsInterrupted() throws Exception {
        final FermionClientEndpoint e = endpoint(Duration.ZERO);
        final FermionMsg.Result byInstance = answer(e.onMessage(mapper.writeValueAsString(new FermionMsg.Cancel("c-1", null, "A", "deleted", false)), link.connection()));
        assertFalse(byInstance.success());
        assertEquals(FermionMsg.Cancel.INTERRUPTED, byInstance.errorKind());
        assertEquals("deleted", byInstance.error());
        final FermionMsg.Result byStep = answer(e.onMessage(mapper.writeValueAsString(new FermionMsg.Cancel("c-1", "Task_9", "A", "gone", true)), link.connection()));
        assertEquals("Task_9", byStep.stepId());
    }

    @Test
    void anAcknowledgementWaitsUntilTheMessageBeingHandedOverIsWhole() throws Exception {
        final FermionClientEndpoint e = endpoint(Duration.ZERO);
        final String cancel = mapper.writeValueAsString(new FermionMsg.Cancel("c-1", null, "A", "deleted", false));
        final CountDownLatch cutting = new CountDownLatch(1);
        final CountDownLatch whole = new CountDownLatch(1);
        link.onSend = frame -> {
            if (frame.contains("beat")) {
                cutting.countDown();
                hold(whole);
            }
        };
        final Thread beat = new Thread(() -> client.sendProgress("{\"beat\":1}"));
        beat.start();
        assertTrue(cutting.await(10, TimeUnit.SECONDS));
        final Thread reader = new Thread(() -> e.onMessage(cancel, link.connection()));
        reader.start();
        Waits.until("the acknowledgement waits, or left", () -> reader.getState() == Thread.State.BLOCKED && handingOver(reader) || !reader.isAlive(), Duration.ofSeconds(10));
        assertEquals(1, link.sent.size(), "nothing between two frames of a message");
        whole.countDown();
        reader.join(10_000);
        beat.join(10_000);
        assertEquals(2, link.sent.size());
    }

    private static boolean handingOver(final Thread thread) {
        return List.of(thread.getStackTrace()).stream().anyMatch(call -> "sendBounded".equals(call.getMethodName()));
    }

    private static void hold(final CountDownLatch latch) {
        try {
            latch.await(20, TimeUnit.SECONDS);
        }
        catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void anAcknowledgementWhoseSendFailedIsNamed() throws Exception {
        final FermionClientEndpoint e = endpoint(Duration.ZERO);
        link.sendFailures = 1;
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            assertNull(e.onMessage(mapper.writeValueAsString(new FermionMsg.Cancel("c-1", null, "A", "deleted", false)), link.connection()));
            assertEquals(1, warnings.with("result-unknown correlationId=c-1").size());
        }
        assertEquals(List.of(), results());
        assertEquals(0, client.queuedResultCount(), "fermion may have received it");
    }

    @Test
    void aCancelReachesTheRunningHandlerByStepOrByInstanceAndAFailingHandlerIsContained() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch cancelled = new CountDownLatch(2);
        final SkillHandler blocking = new SkillHandler() {
            @Override
            public String action() {
                return "BLOCK";
            }

            @Override
            public Map<String, Object> handle(final TaskContext context) throws Exception {
                running.countDown();
                assertTrue(cancelled.await(30, TimeUnit.SECONDS));
                return Map.of();
            }

            @Override
            public void onCancel(final TaskContext context, final FermionMsg.Cancel cancel) {
                cancelled.countDown();
                if (cancelled.getCount() == 0) {
                    throw new IllegalStateException("handler broke while cancelling");
                }
            }
        };
        final FermionClientEndpoint e = endpoint(Duration.ZERO, blocking);
        final Thread task = new Thread(() -> {
            try {
                e.onMessage(command("BLOCK", "Task_B"), link.connection());
            }
            catch (final Exception ex) {
                throw new IllegalStateException(ex);
            }
        });
        task.start();
        assertTrue(running.await(30, TimeUnit.SECONDS));
        assertNull(e.onMessage(mapper.writeValueAsString(new FermionMsg.Cancel("c-1", "Task_B", "BLOCK", "stop", true)), link.connection()), "passed to the handler: no answer of its own");
        assertNull(e.onMessage(mapper.writeValueAsString(new FermionMsg.Cancel("c-1", null, "BLOCK", "stop", false)), link.connection()), "found by instance; its failure is only logged");
        task.join(30_000);
        assertFalse(task.isAlive());
    }

    // --- task entry (taskId) ---

    /** A handler whose tasks run until their {@code id} is released, and that records which task each cancel reached. */
    static final class Holding implements SkillHandler {
        final CountDownLatch started;
        final Map<String, CountDownLatch> releases = new ConcurrentHashMap<>();
        final Map<String, CountDownLatch> begun = new ConcurrentHashMap<>();
        final List<String> cancelled = new CopyOnWriteArrayList<>();

        Holding(final int tasks) {
            started = new CountDownLatch(tasks);
        }

        CountDownLatch release(final String id) {
            return releases.computeIfAbsent(id, _ -> new CountDownLatch(1));
        }

        CountDownLatch begun(final String id) {
            return begun.computeIfAbsent(id, _ -> new CountDownLatch(1));
        }

        @Override
        public String action() {
            return "HOLD";
        }

        @Override
        public Map<String, Object> handle(final TaskContext context) throws Exception {
            final CountDownLatch release = release(context.getString("id"));
            begun(context.getString("id")).countDown();
            started.countDown();
            assertTrue(release.await(30, TimeUnit.SECONDS), "released by the test");
            return Map.of();
        }

        @Override
        public void onCancel(final TaskContext context, final FermionMsg.Cancel cancel) {
            cancelled.add(context.get("id") + "<-" + cancel.taskId());
        }
    }

    String held(final String id, final String taskId) throws Exception {
        return mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "HOLD", Map.of("id", id), "Task_T", taskId));
    }

    String cancelOf(final String taskId) throws Exception {
        return mapper.writeValueAsString(new FermionMsg.Cancel("c-1", "Task_T", "HOLD", "superseded", false, taskId));
    }

    /** Runs {@code frame} on its own thread, as the concurrent endpoint does (its result goes out on the link). */
    Thread onThread(final FermionClientEndpoint e, final String frame) {
        final Thread t = new Thread(() -> e.onMessage(frame, link.connection()));
        t.start();
        return t;
    }

    @Test
    void resultsAndHeartbeatsEchoTheTaskEntryOfTheCommand() throws Exception {
        final CountDownLatch frames = new CountDownLatch(3);
        final FermionClientEndpoint e = endpoint(Duration.ofMillis(10), handler("WORK", c -> {
            c.progress(Map.of("phase", "gate"));
            assertTrue(frames.await(30, TimeUnit.SECONDS), "an event and heartbeats arrive while the task runs");
            return Map.of("done", true);
        }), handler("KIND", c -> {
            throw new SkillFailureException("STORAGE", "disk is gone");
        }));
        link.onSend = s -> frames.countDown();
        final String work = mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "WORK", Map.of(), "Task_W", "task-1"));
        final FermionMsg.Result done = ran(e, work);
        assertTrue(done.success());
        assertEquals("task-1", done.taskId());
        for (final FermionMsg.Progress frame : sent(FermionMsg.Progress.class)) {
            assertEquals("task-1", frame.taskId(), frame.toString());
        }
        final String kind = mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "KIND", Map.of(), "Task_K", "task-2"));
        assertEquals("task-2", ran(e, kind).taskId());
        final String unknown = mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "NONE", Map.of(), "Task_N", "task-3"));
        assertEquals("task-3", ran(e, unknown).taskId(), "the refusal of an unknown action too");
        assertNull(ran(e, command("KIND", "Task_K")).taskId(), "nothing to echo from a fermion before taskId");
    }

    @Test
    void aCancelNamingAnEntryStopsThatEntryOnlyAndAnUnknownEntryIsAcknowledgedWithItsId() throws Exception {
        final Holding holding = new Holding(2);
        final FermionClientEndpoint e = endpoint(Duration.ZERO, holding);
        final Thread old = onThread(e, held("t-old", "t-old"));
        final Thread fresh = onThread(e, held("t-new", "t-new"));
        assertTrue(holding.started.await(30, TimeUnit.SECONDS));
        assertNull(e.onMessage(cancelOf("t-old"), link.connection()), "passed to the handler of that entry");
        assertEquals(List.of("t-old<-t-old"), holding.cancelled, "the other entry of the same step keeps running");
        final FermionMsg.Result ack = answer(e.onMessage(cancelOf("t-gone"), link.connection()));
        assertEquals(FermionMsg.Cancel.INTERRUPTED, ack.errorKind());
        assertEquals("t-gone", ack.taskId(), "the acknowledgement names the entry fermion asked to stop");
        assertEquals("Task_T", ack.stepId());
        assertEquals(1, holding.cancelled.size(), "an entry that does not run here stops nothing else");
        holding.release("t-old").countDown();
        holding.release("t-new").countDown();
        old.join(30_000);
        fresh.join(30_000);
        final List<String> echoed = results().stream().map(FermionMsg.Result::taskId).sorted().toList();
        assertEquals(List.of("t-gone", "t-new", "t-old"), echoed);
    }

    @Test
    void aCancelWithoutEntryStillFindsATaskStartedWithOne() throws Exception {
        final Holding holding = new Holding(1);
        final FermionClientEndpoint e = endpoint(Duration.ZERO, holding);
        final Thread task = onThread(e, held("a", "t-1"));
        assertTrue(holding.started.await(30, TimeUnit.SECONDS));
        assertNull(e.onMessage(cancelOf(null), link.connection()), "a fermion that sends taskId on commands only");
        assertNull(e.onMessage(mapper.writeValueAsString(new FermionMsg.Cancel("c-1", null, "HOLD", "deleted", false)), link.connection()), "by instance");
        assertEquals(List.of("a<-null", "a<-null"), holding.cancelled);
        holding.release("a").countDown();
        task.join(30_000);
        assertEquals(1, results().size());
    }

    @Test
    void aCancelNamingAnEntryFindsATaskStartedWithoutOneByItsStep() throws Exception {
        final Holding holding = new Holding(1);
        final FermionClientEndpoint e = endpoint(Duration.ZERO, holding);
        final Thread task = onThread(e, held("a", null));
        assertTrue(holding.started.await(30, TimeUnit.SECONDS));
        assertNull(e.onMessage(cancelOf("t-1"), link.connection()), "the command came before fermion named its entries");
        assertEquals(List.of("a<-t-1"), holding.cancelled);
        holding.release("a").countDown();
        task.join(30_000);
        assertEquals(1, results().size());
    }

    @Test
    void theEndOfOneTaskLeavesAnotherOfTheSameStepFindable() throws Exception {
        final Holding holding = new Holding(2);
        final FermionClientEndpoint e = endpoint(Duration.ZERO, holding);
        final Thread first = onThread(e, held("a", null));
        assertTrue(holding.begun("a").await(30, TimeUnit.SECONDS));
        final Thread later = onThread(e, held("b", null));
        assertTrue(holding.started.await(30, TimeUnit.SECONDS), "both tasks run under the same instance and step");
        holding.release("a").countDown();
        first.join(30_000);
        assertNull(e.onMessage(cancelOf(null), link.connection()), "the end of the first task did not forget the second");
        assertEquals(List.of("b<-null"), holding.cancelled);
        holding.release("b").countDown();
        later.join(30_000);
        assertEquals(2, results().size());
    }

    // --- a task that spans a reconnection ---

    /** Cuts the link: the client sees no connection, and its next attempt opens {@code second}. */
    void cutTo(final PlainFermionFixtures.Link second) {
        link.open = false;
        next[0] = second;
    }

    List<FermionMsg> frames(final PlainFermionFixtures.Link on) {
        return on.sent.stream().map(f -> mapper.readValue(f, FermionMsg.class)).toList();
    }

    @Test
    void theResultOfATaskThatEndsDuringAnOutageFollowsTheNextHello() throws Exception {
        final Holding holding = new Holding(1);
        final FermionClientEndpoint e = endpoint(Duration.ZERO, holding);
        final Thread task = onThread(e, held("a", "t-1"));
        assertTrue(holding.started.await(30, TimeUnit.SECONDS));
        final PlainFermionFixtures.Link second = new PlainFermionFixtures.Link("c-2");
        cutTo(second);
        holding.release("a").countDown();
        task.join(30_000);
        assertEquals(1, client.queuedResultCount(), "the task ended while disconnected");
        assertTrue(results().isEmpty(), "nothing on the closed connection");
        client.connect();
        final List<FermionMsg> order = frames(second);
        assertInstanceOf(FermionMsg.Auth.class, order.get(0));
        assertInstanceOf(FermionMsg.Hello.class, order.get(1));
        assertEquals("t-1", assertInstanceOf(FermionMsg.Result.class, order.get(2)).taskId());
        assertEquals(3, order.size(), "the task no longer runs: no heartbeat");
        assertEquals(0, client.queuedResultCount());
    }

    @Test
    void aTaskStillRunningBeatsOnceRightAfterTheHelloThenAnswersOnTheNewConnection() throws Exception {
        final Holding holding = new Holding(1);
        final FermionClientEndpoint e = endpoint(Duration.ZERO, holding);
        final Thread task = onThread(e, held("a", "t-1"));
        assertTrue(holding.started.await(30, TimeUnit.SECONDS));
        final PlainFermionFixtures.Link second = new PlainFermionFixtures.Link("c-2");
        cutTo(second);
        client.connect();
        final List<FermionMsg> order = frames(second);
        assertEquals(3, order.size(), "auth, hello, one heartbeat");
        final FermionMsg.Progress beat = assertInstanceOf(FermionMsg.Progress.class, order.get(2));
        assertEquals("t-1", beat.taskId());
        assertEquals("Task_T", beat.stepId());
        holding.release("a").countDown();
        task.join(30_000);
        assertEquals("t-1", assertInstanceOf(FermionMsg.Result.class, frames(second).getLast()).taskId());
        assertTrue(link.sent.isEmpty(), "nothing on the connection the command came on");
    }

    @Test
    void aHeartbeatGoesToTheConnectionHeldNow() throws Exception {
        final CountDownLatch beatOnSecond = new CountDownLatch(1);
        final PlainFermionFixtures.Link second = new PlainFermionFixtures.Link("c-2");
        second.onSend = f -> {
            if (f.contains("progress")) {
                beatOnSecond.countDown();
            }
        };
        final Holding holding = new Holding(1);
        final FermionClientEndpoint e = endpoint(Duration.ofMillis(20), holding);
        final Thread task = onThread(e, held("a", "t-1"));
        assertTrue(holding.started.await(30, TimeUnit.SECONDS));
        cutTo(second);
        client.connect();
        assertTrue(beatOnSecond.await(30, TimeUnit.SECONDS));
        holding.release("a").countDown();
        task.join(30_000);
        assertEquals("t-1", assertInstanceOf(FermionMsg.Result.class, frames(second).getLast()).taskId());
    }

    @Test
    void aResentCommandOfAnEntryRunningHereIsAnsweredByAHeartbeatAndNotRunAgain() throws Exception {
        final Holding holding = new Holding(1);
        final FermionClientEndpoint e = endpoint(Duration.ZERO, holding);
        final Thread task = onThread(e, held("a", "t-1"));
        assertTrue(holding.started.await(30, TimeUnit.SECONDS));
        assertNull(e.onMessage(held("a", "t-1"), link.connection()), "not started: the running one answers");
        final List<FermionMsg.Progress> beats = sent(FermionMsg.Progress.class);
        assertEquals(1, beats.size());
        assertEquals("t-1", beats.getFirst().taskId());
        holding.release("a").countDown();
        task.join(30_000);
        assertEquals(1, results().size(), "one run, one result");
    }

    @Test
    void aResentCommandWhoseResultIsQueuedIsNotRunAgainButOneWithoutEntryIs() throws Exception {
        final List<String> runs = new CopyOnWriteArrayList<>();
        final FermionClientEndpoint e = endpoint(Duration.ZERO, handler("ECHO", c -> {
            runs.add(String.valueOf(c.taskId()));
            return Map.of();
        }));
        final String withEntry = mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "ECHO", Map.of(), "Task_1", "t-q"));
        cutTo(new PlainFermionFixtures.Link("c-2"));
        assertNull(e.onMessage(withEntry, link.connection()));
        assertNull(e.onMessage(withEntry, link.connection()), "its result waits for the hello");
        assertEquals(List.of("t-q"), runs);
        assertNull(e.onMessage(command("ECHO", "Task_1"), link.connection()));
        assertNull(e.onMessage(command("ECHO", "Task_1"), link.connection()));
        assertEquals(List.of("t-q", "null", "null"), runs, "without taskId a resend cannot be told from a new entry");
        assertEquals(3, client.queuedResultCount());
    }

    @Test
    void aResentCommandOfAnEntryThatAlreadySucceededIsAnsweredWithTheSameResult() throws Exception {
        final List<String> runs = new CopyOnWriteArrayList<>();
        final FermionClientEndpoint e = endpoint(Duration.ZERO, handler("ECHO", c -> {
            runs.add(c.taskId());
            return Map.of("n", runs.size());
        }));
        final String withEntry = mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "ECHO", Map.of(), "Task_1", "t-done"));
        final FermionMsg.Result first = ran(e, withEntry);
        assertTrue(first.success());
        final PlainFermionFixtures.Link second = new PlainFermionFixtures.Link("c-2");
        cutTo(second);
        client.connect();
        assertNull(e.onMessage(withEntry, link.connection()), "the result was sent but fermion resends after the reconnection");
        assertEquals(List.of("t-done"), runs, "not run again");
        final FermionMsg.Result again = assertInstanceOf(FermionMsg.Result.class, frames(second).getLast());
        assertEquals(first, again, "the same result, sent again on the connection held now");
    }

    @Test
    void aCommandOfAnEntryWhoseLastResultFailedIsARetryAndRuns() throws Exception {
        final List<String> runs = new CopyOnWriteArrayList<>();
        final FermionClientEndpoint e = endpoint(Duration.ZERO, handler("FLAKY", c -> {
            runs.add(c.taskId());
            if (runs.size() == 1) {
                throw new SkillFailureException("STORAGE", "disk is gone");
            }
            return Map.of();
        }));
        final String withEntry = mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "FLAKY", Map.of(), "Task_1", "t-retry"));
        assertFalse(ran(e, withEntry).success());
        assertTrue(ran(e, withEntry).success(), "the retry ran");
        assertEquals(List.of("t-retry", "t-retry"), runs);
        assertNull(e.onMessage(withEntry, link.connection()));
        assertEquals(2, runs.size(), "once it succeeded, a resend is answered, not run");
        assertEquals(3, results().size());
    }

    @Test
    void theFailureOfATaskThatRunsAgainIsNotSentOnceMoreWhenItsConnectionEnds() throws Exception {
        final List<Integer> waiting = new CopyOnWriteArrayList<>();
        final FermionClientEndpoint e = endpoint(Duration.ZERO, handler("FLAKY", c -> {
            if (results().isEmpty()) {
                throw new SkillFailureException("STORAGE", "disk is gone");
            }
            client.heard(link.connection(), new FermionMsg.Error(null, "over", null, "CONNECTION_ENDED"));
            waiting.add(client.queuedResultCount());
            return Map.of();
        }));
        final String withEntry = mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "FLAKY", Map.of(), "Task_1", "t-again"));
        assertFalse(ran(e, withEntry).success());
        assertNull(e.onMessage(withEntry, link.connection()));
        assertEquals(List.of(0), waiting, "the former failure would end the run in progress");
        assertEquals(1, client.queuedResultCount(), "the new result waits");
    }

    @Test
    void aFailedTaskIsReleasedBeforeItsResultGoesOut() throws Exception {
        final List<String> during = new CopyOnWriteArrayList<>();
        final String retry = mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "ECHO", Map.of(), "Task_1", "t-f"));
        final FermionClientEndpoint e = endpoint(Duration.ZERO, handler("FAIL", c -> {
            throw new SkillFailureException("STORAGE", "disk is gone");
        }), handler("ECHO", c -> {
            during.add("retry ran");
            return Map.of();
        }));
        link.onSend = f -> {
            if (f.contains("disk is gone") && during.isEmpty()) {
                e.onMessage(retry, link.connection());
            }
        };
        final String failing = mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "FAIL", Map.of(), "Task_1", "t-f"));
        assertNull(e.onMessage(failing, link.connection()));
        assertEquals(List.of("retry ran"), during, "a retry arriving while the failure is sent is not taken for a resend");
    }

    @Test
    void aCancelDuringTheOutageDropsTheQueuedResultAndIsAcknowledged() throws Exception {
        final FermionClientEndpoint e = endpoint(Duration.ZERO, handler("ECHO", c -> Map.of()));
        final PlainFermionFixtures.Link second = new PlainFermionFixtures.Link("c-2");
        cutTo(second);
        assertNull(e.onMessage(mapper.writeValueAsString(new FermionMsg.Command("c-1", "tx", "ECHO", Map.of(), "Task_T", "t-cancelled")), link.connection()));
        assertNull(e.onMessage(mapper.writeValueAsString(new FermionMsg.Command("c-2", "tx", "ECHO", Map.of(), "Task_T", "t-kept")), link.connection()));
        assertEquals(2, client.queuedResultCount());
        assertNull(e.onMessage(cancelOf("t-cancelled"), link.connection()));
        assertEquals(2, client.queuedResultCount(), "fermion no longer waits for the result, but for the acknowledgement");
        client.connect();
        final List<String> replayed = frames(second).stream().filter(FermionMsg.Result.class::isInstance).map(FermionMsg.Result.class::cast)
                .map(result -> result.taskId() + ":" + result.errorKind()).toList();
        assertEquals(List.of("t-kept:null", "t-cancelled:" + FermionMsg.Cancel.INTERRUPTED), replayed);
    }

    // --- the channel's own events ---

    @Test
    void closingTheChannelTellsTheClientAndAnErrorIsOnlyLogged() {
        final FermionClientEndpoint e = endpoint(Duration.ZERO);
        final WebSocketClientConnection closed = link.connection();
        assertDoesNotThrow(() -> e.onClose(closed));
        final IllegalStateException error = new IllegalStateException("socket error");
        assertDoesNotThrow(() -> e.onError(error));
    }
}
