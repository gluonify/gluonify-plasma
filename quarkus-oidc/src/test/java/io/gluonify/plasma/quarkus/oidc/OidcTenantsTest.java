package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.Expressions;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.time.Duration;
import java.util.HashMap;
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

    private static final String PORTAL_FORCED = "quarkus.oidc.portal.token.forced-jwk-refresh-interval";

    private static final String PORTAL_SERVER = "quarkus.oidc.portal.auth-server-url";

    private static final String GATE = "gluonify.oidc.read-interval.quarkus.oidc";

    private static final String GATE_PORTAL = "gluonify.oidc.read-interval.quarkus.oidc.portal";

    private static final String LEVEL = ForcedIntervalConfigSourceFactory.REFUSED_TOKENS_LEVEL;

    private static final String CHARM = "http://charm";

    @Test
    void theNamedTenantsAndAlwaysTheDefaultOne() {

        assertEquals(Map.of("Default", "quarkus.oidc", "on-behalf-of", "quarkus.oidc.on-behalf-of", "my.tenant", "quarkus.oidc.\"my.tenant\""),
            OidcTenants.of(List.of("quarkus.oidc.on-behalf-of.auth-server-url", "quarkus.oidc.\"my.tenant\".auth-server-url",
                "quarkus.oidc.portal.token.issuer", "quarkus.oidc-client.charm.auth-server-url")));
        assertEquals(Map.of("Default", "quarkus.oidc"), OidcTenants.of(List.of()));
        assertEquals(Map.of("Default", "quarkus.oidc"), OidcTenants.of(List.of("quarkus.oidc.local.public-key")), "a tenant without a provider");
    }

    @Test
    void theServiceMayGiveItsOwnIntervalAndTheGateAloneCountsIt() {

        assertEquals("10S", value(Map.of(), GATE));
        assertEquals("10S", value(Map.of(PORTAL_SERVER, CHARM), GATE_PORTAL));
        assertEquals("1M", value(Map.of(FORCED, "1M"), GATE));
        assertEquals("30S", value(Map.of(FORCED, "${gluonify.portal.refresh:30S}"), GATE), "a value that refers to another");
        assertNeverRefuses(value(Map.of(FORCED, "1M"), FORCED));
        assertNeverRefuses(value(Map.of(PORTAL_SERVER, CHARM), PORTAL_FORCED));
        assertEquals("ERROR", value(Map.of(), LEVEL));
        assertEquals("WARN", value(Map.of(LEVEL, "WARN"), LEVEL), "any other source wins");
    }

    /**
     * Quarkus reads when the wall clock is past its last read plus this value. Its clock is {@code System.currentTimeMillis()}, called in place, so no test can
     * move it: the value must be so far below zero that no clock set back, by an hour or by years, leaves Quarkus waiting. The gate counts with a clock that is never set.
     */
    private static void assertNeverRefuses(final String ofQuarkus) {

        assertTrue(Duration.parse(ofQuarkus).compareTo(Duration.ofDays(-10_000)) < 0, ofQuarkus);
    }

    /** What a native executable knows: no application.properties, only the values its build recorded without resolving them, and the operator's variables. */
    @Test
    void theVariableOfTheIntervalIsReadWhenTheExecutableStarts() {

        final Map<String, String> service = Map.of(PORTAL_SERVER, CHARM, FORCED, "${GLUONIFY_PRISM_REFRESH:10S}", PORTAL_FORCED, "${GLUONIFY_PRISM_REFRESH:10S}");
        final Map<String, String> recorded = recorded(service);
        assertEquals("60S", started(recorded, Map.of("GLUONIFY_PRISM_REFRESH", "60S"), GATE));
        assertEquals("60S", started(recorded, Map.of("GLUONIFY_PRISM_REFRESH", "60S"), GATE_PORTAL));
        assertEquals("10S", started(recorded, Map.of(), GATE), "the default of the expression");
        assertEquals("20S", started(recorded, Map.of(FORCED, "20S"), GATE), "the property itself, given at the start");
        assertNeverRefuses(started(recorded, Map.of(), FORCED));
        assertEquals("10S", started(recorded(Map.of(PORTAL_SERVER, CHARM)), Map.of(), GATE_PORTAL), "nothing said");
    }

    /** The build: the raw value of every property, from the highest source. */
    private static Map<String, String> recorded(final Map<String, String> service) {

        final SmallRyeConfig build = started(service, Map.of());
        final Map<String, String> out = new HashMap<>();
        Expressions.withoutExpansion(() -> build.getPropertyNames().forEach(name -> out.put(name, build.getConfigValue(name).getRawValue())));
        return out;
    }

    private static String started(final Map<String, String> recorded, final Map<String, String> operator, final String name) {

        return started(recorded, operator).getConfigValue(name).getValue();
    }

    private static SmallRyeConfig started(final Map<String, String> recorded, final Map<String, String> operator) {

        return new SmallRyeConfigBuilder().addDefaultInterceptors().withSources(new PropertiesConfigSource(recorded, "recorded", 250))
            .withSources(new PropertiesConfigSource(operator, "operator", 400)).withSources(new ForcedIntervalConfigSourceFactory()).build();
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
        assertEquals(Optional.empty(), problem(Map.of(GATE_PORTAL, "PT4M59S"), true));
        assertTrue(problem(Map.of(GATE_PORTAL, "PT5M"), true).orElseThrow().contains("forced-jwk-refresh-interval (PT5M)"));
        final String tooLong = OidcTenants.problem(config(Map.of(GATE_PORTAL, "PT2H")), PORTAL, true, Duration.ofMinutes(30)).orElseThrow();
        assertTrue(tooLong.contains("PT2H, too long: PT15M applies"), tooLong);
        assertTrue(problem(Map.of(GATE_PORTAL, "PT2H"), true).orElseThrow().contains("PT15M applies) is not below"));
        assertTrue(problem(Map.of("quarkus.oidc.portal.jwks.resolve-early", "false"), true).orElseThrow().contains("resolve-early"));
        assertTrue(problem(Map.of("quarkus.oidc.portal.proxy.proxy-configuration-name", "outside"), true).orElseThrow().contains("proxy"));
        assertTrue(problem(Map.of(), false).orElseThrow().contains("TenantIdentityProvider"));
    }

    private static Optional<String> problem(final Map<String, String> service, final boolean injected) {

        return OidcTenants.problem(config(service), PORTAL, injected, Duration.ofMinutes(5));
    }

    private static SmallRyeConfig config(final Map<String, String> service) {

        return new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(service, "service", 250)).build();
    }

    private static String value(final Map<String, String> service, final String name) {

        return new SmallRyeConfigBuilder().addDefaultInterceptors().withSources(new PropertiesConfigSource(service, "service", 250))
            .withSources(new ForcedIntervalConfigSourceFactory()).build().getConfigValue(name).getValue();
    }
}
