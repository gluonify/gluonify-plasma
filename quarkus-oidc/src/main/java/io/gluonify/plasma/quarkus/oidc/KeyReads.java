package io.gluonify.plasma.quarkus.oidc;

import jakarta.inject.Singleton;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How many times each tenant's key set was asked for, and how many answers were usable: noted by {@link KeySetFilter} for every read, whoever caused it, and
 * compared by {@link KeyRefresher} before and after its own.
 *
 * @author David CABILLIC
 */
@Singleton
public class KeyReads {

    private static final Count NONE = new Count(0, 0);

    private final Map<String, Count> counts = new ConcurrentHashMap<>();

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

        counts.merge(tenant, new Count(1, 0), Count::plus);
    }

    /**
     * Notes a usable answer.
     *
     * @param tenant The tenant's name
     */
    void usable(final String tenant) {

        counts.merge(tenant, new Count(0, 1), Count::plus);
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
