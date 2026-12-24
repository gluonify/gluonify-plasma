package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.arc.Arc;
import io.quarkus.oidc.Tenant;
import io.quarkus.oidc.TenantIdentityProvider;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The periodic read in a real Quarkus application: a withdrawn key is refused although no token names an unknown key, an unusable answer erases nothing,
 * and every tenant is read. Every wait is on the number of reads the provider has served, never on a duration.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(KeyRefreshOidcTest.ShortIntervals.class)
class KeyRefreshOidcTest {

    private static final String REALM = "main";

    private static final String OLD = "a";

    private static final String NEW = "b";

    private static final String BOTH = "a,b";

    private static final String PORTAL_TENANT = "portal";

    private static final String SECOND = "other";

    @ConfigProperty(name = KeyServer.BASE)
    String server;

    @Inject
    TenantIdentityProvider tenant;

    @Inject
    @Tenant(SECOND)
    TenantIdentityProvider other;

    @Inject
    @Tenant(KeyServer.LATE_REALM)
    TenantIdentityProvider late;

    private KeyControl control;

    /**
     * Four tenants, every interval a fraction of a second.
     *
     * @author David CABILLIC
     */
    public static class ShortIntervals implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {

            final Map<String, String> config = new HashMap<>(Map.of("gluonify.oidc.key-refresh-interval", "0.2S", "gluonify.oidc.key-read-timeout", "1.5S",
                "quarkus.oidc.auth-server-url", "${gluonify.test.key-server}/realms/main", "quarkus.oidc.token.issuer", "any",
                "quarkus.oidc.token.forced-jwk-refresh-interval", "0.05S"));
            for (final String name : List.of(PORTAL_TENANT, SECOND, KeyServer.LATE_REALM)) {
                config.put("quarkus.oidc." + name + ".auth-server-url", "${gluonify.test.key-server}/realms/" + name);
                config.put("quarkus.oidc." + name + ".token.issuer", "any");
                config.put("quarkus.oidc." + name + ".token.forced-jwk-refresh-interval", "0.05S");
            }
            return config;
        }

        @Override
        public List<TestResourceEntry> testResources() {

            return List.of(new TestResourceEntry(KeyServer.class));
        }
    }

    @BeforeEach
    void connect() {

        control = new KeyControl(server);
    }

    @RepeatedTest(5)
    void aWithdrawnKeyIsRefusedWithoutAnyUnknownKid() {

        control.publishAndLetItBeRead(REALM, BOTH);
        assertTrue(control.accepted(tenant, OLD));
        assertTrue(control.accepted(tenant, NEW));
        control.publishAndLetItBeRead(REALM, NEW);
        assertFalse(control.accepted(tenant, OLD), "withdrawn");
        assertTrue(control.accepted(tenant, NEW));
    }

    @ParameterizedTest
    @ValueSource(strings = {KeyServer.EMPTY, KeyServer.NO_KEYS, KeyServer.BROKEN, KeyServer.NOT_JSON, KeyServer.CUT,
        KeyServer.HUGE, KeyServer.MOVED, KeyServer.SILENT, KeyServer.STALLED, KeyServer.DRIP})
    void anUnusableAnswerErasesNothingAndTheNextGoodOneReplacesTheSet(final String unusable) {

        control.publishAndLetItBeRead(REALM, BOTH);
        try (CapturedLog log = new CapturedLog(OidcTenants.DEFAULT)) {
            final int before = control.publish(REALM, unusable);
            KeyControl.await(() -> control.reads(REALM) >= before + 3, "two unusable answers");
            assertTrue(control.accepted(tenant, OLD));
            assertTrue(control.accepted(tenant, NEW));
            assertEquals(1, log.count(Level.WARNING), "one line per outage");
            assertEquals(0, log.count(Level.INFO));
            assertFalse(log.text().contains("<"), "nothing of the answer in the log");
            control.publishAndLetItBeRead(REALM, NEW);
            assertFalse(control.accepted(tenant, OLD), "the good answer replaces the set whole");
            assertTrue(control.accepted(tenant, NEW));
            assertEquals(1, log.count(Level.WARNING));
            assertEquals(1, log.count(Level.INFO), "one line at its end");
        }
    }

    @Test
    void anUnusableAnswerToAnUnknownKidErasesNothing() {

        control.publishAndLetItBeRead(REALM, OLD);
        control.publish(REALM, KeyServer.EMPTY);
        assertFalse(control.accepted(tenant, "never-published"));
        assertTrue(control.accepted(tenant, OLD));
    }

    @Test
    void theKeysOfAnotherHostAreNeverAsked() {

        control.publishAndLetItBeRead(REALM, OLD);
        final int before = control.publish(REALM, KeyServer.MOVED);
        KeyControl.await(() -> control.reads(REALM) >= before + 2, "a redirection answered");
        assertFalse(control.accepted(tenant, KeyServer.STRANGER));
        assertEquals(0, control.reads(KeyServer.ELSEWHERE));
        assertTrue(control.accepted(tenant, OLD));
    }

    @Test
    void sixAnswersThatStopAfterTheHeadersDoNotStopTheNextReads() {

        control.publishAndLetItBeRead(REALM, BOTH);
        final int before = control.publish(REALM, KeyServer.SILENT_FOR_EVER);
        KeyControl.await(() -> control.reads(REALM) >= before + 6, "six reads, each on its own connection");
        control.publishAndLetItBeRead(REALM, NEW);
        assertFalse(control.accepted(tenant, OLD), "withdrawn");
        assertTrue(control.accepted(tenant, NEW));
    }

    @Test
    void aSecondTenantIsRefreshedToo() {

        // The portal tenant is injected by the module alone, the other one by the application (this class).
        final TenantIdentityProvider portal = (TenantIdentityProvider) Arc.container().instance(PORTAL_TENANT).get();
        for (final Map.Entry<String, TenantIdentityProvider> second : Map.of(PORTAL_TENANT, portal, SECOND, other).entrySet()) {
            control.publishAndLetItBeRead(second.getKey(), BOTH);
            assertTrue(control.accepted(second.getValue(), OLD));
            control.publishAndLetItBeRead(second.getKey(), NEW);
            assertFalse(control.accepted(second.getValue(), OLD), second.getKey());
            assertTrue(control.accepted(second.getValue(), NEW), second.getKey());
        }
    }

    @Test
    void aProviderWithoutKeysAtStartDoesNotStopTheServiceAndIsReadAgain() {

        control.publishAndLetItBeRead(KeyServer.LATE_REALM, OLD);
        assertTrue(control.accepted(late, OLD));
        control.publish(KeyServer.LATE_REALM, KeyServer.EMPTY);
    }

    @Test
    void oneTimerThreadWhateverTheRestarts() {

        assertEquals(1, KeyControl.timers());
    }
}
