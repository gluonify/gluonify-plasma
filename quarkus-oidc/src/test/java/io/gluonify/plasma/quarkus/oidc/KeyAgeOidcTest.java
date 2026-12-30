package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

/**
 * The known keys while the provider cannot be read: trusted for one hour, then no longer, until the next good read. The hour passes on the test's clock.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(KeyAgeOidcTest.OnTheTestsClock.class)
class KeyAgeOidcTest {

    private static final String MAIN = "main";

    /** Tenant that only a request has read: nothing injects it. */
    private static final String LAZY = "lazy";

    private static final String KNOWN = "a";

    private static final String LAZY_KEY = "z";

    private static final String GUARDED = "guarded/";

    private static final String AUTHORIZATION = "Authorization";

    private static final String BEARER = "Bearer ";

    private static final int UNAVAILABLE = 503;

    private final HttpClient http = HttpClient.newHttpClient();

    @ConfigProperty(name = KeyServer.BASE)
    String server;

    @TestHTTPResource("/")
    URI service;

    /**
     * The keys are read again as soon as the test's clock moves.
     *
     * @author David CABILLIC
     */
    public static class OnTheTestsClock implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {

            final Map<String, String> config = new HashMap<>(Map.of("gluonify.oidc.key-refresh-interval", "0.2S",
                "quarkus.http.auth.permission.guarded.paths", "/guarded/*", "quarkus.http.auth.permission.guarded.policy", "authenticated",
                "quarkus.oidc.lazy.tenant-paths", "/guarded/lazy"));
            ColdStart.Unset.tenant(config, "", MAIN);
            ColdStart.Unset.tenant(config, "." + LAZY, LAZY);
            ColdStart.Unset.tenant(config, "." + GuardedResource.RELAY, GuardedResource.RELAY);
            return config;
        }

        @Override
        public Set<Class<?>> getEnabledAlternatives() {

            return Set.of(ClockedReads.class);
        }

        @Override
        public List<TestResourceEntry> testResources() {

            return List.of(new TestResourceEntry(KeyServer.class));
        }
    }

    private HttpResponse<String> get(final String path, final String header, final String value) {

        return http.sendAsync(HttpRequest.newBuilder(service.resolve(path)).header(header, value).timeout(Duration.ofSeconds(20)).build(),
            HttpResponse.BodyHandlers.ofString()).join();
    }

    private int status(final String tenant, final String token) {

        return get(GUARDED + tenant, AUTHORIZATION, BEARER + token).statusCode();
    }

    private int relayed(final String token) {

        return get("relayed", GuardedResource.PERSON, token).statusCode();
    }

    /** Lets time pass, then waits for reads that fail. */
    private static void passWithoutAProvider(final KeyControl control, final Duration time) {

        final int before = control.reads(MAIN);
        ClockedReads.pass(time);
        KeyControl.await(() -> control.reads(MAIN) >= before + 2, "reads that fail");
    }

    @Test
    void aKnownKeyIsTrustedOneHourWithoutItsProviderThenUntilItCanBeReadAgain() {

        final KeyControl control = new KeyControl(server);
        control.publish(LAZY, LAZY_KEY);
        KeyControl.await(() -> status(LAZY, control.token(LAZY_KEY)) == 200, "the key of the third tenant, read for a request");
        final String good = control.token(KNOWN);
        final String other = control.token("never-published");
        final String badlySigned = good.substring(0, good.lastIndexOf('.')) + other.substring(other.lastIndexOf('.'));
        assertEquals(200, status(MAIN, good));
        assertEquals(200, relayed(good));

        List.of(MAIN, GuardedResource.RELAY).forEach(realm -> control.publish(realm, KeyServer.BROKEN));
        passWithoutAProvider(control, KeyReads.LONGEST.minusSeconds(1));
        assertEquals(200, status(MAIN, good), "less than one hour");
        assertEquals(200, relayed(good));

        passWithoutAProvider(control, Duration.ofSeconds(1));
        final HttpResponse<String> refused = get(GUARDED + MAIN, AUTHORIZATION, BEARER + good);
        assertEquals(UNAVAILABLE, refused.statusCode());
        assertEquals("10", refused.headers().firstValue("Retry-After").orElse("none"));
        assertTrue(refused.body().contains("KEYS_UNAVAILABLE"), refused.body());
        assertEquals(UNAVAILABLE, relayed(good), "a token the application verifies itself");
        assertEquals(401, status(MAIN, badlySigned), "a bad token stays bad");
        assertEquals(401, status(MAIN, control.token(KNOWN, -60)), "an expired one too");
        assertEquals(200, status(LAZY, control.token(LAZY_KEY)), "nobody has tried to read this one");

        control.publish(MAIN, "b");
        KeyControl.await(() -> status(MAIN, good) == 401, "withdrawn meanwhile: after a good read without this key the token is a bad one");
        List.of(MAIN, GuardedResource.RELAY).forEach(realm -> control.publish(realm, KNOWN));
        KeyControl.await(() -> status(MAIN, good) == 200 && relayed(good) == 200, "trusted again after a good read");
    }
}
