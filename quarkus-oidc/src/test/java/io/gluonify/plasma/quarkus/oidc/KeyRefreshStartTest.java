package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.security.AuthenticationFailedException;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.mutiny.Uni;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;

/**
 * The start of the periodic read without Quarkus: the interval applied, and what is logged of it.
 *
 * @author David CABILLIC
 */
class KeyRefreshStartTest {

    private static final String SERVER = "quarkus.oidc.auth-server-url";

    private static final String CHARM = "http://charm";

    private static final String NO_DISCOVERY = "quarkus.oidc.discovery-enabled";

    private static final String KEYS = "quarkus.oidc.jwks-path";

    private static final String ISSUER = "quarkus.oidc.token.issuer";

    private static final String LOCAL_KEY = "quarkus.oidc.public-key";

    private static final Duration MINUTES = Duration.ofMinutes(5);

    private final AtomicLong now = new AtomicLong();

    private final CountDownLatch read = new CountDownLatch(1);

    private KeyRefresh started(final Duration interval) {

        return started(interval, Map.of(SERVER, CHARM));
    }

    private KeyRefresh started(final Duration interval, final Map<String, String> service) {

        final Config config = new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(service, "service", 250)).build();
        final KeyRefresh refresh = new KeyRefresh();
        refresh.config = config;
        refresh.reads = new KeyReads(now::get);
        refresh.reads.usable(OidcTenants.DEFAULT);
        refresh.gate = new ReadGate(config, Duration.ofSeconds(1), now::get);
        refresh.interval = interval;
        refresh.timeout = Duration.ofSeconds(1);
        refresh.defaultTenant = token -> {
            read.countDown();
            return Uni.createFrom().failure(new AuthenticationFailedException());
        };
        refresh.onStart(new StartupEvent());
        return refresh;
    }

    @Test
    void anIntervalThatIsTooLongIsCappedAndSaidOnce() throws InterruptedException {

        try (CapturedLog log = new CapturedLog(KeyRefresh.class, OidcTenants.REFRESH_INTERVAL)) {
            final KeyRefresh refresh = started(Duration.ofHours(2));
            assertEquals(1, log.count(Level.WARNING));
            assertTrue(log.text().contains("PT2H") && log.text().contains("PT30M"), log.text());
            now.addAndGet(Duration.ofMinutes(30).toNanos());
            assertTrue(read.await(20, TimeUnit.SECONDS), "read after half an hour, not after two");
            refresh.onStop(new ShutdownEvent());
        }
    }

    /** What is said at the start of a service about the issuer of the default tenant's tokens. */
    private String said(final Map<String, String> service) {

        try (CapturedLog log = new CapturedLog(KeyRefresh.class, "OIDC tenant " + OidcTenants.DEFAULT + ":")) {
            return said(log, service);
        }
    }

    private String said(final CapturedLog log, final Map<String, String> service) {

        started(MINUTES, service).onStop(new ShutdownEvent());
        assertEquals(log.text().lines().count(), log.count(Level.WARNING));
        return log.text();
    }

    @Test
    void aTenantThatChecksNoIssuerIsNamedWithThePropertyToSet() {

        final String keys = said(Map.of(SERVER, CHARM, NO_DISCOVERY, "false", KEYS, "/certs"));
        assertTrue(keys.contains("503") && keys.contains(ISSUER), keys);
        final String local = said(Map.of(LOCAL_KEY, "key"));
        assertTrue(local.contains("accepted") && local.contains(ISSUER), local);
        try (CapturedLog log = new CapturedLog(KeyRefresh.class, "OIDC tenant partner:")) {
            final String named = said(log, Map.of("quarkus.oidc.partner.public-key", "key"));
            assertTrue(named.contains("quarkus.oidc.partner.token.issuer"), named);
        }
    }

    @Test
    void aTenantThatChecksItsIssuerOrVerifiesNoTokenIsNotNamed() {

        assertEquals("", said(Map.of(SERVER, CHARM)), "the document announces it");
        assertEquals("", said(Map.of(SERVER, CHARM, KEYS, "/certs")), "the document is read all the same");
        assertEquals("", said(Map.of(SERVER, CHARM, LOCAL_KEY, "key")), "a tenant with a provider");
        assertEquals("", said(Map.of(SERVER, CHARM, NO_DISCOVERY, "false", KEYS, "/certs", ISSUER, CHARM)));
        assertEquals("", said(Map.of(SERVER, CHARM, NO_DISCOVERY, "false", KEYS, "/certs", ISSUER, "any")), "turned off on purpose");
        assertEquals("", said(Map.of(SERVER, CHARM, NO_DISCOVERY, "false", "quarkus.oidc.introspection-path", "/introspect")), "no key set");
        assertEquals("", said(Map.of(SERVER, CHARM, NO_DISCOVERY, "false", KEYS, "/certs", "quarkus.oidc.token.require-jwt-introspection-only", "true")));
        assertEquals("", said(Map.of(SERVER, CHARM, NO_DISCOVERY, "false", KEYS, "/certs", "quarkus.oidc.tenant-enabled", "false")), "disabled");
        assertEquals("", said(Map.of(LOCAL_KEY, "key", ISSUER, CHARM)));
        assertEquals("", said(Map.of(LOCAL_KEY, "key", "quarkus.oidc.tenant-enabled", "false")), "disabled");
        assertEquals("", said(Map.of()), "no OIDC");
    }

    @Test
    void anOrdinaryIntervalIsAppliedWithoutAWord() {

        try (CapturedLog log = new CapturedLog(KeyRefresh.class, OidcTenants.REFRESH_INTERVAL)) {
            started(Duration.ofMinutes(5)).onStop(new ShutdownEvent());
            assertEquals(0, log.count(Level.WARNING));
        }
    }
}
