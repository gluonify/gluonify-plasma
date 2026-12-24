package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.oidc.AccessTokenCredential;
import io.quarkus.oidc.Tenant;
import io.quarkus.oidc.TenantIdentityProvider;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.smallrye.mutiny.Uni;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tokens with an unknown {@code kid} under the module's own default of {@code forced-jwk-refresh-interval}, the periodic read being far away (one day).
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(UnknownKidOidcTest.FarRefresh.class)
class UnknownKidOidcTest {

    private static final String MAIN_REALM = "main";

    private static final String OTHER_REALM = "other";

    private static final String SLOW_REALM = "slow";

    private static final int REQUESTS = 20;

    @ConfigProperty(name = KeyServer.BASE)
    String server;

    @ConfigProperty(name = "gluonify.oidc.read-interval.quarkus.oidc")
    Duration forced;

    @ConfigProperty(name = "gluonify.oidc.read-interval.quarkus.oidc.other")
    Duration forcedOther;

    @ConfigProperty(name = "quarkus.oidc.other.token.forced-jwk-refresh-interval")
    Duration ofQuarkus;

    @Inject
    Config config;

    @Inject
    TenantIdentityProvider tenant;

    @Inject
    @Tenant(SLOW_REALM)
    TenantIdentityProvider slow;

    @Inject
    @Tenant(OTHER_REALM)
    TenantIdentityProvider other;

    /**
     * Two tenants without a forced interval of their own, and one with a short one.
     *
     * @author David CABILLIC
     */
    public static class FarRefresh implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {

            return new HashMap<>(Map.of("gluonify.oidc.key-refresh-interval", "24H", "gluonify.oidc.key-read-timeout", "1.5S",
                "quarkus.oidc.slow.auth-server-url", "${gluonify.test.key-server}/realms/slow", "quarkus.oidc.slow.token.issuer", "any",
                "quarkus.oidc.slow.token.forced-jwk-refresh-interval", "0.05S",
                "quarkus.oidc.auth-server-url", "${gluonify.test.key-server}/realms/main", "quarkus.oidc.token.issuer", "any",
                "quarkus.oidc.other.auth-server-url", "${gluonify.test.key-server}/realms/other", "quarkus.oidc.other.token.issuer", "any"));
        }

        @Override
        public List<TestResourceEntry> testResources() {

            return List.of(new TestResourceEntry(KeyServer.class));
        }
    }

    @Test
    void theModuleSuppliesTheForcedInterval() {

        assertEquals(Duration.ofSeconds(10), forced);
        assertEquals(Duration.ofSeconds(10), forcedOther);
        assertTrue(ofQuarkus.compareTo(Duration.ofDays(-10_000)) < 0, "Quarkus counts with the wall clock: no value but a very negative one survives a step back");
    }

    /** The values the build leaves to the executable: all that a native one knows of application.properties. */
    @Test
    void theBuildRecordsTheIntervalOfTheGateAndLeavesExpressionsAsTheyAreWritten() {

        final ConfigSource recorded = StreamSupport.stream(config.getConfigSources().spliterator(), false)
            .filter(source -> "Runtime Values".equals(source.getName())).findFirst().orElseThrow();
        assertEquals("10S", recorded.getValue("gluonify.oidc.read-interval.quarkus.oidc.other"));
        assertEquals("${gluonify.test.key-server}/realms/other", recorded.getValue("quarkus.oidc.other.auth-server-url"));
    }

    @Test
    void aNewKeyIsAcceptedAtOnceForOneRead() {

        final KeyControl control = new KeyControl(server);
        assertTrue(control.accepted(other, "a"));
        final int before = control.publish(OTHER_REALM, "a,b");
        assertTrue(control.accepted(other, "b"));
        assertEquals(before + 1, control.reads(OTHER_REALM));
    }

    @ParameterizedTest
    @ValueSource(strings = {KeyServer.EMPTY, KeyServer.STALLED, KeyServer.DRIP, KeyServer.SILENT_FOR_EVER})
    void theRequestThatCausedAnUnusableReadIsAnsweredAndTheKnownKeysStay(final String unusable) {

        final KeyControl control = new KeyControl(server);
        control.publish(SLOW_REALM, "a");
        assertTrue(control.accepted(slow, "a"));
        final int before = control.publish(SLOW_REALM, unusable);
        KeyControl.await(() -> {
            assertFalse(control.accepted(slow, "never-published"));
            return control.reads(SLOW_REALM) > before;
        }, "a read caused by the request, once the forced interval is over");
        assertTrue(control.accepted(slow, "a"));
    }

    @Test
    void manyUnknownKidsAtOnceCostOneReadPerForcedInterval() {

        final KeyControl control = new KeyControl(server);
        assertTrue(control.accepted(tenant, "a"));
        final int before = control.reads(MAIN_REALM);
        final List<Uni<Boolean>> requests = IntStream.range(0, REQUESTS).mapToObj(i -> control.token("unknown-" + i % 2))
            .map(token -> tenant.authenticate(new AccessTokenCredential(token)).map(identity -> true).onFailure().recoverWithItem(false)).toList();
        final List<Boolean> accepted = Uni.join().all(requests).andFailFast().await().atMost(Duration.ofSeconds(20));
        assertFalse(accepted.contains(true));
        assertEquals(before + 1, control.reads(MAIN_REALM), "one read for all");
        assertFalse(control.accepted(tenant, "unknown-1"));
        assertEquals(before + 1, control.reads(MAIN_REALM), "none before the forced interval is over");
        assertTrue(control.accepted(tenant, "a"));
    }
}
