package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * One reader at a time, and the interval counted from the end of a read; the clock is the test's.
 *
 * @author David CABILLIC
 */
class ReadGateTest {

    private static final String TENANT = "portal";

    private static final String KEYS = "keys";

    private final AtomicLong now = new AtomicLong(Long.MAX_VALUE - 5);

    private final ReadGate gate = new ReadGate(new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(
        Map.of("quarkus.oidc.portal.auth-server-url", "http://charm", "gluonify.oidc.read-interval.quarkus.oidc.portal", "PT20S"), "service", 250)).build(),
        Duration.ofSeconds(5), now::get);

    private void after(final long seconds) {

        now.addAndGet(Duration.ofSeconds(seconds).toNanos());
    }

    @Test
    void everyoneReadsUntilTheStart() {

        assertTrue(gate.enter(TENANT, KEYS));
        gate.leave(TENANT, KEYS);
        assertTrue(gate.enter(TENANT, KEYS));
        gate.start();
        assertTrue(gate.enter(TENANT, KEYS), "the reads of the start do not count");
        assertFalse(gate.enter(TENANT, KEYS));
    }

    @Test
    void theIntervalRunsFromTheEndOfTheRead() {

        gate.start();
        assertFalse(gate.closed(TENANT));
        assertTrue(gate.enter(TENANT, KEYS));
        assertTrue(gate.closed(TENANT));
        assertFalse(gate.closed("other"));
        after(4);
        gate.leave(TENANT, KEYS);
        after(19);
        assertTrue(gate.closed(TENANT));
        assertFalse(gate.enter(TENANT, KEYS), "23 seconds after the start, 19 after the end");
        after(1);
        assertFalse(gate.closed(TENANT));
        assertTrue(gate.enter(TENANT, KEYS));
    }

    @Test
    void anEndThatIsNotToldIsTheLongestRead() {

        gate.start();
        assertTrue(gate.enter(TENANT, KEYS));
        after(24);
        assertFalse(gate.enter(TENANT, KEYS));
        after(1);
        assertTrue(gate.enter(TENANT, KEYS));
    }

    @Test
    void tenantsAndDocumentsAreReadApartAndTenSecondsIsTheDefault() {

        gate.start();
        assertTrue(gate.enter(TENANT, KEYS));
        assertTrue(gate.enter(TENANT, "discovery"));
        assertTrue(gate.enter("other", KEYS));
        gate.leave("other", KEYS);
        after(9);
        assertFalse(gate.enter("other", KEYS));
        after(1);
        assertTrue(gate.enter("other", KEYS));
    }

    @Test
    void oneOfManyThreadsReads() {

        gate.start();
        final AtomicInteger readers = new AtomicInteger();
        IntStream.range(0, 1000).parallel().filter(i -> gate.enter(TENANT, KEYS)).forEach(i -> readers.incrementAndGet());
        assertEquals(1, readers.get());
    }

    @Test
    void anIntervalThatWouldOutliveTheKeysIsCapped() {

        final AtomicLong time = new AtomicLong();
        final ReadGate slow = new ReadGate(new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(
            Map.of("quarkus.oidc.auth-server-url", "http://charm", "gluonify.oidc.read-interval.quarkus.oidc", "PT2H"), "service", 250)).build(), Duration.ZERO, time::get);
        slow.start();
        assertTrue(slow.enter(OidcTenants.DEFAULT, "keys"));
        slow.leave(OidcTenants.DEFAULT, "keys");
        time.addAndGet(Duration.ofMinutes(15).toNanos() - 1);
        assertFalse(slow.enter(OidcTenants.DEFAULT, "keys"));
        time.incrementAndGet();
        assertTrue(slow.enter(OidcTenants.DEFAULT, "keys"), "a quarter of the hour, not two hours");
    }
}
