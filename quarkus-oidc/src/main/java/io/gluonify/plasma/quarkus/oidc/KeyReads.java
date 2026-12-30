package io.gluonify.plasma.quarkus.oidc;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * How many times each tenant's key set was asked for, and how many answers were usable: noted by {@link KeySetFilter} for every read, whoever caused it, and
 * compared by {@link KeyRefresher} before and after its own.
 *
 * @author David CABILLIC
 */
@ApplicationScoped
public class KeyReads {

    private static final Count NONE = new Count(0, 0);

    private final Map<String, Count> counts = new ConcurrentHashMap<>();

    /** Whether the last read of each tenant's keys succeeded: false as soon as one starts. */
    private final Map<String, Boolean> available = new ConcurrentHashMap<>();

    /** When each tenant's keys were last read with success, in the clock's time. */
    private final Map<String, Long> read = new ConcurrentHashMap<>();

    private final LongSupplier clock;

    /** The tenants the service started with, when each is read periodically. */
    private volatile Set<String> awaited = Set.of();

    /** The reads of the application. */
    @Inject
    public KeyReads() {

        this(System::nanoTime);
    }

    /**
     * Reads with their own clock.
     *
     * @param clock Nanoseconds
     */
    KeyReads(final LongSupplier clock) {

        this.clock = clock;
    }

    /**
     * The reads of a tenant's key set since the start.
     *
     * @param asked  Requests sent
     * @param usable Answers that replaced the known keys
     * @author David CABILLIC
     */
    record Count(long asked, long usable) {

        private Count plus(final Count other) {

            return new Count(asked + other.asked, usable + other.usable);
        }
    }

    /**
     * Notes a request.
     *
     * @param tenant The tenant's name
     */
    void asked(final String tenant) {

        available.put(tenant, false);
        counts.merge(tenant, new Count(1, 0), Count::plus);
    }

    /**
     * Notes a usable answer.
     *
     * @param tenant The tenant's name
     */
    void usable(final String tenant) {

        read.put(tenant, clock.getAsLong());
        available.put(tenant, true);
        counts.merge(tenant, new Count(0, 1), Count::plus);
    }

    /**
     * Notes what the service has started with.
     *
     * @param tenants Its tenants, none when one of them is not read periodically: only a request would have that one read
     */
    void await(final Set<String> tenants) {

        awaited = Set.copyOf(tenants);
    }

    /**
     * Whether no bearer token can be judged: the service has started without its provider, and nothing was read since.
     *
     * @return True until the first good read of any tenant
     */
    boolean cold() {

        return !awaited.isEmpty() && awaited.stream().noneMatch(read::containsKey);
    }

    /**
     * Whether a tenant's keys must be read again.
     *
     * @param tenant The tenant's name
     * @param age    Age of the last good read from which they must
     * @return True when that read is as old, or when there was none
     */
    boolean older(final String tenant, final Duration age) {

        final Long last = read.get(tenant);
        return last == null || clock.getAsLong() - last >= age.toNanos();
    }

    /**
     * Whether a key that is not among the known ones does not exist, as far as the provider can say.
     *
     * @param tenant The tenant's name
     * @return False when the last read failed or is in progress, or when there was none
     */
    boolean available(final String tenant) {

        return available.getOrDefault(tenant, false);
    }

    /**
     * The reads so far.
     *
     * @param tenant The tenant's name
     * @return Its counts
     */
    Count of(final String tenant) {

        return counts.getOrDefault(tenant, NONE);
    }
}
