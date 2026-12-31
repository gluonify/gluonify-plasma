package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.fermion.FermionMsg;
import io.quarkus.websockets.next.WebSocketClientConnection;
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

    final ResultOutbox outbox = new ResultOutbox(() -> PlainFermionFixtures.config(Map.of("sendTimeout", Duration.ofMillis(200))), () -> mapper);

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
        assertFalse(outbox.ended("former", Ending.REFUSED));
        assertTrue(outbox.ended(link.id, Ending.REFUSED));
        assertEquals(ResultOutbox.REMEMBERED_COUNT, outbox.waiting());
        assertNotNull(outbox.successOf("t-0"), "remembered as delivered");
        assertFalse(outbox.ended(link.id, Ending.REFUSED));
        assertEquals(ResultOutbox.REMEMBERED_COUNT, outbox.waiting(), "one refusal for each connection");
    }

    @Test
    void aWaitingSuccessDroppedByTheBoundIsNoLongerAnAnswer() {

        final ResultOutbox small = new ResultOutbox(() -> PlainFermionFixtures.config(Map.of("resultQueueSize", 1)), () -> mapper);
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

    /** A connection on which every send fails, and what the replay does on it, twice: the pings of the client try again on the same one. */
    private void replayFailingOn(final String id, final boolean accepted) {

        final PlainFermionFixtures.Link failing = new PlainFermionFixtures.Link(id);
        failing.sendFailures = Integer.MAX_VALUE;
        outbox.opened(id);
        if (accepted) {
            outbox.accepted(id);
        }
        final WebSocketClientConnection connection = failing.connection();
        assertThrows(RuntimeException.class, () -> outbox.replay(connection));
        if (outbox.waiting() > 0) {
            assertThrows(RuntimeException.class, () -> outbox.replay(connection));
        }
    }

    @Test
    void aResultWhoseSendFailsOnTenAcceptedConnectionsLeavesTheQueueWithAWarning() {

        succeed("t-stuck", false);
        succeed("t-next", false);
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            for (int i = 1; i < 10; i++) {
                replayFailingOn("accepted-" + i, true);
                replayFailingOn("silent-" + i, false);
                assertEquals(2, outbox.waiting(), "a connection fermion may still refuse counts for nothing");
            }
            assertEquals(List.of(), warnings.with("t-stuck"));
            outbox.opened("last");
            outbox.accepted("last");
            final PlainFermionFixtures.Link last = new PlainFermionFixtures.Link("last");
            last.sendFailures = 1;
            final WebSocketClientConnection connection = last.connection();
            assertThrows(RuntimeException.class, () -> outbox.replay(connection));
            assertEquals(1, warnings.with("result-given-up correlationId=c-t-stuck step=S taskId=t-stuck").size());
            assertEquals(1, outbox.waiting());
            assertEquals(0, outbox.dropped());
            assertNotNull(outbox.successOf("t-stuck"), "it answers a resend, so the task does not run again");
            outbox.replay(connection);
            assertEquals(0, outbox.waiting(), "the others go out");
        }
    }

    @Test
    void theFailuresOfOneResultDoNotCountForAnother() {

        succeed("t-1", false);
        for (int i = 1; i < 10; i++) {
            replayFailingOn("before-" + i, true);
        }
        outbox.opened(link.id);
        outbox.accepted(link.id);
        outbox.replay(link.connection());
        assertEquals(1, link.sent.size());
        succeed("t-2", false);
        for (int i = 1; i < 10; i++) {
            replayFailingOn("after-" + i, true);
        }
        assertEquals(1, outbox.waiting());
    }

    private void giveUpTheOldest() {

        for (int i = 1; i <= ResultOutbox.FAILED_CONNECTIONS; i++) {
            replayFailingOn("giving-up-" + i, true);
        }
    }

    @Test
    void aGivenUpResultThatCannotAnswerAResendIsDropped() {

        outbox.send(null, false, FermionMsg.Result.failure(command("t-failed"), "disk is gone", "STORAGE"), "a failure");
        giveUpTheOldest();
        assertEquals(1, outbox.dropped(), "a failure invites a retry: never an answer");
        outbox.send(null, false, FermionMsg.Result.ok(command("t-big"), Map.of()), "x".repeat((int) ResultOutbox.REMEMBERED_BYTES + 1));
        giveUpTheOldest();
        assertEquals(2, outbox.dropped());
        assertNull(outbox.successOf("t-big"), "larger than the memory");
        assertEquals(0, outbox.waiting());
    }

    @Test
    void aSendThatSucceedsStartsTheCountAgainEvenWhenTheConnectionIsThenRefused() {

        succeed("t-1", false);
        for (int i = 1; i < ResultOutbox.FAILED_CONNECTIONS; i++) {
            replayFailingOn("before-" + i, true);
        }
        outbox.opened(link.id);
        outbox.replay(link.connection());
        assertTrue(outbox.ended(link.id, Ending.REFUSED));
        replayFailingOn("after", true);
        assertEquals(1, outbox.waiting(), "not ten in a row");
    }

    private void failOnePastTheBound() {

        outbox.opened(link.id);
        for (int i = 0; i <= ResultOutbox.REMEMBERED_COUNT; i++) {
            fail("f-" + i + ".");
        }
    }

    @Test
    void aRefusalNamesTheResultsPastTheBoundThatDoNotWaitAgain() {

        failOnePastTheBound();
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            assertTrue(outbox.ended(link.id, Ending.REFUSED));
            assertEquals(1, warnings.with("result-lost").size());
            assertEquals(1, warnings.with("taskId=f-0.").size());
        }
    }

    @Test
    void aRefusalReadTooLateNamesThemToo() {

        failOnePastTheBound();
        outbox.opened("next");
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            assertFalse(outbox.ended(link.id, Ending.REFUSED));
            assertEquals(ResultOutbox.REMEMBERED_COUNT + 1, warnings.with("result-lost").size());
            outbox.opened("last");
            assertFalse(outbox.ended("next", Ending.ENDED), "nothing was sent on that one");
            assertEquals(List.of(), warnings.with("result-unknown"));
        }
    }

    @Test
    void onlyTheLastOnesPastTheBoundAreNamed() {

        failOnePastTheBound();
        for (int i = 1; i <= ResultOutbox.REMEMBERED_COUNT; i++) {
            fail("g-" + i + ".");
        }
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            assertTrue(outbox.ended(link.id, Ending.REFUSED));
            assertEquals(ResultOutbox.REMEMBERED_COUNT, warnings.with("result-lost").size());
            assertEquals(List.of(), warnings.with("taskId=f-0."), "the names are bounded too");
        }
    }

    @Test
    void aLateClosingErrorOfAnAcceptedConnectionNamesNothing() {

        failOnePastTheBound();
        outbox.accepted(link.id);
        outbox.opened("next");
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            assertFalse(outbox.ended(link.id, Ending.REFUSED));
            assertEquals(List.of(), warnings.with("result-lost"), "fermion had accepted it: they are delivered");
        }
    }

    @Test
    void aResultWhoseConnectionIsClosedWhileItLeavesIsNotDelivered() {

        outbox.opened(link.id);
        outbox.accepted(link.id);
        link.onSend = frame -> link.open = false;
        fail("t-cut");
        assertEquals(1, link.sent.size(), "its last frame left all the same");
        assertEquals(1, outbox.waiting());
        final PlainFermionFixtures.Link next = new PlainFermionFixtures.Link("next");
        next.onSend = frame -> next.open = false;
        outbox.opened(next.id);
        final WebSocketClientConnection connection = next.connection();
        assertThrows(IllegalStateException.class, () -> outbox.replay(connection));
        assertEquals(1, outbox.waiting(), "nor by a replay");
    }

    private void succeedLong(final String taskId) {

        final FermionMsg.Result result = FermionMsg.Result.ok(command(taskId), Map.of("text", "x".repeat(ResultOutbox.ONE_FRAME)));
        outbox.send(null, false, result, mapper.writeValueAsString(result));
    }

    /** A connection fermion ends without having said anything else on it. */
    private List<FermionMsg.Result> replayEndedBy(final String id, final Ending ending) {

        final PlainFermionFixtures.Link ended = new PlainFermionFixtures.Link(id);
        outbox.opened(id);
        outbox.replay(ended.connection());
        assertTrue(outbox.ended(id, ending));
        return ended.sent.stream().map(frame -> (FermionMsg.Result) mapper.readValue(frame, FermionMsg.class)).toList();
    }

    @Test
    void aLongResultThatEndsTenSignedInConnectionsBecomesAFailure() {

        fail("t-short");
        succeedLong("t-long");
        succeedLong("t-after");
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            for (int i = 1; i <= ResultOutbox.FAILED_CONNECTIONS; i++) {
                assertEquals(List.of(), warnings.with("result-given-up"));
                replayEndedBy("refused-" + i, Ending.REFUSED);
                replayEndedBy("unknown-" + i, Ending.UNKNOWN);
                replayEndedBy("ended-" + i, Ending.ENDED);
            }
            assertEquals(1, warnings.with("result-given-up correlationId=c-t-long step=S taskId=t-long").size());
            assertEquals(1, warnings.with("result-given-up").size(), "one at a time: the first may be the only cause");
        }
        final List<FermionMsg.Result> sent = replayEndedBy("then", Ending.ENDED);
        assertEquals(List.of("t-long", "t-after"), sent.stream().map(FermionMsg.Result::taskId).filter(id -> !"t-short".equals(id)).toList(), "in its place");
        final FermionMsg.Result instead = sent.stream().filter(result -> "t-long".equals(result.taskId())).findFirst().orElseThrow();
        assertFalse(instead.success());
        assertEquals("RESULT_NOT_DELIVERABLE", instead.errorKind());
        assertEquals("c-t-long/A/S", instead.correlationId() + "/" + instead.action() + "/" + instead.stepId());
        assertNull(outbox.successOf("t-long"), "a resend would end the connection again");
        assertNotNull(outbox.successOf("t-after"));
    }

    @Test
    void aShortResultIsSentUntilItPasses() {

        succeed("t-short", false);
        for (int i = 1; i <= 2 * ResultOutbox.FAILED_CONNECTIONS; i++) {
            replayEndedBy("ended-" + i, Ending.ENDED);
        }
        assertNotNull(outbox.successOf("t-short"), "it cannot be over a limit of size");
    }

    @Test
    void aResultWithoutAnEntryWhoseConnectionIsClosedWhileItLeavesIsNamedAndNotSentTwice() {

        final FermionMsg.Result result = FermionMsg.Result.failure(command(null), "disk is gone", "STORAGE");
        final String frame = mapper.writeValueAsString(result);
        link.onSend = _ -> link.open = false;
        outbox.opened(link.id);
        outbox.accepted(link.id);
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            outbox.send(link.connection(), false, result, frame);
            assertEquals(1, warnings.with("result-unknown correlationId=c-null").size());
        }
        assertEquals(0, outbox.waiting(), "fermion may have read it, and would not recognise a second one");
        outbox.send(null, false, result, frame);
        final PlainFermionFixtures.Link refused = new PlainFermionFixtures.Link("refused");
        refused.onSend = _ -> refused.open = false;
        outbox.opened(refused.id);
        outbox.replay(refused.connection());
        assertEquals(0, outbox.waiting(), "nor by a replay");
        assertTrue(outbox.ended(refused.id, Ending.REFUSED));
        assertEquals(1, outbox.waiting(), "a refusal says that nothing was applied");
    }
}
