package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.quarkus.arc.Arc;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A build without OIDC, as the tests and the development mode of most services: the application starts, nothing is read.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(OidcOffTest.Off.class)
class OidcOffTest {

    /**
     * {@code quarkus.oidc.enabled=false}.
     *
     * @author David CABILLIC
     */
    public static class Off implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {

            return Map.of("quarkus.oidc.enabled", "false");
        }
    }

    @Test
    void theApplicationStartsWithoutATimer() {

        assertFalse(Arc.container().instance(KeyRefresh.class).isAvailable());
        // The timers of the applications started before this one are stopped as well.
        assertEquals(0, KeyControl.timers());
    }
}
