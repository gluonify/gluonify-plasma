package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

/**
 * A service whose only tenant is the default one under another name, and that answers before authentication until its keys are read.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(RenamedTenantTest.Renamed.class)
class RenamedTenantTest {

    @ConfigProperty(name = KeyServer.BASE)
    String server;

    @TestHTTPResource("/")
    URI service;

    /**
     * The default tenant renamed, its provider readable from the start.
     *
     * @author David CABILLIC
     */
    public static class Renamed implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {

            return Map.of("quarkus.oidc.tenant-id", "renamed", "quarkus.oidc.auth-server-url", "${gluonify.test.key-server}/realms/main",
                "quarkus.oidc.token.issuer", "any", KeysUnavailableRoute.BEFORE_AUTHENTICATION, "true", "quarkus.http.auth.permission.guarded.paths", "/guarded/*",
                "quarkus.http.auth.permission.guarded.policy", "authenticated");
        }

        @Override
        public List<TestResourceEntry> testResources() {

            return List.of(new TestResourceEntry(KeyServer.class));
        }
    }

    @Test
    void theAnswerBeforeAuthenticationEndsOnceTheKeysAreRead() {

        final KeyControl control = new KeyControl(server);
        assertEquals(200, new ColdStart(service).status(ColdStart.GUARDED, "Bearer " + control.token("a")));
    }
}
