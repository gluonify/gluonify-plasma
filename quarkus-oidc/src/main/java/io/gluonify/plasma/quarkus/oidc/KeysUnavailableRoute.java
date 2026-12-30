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
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The answer of a request whose bearer token could not be judged, because the provider's keys cannot be read: 503 with {@code Retry-After} instead of the 401 of
 * Quarkus, which a client takes for a bad token. Quarkus authenticates before the REST layer, so an exception mapper does not see this failure. A service that sets
 * {@value #BEFORE_AUTHENTICATION} answers so before authentication, for as long as it has never read a key.
 *
 * @author David CABILLIC
 */
@ApplicationScoped
public class KeysUnavailableRoute {

    /** Property that has a bearer token refused before authentication while no tenant has ever been read. */
    static final String BEFORE_AUTHENTICATION = "gluonify.oidc.unavailable-before-authentication";

    /** Name of the tenant in a request, absent for the default one. */
    private static final String TENANT_ID = "tenant-id";

    /** Header Quarkus has already set for its 401. */
    private static final String CHALLENGE = "WWW-Authenticate";

    /** Before the failure handlers of the application and of Quarkus. */
    private static final int FIRST = -1000;

    /** After the cross-origin filter of Quarkus (-300), so that a browser may read the answer, and before its authentication (-200). */
    private static final int BEFORE = -250;

    /** Start of the header of a bearer token, whose scheme has no case. */
    private static final String BEARER = "Bearer ";

    private final SigningKeys keys;

    private final KeyReads reads;

    private final Config config;

    private final boolean beforeAuthentication;

    /**
     * The route of the application.
     *
     * @param keys                 Tells a bad token from keys that cannot be read
     * @param reads                Tells whether a key was ever read
     * @param config               Names the tenants
     * @param beforeAuthentication Whether a bearer token is refused before authentication until then
     */
    @Inject
    public KeysUnavailableRoute(final SigningKeys keys, final KeyReads reads, final Config config,
        @ConfigProperty(name = BEFORE_AUTHENTICATION, defaultValue = "false") final boolean beforeAuthentication) {

        this.keys = keys;
        this.reads = reads;
        this.config = config;
        this.beforeAuthentication = beforeAuthentication;
    }

    void add(@Observes final Router router) {

        router.route().order(FIRST).failureHandler(this::failed);
        if (beforeAuthentication) {
            router.route().order(BEFORE).handler(this::arrived);
        }
    }

    /** Quarkus would make a client of the provider and log stack traces for each of these requests, only to fail. */
    private void arrived(final RoutingContext request) {

        final String authorization = request.request().getHeader(HttpHeaders.AUTHORIZATION);
        if (authorization != null && authorization.regionMatches(true, 0, BEARER, 0, BEARER.length()) && reads.cold()) {
            answer(request);
        }
        else {
            request.next();
        }
    }

    private void failed(final RoutingContext request) {

        final Throwable failure = request.failure();
        final boolean authentication =
            failure instanceof AuthenticationFailedException || failure instanceof OIDCException || failure instanceof KeysUnavailableException;
        if (authentication && !request.response().headWritten()
            && keys.unavailable(tenant(request), failure)) {
            answer(request);
        }
        else {
            request.next();
        }
    }

    private static void answer(final RoutingContext request) {

        request.response().headers().remove(CHALLENGE).set(HttpHeaders.CONTENT_TYPE, "application/json")
            .set(HttpHeaders.RETRY_AFTER, String.valueOf(KeysUnavailableException.RETRY_AFTER_SECONDS));
        request.response().setStatusCode(KeysUnavailableException.STATUS).end(KeysUnavailableException.BODY);
    }

    /** The tenant that judged the request. Quarkus takes a name from a session cookie as well, known or not: an unknown one is judged by the default tenant. */
    private String tenant(final RoutingContext request) {

        final String name = request.get(TENANT_ID);
        return name != null && OidcTenants.of(config.getPropertyNames()).containsKey(name) ? name : OidcTenants.DEFAULT;
    }
}
