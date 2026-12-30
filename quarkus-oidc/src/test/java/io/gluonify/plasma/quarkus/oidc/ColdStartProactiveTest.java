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
 * The answer before authentication in a service that authenticates every request, as those of the platform do.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(ColdStart.OnProactive.class)
class ColdStartProactiveTest {

    /** Not a token: nobody looks at it. */
    private static final String BEARER = "Bearer anything";

    @TestHTTPResource("/")
    URI service;

    @ConfigProperty(name = KeyServer.BASE)
    String server;

    @Test
    void aBearerTokenIsAnsweredUnavailableAndTheOthersAsUsualUntilATenantIsRead() {

        final ColdStart client = new ColdStart(service);
        final KeyControl control = new KeyControl(server);
        final HttpResponse<String> refused = client.get(ColdStart.OPEN, BEARER);
        assertEquals(503, refused.statusCode());
        assertTrue(refused.body().contains("KEYS_UNAVAILABLE"), refused.body());
        assertEquals(200, client.status(ColdStart.OPEN, ""), "no token");
        control.publish(KeyServer.DISCOVERY + ColdStart.MAIN, "a");
        KeyControl.await(() -> client.status(ColdStart.GUARDED, "Bearer " + control.token("a")) == 200, "the default tenant read");
        assertEquals(401, client.status(ColdStart.GUARDED, "Bearer " + control.token("a", -60)), "judged again");
    }
}
