package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.arc.properties.IfBuildProperty;
import io.quarkus.oidc.AccessTokenCredential;
import io.quarkus.oidc.Tenant;
import io.quarkus.oidc.TenantIdentityProvider;
import io.smallrye.mutiny.Uni;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;

/**
 * What a service offers: routes behind a bearer token, one tenant each, and one that verifies a second token itself.
 *
 * @author David CABILLIC
 */
@Path("/")
@IfBuildProperty(name = "quarkus.oidc.enabled", stringValue = "true", enableIfMissing = true)
public class GuardedResource {

    /** Tenant that verifies the second token. */
    static final String RELAY = "relay";

    /** Header of the second token. */
    static final String PERSON = "X-Person";

    @Inject
    @Tenant(RELAY)
    TenantIdentityProvider persons;

    @Inject
    SigningKeys keys;

    /**
     * A route behind a bearer token.
     *
     * @param tenant The tenant
     * @return Its name
     */
    @GET
    @Path("guarded/{tenant}")
    public String guarded(@PathParam("tenant") final String tenant) {

        return tenant;
    }

    /**
     * A route for everyone, whose requests are authenticated all the same when they carry a token.
     *
     * @return Nothing of interest
     */
    @GET
    @Path("open")
    public String open() {

        return "open";
    }

    /**
     * A route that verifies the token of a person.
     *
     * @param token The token
     * @return Nothing of interest
     */
    @GET
    @Path("relayed")
    public Uni<String> relayed(@HeaderParam(PERSON) final String token) {

        return persons.authenticate(new AccessTokenCredential(token)).onFailure().transform(e -> keys.refusal(RELAY, e)).map(identity -> RELAY);
    }
}
