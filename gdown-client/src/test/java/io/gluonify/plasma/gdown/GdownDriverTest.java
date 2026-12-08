package io.gluonify.plasma.gdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.services.GluonifyServices;
import io.gluonify.plasma.services.GluonifyServicesException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.AuthToken;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.exceptions.AuthenticationException;
import org.neo4j.driver.exceptions.SecurityException;

/**
 * The driver factory: the settings read from the platform's variables, the schemes accepted and refused, the trust of the platform's root, the token manager, the
 * confined account of a dedicated database and the database helper, a driver built without connecting, and the credential a driver presents to a local Bolt server.
 *
 * @author David CABILLIC
 */
class GdownDriverTest {

    private static final String SERVICE_URL = "GLUONIFY_SERVICE_GDOWN_URL";
    private static final String TOKEN = "GLUONIFY_GDOWN_TOKEN";
    private static final String BOLT_URL = "GLUONIFY_GDOWN_BOLT_URL";
    private static final String CA_FILE = "GLUONIFY_CA_FILE";
    private static final String HOST = "gdown.example.internal";
    private static final String ENVIRONMENT = "GLUONIFY_ENVIRONMENT";
    private static final String DATABASE = "GLUONIFY_GDOWN_DATABASE";
    private static final String USER = "GLUONIFY_GDOWN_USER";
    private static final String SECRET = "GLUONIFY_GDOWN_PASSWORD";
    private static final String ACCOUNT = "app3f2b8c1e9d4a4e57";
    private static final String APP_TOKEN = "t0ken-of-the-app";

    /** A generated secret: never a fixed value in the sources. */
    private final String secret = UUID.randomUUID().toString();

    @TempDir
    Path home;

    private Map<String, String> platform() {

        final Map<String, String> env = new HashMap<>();
        env.put(ENVIRONMENT, "DEV");
        env.put(SERVICE_URL, "https://" + HOST + ":8080");
        env.put(TOKEN, APP_TOKEN);
        return env;
    }

    /** The platform's variables of an application with a dedicated database. */
    private Map<String, String> dedicated() {

        final Map<String, String> env = platform();
        env.put(DATABASE, ACCOUNT);
        env.put(USER, ACCOUNT);
        env.put(SECRET, secret);
        return env;
    }

    private GluonifyServices services(final Map<String, String> env) {

        return GluonifyServices.builder().environment(env::get).properties(k -> null).home(home).build();
    }

    private GdownDriver.Settings settings(final Map<String, String> env) {

        return GdownDriver.settings(services(env), env::get);
    }

    @Test
    void thePlatformAddressGivesAnEncryptedBoltOnTheServiceHost() {

        final Map<String, String> env = platform();
        final GdownDriver.Settings s = settings(env);
        assertEquals(URI.create("bolt://" + HOST + ":7687"), s.uri());
        assertTrue(s.encrypted());
        assertEquals(Optional.empty(), s.caFile(), "no root named");
        assertEquals(APP_TOKEN, s.tokens().get());
        assertNull(s.account(), "no dedicated database: no account");
    }

    @Test
    void theInjectedBoltAddressWinsAndLosesItsSecuritySuffix() throws Exception {

        final Map<String, String> env = platform();
        env.put(BOLT_URL, "bolt+s://node-3:7687");
        final Path root = Files.writeString(home.resolve("root.pem"), "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n");
        env.put(CA_FILE, root.toString());
        final GdownDriver.Settings s = settings(env);
        assertEquals(URI.create("bolt://node-3:7687"), s.uri());
        assertTrue(s.encrypted());
        assertEquals(Optional.of(root), s.caFile(), "the platform's root is trusted");
        env.put(BOLT_URL, " neo4j+ssc://node-3:7687/?routing=x ");
        assertEquals(URI.create("neo4j://node-3:7687/?routing=x"), settings(env).uri(), "+ssc is read as +s: a certificate is never trusted blindly");
        assertTrue(settings(env).encrypted());
    }

    @Test
    void aPlainAddressIsAcceptedTowardsTheLocalMachineOnly() {

        final Map<String, String> env = platform();
        env.put(BOLT_URL, "bolt://127.0.0.1:7687");
        final GdownDriver.Settings local = settings(env);
        assertFalse(local.encrypted());
        assertEquals(URI.create("bolt://127.0.0.1:7687"), local.uri());
        env.put(BOLT_URL, "neo4j://10.1.2.3:7687");
        assertFalse(settings(env).encrypted(), "a private network too");
        env.put(BOLT_URL, "bolt://203.0.113.5:7687");
        final IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> settings(env));
        assertTrue(refused.getMessage().contains("TLS only") && refused.getMessage().contains("bolt+s://"), refused.getMessage());
        env.put(BOLT_URL, "http://" + HOST + ":7687");
        final IllegalArgumentException scheme = assertThrows(IllegalArgumentException.class, () -> settings(env));
        assertTrue(scheme.getMessage().contains("no known scheme"), scheme.getMessage());
        env.put(BOLT_URL, "node-3:7687");
        assertThrows(IllegalArgumentException.class, () -> settings(env), "no scheme at all");
        assertFalse(GdownDriver.local(null));
        assertFalse(GdownDriver.local(" "));
        assertFalse(GdownDriver.local("no-such-host.invalid"));
        assertTrue(GdownDriver.local("localhost"));
        assertTrue(GdownDriver.local("169.254.1.1"), "link-local");
    }

    @Test
    void withoutAResolvableServiceTheResolutionSaysWhatToDo() {

        final Map<String, String> env = new HashMap<>();
        env.put(ENVIRONMENT, "DEV"); // the platform, without the service granted
        final GluonifyServices services = services(env);
        final GluonifyServicesException e = assertThrows(GluonifyServicesException.class, () -> GdownDriver.settings(services, env::get));
        assertTrue(e.getMessage().contains("gdown"), e.getMessage());
    }

    @Test
    void theConfigurationTrustsThePlatformRootOrTheSystemAuthorities() throws Exception {

        final Config plain = GdownDriver.config(false, Optional.empty());
        assertFalse(plain.encrypted());
        final Config system = GdownDriver.config(true, Optional.empty());
        assertTrue(system.encrypted());
        assertEquals(Config.TrustStrategy.Strategy.TRUST_SYSTEM_CA_SIGNED_CERTIFICATES, system.trustStrategy().strategy());
        assertTrue(system.trustStrategy().isHostnameVerificationEnabled());
        final Path root = Files.writeString(home.resolve("ca.pem"), "x");
        final Config custom = GdownDriver.config(true, Optional.of(root));
        assertEquals(Config.TrustStrategy.Strategy.TRUST_CUSTOM_CA_SIGNED_CERTIFICATES, custom.trustStrategy().strategy());
        assertEquals(List.of(root.toFile()), custom.trustStrategy().certFiles());
        assertTrue(custom.trustStrategy().isHostnameVerificationEnabled());
    }

    @Test
    void theTokenManagerPresentsTheCurrentTokenAsABearerToken() throws Exception {

        final AuthToken a = GdownDriver.auth(() -> " first ").getToken().toCompletableFuture().get();
        assertEquals(AuthTokens.bearer("first"), a, "stripped");
        assertEquals(AuthTokens.bearer(""), GdownDriver.auth(() -> null).getToken().toCompletableFuture().get(), "no token: an empty bearer, the server answers");
        assertEquals(AuthTokens.bearer("t"), GdownDriver.auth(() -> "t").getToken().toCompletableFuture().get(), "the manager keeps a token until it expires, " + GdownDriver.TOKEN_LIFETIME);
    }

    @Test
    void aDriverIsBuiltWithoutConnecting() {

        final Map<String, String> env = platform();
        env.put(BOLT_URL, "bolt+s://" + HOST + ":7687");
        try (Driver d = GdownDriver.create(services(env), env::get)) {
            assertNotNull(d);
        }
        env.remove(TOKEN);
        try (Driver d = GdownDriver.create(services(env), env::get)) {
            assertNotNull(d, "without a token: no authentication, the server answers");
        }
        env.put(TOKEN, " ");
        try (Driver d = GdownDriver.create(services(env), env::get)) {
            assertNotNull(d, "a blank token is none");
        }
    }

    @Test
    void theDatabaseHelperNamesTheDedicatedDatabase() {

        final Map<String, String> env = new HashMap<>();
        assertEquals(Optional.empty(), GdownDriver.database(env::get), "no dedicated database");
        env.put(DATABASE, " ");
        assertEquals(Optional.empty(), GdownDriver.database(env::get), "blank is none");
        env.put(DATABASE, " " + ACCOUNT + "\n");
        assertEquals(Optional.of(ACCOUNT), GdownDriver.database(env::get));
        assertEquals(Optional.ofNullable(System.getenv(DATABASE)).filter(d -> !d.isBlank()).map(String::strip), GdownDriver.database(), "the process environment");
    }

    @Test
    void onThePlatformTheConfinedAccountIsTheCredentialAndItsSecretIsNeverShown() {

        final Map<String, String> env = dedicated();
        env.put(USER, " " + ACCOUNT + " ");
        final GdownDriver.Settings s = settings(env);
        assertEquals(ACCOUNT, s.account().user(), "stripped");
        assertEquals(secret, s.account().password(), "the secret as given");
        assertEquals(AuthTokens.basic(ACCOUNT, secret), s.account().token());
        assertFalse(s.toString().contains(secret), s.toString());
        assertFalse(s.account().toString().contains(secret), s.account().toString());
        assertTrue(s.account().toString().contains(ACCOUNT), "the account is named");
        env.put(BOLT_URL, "bolt://203.0.113.5:7687");
        final IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> settings(env));
        assertFalse(refused.getMessage().contains(secret), "a refusal never carries the secret");
    }

    @Test
    void theAccountIsTakenOnlyOnThePlatformAndOnlyWhole() {

        final Map<String, String> env = dedicated();
        env.remove(USER);
        assertNull(settings(env).account(), "no account name");
        env.put(USER, " ");
        assertNull(settings(env).account(), "a blank account name");
        env.put(USER, ACCOUNT);
        env.remove(SECRET);
        assertNull(settings(env).account(), "no secret");
        env.put(SECRET, " ");
        assertNull(settings(env).account(), "a blank secret is never sent");
        final Map<String, String> outside = dedicated();
        outside.remove(ENVIRONMENT); // the override of a developer: its bearer token wins
        final GdownDriver.Settings s = settings(outside);
        assertNull(s.account());
        assertEquals(APP_TOKEN, s.tokens().get());
    }

    @Test
    void theDriverPresentsTheConfinedAccountAndNeitherAMessageNorALogCarriesTheSecret() throws Exception {

        final List<String> logged = new CopyOnWriteArrayList<>();
        final Handler capture = new Handler() {

            @Override
            public void publish(final LogRecord r) {

                logged.add(r.getMessage() + " " + Arrays.toString(r.getParameters()) + " " + r.getThrown());
            }

            @Override
            public void flush() {
                // nothing buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        final Logger root = Logger.getLogger("");
        final Level level = root.getLevel();
        root.addHandler(capture);
        root.setLevel(Level.ALL);
        try (FakeBolt bolt = new FakeBolt()) {
            final Map<String, String> env = dedicated();
            env.put(BOLT_URL, "bolt://127.0.0.1:" + bolt.port());
            final AuthenticationException refused;
            try (Driver d = GdownDriver.create(services(env), env::get)) {
                refused = assertThrows(AuthenticationException.class, d::verifyConnectivity);
                assertFalse(d.toString().contains(secret), "the driver's text");
            }
            final String hello = bolt.hello();
            assertTrue(hello.contains("basic") && hello.contains(ACCOUNT) && hello.contains(secret), "Bolt basic with the confined account");
            assertFalse(hello.contains(APP_TOKEN), "not the bearer token");
            chain(refused).forEach(t -> assertFalse(t.toString().contains(secret), t.toString()));
        } finally {
            root.removeHandler(capture);
            root.setLevel(level);
        }
        logged.forEach(line -> assertFalse(line.contains(secret), line));
    }

    @Test
    void withoutTheAccountTheDriverPresentsWhatItPresentedBefore() throws Exception {

        final Map<String, String> env = platform();
        assertTrue(presented(env).contains("bearer") && presented(env).contains(APP_TOKEN), "the platform's bearer token");
        env.remove(TOKEN);
        assertTrue(presented(env).contains("none"), "no token: none");
        final Map<String, String> outside = dedicated();
        outside.remove(ENVIRONMENT);
        final String overridden = presented(outside);
        assertTrue(overridden.contains("bearer") && overridden.contains(APP_TOKEN) && !overridden.contains("basic"), "outside the platform the override's token");
    }

    /** The {@code HELLO} a driver of this environment sends to a local Bolt server. */
    private String presented(final Map<String, String> env) throws Exception {

        try (FakeBolt bolt = new FakeBolt()) {
            env.put(BOLT_URL, "bolt://127.0.0.1:" + bolt.port());
            try (Driver d = GdownDriver.create(services(env), env::get)) {
                assertThrows(SecurityException.class, d::verifyConnectivity, "refused by the server (retryable with a bearer manager)");
            }
            return bolt.hello();
        }
    }

    /** An exception, its causes and what it suppressed. */
    private static Stream<Throwable> chain(final Throwable t) {

        if (t == null) {
            return Stream.empty();
        }
        return Stream.concat(Stream.of(t), Stream.concat(chain(t.getCause()), Stream.of(t.getSuppressed()).flatMap(GdownDriverTest::chain)));
    }
}
