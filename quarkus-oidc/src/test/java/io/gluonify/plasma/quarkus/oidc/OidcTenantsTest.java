package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The tenants found in a configuration, and the default the module supplies for each.
 *
 * @author David CABILLIC
 */
class OidcTenantsTest {

    private static final String FORCED = "quarkus.oidc.token.forced-jwk-refresh-interval";

    private static final String PORTAL = "quarkus.oidc.portal";

    private static final String PORTAL_SERVER = "quarkus.oidc.portal.auth-server-url";

    private static final String PORTAL_FORCED = "quarkus.oidc.portal.token.forced-jwk-refresh-interval";

    private static final String CHARM = "http://charm";

    @Test
    void theNamedTenantsAndAlwaysTheDefaultOne() {

        assertEquals(Map.of("Default", "quarkus.oidc", "on-behalf-of", "quarkus.oidc.on-behalf-of", "my.tenant", "quarkus.oidc.\"my.tenant\""),
            OidcTenants.of(List.of("quarkus.oidc.on-behalf-of.auth-server-url", "quarkus.oidc.\"my.tenant\".auth-server-url",
                "quarkus.oidc.portal.token.issuer", "quarkus.oidc-client.charm.auth-server-url")));
        assertEquals(Map.of("Default", "quarkus.oidc"), OidcTenants.of(List.of()));
    }

    @Test
    void theServiceMayGiveItsOwnForcedInterval() {

        assertEquals("10S", value(Map.of(), FORCED));
        assertEquals("10S", value(Map.of(PORTAL_SERVER, CHARM), PORTAL_FORCED));
        assertEquals("ERROR", value(Map.of(), ForcedIntervalConfigSourceFactory.REFUSED_TOKENS_LEVEL));
        assertEquals("1M", value(Map.of(FORCED, "1M"), FORCED), "any other source wins, application.properties (250) included");
    }

    @Test
    void aTenantIsReadWhenItHasAProviderAndIsNotDisabled() {

        assertFalse(OidcTenants.active(config(Map.of()), PORTAL));
        assertTrue(OidcTenants.active(config(Map.of(PORTAL_SERVER, CHARM)), PORTAL));
        assertFalse(OidcTenants.active(config(Map.of(PORTAL_SERVER, CHARM, "quarkus.oidc.portal.tenant-enabled", "false")), PORTAL));
    }

    @Test
    void whatKeepsAWithdrawnKeyAcceptedIsNamed() {

        assertEquals(Optional.empty(), problem(Map.of(), true));
        assertEquals(Optional.empty(), problem(Map.of(PORTAL_FORCED, "PT4M59S"), true));
        assertTrue(problem(Map.of(PORTAL_FORCED, "PT5M"), true).orElseThrow().contains("forced-jwk-refresh-interval (PT5M)"));
        assertTrue(problem(Map.of("quarkus.oidc.portal.jwks.resolve-early", "false"), true).orElseThrow().contains("resolve-early"));
        assertTrue(problem(Map.of(), false).orElseThrow().contains("TenantIdentityProvider"));
    }

    private static Optional<String> problem(final Map<String, String> service, final boolean injected) {

        return OidcTenants.problem(config(service), PORTAL, injected, Duration.ofMinutes(5));
    }

    private static SmallRyeConfig config(final Map<String, String> service) {

        return new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(service, "service", 250)).build();
    }

    private static String value(final Map<String, String> service, final String name) {

        return new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(service, "service", 250))
            .withSources(new ForcedIntervalConfigSourceFactory()).build().getConfigValue(name).getValue();
    }
}
