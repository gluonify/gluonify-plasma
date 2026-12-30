package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A service that starts while its provider cannot be read, and its client. Authentication is not proactive: a request of the open route is answered 200 when nothing
 * answers it before authentication.
 *
 * @author David CABILLIC
 */
final class ColdStart {

    /** Realm of the default tenant. */
    static final String MAIN = KeyServer.COLD_REALM + "main";

    /** Tenant and realm of the platform's second tenant. */
    static final String PORTAL = "portal";

    /** A route for everyone. */
    static final String OPEN = "open";

    /** A route behind a token. */
    static final String GUARDED = "guarded/main";

    private static final Duration PATIENCE = Duration.ofSeconds(20);

    private final HttpClient http = HttpClient.newHttpClient();

    private final URI service;

    ColdStart(final URI service) {

        this.service = service;
    }

    /** The answer to a request with this {@code Authorization} header, none when empty. */
    HttpResponse<String> get(final String path, final String authorization) {

        final HttpRequest.Builder request = HttpRequest.newBuilder(service.resolve(path)).timeout(PATIENCE);
        if (!authorization.isEmpty()) {
            request.header("Authorization", authorization);
        }
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
        catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** The status of such an answer. */
    int status(final String path, final String authorization) {

        return get(path, authorization).statusCode();
    }

    /**
     * Two tenants, neither readable at the start; the property is not set.
     *
     * @author David CABILLIC
     */
    public static class Unset implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {

            final Map<String, String> config = new HashMap<>(Map.of("gluonify.oidc.key-refresh-interval", "0.2S", "quarkus.http.auth.proactive", "false",
                "quarkus.http.auth.permission.guarded.paths", "/guarded/*", "quarkus.http.auth.permission.guarded.policy", "authenticated"));
            tenant(config, "", MAIN);
            tenant(config, "." + PORTAL, KeyServer.COLD_REALM + PORTAL);
            return config;
        }

        /** Adds a tenant, read again as often as possible. */
        static void tenant(final Map<String, String> config, final String name, final String realm) {

            config.put("quarkus.oidc" + name + ".auth-server-url", "${gluonify.test.key-server}/realms/" + realm);
            config.put("quarkus.oidc" + name + ".token.issuer", "any");
            config.put("quarkus.oidc" + name + ".token.forced-jwk-refresh-interval", "0.05S");
        }

        @Override
        public List<TestResourceEntry> testResources() {

            return List.of(new TestResourceEntry(KeyServer.class));
        }
    }

    /**
     * The same service with the property.
     *
     * @author David CABILLIC
     */
    public static class On extends Unset {

        @Override
        public Map<String, String> getConfigOverrides() {

            final Map<String, String> config = super.getConfigOverrides();
            config.put(KeysUnavailableRoute.BEFORE_AUTHENTICATION, "true");
            return config;
        }
    }

    /**
     * The same with the authentication of the platform's services, which Quarkus does for every request.
     *
     * @author David CABILLIC
     */
    public static class OnProactive extends On {

        @Override
        public Map<String, String> getConfigOverrides() {

            final Map<String, String> config = super.getConfigOverrides();
            config.put("quarkus.http.auth.proactive", "true");
            return config;
        }
    }

    /**
     * The same with a third tenant that nothing reads but a request.
     *
     * @author David CABILLIC
     */
    public static class OnWithALazyTenant extends On {

        @Override
        public Map<String, String> getConfigOverrides() {

            final Map<String, String> config = super.getConfigOverrides();
            tenant(config, ".lazy", KeyServer.COLD_REALM + "lazy");
            return config;
        }
    }
}
