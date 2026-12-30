package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.fermion.FermionMsg;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private final PlainFermionFixtures.Link[] next = new PlainFermionFixtures.Link[1];

    private final FermionClient client =
            PlainFermionFixtures.client(Map.of("url", Optional.of("ws://localhost:1")), next, new CopyOnWriteArrayList<>(), mapper, () -> "tok");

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
        hear(link, new FermionMsg.Error(null, "closed after an error"));
        assertEquals(0, client.queuedResultCount(), "delivered: this is not a refusal of the connection");
        assertNotNull(client.successOf(SUCCESS));
        assertEquals(List.of(), link.events, "not closed here");
        lose(link);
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
            hear(former, new FermionMsg.Error(null, "invalid token"));
            hear(former, new FermionMsg.Error(null, "invalid token"));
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
}
