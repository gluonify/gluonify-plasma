package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The bounded shutdown of the usage emitter ({@link UsageEmitter#closeWithin(Duration)}, {@link UsageEmitter#spoolAll(long)}): a calorimeter that never
 * answers, an unwritable spool, a {@code tick} that is sending, budgets that send nothing.
 *
 * @author David CABILLIC
 */
class UsageEmitterCloseTest {

    static final long T0 = 1_791_000_000_000L - (1_791_000_000_000L % 60_000);

    static final UsageRecord.Subject SHOP = new UsageRecord.Subject("acme", "shop", null, "service");

    static final String UNIT = "rup.vfs.stored_bytes";

    static final Map<String, String> STD = Map.of("kind", "std");

    /** The longest a bounded close may take beyond its budget on a loaded build machine. */
    static final long MARGIN_MS = 2_000;

    static final Pattern ID = Pattern.compile("\"id\":\"([0-9a-f]{64})\"");

    @TempDir
    Path dir;

    /**
     * A calorimeter that never answers: each post waits until its thread is interrupted.
     *
     * @author David CABILLIC
     */
    static final class Silent implements UsageEmitter.Transport {

        final CountDownLatch entered = new CountDownLatch(1);

        final CountDownLatch cut = new CountDownLatch(1);

        final CountDownLatch release = new CountDownLatch(1);

        final List<String> bodies = new CopyOnWriteArrayList<>();

        @Override
        public int post(final String body) throws InterruptedException {

            bodies.add(body);
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                cut.countDown();
                throw e;
            }
            return 202;
        }
    }

    /**
     * A calorimeter that accepts everything and keeps the bodies.
     *
     * @author David CABILLIC
     */
    static final class Accepting implements UsageEmitter.Transport {

        final List<String> bodies = new CopyOnWriteArrayList<>();

        @Override
        public int post(final String body) {

            bodies.add(body);
            return 202;
        }
    }

    /**
     * A calorimeter whose client ignores interrupts: the first post returns only when the test releases it.
     *
     * @author David CABILLIC
     */
    static final class Deaf implements UsageEmitter.Transport {

        final CountDownLatch entered = new CountDownLatch(1);

        final CountDownLatch release = new CountDownLatch(1);

        final List<String> bodies = new CopyOnWriteArrayList<>();

        @Override
        public int post(final String body) {

            bodies.add(body);
            entered.countDown();
            boolean interrupted = false;
            while (release.getCount() > 0) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    interrupted = true; // ignored, as a client that does not look at it
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            return 202;
        }
    }

    /** The thread of a bounded close's last send blocked in {@link Deaf#post}, or null. */
    static Thread blockedInDeaf() {

        for (final Map.Entry<Thread, StackTraceElement[]> t : Thread.getAllStackTraces().entrySet()) {
            for (final StackTraceElement f : t.getValue()) {
                if (f.getClassName().endsWith("$Deaf")) {
                    return t.getKey();
                }
            }
        }
        return null;
    }

    static UsageMeter meter(final AtomicLong clock, final UsageMeter.SeqSource seqs) {

        return new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, clock::get, seqs);
    }

    static List<String> ids(final List<String> bodies) {

        final List<String> out = new ArrayList<>();
        for (final String b : bodies) {
            final Matcher m = ID.matcher(b);
            while (m.find()) {
                out.add(m.group(1));
            }
        }
        return out;
    }

    @Test
    void aCalorimeterThatNeverAnswersIsCutAtTheBudgetAndTheNextEmitterSendsTheBatchOnce() throws Exception {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final Silent silent = new Silent();
        final UsageEmitter e = new UsageEmitter(meter(clock, spool), spool, () -> silent, clock::get);
        assertTrue(e.meter().add(SHOP, UNIT, STD, 3));
        final long started = System.nanoTime();
        e.closeWithin(Duration.ofMillis(200));
        final long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(tookMs < 200 + MARGIN_MS, "returned after " + tookMs + " ms");
        assertTrue(silent.cut.await(5, TimeUnit.SECONDS), "the post was interrupted");
        assertEquals(1, silent.bodies.size(), "one send attempt");
        assertEquals(1, spool.size(), "the current window waits in the spool");

        final UsageSpool again = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final Accepting up = new Accepting();
        final UsageEmitter next = new UsageEmitter(meter(clock, again), again, () -> up, clock::get);
        next.tick();
        assertEquals(0, again.size());
        assertEquals(ids(silent.bodies), ids(up.bodies), "the same record, under the same id");
        assertEquals(1, ids(up.bodies).size(), "sent once");
        assertEquals(1, next.sent());
    }

    @Test
    void anUnwritableSpoolKeepsTheRecordsInMemoryAndTheCloseStillSendsThem() throws IOException {

        final Path file = Files.createFile(dir.resolve("not-a-folder"));
        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(file, 10_000, 86_400_000L, clock::get);
        final Accepting up = new Accepting();
        final UsageEmitter e = new UsageEmitter(meter(clock, spool), spool, () -> up, clock::get);
        e.meter().add(SHOP, UNIT, STD, 1);
        e.closeWithin(Duration.ofSeconds(5));
        assertEquals(1, up.bodies.size());
        assertEquals(0, spool.size());
    }

    @Test
    void anUnwritableSpoolWithoutCalorimeterKeepsTheRecordsInMemory() throws IOException {

        final Path file = Files.createFile(dir.resolve("not-a-folder"));
        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(file, 10_000, 86_400_000L, clock::get);
        final UsageEmitter e = new UsageEmitter(meter(clock, spool), spool, () -> null, clock::get);
        e.meter().add(SHOP, UNIT, STD, 1);
        e.closeWithin(Duration.ofMillis(100));
        assertEquals(1, spool.size());
        assertNull(spool.pending().get(0).file(), "in memory");
    }

    @Test
    void aTickThatIsSendingDoesNotHoldTheBoundedClose() throws Exception {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final Silent silent = new Silent();
        final UsageEmitter e = new UsageEmitter(meter(clock, spool), spool, () -> silent, clock::get);
        e.meter().add(SHOP, UNIT, STD, 1);
        clock.set(T0 + 61_000);
        final Thread tick = new Thread(e::tick, "test-tick");
        tick.start();
        assertTrue(silent.entered.await(5, TimeUnit.SECONDS), "the tick is sending");
        e.meter().add(SHOP, UNIT, STD, 2); // the current window, not yet in the spool
        final long started = System.nanoTime();
        e.closeWithin(Duration.ofMillis(100));
        final long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(tookMs < 100 + MARGIN_MS, "returned after " + tookMs + " ms");
        assertEquals(2, spool.size(), "the closed and the current windows wait in the spool");
        silent.release.countDown();
        tick.join(5_000);
        assertFalse(tick.isAlive());
        assertEquals(1, silent.bodies.size(), "the last send gave up: it never posted after the tick");
        assertEquals(1, spool.size(), "the current window stays for the next start");
    }

    @Test
    void aZeroOrAbsentBudgetSpoolsAndSendsNothing() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final Accepting up = new Accepting();
        final UsageEmitter e = new UsageEmitter(meter(clock, spool), spool, () -> up, clock::get);
        e.meter().add(SHOP, UNIT, STD, 1);
        e.closeWithin(Duration.ZERO);
        e.meter().add(SHOP, UNIT, Map.of("kind", "tmp"), 1);
        e.closeWithin(null);
        e.meter().add(new UsageRecord.Subject("acme", "cart", null, "service"), UNIT, STD, 1);
        e.closeWithin(Duration.ofMillis(-1));
        assertEquals(List.of(), up.bodies);
        assertEquals(3, spool.size());
    }

    @Test
    void aBoundedCloseThatIsAnsweredSendsEverything() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final Accepting up = new Accepting();
        final UsageEmitter e = new UsageEmitter(meter(clock, spool), spool, () -> up, clock::get);
        e.meter().add(SHOP, UNIT, STD, 1);
        e.closeWithin(Duration.ofSeconds(5));
        assertEquals(1, up.bodies.size());
        assertEquals(0, spool.size());
        assertEquals(1, e.sent());
    }

    @Test
    void aSubMillisecondBudgetStillWaitsInsteadOfForever() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final Silent silent = new Silent();
        final UsageEmitter e = new UsageEmitter(meter(clock, spool), spool, () -> silent, clock::get);
        e.meter().add(SHOP, UNIT, STD, 1);
        final long started = System.nanoTime();
        e.closeWithin(Duration.ofNanos(10));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < MARGIN_MS);
        assertEquals(1, spool.size());
    }

    @Test
    void anInterruptedServiceDoesNotWaitAndKeepsItsInterruption() throws Exception {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final Silent silent = new Silent();
        final UsageEmitter e = new UsageEmitter(meter(clock, spool), spool, () -> silent, clock::get);
        e.meter().add(SHOP, UNIT, STD, 1);
        Thread.currentThread().interrupt();
        final long started = System.nanoTime();
        e.closeWithin(Duration.ofSeconds(30));
        assertTrue(Thread.interrupted(), "the interruption is kept");
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < MARGIN_MS);
        assertEquals(1, spool.size());
    }

    @Test
    void aFailingTransportOrMeterNeverReachesTheService() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final UsageEmitter e = new UsageEmitter(meter(clock, spool), spool, () -> {
            throw new IllegalStateException("no transport");
        }, clock::get);
        e.meter().add(SHOP, UNIT, STD, 1);
        e.closeWithin(Duration.ofSeconds(5));
        assertEquals(1, spool.size(), "spooled, not sent");

        final UsageMeter.SeqSource broken = new UsageMeter.SeqSource() {

            @Override
            public long next() {

                throw new IllegalStateException("no sequence");
            }

            @Override
            public long epoch() {

                return 1;
            }
        };
        final UsageEmitter f = new UsageEmitter(meter(clock, broken), spool, () -> null, clock::get);
        f.meter().add(SHOP, UNIT, STD, 1);
        f.spoolAll(clock.get());
        f.closeWithin(Duration.ofMillis(50));
        assertEquals(1, spool.size(), "nothing more");
    }

    @Test
    void aClockThatFailsDoesNotStopTheBoundedClose() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = meter(clock, spool);
        m.add(SHOP, UNIT, STD, 1);
        clock.set(T0 + 61_000);
        spool.append(m.drain());
        final Accepting up = new Accepting();
        final UsageEmitter e = new UsageEmitter(m, spool, () -> up, () -> {
            throw new IllegalStateException("clock broke");
        });
        e.closeWithin(Duration.ofSeconds(5));
        assertEquals(List.of(), up.bodies, "the send needs the clock too: nothing sent, nothing thrown");
        assertEquals(1, spool.size());
    }

    @Test
    void spoolAllMovesTheCurrentWindowWithoutSending() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final Accepting up = new Accepting();
        final UsageEmitter e = new UsageEmitter(meter(clock, spool), spool, () -> up, clock::get);
        e.meter().add(SHOP, UNIT, STD, 1);
        e.spoolAll(clock.get());
        assertEquals(1, spool.size());
        assertEquals(List.of(), up.bodies);
        assertEquals(List.of(), e.meter().drain(Long.MAX_VALUE));
    }

    @Test
    void anEndlessBudgetWaitsForTheSendAndNeverThrows() {

        for (final Duration endless : List.of(ChronoUnit.FOREVER.getDuration(), Duration.ofSeconds(Long.MAX_VALUE), Duration.ofMillis(Long.MAX_VALUE))) {
            final AtomicLong clock = new AtomicLong(T0 + 1_000);
            final UsageSpool spool = new UsageSpool(null, 10_000, 86_400_000L, clock::get);
            final Accepting up = new Accepting();
            final UsageEmitter e = new UsageEmitter(meter(clock, spool), spool, () -> up, clock::get);
            e.meter().add(SHOP, UNIT, STD, 1);
            e.closeWithin(endless);
            assertEquals(1, e.sent(), endless.toString());
            assertEquals(0, spool.size());
        }
    }

    @Test
    void aTransportThatIgnoresInterruptsPostsNoFurtherBatchOnceCut() throws Exception {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = meter(clock, spool);
        m.add(SHOP, UNIT, STD, 1);
        clock.set(T0 + 61_000);
        spool.append(m.drain());
        m.add(SHOP, UNIT, STD, 2); // the current window: a second batch
        final Deaf deaf = new Deaf();
        final UsageEmitter e = new UsageEmitter(m, spool, () -> deaf, clock::get);
        final long started = System.nanoTime();
        e.closeWithin(Duration.ofMillis(200));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 200 + MARGIN_MS);
        assertTrue(deaf.entered.await(5, TimeUnit.SECONDS));
        final Thread last = blockedInDeaf();
        assertNotNull(last);
        assertEquals("gluonify-usage-last-send", last.getName());
        deaf.release.countDown();
        last.join(5_000);
        assertFalse(last.isAlive());
        assertEquals(1, deaf.bodies.size(), "the first batch only: the pass stops before the next one");
        assertEquals(1, spool.size(), "the second batch waits for the next emitter");
    }

    @Test
    void closeWithAFailingClockStillSpoolsEveryWindow() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final LongSupplier broken = () -> {
            throw new IllegalStateException("clock broke");
        };
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, broken, spool);
        final UsageMeter.Attribution billable = new UsageMeter.Attribution(false, null);
        m.add(T0 + 1_000, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), billable);
        final Accepting up = new Accepting();
        final UsageEmitter e = new UsageEmitter(m, spool, () -> up, broken);
        e.close();
        assertEquals(1, spool.size(), "the current window is spooled");
        assertEquals(List.of(), up.bodies, "the send reads the clock: nothing sent, nothing thrown");

        m.add(T0 + 2_000, SHOP, new UsageMeter.Measure(UNIT, STD, BigDecimal.ONE), billable);
        e.closeWithin(Duration.ofSeconds(5));
        assertEquals(2, spool.size(), "the bounded close too");
        assertEquals(List.of(), m.drain(Long.MAX_VALUE));
    }
}
