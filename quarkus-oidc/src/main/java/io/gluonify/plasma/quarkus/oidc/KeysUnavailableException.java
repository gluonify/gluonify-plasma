package io.gluonify.plasma.quarkus.oidc;

/**
 * A token that names a key the service cannot establish, because the identity provider cannot be read: nothing says that the token is bad, the caller should try
 * again. Answered 503 with {@code Retry-After} by this module. Without a stack trace: a refused request must stay cheap.
 *
 * @author David CABILLIC
 */
public class KeysUnavailableException extends RuntimeException {

    /** Seconds after which the caller may try again: the default time between two reads of the keys. */
    public static final int RETRY_AFTER_SECONDS = 10;

    /** Status of the answer. */
    static final int STATUS = 503;

    /** Body of the answer, in the shape of the platform's errors. */
    static final String BODY = "{\"code\":\"KEYS_UNAVAILABLE\",\"message\":\"the identity provider's keys cannot be read, try again\"}";

    private static final long serialVersionUID = 1L;

    private static final String MESSAGE = "the signing keys of the identity provider cannot be read";

    /** The provider is being read by another request, or was a moment ago. */
    KeysUnavailableException() {

        this(null);
    }

    /**
     * The provider could not be read.
     *
     * @param cause The refusal of Quarkus
     */
    KeysUnavailableException(final Throwable cause) {

        super(MESSAGE, cause, false, false);
    }
}
