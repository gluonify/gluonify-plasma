package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.fermion.FermionMsg;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The outbox of the task results: sent on the connection held now or kept for the next one, the successes remembered (bounded) to answer a
 * resend, never a failure, and the stop.
 *
 * @author David CABILLIC
 */
class ResultOutboxTest {

    final ObjectMapper mapper = JsonMapper.builder().build();

    final PlainFermionFixtures.Link link = new PlainFermionFixtures.Link("c-1");

    final ResultOutbox outbox = new ResultOutbox(() -> PlainFermionFixtures.config(Map.of("sendTimeout", Duration.ofMillis(200))));

    static FermionMsg.Command command(final String taskId) {

        return new FermionMsg.Command("c-" + taskId, null, "A", Map.of(), "S", taskId);
    }

    void succeed(final String taskId, final boolean connected) {

        final FermionMsg.Result result = FermionMsg.Result.ok(command(taskId), Map.of());
        outbox.send(connected ? link.connection() : null, false, result, mapper.writeValueAsString(result));
    }

    void fail(final String taskId) {

        final FermionMsg.Result result = FermionMsg.Result.failure(command(taskId), "disk is gone", "STORAGE");
        outbox.send(link.connection(), false, result, mapper.writeValueAsString(result));
    }

    @Test
    void aSuccessSentIsRememberedAndAnsweredAgainButNotAFailure() {

        succeed("t-1", true);
        fail("t-2");
        assertEquals(2, link.sent.size());
        assertEquals(link.sent.getFirst(), outbox.successOf("t-1"));
        assertNull(outbox.successOf("t-2"), "a failure invites a retry: never an answer");
        assertNull(outbox.successOf(null));
        outbox.answer(link.connection(), "t-1");
        assertEquals(link.sent.getFirst(), link.sent.getLast(), "the same frame again");
        outbox.answer(link.connection(), "t-2");
        assertEquals(3, link.sent.size(), "nothing for an unknown success");
    }

    @Test
    void aWaitingSuccessAnswersByTheReplay() {

        succeed("t-1", false);
        assertEquals(1, outbox.waiting());
        assertNotNull(outbox.successOf("t-1"), "known while it waits");
        outbox.answer(null, "t-1");
        link.open = false;
        outbox.answer(link.connection(), "t-1");
        assertTrue(link.sent.isEmpty(), "no connection: nothing to answer on");
        link.open = true;
        outbox.answer(link.connection(), "t-1");
        assertEquals(1, link.sent.size());
        assertEquals(0, outbox.waiting());
        assertEquals(link.sent.getFirst(), outbox.successOf("t-1"), "remembered once sent");
    }

    @Test
    void theMemoryOfTheSuccessesIsBoundedOldestFirst() {

        outbox.opened(link.id);
        outbox.accepted(link.id);
        for (int i = 0; i <= ResultOutbox.REMEMBERED_COUNT; i++) {
            succeed("t-" + i, true);
        }
        assertNull(outbox.successOf("t-0"), "the oldest is forgotten");
        assertNotNull(outbox.successOf("t-1"));
        final FermionMsg.Result big = FermionMsg.Result.ok(command("t-big"), Map.of("blob", "x".repeat((int) ResultOutbox.REMEMBERED_BYTES)));
        outbox.send(link.connection(), false, big, mapper.writeValueAsString(big));
        assertNull(outbox.successOf("t-big"), "larger than the memory: sent, not remembered");
        assertNotNull(outbox.successOf("t-1"), "and it evicts nothing else");
    }

    @Test
    void theResultsSentBeforeFermionSpokeAreBoundedTheOldestTakenForDelivered() {

        outbox.opened(link.id);
        for (int i = 0; i <= ResultOutbox.REMEMBERED_COUNT; i++) {
            succeed("t-" + i, true);
        }
        assertFalse(outbox.refused("former"));
        assertTrue(outbox.refused(link.id));
        assertEquals(ResultOutbox.REMEMBERED_COUNT, outbox.waiting());
        assertNotNull(outbox.successOf("t-0"), "remembered as delivered");
        assertFalse(outbox.refused(link.id));
        assertEquals(ResultOutbox.REMEMBERED_COUNT, outbox.waiting(), "one refusal for each connection");
    }

    @Test
    void aWaitingSuccessDroppedByTheBoundIsNoLongerAnAnswer() {

        final ResultOutbox small = new ResultOutbox(() -> PlainFermionFixtures.config(Map.of("resultQueueSize", 1)));
        for (final String id : List.of("t-1", "t-2")) {
            final FermionMsg.Result result = FermionMsg.Result.ok(command(id), Map.of());
            small.send(null, false, result, mapper.writeValueAsString(result));
        }
        assertEquals(1, small.dropped());
        assertNull(small.successOf("t-1"), "dropped: fermion resends it and it runs again");
        assertNotNull(small.successOf("t-2"));
    }

    @Test
    void aCancelForgetsTheWaitingAndTheRememberedResultsOfItsTask() {

        succeed("t-1", true);
        succeed("t-2", false);
        assertEquals(0, outbox.cancel(new FermionMsg.Cancel("c-t-1", "S", "A", "deleted", false, "t-1")), "nothing waiting for t-1");
        assertNull(outbox.successOf("t-1"));
        assertEquals(1, outbox.cancel(new FermionMsg.Cancel("c-t-2", "S", "A", "deleted", false, "t-2")));
        assertNull(outbox.successOf("t-2"));
        assertEquals(0, outbox.waiting());
    }

    @Test
    void duringTheStopAResultIsStillSentOnAnOpenConnectionAndDroppedOtherwise() {

        final FermionMsg.Result result = FermionMsg.Result.ok(command("t-1"), Map.of());
        outbox.send(link.connection(), true, result, mapper.writeValueAsString(result));
        assertEquals(1, link.sent.size(), "the connection is still open: sent");
        outbox.send(null, true, result, mapper.writeValueAsString(result));
        assertEquals(0, outbox.waiting(), "no connection while stopping: dropped, not kept");
    }

    @Test
    void aStalledSendFailsWithinTheBoundAndTheResultWaits() {

        link.stalls = true;
        final long start = System.nanoTime();
        succeed("t-1", true);
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(10)) < 0);
        assertEquals(1, outbox.waiting());
        outbox.answer(link.connection(), "t-1");
        assertEquals(1, outbox.waiting(), "the answer's replay timed out too: kept");
        assertEquals(2, link.stalled.get());
    }
}
