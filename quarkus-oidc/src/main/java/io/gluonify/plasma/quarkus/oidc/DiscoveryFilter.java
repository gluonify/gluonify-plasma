package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.arc.Unremovable;
import io.quarkus.oidc.common.OidcEndpoint;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonObject;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Every read of the discovery document. Quarkus reads it for each request of a tenant that is not ready, the service having started while its provider could not
 * be read. A document that does not say who its issuer is counts as unreadable when the tenant's configuration does not either: Quarkus would then accept the
 * tokens of any issuer. Registered for reflection for the reason given in {@link KeySetFilter}.
 *
 * @author David CABILLIC
 */
@ApplicationScoped
@Unremovable
@RegisterForReflection
@OidcEndpoint(OidcEndpoint.Type.DISCOVERY)
public class DiscoveryFilter extends ProviderReadFilter {

    private static final String ISSUER = "issuer";

    /** Not a parameter of the constructor, which is public. */
    @Inject
    Config config;

    /**
     * The filter of the application.
     *
     * @param gate    Admits the readers
     * @param reader  Reads the document
     * @param timeout Longest time a read may take, body included
     */
    @Inject
    public DiscoveryFilter(final ReadGate gate, final ProviderReader reader,
        @ConfigProperty(name = KeySetFilter.READ_TIMEOUT, defaultValue = KeySetFilter.READ_TIMEOUT_DEFAULT) final Duration timeout) {

        super("discovery document", gate, reader, timeout);
    }

    @Override
    RuntimeException refusal(final String tenant) {

        return new KeysUnavailableException();
    }

    @Override
    void asked(final String tenant) {

        // Only the reads of the keys are counted: a tenant without its discovery document has none.
    }

    @Override
    void check(final String tenant, final Buffer body) {

        final Object issuer = document(body).getValue(ISSUER);
        final boolean named = issuer instanceof final String name && !name.isBlank();
        if (!named && OidcTenants.announced(config, tenant)) {
            throw new KeyReadException("the discovery document of the OIDC tenant " + tenant + " does not name its issuer, and token.issuer is not set");
        }
    }

    private static JsonObject document(final Buffer body) {

        try {
            return new JsonObject(body);
        }
        catch (final DecodeException e) {
            throw new KeyReadException("the provider's discovery document is not a JSON object", e);
        }
    }

    @Override
    void accepted(final String tenant) {

        // See above.
    }
}
