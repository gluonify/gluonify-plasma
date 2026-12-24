package io.gluonify.plasma.quarkus.oidc;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * One reader at a time for each document of each tenant, and the forced interval counted from the end of a read: Quarkus counts it from the start, so that a
 * provider answering slowly would be read back to back, and reads the discovery document of a tenant that is not ready once for each request. Nobody waits: who
 * does not enter is answered at once. Open for everyone until the application has started: Quarkus reads each provider once, and may try again, before that.
 *
 * @author David CABILLIC
 */
@Singleton
public class ReadGate {

    private static final Duration FORCED_DEFAULT = Duration.ofSeconds(10);

    private final Config config;

    private final long longest;

    private final LongSupplier clock;

    /** When each document may be read again, in the clock's time. */
    private final Map<String, AtomicLong> next = new ConcurrentHashMap<>();

    private volatile boolean started;

    /**
     * The gate of the application.
     *
     * @param config  Gives the forced interval of each tenant
     * @param timeout Longest time a read may take
     */
    @Inject
    public ReadGate(final Config config, @ConfigProperty(name = KeySetFilter.READ_TIMEOUT, defaultValue = KeySetFilter.READ_TIMEOUT_DEFAULT) final Duration timeout) {

        this(config, timeout, System::nanoTime);
    }

    /**
     * A gate with its own clock.
     *
     * @param config  Gives the forced interval of each tenant
     * @param timeout Longest time a read may take
     * @param clock   Nanoseconds
     */
    ReadGate(final Config config, final Duration timeout, final LongSupplier clock) {

        this.config = config;
        this.longest = timeout.toNanos();
        this.clock = clock;
    }

    /** From now on one reader at a time. */
    void start() {

        started = true;
    }

    /**
     * Asks to read. The end of a read that fails before the response's headers is not told: the longest time a read may take counts then.
     *
     * @param tenant   The tenant's name
     * @param document What is read
     * @return True when the caller is the only reader
     */
    boolean enter(final String tenant, final String document) {

        if (!started) {
            return true;
        }
        final long now = clock.getAsLong();
        final AtomicLong time = next.computeIfAbsent(key(tenant, document), k -> new AtomicLong(now));
        final long allowed = time.get();
        return now - allowed >= 0 && time.compareAndSet(allowed, now + longest + interval(tenant));
    }

    /**
     * Tells the end of a read.
     *
     * @param tenant   The tenant's name
     * @param document What was read
     */
    void leave(final String tenant, final String document) {

        final AtomicLong time = next.get(key(tenant, document));
        if (time != null) {
            time.set(clock.getAsLong() + interval(tenant));
        }
    }

    private long interval(final String tenant) {

        final Map<String, String> prefixes = OidcTenants.of(config.getPropertyNames());
        return config.getOptionalValue(prefixes.getOrDefault(tenant, prefixes.get(OidcTenants.DEFAULT)) + OidcTenants.FORCED_INTERVAL, Duration.class)
            .orElse(FORCED_DEFAULT).toNanos();
    }

    private static String key(final String tenant, final String document) {

        return document + " " + tenant;
    }
}
