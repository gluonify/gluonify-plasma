package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A {@link UsageEmitter#tick()} that is sending when the service closes with {@link UsageEmitter#closeWithin(Duration)}: its request is cut at the
 * budget, its batch stays in the spool and is sent once by the next emitter, the scheduler's thread leaves without the cut's interrupt, and no pass
 * posts after the cut.
 *
 * @author David CABILLIC
 */
class UsageEmitterInFlightTest {

    static final long T0 = UsageEmitterCloseTest.T0;

    static final UsageRecord.Subject SHOP = UsageEmitterCloseTest.SHOP;

    static final String UNIT = UsageEmitterCloseTest.UNIT;

    static final Map<String, String> STD = UsageEmitterCloseTest.STD;

    /** The bound within which a cut tick must have left its transport (a one-second budget; five seconds of margin for a loaded build machine). */
    static final long BOUND_MS = 5_000;

    @TempDir
    Path dir;

    HttpServer server;

    final ExecutorService handlers = Executors.newCachedThreadPool();

    final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void stop() {

        release.countDown();
        if (server != null) {
            server.stop(0);
        }
        handlers.shutdownNow();
    }

    /**
     * A tick on a thread of its own, as on a service's scheduler, that notes whether its thread is interrupted when the tick returns.
     *
     * @author David CABILLIC
     */
    static final class Ticking {

        final AtomicBoolean interruptedAfter = new AtomicBoolean();

        final Thread thread;

        Ticking(final UsageEmitter e) {

            thread = new Thread(() -> {
                e.tick();
                interruptedAfter.set(Thread.currentThread().isInterrupted());
            }, "test-scheduler");
            thread.start();
        }

        /** Waits for the tick at most until {@code deadlineNanos}; true if it ended. */
        boolean endsBy(final long deadlineNanos) throws InterruptedException {

            thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())));
            return !thread.isAlive();
        }
    }

    UsageSpool spool(final AtomicLong clock) {

        return new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
    }

    /** One closed window in the spool's meter, the clock moved past it. */
    static UsageMeter closedWindow(final AtomicLong clock, final UsageSpool spool) {

        final UsageMeter m = UsageEmitterCloseTest.meter(clock, spool);
        m.add(SHOP, UNIT, STD, 1);
        clock.set(T0 + 61_000);
        return m;
    }

    static List<String> pendingIds(final UsageSpool spool) {

        final List<String> lines = new java.util.ArrayList<>();
        for (final UsageSpool.Batch b : spool.pending()) {
            lines.addAll(b.lines());
        }
        return UsageEmitterCloseTest.ids(lines);
    }

    @Test
    void aTickThatNeverGetsAnAnswerIsCutWithinTheBudgetAndItsBatchIsSentOnceLater() throws Exception {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = spool(clock);
        final UsageEmitterCloseTest.Silent silent = new UsageEmitterCloseTest.Silent();
        final UsageEmitter e = new UsageEmitter(closedWindow(clock, spool), spool, () -> silent, clock::get);
        final Ticking tick = new Ticking(e);
        assertTrue(silent.entered.await(5, TimeUnit.SECONDS), "the tick is sending");
        final long started = System.nanoTime();
        e.closeWithin(Duration.ofSeconds(1));
        final long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(tookMs < BOUND_MS, "returned after " + tookMs + " ms");
        assertTrue(tick.endsBy(started + TimeUnit.MILLISECONDS.toNanos(BOUND_MS)), "the tick left the transport within the bound");
        assertEquals(0, silent.cut.getCount(), "its post was interrupted");
        assertFalse(tick.interruptedAfter.get(), "the scheduler's thread leaves without the cut's interrupt");
        assertEquals(UsageEmitterCloseTest.ids(silent.bodies), pendingIds(spool), "the batch is still in the spool");

        final UsageSpool again = spool(clock);
        final UsageEmitterCloseTest.Accepting up = new UsageEmitterCloseTest.Accepting();
        final UsageEmitter next = new UsageEmitter(UsageEmitterCloseTest.meter(clock, again), again, () -> up, clock::get);
        next.tick();
        assertEquals(UsageEmitterCloseTest.ids(silent.bodies), UsageEmitterCloseTest.ids(up.bodies), "sent again under the same id");
        assertEquals(1, next.sent());
        assertEquals(0, again.size());
    }

    @Test
    void aTickThroughHttpHasItsRequestCancelledAndTheNextEmitterSendsTheSameIds() throws Exception {

        final List<String> received = new CopyOnWriteArrayList<>();
        final CountDownLatch arrived = new CountDownLatch(1);
        final AtomicBoolean hang = new AtomicBoolean(true);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(handlers);
        server.createContext("/", ex -> {
            received.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            arrived.countDown();
            if (hang.get()) {
                try {
                    release.await();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            ex.sendResponseHeaders(202, -1);
            ex.close();
        });
        server.start();
        final String base = "http://127.0.0.1:" + server.getAddress().getPort();

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = spool(clock);
        final UsageEmitter.Transport http = UsageEmitter.http(base, null);
        final UsageEmitter e = new UsageEmitter(closedWindow(clock, spool), spool, () -> http, clock::get);
        final Ticking tick = new Ticking(e);
        assertTrue(arrived.await(5, TimeUnit.SECONDS), "the calorimeter holds the request");
        final long started = System.nanoTime();
        e.closeWithin(Duration.ofSeconds(1));
        assertTrue(tick.endsBy(started + TimeUnit.MILLISECONDS.toNanos(BOUND_MS)), "the tick left the transport within the bound");
        assertFalse(tick.interruptedAfter.get());
        assertEquals(UsageEmitterCloseTest.ids(received), pendingIds(spool), "the batch the calorimeter may have taken is still in the spool");

        hang.set(false);
        final UsageSpool again = spool(clock);
        final UsageEmitter next = new UsageEmitter(UsageEmitterCloseTest.meter(clock, again), again, () -> http, clock::get);
        next.tick();
        assertEquals(1, next.sent());
        assertEquals(2, received.size());
        assertEquals(UsageEmitterCloseTest.ids(received.subList(0, 1)), UsageEmitterCloseTest.ids(received.subList(1, 2)),
                "the resend carries the same ids: a duplicate if the first had been taken, counted once");
    }

    @Test
    void aTransportThatIgnoresTheCutHasItsAnswerAppliedAndNothingMoreIsPosted() throws Exception {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = spool(clock);
        final UsageMeter m = UsageEmitterCloseTest.meter(clock, spool);
        m.add(SHOP, UNIT, STD, 1);
        clock.set(T0 + 61_000);
        spool.append(m.drain());
        m.add(SHOP, UNIT, STD, 2);
        clock.set(T0 + 121_000); // two closed windows: two batches
        final UsageEmitterCloseTest.Deaf deaf = new UsageEmitterCloseTest.Deaf();
        final UsageEmitter e = new UsageEmitter(m, spool, () -> deaf, clock::get);
        final Ticking tick = new Ticking(e);
        assertTrue(deaf.entered.await(5, TimeUnit.SECONDS));
        final long started = System.nanoTime();
        e.closeWithin(Duration.ofMillis(200));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < BOUND_MS, "the close itself is bounded");
        assertTrue(tick.thread.isAlive(), "a transport that ignores interrupts keeps its post until it returns");
        deaf.release.countDown();
        assertTrue(tick.endsBy(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
        assertFalse(tick.interruptedAfter.get(), "the cut's interrupt is cleared");
        assertEquals(1, deaf.bodies.size(), "no batch after the cut");
        assertEquals(1, e.sent(), "the answer it got is applied: the first batch is done with");
        assertEquals(1, spool.size(), "the second batch waits for the next start");
    }

    @Test
    void aCutDuringAPostThatThenAnswersAppliesTheAnswerAndClearsTheInterrupt() throws Exception {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = spool(clock);
        final UsageMeter m = closedWindow(clock, spool);
        final AtomicReference<UsageEmitter> self = new AtomicReference<>();
        final AtomicBoolean interruptedInPost = new AtomicBoolean();
        final UsageEmitter.Transport cutsItself = body -> {
            self.get().closeWithin(Duration.ZERO); // the cut lands while this post runs, then the calorimeter answers
            interruptedInPost.set(Thread.currentThread().isInterrupted());
            return 202;
        };
        final UsageEmitter e = new UsageEmitter(m, spool, () -> cutsItself, clock::get);
        self.set(e);
        final Ticking tick = new Ticking(e);
        assertTrue(tick.endsBy(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
        assertTrue(interruptedInPost.get(), "the cut interrupted the post");
        assertFalse(tick.interruptedAfter.get(), "and its interrupt was cleared when the post returned");
        assertEquals(1, e.sent());
        assertEquals(0, spool.size());
    }

    @Test
    void aCutThatTheTransportTurnsIntoAnExceptionIsNotAnUnreachableCalorimeter() throws Exception {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = spool(clock);
        final UsageMeter m = closedWindow(clock, spool);
        final AtomicReference<UsageEmitter> self = new AtomicReference<>();
        final UsageEmitter.Transport relay = body -> {
            self.get().closeWithin(Duration.ZERO); // as Strange's relay: the interrupt ends its wait with an IOException
            throw new java.io.IOException("interrupted");
        };
        final UsageEmitter e = new UsageEmitter(m, spool, () -> relay, clock::get);
        self.set(e);
        final Ticking tick = new Ticking(e);
        assertTrue(tick.endsBy(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
        assertFalse(tick.interruptedAfter.get());
        assertEquals(0, e.lastStatus(), "cut by the emitter, not unreachable");
        assertEquals(1, spool.size(), "the batch waits for the next start");
    }

    @Test
    void aLastSendCutThroughARelayIsNotAnUnreachableCalorimeter() throws Exception {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = spool(clock);
        final CountDownLatch entered = new CountDownLatch(1);
        final UsageEmitter.Transport relay = body -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException("interrupted"); // as Strange's relay
            }
            return 202;
        };
        final UsageEmitter e = new UsageEmitter(closedWindow(clock, spool), spool, () -> relay, clock::get);
        e.closeWithin(Duration.ofMillis(200));
        assertTrue(entered.await(5, TimeUnit.SECONDS), "the last send was posting");
        for (final Thread t : Thread.getAllStackTraces().keySet()) {
            if ("gluonify-usage-last-send".equals(t.getName())) {
                t.join(5_000);
                assertFalse(t.isAlive(), "the last send ended");
            }
        }
        assertEquals(0, e.lastStatus(), "cut by the emitter, not unreachable");
        assertEquals(1, spool.size(), "the batch waits for the next start");
    }

    @Test
    void afterACutNoPassPosts() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = spool(clock);
        final UsageEmitterCloseTest.Accepting up = new UsageEmitterCloseTest.Accepting();
        final UsageEmitter e = new UsageEmitter(closedWindow(clock, spool), spool, () -> up, clock::get);
        e.closeWithin(Duration.ZERO);
        e.tick();
        e.close();
        clock.addAndGet(UsageEmitter.MAX_BACKOFF);
        e.tick();
        assertEquals(List.of(), up.bodies);
        assertEquals(1, spool.size(), "spooled, kept for the next start");
    }

    @Test
    void aZeroBudgetCutsATickThatIsSendingAtOnce() throws Exception {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = spool(clock);
        final UsageEmitterCloseTest.Silent silent = new UsageEmitterCloseTest.Silent();
        final UsageEmitter e = new UsageEmitter(closedWindow(clock, spool), spool, () -> silent, clock::get);
        final Ticking tick = new Ticking(e);
        assertTrue(silent.entered.await(5, TimeUnit.SECONDS));
        e.closeWithin(Duration.ZERO);
        assertTrue(tick.endsBy(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
        assertTrue(silent.cut.await(5, TimeUnit.SECONDS));
        assertFalse(tick.interruptedAfter.get());
        assertEquals(1, spool.size());
    }

    @Test
    void anInterruptFromTheServiceIsKept() throws Exception {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = spool(clock);
        final UsageEmitterCloseTest.Silent silent = new UsageEmitterCloseTest.Silent();
        final UsageEmitter e = new UsageEmitter(closedWindow(clock, spool), spool, () -> silent, clock::get);
        final Ticking tick = new Ticking(e);
        assertTrue(silent.entered.await(5, TimeUnit.SECONDS));
        tick.thread.interrupt(); // the service stops its scheduler with shutdownNow, without closing the emitter
        assertTrue(tick.endsBy(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
        assertTrue(tick.interruptedAfter.get(), "not the emitter's interrupt: kept");
        assertEquals(1, spool.size());
    }

    @Test
    void aCloseThatEndsInTimeDoesNotCut() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = spool(clock);
        final UsageEmitterCloseTest.Accepting up = new UsageEmitterCloseTest.Accepting();
        final UsageEmitter e = new UsageEmitter(closedWindow(clock, spool), spool, () -> up, clock::get);
        e.closeWithin(Duration.ofSeconds(5));
        assertEquals(1, up.bodies.size());
        e.meter().add(SHOP, UNIT, STD, 1);
        clock.addAndGet(60_000);
        e.tick();
        assertEquals(2, up.bodies.size(), "a close that finished in time does not cut: a later tick still sends");
        assertEquals(0, spool.size());
    }
}
