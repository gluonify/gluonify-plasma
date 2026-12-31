package io.gluonify.plasma.fermion.client;

import static io.gluonify.plasma.fermion.client.PlainFermionFixtures.instance;
import static org.junit.jupiter.api.Assertions.*;

import io.gluonify.plasma.fermion.FermionMsg;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** The Fermion client without a server: which URL it settles on, how it connects, queues, replays and reconnects, with every failure the network can bring. */
class FermionClientPlainGapsTest {
    static final String PROBE_URL = "GLUONIFY_SERVICE_FERMION_URL";
    static final List<String> CLOSED_ONCE = List.of("close");

    final ObjectMapper mapper = JsonMapper.builder().build();
    final PlainFermionFixtures.Link first = new PlainFermionFixtures.Link("c-1");
    final PlainFermionFixtures.Link[] next = {first};
    final List<String> connectorCalls = new CopyOnWriteArrayList<>();
    volatile String token = "tok";

    @AfterEach
    void clean() {
        System.clearProperty(PROBE_URL);
    }

    FermionClient client(final Map<String, Object> overrides) {
        return PlainFermionFixtures.client(overrides, next, connectorCalls, mapper, () -> token);
    }

    FermionClient active() {
        return client(Map.of("url", Optional.of("ws://localhost:1")));
    }

    // --- the URL ---

    @Test
    void theConfiguredUrlIsStrippedAndMakesTheClientActive() {
        final FermionClient c = client(Map.of("url", Optional.of("  ws://localhost:8090 ")));
        assertEquals(Optional.of("ws://localhost:8090"), c.url());
        assertTrue(c.isActive());
        assertSame(c.url(), c.url(), "resolved once");
    }

    @Test
    void aBlankUrlWithoutDiscoveryLeavesTheClientInactive() {
        assertTrue(client(Map.of("url", Optional.of("  "))).url().isEmpty());
        assertFalse(client(Map.of()).isActive());
        assertFalse(client(Map.of("url", Optional.of("ws://localhost:1"), "enabled", false)).isActive());
    }

    @Test
    void theUrlIsDiscoveredThroughTheServiceResolution() {
        System.setProperty(PROBE_URL, "https://fermion.example/");
        final FermionClient c = client(Map.of("discover", true));
        assertEquals(Optional.of("https://fermion.example"), c.url());
        assertTrue(c.isActive());
    }

    @Test
    void aDiscoveryFailureLeavesTheClientInactive() {
        System.setProperty(PROBE_URL, "ftp://not-http");
        final FermionClient c = client(Map.of("discover", true));
        assertTrue(c.url().isEmpty());
        assertFalse(c.isActive());
    }

    @Test
    void aPlaintextUrlToAPublicHostIsRefused() {
        final FermionClient c = client(Map.of("url", Optional.of("ws://fermion.example")));
        assertTrue(c.url().isEmpty());
        assertFalse(c.isActive());
    }

    // --- connection ---

    @Test
    void connectingSendsAuthThenHelloThenKeepsTheConnection() throws Exception {
        final FermionClient c = active();
        assertFalse(c.isConnected());
        c.connect();
        assertTrue(c.isConnected());
        assertEquals(2, first.sent.size());
        assertInstanceOf(FermionMsg.Auth.class, mapper.readValue(first.sent.get(0), FermionMsg.class));
        final FermionMsg.Hello hello = assertInstanceOf(FermionMsg.Hello.class, mapper.readValue(first.sent.get(1), FermionMsg.class));
        assertEquals("orders", hello.appId());
        assertEquals(List.of("get", "baseUri ws://localhost:1", "pathParam nodeId=orders-0", "destroy"), connectorCalls);
        assertEquals(1, c.connectorsCreated());
        c.connect();
        assertEquals(1, c.connectorsCreated(), "already connected: no new attempt");
    }

    @Test
    void theInternalRootIsTrustedForWssAndForTheHttpsAddressOfTheService() {
        assertTrue(FermionClient.secureUrl("wss://fermion:8601/"));
        assertTrue(FermionClient.secureUrl("https://127.0.0.1:31004"), "the platform names the service by its https address");
        assertFalse(FermionClient.secureUrl("ws://localhost:1"));
        assertFalse(FermionClient.secureUrl("http://10.0.0.5:8601"));
    }

    @Test
    void helloCarriesTheSelfUrlWithoutTrailingSlashes() {
        final FermionClient c = client(Map.of("url", Optional.of("ws://localhost:1"), "selfUrl", Optional.of("http://orders:8080//")));
        assertEquals("http://orders:8080/q/openapi", c.hello().openApiUrl());
        assertNull(client(Map.of("selfUrl", Optional.of("  "))).hello().openApiUrl());
        assertNull(client(Map.of()).hello().openApiUrl());
    }

    @Test
    void theHelloAnnouncesTheMatrixVersionWhenConfigured() {
        assertEquals("0.9.5", client(Map.of("matrix", Optional.of("0.9.5"))).hello().matrix());
        assertNull(client(Map.of()).hello().matrix(), "no version: the former hello");
        assertEquals("1.2.3", client(Map.of("matrix", Optional.of(" 01.2.3 "))).hello().matrix(), "the canonical form fermion records");
    }

    @Test
    void anUnfilteredPlaceholderOrAMalformedMatrixVersionIsNotAnnounced() {
        for (final String configured : List.of("@gluonify.matrix.version@", "${gluonify.matrix.version}", "1.2", "1.2.3-rc1", "[1.0.0,2.0.0)", "  ")) {
            assertNull(client(Map.of("matrix", Optional.of(configured))).hello().matrix(), configured);
        }
    }

    @Test
    void theMatrixVersionIsReadOnceAtStartUp() {
        final int[] reads = {0};
        final FermionClient c = client(Map.of("url", Optional.of("ws://localhost:1")));
        final FermionClientConfig counted = c.config;
        c.config = (FermionClientConfig) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{FermionClientConfig.class}, (p, m, a) -> {
            if (m.getName().equals("matrix")) {
                reads[0]++;
                return Optional.of("0.9.5");
            }
            return m.invoke(counted, a);
        });
        next[0] = null;
        c.onStart(null);
        assertEquals(1, reads[0], "read at start-up, even when the first connection fails");
        assertEquals("0.9.5", c.hello().matrix());
        assertEquals("0.9.5", c.hello().matrix());
        assertEquals(1, reads[0], "then remembered: one start-up line, whatever the reconnections");
    }

    @Test
    void withoutATokenProviderOrTokenNothingIsAttempted() {
        final FermionClient none = active();
        none.tokens = instance(List.of());
        none.connect();
        assertEquals(0, none.connectorsCreated());

        final FermionClient c = active();
        for (final String blank : new String[]{null, "", "  "}) {
            token = blank;
            c.connect();
        }
        assertEquals(0, c.connectorsCreated());
        assertFalse(c.isConnected());
    }

    @Test
    void aRefusedConnectionIsLoggedAndRetriedLater() {
        next[0] = null;
        final FermionClient c = active();
        c.connect();
        assertFalse(c.isConnected());
        assertEquals(1, c.connectorsCreated());
        assertEquals("destroy", connectorCalls.get(connectorCalls.size() - 1), "the connector is always released");
        next[0] = first;
        c.connect();
        assertTrue(c.isConnected());
        assertEquals(2, c.connectorsCreated(), "a new connector for each attempt");
    }

    @Test
    void theStartupEventConnectsAnActiveClientAndOnlyThat() {
        final FermionClient c = active();
        c.onStart(null);
        assertTrue(c.isConnected());
        final FermionClient off = client(Map.of());
        off.onStart(null);
        assertFalse(off.isConnected());
    }

    @Test
    void theStartupWarnsOfASettingThatMakesFramesFermionRefuses() {
        System.setProperty(FrameLimit.PROPERTY, "4194304");
        try (CapturedWarnings warnings = new CapturedWarnings(FrameLimit.class)) {
            active().onStart(null);
            assertEquals(1, warnings.with("frame-limit").size());
        }
        finally {
            System.clearProperty(FrameLimit.PROPERTY);
        }
    }

    // --- submitting workflows ---

    @Test
    void anInactiveClientCannotSubmit() {
        final FermionClient inactive = client(Map.of());
        final Map<String, Object> input = Map.of();
        assertThrows(FermionClientException.class, () -> inactive.startWorkflow("w", "c", input));
    }

    @Test
    void aWorkflowIsSentWhenConnectedAndQueuedWhenNot() throws Exception {
        final FermionClient c = active();
        c.startWorkflow("w1", "c1", Map.of("k", 1));
        assertEquals(1, c.pendingCount());
        c.connect();
        assertEquals(0, c.pendingCount(), "replayed on connection");
        assertEquals(3, first.sent.size());
        assertEquals("w1", assertInstanceOf(FermionMsg.Start.class, mapper.readValue(first.sent.get(2), FermionMsg.class)).workflow());
        c.startWorkflow("w2", "c2", "tx", Map.of(), "acme");
        assertEquals(4, first.sent.size());
        assertEquals("acme", assertInstanceOf(FermionMsg.Start.class, mapper.readValue(first.sent.get(3), FermionMsg.class)).organization());
    }

    @Test
    void afterASendThatFailsTheNextStartsWaitAndTheQueueIsBounded() {
        final FermionClient c = active();
        c.connect();
        first.sendFailures = 1;
        c.startWorkflow("w1", "c1", Map.of());
        assertEquals(0, c.pendingCount(), "fermion may have received it: a second one could run the workflow twice");
        c.startWorkflow("w2", "c2", Map.of());
        assertEquals(1, c.pendingCount(), "until the connection answers a ping");
        c.startWorkflow("w3", "c3", Map.of());
        assertEquals(2, c.pendingCount(), "while something waits, the order is kept: queued too");
        final FermionQueueFullException full = assertThrows(FermionQueueFullException.class, () -> c.startWorkflow("w4", "c4", Map.of()));
        assertNotNull(full.getMessage());
    }

    @Test
    void announcingTheUsageNeedsAConnectionAndSurvivesASendFailure() {
        final FermionClient c = active();
        c.announceUsage();
        assertTrue(first.sent.isEmpty(), "deferred to the next hello");
        c.connect();
        c.announceUsage();
        assertEquals(3, first.sent.size());
        first.sendFailures = 1;
        c.announceUsage();
        assertEquals(3, first.sent.size(), "the failure is logged, not thrown");
    }

    // --- callbacks ---

    @Test
    void workflowCallbacksAreCalledAndTheirFailuresContained() {
        final FermionClient c = active();
        c.fireWorkflowError(new FermionMsg.Error("c1", "nobody listens"));
        c.fireWorkflowDone(new FermionMsg.Done("c1", null, "w", Map.of()));
        final List<String> seen = new CopyOnWriteArrayList<>();
        c.onWorkflowError((id, message) -> seen.add(id + ":" + message));
        c.onWorkflowDone((id, payload) -> seen.add(id + "=" + payload));
        c.fireWorkflowError(new FermionMsg.Error("c2", "refused"));
        c.fireWorkflowDone(new FermionMsg.Done("c3", null, "w", Map.of("k", 1)));
        assertEquals(List.of("c2:refused", "c3={k=1}"), seen);
        c.onWorkflowError((id, message) -> {
            throw new IllegalStateException("sink broke");
        });
        c.onWorkflowDone((id, payload) -> {
            throw new IllegalStateException("sink broke");
        });
        c.fireWorkflowError(new FermionMsg.Error("c4", "x"));
        c.fireWorkflowDone(new FermionMsg.Done("c4", null, "w", Map.of()));
        c.onWorkflowDone(null);
        c.fireWorkflowDone(new FermionMsg.Done("c5", null, "w", Map.of()));
    }

    @Test
    void theMessageCallbacksHandTheRunOfTheExecutionBesideTheFormerOnes() {
        final FermionClient c = active();
        final List<String> seen = new CopyOnWriteArrayList<>();
        c.onWorkflowError((id, message) -> seen.add("error " + id));
        c.onWorkflowDone((id, payload) -> seen.add("done " + id));
        c.onWorkflowErrorMessage(error -> seen.add("error-message " + error.correlationId() + " " + error.executionId()));
        c.onWorkflowDoneMessage(done -> seen.add("done-message " + done.correlationId() + " " + done.executionId()));
        c.fireWorkflowError(new FermionMsg.Error("c1", "abandoned", "run-a"));
        c.fireWorkflowDone(new FermionMsg.Done("c2", null, "w", Map.of(), "run-b"));
        c.fireWorkflowDone(new FermionMsg.Done("c3", null, "w", Map.of()));
        assertEquals(List.of("error c1", "error-message c1 run-a", "done c2", "done-message c2 run-b", "done c3", "done-message c3 null"), seen);
        seen.clear();
        c.onWorkflowError(null);
        c.onWorkflowDone(null);
        c.onWorkflowErrorMessage(error -> {
            throw new IllegalStateException("sink broke");
        });
        c.onWorkflowDoneMessage(done -> {
            throw new IllegalStateException("sink broke");
        });
        c.fireWorkflowError(new FermionMsg.Error("c4", "x", "run-c"));
        c.fireWorkflowDone(new FermionMsg.Done("c4", null, "w", Map.of(), "run-c"));
        c.onWorkflowErrorMessage(null);
        c.onWorkflowDoneMessage(null);
        c.fireWorkflowError(new FermionMsg.Error("c5", "x"));
        c.fireWorkflowDone(new FermionMsg.Done("c5", null, "w", Map.of()));
        assertTrue(seen.isEmpty(), "a failing message callback is contained and a removed one is not called");
    }

    @Test
    void aCheckedExceptionThrownSneakilyByACallbackIsContained() {
        final FermionClient c = active();
        c.onWorkflowError((id, message) -> sneaky(new java.io.IOException("checked, thrown sneakily")));
        c.onWorkflowDoneMessage(done -> sneaky(new java.io.IOException("checked, thrown sneakily")));
        final FermionMsg.Error error = new FermionMsg.Error("c1", "abandoned");
        final FermionMsg.Done done = new FermionMsg.Done("c2", null, "w", Map.of());
        assertDoesNotThrow(() -> c.fireWorkflowError(error));
        assertDoesNotThrow(() -> c.fireWorkflowDone(done));
    }

    @SuppressWarnings("unchecked")
    private static <E extends Exception> void sneaky(final Exception e) throws E {
        throw (E) e;
    }

    // --- losing and probing the connection ---

    @Test
    void aClosedConnectionIsForgottenOnlyWhenItIsTheCurrentOne() {
        final FermionClient c = active();
        c.connect();
        c.connectionLost(new PlainFermionFixtures.Link("another").connection());
        assertTrue(c.isConnected(), "another connection closing does not matter");
        c.connectionLost(null);
        assertTrue(c.isConnected());
        c.connectionLost(first.connection());
        assertFalse(c.isConnected());
        c.connectionLost(first.connection());
    }

    @Test
    void aClosedChannelIsNotConnected() {
        final FermionClient c = active();
        c.connect();
        first.open = false;
        assertFalse(c.isConnected());
    }

    @Test
    void theScheduledReconnectionDoesNothingWhenInactiveAndPingsWhenConnected() {
        client(Map.of()).reconnect();
        final FermionClient c = active();
        c.reconnect();
        assertTrue(c.isConnected(), "not connected: it connects");
        final int created = c.connectorsCreated();
        c.reconnect();
        assertEquals(created, c.connectorsCreated(), "a connection that answers its ping is left alone");
    }

    @Test
    void aStaleConnectionIsClosedAndReplaced() {
        final FermionClient c = active();
        c.connect();
        first.pingFails = true;
        final PlainFermionFixtures.Link second = new PlainFermionFixtures.Link("c-2");
        next[0] = second;
        c.reconnect();
        assertTrue(c.isConnected());
        assertEquals(2, c.connectorsCreated());
        assertEquals(2, second.sent.size(), "auth and hello on the new connection");
    }

    @Test
    void aStaleConnectionThatCannotBeClosedIsStillReplaced() {
        final FermionClient c = active();
        c.connect();
        first.pingFails = true;
        first.closeFails = true;
        final PlainFermionFixtures.Link second = new PlainFermionFixtures.Link("c-2");
        next[0] = second;
        c.reconnect();
        assertTrue(c.isConnected());
        assertEquals(2, second.sent.size());
    }

    // --- task results and heartbeats across a reconnection ---

    static FermionMsg.Result result(final String taskId) {
        return FermionMsg.Result.ok(new FermionMsg.Command("c-" + taskId, null, "A", Map.of(), "S", taskId), Map.of());
    }

    void send(final FermionClient c, final String taskId) {
        final FermionMsg.Result r = result(taskId);
        c.sendResult(r, mapper.writeValueAsString(r));
    }

    List<String> resultIds(final PlainFermionFixtures.Link on) {
        return on.sent.stream().map(f -> mapper.readValue(f, FermionMsg.class)).filter(FermionMsg.Result.class::isInstance)
                .map(m -> ((FermionMsg.Result) m).taskId()).toList();
    }

    @Test
    void aResultThatCannotBeSentIsQueuedAndFollowsTheNextHello() {
        final FermionClient c = active();
        c.connect();
        first.sendFailures = 1;
        send(c, "t-1");
        assertEquals(1, c.queuedResultCount());
        first.open = false;
        final PlainFermionFixtures.Link second = new PlainFermionFixtures.Link("c-2");
        next[0] = second;
        c.connect();
        assertEquals(List.of("t-1"), resultIds(second));
        assertInstanceOf(FermionMsg.Hello.class, mapper.readValue(second.sent.get(1), FermionMsg.class));
        assertEquals(0, c.queuedResultCount());
    }

    @Test
    void queuedResultsGoOutFirstWhenTheConnectionWorksAgain() {
        final FermionClient c = active();
        c.connect();
        first.open = false;
        send(c, "t-1");
        first.open = true;
        send(c, "t-2");
        assertEquals(List.of("t-1", "t-2"), resultIds(first), "in order");
        assertEquals(0, c.queuedResultCount());
    }

    @Test
    void aReplayThatFailsKeepsTheRestAndTheNextPingFlushesIt() {
        final FermionClient c = active();
        send(c, "t-1");
        send(c, "t-2");
        final int[] failures = {2};
        first.onSend = f -> {
            if (f.contains("\"result\"") && failures[0]-- > 0) {
                throw new IllegalStateException("send failed");
            }
        };
        c.connect();
        assertTrue(c.isConnected(), "the connection stands, the replay failed");
        assertEquals(2, c.queuedResultCount());
        c.reconnect();
        assertEquals(2, c.queuedResultCount(), "a flush that fails keeps them for the next attempt");
        c.reconnect();
        assertEquals(0, c.queuedResultCount());
        assertEquals(List.of("t-1", "t-1", "t-1", "t-2"), resultIds(first), "the link records the two failed attempts too");
    }

    @Test
    void theResultQueueIsBoundedAndCountsWhatItDrops() {
        final FermionClient c = client(Map.of("url", Optional.of("ws://localhost:1"), "resultQueueSize", 2));
        send(c, "t-1");
        send(c, "t-2");
        send(c, "t-3");
        assertEquals(2, c.queuedResultCount());
        assertEquals(1, c.droppedResultCount());
        c.connect();
        assertEquals(List.of("t-2", "t-3"), resultIds(first), "the oldest was dropped");
    }

    @Test
    void theRunningTasksBeatRightAfterTheHelloAndAProgressNeedsAConnection() {
        final FermionClient c = active();
        assertFalse(c.sendProgress("{\"t\":\"progress\"}"), "not connected");
        c.watchRunning(() -> List.of("{\"beat\":1}", "{\"beat\":2}"));
        c.connect();
        assertEquals(List.of("{\"beat\":1}", "{\"beat\":2}"), first.sent.subList(2, 4));
        assertFalse(c.sendProgress(null));
        assertTrue(c.sendProgress("{\"beat\":3}"));
        first.sendFailures = 1;
        assertFalse(c.sendProgress("{\"beat\":4}"), "a failed send is reported, not thrown");
        assertEquals("{\"beat\":3}", first.sent.getLast());
    }

    @Test
    void theShutdownDropsTheResultsThatComeAfterIt() {
        final FermionClient c = active();
        send(c, "t-1");
        c.onStop(null);
        send(c, "t-2");
        assertEquals(1, c.queuedResultCount(), "the result after the stop is not kept");
        assertTrue(first.sent.isEmpty());
    }

    // --- a connection whose sends never complete ---

    FermionClient bounded() {
        return client(Map.of("url", Optional.of("ws://localhost:1"), "sendTimeout", java.time.Duration.ofMillis(200)));
    }

    @Test
    void aStalledConnectionFailsEverySendWithinTheBound() {
        final FermionClient c = bounded();
        c.watchRunning(() -> List.of("{\"beat\":1}"));
        c.connect();
        first.stalls = true;
        assertTimeout(java.time.Duration.ofSeconds(10), () -> {
            send(c, "t-1");
            c.startWorkflow("w1", "c1", Map.of());
            c.announceUsage();
            assertFalse(c.sendProgress("{\"beat\":2}"));
        });
        assertEquals(1, c.queuedResultCount(), "the result waits for the next connection");
        assertEquals(0, c.pendingCount(), "not the start: fermion may have received it");
        assertEquals(4, first.stalled.get());
    }

    @Test
    void aConnectionThatStallsBeforeItsHelloIsNotKept() {
        final FermionClient c = bounded();
        first.stalls = true;
        assertTimeout(java.time.Duration.ofSeconds(10), c::connect);
        assertFalse(c.isConnected());
    }

    @Test
    void aStallAfterTheHelloEndsTheAttemptAndTheNextPingFlushes() {
        final FermionClient c = bounded();
        c.watchRunning(() -> List.of("{\"beat\":1}"));
        send(c, "t-1");
        first.onSend = f -> first.stalls = f.contains("hello") || first.stalls;
        assertTimeout(java.time.Duration.ofSeconds(10), c::connect);
        assertTrue(c.isConnected(), "the hello went out");
        assertEquals(1, c.queuedResultCount(), "the replay timed out: kept");
        first.stalls = false;
        c.reconnect();
        assertEquals(0, c.queuedResultCount());
    }

    @Test
    void aStalledSendDoesNotHoldAHeartbeatBack() throws Exception {
        final FermionClient c = active();
        c.connect();
        first.stalls = true;
        final Thread result = new Thread(() -> send(c, "t-1"));
        result.start();
        Waits.until("the result is stalled", () -> first.stalled.get() == 1, java.time.Duration.ofSeconds(10));
        final AtomicReference<Boolean> beaten = new AtomicReference<>();
        final Thread beat = new Thread(() -> beaten.set(c.sendProgress("{\"beat\":1}")));
        beat.start();
        Waits.until("the heartbeat is handed over beside it", () -> first.stalled.get() == 2, java.time.Duration.ofSeconds(3));
        beat.join(15_000);
        assertEquals(false, beaten.get(), "it fails at its own bound, 5 s");
        assertTrue(result.isAlive(), "while the result still waits for its own, 30 s");
        c.onStop(null);
        result.join(10_000);
        assertFalse(result.isAlive());
    }

    @Test
    void theStopIsNotHeldBackByASendStalledUnderTheLock() throws Exception {
        final FermionClient c = active();
        c.connect();
        first.stalls = true;
        final Thread stalled = new Thread(() -> c.startWorkflow("w1", "c1", Map.of()));
        stalled.start();
        Waits.until("the start is stalled under the lock", () -> first.stalled.get() == 1, java.time.Duration.ofSeconds(10));
        assertTimeout(java.time.Duration.ofSeconds(10), () -> c.onStop(null));
        stalled.join(10_000);
        assertFalse(stalled.isAlive(), "closing the connection failed the stalled send");
        assertEquals(CLOSED_ONCE, first.events);
    }

    // --- shutdown ---

    @Test
    void theShutdownClosesTheConnectionAndNothingReconnectsAfterIt() {
        final FermionClient c = active();
        c.connect();
        c.onStop(null);
        assertEquals(CLOSED_ONCE, first.events, "the connection is closed while Vert.x still runs");
        assertFalse(c.isConnected());
        final PlainFermionFixtures.Link late = new PlainFermionFixtures.Link("after-stop");
        next[0] = late;
        c.reconnect();
        c.connect();
        assertEquals(1, c.connectorsCreated(), "no attempt once the application stops");
        assertTrue(late.sent.isEmpty());
        c.connectionLost(first.connection());
        c.onStop(null);
        assertEquals(CLOSED_ONCE, first.events, "a second event closes nothing more");
    }

    @Test
    void aConnectionThatCannotBeClosedAtShutdownIsStillForgotten() {
        final FermionClient c = active();
        c.connect();
        first.closeFails = true;
        c.onStop(null);
        assertEquals(CLOSED_ONCE, first.events);
        assertFalse(c.isConnected());
    }

    @Test
    void theQueuedStartsAreNotReplayedAfterTheShutdown() {
        final FermionClient c = active();
        c.startWorkflow("stopping", "queued-at-stop", Map.of());
        c.onStop(null);
        c.reconnect();
        c.connect();
        assertEquals(0, c.connectorsCreated());
        assertEquals(1, c.pendingCount(), "kept, never sent");
        assertTrue(first.sent.isEmpty());
    }

    @Test
    void aDisabledClientIgnoresTheShutdown() {
        final FermionClient off = client(Map.of());
        off.onStop(null);
        off.reconnect();
        assertFalse(off.isConnected());
        assertEquals(0, off.connectorsCreated());
        assertTrue(connectorCalls.isEmpty());
    }
}
