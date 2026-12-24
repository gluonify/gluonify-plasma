package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.oidc.OIDCException;

/**
 * An answer of the provider that cannot be used. Its message is written here, never by a parser that could quote the answer: it goes to the log.
 *
 * @author David CABILLIC
 */
class KeyReadException extends OIDCException {

    private static final long serialVersionUID = 1L;

    /**
     * An unusable answer.
     *
     * @param message Why, without anything of the answer
     */
    KeyReadException(final String message) {

        super(message);
    }

    /**
     * An unusable answer.
     *
     * @param message Why, without anything of the answer
     * @param cause   The failure, kept out of the log
     */
    KeyReadException(final String message, final Throwable cause) {

        super(message, cause);
    }
}
