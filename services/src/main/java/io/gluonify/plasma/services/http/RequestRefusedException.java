package io.gluonify.plasma.services.http;

import java.io.IOException;

/**
 * A request that cannot be sent as it is written: a header or an address the HTTP client refuses. The message names the header or the setting, never its value,
 * and there is no cause: the JDK's own exception quotes the value, so a token or a signed address would reach a log or an answer.
 *
 * @author David CABILLIC
 */
public class RequestRefusedException extends IOException {

    private static final long serialVersionUID = 1L;

    RequestRefusedException(final String message) {

        super(message);
    }
}
