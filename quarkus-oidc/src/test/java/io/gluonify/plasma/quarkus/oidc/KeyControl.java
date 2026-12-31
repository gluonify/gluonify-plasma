package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.oidc.AccessTokenCredential;
import io.quarkus.oidc.TenantIdentityProvider;
import io.quarkus.security.AuthenticationFailedException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * The test's side of {@link KeyServer}: publishes keys, counts the reads of a key set, makes tokens, and asks a tenant whether it accepts one.
 *
 * @author David CABILLIC
 */
final class KeyControl {

    /** The issuer of a token that names none in particular. */
    static final String ISSUER = "charm";

    private static final Duration PATIENCE = Duration.ofSeconds(20);

    private static final long STEP_NANOS = Duration.ofMillis(10).toNanos();

    private final HttpClient client = HttpClient.newHttpClient();

    private final String base;

    KeyControl(final String base) {

        this.base = base;
    }

    /** Publishes these keys, or this unusable answer; returns how many times the set was read before. */
    int publish(final String realm, final String what) {

        return Integer.parseInt(send(HttpRequest.newBuilder(URI.create(base + "/control/" + realm + "?" + what)).build()));
    }

    /** How many times the key set of the realm was read. */
    int reads(final String realm) {

        return Integer.parseInt(send(HttpRequest.newBuilder(URI.create(base + "/control/" + realm)).build()));
    }

    /** Publishes, then waits until a read that began after the publication is over (the next one has begun: one read at a time per tenant). */
    void publishAndLetItBeRead(final String realm, final String what) {

        final int before = publish(realm, what);
        await(() -> reads(realm) >= before + 2, "the key set of " + realm + " read again");
    }

    /** A new token with valid dates, signed by this key. */
    String token(final String kid) {

        return token(kid, 300);
    }

    /** A new token that ends in this many seconds, in the past when negative. */
    String token(final String kid, final long seconds) {

        return token(kid, seconds, ISSUER);
    }

    /** The same from this issuer. */
    String token(final String kid, final long seconds, final String issuer) {

        final long now = System.currentTimeMillis() / 1000;
        final String claims = "{\"iss\":\"" + issuer + "\",\"sub\":\"tom\",\"iat\":" + Math.min(now, now + seconds - 1) + ",\"exp\":" + (now + seconds)
            + ",\"jti\":\"" + UUID.randomUUID() + "\"}";
        return send(HttpRequest.newBuilder(URI.create(base + "/sign/" + kid)).POST(HttpRequest.BodyPublishers.ofString(claims)).build());
    }

    /** Whether the tenant accepts a new token signed by this key. */
    boolean accepted(final TenantIdentityProvider tenant, final String kid) {

        try {
            return !tenant.authenticate(new AccessTokenCredential(token(kid))).await().atMost(PATIENCE).isAnonymous();
        }
        catch (final AuthenticationFailedException e) {
            assertTrue(e.getMessage() == null || !e.getMessage().isEmpty());
            return false;
        }
    }

    /** How many threads of the module's timer are alive in this JVM. */
    static long timers() {

        return Thread.getAllStackTraces().keySet().stream().filter(t -> KeyRefresher.THREAD.equals(t.getName())).count();
    }

    /** Waits for a condition, at most {@link #PATIENCE}. */
    static void await(final BooleanSupplier condition, final String what) {

        final long end = System.nanoTime() + PATIENCE.toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, () -> "not in time: " + what);
            LockSupport.parkNanos(STEP_NANOS);
        }
    }

    private String send(final HttpRequest request) {

        try {
            return client.send(request, HttpResponse.BodyHandlers.ofString()).body();
        }
        catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
