package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.oidc.OIDCException;
import io.quarkus.security.AuthenticationFailedException;
import java.net.ConnectException;
import java.util.List;
import org.jose4j.jwt.consumer.ErrorCodeValidator;
import org.jose4j.jwt.consumer.ErrorCodes;
import org.jose4j.jwt.consumer.InvalidJwtException;
import org.jose4j.lang.UnresolvableKeyException;
import org.junit.jupiter.api.Test;

/**
 * A bad token, or keys that cannot be read: the failures are those Quarkus gives.
 *
 * @author David CABILLIC
 */
class SigningKeysTest {

    private static final String TENANT = "portal";

    private static final ErrorCodeValidator.Error ERROR = new ErrorCodeValidator.Error(ErrorCodes.MISCELLANEOUS, "refused");

    private final KeyReads reads = new KeyReads();

    private final SigningKeys keys = new SigningKeys(reads);

    private static AuthenticationFailedException wrapped(final Throwable cause) {

        return new AuthenticationFailedException(cause);
    }

    private static Throwable unknownKey() {

        return wrapped(new InvalidJwtException("unprocessable", ERROR, new UnresolvableKeyException("no such key"), null));
    }

    @Test
    void anUnknownKeyIsABadTokenOnlyWhenTheLastReadSucceeded() {

        assertTrue(keys.unavailable(TENANT, unknownKey()), "never read");
        reads.asked(TENANT);
        reads.usable(TENANT);
        assertFalse(keys.unavailable(TENANT, unknownKey()));
        reads.asked(TENANT);
        assertTrue(keys.unavailable(TENANT, unknownKey()), "being read, or failed");
        assertTrue(keys.unavailable(TENANT, wrapped(new ConnectException())));
        assertTrue(keys.unavailable(TENANT, new OIDCException("not ready")));
        assertTrue(keys.unavailable(TENANT, new KeysUnavailableException()));
    }

    @Test
    void aTokenJudgedBadStaysBadWhileTheKeysCannotBeRead() {

        reads.asked(TENANT);
        assertFalse(keys.unavailable(TENANT, wrapped(new InvalidJwtException("signature", List.of(), null))));
        assertFalse(keys.unavailable(TENANT, wrapped(new InvalidJwtException("signature", ERROR, new IllegalStateException(), null))));
        assertFalse(keys.unavailable(TENANT, new AuthenticationFailedException("no such scheme")));
    }

    @Test
    void theRefusalSaysWhich() {

        final Throwable failure = unknownKey();
        assertSame(failure, assertInstanceOf(KeysUnavailableException.class, keys.refusal(TENANT, failure)).getCause());
        reads.usable(TENANT);
        assertEquals(AuthenticationFailedException.class, keys.refusal(TENANT, failure).getClass());
    }
}
