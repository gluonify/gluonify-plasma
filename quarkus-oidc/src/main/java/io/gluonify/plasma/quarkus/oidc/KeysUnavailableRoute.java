package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.oidc.OIDCException;
import io.quarkus.security.AuthenticationFailedException;
import io.vertx.core.http.HttpHeaders;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;

/**
 * The answer of a request whose bearer token could not be judged, because the provider's keys cannot be read: 503 with {@code Retry-After} instead of the 401 of
 * Quarkus, which a client takes for a bad token. Quarkus authenticates before the REST layer, so an exception mapper does not see this failure.
 *
 * @author David CABILLIC
 */
@ApplicationScoped
public class KeysUnavailableRoute {

    /** Name of the tenant in a request, absent for the default one. */
    private static final String TENANT_ID = "tenant-id";

    /** Header Quarkus has already set for its 401. */
    private static final String CHALLENGE = "WWW-Authenticate";

    /** Before the failure handlers of the application and of Quarkus. */
    private static final int FIRST = -1000;

    private final SigningKeys keys;

    private final Config config;

    /**
     * The route of the application.
     *
     * @param keys   Tells a bad token from keys that cannot be read
     * @param config Names the tenants
     */
    @Inject
    public KeysUnavailableRoute(final SigningKeys keys, final Config config) {

        this.keys = keys;
        this.config = config;
    }

    void add(@Observes final Router router) {

        router.route().order(FIRST).failureHandler(this::failed);
    }

    private void failed(final RoutingContext request) {

        final Throwable failure = request.failure();
        final boolean authentication =
            failure instanceof AuthenticationFailedException || failure instanceof OIDCException || failure instanceof KeysUnavailableException;
        if (authentication && !request.response().headWritten()
            && keys.unavailable(tenant(request), failure)) {
            request.response().headers().remove(CHALLENGE).set(HttpHeaders.CONTENT_TYPE, "application/json")
                .set(HttpHeaders.RETRY_AFTER, String.valueOf(KeysUnavailableException.RETRY_AFTER_SECONDS));
            request.response().setStatusCode(KeysUnavailableException.STATUS).end(KeysUnavailableException.BODY);
        }
        else {
            request.next();
        }
    }

    /** The tenant that judged the request. Quarkus takes a name from a session cookie as well, known or not: an unknown one is judged by the default tenant. */
    private String tenant(final RoutingContext request) {

        final String name = request.get(TENANT_ID);
        return name != null && OidcTenants.of(config.getPropertyNames()).containsKey(name) ? name : OidcTenants.DEFAULT;
    }
}
