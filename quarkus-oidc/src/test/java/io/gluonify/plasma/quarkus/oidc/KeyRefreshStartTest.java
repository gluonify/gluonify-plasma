package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.security.AuthenticationFailedException;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.mutiny.Uni;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;

/**
 * The start of the periodic read without Quarkus: the interval applied, and what is logged of it.
 *
 * @author David CABILLIC
 */
class KeyRefreshStartTest {

    private final AtomicLong now = new AtomicLong();

    private final CountDownLatch read = new CountDownLatch(1);

    private KeyRefresh started(final Duration interval) {

        final Config config =
            new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(Map.of("quarkus.oidc.auth-server-url", "http://charm"), "service", 250)).build();
        final KeyRefresh refresh = new KeyRefresh();
        refresh.config = config;
        refresh.reads = new KeyReads(now::get);
        refresh.reads.usable(OidcTenants.DEFAULT);
        refresh.gate = new ReadGate(config, Duration.ofSeconds(1), now::get);
        refresh.interval = interval;
        refresh.timeout = Duration.ofSeconds(1);
        refresh.defaultTenant = token -> {
            read.countDown();
            return Uni.createFrom().failure(new AuthenticationFailedException());
        };
        refresh.onStart(new StartupEvent());
        return refresh;
    }

    @Test
    void anIntervalThatIsTooLongIsCappedAndSaidOnce() throws InterruptedException {

        try (CapturedLog log = new CapturedLog(KeyRefresh.class, OidcTenants.REFRESH_INTERVAL)) {
            final KeyRefresh refresh = started(Duration.ofHours(2));
            assertEquals(1, log.count(Level.WARNING));
            assertTrue(log.text().contains("PT2H") && log.text().contains("PT30M"), log.text());
            now.addAndGet(Duration.ofMinutes(30).toNanos());
            assertTrue(read.await(20, TimeUnit.SECONDS), "read after half an hour, not after two");
            refresh.onStop(new ShutdownEvent());
        }
    }

    @Test
    void anOrdinaryIntervalIsAppliedWithoutAWord() {

        try (CapturedLog log = new CapturedLog(KeyRefresh.class, OidcTenants.REFRESH_INTERVAL)) {
            started(Duration.ofMinutes(5)).onStop(new ShutdownEvent());
            assertEquals(0, log.count(Level.WARNING));
        }
    }
}
