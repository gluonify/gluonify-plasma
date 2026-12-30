package io.gluonify.plasma.quarkus.oidc;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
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
@ApplicationScoped
public class ReadGate {

    /** Start of the property of a tenant's interval, followed by its prefix; written by {@link ForcedIntervalConfigSourceFactory}. */
    static final String INTERVAL_OF = "gluonify.oidc.read-interval.";

    /** Longest interval applied: several reads may fail before the known keys are too old to be trusted ({@link KeyReads#LONGEST}). */
    static final Duration LONGEST_INTERVAL = KeyReads.LONGEST.dividedBy(4);

    private static final Duration FORCED_DEFAULT = Duration.ofSeconds(10);

    private final Config config;

    private final long longest;

    private final LongSupplier clock;

    /** When each document may be read again, in the clock's time. */
    private final Map<Key, AtomicLong> next = new ConcurrentHashMap<>();

    private volatile boolean started;

    /**
     * What is read.
     *
     * @param tenant   The tenant's name
     * @param document The document
     * @author David CABILLIC
     */
    private record Key(String tenant, String document) {
    }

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

    /**
     * The interval applied to a tenant.
     *
     * @param forced The interval asked for
     * @return At most {@link #LONGEST_INTERVAL}
     */
    static Duration capped(final Duration forced) {

        return forced.compareTo(LONGEST_INTERVAL) > 0 ? LONGEST_INTERVAL : forced;
    }

    /** From now on one reader at a time. */
    void start() {

        started = true;
    }

    /**
     * Asks to read. When the end is not told (Quarkus' own request failed), the longest time a read may take counts.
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
        final AtomicLong time = next.computeIfAbsent(new Key(tenant, document), k -> new AtomicLong(now));
        final long allowed = time.get();
        return now - allowed >= 0 && time.compareAndSet(allowed, now + longest + interval(tenant));
    }

    /**
     * Whether a read of a tenant would be refused now.
     *
     * @param tenant The tenant's name
     * @return True when one of its documents is being read, or was too short a time ago
     */
    boolean closed(final String tenant) {

        final long now = clock.getAsLong();
        return next.entrySet().stream().anyMatch(time -> time.getKey().tenant().equals(tenant) && now - time.getValue().get() < 0);
    }

    /**
     * Tells the end of a read.
     *
     * @param tenant   The tenant's name
     * @param document What was read
     */
    void leave(final String tenant, final String document) {

        final AtomicLong time = next.get(new Key(tenant, document));
        if (time != null) {
            time.set(clock.getAsLong() + interval(tenant));
        }
    }

    private long interval(final String tenant) {

        return config.getOptionalValue(INTERVAL_OF + OidcTenants.prefix(config, tenant), Duration.class).map(ReadGate::capped).orElse(FORCED_DEFAULT).toNanos();
    }
}
