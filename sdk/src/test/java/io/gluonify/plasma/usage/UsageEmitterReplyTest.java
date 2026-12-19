package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleSupplier;
import org.junit.jupiter.api.Test;

/**
 * The emitter's answer to the calorimeter's replies ({@link UsageEmitter.Reply}): {@code Retry-After} within the bounds, the late-booking codes,
 * the doubling backoff and the random share of each wait.
 *
 * @author David CABILLIC
 */
class UsageEmitterReplyTest {

    static final long T0 = 1_791_000_000_000L - (1_791_000_000_000L % 60_000);

    static final UsageRecord.Subject SHOP = new UsageRecord.Subject("acme", "shop", null, "service");

    static final String UNIT = "rup.vfs.stored_bytes";

    static final long MIN = UsageEmitter.MIN_BACKOFF;

    static final long MAX = UsageEmitter.MAX_BACKOFF;

    /**
     * A calorimeter answering the scripted replies in order, then 202.
     *
     * @author David CABILLIC
     */
    static final class Scripted implements UsageEmitter.Transport {

        final Deque<UsageEmitter.Reply> replies = new ArrayDeque<>();

        int posts;

        @Override
        public int post(final String body) {

            throw new AssertionError("the emitter calls send");
        }

        @Override
        public UsageEmitter.Reply send(final String body) {

            posts++;
            return replies.isEmpty() ? UsageEmitter.Reply.of(202) : replies.poll();
        }

        Scripted then(final int status, final long retryAfterMs, final String code, final int times) {

            for (int i = 0; i < times; i++) {
                replies.add(new UsageEmitter.Reply(status, retryAfterMs, code));
            }
            return this;
        }
    }

    /**
     * An emitter with one batch in its spool, on a test clock.
     *
     * @param clock   the clock
     * @param spool   the spool
     * @param emitter the emitter
     * @author David CABILLIC
     */
    record Rig(AtomicLong clock, UsageSpool spool, UsageEmitter emitter) {

        /** The first tick: the closed window goes into the spool and is posted once. */
        void first() {

            clock.set(T0 + 60_000);
            emitter.tick();
        }

        /**
         * Checks that the next post comes exactly {@code wait} ms after the last one, then makes it.
         *
         * @param t    the transport
         * @param wait the expected wait
         */
        void waits(final Scripted t, final long wait) {

            final int before = t.posts;
            clock.addAndGet(wait - 1);
            emitter.tick();
            assertEquals(before, t.posts, "no try before " + wait + " ms");
            clock.addAndGet(1);
            emitter.tick();
            assertEquals(before + 1, t.posts, "a try after " + wait + " ms");
        }
    }

    static Rig rig(final Scripted t, final DoubleSupplier jitter) {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(null, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, clock::get, spool);
        m.add(SHOP, UNIT, Map.of("kind", "std"), 1);
        return new Rig(clock, spool, new UsageEmitter(m, spool, () -> t, clock::get, jitter));
    }

    static Rig rig(final Scripted t) {

        return rig(t, () -> 0);
    }

    @Test
    void aTransportWrittenBeforeRepliesAnswersItsStatusAlone() throws Exception {

        final UsageEmitter.Transport old = body -> 503;
        assertEquals(new UsageEmitter.Reply(503, UsageEmitter.Reply.NO_RETRY_AFTER, null), old.send("{}"));
    }

    @Test
    void threeLateBookingConflictsWaitTheirRetryAfterThenTheBackoffDoubles() {

        final Scripted t = new Scripted().then(503, 5_000, UsageEmitter.LATE_BOOKING_CONFLICT, 10);
        final Rig r = rig(t);
        r.first();
        for (final long wait : new long[]{5_000, 5_000, 5_000, 10_000, 20_000, 40_000, 80_000, 160_000, MAX, MAX}) {
            r.waits(t, wait);
        }
        assertEquals(0, r.spool().size(), "sent once the conflict is over");
        assertEquals(1, r.emitter().sent());
    }

    @Test
    void anotherAnswerResetsTheCountOfConflicts() {

        final Scripted t = new Scripted().then(503, 5_000, UsageEmitter.LATE_BOOKING_CONFLICT, 2)
                .then(500, UsageEmitter.Reply.NO_RETRY_AFTER, null, 1)
                .then(503, 5_000, UsageEmitter.LATE_BOOKING_CONFLICT, 4);
        final Rig r = rig(t);
        r.first(); // conflict 1
        r.waits(t, 5_000); // conflict 2
        r.waits(t, 5_000); // 500: the backoff starts at its floor, the count of conflicts is reset
        r.waits(t, MIN); // conflict 1 again
        r.waits(t, 5_000); // conflict 2
        r.waits(t, 5_000); // conflict 3
        r.waits(t, 5_000); // conflict 4: doubling from the 5 s it found
        r.waits(t, 10_000);
        assertEquals(1, r.emitter().sent());
    }

    @Test
    void aSuccessResetsTheCountOfConflictsForTheNextBatch() {

        final Scripted t = new Scripted().then(503, 5_000, UsageEmitter.LATE_BOOKING_CONFLICT, 3);
        final Rig r = rig(t);
        r.first();
        r.waits(t, 5_000);
        r.waits(t, 5_000);
        r.waits(t, 5_000); // 202: sent, count reset
        assertEquals(1, r.emitter().sent());
        r.emitter().meter().add(SHOP, UNIT, Map.of("kind", "std"), 1);
        t.then(503, 5_000, UsageEmitter.LATE_BOOKING_CONFLICT, 3);
        r.clock().addAndGet(60_000);
        r.emitter().tick();
        r.waits(t, 5_000);
        r.waits(t, 5_000);
        r.waits(t, 5_000);
        assertEquals(2, r.emitter().sent());
    }

    @Test
    void aLateBookingConflictWithoutRetryAfterWaitsTheFloor() {

        final Scripted t = new Scripted().then(503, UsageEmitter.Reply.NO_RETRY_AFTER, UsageEmitter.LATE_BOOKING_CONFLICT, 3);
        final Rig r = rig(t);
        r.first();
        r.waits(t, MIN);
        r.waits(t, MIN);
        r.waits(t, MIN);
    }

    @Test
    void aLateBookingConflictKeepsTheBackoffItFound() {

        final Scripted t = new Scripted().then(500, UsageEmitter.Reply.NO_RETRY_AFTER, null, 3)
                .then(503, 5_000, UsageEmitter.LATE_BOOKING_CONFLICT, 1)
                .then(500, UsageEmitter.Reply.NO_RETRY_AFTER, null, 1);
        final Rig r = rig(t);
        r.first(); // 500: 5 s
        r.waits(t, MIN); // 500: 10 s
        r.waits(t, 2 * MIN); // 500: 20 s
        r.waits(t, 4 * MIN); // conflict: its 5 s
        r.waits(t, 5_000); // 500: doubles the 20 s it found
        r.waits(t, 8 * MIN);
    }

    @Test
    void aPartialLateBatchResetsTheBackoff() {

        final Scripted t = new Scripted().then(500, UsageEmitter.Reply.NO_RETRY_AFTER, null, 3)
                .then(503, 5_000, UsageEmitter.LATE_BATCH_PARTIAL, 1)
                .then(500, UsageEmitter.Reply.NO_RETRY_AFTER, null, 1);
        final Rig r = rig(t);
        r.first();
        r.waits(t, MIN);
        r.waits(t, 2 * MIN);
        r.waits(t, 4 * MIN); // partial: its 5 s, progress was made
        r.waits(t, 5_000); // 500: from the floor again
        r.waits(t, MIN);
    }

    @Test
    void aRetryAfterIsHonouredWithinTheBounds() {

        final Scripted t = new Scripted().then(503, 60_000, null, 1).then(503, 1_000, null, 1).then(429, 3_600_000, null, 1);
        final Rig r = rig(t);
        r.first(); // asks 60 s: more than the 5 s floor
        r.waits(t, 60_000); // asks 1 s: below the floor
        r.waits(t, 120_000); // the doubling wins over the 1 s asked; asks one hour: the cap
        r.waits(t, MAX);
    }

    @Test
    void theRandomShareAddsAtMostAFifthAndNeverPassesTheCap() {

        final Scripted t = new Scripted().then(500, UsageEmitter.Reply.NO_RETRY_AFTER, null, 1).then(503, MAX, null, 1);
        final Rig r = rig(t, () -> 0.5);
        r.first();
        r.waits(t, MIN + MIN / 10); // 5 s and a tenth of it
        r.waits(t, MAX); // the cap: nothing added
    }

    @Test
    void atTheCapTheShareIsTakenOffButNeverBelowTheRetryAfter() {

        final Scripted t = new Scripted().then(500, UsageEmitter.Reply.NO_RETRY_AFTER, null, 8).then(503, MAX, null, 1);
        final Rig r = rig(t, () -> 0.5);
        r.first(); // 5 s
        for (final long wait : new long[]{5_500, 11_000, 22_000, 44_000, 88_000, 176_000, MAX - MAX / 10}) {
            r.waits(t, wait); // doubling with a tenth added, then the cap with a tenth taken off
        }
        r.waits(t, MAX - MAX / 10); // the 9th answer asks five minutes: the cap, nothing taken off
        r.waits(t, MAX);
        assertEquals(1, r.emitter().sent());
    }

    @Test
    void aShareOutsideZeroToOneAddsNothing() {

        for (final double share : new double[]{-0.1, 1.0, 7.0, Double.NaN}) {
            final Scripted t = new Scripted().then(500, UsageEmitter.Reply.NO_RETRY_AFTER, null, 1);
            final Rig r = rig(t, () -> share);
            r.first();
            r.waits(t, MIN);
        }
    }

    @Test
    void theDefaultShareKeepsTheFloorAndAddsLessThanAFifth() {

        final Scripted t = new Scripted().then(500, UsageEmitter.Reply.NO_RETRY_AFTER, null, 1);
        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(null, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, clock::get, spool);
        m.add(SHOP, UNIT, Map.of("kind", "std"), 1);
        final UsageEmitter e = new UsageEmitter(m, spool, () -> t, clock::get);
        clock.set(T0 + 60_000);
        e.tick();
        clock.addAndGet(MIN - 1);
        e.tick();
        assertEquals(1, t.posts, "never before the floor");
        clock.addAndGet(MIN / 5 + 1);
        e.tick();
        assertEquals(2, t.posts, "at most a fifth more");
    }

    @Test
    void aTransportThatAnswersNothingCountsAsUnreachable() {

        final UsageEmitter.Transport none = new UsageEmitter.Transport() {

            @Override
            public int post(final String body) {

                return 202;
            }

            @Override
            public UsageEmitter.Reply send(final String body) {

                return null;
            }
        };
        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(null, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, clock::get, spool);
        m.add(SHOP, UNIT, Map.of("kind", "std"), 1);
        final UsageEmitter e = new UsageEmitter(m, spool, () -> none, clock::get);
        clock.set(T0 + 60_000);
        e.tick();
        assertEquals(-1, e.lastStatus());
        assertEquals(1, spool.size());
    }

    @Test
    void theWaitCountsFromTheAnswerNotFromTheStartOfTheSend() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(null, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, clock::get, spool);
        m.add(SHOP, UNIT, Map.of("kind", "std"), 1);
        final int[] posts = {0};
        final UsageEmitter.Transport slow = new UsageEmitter.Transport() {

            @Override
            public int post(final String body) {

                throw new AssertionError("the emitter calls send");
            }

            @Override
            public UsageEmitter.Reply send(final String body) {

                posts[0]++;
                clock.addAndGet(38_000); // the calorimeter's contended late wait
                return new UsageEmitter.Reply(503, 5_000, UsageEmitter.LATE_BOOKING_CONFLICT);
            }
        };
        final UsageEmitter e = new UsageEmitter(m, spool, () -> slow, clock::get, () -> 0);
        clock.set(T0 + 60_000);
        e.tick(); // answered at T0 + 98 s
        clock.set(T0 + 98_000 + 4_999);
        e.tick();
        assertEquals(1, posts[0], "the Retry-After counts from the answer");
        clock.set(T0 + 98_000 + 5_000);
        e.tick();
        assertEquals(2, posts[0]);
    }

    @Test
    void aClockThatFailsAfterThePostCountsTheWaitFromTheStartOfThePass() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final java.util.concurrent.atomic.AtomicBoolean broken = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.function.LongSupplier failing = () -> {
            if (broken.get()) {
                throw new IllegalStateException("clock broke");
            }
            return clock.get();
        };
        final UsageSpool spool = new UsageSpool(null, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, clock::get, spool);
        m.add(SHOP, UNIT, Map.of("kind", "std"), 1);
        final int[] posts = {0};
        final UsageEmitter.Transport t = body -> {
            posts[0]++;
            broken.set(true);
            return 500;
        };
        final UsageEmitter e = new UsageEmitter(m, spool, () -> t, failing, () -> 0);
        clock.set(T0 + 60_000);
        e.tick();
        broken.set(false);
        clock.addAndGet(MIN - 1);
        e.tick();
        assertEquals(1, posts[0], "the floor still holds");
        clock.addAndGet(1);
        e.tick();
        assertEquals(2, posts[0]);
    }

    @Test
    void aTickPassStopsAfterItsBudgetAndTheNextTickGoesOn() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(null, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, clock::get, spool);
        for (int w = 0; w < 5; w++) {
            m.add(SHOP, UNIT, Map.of("kind", "std"), 1);
            clock.addAndGet(60_000);
            spool.append(m.drain());
        }
        assertEquals(5, spool.pending().size(), "five batches");
        final int[] posts = {0};
        final UsageEmitter.Transport slow = body -> {
            posts[0]++;
            clock.addAndGet(25_000); // a slow answer
            return 202;
        };
        final UsageEmitter e = new UsageEmitter(m, spool, () -> slow, clock::get, () -> 0);
        e.tick();
        assertEquals(3, posts[0], "sent at 0, 25 and 50 s; stopped at 75 s, past the 60 s budget");
        assertEquals(2, spool.pending().size());
        e.tick();
        assertEquals(5, posts[0], "the next tick goes on");
        assertEquals(0, spool.size());
        assertEquals(5, e.sent());
    }

    @Test
    void aRefusalStillDropsTheBatchWhateverItsCode() {

        final Scripted t = new Scripted().then(422, 5_000, "invalid-batch", 1);
        final Rig r = rig(t);
        r.first();
        assertEquals(0, r.spool().size());
        assertEquals(1, r.spool().dropped());
        assertEquals(422, r.emitter().lastStatus());
    }
}
