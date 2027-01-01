package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTimeout;

import io.gluonify.plasma.fermion.FermionMsg;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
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

    private final FermionClient client = PlainFermionFixtures.client(Map.of("url", Optional.of("ws://localhost:1")), next, new CopyOnWriteArrayList<>(), mapper, () -> "tok");

    private final FermionClientEndpoint endpoint = new FermionClientEndpoint();

    private final List<String> told = new CopyOnWriteArrayList<>();

    @BeforeEach
    void wire() {

        endpoint.client = client;
        endpoint.mapper = mapper;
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
    void theStartsOfAConnectionCutWithoutAWordAreToldOnceWhenTheNextOneOpens() {

        final PlainFermionFixtures.Link link = connect("cut");
        start("s-1");
        lose(link);
        connect("next");
        end(link, ENDED);
        assertEquals(List.of("[s-1]=true"), toldInAll());
    }

    @Test
    void aStartWhoseSendFailedIsToldOnce() {

        final PlainFermionFixtures.Link link = connect("slow");
        failing(link);
        start("s-1");
        end(link, ENDED);
        connect("next");
        assertEquals(List.of("[s-1]=true"), toldInAll());
    }

    @Test
    void aStartToldThenSentAgainAfterARefusalIsNotToldTwice() {

        final PlainFermionFixtures.Link refused = connect("refused");
        failing(refused);
        start("s-1");
        end(refused, REFUSED);
        final PlainFermionFixtures.Link cut = connect("cut");
        start("s-2");
        lose(cut);
        connect("next");
        assertEquals(List.of("[s-1]=true", "[s-2]=true"), toldInAll());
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
        connect("next");
        assertEquals(List.of("[s-3, s-4]=false"), toldInAll(), "queue-size of them are kept");
    }

    @Test
    void theStartsARefusalReadLateLosesWereToldAlready() {

        final PlainFermionFixtures.Link link = connect("refused");
        IntStream.rangeClosed(1, 3).forEach(i -> start("s-" + i));
        lose(link);
        connect("next");
        end(link, REFUSED);
        client.reconnect();
        assertEquals(List.of("[s-1, s-2, s-3]=true"), toldInAll());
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
    void aStartThatProbablyArrivedIsNotTold() {

        final PlainFermionFixtures.Link link = connect("quiet");
        start("s-1");
        client.reconnect();
        link.pings.forEach(ping -> endpoint.onPong(ping, link.connection()));
        end(link, ENDED);
        assertEquals(List.of(), toldInAll());
    }

    @Test
    void theStopTellsTheStartsThatWaitAndThoseOfAConnectionAlreadyCut() {

        final PlainFermionFixtures.Link link = connect("cut");
        start("s-1");
        lose(link);
        start("s-2");
        assertEquals(List.of("[s-1]=true", "[s-2]=false"), toldInAll());
    }

    @Test
    void theStopTellsNothingOfAConnectionThatWorks() {

        connect("works");
        start("s-1");
        assertEquals(List.of(), toldInAll(), "closed in order: what was sent before arrives");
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
            throw new IllegalStateException("sink broke");
        });
        for (int i = 1; i <= 2; i++) {
            final PlainFermionFixtures.Link link = connect("ended-" + i);
            start("s-" + i);
            assertDoesNotThrow(() -> end(link, ENDED));
        }
        assertEquals(List.of("s-1", "s-2"), toldInAll());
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
