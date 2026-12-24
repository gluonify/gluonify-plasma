package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.arc.Unremovable;
import io.quarkus.oidc.OIDCException;
import io.quarkus.oidc.common.OidcEndpoint;
import io.quarkus.oidc.common.OidcRequestContextProperties;
import io.quarkus.oidc.common.OidcRequestFilter;
import io.quarkus.oidc.common.OidcResponseFilter;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.lang.JoseException;

/**
 * Every read of a key set, whoever caused it (start, unknown {@code kid}, periodic read): bounded as a whole, and refused when its answer holds no usable key.
 * A refused answer is a failed read for Quarkus, which then keeps the keys it knows; without this, an empty set replaced them. Registered for reflection because
 * Quarkus reads the annotation {@link OidcEndpoint} at run time: without it the filter would apply to every endpoint of the provider.
 *
 * @author David CABILLIC
 */
@Singleton
@Unremovable
@RegisterForReflection
@OidcEndpoint(OidcEndpoint.Type.JWKS)
public class KeySetFilter implements OidcRequestFilter, OidcResponseFilter {

    /** Property of the longest time a read may take. */
    static final String READ_TIMEOUT = "gluonify.oidc.key-read-timeout";

    /** Default of {@link #READ_TIMEOUT}. */
    static final String READ_TIMEOUT_DEFAULT = "10S";

    /** Name of the tenant among the properties Quarkus gives a filter. */
    private static final String TENANT_ID = "tenant-id";

    private static final int OK = 200;

    private static final int PARTS = 3;

    private static final String SIGNATURE = "sig";

    /** The key types Quarkus loads. */
    private static final Set<String> KEY_TYPES = Set.of("RSA", "EC", "OKP");

    private final KeyReads reads;

    private final Vertx vertx;

    /** The share of the time of each part of a read. */
    private final Duration part;

    /**
     * The filter of the application.
     *
     * @param reads   Where the reads are counted
     * @param vertx   Gives the timer of the body
     * @param timeout Longest time a read may take, body included
     */
    @Inject
    public KeySetFilter(final KeyReads reads, final Vertx vertx,
        @ConfigProperty(name = READ_TIMEOUT, defaultValue = READ_TIMEOUT_DEFAULT) final Duration timeout) {

        this.reads = reads;
        this.vertx = vertx;
        this.part = timeout.dividedBy(PARTS);
    }

    /**
     * Bounds the read: a third of the time to connect, a third for the response's headers (the time-out of Vert.x, which ends there), a third for the body.
     */
    @Override
    public void filter(final OidcRequestContext context) {

        reads.asked(tenant(context.contextProperties()));
        context.request().getDelegate().timeout(Math.max(1, part.toMillis())).as(new BoundedBody(vertx, part));
    }

    /** Refuses an answer without a usable key. */
    @Override
    public void filter(final OidcResponseContext context) {

        if (context.statusCode() != OK) {
            return;
        }
        if (context.responseBody() == null || !usable(context.responseBody().toString())) {
            throw new OIDCException("The provider's key set holds no usable key, the known keys are kept");
        }
        reads.usable(tenant(context.requestProperties()));
    }

    /**
     * Whether Quarkus would find at least one key in an answer.
     *
     * @param body The answer
     * @return True when it is a key set with a signature key of a known type
     */
    static boolean usable(final String body) {

        try {
            return new JsonWebKeySet(body).getJsonWebKeys().stream().anyMatch(KeySetFilter::usable);
        }
        catch (final JoseException e) {
            throw new OIDCException("The provider's answer is not a key set, the known keys are kept", e);
        }
    }

    private static boolean usable(final JsonWebKey key) {

        return KEY_TYPES.contains(key.getKeyType()) && (key.getUse() == null || SIGNATURE.equals(key.getUse()));
    }

    private static String tenant(final OidcRequestContextProperties properties) {

        return properties.getString(TENANT_ID);
    }
}
