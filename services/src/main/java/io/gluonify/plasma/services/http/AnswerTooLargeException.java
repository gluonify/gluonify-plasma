package io.gluonify.plasma.services.http;

import java.io.IOException;

/**
 * An answer longer than the size its caller allows. Nothing of it is returned: a cut answer never passes for a complete one.
 *
 * @author David CABILLIC
 */
public final class AnswerTooLargeException extends IOException {

    private static final long serialVersionUID = 1L;

    /** The HTTP status of the answer. */
    private final int status;

    AnswerTooLargeException(final int status, final long maxBytes) {

        super("response larger than " + maxBytes + " bytes");
        this.status = status;
    }

    /**
     * The status of the answer that was too large: an error page tells more by its status than by its size.
     *
     * @return the HTTP status
     */
    public int status() {

        return status;
    }
}
