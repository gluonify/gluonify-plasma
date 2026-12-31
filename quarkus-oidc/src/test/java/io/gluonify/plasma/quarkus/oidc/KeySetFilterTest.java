package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.oidc.common.OidcRequestContextProperties;
import io.quarkus.oidc.common.OidcRequestFilter.OidcRequestFilterContext;
import io.quarkus.oidc.common.OidcResponseFilter.OidcResponseFilterContext;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import java.time.Duration;
import java.util.Map;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What the filter takes for a usable key set.
 *
 * @author David CABILLIC
 */
class KeySetFilterTest {

    private static final String TENANT = "Default";

    private static final String SERVER = "quarkus.oidc.auth-server-url";

    private static final String ISSUER = "quarkus.oidc.token.issuer";

    private static final String CHARM = "https://charm";

    /** The public key of RFC 7515, appendix A.3: an elliptic curve key, without a use. */
    private static final String POINT =
        "\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\"f83OJ3D2xF1Bg8vub9tLe1gHMzV76e8Tus9uPHvRVEU\",\"y\":\"x_FEzRu9m36HLN_tue659LNpXW6pCyStikYjKIWI5a0\"";

    private final KeyReads reads = new KeyReads();

    private final KeySetFilter filter = new KeySetFilter(reads, new ReadGate(null, Duration.ofSeconds(1)), null, Duration.ofSeconds(1));

    @BeforeEach
    void configure() {

        filter.config = config(Map.of("quarkus.oidc.tenant-id", "renamed"));
    }

    private static Config config(final Map<String, String> service) {

        return new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(service, "service", 250)).build();
    }

    private void answer(final int status, final Map<String, Object> properties) {

        filter.filter(new OidcResponseFilterContext(new OidcRequestContextProperties(properties), status, MultiMap.caseInsensitiveMultiMap(), null)).await()
            .indefinitely();
    }

    @Test
    void aSignatureKeyIsUsableWhetherItSaysSoOrNot() {

        assertTrue(KeySetFilter.usable("{\"keys\":[{" + POINT + "}]}"));
        assertTrue(KeySetFilter.usable("{\"keys\":[{\"kty\":\"unknown\"},{" + POINT + ",\"use\":\"sig\"}]}"), "one is enough");
    }

    @Test
    void aSetWithoutASignatureKeyIsNot() {

        assertFalse(KeySetFilter.usable("{\"keys\":[]}"));
        assertFalse(KeySetFilter.usable("{\"keys\":[{" + POINT + ",\"use\":\"enc\"}]}"), "an encryption key");
        assertFalse(KeySetFilter.usable("{\"keys\":[{" + POINT + ",\"alg\":\"ECDH-ES\"}]}"), "an encryption key that does not state its use");
        assertTrue(KeySetFilter.usable("{\"keys\":[{" + POINT + ",\"alg\":\"ES256\"}]}"));
        assertFalse(KeySetFilter.usable("{\"keys\":[{\"kty\":\"oct\",\"k\":\"AAAA\"}]}"), "a shared secret");
        assertFalse(KeySetFilter.usable("{\"keys\":[{\"kty\":\"EC\",\"crv\":\"P-256\"}]}"), "a key without its point");
        assertThrows(KeyReadException.class, () -> KeySetFilter.usable("{}"));
    }

    @Test
    void anAnswerIsCountedWhenQuarkusTakesIt() {

        final Map<String, Object> tenant = Map.of("tenant-id", TENANT);
        assertThrows(KeyReadException.class, () -> answer(500, tenant));
        assertThrows(KeyReadException.class, () -> answer(302, tenant));
        assertEquals(new KeyReads.Count(0, 0), reads.of(TENANT));
        answer(200, tenant);
        assertEquals(new KeyReads.Count(0, 1), reads.of(TENANT));
        answer(200, Map.of("tenant-id", "renamed"));
        assertEquals(new KeyReads.Count(0, 2), reads.of(TENANT), "the default tenant under the name its configuration gives");
        answer(200, Map.of("tenant-id", "portal"));
        assertEquals(new KeyReads.Count(0, 1), reads.of("portal"));
        assertEquals(new KeyReads.Count(0, 2), reads.of(TENANT));
    }

    @Test
    void anotherOidcClientOfTheApplicationIsLeftAlone() {

        answer(500, Map.of());
        final OidcRequestFilterContext request = new OidcRequestFilterContext(null, null, new OidcRequestContextProperties(Map.of()));
        assertNull(filter.filter(request).await().indefinitely());
    }

    private static DiscoveryFilter discovery(final Map<String, String> service) {

        final DiscoveryFilter discovery = new DiscoveryFilter(new ReadGate(null, Duration.ofSeconds(1)), null, Duration.ofSeconds(1));
        discovery.config = config(service);
        return discovery;
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"issuer\":null}", "{\"issuer\":\"\"}", "{\"issuer\":\" \"}", "{\"issuer\":42}", "{\"issuer\":[\"https://charm\"]}"})
    void aDiscoveryDocumentNamesTheIssuerUnlessTheTenantDoes(final String document) {

        final Buffer body = Buffer.buffer(document);
        final DiscoveryFilter unset = discovery(Map.of(SERVER, CHARM, "quarkus.oidc.portal.auth-server-url", CHARM, "quarkus.oidc.portal.token.issuer", CHARM));
        assertTrue(assertThrows(KeyReadException.class, () -> unset.check(TENANT, body)).getMessage().contains("OIDC tenant Default "));
        assertDoesNotThrow(() -> unset.check("portal", body), "each tenant has its own");
        assertDoesNotThrow(() -> unset.check("made-by-code", body), "a tenant the configuration does not name");
        final DiscoveryFilter empty = discovery(Map.of(SERVER, CHARM, ISSUER, ""));
        assertThrows(KeyReadException.class, () -> empty.check(TENANT, body), "an empty property is not set");
        assertDoesNotThrow(() -> discovery(Map.of(SERVER, CHARM, ISSUER, "any")).check(TENANT, body), "the check turned off");
        assertDoesNotThrow(() -> discovery(Map.of(ISSUER, "")).check(TENANT, body), "a default tenant made by code");
    }

    @Test
    void aDiscoveryDocumentThatNamesItsIssuerIsUsable() {

        final DiscoveryFilter unset = discovery(Map.of(SERVER, CHARM));
        assertDoesNotThrow(() -> unset.check(TENANT, Buffer.buffer("{\"issuer\":\"https://charm\"}")));
    }

    @Test
    void aDiscoveryDocumentIsAJsonObject() {

        final DiscoveryFilter discovery = discovery(Map.of());
        final Buffer page = Buffer.buffer("<html>maintenance</html>");
        assertFalse(assertThrows(KeyReadException.class, () -> discovery.check(TENANT, page)).getMessage().contains("<"));
    }
}
