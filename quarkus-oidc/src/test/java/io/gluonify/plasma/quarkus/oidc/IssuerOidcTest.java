package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Which issuer a token must name when the discovery document does not say who its issuer is. Each tenant starts without its provider, so that the test decides
 * which document it reads first.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(IssuerOidcTest.Tenants.class)
class IssuerOidcTest {

    /** Tenant without an issuer in its configuration. */
    private static final String ANNOUNCED = KeyServer.COLD_REALM + "announced";

    /** Realm of the default tenant, to which the configuration gives another name; it has no issuer either. */
    private static final String RENAMED = ColdStart.MAIN;

    /** Tenant whose configuration names the issuer. */
    private static final String CONFIGURED = KeyServer.COLD_REALM + "configured";

    /** Tenant whose configuration turns the check off. */
    private static final String UNCHECKED = KeyServer.COLD_REALM + "unchecked";

    /** Tenant that reads no discovery document, without an issuer in its configuration. */
    private static final String UNDISCOVERED = "undiscovered";

    /** The same whose configuration names the issuer. */
    private static final String UNDISCOVERED_CONFIGURED = "undiscovered-configured";

    /** The same whose configuration turns the check off. */
    private static final String UNDISCOVERED_UNCHECKED = "undiscovered-unchecked";

    private static final String STRANGER = "https://stranger";

    private static final String KNOWN = "a";

    private static final long LIFETIME = 300;

    private static final int ACCEPTED = 200;

    private static final int BAD_TOKEN = 401;

    private static final int UNAVAILABLE = 503;

    @ConfigProperty(name = KeyServer.BASE)
    String server;

    @TestHTTPResource("/")
    URI service;

    private KeyControl control;

    private ColdStart client;

    /**
     * A tenant for each way to say which issuer is expected, and the default one under a name of its own.
     *
     * @author David CABILLIC
     */
    public static class Tenants implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {

            final Map<String, String> config = new HashMap<>(Map.of("gluonify.oidc.key-refresh-interval", "24H", "quarkus.oidc.auth-server-url",
                "${gluonify.test.key-server}/realms/" + RENAMED, "quarkus.http.auth.permission.guarded.paths", "/guarded/*",
                "quarkus.http.auth.permission.guarded.policy", "authenticated", "quarkus.oidc." + CONFIGURED + ".token.issuer", KeyControl.ISSUER,
                "quarkus.oidc." + UNCHECKED + ".token.issuer", "any"));
            config.put("quarkus.oidc." + UNDISCOVERED_CONFIGURED + ".token.issuer", KeyControl.ISSUER);
            config.put("quarkus.oidc." + UNDISCOVERED_UNCHECKED + ".token.issuer", "any");
            for (final String name : List.of(UNDISCOVERED, UNDISCOVERED_CONFIGURED, UNDISCOVERED_UNCHECKED)) {
                config.put("quarkus.oidc." + name + ".discovery-enabled", "false");
                config.put("quarkus.oidc." + name + ".jwks-path", "/certs");
            }
            config.put("quarkus.oidc.tenant-id", "renamed");
            config.put("quarkus.oidc.token.forced-jwk-refresh-interval", "0.05S");
            for (final String name : List.of(ANNOUNCED, CONFIGURED, UNCHECKED, UNDISCOVERED, UNDISCOVERED_CONFIGURED, UNDISCOVERED_UNCHECKED)) {
                config.put("quarkus.oidc." + name + ".auth-server-url", "${gluonify.test.key-server}/realms/" + name);
                config.put("quarkus.oidc." + name + ".tenant-paths", "/guarded/" + name);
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
        client = new ColdStart(service);
    }

    private int status(final String tenant, final String issuer) {

        return client.status("guarded/" + tenant, "Bearer " + control.token(KNOWN, LIFETIME, issuer));
    }

    @ParameterizedTest
    @ValueSource(strings = {ANNOUNCED, RENAMED})
    void withoutAConfiguredIssuerADocumentThatNamesNoneIsNoAnswer(final String tenant) {

        final String discovery = KeyServer.DISCOVERY + tenant;
        final int before = control.publish(discovery, KeyServer.NO_ISSUER);
        KeyControl.await(() -> {
            assertNotEquals(ACCEPTED, status(tenant, STRANGER), "a token of any issuer");
            return control.reads(discovery) >= before + 2;
        }, "the document read, and read again");
        assertEquals(UNAVAILABLE, status(tenant, KeyControl.ISSUER));

        control.publish(discovery, KNOWN);
        KeyControl.await(() -> status(tenant, server + "/realms/" + tenant) == ACCEPTED, "the issuer announced at last");
        assertEquals(BAD_TOKEN, status(tenant, KeyControl.ISSUER), "another issuer");
        final String unknown = "Bearer " + control.token("never-published", LIFETIME, server + "/realms/" + tenant);
        KeyControl.await(() -> client.status("guarded/" + tenant, unknown) == BAD_TOKEN, "the keys are read: an unknown one is a bad token");
    }

    @ParameterizedTest
    @ValueSource(strings = {CONFIGURED, UNCHECKED})
    void aConfiguredIssuerNeedsNoneInTheDocument(final String tenant) {

        control.publish(KeyServer.DISCOVERY + tenant, KeyServer.NO_ISSUER);
        KeyControl.await(() -> status(tenant, KeyControl.ISSUER) == ACCEPTED, "the tenant is ready");
        assertEquals(CONFIGURED.equals(tenant) ? BAD_TOKEN : ACCEPTED, status(tenant, STRANGER));
    }

    @Test
    void withoutADiscoveryDocumentNorAConfiguredIssuerTheKeysAreRefused() {

        final int before = control.reads(UNDISCOVERED);
        KeyControl.await(() -> {
            assertEquals(UNAVAILABLE, status(UNDISCOVERED, STRANGER));
            return control.reads(UNDISCOVERED) >= before + 2;
        }, "the keys read, and read again");
        assertEquals(UNAVAILABLE, status(UNDISCOVERED, server + "/realms/" + UNDISCOVERED));
    }

    @ParameterizedTest
    @ValueSource(strings = {UNDISCOVERED_CONFIGURED, UNDISCOVERED_UNCHECKED})
    void withoutADiscoveryDocumentAConfiguredIssuerIsEnough(final String tenant) {

        KeyControl.await(() -> status(tenant, KeyControl.ISSUER) == ACCEPTED, "the tenant is ready");
        assertEquals(UNDISCOVERED_CONFIGURED.equals(tenant) ? BAD_TOKEN : ACCEPTED, status(tenant, STRANGER));
    }
}
