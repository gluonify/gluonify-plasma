package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.arc.Unremovable;
import io.quarkus.oidc.common.OidcEndpoint;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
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
@Singleton
@Unremovable
@RegisterForReflection
@OidcEndpoint(OidcEndpoint.Type.DISCOVERY)
public class DiscoveryFilter extends ProviderReadFilter {

    /**
     * The filter of the application.
     *
     * @param gate    Admits the readers
     * @param vertx   Gives the timer of the body
     * @param timeout Longest time a read may take, body included
     */
    @Inject
    public DiscoveryFilter(final ReadGate gate, final Vertx vertx,
        @ConfigProperty(name = KeySetFilter.READ_TIMEOUT, defaultValue = KeySetFilter.READ_TIMEOUT_DEFAULT) final Duration timeout) {

        super("discovery document", gate, vertx, timeout);
    }

    @Override
    void asked(final String tenant) {

        // Only the reads of the keys are counted: a tenant without its discovery document has none.
    }

    @Override
    void answered(final String tenant, final Buffer body) {

        // Quarkus refuses a document it cannot use.
    }
}
