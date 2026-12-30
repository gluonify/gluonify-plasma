package io.gluonify.plasma.quarkus.oidc;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.security.Key;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;

/**
 * How many times each tenant's key set was asked for, and how many answers were usable: noted by {@link KeySetFilter} for every read, whoever caused it, and
 * compared by {@link KeyRefresher} before and after its own. Also when each key was last read, for {@link KeyAge}.
 *
 * @author David CABILLIC
 */
@ApplicationScoped
public class KeyReads {

    /** Longest time a key is trusted after the last good read that held it. No setting: a longer one would keep a withdrawn key accepted for as long. */
    static final Duration LONGEST = Duration.ofHours(1);

    private static final Count NONE = new Count(0, 0);

    private final Map<String, Count> counts = new ConcurrentHashMap<>();

    /** Whether the last read of each tenant's keys succeeded: false as soon as one starts. */
    private final Map<String, Boolean> available = new ConcurrentHashMap<>();

    /** When each tenant's keys were last read with success, in the clock's time. */
    private final Map<String, Long> read = new ConcurrentHashMap<>();

    /** The keys of each tenant's last answer, trusted once Quarkus takes it. */
    private final Map<String, Set<Key>> answered = new ConcurrentHashMap<>();

    /** When each tenant last read each key with success, in the clock's time. A withdrawn key stays here: one that is absent would be taken for trusted. */
    private final Map<Key, Map<String, Long>> keys = new ConcurrentHashMap<>();

    /** When each tenant first received each key, in an answer Quarkus may not have taken: the age of a key only while no good read has held it. */
    private final Map<Key, Map<String, Long>> received = new ConcurrentHashMap<>();

    private final LongSupplier clock;

    /** Replaced as a whole at the start: a reader takes it once. */
    private final AtomicReference<Start> start = new AtomicReference<>(new Start(Set.of(), false));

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
     * What the service has started with.
     *
     * @param periodic The tenants read periodically, unchangeable
     * @param all      Whether the service has no other
     * @author David CABILLIC
     */
    private record Start(Set<String> periodic, boolean all) {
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
     * Notes the keys of an answer Quarkus has not taken yet. A key that no good read ever held has its age from its first answer, so that no key Quarkus may hold is
     * without one, even when two reads cross before the start of the application. An answer never makes a key younger: only a good read does.
     *
     * @param tenant The tenant's name
     * @param set    Its keys
     */
    void answered(final String tenant, final Set<Key> set) {

        final long now = clock.getAsLong();
        set.forEach(key -> received.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).putIfAbsent(tenant, now));
        answered.put(tenant, set);
    }

    /**
     * Notes a usable answer.
     *
     * @param tenant The tenant's name
     */
    void usable(final String tenant) {

        final long now = clock.getAsLong();
        answered.getOrDefault(tenant, Set.of()).forEach(key -> keys.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).put(tenant, now));
        read.put(tenant, now);
        available.put(tenant, true);
        counts.merge(tenant, new Count(0, 1), Count::plus);
    }

    /**
     * Notes what the service has started with.
     *
     * @param tenants The tenants read periodically
     * @param every   Whether the service has no other
     */
    void started(final Set<String> tenants, final boolean every) {

        start.set(new Start(Set.copyOf(tenants), every));
    }

    /**
     * Whether no bearer token can be judged: the service has started without its provider, and nothing was read since.
     *
     * @return True until the first good read of any tenant; never true when a tenant is read only because of a request
     */
    boolean cold() {

        final Start now = start.get();
        return now.all() && !now.periodic().isEmpty() && now.periodic().stream().noneMatch(read::containsKey);
    }

    /**
     * Whether a key is no longer trusted: its last good read, of any tenant, is {@link #LONGEST} old; without one, its first answer is.
     *
     * @param key The key that verified a token
     * @return False as well for a key that no provider gave, or only one that is not read periodically: its age says nothing of the provider
     */
    boolean tooOld(final Key key) {

        final long now = clock.getAsLong();
        final LongPredicate old = time -> now - time >= LONGEST.toNanos();
        final Map<String, Long> good = keys.getOrDefault(key, Map.of());
        final Map<String, Long> first = received.getOrDefault(key, Map.of());
        if (first.keySet().stream().noneMatch(start.get().periodic()::contains)) {
            return false;
        }
        return good.isEmpty() ? first.values().stream().mapToLong(Long::longValue).anyMatch(old) : good.values().stream().mapToLong(Long::longValue).allMatch(old);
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
     * Whether a tenant's known keys are too old to be trusted, as far as this tenant has read them.
     *
     * @param tenant The tenant's name
     * @return True when its last good read is {@link #LONGEST} old, false when there was none
     */
    boolean expired(final String tenant) {

        return read.containsKey(tenant) && older(tenant, LONGEST);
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
