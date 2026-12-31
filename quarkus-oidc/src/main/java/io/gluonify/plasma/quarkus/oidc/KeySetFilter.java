package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.arc.Unremovable;
import io.quarkus.oidc.common.OidcEndpoint;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.vertx.core.buffer.Buffer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.lang.JoseException;

/**
 * Every read of a key set, whoever caused it (start, unknown {@code kid}, periodic read), refused when its answer holds no usable key. A refused answer is a failed
 * read for Quarkus, which then keeps the keys it knows; without this, an empty set replaced them. So is every answer for a tenant whose tokens could then name any
 * issuer. Registered for reflection because Quarkus reads the annotation
 * {@link OidcEndpoint} at run time: without it the filter would apply to every endpoint of the provider.
 *
 * @author David CABILLIC
 */
@ApplicationScoped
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

    /** A key that names another algorithm is for encryption, whether it states its use or not. */
    private static final Set<String> SIGNATURE_ALGORITHMS =
        Set.of("RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384", "ES512", "EdDSA", "Ed25519", "Ed448");

    private final KeyReads reads;

    /**
     * The filter of the application.
     *
     * @param reads   Where the reads are counted
     * @param gate    Admits the readers
     * @param reader  Reads the key set
     * @param timeout Longest time a read may take, body included
     */
    @Inject
    public KeySetFilter(final KeyReads reads, final ReadGate gate, final ProviderReader reader,
        @ConfigProperty(name = READ_TIMEOUT, defaultValue = READ_TIMEOUT_DEFAULT) final Duration timeout) {

        super("key set", gate, reader, timeout);
        this.reads = reads;
    }

    @Override
    RuntimeException refusal(final String tenant) {

        return reads.available(tenant) ? new KeyReadException("the keys were read a moment ago") : new KeysUnavailableException();
    }

    @Override
    void asked(final String tenant) {

        reads.asked(tenant);
    }

    @Override
    void check(final String tenant, final Buffer body) {

        if (OidcTenants.anyIssuer(config, tenant)) {
            throw new KeyReadException("the OIDC tenant " + tenant + " reads no discovery document, and token.issuer is not set");
        }
        final String set = body.toString();
        if (!usable(set)) {
            throw new KeyReadException("the provider's key set holds no usable key");
        }
        reads.answered(tenant, keys(set).stream().map(JsonWebKey::getKey).collect(Collectors.toUnmodifiableSet()));
    }

    @Override
    void accepted(final String tenant) {

        reads.usable(tenant);
    }

    /**
     * Whether Quarkus would find at least one key in an answer.
     *
     * @param body The answer
     * @return True when it is a key set with a signature key of a known type
     */
    static boolean usable(final String body) {

        return keys(body).stream().anyMatch(KeySetFilter::usable);
    }

    private static List<JsonWebKey> keys(final String body) {

        try {
            return new JsonWebKeySet(body).getJsonWebKeys();
        }
        catch (final JoseException e) {
            throw new KeyReadException("the provider's answer is not a key set", e);
        }
    }

    private static boolean usable(final JsonWebKey key) {

        final boolean signature = key.getAlgorithm() == null || SIGNATURE_ALGORITHMS.contains(key.getAlgorithm());
        return KEY_TYPES.contains(key.getKeyType()) && signature && (key.getUse() == null || SIGNATURE.equals(key.getUse()));
    }
}
