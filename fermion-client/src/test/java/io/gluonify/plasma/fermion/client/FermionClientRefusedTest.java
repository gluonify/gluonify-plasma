package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.fermion.FermionMsg;
import io.vertx.core.buffer.Buffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * A connection fermion refuses (its token) after the client has sent its frames: nothing answers an accepted {@code auth}, so the results went out on it. They
 * are sent again: fermion drops, by its {@code taskId}, one it had taken.
 *
 * @author David CABILLIC
 */
class FermionClientRefusedTest {

    private static final String SUCCESS = "t-success";

    private static final String FAILURE = "t-failure";

    private static final String REFUSED = "SIGN_IN_REFUSED";

    private static final String ENDED = "CONNECTION_ENDED";

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private final PlainFermionFixtures.Link[] next = new PlainFermionFixtures.Link[1];

    private final AtomicLong now = new AtomicLong();

    private final FermionClient client = PlainFermionFixtures.wired(new FermionClient(now::get), Map.of("url", Optional.of("ws://localhost:1")), next,
            new CopyOnWriteArrayList<>(), mapper, () -> "tok");

    private final FermionClientEndpoint endpoint = new FermionClientEndpoint();

    @BeforeEach
    void wire() {

        endpoint.client = client;
        endpoint.mapper = mapper;
    }

    private void end(final String taskId) {

        final FermionMsg.Command command = new FermionMsg.Command("c-" + taskId, null, "A", Map.of(), "S", taskId);
        final FermionMsg.Result result = SUCCESS.equals(taskId) ? FermionMsg.Result.ok(command, Map.of()) : FermionMsg.Result.failure(command, "disk is gone", "STORAGE");
        client.sendResult(result, mapper.writeValueAsString(result));
    }

    private PlainFermionFixtures.Link connect(final String id) {

        final PlainFermionFixtures.Link link = new PlainFermionFixtures.Link(id);
        next[0] = link;
        client.connect();
        return link;
    }

    private static void await(final CountDownLatch latch) {

        try {
            latch.await(2, TimeUnit.SECONDS);
        }
        catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private void lose(final PlainFermionFixtures.Link link) {

        link.open = false;
        client.connectionLost(link.connection());
    }

    private void hear(final PlainFermionFixtures.Link link, final FermionMsg message) {

        assertNull(endpoint.onMessage(mapper.writeValueAsString(message), link.connection()));
    }

    private List<String> results(final PlainFermionFixtures.Link link) {

        return link.sent.stream().map(frame -> mapper.readValue(frame, FermionMsg.class)).filter(FermionMsg.Result.class::isInstance)
                .map(frame -> ((FermionMsg.Result) frame).taskId()).toList();
    }

    @Test
    void theResultsSentOnARefusedConnectionAreSentAgainOnTheNextOne() {

        end(SUCCESS);
        end(FAILURE);
        for (int refusals = 0; refusals < 2; refusals++) {
            final PlainFermionFixtures.Link refused = connect("refused-" + refusals);
            assertEquals(List.of(SUCCESS, FAILURE), results(refused));
            hear(refused, new FermionMsg.Error(null, "invalid token"));
            assertEquals(2, client.queuedResultCount(), "they wait again");
            assertNotNull(client.successOf(SUCCESS), "still known: a resend does not run the task again");
            lose(refused);
        }
        final PlainFermionFixtures.Link accepted = connect("accepted");
        assertEquals(List.of(SUCCESS, FAILURE), results(accepted));
        assertEquals(0, client.queuedResultCount());
    }

    @Test
    void aRefusedConnectionIsClosedHereToo() {

        final PlainFermionFixtures.Link refused = connect("refused");
        refused.closeFails = true;
        hear(refused, new FermionMsg.Error(null, "unknown workflow"));
        assertEquals(List.of("close"), refused.events, "fermion may keep it: the answer to a start without an instance");
        assertFalse(client.isConnected(), "even when it cannot be closed");
        end(FAILURE);
        assertEquals(List.of(), results(refused));
        final PlainFermionFixtures.Link accepted = new PlainFermionFixtures.Link("accepted");
        next[0] = accepted;
        client.reconnect();
        assertEquals(List.of(FAILURE), results(accepted), "one reconnection, not a stop");
    }

    @Test
    void aRefusalReadBeforeTheClientHoldsTheConnectionEndsItToo() throws InterruptedException {

        final PlainFermionFixtures.Link refused = new PlainFermionFixtures.Link("refused");
        final CountDownLatch closed = new CountDownLatch(1);
        refused.closed.whenComplete((done, error) -> closed.countDown());
        final Thread reader = new Thread(() -> hear(refused, new FermionMsg.Error(null, "invalid token")));
        refused.onSend = frame -> {
            if (mapper.readValue(frame, FermionMsg.class) instanceof FermionMsg.Hello) {
                reader.start();
                await(closed);
            }
        };
        next[0] = refused;
        client.connect();
        reader.join(TimeUnit.SECONDS.toMillis(20));
        assertFalse(client.isConnected());
    }

    @Test
    void aLateFrameOfTheFormerConnectionSaysNothingOfTheNewOne() {

        final PlainFermionFixtures.Link former = connect("former");
        lose(former);
        final PlainFermionFixtures.Link current = connect("current");
        hear(former, new FermionMsg.Error(null, "invalid token"));
        assertTrue(client.isConnected());
        assertEquals(List.of(), current.events);
        end(FAILURE);
        assertEquals(List.of(FAILURE), results(current), "a healthy connection still takes the results");
        hear(former, new FermionMsg.Error("c-other", "workflow missing"));
        hear(current, new FermionMsg.Error(null, "invalid token"));
        assertEquals(1, client.queuedResultCount(), "nor does it make the new one accepted");
    }

    @Test
    void whatWasSentBeforeFermionSpokeIsDeliveredOnceItDoes() {

        final PlainFermionFixtures.Link link = connect("accepted");
        end(SUCCESS);
        end(FAILURE);
        hear(link, new FermionMsg.Error("c-other", "workflow missing"));
        lose(link);
        assertEquals(0, client.queuedResultCount(), "this is not a refusal of the connection");
        assertNotNull(client.successOf(SUCCESS));
        assertEquals(List.of(), results(connect("next")), "nothing twice");
    }

    @Test
    void aConnectionThatEndsWithoutARefusalHasTakenItsResults() {

        final PlainFermionFixtures.Link link = connect("silent");
        end(SUCCESS);
        lose(link);
        assertEquals(List.of(), results(connect("next")));
        assertNotNull(client.successOf(SUCCESS), "remembered, for a resend");
    }

    @Test
    void aCancelForgetsAResultSentBeforeFermionSpoke() {

        final PlainFermionFixtures.Link link = connect("refused");
        end(SUCCESS);
        client.cancelQueued(new FermionMsg.Cancel("c-" + SUCCESS, "S", "A", "deleted", false, SUCCESS));
        assertNull(client.successOf(SUCCESS));
        hear(link, new FermionMsg.Error(null, "invalid token"));
        assertEquals(0, client.queuedResultCount());
        assertTrue(link.sent.size() > 0);
    }

    @Test
    void aRefusalReadTooLateNamesTheResultsItLoses() {

        final PlainFermionFixtures.Link former = connect("former");
        end(SUCCESS);
        end(FAILURE);
        lose(former);
        connect("current");
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            hear(former, ending(REFUSED));
            hear(former, ending(REFUSED));
            assertEquals(1, warnings.with("result-lost correlationId=c-" + FAILURE + " step=S taskId=" + FAILURE).size(), "said once");
            assertEquals(List.of(), warnings.with(SUCCESS), "this one is remembered: it answers a resend");
        }
    }

    @Test
    void aRefusalReadTooLateLosesNothingOfAnAcceptedConnection() {

        final PlainFermionFixtures.Link former = connect("former");
        end(FAILURE);
        hear(former, new FermionMsg.Error("c-other", "workflow missing"));
        lose(former);
        connect("current");
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            hear(former, new FermionMsg.Error(null, "closed after an error"));
            assertEquals(List.of(), warnings.with("result-lost"));
        }
    }

    @Test
    void theAnswerToAStartWithABlankInstanceIsNotARefusal() {

        final PlainFermionFixtures.Link link = connect("accepted");
        end(FAILURE);
        hear(link, new FermionMsg.Error("", "unknown workflow"));
        assertEquals(List.of(), link.events, "fermion refuses a connection without any instance: this one it kept");
        assertTrue(client.isConnected());
        assertEquals(0, client.queuedResultCount());
    }

    /** A connection that answers its pings and takes every frame but the results of one task. */
    private PlainFermionFixtures.Link refusing(final String id, final String taskId) {

        final PlainFermionFixtures.Link link = new PlainFermionFixtures.Link(id);
        link.onSend = frame -> {
            if (frame.contains(taskId)) {
                throw new IllegalStateException("not taken");
            }
        };
        return link;
    }

    @Test
    void aResultThatFailsOnConnectionsThatStayOpenDoesNotHoldTheOthersBackForEver() {

        end(FAILURE);
        end(SUCCESS);
        int turns = 0;
        while (client.queuedResultCount() > 0 && turns < 100) {
            turns++;
            final PlainFermionFixtures.Link link = refusing("c-" + turns, FAILURE);
            if (!client.isConnected()) {
                next[0] = link;
            }
            client.reconnect();
            hear(next[0], new FermionMsg.Error("c-other", "workflow missing"));
        }
        assertEquals(0, client.queuedResultCount());
        assertEquals(1, client.droppedResultCount(), "the one that never goes out");
        assertEquals(List.of(SUCCESS), results(next[0]));
    }

    @Test
    void aConnectionFermionSaidNothingOnIsKeptWhenAResultFails() {

        end(FAILURE);
        final PlainFermionFixtures.Link link = refusing("silent", FAILURE);
        next[0] = link;
        client.connect();
        client.reconnect();
        assertEquals(List.of(), link.events);
        assertTrue(client.isConnected());
        assertEquals(1, client.queuedResultCount());
    }

    private void start(final String correlationId) {

        client.startWorkflow("w", correlationId, Map.of());
    }

    private List<String> starts(final PlainFermionFixtures.Link link) {

        return link.sent.stream().map(frame -> mapper.readValue(frame, FermionMsg.class)).filter(FermionMsg.Start.class::isInstance)
                .map(frame -> ((FermionMsg.Start) frame).correlationId()).toList();
    }

    private void endWithoutEntry() {

        final FermionMsg.Result result = FermionMsg.Result.failure(new FermionMsg.Command("c-old", null, "A", Map.of(), "S", null), "disk is gone", "STORAGE");
        client.sendResult(result, mapper.writeValueAsString(result));
    }

    private static FermionMsg.Error ending(final String code) {

        return new FermionMsg.Error(null, "the connection ends", null, code);
    }

    @Test
    void theStartsOfAConnectionNeverSignedInAreSentAgain() {

        start("s-1");
        final PlainFermionFixtures.Link refused = connect("refused");
        assertEquals(List.of("s-1"), starts(refused));
        hear(refused, ending(REFUSED));
        assertEquals(List.of("close"), refused.events);
        assertEquals(1, client.pendingCount());
        start("s-2");
        assertEquals(List.of("s-1", "s-2"), starts(connect("next")), "before the later ones");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {ENDED, "sign_in_refused", "SOMETHING_NEW"})
    void theStartsOfAConnectionThatMayHaveAppliedThemAreNamedAndNotSentAgain(final String code) {

        final PlainFermionFixtures.Link link = connect("silent");
        start("s-1");
        end(FAILURE);
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            hear(link, ending(code));
            assertEquals(1, warnings.with("start-unknown count=1 correlationIds=s-1:").size());
        }
        assertEquals(List.of("close"), link.events);
        assertEquals(0, client.pendingCount());
        final PlainFermionFixtures.Link after = connect("next");
        assertEquals(List.of(), starts(after));
        assertEquals(List.of(FAILURE), results(after), "fermion drops a second one by its taskId");
    }

    @Test
    void aResultWithoutAnEntryIsNotSentTwiceToAFermionThatHadSignedTheNodeIn() {

        final PlainFermionFixtures.Link link = connect("silent");
        endWithoutEntry();
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            hear(link, ending(ENDED));
            assertEquals(1, warnings.with("result-unknown correlationId=c-old").size());
        }
        assertEquals(0, client.queuedResultCount());
        final PlainFermionFixtures.Link refused = connect("refused");
        endWithoutEntry();
        hear(refused, ending(REFUSED));
        assertEquals(1, client.queuedResultCount(), "nothing was applied there");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {REFUSED, ENDED, "SOMETHING_NEW"})
    void anErrorWithoutAnInstanceEndsAConnectionFermionHadSpokenOn(final String code) {

        final PlainFermionFixtures.Link link = connect("accepted");
        start("s-1");
        end(FAILURE);
        hear(link, new FermionMsg.Error("c-other", "workflow missing"));
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            hear(link, ending(code));
            assertEquals(List.of(), warnings.with("start-"), "taken when fermion spoke");
        }
        assertEquals(List.of("close"), link.events, "nothing more goes out on a connection that is closing");
        assertFalse(client.isConnected());
        final PlainFermionFixtures.Link after = connect("next");
        assertEquals(List.of(), starts(after));
        assertEquals(List.of(FAILURE), results(after), "sent just before the end: fermion may not have read it, and drops a second one by its taskId");
    }

    @Test
    void theStartsOfARefusalReadLateAreSentOnTheNewConnection() {

        final PlainFermionFixtures.Link former = connect("former");
        start("s-1");
        lose(former);
        final PlainFermionFixtures.Link current = connect("current");
        hear(former, ending(REFUSED));
        hear(former, ending(REFUSED));
        assertEquals(List.of(), current.events);
        client.reconnect();
        assertEquals(List.of("s-1"), starts(current), "once, at the next ping");
    }

    @Test
    void theStartsKeptForARefusalAreBounded() {

        final PlainFermionFixtures.Link refused = connect("refused");
        for (int i = 1; i <= 3; i++) {
            start("s-" + i);
        }
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            hear(refused, ending(REFUSED));
            assertEquals(1, warnings.with("starts-lost count=1 correlationIds=s-3:").size());
        }
        assertEquals(List.of("s-1", "s-2"), starts(connect("next")), "queue-size of them");
    }

    @ParameterizedTest
    @ValueSource(strings = {ENDED, "SOMETHING_NEW", ""})
    void aResultWithoutAnEntryIsNotSentAgainWhenFermionMayHaveTakenIt(final String code) {

        final PlainFermionFixtures.Link link = connect("silent");
        endWithoutEntry();
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            hear(link, ending(code));
            assertEquals(1, warnings.with("result-unknown correlationId=c-old").size());
        }
        assertEquals(0, client.queuedResultCount(), "a second copy can count for a later entry of a loop");
    }

    private void answerWith(final String kind, final String taskId) {

        final FermionMsg.Command command = new FermionMsg.Command("c-" + kind, null, "A", Map.of(), "S", taskId);
        final FermionMsg.Result result = FermionMsg.Result.failure(command, "no room", kind);
        client.sendResult(result, mapper.writeValueAsString(result));
    }

    /** The end of a connection on which one result was sent, just before it. */
    private PlainFermionFixtures.Link ended(final boolean spoken, final String code, final Runnable sent) {

        final PlainFermionFixtures.Link link = connect("ended");
        sent.run();
        if (spoken) {
            hear(link, new FermionMsg.Error("c-other", "workflow missing"));
        }
        hear(link, ending(code));
        return link;
    }

    @ParameterizedTest
    @CsvSource({"busy,false,CONNECTION_ENDED", "busy,true,CONNECTION_ENDED", "busy,false,SOMETHING_NEW", "busy,true,SOMETHING_NEW", "busy,true,",
            "interrupted,false,CONNECTION_ENDED", "interrupted,true,CONNECTION_ENDED", "interrupted,true,"})
    void aBusyOrAnInterruptedIsNamedAndNeverSentTwice(final String kind, final boolean spoken, final String code) {

        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            ended(spoken, code, () -> answerWith(kind, "t-1"));
            assertEquals(1, warnings.with("result-unknown correlationId=c-" + kind + " step=S taskId=t-1").size());
        }
        assertEquals(0, client.queuedResultCount());
        assertEquals(List.of(), results(connect("next")), "its second copy could answer a new command");
    }

    @ParameterizedTest
    @CsvSource({"SIGN_IN_REFUSED", "''"})
    void aBusyIsSentAgainWhenFermionProbablyRefusedTheConnection(final String code) {

        ended(false, code.isEmpty() ? null : code, () -> answerWith("busy", "t-1"));
        assertEquals(List.of("t-1"), results(connect("next")));
    }

    @ParameterizedTest
    @CsvSource({"false,busy", "true,busy", "false,interrupted"})
    void aBusyOfAConnectionCutWithoutAWordIsNamedWhenTheNextOneOpens(final boolean spoken, final String kind) {

        final PlainFermionFixtures.Link cut = connect("cut");
        answerWith(kind, "t-1");
        if (spoken) {
            hear(cut, new FermionMsg.Error("c-other", "workflow missing"));
        }
        lose(cut);
        now.addAndGet(TimeUnit.MINUTES.toNanos(1));
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            assertEquals(List.of(), results(connect("next")));
            assertEquals(1, warnings.with("result-unknown correlationId=c-" + kind).size());
        }
    }

    @Test
    void aBusyWhoseSendTimedOutIsNamedAndNotSentTwice() {

        final PlainFermionFixtures.Link link = connect("slow");
        link.onSend = frame -> {
            throw new IllegalStateException("timeout");
        };
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            answerWith("busy", "t-1");
            hear(link, ending(ENDED));
            assertEquals(1, warnings.with("result-unknown correlationId=c-busy").size(), "named once");
        }
        assertEquals(List.of(), results(connect("next")));
    }

    @Test
    void aBusyThatWasNeverHandedOverIsSentOnTheNextConnection() {

        answerWith("busy", "t-1");
        assertEquals(List.of("t-1"), results(connect("next")), "no connection held it");
    }

    @Test
    void theAcknowledgementOfACancelIsNamedWhenItsConnectionEnds() {

        final PlainFermionFixtures.Link link = connect("ended");
        hear(link, new FermionMsg.Cancel("c-gone", "S", "A", "deleted", false, "t-gone"));
        assertEquals(List.of("t-gone"), results(link));
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            hear(link, ending(ENDED));
            assertEquals(1, warnings.with("result-unknown correlationId=c-gone step=S taskId=t-gone").size());
        }
        assertEquals(List.of(), results(connect("next")));
    }

    @Test
    void aResultWithoutAnEntryIsSentAgainAfterAnEndWithoutACodeOnASilentConnection() {

        ended(false, null, this::endWithoutEntry);
        assertEquals(1, client.queuedResultCount(), "an earlier fermion that refuses a token says so");
        ended(true, null, () -> { });
        assertEquals(0, client.queuedResultCount(), "it had spoken: it may have taken it");
    }

    @Test
    void aLateEndWithoutACodeIsNotCalledARefusal() {

        final PlainFermionFixtures.Link former = connect("former");
        end(FAILURE);
        lose(former);
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            connect("current");
            hear(former, ending(null));
            assertEquals(1, warnings.with("result-unknown").size(), "named when the next connection opened, once");
            assertEquals(List.of(), warnings.with("refused"));
        }
    }

    @Test
    void aStartSentAgainIsTheOneSubmitted() {

        final Map<String, Object> payload = new HashMap<>(Map.of("n", 1));
        final PlainFermionFixtures.Link refused = connect("refused");
        client.startWorkflow("w", "s-1", payload);
        payload.put("n", 2);
        hear(refused, ending(REFUSED));
        final PlainFermionFixtures.Link after = connect("next");
        assertEquals(1, after.sent.stream().filter(refused.sent.getLast()::equals).count(), "the same frame");
    }

    /** A payload that cannot be written. */
    static final class Unwritable {

        public String getValue() {

            throw new IllegalStateException("no value");
        }
    }

    @Test
    void aStartThatCannotBeWrittenIsRefusedAtOnce() {

        final Map<String, Object> payload = Map.of("bad", new Unwritable());
        assertThrows(FermionClientException.class, () -> client.startWorkflow("w", "s-1", payload));
        assertEquals(0, client.pendingCount(), "it would hold the others back for ever");
    }

    @Test
    void aStartBeingSentWhenTheRefusalIsReadIsSentAgain() throws InterruptedException {

        final PlainFermionFixtures.Link refused = connect("refused");
        final Thread reader = new Thread(() -> hear(refused, ending(REFUSED)));
        refused.onSend = frame -> {
            reader.start();
            while (reader.getState() != Thread.State.BLOCKED && reader.getState() != Thread.State.TERMINATED) {
                Thread.onSpinWait();
            }
        };
        start("s-1");
        reader.join(TimeUnit.SECONDS.toMillis(20));
        assertEquals(1, client.pendingCount(), "the refusal waits until the start is noted");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"value\":\"SIGN_IN_REFUSED\"}", "[\"SIGN_IN_REFUSED\"]", "7", "true"})
    void aCodeThatIsNotATextIsUnknown(final String code) {

        final PlainFermionFixtures.Link link = connect("silent");
        start("s-1");
        end(FAILURE);
        answerWith("busy", "t-busy");
        final List<FermionMsg.Error> told = new CopyOnWriteArrayList<>();
        client.onWorkflowErrorMessage(told::add);
        assertNull(endpoint.onMessage("{\"t\":\"error\",\"message\":\"over\",\"code\":" + code + "}", link.connection()));
        assertEquals(List.of("close"), link.events, "the end of the connection all the same");
        assertEquals(List.of("over"), told.stream().map(FermionMsg.Error::message).toList());
        assertEquals(0, client.pendingCount(), "never a refusal");
        assertEquals(1, client.queuedResultCount(), "sent again, by its taskId, but not the busy: this is not the silence of an earlier fermion");
    }

    @ParameterizedTest
    @ValueSource(strings = {"nope", "[]", "{\"t\":\"error\",\"message\":{}}", "{\"t\":\"error\",\"message\":{},\"code\":{}}", "{\"t\":\"later\",\"code\":{}}"})
    void anotherUnreadableFrameIsOnlyLogged(final String frame) {

        final PlainFermionFixtures.Link link = connect("silent");
        end(FAILURE);
        assertNull(endpoint.onMessage(frame, link.connection()));
        assertEquals(List.of(), link.events);
        assertTrue(client.isConnected());
    }

    /** A connection whose sends of the starts fail: a time-out, after which fermion may have received them. */
    private PlainFermionFixtures.Link timingOut(final String id) {

        final PlainFermionFixtures.Link link = connect(id);
        link.onSend = frame -> {
            throw new IllegalStateException("timeout");
        };
        return link;
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {ENDED, "SOMETHING_NEW"})
    void aStartWhoseSendFailedIsNamedAtOnceAndNotSentAgain(final String code) {

        final PlainFermionFixtures.Link link = timingOut("silent");
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            start("s-1");
            assertEquals(1, warnings.with("start-unknown count=1 correlationIds=s-1:").size());
            start("s-2");
            assertEquals(1, client.pendingCount(), "the later ones wait: this connection may take nothing more");
            hear(link, ending(code));
            assertEquals(1, warnings.with("start-unknown").size(), "named once");
        }
        assertEquals(List.of("s-2"), starts(connect("next")), "this one had not been sent");
    }

    @Test
    void aStartWhoseSendFailedIsNotSentAgainAtTheNextPing() {

        final PlainFermionFixtures.Link link = timingOut("slow");
        start("s-1");
        start("s-2");
        link.onSend = frame -> { };
        client.reconnect();
        start("s-3");
        assertEquals(List.of("s-1", "s-2", "s-3"), starts(link), "each handed over once");
        assertEquals(0, client.pendingCount());
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            hear(link, ending(ENDED));
            assertEquals(1, warnings.with("start-unknown count=2 correlationIds=s-2, s-3:").size(), "the first is named already");
        }
    }

    @Test
    void aStartWhoseSendFailedIsNotSentAgainAfterAPlainCut() {

        final PlainFermionFixtures.Link link = timingOut("cut");
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            start("s-1");
            lose(link);
            assertEquals(List.of(), starts(connect("next")));
            assertEquals(1, warnings.with("s-1").size(), "named once");
        }
    }

    @Test
    void aReplayedStartWhoseSendFailedLeavesTheQueueAndTheOthersWait() {

        start("s-1");
        start("s-2");
        final PlainFermionFixtures.Link link = new PlainFermionFixtures.Link("slow");
        link.onSend = frame -> {
            if (frame.contains("s-1")) {
                throw new IllegalStateException("timeout");
            }
        };
        next[0] = link;
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            client.connect();
            assertEquals(1, warnings.with("start-unknown count=1 correlationIds=s-1:").size());
        }
        assertEquals(List.of("s-1"), starts(link));
        assertEquals(1, client.pendingCount());
        client.reconnect();
        assertEquals(List.of("s-1", "s-2"), starts(link));
    }

    @Test
    void theStartsOfARefusedConnectionGoOutAgainInOrderTheFailedOneTooBeforeThoseThatWaited() {

        final PlainFermionFixtures.Link link = connect("refused");
        start("s-1");
        link.onSend = frame -> {
            throw new IllegalStateException("timeout");
        };
        start("s-2");
        start("s-3");
        hear(link, ending(REFUSED));
        assertEquals(List.of("s-1", "s-2", "s-3"), starts(connect("next")));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {REFUSED, ENDED, "SOMETHING_NEW"})
    void aStartThatNeverLeftBecauseItsConnectionHadClosedWaitsForTheNextOne(final String code) {

        start("s-1");
        start("s-2");
        final PlainFermionFixtures.Link link = new PlainFermionFixtures.Link("closing");
        link.onSend = frame -> {
            if (!link.open) {
                throw new IllegalStateException("closed");
            }
            link.open = !frame.contains("s-1");
        };
        next[0] = link;
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            client.connect();
            hear(link, ending(code));
            assertEquals(List.of(), warnings.with("s-2"));
        }
        assertEquals(REFUSED.equals(code) ? List.of("s-1", "s-2") : List.of("s-2"), starts(connect("next")));
    }

    @Test
    void aConnectionSilentForLongThenRefusedLosesNothing() {

        final PlainFermionFixtures.Link link = connect("slow sign-in");
        start("s-1");
        end(SUCCESS);
        end(FAILURE);
        now.addAndGet(TimeUnit.HOURS.toNanos(1));
        end("t-later");
        hear(link, ending(REFUSED));
        final PlainFermionFixtures.Link after = connect("next");
        assertEquals(List.of(SUCCESS, FAILURE, "t-later"), results(after), "whatever the time: fermion had not signed the node in");
        assertEquals(List.of("s-1"), starts(after));
    }

    /** What fermion answers to the pings sent so far. */
    private void answerPings(final PlainFermionFixtures.Link link) {

        link.pings.forEach(ping -> endpoint.onPong(ping, link.connection()));
    }

    @Test
    void aStartIsProbablyDeliveredOnceAPingSentAfterItWasAnswered() {

        final PlainFermionFixtures.Link link = connect("quiet");
        start("s-old");
        client.reconnect();
        start("s-new");
        answerPings(link);
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            hear(link, ending(ENDED));
            assertEquals(1, warnings.with("start-unknown count=1 correlationIds=s-new:").size(), "sent after the ping, though before its answer");
            assertEquals(1, warnings.notes("start-unconfirmed count=1 correlationIds=s-old:").size(), "said all the same, not as a warning");
        }
    }

    @Test
    void anotherPongSaysNothing() {

        final PlainFermionFixtures.Link link = connect("quiet");
        start("s-1");
        endpoint.onPong(Buffer.buffer("ping"), link.connection());
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            hear(link, ending(ENDED));
            assertEquals(1, warnings.with("start-unknown").size());
        }
    }

    @Test
    void aStartLostOnAConnectionThatDiesUnseenIsUnknownHoweverLateThePingThatFails() {

        final PlainFermionFixtures.Link link = connect("dead");
        start("s-1");
        now.addAndGet(TimeUnit.SECONDS.toNanos(60));
        link.pingFails = true;
        final PlainFermionFixtures.Link after = new PlainFermionFixtures.Link("next");
        next[0] = after;
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            client.reconnect();
            assertEquals(1, warnings.with("start-unknown count=1 correlationIds=s-1:").size());
        }
        assertTrue(client.isConnected());
        assertEquals(List.of(), starts(after));
    }

    @Test
    void anHourWithoutANetworkAfterAPingThatFailsIsNotLifeOfTheConnection() {

        final PlainFermionFixtures.Link link = connect("dead");
        hear(link, new FermionMsg.Error("c-other", "workflow missing"));
        start("s-1");
        end(FAILURE);
        link.pingFails = true;
        next[0] = null;
        client.reconnect();
        assertFalse(client.isConnected());
        now.addAndGet(TimeUnit.HOURS.toNanos(1));
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class); CapturedWarnings results = new CapturedWarnings(ResultOutbox.class)) {
            connect("next");
            assertEquals(1, warnings.with("start-unknown count=1 correlationIds=s-1:").size(), "no close callback came");
            assertEquals(1, results.with("result-unknown correlationId=c-" + FAILURE).size(), "nor is it for a result");
        }
    }

    @Test
    void theAcknowledgementsOfCancelsAreNotCountedAsDroppedResults() {

        end(FAILURE);
        for (int i = 0; i <= client.config.resultQueueSize(); i++) {
            assertNull(endpoint.onMessage(mapper.writeValueAsString(new FermionMsg.Cancel("c-gone", "S", "A", "deleted", false, "x-" + i)), new PlainFermionFixtures.Link("gone").connection()));
        }
        assertEquals(0, client.droppedResultCount());
        assertEquals(1 + client.config.resultQueueSize(), client.queuedResultCount());
    }

    @Test
    void theStartsOfAConnectionCutWithoutAWordAreNamedWhenTheNextOneOpens() {

        final PlainFermionFixtures.Link cut = connect("cut");
        start("s-1");
        start("s-2");
        lose(cut);
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            final PlainFermionFixtures.Link current = connect("current");
            assertEquals(1, warnings.with("start-unknown count=2 correlationIds=s-1, s-2:").size());
            hear(cut, ending(ENDED));
            assertEquals(1, warnings.with("start-unknown").size(), "not named twice");
            start("s-3");
            hear(current, new FermionMsg.Error("c-other", "workflow missing"));
            lose(current);
            connect("next");
            assertEquals(1, warnings.with("start-unknown").size(), "fermion spoke after that one");
        }
    }

    @Test
    void theNamesOfTheStartsAreBounded() {

        final int count = 2 + 2 * SentStarts.NAMED;
        final PlainFermionFixtures.Link link = connect("silent");
        for (int i = 1; i <= count; i++) {
            start("s-" + i);
        }
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            hear(link, ending(ENDED));
            assertEquals(1, warnings.with("start-unknown count=202 correlationIds=s-1, s-2, ").size());
            assertEquals(1, warnings.with(", s-100 and 102 more:").size());
            assertEquals(1, warnings.with("correlationIds=").size(), "one line");
        }
        final PlainFermionFixtures.Link refused = connect("refused");
        for (int i = 1; i <= count; i++) {
            start("r-" + i);
        }
        try (CapturedWarnings warnings = new CapturedWarnings(FermionClient.class)) {
            hear(refused, ending(REFUSED));
            assertEquals(1, warnings.with("starts-lost count=200 correlationIds=r-3, ").size());
            assertEquals(1, warnings.with(", r-102 and 100 more:").size());
        }
    }
}
