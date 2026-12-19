package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Late and restarted counts ({@code metering.md} § 4.1, L5 of the round-64 security review): what the calorimeter's ledger keeps of the meter's records
 * in {@link UsageMeter.Mode#SHARED} (readings, the default: ids unchanged, a drain never turns an add into a revision of the drained sum) and
 * {@link UsageMeter.Mode#COUNTING} (no count lost).
 *
 * @author David CABILLIC
 */
class UsageMeterLateCountsTest {

    static final long T0 = 1_791_000_000_000L - (1_791_000_000_000L % 60_000);

    static final UsageRecord.Subject SHOP = new UsageRecord.Subject("acme", "shop", null, "service");

    static final String UNIT = "rup.vfs.stored_bytes";

    static final Map<String, String> STD = Map.of("kind", "std");

    static final long MINUTE = UsageRecord.WINDOW_MS;

    /**
     * The calorimeter's rule ({@code UsageLedger}): the first record of an id wins, except a larger {@code seq} of the SAME emitter sequence
     * ({@code service|replica|node|epoch}), which replaces it.
     *
     * @author David CABILLIC
     */
    static final class Ledger {

        final Map<String, UsageRecord> byId = new HashMap<>();

        static String sequence(final UsageRecord r) {

            final UsageRecord.Emitter e = r.emitter();
            return e.service() + "|" + e.replica() + "|" + e.node() + "|" + e.epoch();
        }

        Ledger take(final List<UsageRecord> records) {

            for (final UsageRecord r : records) {
                final UsageRecord known = byId.get(r.id());
                if (known == null || sequence(known).equals(sequence(r)) && r.seq() > known.seq()) {
                    byId.put(r.id(), r);
                }
            }
            return this;
        }

        BigDecimal total() {

            return byId.values().stream().map(UsageRecord::quantity).reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    static UsageMeter meter(final AtomicLong clock, final String node, final UsageMeter.SeqSource seqs, final UsageMeter.Mode mode) {

        return new UsageMeter(new UsageMeter.Identity("rup", "fs", node, "1.0", "PRD"), 100, clock::get, seqs, mode);
    }

    static UsageMeter meter(final AtomicLong clock, final UsageMeter.Mode mode) {

        return meter(clock, "n1", UsageMeter.memorySeq(1), mode);
    }

    /** A sequence shared by two meters, as a spool folder kept across a restart: same epoch, numbers that continue. */
    static UsageMeter.SeqSource continued(final AtomicLong last) {

        return new UsageMeter.SeqSource() {

            @Override
            public long next() {

                return last.incrementAndGet();
            }

            @Override
            public long epoch() {

                return 42;
            }
        };
    }

    static void assertQuantity(final long expected, final BigDecimal actual) {

        assertEquals(0, BigDecimal.valueOf(expected).compareTo(actual), () -> expected + " expected, was " + actual);
    }

    @Test
    void theDefaultMeterKeepsTodaysIdsAndLateRecords() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, clock::get, UsageMeter.memorySeq(1));
        assertEquals(UsageMeter.Mode.SHARED, m.mode());
        assertEquals(UsageMeter.Mode.SHARED, meter(clock, null).mode());
        m.add(SHOP, UNIT, STD, 2);
        clock.set(T0 + MINUTE);
        final UsageRecord first = m.drain().get(0);
        assertEquals(UsageRecord.id("rup", "fs", T0, UsageRecord.key("PRD", SHOP, UNIT, STD)), first.id(), "sha256(service|replica|window|key)");

        m.add(T0 + 59_999, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), new UsageMeter.Attribution(false, null));
        final UsageRecord late = m.drain().get(0);
        assertEquals(first.id(), late.id());
        assertEquals(first.seq() + 1, late.seq());
        assertQuantity(1, late.quantity()); // a re-read replaces a reading: the late part alone, as before
    }

    @Test
    void twoReadersOfTheSameLevelStillShareOneRecord() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter a = meter(clock, "n1", UsageMeter.memorySeq(1), UsageMeter.Mode.SHARED);
        final UsageMeter b = meter(clock, "n2", UsageMeter.memorySeq(2), UsageMeter.Mode.SHARED);
        a.add(SHOP, UNIT, STD, 5);
        b.add(SHOP, UNIT, STD, 5);
        clock.set(T0 + MINUTE);
        assertQuantity(5, new Ledger().take(a.drain()).take(b.drain()).total());
    }

    @Test
    void aLateCountIsDrainedAsTheFullRevisedSum() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter m = meter(clock, UsageMeter.Mode.COUNTING);
        m.add(SHOP, UNIT, STD, 3);
        clock.set(T0 + MINUTE);
        final List<UsageRecord> first = m.drain();
        m.add(T0 + 59_999, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), new UsageMeter.Attribution(false, null));
        m.add(T0 + 30_000, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.TEN), new UsageMeter.Attribution(false, null));
        clock.set(T0 + 2 * MINUTE);
        final List<UsageRecord> revised = m.drain();
        assertEquals(1, revised.size());
        assertEquals(first.get(0).id(), revised.get(0).id(), "the same aggregate");
        assertEquals(first.get(0).seq() + 1, revised.get(0).seq(), "the next seq of the same sequence");
        assertQuantity(14, revised.get(0).quantity());
        assertQuantity(14, new Ledger().take(first).take(revised).total());
        assertQuantity(14, new Ledger().take(revised).take(first).total()); // the revision first: the original, older, is ignored
    }

    @Test
    void aCountTooLateToBeRevisedIsARecordOfItsOwn() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter m = meter(clock, UsageMeter.Mode.COUNTING);
        m.add(SHOP, UNIT, STD, 3);
        clock.set(T0 + MINUTE);
        final Ledger ledger = new Ledger().take(m.drain());
        clock.set(T0 + MINUTE + UsageMeter.RETAINED_MS);
        assertTrue(m.drain().isEmpty(), "the window is forgotten now");

        final UsageMeter.Attribution billable = new UsageMeter.Attribution(false, null);
        m.add(T0 + 10_000, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), billable); // a build that ended long ago
        m.add(T0 + 10_000, SHOP, new UsageMeter.Measure(UNIT, Map.of("kind", "tmp"), BigDecimal.ONE), billable);
        final List<UsageRecord> late = m.drain();
        assertEquals(2, late.size());
        assertNotEquals(late.get(0).id(), late.get(1).id());
        m.add(T0 + 20_000, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), billable);
        final List<UsageRecord> later = m.drain();
        assertNotEquals(late.get(0).id(), later.get(0).id(), "each late part has its own id");
        assertQuantity(6, ledger.take(late).take(later).total());
    }

    @Test
    void anOldWindowNeverDrainedBeforeIsAnOrdinaryFirstRecord() {

        final AtomicLong clock = new AtomicLong(T0 + 10 * MINUTE);
        final UsageMeter m = meter(clock, UsageMeter.Mode.COUNTING);
        m.add(T0, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), new UsageMeter.Attribution(false, null));
        final UsageRecord r = m.drain().get(0);
        m.add(T0, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), new UsageMeter.Attribution(false, null));
        final UsageRecord again = m.drain().get(0);
        assertNotEquals(r.id(), again.id(), "forgotten at once (older than the retention): a record of its own");
        assertQuantity(2, new Ledger().take(List.of(r, again)).total());
    }

    @Test
    void aRestartOnTheSameSpoolCountsBothProcesses() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final AtomicLong seq = new AtomicLong();
        for (final UsageMeter.Mode mode : UsageMeter.Mode.values()) {
            final UsageMeter before = meter(clock, "n1", continued(seq), mode);
            before.add(SHOP, UNIT, STD, 3);
            final List<UsageRecord> stopped = before.drain(Long.MAX_VALUE); // the shutdown spools the open window
            final UsageMeter after = meter(clock, "n1", continued(seq), mode); // same node, same epoch: the same sequence
            after.add(SHOP, UNIT, STD, 4);
            clock.set(T0 + MINUTE);
            final BigDecimal total = new Ledger().take(stopped).take(after.drain()).total();
            if (mode == UsageMeter.Mode.COUNTING) {
                assertQuantity(7, total);
            } else {
                assertQuantity(4, total); // the second record is a revision of the same sequence: the first count is replaced (L5)
            }
            clock.set(T0 + 1_000);
        }
    }

    @Test
    void aReplacementOnAnotherNodeOrATwinReplicaIsCountedToo() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter a = meter(clock, "n1", UsageMeter.memorySeq(1), UsageMeter.Mode.COUNTING);
        final UsageMeter b = meter(clock, "n2", UsageMeter.memorySeq(2), UsageMeter.Mode.COUNTING);
        a.add(SHOP, UNIT, STD, 3);
        b.add(SHOP, UNIT, STD, 4);
        clock.set(T0 + MINUTE);
        assertQuantity(7, new Ledger().take(a.drain()).take(b.drain()).total());
    }

    @Test
    void aCountAfterTheShutdownSpooledTheWindowRevisesIt() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter m = meter(clock, UsageMeter.Mode.COUNTING);
        m.add(SHOP, UNIT, STD, 3);
        final List<UsageRecord> spooled = m.drainAll(clock.get());
        m.add(SHOP, UNIT, STD, 1); // a request served while the service stops
        final List<UsageRecord> last = m.drainAll(clock.get());
        assertEquals(spooled.get(0).id(), last.get(0).id());
        assertQuantity(4, new Ledger().take(spooled).take(last).total());
    }

    @Test
    void anOverflowedKeyArrivingLateIsCountedUnderItsOwnKey() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 1, clock::get, UsageMeter.memorySeq(1),
                UsageMeter.Mode.COUNTING);
        final UsageRecord.Subject cart = new UsageRecord.Subject("acme", "cart", null, "service");
        m.add(SHOP, UNIT, STD, 1);
        m.add(cart, UNIT, STD, 1);
        clock.set(T0 + MINUTE);
        final Ledger ledger = new Ledger().take(m.drain());
        m.add(T0 + 59_999, cart, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), new UsageMeter.Attribution(false, null));
        clock.set(T0 + 2 * MINUTE);
        assertQuantity(3, ledger.take(m.drain()).total());
    }

    @Test
    void concurrentCountsAndDrainsLoseNothing() throws Exception {

        for (final UsageMeter.Mode mode : UsageMeter.Mode.values()) {
            final AtomicLong clock = new AtomicLong(T0);
            final UsageMeter m = meter(clock, mode);
            final int threads = 4;
            final int perThread = 20_000;
            final CountDownLatch go = new CountDownLatch(1);
            final List<Thread> adders = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final Thread a = new Thread(() -> {
                    awaitQuietly(go);
                    for (int i = 0; i < perThread; i++) {
                        m.add(SHOP, UNIT, STD, 1);
                        clock.addAndGet(7); // windows close under the adders' feet
                    }
                });
                a.start();
                adders.add(a);
            }
            final List<UsageRecord> out = new ArrayList<>();
            go.countDown();
            while (adders.stream().anyMatch(Thread::isAlive)) {
                out.addAll(m.drain());
            }
            for (final Thread a : adders) {
                a.join();
            }
            out.addAll(m.drain(Long.MAX_VALUE));
            assertTrue(out.size() > 1, "windows closed during the run");
            assertQuantity((long) threads * perThread, new Ledger().take(out).total()); // what the calorimeter keeps, in either mode
        }
    }

    /** Runs {@code action} the first time only. */
    static Runnable once(final Runnable action) {

        final AtomicBoolean done = new AtomicBoolean();
        return () -> {
            if (done.compareAndSet(false, true)) {
                action.run();
            }
        };
    }

    static String keyOf(final long window) {

        return UsageRecord.id("rup", "fs", window, UsageRecord.key("PRD", SHOP, UNIT, STD));
    }

    @Test
    void aSharedAddOfTheCurrentTimeThatADrainSealsUnderItGoesToTheNextWindow() {

        final AtomicLong clock = new AtomicLong(T0 + 59_000);
        final UsageMeter m = meter(clock, UsageMeter.Mode.SHARED);
        m.add(SHOP, UNIT, STD, 3);
        final List<UsageRecord> out = new ArrayList<>();
        m.beforeLock(once(() -> out.addAll(m.drain(T0 + MINUTE)))); // the drain seals the window the add holds, before its lock
        m.add(SHOP, UNIT, STD, 1);
        m.beforeLock(null);
        out.addAll(m.drain(T0 + 2 * MINUTE));
        assertEquals(List.of(keyOf(T0), keyOf(T0 + MINUTE)), out.stream().map(UsageRecord::id).toList(), "no second record of the drained window");
        assertQuantity(4, new Ledger().take(out).total());
    }

    @Test
    void aSharedAddAtAnExplicitTimeThatADrainSealsUnderItStaysInItsWindow() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter m = meter(clock, UsageMeter.Mode.SHARED);
        final List<UsageRecord> out = new ArrayList<>();
        m.beforeLock(once(() -> out.addAll(m.drain(T0 + MINUTE))));
        m.add(T0, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), new UsageMeter.Attribution(false, null));
        m.beforeLock(null);
        out.addAll(m.drain(T0 + 2 * MINUTE));
        assertEquals(List.of(keyOf(T0)), out.stream().map(UsageRecord::id).toList(), "the slot's own id, drained at the next pass");
        assertQuantity(1, new Ledger().take(out).total());
    }

    @Test
    void aReadingThatASealOvertakesIsCountedOnceWhenAnotherSequenceReadsTheSameSlot() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter.Measure reading = new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE);
        final UsageMeter.Attribution own = new UsageMeter.Attribution(false, null);
        final UsageMeter a = meter(clock, "n1", UsageMeter.memorySeq(1), UsageMeter.Mode.SHARED);
        final List<UsageRecord> out = new ArrayList<>();
        a.beforeLock(once(() -> out.addAll(a.drainAll(T0 + 1_000)))); // the stop's full drain seals the slot under the reading
        a.add(T0, SHOP, reading, own);
        a.beforeLock(null);
        out.addAll(a.drainAll(T0 + 1_000));
        final UsageMeter b = meter(clock, "n2", UsageMeter.memorySeq(2), UsageMeter.Mode.SHARED); // the next leader, or the restart
        b.add(T0, SHOP, reading, own);
        out.addAll(b.drain(T0 + 2 * MINUTE));
        assertEquals(List.of(keyOf(T0), keyOf(T0)), out.stream().map(UsageRecord::id).toList(), "both readings under the slot's id");
        assertQuantity(1, new Ledger().take(out).total());
    }

    @Test
    void aCountingAddThatADrainSealsUnderItRevisesTheWindow() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter m = meter(clock, UsageMeter.Mode.COUNTING);
        m.add(SHOP, UNIT, STD, 3);
        final List<UsageRecord> out = new ArrayList<>();
        m.beforeLock(once(() -> out.addAll(m.drain(T0 + MINUTE))));
        m.add(T0 + 59_999, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), new UsageMeter.Attribution(false, null));
        m.beforeLock(null);
        out.addAll(m.drain(T0 + 2 * MINUTE));
        assertEquals(2, out.size());
        assertEquals(out.get(0).id(), out.get(1).id(), "the same window, revised");
        assertQuantity(4, out.get(1).quantity());
        assertQuantity(4, new Ledger().take(out).total());
    }

    @Test
    void aSharedAddOfTheCurrentTimeNeverRevisesAWindowDrainedSinceTheClockWasRead() {

        final AtomicLong clock = new AtomicLong(T0 + 59_000);
        final UsageMeter m = meter(clock, UsageMeter.Mode.SHARED);
        m.add(SHOP, UNIT, STD, 3);
        final List<UsageRecord> out = new ArrayList<>();
        m.beforeLookup(once(() -> out.addAll(m.drain(T0 + MINUTE)))); // the drain removes the window: the lookup creates a fresh one
        m.add(SHOP, UNIT, STD, 1);
        m.beforeLookup(null);
        m.add(SHOP, UNIT, STD, 2); // the clock still in the drained window: straight to the next one
        out.addAll(m.drain(T0 + 2 * MINUTE));
        assertEquals(List.of(keyOf(T0), keyOf(T0 + MINUTE)), out.stream().map(UsageRecord::id).toList());
        assertQuantity(3, out.get(1).quantity());
        assertQuantity(6, new Ledger().take(out).total());
    }

    @Test
    void repeatedFullDrainsNeverDateARecordBeyondTheNextWindow() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter m = meter(clock, UsageMeter.Mode.SHARED);
        final List<UsageRecord> out = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            m.add(SHOP, UNIT, STD, 1);
            out.addAll(m.drainAll(clock.get())); // spoolAll, close, and more, within one minute
        }
        assertEquals(6, out.size());
        assertEquals(Set.of(keyOf(T0), keyOf(T0 + MINUTE)), out.stream().map(UsageRecord::id).collect(Collectors.toSet()),
                "never beyond the window after the current one (the calorimeter refuses a record dated more than five minutes ahead)");
        assertQuantity(2, new Ledger().take(out.subList(0, 2)).total()); // spoolAll then close: the add between them is counted
    }

    @Test
    void aLongDelayedAddMovesOnlyToTheWindowAfterTheDrainedOne() {

        final AtomicLong clock = new AtomicLong(T0 + 59_000);
        final UsageMeter m = meter(clock, UsageMeter.Mode.SHARED);
        m.add(SHOP, UNIT, STD, 3);
        final List<UsageRecord> out = new ArrayList<>();
        m.beforeLookup(once(() -> {
            out.addAll(m.drain(T0 + MINUTE));
            clock.set(T0 + 3 * MINUTE + 1_000); // the adder was held for minutes
        }));
        m.add(SHOP, UNIT, STD, 1);
        m.beforeLookup(null);
        out.addAll(m.drain(T0 + 4 * MINUTE));
        assertEquals(List.of(keyOf(T0), keyOf(T0 + MINUTE)), out.stream().map(UsageRecord::id).toList(), "the next window, in the past: no limit reached");
        assertQuantity(4, new Ledger().take(out).total());
    }

    @Test
    void withoutAClockAMovedAddHasNoLimit() {

        final AtomicBoolean broken = new AtomicBoolean();
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, () -> {
            if (broken.get()) {
                throw new IllegalStateException("clock broke");
            }
            return T0 + 2_000;
        }, UsageMeter.memorySeq(1));
        final UsageMeter.Attribution billable = new UsageMeter.Attribution(false, null);
        m.add(T0 + 1_000, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), billable);
        final List<UsageRecord> out = new ArrayList<>();
        m.beforeLock(once(() -> {
            broken.set(true); // the clock fails after the add of the current time read it
            out.addAll(m.drainAll(T0 + 1_000));
        }));
        m.add(SHOP, UNIT, STD, 1);
        m.beforeLock(null);
        out.addAll(m.drainAll(T0 + 1_000));
        assertEquals(List.of(keyOf(T0), keyOf(T0 + MINUTE)), out.stream().map(UsageRecord::id).toList());
    }

    @Test
    void aCountingWindowIsRevisableUntilExactlyFiveMinutesAfterItsEnd() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter m = meter(clock, UsageMeter.Mode.COUNTING);
        final UsageMeter.Attribution billable = new UsageMeter.Attribution(false, null);
        m.add(SHOP, UNIT, STD, 3);
        clock.set(T0 + MINUTE);
        final List<UsageRecord> out = new ArrayList<>(m.drain());
        clock.set(T0 + MINUTE + UsageMeter.RETAINED_MS - 1);
        assertTrue(m.drain().isEmpty());
        m.add(T0 + 10_000, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), billable);
        final UsageRecord revised = m.drain().get(0);
        assertEquals(out.get(0).id(), revised.id(), "one millisecond before the limit: still a revision");
        assertQuantity(4, revised.quantity());
        out.add(revised);

        clock.set(T0 + MINUTE + UsageMeter.RETAINED_MS);
        assertTrue(m.drain().isEmpty());
        m.add(T0 + 10_000, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), billable);
        final UsageRecord own = m.drain().get(0);
        assertNotEquals(revised.id(), own.id(), "at the limit: a record of its own");
        assertQuantity(1, own.quantity());
        out.add(own);
        assertQuantity(5, new Ledger().take(out).total());
    }

    @Test
    void aClockGoingBackwardsLosesNoCount() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageMeter m = meter(clock, UsageMeter.Mode.COUNTING);
        m.add(SHOP, UNIT, STD, 3);
        clock.set(T0 + 2 * MINUTE);
        final List<UsageRecord> out = new ArrayList<>(m.drain());
        clock.set(T0 + 30_000); // the clock steps back into the drained window
        m.add(SHOP, UNIT, STD, 1);
        assertTrue(m.drain().isEmpty(), "the window is open again by that clock");
        clock.set(T0 - 10 * MINUTE);
        assertTrue(m.drain().isEmpty(), "far back: nothing forgotten, nothing drained");
        clock.set(T0 + 2 * MINUTE);
        out.addAll(m.drain());
        assertEquals(out.get(0).id(), out.get(1).id());
        assertQuantity(4, new Ledger().take(out).total());
    }

    static void awaitQuietly(final CountDownLatch go) {

        try {
            assertTrue(go.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
