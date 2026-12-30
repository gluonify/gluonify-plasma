package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.oidc.AccessTokenCredential;
import io.quarkus.oidc.TenantIdentityProvider;
import io.quarkus.security.AuthenticationFailedException;
import io.quarkus.security.identity.SecurityIdentity;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.mutiny.Uni;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;

/**
 * The timer without Quarkus: what it logs, that one tenant's failure does not keep the others from being read, and that nothing survives its stop.
 *
 * @author David CABILLIC
 */
class KeyRefresherTest {

    private static final String TENANT = "Default";

    private static final String OTHER = "other";

    private static final String KEYS = "keys";

    private static final Duration LONG = Duration.ofHours(1);

    private static final Duration SHORT = Duration.ofMillis(20);

    private final AtomicLong now = new AtomicLong();

    private final KeyReads reads = new KeyReads(now::get);

    private final ReadGate gate = new ReadGate(new SmallRyeConfigBuilder().build(), Duration.ofSeconds(1), now::get);

    private static Uni<SecurityIdentity> refused() {

        return Uni.createFrom().failure(new AuthenticationFailedException(new IllegalStateException("unknown key")));
    }

    private TenantIdentityProvider provider(final Runnable read) {

        return token -> {
            read.run();
            return refused();
        };
    }

    @Test
    void oneLinePerOutageAndOneAtItsEnd() {

        final Duration step = Duration.ofMinutes(10);
        final List<Boolean> usable = new CopyOnWriteArrayList<>(List.of(true, false, false, true, true, false));
        final TenantIdentityProvider tenant = provider(() -> {
            reads.asked(TENANT);
            if (Boolean.TRUE.equals(usable.removeFirst())) {
                reads.usable(TENANT);
            }
        });
        try (CapturedLog log = new CapturedLog(TENANT); KeyRefresher refresher = new KeyRefresher(Map.of(TENANT, tenant), reads, gate, step, LONG)) {
            final int[][] expected = {{0, 0}, {1, 0}, {1, 0}, {1, 1}, {1, 1}, {2, 1}};
            for (final int[] lines : expected) {
                now.addAndGet(step.toNanos());
                refresher.refreshAll();
                assertEquals(lines[0], log.count(Level.WARNING));
                assertEquals(lines[1], log.count(Level.INFO));
            }
        }
    }

    @Test
    void oneMoreLineWhenTheKnownKeysBecomeTooOld() {

        final AtomicBoolean healthy = new AtomicBoolean(true);
        final TenantIdentityProvider tenant = provider(() -> {
            reads.asked(TENANT);
            if (healthy.get()) {
                reads.usable(TENANT);
            }
        });
        final Duration minute = Duration.ofMinutes(1);
        try (CapturedLog log = new CapturedLog(TENANT);
            KeyRefresher refresher = new KeyRefresher(Map.of(TENANT, tenant), reads, gate, minute.multipliedBy(10), LONG)) {
            for (int outage = 1; outage <= 2; outage++) {
                healthy.set(true);
                later(refresher, minute.multipliedBy(10));
                healthy.set(false);
                later(refresher, minute.multipliedBy(59));
                assertEquals(2 * outage - 1, log.count(Level.WARNING));
                later(refresher, minute);
                later(refresher, minute);
                assertEquals(2 * outage, log.count(Level.WARNING), "once, and again at the next outage");
            }
            assertTrue(log.text().contains("503"), log.text());
        }
    }

    @Test
    void aReadSkippedByTheForcedIntervalIsNoOutageButAProviderNeverReadIs() {

        try (CapturedLog log = new CapturedLog(TENANT);
            KeyRefresher refresher = new KeyRefresher(Map.of(TENANT, provider(() -> { })), reads, gate, LONG, LONG)) {
            reads.asked(TENANT);
            reads.usable(TENANT);
            now.addAndGet(LONG.toNanos());
            refresher.refreshAll();
            assertEquals(0, log.count(Level.WARNING));
        }
        try (CapturedLog log = new CapturedLog(OTHER);
            KeyRefresher refresher = new KeyRefresher(Map.of(OTHER, provider(() -> { })), reads, gate, LONG, LONG)) {
            refresher.refreshAll();
            assertEquals(1, log.count(Level.WARNING));
        }
    }

    @Test
    void aTenantThatNeverAnswersDoesNotKeepTheOthersFromBeingRead() throws InterruptedException {

        final CountDownLatch read = new CountDownLatch(3);
        final TenantIdentityProvider silent = token -> Uni.createFrom().nothing();
        final Map<String, TenantIdentityProvider> tenants = Map.of("silent", silent, TENANT, provider(read::countDown));
        try (KeyRefresher refresher = new KeyRefresher(tenants, reads, gate, SHORT, SHORT)) {
            refresher.start();
            assertTrue(read.await(20, TimeUnit.SECONDS));
        }
    }

    @Test
    void theTimerStopsEvenDuringAReadAndLogsNothing() throws InterruptedException {

        final CountDownLatch reading = new CountDownLatch(1);
        final AtomicReference<Thread> timer = new AtomicReference<>();
        final TenantIdentityProvider silent = token -> {
            timer.set(Thread.currentThread());
            reading.countDown();
            return Uni.createFrom().nothing();
        };
        try (CapturedLog log = new CapturedLog(TENANT)) {
            try (KeyRefresher refresher = new KeyRefresher(Map.of(TENANT, silent), reads, gate, SHORT, LONG)) {
                refresher.start();
                assertTrue(reading.await(20, TimeUnit.SECONDS));
                assertEquals(KeyRefresher.THREAD, timer.get().getName());
            }
            KeyControl.await(() -> !timer.get().isAlive(), "the timer's thread ended");
            assertEquals(0, log.count(Level.WARNING));
        }
    }

    @Test
    void aFailedReadIsMadeAgainAsSoonAsTheGateAllowsItAndAGoodOneAfterTheInterval() {

        final AtomicInteger asked = new AtomicInteger();
        final AtomicBoolean healthy = new AtomicBoolean(true);
        final TenantIdentityProvider tenant = provider(() -> {
            asked.incrementAndGet();
            gate.enter(TENANT, KEYS);
            reads.asked(TENANT);
            if (healthy.get()) {
                reads.usable(TENANT);
            }
            gate.leave(TENANT, KEYS);
        });
        gate.start();
        try (KeyRefresher refresher = new KeyRefresher(Map.of(TENANT, tenant), reads, gate, Duration.ofMinutes(5), LONG)) {
            refresher.refreshAll();
            assertEquals(1, asked.get());
            later(refresher, Duration.ofMinutes(4));
            assertEquals(1, asked.get(), "the last good read is recent");
            healthy.set(false);
            later(refresher, Duration.ofSeconds(55));
            assertEquals(2, asked.get(), "before the interval is over");
            later(refresher, Duration.ofSeconds(9));
            assertEquals(2, asked.get(), "the gate is closed for ten seconds");
            healthy.set(true);
            later(refresher, Duration.ofSeconds(1));
            assertEquals(3, asked.get(), "no wait for the next interval");
            later(refresher, Duration.ofMinutes(4));
            assertEquals(3, asked.get());
        }
    }

    private void later(final KeyRefresher refresher, final Duration time) {

        now.addAndGet(time.toNanos());
        refresher.refreshAll();
    }

    @Test
    void anErrorDuringOneReadDoesNotEndTheTimer() throws InterruptedException {

        final CountDownLatch read = new CountDownLatch(3);
        final TenantIdentityProvider broken = provider(() -> {
            read.countDown();
            throw new NoClassDefFoundError("a class missing from a native executable");
        });
        try (CapturedLog log = new CapturedLog(TENANT);
            KeyRefresher refresher = new KeyRefresher(Map.of(TENANT, broken), reads, gate, SHORT, SHORT)) {
            refresher.start();
            assertTrue(read.await(20, TimeUnit.SECONDS));
            assertTrue(log.count(Level.SEVERE) > 0);
        }
    }

    @Test
    void anIntervalThatIsNotPositiveIsRefusedByName() {

        final Map<String, TenantIdentityProvider> none = Map.of();
        final String message = assertThrows(IllegalArgumentException.class, () -> new KeyRefresher(none, reads, gate, Duration.ZERO, LONG)).getMessage();
        assertTrue(message.contains("gluonify.oidc.key-refresh-interval"), message);
    }

    @Test
    void theKeysAreReadWellBeforeTheyAreTooOld() {

        assertEquals(Duration.ofMinutes(30), KeyRefresher.capped(Duration.ofHours(24)));
        assertEquals(Duration.ofMinutes(5), KeyRefresher.capped(Duration.ofMinutes(5)));
    }

    @Test
    void theProbeIsAJwtForQuarkusNotAnOpaqueToken() {

        assertEquals(3, KeyRefresher.PROBE.split("\\.").length);
        assertEquals(KeyRefresher.PROBE, new AccessTokenCredential(KeyRefresher.PROBE).getToken());
    }
}
