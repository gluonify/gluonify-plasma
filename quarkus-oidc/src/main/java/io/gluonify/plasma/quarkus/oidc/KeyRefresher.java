package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.oidc.AccessTokenCredential;
import io.quarkus.oidc.TenantIdentityProvider;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.jboss.logging.Logger;

/**
 * Has the tenants' key sets read again periodically, on its own thread. Quarkus has no call for that, but reads the set again for a token that names an unknown
 * key: this presents one, unsigned, through the public {@link TenantIdentityProvider}. The token is always refused; what counts is the read, observed by
 * {@link KeySetFilter}. One line in the log when a tenant's keys can no longer be read, one when they can again.
 *
 * @author David CABILLIC
 */
final class KeyRefresher implements AutoCloseable {

    /** Name of the timer's thread. */
    static final String THREAD = "gluonify-oidc-keys";

    /** The token that names a key nobody publishes. */
    static final String PROBE = part("{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"gluonify-key-refresh\"}") + "." + part("{}") + "." + part("unsigned");

    private static final Logger LOG = Logger.getLogger(KeyRefresher.class);

    private final Map<String, TenantIdentityProvider> tenants;

    private final KeyReads reads;

    private final Duration interval;

    private final Duration patience;

    /** Tenants whose keys could not be read the last time; only the timer's thread touches it. */
    private final Set<String> down = new HashSet<>();

    private final ScheduledExecutorService timer =
        Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name(THREAD).factory());

    /**
     * A timer, not started.
     *
     * @param tenants  The tenants to refresh
     * @param reads    The reads observed
     * @param interval Time between two reads of a tenant's keys
     * @param patience Longest wait for one tenant
     */
    KeyRefresher(final Map<String, TenantIdentityProvider> tenants, final KeyReads reads, final Duration interval, final Duration patience) {

        this.tenants = Map.copyOf(tenants);
        this.reads = reads;
        this.interval = interval;
        this.patience = patience;
    }

    /** Starts the timer. The first read comes after a random part of the interval, its second half, so that services started together do not read together. */
    void start() {

        final long period = interval.toNanos();
        timer.scheduleAtFixedRate(this::refreshAll, period / 2 + ThreadLocalRandom.current().nextLong(period / 2), period, TimeUnit.NANOSECONDS);
    }

    /** Reads every tenant's keys again. */
    void refreshAll() {

        tenants.forEach(this::refresh);
    }

    private void refresh(final String name, final TenantIdentityProvider tenant) {

        final KeyReads.Count before = reads.of(name);
        final String reason = present(tenant);
        final KeyReads.Count after = reads.of(name);
        if (after.usable() > before.usable()) {
            if (down.remove(name)) {
                LOG.infof("OIDC tenant %s: the signing keys are read again", name);
            }
        }
        else if ((after.asked() > before.asked() || after.usable() == 0) && !timer.isShutdown() && down.add(name)) {
            LOG.warnf("OIDC tenant %s: the signing keys cannot be read again (%s). The known keys stay accepted; a try every %s, no other line until it succeeds",
                name, reason, interval);
        }
        // Neither: a request had the set read less than the forced interval ago, Quarkus did not read it again.
    }

    /**
     * Presents the probe.
     *
     * @return Why it was refused, for the log
     */
    private String present(final TenantIdentityProvider tenant) {

        try {
            tenant.authenticate(new AccessTokenCredential(PROBE)).await().atMost(patience);
            return "no answer";
        }
        catch (final RuntimeException e) {
            LOG.debug("The probe is refused, as expected");
            return reason(e);
        }
    }

    /** The message when it is written by this module, else the class alone: a parser's message quotes the answer. */
    private static String reason(final Throwable failure) {

        Throwable cause = failure;
        while (cause.getCause() != null && !(cause instanceof KeyReadException)) {
            cause = cause.getCause();
        }
        return cause instanceof KeyReadException ? cause.getMessage() : cause.getClass().getName();
    }

    private static String part(final String text) {

        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    /** Stops the timer, a read in progress included. */
    @Override
    public void close() {

        timer.shutdownNow();
    }
}
