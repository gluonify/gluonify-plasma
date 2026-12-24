package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.arc.Unremovable;
import io.quarkus.oidc.common.OidcEndpoint;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.lang.JoseException;

/**
 * Every read of a key set, whoever caused it (start, unknown {@code kid}, periodic read), refused when its answer holds no usable key. A refused answer is a failed
 * read for Quarkus, which then keeps the keys it knows; without this, an empty set replaced them. Registered for reflection because Quarkus reads the annotation
 * {@link OidcEndpoint} at run time: without it the filter would apply to every endpoint of the provider.
 *
 * @author David CABILLIC
 */
@Singleton
@Unremovable
@RegisterForReflection
@OidcEndpoint(OidcEndpoint.Type.JWKS)
public class KeySetFilter extends ProviderReadFilter {

    /** Property of the longest time a read may take. */
    static final String READ_TIMEOUT = "gluonify.oidc.key-read-timeout";

    /** Default of {@link #READ_TIMEOUT}. */
    static final String READ_TIMEOUT_DEFAULT = "10S";

    private static final String SIGNATURE = "sig";

    /** The key types Quarkus loads. */
    private static final Set<String> KEY_TYPES = Set.of("RSA", "EC", "OKP");

    private final KeyReads reads;

    /**
     * The filter of the application.
     *
     * @param reads   Where the reads are counted
     * @param gate    Admits the readers
     * @param vertx   Gives the timer of the body
     * @param timeout Longest time a read may take, body included
     */
    @Inject
    public KeySetFilter(final KeyReads reads, final ReadGate gate, final Vertx vertx,
        @ConfigProperty(name = READ_TIMEOUT, defaultValue = READ_TIMEOUT_DEFAULT) final Duration timeout) {

        super("key set", gate, vertx, timeout);
        this.reads = reads;
    }

    @Override
    void asked(final String tenant) {

        reads.asked(tenant);
    }

    @Override
    void answered(final String tenant, final Buffer body) {

        if (body == null || !usable(body.toString())) {
            throw new KeyReadException("the provider's key set holds no usable key");
        }
        reads.usable(tenant);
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
            throw new KeyReadException("the provider's answer is not a key set", e);
        }
    }

    private static boolean usable(final JsonWebKey key) {

        return KEY_TYPES.contains(key.getKeyType()) && (key.getUse() == null || SIGNATURE.equals(key.getUse()));
    }
}
