package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.oidc.OIDCException;
import io.quarkus.security.AuthenticationFailedException;
import io.vertx.core.VertxException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeoutException;
import org.jose4j.jwt.consumer.InvalidJwtException;
import org.jose4j.lang.UnresolvableKeyException;

/**
 * Tells a bad token from one whose key cannot be established because the provider cannot be read. For an application that verifies a token itself, through a
 * {@link io.quarkus.oidc.TenantIdentityProvider}: {@code provider.authenticate(token).onFailure().transform(e -> keys.refusal("portal", e))}. The bearer token of a
 * request needs nothing.
 *
 * @author David CABILLIC
 */
@ApplicationScoped
public class SigningKeys {

    /**
     * The failures that come from the provider. The last one is what Quarkus leaves of a key it did not find and was not allowed to read again: it asks the provider
     * about the token, and the provider announces no address for that.
     */
    private static final List<Class<? extends Exception>> UNREAD =
        List.of(OIDCException.class, VertxException.class, IOException.class, TimeoutException.class, NoSuchElementException.class);

    private final KeyReads reads;

    /**
     * The keys of the application's tenants.
     *
     * @param reads What is known of the reads of each tenant
     */
    @Inject
    public SigningKeys(final KeyReads reads) {

        this.reads = reads;
    }

    /**
     * The exception to give for a token refused by a tenant.
     *
     * @param tenant  The tenant's name, {@code Default} for the one without a name
     * @param failure The failure of its {@code TenantIdentityProvider}
     * @return A {@link KeysUnavailableException} (answered 503) when the token's key cannot be established, else an {@link AuthenticationFailedException} (401)
     */
    public RuntimeException refusal(final String tenant, final Throwable failure) {

        return unavailable(tenant, failure) ? new KeysUnavailableException(failure) : new AuthenticationFailedException("the token is not valid", failure);
    }

    /**
     * Whether a failure says nothing of the token.
     *
     * @param tenant  The tenant's name
     * @param failure The failure of the authentication
     * @return True when the key is unknown, or the tenant not ready, while its provider's keys cannot be read or are being read, and when nothing is wrong with the
     *         token but the age of its key
     */
    boolean unavailable(final String tenant, final Throwable failure) {

        boolean judged = false;
        boolean unread = false;
        for (Throwable t = failure; t != null; t = t.getCause()) {
            final Throwable failed = t;
            if (t instanceof KeysUnavailableException || tooOld(t)) {
                return true;
            }
            if (t instanceof UnresolvableKeyException) {
                return !reads.available(tenant);
            }
            judged = judged || t instanceof InvalidJwtException;
            unread = unread || UNREAD.stream().anyMatch(cause -> cause.isInstance(failed));
        }
        return unread && !judged && !reads.available(tenant);
    }

    private static boolean tooOld(final Throwable failure) {

        return failure instanceof final InvalidJwtException refused && !refused.getErrorDetails().isEmpty()
            && refused.getErrorDetails().stream().allMatch(error -> KeyAge.TOO_OLD.equals(error.getErrorMessage()));
    }
}
