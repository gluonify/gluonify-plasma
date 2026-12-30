package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import java.net.URI;
import java.net.http.HttpResponse;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

/**
 * A service that turned the answer before authentication on: 503 for a bearer token until a first tenant is read, and for nothing else.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(ColdStart.On.class)
class ColdStartTest {

    /** Not a token: nobody looks at it. */
    private static final String BEARER = "Bearer anything";

    @TestHTTPResource("/")
    URI service;

    @ConfigProperty(name = KeyServer.BASE)
    String server;

    @Test
    void aBearerTokenIsAnsweredUnavailableBeforeAuthenticationUntilOneTenantIsRead() {

        final ColdStart client = new ColdStart(service);
        final KeyControl control = new KeyControl(server);
        final HttpResponse<String> refused = client.get(ColdStart.OPEN, BEARER);
        assertEquals(503, refused.statusCode());
        assertEquals("10", refused.headers().firstValue("Retry-After").orElse("none"));
        assertTrue(refused.body().contains("KEYS_UNAVAILABLE"), refused.body());
        assertEquals(503, client.status(ColdStart.GUARDED, "bearer anything"), "a scheme has no case");
        assertEquals(200, client.status(ColdStart.OPEN, ""), "no token");
        assertEquals(200, client.status(ColdStart.OPEN, "Basic YTpi"), "another scheme");
        assertEquals(200, client.status(ColdStart.OPEN, "Bearer"), "no token after the scheme");

        control.publish(KeyServer.DISCOVERY + KeyServer.COLD_REALM + ColdStart.PORTAL, "a");
        KeyControl.await(() -> client.status(ColdStart.OPEN, BEARER) == 200, "one tenant read, without any request reaching it");
        control.publish(KeyServer.DISCOVERY + ColdStart.MAIN, "a");
        KeyControl.await(() -> client.status(ColdStart.GUARDED, "Bearer " + control.token("a")) == 200, "the other one read");
    }
}
