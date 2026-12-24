package io.gluonify.plasma.quarkus.oidc;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/**
 * The answer of a {@link KeysUnavailableException} thrown by a REST resource or one of its filters: 503 with {@code Retry-After}.
 *
 * @author David CABILLIC
 */
@Provider
public class KeysUnavailableMapper implements ExceptionMapper<KeysUnavailableException> {

    @Override
    public Response toResponse(final KeysUnavailableException exception) {

        return Response.status(KeysUnavailableException.STATUS).header(HttpHeaders.RETRY_AFTER, KeysUnavailableException.RETRY_AFTER_SECONDS)
            .type(MediaType.APPLICATION_JSON_TYPE).entity(KeysUnavailableException.BODY).build();
    }
}
