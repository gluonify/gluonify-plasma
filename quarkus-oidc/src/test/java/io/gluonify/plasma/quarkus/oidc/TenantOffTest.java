package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.arc.Arc;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A tenant disabled at run time: the application starts, nothing is read and no timer runs.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(TenantOffTest.Off.class)
class TenantOffTest {

    /**
     * {@code quarkus.oidc.tenant-enabled=false}.
     *
     * @author David CABILLIC
     */
    public static class Off implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {

            return Map.of("quarkus.oidc.tenant-enabled", "false", "quarkus.oidc.auth-server-url", "http://127.0.0.1:1/realms/none");
        }
    }

    @Test
    void theApplicationStartsWithoutATimer() {

        assertTrue(Arc.container().instance(KeyRefresh.class).isAvailable());
        // The timers of the applications started before this one are stopped as well.
        assertEquals(0, KeyControl.timers());
    }
}
