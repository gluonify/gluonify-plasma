package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What a client receives over HTTP while the provider cannot be read: 503 for a token whose key cannot be established, at once except for the one request that
 * reads, and 401 for a token known to be bad. Each test has its own tenant; the periodic read is far away.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(KeysUnavailableOidcTest.OneTenantPerTest.class)
class KeysUnavailableOidcTest {

    private static final String STALL = "stall";

    private static final String BROKEN = "broken";

    /** Realm of the default tenant. */
    private static final String MAIN_REALM = "main";

    /** Tenant whose interval is one second. */
    private static final String WINDOW = "window";

    private static final long WINDOW_NANOS = Duration.ofSeconds(1).toNanos();

    private static final String KNOWN = "a";

    private static final String UNKNOWN = "never-published";

    private static final String GUARDED = "guarded/";

    private static final int REQUESTS = 200;

    /** For a request that is never answered. */
    private static final Duration PATIENCE = Duration.ofSeconds(20);

    private static final int BAD_TOKEN = 401;

    private static final int UNAVAILABLE = 503;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @ConfigProperty(name = KeyServer.BASE)
    String server;

    @TestHTTPResource("/")
    URI service;

    private KeyControl control;

    /**
     * A read may last thirty seconds; the forced interval is the module's for one tenant, a fraction of a second for those that must recover.
     *
     * @author David CABILLIC
     */
    public static class OneTenantPerTest implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {

            final Map<String, String> config = new HashMap<>(Map.of("gluonify.oidc.key-refresh-interval", "24H", "gluonify.oidc.key-read-timeout", "30S",
                "quarkus.oidc.auth-server-url", "${gluonify.test.key-server}/realms/main", "quarkus.oidc.token.issuer", "any",
                "quarkus.oidc.token.forced-jwk-refresh-interval", "0.05S", "quarkus.http.auth.permission.guarded.paths", "/guarded/*",
                "quarkus.http.auth.permission.guarded.policy", "authenticated"));
            for (final String name : List.of(STALL, BROKEN, WINDOW, KeyServer.COLD_REALM + KeyServer.BROKEN, KeyServer.COLD_REALM + KeyServer.HUGE,
                KeyServer.COLD_REALM + KeyServer.STALLED, GuardedResource.RELAY)) {
                config.put("quarkus.oidc." + name + ".auth-server-url", "${gluonify.test.key-server}/realms/" + name);
                config.put("quarkus.oidc." + name + ".token.issuer", "any");
                config.put("quarkus.oidc." + name + ".tenant-paths", "/" + GUARDED + name);
                if (!STALL.equals(name)) {
                    config.put("quarkus.oidc." + name + ".token.forced-jwk-refresh-interval", WINDOW.equals(name) ? "1S" : "0.05S");
                }
            }
            return config;
        }

        @Override
        public List<TestResourceEntry> testResources() {

            return List.of(new TestResourceEntry(KeyServer.class));
        }
    }

    @BeforeEach
    void connect() {

        control = new KeyControl(server);
    }

    private CompletableFuture<HttpResponse<String>> send(final String path, final String header, final String value) {

        return http.sendAsync(HttpRequest.newBuilder(service.resolve(path)).header(header, value).timeout(PATIENCE).build(), HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> bearer(final String tenant, final String token) {

        return send(GUARDED + tenant, "Authorization", "Bearer " + token);
    }

    private int status(final String tenant, final String token) {

        return bearer(tenant, token).join().statusCode();
    }

    /** A token that names a known key and carries the signature of another. */
    private String badlySigned() {

        final String good = control.token(KNOWN);
        final String other = control.token(UNKNOWN);
        return good.substring(0, good.lastIndexOf('.')) + other.substring(other.lastIndexOf('.'));
    }

    private static void assertUnavailable(final HttpResponse<String> answer) {

        assertEquals(UNAVAILABLE, answer.statusCode());
        assertEquals("10", answer.headers().firstValue("Retry-After").orElse("none"));
        assertTrue(answer.headers().firstValue("WWW-Authenticate").isEmpty());
        assertTrue(answer.body().contains("KEYS_UNAVAILABLE"), answer.body());
    }

    @Test
    void whileTheProviderStallsOneRequestReadsAndTheOthersAreAnsweredAtOnce() {

        assertEquals(200, status(STALL, control.token(KNOWN)));
        final int before = control.publish(STALL, KeyServer.STALLED);
        final List<CompletableFuture<HttpResponse<String>>> forged =
            IntStream.range(0, REQUESTS).mapToObj(i -> bearer(STALL, control.token("unknown-" + i % 2))).toList();
        KeyControl.await(() -> forged.stream().filter(CompletableFuture::isDone).count() == REQUESTS - 1, "all answered but the reader");
        assertEquals(before + 1, control.reads(STALL), "one read for all");
        assertEquals(200, status(STALL, control.token(KNOWN)), "a known key does not wait");
        assertEquals(BAD_TOKEN, status(STALL, badlySigned()), "nor does a bad signature");
        assertEquals(REQUESTS - 1, forged.stream().filter(CompletableFuture::isDone).count(), "the reader still waits");
        control.publish(STALL, KNOWN);
        forged.forEach(answer -> assertUnavailable(answer.join()));
        assertEquals(UNAVAILABLE, status(STALL, control.token(UNKNOWN)), "the last read failed");
        assertEquals(before + 1, control.reads(STALL), "none before the interval is over, counted from the end");
    }

    @Test
    void anUnknownKeyIsABadTokenAgainOnceTheProviderCanBeRead() {

        assertEquals(BAD_TOKEN, status(BROKEN, control.token(UNKNOWN)), "the read succeeds: nobody published this key");
        final int before = control.publish(BROKEN, KeyServer.BROKEN);
        KeyControl.await(() -> status(BROKEN, control.token(UNKNOWN)) == UNAVAILABLE && control.reads(BROKEN) > before, "a read that fails");
        assertUnavailable(bearer(BROKEN, control.token(UNKNOWN)).join());
        assertEquals(200, status(BROKEN, control.token(KNOWN)));
        assertEquals(BAD_TOKEN, status(BROKEN, badlySigned()));
        control.publish(BROKEN, KNOWN);
        KeyControl.await(() -> status(BROKEN, control.token(UNKNOWN)) == BAD_TOKEN, "a read that succeeds");
        final HttpResponse<String> refused = bearer(BROKEN, control.token(UNKNOWN)).join();
        assertEquals("Bearer", refused.headers().firstValue("WWW-Authenticate").orElse("none"));
    }

    @Test
    void theDefaultTenantAnswersTheSameWayWhateverTheCookies() {

        assertEquals(200, status(MAIN_REALM, control.token(KNOWN)));
        KeyControl.await(() -> status(MAIN_REALM, control.token(UNKNOWN)) == BAD_TOKEN, "a read that succeeds");
        final HttpRequest foreign = HttpRequest.newBuilder(service.resolve(GUARDED + MAIN_REALM)).header("Cookie", "q_session_nobody=1")
            .header("Authorization", "Bearer " + control.token(UNKNOWN)).timeout(PATIENCE).build();
        assertEquals(BAD_TOKEN, http.sendAsync(foreign, HttpResponse.BodyHandlers.ofString()).join().statusCode());
        final int before = control.publish(MAIN_REALM, KeyServer.BROKEN);
        KeyControl.await(() -> status(MAIN_REALM, control.token(UNKNOWN)) == UNAVAILABLE && control.reads(MAIN_REALM) > before, "a read that fails");
        assertUnavailable(bearer(MAIN_REALM, control.token(UNKNOWN)).join());
        assertEquals(BAD_TOKEN, status(MAIN_REALM, badlySigned()));
    }

    @Test
    void anUnknownKeyJustAfterASlowReadIsABadTokenAndTheNextReadIsNotPutOff() {

        assertEquals(200, status(WINDOW, control.token(KNOWN)));
        final int before = control.publish(WINDOW, KeyServer.LATE);
        final long start = System.nanoTime();
        final CompletableFuture<HttpResponse<String>> slow = bearer(WINDOW, control.token(UNKNOWN));
        KeyControl.await(() -> control.reads(WINDOW) > before && System.nanoTime() - start > WINDOW_NANOS, "a read longer than the interval");
        control.publish(WINDOW, KNOWN);
        assertEquals(BAD_TOKEN, slow.join().statusCode());
        assertEquals(BAD_TOKEN, status(WINDOW, control.token(UNKNOWN)), "Charm answers: the token is bad");
        control.publish(WINDOW, "a,b");
        KeyControl.await(() -> status(WINDOW, control.token("b")) == 200, "a new key after the interval");
    }

    @Test
    void aRouteAnswersAHeadLikeAGet() {

        final HttpRequest head = HttpRequest.newBuilder(service.resolve(GUARDED + STALL)).method("HEAD", HttpRequest.BodyPublishers.noBody())
            .header("Authorization", "Bearer " + control.token(KNOWN)).timeout(PATIENCE).build();
        assertEquals(200, http.sendAsync(head, HttpResponse.BodyHandlers.ofString()).join().statusCode(), "Charm's key set is a route of the same REST layer");
    }

    @ParameterizedTest
    @ValueSource(strings = {KeyServer.BROKEN, KeyServer.HUGE, KeyServer.STALLED})
    void aServiceStartedWithoutItsProviderAnswersUnavailableThenRecovers(final String unusable) {

        final String realm = KeyServer.COLD_REALM + unusable;
        final String discovery = KeyServer.DISCOVERY + realm;
        final int before = control.publish(discovery, unusable);
        final CompletableFuture<HttpResponse<String>> first = bearer(realm, control.token(KNOWN));
        KeyControl.await(() -> control.reads(discovery) > before, "the discovery document read again");
        assertUnavailable(bearer(realm, control.token(KNOWN)).join());
        control.publish(discovery, KNOWN);
        assertUnavailable(first.join());
        KeyControl.await(() -> status(realm, control.token(KNOWN)) == 200, "the tenant is ready");
    }

    @Test
    void aTokenVerifiedByTheApplicationItselfIsAnsweredTheSameWay() {

        assertEquals(200, relayed(control.token(KNOWN)).statusCode());
        control.publish(GuardedResource.RELAY, KeyServer.BROKEN);
        KeyControl.await(() -> relayed(control.token(UNKNOWN)).statusCode() == UNAVAILABLE, "a read that fails");
        assertUnavailable(relayed(control.token(UNKNOWN)));
        assertEquals(BAD_TOKEN, relayed(badlySigned()).statusCode());
        assertFalse(relayed(badlySigned()).body().contains("KEYS_UNAVAILABLE"));
    }

    private HttpResponse<String> relayed(final String token) {

        return send("relayed", GuardedResource.PERSON, token).join();
    }
}
