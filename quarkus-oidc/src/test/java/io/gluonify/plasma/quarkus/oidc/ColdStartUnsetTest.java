package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import java.net.URI;
import org.junit.jupiter.api.Test;

/**
 * A service that sets nothing: no answer before authentication.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(ColdStart.Unset.class)
class ColdStartUnsetTest {

    /** Not a token: nobody looks at it. */
    private static final String BEARER = "Bearer anything";

    @TestHTTPResource("/")
    URI service;

    @Test
    void aBearerTokenGoesToAuthenticationAsBefore() {

        assertEquals(200, new ColdStart(service).status(ColdStart.OPEN, BEARER));
    }
}
