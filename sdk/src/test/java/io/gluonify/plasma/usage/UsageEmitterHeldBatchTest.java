package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Head of line (round 68, plasma plan "Usage emitter: head-of-line blocking"): the order stays oldest first; the age of the oldest pending batch
 * is in {@link UsageEmitter.Status}, and a batch the calorimeter keeps answering "later" is said by one WARN per hour once held 15 minutes, with
 * the status, code and {@code Retry-After} of the answer, never the body. Injected clock, no sleep.
 *
 * @author David CABILLIC
 */
class UsageEmitterHeldBatchTest {

    private static final long MINUTE = 60_000L;

    private static final long FIVE_MINUTES = 5 * MINUTE;

    private static final String CONFLICT = UsageEmitter.LATE_BOOKING_CONFLICT;

    private final List<String> warnings = new CopyOnWriteArrayList<>();

    private final Handler capture = new Handler() {

        @Override
        public void publish(final LogRecord logRecord) {

            if (logRecord.getLevel().intValue() >= Level.WARNING.intValue()) {
                warnings.add(logRecord.getMessage());
            }
        }

        @Override
        public void flush() {

            // Nothing buffered: records are kept in memory as they come.
        }

        @Override
        public void close() {

            // Nothing to release.
        }
    };

    /** Held here so that the logger, and the handler on it, is not collected during a test. */
    private final Logger log = Logger.getLogger(UsageEmitter.class.getName());

    @BeforeEach
    void attach() {

        log.addHandler(capture);
    }

    @AfterEach
    void detach() {

        log.removeHandler(capture);
    }

    /** Ticks every five minutes until {@code minutes} after the first refusal (the conflict's backoff is capped at five minutes). */
    private static void tickEveryFiveMinutesUntil(final UsageEmitterReplyTest.Rig rig, final long start, final long minutes) {

        while (rig.clock().get() - start < minutes * MINUTE) {
            rig.clock().addAndGet(FIVE_MINUTES);
            rig.emitter().tick();
        }
    }

    @Test
    void aBatchHeldFifteenMinutesIsSaidOncePerHourWithItsAnswer() {

        final UsageEmitterReplyTest.Scripted t = new UsageEmitterReplyTest.Scripted().then(503, FIVE_MINUTES, CONFLICT, 100);
        final UsageEmitterReplyTest.Rig rig = UsageEmitterReplyTest.rig(t);
        rig.first();
        final long start = rig.clock().get();
        tickEveryFiveMinutesUntil(rig, start, 10);
        assertTrue(warnings.isEmpty(), "held ten minutes: nothing said yet");
        tickEveryFiveMinutesUntil(rig, start, 15);
        assertEquals(1, warnings.size(), "held fifteen minutes");
        final String warning = warnings.get(0);
        assertEquals("usage: the oldest pending batch (1 records) has been answered \"later\" for 15 min (status 503, code late-booking-conflict,"
                + " Retry-After 300 s): the newer batches wait behind it until it passes or the spool's bounds drop it, counted as dropped", warning);
        assertFalse(warning.contains("acme"), "never the body");
        tickEveryFiveMinutesUntil(rig, start, 70);
        assertEquals(1, warnings.size(), "at most one per hour");
        tickEveryFiveMinutesUntil(rig, start, 75);
        assertEquals(2, warnings.size(), "an hour after the first");
        assertTrue(warnings.get(1).contains("for 75 min"), warnings.get(1));
    }

    @Test
    void aBatchThatPassesStopsTheCountAndTheNextHeldBatchStartsAgain() {

        final UsageEmitterReplyTest.Scripted t = new UsageEmitterReplyTest.Scripted().then(503, FIVE_MINUTES, CONFLICT, 3);
        final UsageEmitterReplyTest.Rig rig = UsageEmitterReplyTest.rig(t);
        rig.first();
        tickEveryFiveMinutesUntil(rig, rig.clock().get(), 15);
        assertEquals(0, rig.spool().pendingRecords(), "the fourth try passed");
        assertTrue(warnings.isEmpty(), "passed before fifteen minutes");
        rig.emitter().meter().add(UsageEmitterReplyTest.SHOP, UsageEmitterReplyTest.UNIT, Map.of("kind", "std"), 1);
        t.then(503, FIVE_MINUTES, CONFLICT, 100);
        rig.clock().addAndGet(MINUTE);
        rig.emitter().tick();
        final long start = rig.clock().get();
        tickEveryFiveMinutesUntil(rig, start, 10);
        assertTrue(warnings.isEmpty(), "a new batch held: its own fifteen minutes");
        tickEveryFiveMinutesUntil(rig, start, 15);
        assertEquals(1, warnings.size());
    }

    @Test
    void theWarnNamesNoCodeThatIsNotAPlainName() {

        final UsageEmitterReplyTest.Scripted t = new UsageEmitterReplyTest.Scripted().then(503, UsageEmitter.Reply.NO_RETRY_AFTER, "a code\nforged", 100);
        final UsageEmitterReplyTest.Rig rig = UsageEmitterReplyTest.rig(t);
        rig.first();
        tickEveryFiveMinutesUntil(rig, rig.clock().get(), 15);
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("(status 503, code other, Retry-After none)"), warnings.get(0));
        final UsageEmitterReplyTest.Scripted unreachable = new UsageEmitterReplyTest.Scripted().then(-1, UsageEmitter.Reply.NO_RETRY_AFTER, null, 100);
        final UsageEmitterReplyTest.Rig down = UsageEmitterReplyTest.rig(unreachable);
        down.first();
        tickEveryFiveMinutesUntil(down, down.clock().get(), 15);
        assertEquals(2, warnings.size());
        assertTrue(warnings.get(1).contains("(status -1, code none, Retry-After none)"), warnings.get(1));
    }

    @Test
    void theStatusGivesTheAgeOfTheOldestPendingBatch() {

        final UsageEmitterReplyTest.Scripted t = new UsageEmitterReplyTest.Scripted().then(503, FIVE_MINUTES, CONFLICT, 1);
        final UsageEmitterReplyTest.Rig rig = UsageEmitterReplyTest.rig(t);
        assertNull(rig.emitter().status().oldestPendingAgeMs(), "nothing waits");
        rig.first();
        final long written = rig.clock().get();
        rig.clock().addAndGet(2 * MINUTE);
        assertEquals(2 * MINUTE, rig.emitter().status().oldestPendingAgeMs());
        rig.clock().set(written + FIVE_MINUTES);
        rig.emitter().tick();
        assertNull(rig.emitter().status().oldestPendingAgeMs(), "sent: nothing waits");
        assertEquals(1, rig.emitter().status().sent());
    }

    @Test
    void theStatusGivesNoAgeWhenTheClockFailsAndNeverANegativeOne() {

        final UsageEmitterReplyTest.Scripted t = new UsageEmitterReplyTest.Scripted().then(503, FIVE_MINUTES, CONFLICT, 1);
        final UsageEmitterReplyTest.Rig rig = UsageEmitterReplyTest.rig(t);
        rig.first();
        final long[] calls = {0};
        final UsageEmitter failing = new UsageEmitter(rig.emitter().meter(), rig.spool(), () -> t, () -> {
            calls[0]++;
            throw new IllegalStateException("no clock");
        });
        assertNull(failing.status().oldestPendingAgeMs());
        assertEquals(1, calls[0], "the clock was read");
        final UsageEmitter early = new UsageEmitter(rig.emitter().meter(), rig.spool(), () -> t, () -> UsageEmitterReplyTest.T0);
        assertEquals(0L, early.status().oldestPendingAgeMs(), "a batch dated after the clock is not of a negative age");
    }

    @Test
    void theAgeIsSummedAsTheOlderAndKeptOutOfTheJsonWhenAbsent() {

        final UsageEmitter.Status before = new UsageEmitter.Status(202, 5, 0, 2, 0, 0);
        assertNull(before.oldestPendingAgeMs(), "the constructor before round 68");
        final UsageEmitter.Status young = new UsageEmitter.Status(202, 1, 0, 1, 0, 0, 1_000L);
        final UsageEmitter.Status old = new UsageEmitter.Status(503, 1, 0, 1, 0, 0, 9_000L);
        assertEquals(9_000L, young.plus(old).oldestPendingAgeMs());
        assertEquals(9_000L, old.plus(young).oldestPendingAgeMs());
        assertEquals(1_000L, young.plus(before).oldestPendingAgeMs());
        assertEquals(1_000L, before.plus(young).oldestPendingAgeMs());
        assertNull(before.plus(before).oldestPendingAgeMs());
        final JsonMapper json = JsonMapper.builder().build();
        assertEquals("{\"lastStatus\":202,\"sent\":5,\"dropped\":0,\"pending\":2,\"invalid\":0,\"overflowed\":0}", json.writeValueAsString(before),
                "the JSON before round 68");
        assertTrue(json.writeValueAsString(young).endsWith(",\"oldestPendingAgeMs\":1000}"));
        assertEquals(before, json.readValue(json.writeValueAsString(before), UsageEmitter.Status.class), "figures of an emitter before round 68");
        assertEquals(young, json.readValue(json.writeValueAsString(young), UsageEmitter.Status.class));
    }
}
