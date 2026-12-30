package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.oidc.common.OidcRequestContextProperties;
import io.quarkus.oidc.common.OidcRequestFilter.OidcRequestFilterContext;
import io.quarkus.oidc.common.OidcResponseFilter.OidcResponseFilterContext;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * What the filter takes for a usable key set.
 *
 * @author David CABILLIC
 */
class KeySetFilterTest {

    private static final String TENANT = "Default";

    /** The public key of RFC 7515, appendix A.3: an elliptic curve key, without a use. */
    private static final String POINT =
        "\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\"f83OJ3D2xF1Bg8vub9tLe1gHMzV76e8Tus9uPHvRVEU\",\"y\":\"x_FEzRu9m36HLN_tue659LNpXW6pCyStikYjKIWI5a0\"";

    private final KeyReads reads = new KeyReads();

    private final KeySetFilter filter = new KeySetFilter(reads, new ReadGate(null, Duration.ofSeconds(1)), null, Duration.ofSeconds(1));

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
    }

    @Test
    void anotherOidcClientOfTheApplicationIsLeftAlone() {

        answer(500, Map.of());
        final OidcRequestFilterContext request = new OidcRequestFilterContext(null, null, new OidcRequestContextProperties(Map.of()));
        assertNull(filter.filter(request).await().indefinitely());
    }

    @Test
    void aDiscoveryDocumentIsAJsonObject() {

        final DiscoveryFilter discovery = new DiscoveryFilter(new ReadGate(null, Duration.ofSeconds(1)), null, Duration.ofSeconds(1));
        discovery.check(TENANT, Buffer.buffer("{}"));
        final Buffer page = Buffer.buffer("<html>maintenance</html>");
        assertFalse(assertThrows(KeyReadException.class, () -> discovery.check(TENANT, page)).getMessage().contains("<"));
    }
}
