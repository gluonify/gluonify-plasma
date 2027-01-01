package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.fermion.FermionMsg;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The application is told of the starts whose outcome is unknown, each once.
 *
 * @author David CABILLIC
 */
class FermionClientStartUnknownTest {

    private static final String REFUSED = "SIGN_IN_REFUSED";

    private static final String ENDED = "CONNECTION_ENDED";

    private static final Duration LONG = Duration.ofSeconds(20);

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private final PlainFermionFixtures.Link[] next = new PlainFermionFixtures.Link[1];

    private final AtomicLong now = new AtomicLong();

    private final FermionClient client = PlainFermionFixtures.wired(new FermionClient(now::get), Map.of("url", Optional.of("ws://localhost:1")), next,
            new CopyOnWriteArrayList<>(), mapper, () -> "tok");

    private final FermionClientEndpoint endpoint = new FermionClientEndpoint();

    private final List<String> told = new CopyOnWriteArrayList<>();

    @BeforeEach
    void wire() {

        endpoint.client = client;
        endpoint.mapper = mapper;
        client.lastWord = Duration.ZERO;
        client.onWorkflowStartUnknown((ids, mayHaveStarted) -> told.add(ids + "=" + mayHaveStarted));
    }

    private PlainFermionFixtures.Link connect(final String id) {

        final PlainFermionFixtures.Link link = new PlainFermionFixtures.Link(id);
        next[0] = link;
        client.connect();
        return link;
    }

    private void start(final String correlationId) {

        client.startWorkflow("w", correlationId, Map.of());
    }

    private void lose(final PlainFermionFixtures.Link link) {

        link.open = false;
        client.connectionLost(link.connection());
    }

    private void hear(final PlainFermionFixtures.Link link, final FermionMsg message) {

        endpoint.onMessage(mapper.writeValueAsString(message), link.connection());
    }

    private void end(final PlainFermionFixtures.Link link, final String code) {

        hear(link, new FermionMsg.Error(null, "the connection ends", null, code));
    }

    private void answered(final PlainFermionFixtures.Link link, final String... ids) {

        List.of(ids).forEach(id -> hear(link, new FermionMsg.Done(id, null, "w", Map.of())));
    }

    private List<String> starts(final PlainFermionFixtures.Link link) {

        return link.sent.stream().map(frame -> mapper.readValue(frame, FermionMsg.class)).filter(FermionMsg.Start.class::isInstance)
                .map(frame -> ((FermionMsg.Start) frame).correlationId()).toList();
    }

    private static void failing(final PlainFermionFixtures.Link link) {

        link.onSend = frame -> {
            throw new IllegalStateException("timeout");
        };
    }

    /** What the application was told once the client has stopped: the stop waits for the last call. */
    private List<String> toldInAll() {

        client.onStop(null);
        return told;
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {ENDED, "SOMETHING_NEW"})
    void theStartsOfAConnectionThatEndsAreToldInOneBatch(final String code) {

        final PlainFermionFixtures.Link link = connect("ended");
        start("s-1");
        start("s-2");
        start("s-3");
        end(link, code);
        end(link, code);
        connect("next");
        assertEquals(List.of("[s-1, s-2, s-3]=true"), toldInAll());
    }

    @Test
    void theStartsOfAConnectionCutAreToldThoughNoOtherOpens() {

        final PlainFermionFixtures.Link link = connect("cut");
        start("s-1");
        lose(link);
        Waits.until("told at the cut", () -> !told.isEmpty(), LONG);
        next[0] = null;
        client.reconnect();
        connect("next");
        end(link, ENDED);
        assertEquals(List.of("[s-1]=true"), toldInAll());
    }

    @Test
    void theStartsOfAConnectionWhosePingFailsAreToldToo() {

        final PlainFermionFixtures.Link link = connect("dead");
        start("s-1");
        link.pingFails = true;
        next[0] = null;
        client.reconnect();
        Waits.until("no close callback came", () -> !told.isEmpty(), LONG);
        assertEquals(List.of("[s-1]=true"), toldInAll());
    }

    @Test
    void theNextConnectionDoesNotWaitForTheLastWordOfTheFormer() {

        client.lastWord = Duration.ofHours(1);
        final PlainFermionFixtures.Link link = connect("cut");
        start("s-1");
        lose(link);
        connect("next");
        Waits.until("told", () -> !told.isEmpty(), LONG);
        assertEquals(List.of("[s-1]=true"), toldInAll());
    }

    @Test
    void aRefusalReadJustAfterTheCloseSendsTheStartsAgainAndTellsNothing() {

        client.lastWord = Duration.ofHours(1);
        final PlainFermionFixtures.Link link = connect("refused");
        start("s-1");
        lose(link);
        end(link, REFUSED);
        final PlainFermionFixtures.Link after = connect("next");
        assertEquals(List.of("s-1"), starts(after));
        hear(after, new FermionMsg.Done("s-1", null, "w", Map.of()));
        assertEquals(List.of(), toldInAll());
    }

    @Test
    void aStartWhoseSendFailedIsToldWhenItsConnectionEndsNotBefore() {

        final PlainFermionFixtures.Link link = connect("slow");
        failing(link);
        start("s-1");
        link.onSend = frame -> { };
        client.reconnect();
        hear(link, new FermionMsg.Error("c-other", "unknown workflow"));
        now.addAndGet(Duration.ofHours(1).toNanos());
        hear(link, new FermionMsg.Error("c-other", "unknown workflow"));
        final List<String> before = List.copyOf(told);
        end(link, ENDED);
        connect("next");
        assertEquals(List.of("[s-1]=true"), toldInAll());
        assertEquals(List.of(), before, "the connection may still deliver it");
    }

    @Test
    void aStartWhoseSendFailedIsNotToldOnceFermionAnswersForIt() {

        final PlainFermionFixtures.Link link = connect("slow");
        failing(link);
        start("s-1");
        hear(link, new FermionMsg.Error("c-other", "unknown workflow"));
        hear(link, new FermionMsg.Done("s-1", null, "w", Map.of()));
        end(link, ENDED);
        assertEquals(List.of(), toldInAll());
    }

    @Test
    void aStartWhoseSendFailedThenRefusedGoesOutAgainOnce() {

        client.onWorkflowStartUnknown((ids, mayHaveStarted) -> ids.forEach(this::start));
        final PlainFermionFixtures.Link refused = connect("refused");
        failing(refused);
        start("s-1");
        end(refused, REFUSED);
        final PlainFermionFixtures.Link after = connect("next");
        assertEquals(List.of("s-1"), starts(after), "by the client, not by the application as well");
        hear(after, new FermionMsg.Done("s-1", null, "w", Map.of()));
        toldInAll();
        assertEquals(List.of("s-1"), starts(after));
    }

    @Test
    void aStartWhoseSendFailedThenRefusedPastTheBoundsDidNotStart() {

        final PlainFermionFixtures.Link refused = connect("refused");
        start("s-1");
        start("s-2");
        failing(refused);
        start("s-3");
        end(refused, REFUSED);
        answered(connect("next"), "s-1", "s-2");
        assertEquals(List.of("[s-3]=false"), toldInAll());
    }

    @Test
    void aStartToldIsNotSentAgainByARefusalReadLate() {

        final PlainFermionFixtures.Link link = connect("cut");
        start("s-1");
        lose(link);
        Waits.until("told", () -> !told.isEmpty(), LONG);
        final PlainFermionFixtures.Link after = connect("next");
        start("s-1");
        end(link, REFUSED);
        client.reconnect();
        assertEquals(List.of("s-1"), starts(after), "the copy of the application only");
    }

    @Test
    void aStartSentJustBeforeAFrameAboutAnotherIsToldWhenTheConnectionEnds() {

        for (final String code : List.of(ENDED, "cut")) {
            final PlainFermionFixtures.Link link = connect("with-" + code);
            start("old-" + code);
            now.addAndGet(Duration.ofSeconds(55).toNanos());
            start("new-" + code);
            start("answered-" + code);
            hear(link, new FermionMsg.Error("c-other", "unknown workflow"));
            hear(link, new FermionMsg.Error("answered-" + code, "unknown workflow"));
            now.addAndGet(Duration.ofSeconds(54).toNanos());
            client.reconnect();
            link.pings.forEach(ping -> endpoint.onPong(ping, link.connection()));
            if (ENDED.equals(code)) {
                end(link, code);
            }
            else {
                now.addAndGet(Duration.ofHours(1).toNanos());
                client.reconnect();
                lose(link);
            }
        }
        connect("next");
        assertEquals(List.of("[new-CONNECTION_ENDED]=true", "[new-cut]=true"), toldInAll(), "a dead network is noticed late");
    }

    @Test
    void aStartTheConnectionOutlivedIsNotToldOnceFermionSpoke() {

        final PlainFermionFixtures.Link link = connect("works");
        start("s-1");
        hear(link, new FermionMsg.Error("c-other", "unknown workflow"));
        now.addAndGet(Duration.ofSeconds(55).toNanos());
        client.reconnect();
        link.pings.forEach(ping -> endpoint.onPong(ping, link.connection()));
        end(link, ENDED);
        assertEquals(List.of(), toldInAll());
    }

    @Test
    void theSameIdSubmittedAgainIsAnotherStart() {

        for (int i = 1; i <= 2; i++) {
            final PlainFermionFixtures.Link link = connect("ended-" + i);
            start("s-1");
            end(link, ENDED);
        }
        assertEquals(List.of("[s-1]=true", "[s-1]=true"), toldInAll());
    }

    @Test
    void theStartsARefusalLosesAreToldAsNotStartedAndTheOthersGoOutAgain() {

        final PlainFermionFixtures.Link link = connect("refused");
        IntStream.rangeClosed(1, 4).forEach(i -> start("s-" + i));
        end(link, REFUSED);
        answered(connect("next"), "s-1", "s-2");
        assertEquals(List.of("[s-3, s-4]=false"), toldInAll(), "queue-size of them are kept");
    }

    @Test
    void anInstanceThatGoesOutAgainIsNotSaidNotStarted() {

        final PlainFermionFixtures.Link link = connect("refused");
        start("s-1");
        start("s-2");
        start("s-1");
        start("s-3");
        end(link, REFUSED);
        answered(connect("next"), "s-1", "s-2");
        assertEquals(List.of("[s-3]=false"), toldInAll());
    }

    @Test
    void aStartFermionAnsweredIsNeverTold() {

        final PlainFermionFixtures.Link link = connect("accepted");
        start("s-1");
        hear(link, new FermionMsg.Error("s-1", "unknown workflow"));
        end(link, ENDED);
        start("s-2");
        final PlainFermionFixtures.Link after = connect("next");
        hear(after, new FermionMsg.Done("s-2", null, "w", Map.of()));
        lose(after);
        connect("last");
        assertEquals(List.of(), toldInAll());
    }

    @Test
    void aFrameReadWhileTheStartIsSentAnswersForIt() {

        final PlainFermionFixtures.Link link = connect("fast");
        link.onSend = frame -> hear(link, new FermionMsg.Error("s-1", "unknown workflow"));
        start("s-1");
        end(link, ENDED);
        assertEquals(List.of(), toldInAll());
    }

    @Test
    void anAnsweredPingIsNotAnAnswerOfFermion() {

        final PlainFermionFixtures.Link link = connect("quiet");
        start("s-1");
        client.reconnect();
        link.pings.forEach(ping -> endpoint.onPong(ping, link.connection()));
        end(link, ENDED);
        assertEquals(List.of("[s-1]=true"), toldInAll(), "an ingress answers it itself");
    }

    @Test
    void aStartWaitsAfterOneWhoseSendFailed() {

        final PlainFermionFixtures.Link link = connect("closing");
        link.onSend = frame -> {
            link.open = false;
            throw new IllegalStateException("closed");
        };
        start("s-1");
        start("s-2");
        end(link, ENDED);
        assertEquals(List.of("[s-1]=true", "[s-2]=false"), toldInAll());
    }

    @Test
    void aStartWhoseConnectionHadClosedBeforeItsSendNeverLeft() {

        start("s-1");
        final PlainFermionFixtures.Link link = new PlainFermionFixtures.Link("closing");
        link.onSend = frame -> {
            if (!link.open) {
                throw new IllegalStateException("closed");
            }
            link.open = !frame.contains("Hello") && !frame.contains("hello");
        };
        next[0] = link;
        client.connect();
        end(link, ENDED);
        assertEquals(List.of("[s-1]=false"), toldInAll());
    }

    @Test
    void theStopTellsTheStartsOfAConnectionAlreadyCutOnceAndThoseThatWait() {

        client.lastWord = Duration.ofHours(1);
        final PlainFermionFixtures.Link link = connect("cut");
        start("s-1");
        lose(link);
        start("s-2");
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            assertEquals(List.of("[s-1]=true", "[s-2]=false"), toldInAll());
            assertEquals(1, warnings.notes("starts=1 sent, not confirmed correlationIds=s-1").size());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theStopTellsTheStartsOfAnOpenConnectionFermionDidNotAnswerFor(final boolean closeFails) {

        final PlainFermionFixtures.Link link = connect("open");
        link.closeFails = closeFails;
        start("s-1");
        hear(link, new FermionMsg.Error("s-1", "unknown workflow"));
        start("s-2");
        assertEquals(List.of("[s-2]=true"), toldInAll());
        end(link, REFUSED);
        assertEquals(0, client.pendingCount(), "told: it does not wait again");
    }

    @Test
    void anInstanceBothSentAndWaitingAtTheStopGetsOneAnswer() {

        final PlainFermionFixtures.Link link = connect("cut");
        client.lastWord = Duration.ofHours(1);
        start("s-1");
        lose(link);
        start("s-1");
        start("s-2");
        assertEquals(List.of("[s-1]=true", "[s-2]=false"), toldInAll());
    }

    @Test
    void aStartSubmittedAfterTheStopIsRefusedByAnExceptionAlone() {

        connect("open");
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            client.onStop(null);
            final FermionStoppedException refused = assertThrows(FermionStoppedException.class, () -> start("s-1"));
            assertTrue(refused.getMessage().contains("workflow w was not sent"), refused.getMessage());
            assertEquals(0, warnings.with("s-1").size(), "the caller has the exception");
        }
        assertEquals(0, client.pendingCount());
        assertEquals(List.of(), toldInAll());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCallbackThatSubmitsAgainAtTheStopGetsTheException(final boolean onAnotherThread) {

        final List<Throwable> refused = new CopyOnWriteArrayList<>();
        client.onWorkflowStartUnknown((ids, mayHaveStarted) -> {
            told.add(ids + "=" + mayHaveStarted);
            final FutureTask<Void> again = new FutureTask<>(() -> ids.forEach(this::start), null);
            if (onAnotherThread) {
                Thread.ofVirtual().start(again);
            }
            else {
                again.run();
            }
            Waits.until("submitted again", again::isDone, LONG);
            refused.add(again.exceptionNow());
        });
        start("s-1");
        start("s-2");
        assertEquals(List.of("[s-1, s-2]=false"), toldInAll(), "told once, and nothing for the call that was refused");
        assertInstanceOf(FermionStoppedException.class, refused.getFirst());
    }

    @Test
    void aStartThatMeetsTheStopIsEitherToldOrRefused() throws InterruptedException {

        client.onWorkflowStartUnknown((ids, mayHaveStarted) -> told.addAll(ids));
        connect("open");
        final List<String> accepted = new CopyOnWriteArrayList<>();
        final AtomicInteger refused = new AtomicInteger();
        final List<Thread> senders = IntStream.range(0, 4).mapToObj(sender -> Thread.ofPlatform().start(() -> {
            try {
                for (int i = 0; i < 2_000; i++) {
                    final String id = sender + "-" + i;
                    start(id);
                    accepted.add(id);
                }
            }
            catch (final FermionStoppedException _) {
                refused.incrementAndGet();
            }
        })).toList();
        Waits.until("the starts go out", () -> accepted.size() > 20, LONG);
        final List<String> all = toldInAll();
        for (final Thread sender : senders) {
            sender.join();
        }
        assertEquals(senders.size(), refused.get(), "each was still submitting");
        assertEquals(accepted.stream().sorted().toList(), all.stream().sorted().toList());
    }

    @Test
    void theStopTellsAStartBeingSentWhoseSendItEnds() throws InterruptedException {

        final PlainFermionFixtures.Link link = connect("stalled");
        link.stalls = true;
        final Thread sender = new Thread(() -> start("s-1"));
        sender.start();
        Waits.until("the start is stalled", () -> link.stalled.get() == 1, LONG);
        assertEquals(List.of("[s-1]=true"), toldInAll());
        sender.join(LONG.toMillis());
        assertFalse(sender.isAlive());
    }

    @Test
    void theStopWaitsForTheCallUnderWay() {

        client.onWorkflowStartUnknown((ids, mayHaveStarted) -> {
            final long since = System.nanoTime();
            Waits.until("a slow callback ends", () -> System.nanoTime() - since > Duration.ofMillis(300).toNanos(), LONG);
            told.addAll(ids);
        });
        start("s-1");
        assertEquals(List.of("s-1"), toldInAll());
    }

    @Test
    void aStartWithoutAnIdHasNoNameToTell() {

        final PlainFermionFixtures.Link link = connect("ended");
        start(null);
        end(link, ENDED);
        assertEquals(List.of(), toldInAll());
    }

    @Test
    void aCallbackThatThrowsIsLoggedAndTheNextBatchIsTold() {

        client.onWorkflowStartUnknown((ids, mayHaveStarted) -> {
            told.addAll(ids);
            throw new NoClassDefFoundError("sink broke");
        });
        try (CapturedErrors errors = new CapturedErrors(StartReports.class)) {
            for (int i = 1; i <= 2; i++) {
                final PlainFermionFixtures.Link link = connect("ended-" + i);
                start("s-" + i);
                assertDoesNotThrow(() -> end(link, ENDED));
            }
            assertEquals(List.of("s-1", "s-2"), toldInAll());
            assertEquals(2, errors.count(), "an Error too: a class missing from a native executable is one");
        }
    }

    @Test
    void aCallbackThatBlocksHoldsNothingBackAndMayCallTheClient() throws InterruptedException {

        final CountDownLatch gate = new CountDownLatch(1);
        final AtomicReference<Thread> caller = new AtomicReference<>();
        client.onWorkflowStartUnknown((ids, mayHaveStarted) -> {
            caller.set(Thread.currentThread());
            Waits.until("the gate opens", () -> gate.getCount() == 0, LONG);
            start("again-" + ids.getFirst());
        });
        final PlainFermionFixtures.Link link = connect("ended");
        start("s-1");
        assertTimeout(Duration.ofSeconds(10), () -> end(link, ENDED));
        final PlainFermionFixtures.Link after = connect("next");
        start("s-2");
        assertEquals(3, after.sent.size(), "auth, hello and the start, while the callback blocks");
        gate.countDown();
        Waits.until("the callback submits", () -> after.sent.size() == 4, LONG);
        assertNotSame(Thread.currentThread(), caller.get());
        assertEquals("fermion-start-unknown", caller.get().getName());
    }

    @Test
    void aCallbackRemovedIsNotCalledNorOneSetAfterTheLoss() {

        client.onWorkflowStartUnknown(null);
        final PlainFermionFixtures.Link link = connect("ended");
        start("s-1");
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            end(link, ENDED);
            assertEquals(1, warnings.with("start-unknown count=1 correlationIds=s-1:").size(), "said in the log all the same");
        }
        client.onWorkflowStartUnknown((ids, mayHaveStarted) -> told.addAll(ids));
        assertEquals(List.of(), toldInAll());
    }

    @Test
    void everyIdIsToldPastTheHundredTheLogNames() {

        final int count = 3 * SentStarts.NAMED;
        final PlainFermionFixtures.Link link = connect("ended");
        final List<String> ids = new CopyOnWriteArrayList<>();
        client.onWorkflowStartUnknown((batch, mayHaveStarted) -> ids.addAll(batch));
        IntStream.range(0, count).forEach(i -> start("s-" + i));
        end(link, ENDED);
        toldInAll();
        assertEquals(IntStream.range(0, count).mapToObj(i -> "s-" + i).toList(), ids);
    }
}
