package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.oidc.AccessTokenCredential;
import io.quarkus.oidc.TenantIdentityProvider;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.jboss.logging.Logger;

/**
 * Has the tenants' key sets read again periodically, on its own thread. Quarkus has no call for that, but reads the set again for a token that names an unknown
 * key: this presents one, unsigned, through the public {@link TenantIdentityProvider}. The token is always refused; what counts is the read, observed by
 * {@link KeySetFilter}. It looks every {@link #LONGEST_TICK} and reads the tenants whose last good read is old enough, so that a read that failed is made again as soon as the
 * {@link ReadGate} allows it. One line in the log when a tenant's keys can no
 * longer be read, one when the known ones become too old, one when they are read again.
 *
 * @author David CABILLIC
 */
final class KeyRefresher implements AutoCloseable {

    /** Name of the timer's thread. */
    static final String THREAD = "gluonify-oidc-keys";

    /** The token that names a key nobody publishes. */
    static final String PROBE = part("{\"alg\":\"ES256\",\"typ\":\"JWT\",\"kid\":\"gluonify-key-refresh\"}") + "." + part("{}") + "." + part("unsigned");

    /** Longest time between two looks at the age of the last good reads. */
    private static final Duration LONGEST_TICK = Duration.ofSeconds(5);

    /** A refresh interval shorter than a few ticks has a shorter tick. */
    private static final int TICKS = 4;

    /** Part of the interval, in percent, drawn at random: services started together do not go on reading together. */
    private static final int SPREAD = 10;

    private static final Logger LOG = Logger.getLogger(KeyRefresher.class);

    private final Map<String, TenantIdentityProvider> tenants;

    private final KeyReads reads;

    private final ReadGate gate;

    private final Duration tick;

    /** Age of the last good read from which a tenant is read: a tick less than the interval, so that the next good one comes within it. */
    private final Duration age;

    private final Duration patience;

    /** Tenants whose keys could not be read the last time; only the timer's thread touches it. */
    private final Set<String> down = new HashSet<>();

    /** Those among them whose known keys are too old, once it is said. */
    private final Set<String> expired = new HashSet<>();

    private final ScheduledExecutorService timer =
        Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name(THREAD).factory());

    /**
     * A timer, not started.
     *
     * @param tenants  The tenants to refresh
     * @param reads    The reads observed
     * @param gate     Tells when a tenant may be read
     * @param interval Time between two good reads of a tenant's keys, positive
     * @param patience Longest wait for one tenant
     */
    KeyRefresher(final Map<String, TenantIdentityProvider> tenants, final KeyReads reads, final ReadGate gate, final Duration interval, final Duration patience) {

        if (!interval.isPositive()) {
            throw new IllegalArgumentException(OidcTenants.REFRESH_INTERVAL + " must be positive: " + interval);
        }
        this.tenants = Map.copyOf(tenants);
        this.reads = reads;
        this.gate = gate;
        this.patience = patience;
        final Duration part = interval.dividedBy(TICKS);
        this.tick = part.compareTo(LONGEST_TICK) < 0 ? part : LONGEST_TICK;
        this.age = interval.minus(tick).multipliedBy(100L - ThreadLocalRandom.current().nextInt(SPREAD)).dividedBy(100);
    }

    /**
     * The interval applied: the keys must be read well before they are too old to be trusted, a failed read or two included.
     *
     * @param interval The interval asked for
     * @return At most half of {@link KeyReads#LONGEST}
     */
    static Duration capped(final Duration interval) {

        final Duration most = KeyReads.LONGEST.dividedBy(2);
        return interval.compareTo(most) > 0 ? most : interval;
    }

    /** Starts the timer. */
    void start() {

        timer.scheduleWithFixedDelay(this::refreshAll, tick.toNanos(), tick.toNanos(), TimeUnit.NANOSECONDS);
    }

    /** Reads again the keys of every tenant whose last good read is old enough. */
    void refreshAll() {

        tenants.forEach((name, tenant) -> {
            if (reads.older(name, age) && !gate.closed(name)) {
                // An error of the JVM, such as a class missing from a native executable, would end the timer without a word: it stays in this future.
                CompletableFuture.runAsync(() -> refresh(name, tenant), Runnable::run).whenComplete((done, error) -> {
                    if (error != null) {
                        LOG.errorf(error, "OIDC tenant %s: the read of the signing keys failed unexpectedly", name);
                    }
                });
            }
        });
    }

    private void refresh(final String name, final TenantIdentityProvider tenant) {

        final KeyReads.Count before = reads.of(name);
        final String reason = present(tenant);
        final KeyReads.Count after = reads.of(name);
        if (after.usable() > before.usable()) {
            expired.remove(name);
            if (down.remove(name)) {
                LOG.infof("OIDC tenant %s: the signing keys are read again", name);
            }
        }
        else if ((after.asked() > before.asked() || after.usable() == 0) && !timer.isShutdown() && down.add(name)) {
            LOG.warnf("OIDC tenant %s: the signing keys cannot be read again (%s). Those it knows stay accepted for %d minutes after the last good read",
                name, reason, KeyReads.LONGEST.toMinutes());
        }
        if (down.contains(name) && reads.expired(name) && expired.add(name)) {
            LOG.warnf("OIDC tenant %s: its signing keys were last read more than %d minutes ago (%s). A token otherwise good is now answered 503, unless another"
                + " tenant reads its key, until a read succeeds", name, KeyReads.LONGEST.toMinutes(), reason);
        }
        // Neither: a request had started a read in the meantime.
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
