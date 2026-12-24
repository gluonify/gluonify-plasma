package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.arc.Unremovable;
import io.quarkus.oidc.common.OidcEndpoint;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Every read of the discovery document. Quarkus reads it for each request of a tenant that is not ready, the service having started while its provider could not
 * be read. Registered for reflection for the reason given in {@link KeySetFilter}.
 *
 * @author David CABILLIC
 */
@Singleton // Not proxyable: the parent class has no constructor without arguments, so ArC refuses a normal scope at the build.
@Unremovable
@RegisterForReflection
@OidcEndpoint(OidcEndpoint.Type.DISCOVERY)
public class DiscoveryFilter extends ProviderReadFilter {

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
    void check(final Buffer body) {

        try {
            new JsonObject(body);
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
