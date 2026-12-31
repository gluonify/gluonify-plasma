package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.fermion.FermionMsg;
import io.quarkus.websockets.next.WebSocketClientConnection;
import java.math.BigInteger;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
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

    final AtomicLong now = new AtomicLong(Long.MIN_VALUE / 2);

    final ResultOutbox outbox = new ResultOutbox(() -> PlainFermionFixtures.config(Map.of("sendTimeout", Duration.ofMillis(200))), () -> mapper, now::get);

    static FermionMsg.Command command(final String taskId) {

        return new FermionMsg.Command("c-" + taskId, null, "A", Map.of(), "S", taskId);
    }

    void succeed(final String taskId, final boolean connected) {

        final FermionMsg.Result result = FermionMsg.Result.ok(command(taskId), Map.of());
        outbox.send(connected ? link.connection() : null, false, result, mapper.writeValueAsString(result));
    }

    void fail(final String taskId) {

        fail(taskId, link.connection());
    }

    void fail(final String taskId, final WebSocketClientConnection connection) {

        final FermionMsg.Result result = FermionMsg.Result.failure(command(taskId), "disk is gone", "STORAGE");
        outbox.send(connection, false, result, mapper.writeValueAsString(result));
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
        assertNotNull(outbox.successOf("t-0"), "the last seconds are followed beside the memory");
        now.addAndGet(RecentResults.PROBATION.toNanos());
        succeed("t-last", true);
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

        final ResultOutbox small = new ResultOutbox(() -> PlainFermionFixtures.config(Map.of("resultQueueSize", 1)), () -> mapper, now::get);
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
    void aLongResultThatCannotBeReadBackIsReplacedAndTheOthersAreKept() {

        final FermionMsg.Result unreadable = FermionMsg.Result.ok(command("t-long"), Map.of("n", new BigInteger("9".repeat(ResultOutbox.ONE_FRAME))));
        outbox.send(null, false, unreadable, mapper.writeValueAsString(unreadable));
        fail("t-short", null);
        for (int i = 1; i <= ResultOutbox.FAILED_CONNECTIONS; i++) {
            final String id = "ended-" + i;
            outbox.opened(id);
            outbox.replay(new PlainFermionFixtures.Link(id).connection());
            assertTrue(outbox.ended(id, Ending.ENDED));
        }
        final List<FermionMsg.Result> sent = replayEndedBy("then", Ending.ENDED);
        assertEquals(List.of("t-long:RESULT_NOT_DELIVERABLE", "t-short:STORAGE"), sent.stream().map(result -> result.taskId() + ":" + result.errorKind()).toList());
    }

    @Test
    void theEndsOfOneLongResultDoNotCountForTheNext() {

        succeedLong("t-1");
        succeedLong("t-2");
        for (int i = 1; i < ResultOutbox.FAILED_CONNECTIONS; i++) {
            replayEndedBy("first-" + i, Ending.ENDED);
        }
        outbox.cancel(new FermionMsg.Cancel("c-t-1", "S", "A", "deleted", false, "t-1"));
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            for (int i = 1; i < ResultOutbox.FAILED_CONNECTIONS; i++) {
                replayEndedBy("second-" + i, Ending.ENDED);
            }
            assertEquals(List.of(), warnings.with("result-given-up"));
            replayEndedBy("last", Ending.ENDED);
            assertEquals(1, warnings.with("result-given-up correlationId=c-t-2").size());
        }
    }

    @Test
    void theEndsOfALongResultAreCountedHoweverFarApart() {

        succeedLong("t-long");
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            for (int i = 1; i <= ResultOutbox.FAILED_CONNECTIONS; i++) {
                assertEquals(List.of(), warnings.with("result-given-up"));
                pass(Duration.ofMinutes(i));
                replayEndedBy("ended-" + i, Ending.ENDED);
            }
            assertEquals(1, warnings.with("result-given-up correlationId=c-t-long").size());
        }
    }

    @Test
    void theResultsOfARefusedConnectionGoOutAgainBeforeThoseThatWaited() {

        outbox.opened(link.id);
        fail("t-1");
        fail("t-2", null);
        assertTrue(outbox.ended(link.id, Ending.REFUSED));
        assertEquals(List.of("t-1", "t-2"), replayEndedBy("next", Ending.ENDED).stream().map(FermionMsg.Result::taskId).toList());
    }

    @Test
    void theAcknowledgementsOfCancelsPushOutNoResult() {

        final ResultOutbox small = new ResultOutbox(() -> PlainFermionFixtures.config(Map.of("resultQueueSize", 2)), () -> mapper, now::get);
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            for (int i = 1; i <= 2; i++) {
                final FermionMsg.Result result = FermionMsg.Result.ok(command("t-" + i), Map.of());
                small.send(null, false, result, mapper.writeValueAsString(result));
            }
            for (int i = 1; i <= 5; i++) {
                final FermionMsg.Result told = FermionMsg.Result.interrupted(new FermionMsg.Cancel("c-x", "S", "A", "deleted", false, "x-" + i));
                small.send(null, false, ResultQueue.Queued.acknowledgement(told, mapper.writeValueAsString(told)));
            }
            assertEquals(0, small.dropped(), "no task runs again for them");
            assertEquals(List.of(), warnings.with("result-dropped"));
            assertEquals(3, warnings.notes("acknowledgement-dropped").size());
        }
        small.opened(link.id);
        small.replay(link.connection());
        assertEquals(List.of("t-1", "t-2", "x-4", "x-5"),
                link.sent.stream().map(frame -> ((FermionMsg.Result) mapper.readValue(frame, FermionMsg.class)).taskId()).toList(), "the last ones, within a bound of their own");
    }

    @Test
    void anInterruptedResultOfATaskThatRanIsAResultLikeAnyOther() {

        final ResultOutbox small = new ResultOutbox(() -> PlainFermionFixtures.config(Map.of("resultQueueSize", 1)), () -> mapper, now::get);
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            for (int i = 1; i <= 2; i++) {
                final FermionMsg.Result result = FermionMsg.Result.failure(command("t-" + i), "stopped", FermionMsg.Cancel.INTERRUPTED);
                small.send(null, false, result, mapper.writeValueAsString(result));
            }
            assertEquals(1, warnings.with("result-dropped correlationId=c-t-1").size());
        }
        assertEquals(1, small.dropped(), "dropped, warned and counted");
    }

    private static final Duration NEARLY = RecentResults.PROBATION.minusNanos(1);

    private void pass(final Duration time) {

        now.addAndGet(time.toNanos());
    }

    @Test
    void onceFermionSpokeAResultCountsAsDeliveredAfterTenSeconds() {

        outbox.opened(link.id);
        fail("t-old");
        pass(Duration.ofHours(1));
        outbox.accepted(link.id);
        pass(NEARLY);
        fail("t-new");
        assertTrue(outbox.ended(link.id, Ending.ENDED));
        assertEquals(2, outbox.waiting(), "the ten seconds of a result sent before fermion spoke begin when it does");
        final PlainFermionFixtures.Link next = new PlainFermionFixtures.Link("next");
        outbox.opened(next.id);
        outbox.accepted(next.id);
        outbox.replay(next.connection());
        pass(RecentResults.PROBATION);
        fail("t-last", next.connection());
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            assertTrue(outbox.ended(next.id, Ending.ENDED));
            assertEquals(List.of(), warnings.with("result-"), "the first two are delivered");
        }
        assertEquals(1, outbox.waiting());
    }

    @Test
    void theTenSecondsStopWhenTheConnectionCloses() {

        outbox.opened(link.id);
        outbox.accepted(link.id);
        fail("t-1");
        pass(NEARLY);
        outbox.closed("another");
        outbox.closed(link.id);
        pass(Duration.ofMinutes(1));
        outbox.closed(link.id);
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            outbox.opened("next");
            assertEquals(1, warnings.with("result-unknown correlationId=c-t-1").size(), "cut just after it, however late the next connection opens");
        }
    }

    @Test
    void theResultsPastTheBoundJustBeforeTheEndAreNamedOrCounted() {

        failOnePastTheBound();
        outbox.accepted(link.id);
        for (int i = 0; i <= ResultOutbox.REMEMBERED_COUNT; i++) {
            fail("g-" + i + ".");
        }
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            assertTrue(outbox.ended(link.id, Ending.ENDED));
            assertEquals(ResultOutbox.REMEMBERED_COUNT, warnings.with("result-unknown").size());
            assertEquals(1, warnings.with("results-unknown others=2 ").size());
        }
        assertEquals(ResultOutbox.REMEMBERED_COUNT, outbox.waiting());
    }

    @Test
    void theResultsPastTheBoundAreForgottenOnceTheConnectionHasOutlivedThem() {

        failOnePastTheBound();
        outbox.accepted(link.id);
        pass(RecentResults.PROBATION);
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            assertTrue(outbox.ended(link.id, Ending.ENDED));
            assertEquals(List.of(), warnings.with("unknown"));
        }
        assertEquals(0, outbox.waiting());
    }

    @Test
    void aLongResultWithoutAnEntryIsSentAgainExceptAfterAnUnknownCodeOnASilentConnection() {

        final FermionMsg.Result result = FermionMsg.Result.ok(command(null), Map.of("text", "x".repeat(ResultOutbox.ONE_FRAME)));
        outbox.send(null, false, result, mapper.writeValueAsString(result));
        replayEndedBy("ended", Ending.ENDED);
        assertEquals(1, outbox.waiting(), "a copy is worth the risk: a long task would run again");
        outbox.opened(link.id);
        outbox.replay(link.connection());
        outbox.accepted(link.id);
        assertTrue(outbox.ended(link.id, Ending.UNKNOWN));
        assertEquals(1, outbox.waiting());
        replayEndedBy("unknown", Ending.UNKNOWN);
        assertEquals(0, outbox.waiting());
    }

    @Test
    void aLongResultThatEndsTenConnectionsFermionSpokeOnBecomesAFailureToo() {

        succeedLong("t-long");
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            for (int i = 1; i <= ResultOutbox.FAILED_CONNECTIONS; i++) {
                assertEquals(List.of(), warnings.with("result-given-up"));
                outbox.opened("spoken-" + i);
                outbox.replay(new PlainFermionFixtures.Link("spoken-" + i).connection());
                outbox.accepted("spoken-" + i);
                assertTrue(outbox.ended("spoken-" + i, i % 2 == 0 ? Ending.UNSAID : Ending.ENDED));
            }
            assertEquals(1, warnings.with("result-given-up").size());
        }
    }

    @Test
    void aFailureIsNotSentOnceMoreWhenItsTaskRunsAgain() {

        outbox.runsAgain("t-unknown");
        fail("t-sent");
        outbox.runsAgain("t-sent");
        assertTrue(outbox.ended(null, Ending.ENDED));
        assertEquals(0, outbox.waiting(), "it would end the new run");
        fail("t-waiting", null);
        outbox.runsAgain("t-waiting");
        assertEquals(0, outbox.waiting());
    }

    @Test
    void aBusyThatFailsStopsTheReplayAndTheOthersWait() {

        final FermionMsg.Result busy = FermionMsg.Result.failure(command("t-busy"), "no room", "busy");
        outbox.send(null, false, busy, mapper.writeValueAsString(busy));
        link.sendFailures = 1;
        outbox.opened(link.id);
        try (CapturedWarnings warnings = new CapturedWarnings(ResultOutbox.class)) {
            fail("t-1");
            assertEquals(1, warnings.with("result-unknown correlationId=c-t-busy").size());
        }
        assertEquals(1, outbox.waiting(), "the one behind it was not sent");
        assertEquals(List.of(), link.sent);
    }

    @Test
    void aBusyWhoseConnectionWasAlreadyClosedWaits() {

        final FermionMsg.Result busy = FermionMsg.Result.failure(command("t-busy"), "no room", "busy");
        outbox.send(null, false, busy, mapper.writeValueAsString(busy));
        link.open = false;
        link.sendFailures = 1;
        outbox.opened(link.id);
        final WebSocketClientConnection connection = link.connection();
        assertThrows(IllegalStateException.class, () -> outbox.replay(connection));
        assertEquals(1, outbox.waiting(), "nothing was handed over");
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
        final WebSocketClientConnection connection = refused.connection();
        assertThrows(IllegalStateException.class, () -> outbox.replay(connection), "nothing more goes out on it");
        assertEquals(0, outbox.waiting(), "nor by a replay");
        assertTrue(outbox.ended(refused.id, Ending.REFUSED));
        assertEquals(1, outbox.waiting(), "a refusal says that nothing was applied");
    }
}
