package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.quarkus.tls.BaseTlsConfiguration;
import io.quarkus.tls.TlsConfiguration;
import io.quarkus.tls.TlsConfigurationRegistry;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.ClientSSLOptions;
import io.vertx.core.net.PemTrustOptions;
import io.vertx.ext.web.client.WebClient;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The module's own read over TLS, with the configuration the tenant names, and of a server that is not there. The other failures: {@link KeyRefreshOidcTest}.
 *
 * @author David CABILLIC
 */
class ProviderReaderTest {

    private static final String TRUSTED = "trusted";

    private static final String UNVERIFIED = "NONE";

    private static final String VERIFIED = "HTTPS";

    private static final Duration BUDGET = Duration.ofSeconds(20);

    private final Vertx vertx = Vertx.vertx();

    @TempDir
    Path dir;

    private HttpsServer server;

    private Path certificate;

    @BeforeEach
    void start() throws Exception {

        final String password = UUID.randomUUID().toString();
        final Path store = dir.resolve("server.p12");
        certificate = dir.resolve("server.pem");
        keytool("-genkeypair", "-alias", "s", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=charm", "-ext", "san=dns:localhost", "-validity", "2",
            "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", password);
        keytool("-exportcert", "-rfc", "-alias", "s", "-keystore", store.toString(), "-storepass", password, "-file", certificate.toString());
        final KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, password.toCharArray());
        }
        final KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, password.toCharArray());
        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        server.createContext("/keys", exchange -> {
            final byte[] body = "{}".getBytes(StandardCharsets.US_ASCII);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {

        server.stop(0);
        vertx.close().await();
    }

    private static void keytool(final String... arguments) throws IOException, InterruptedException {

        final ProcessBuilder command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        command.command().addAll(List.of(arguments));
        final Process process = command.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
    }

    /** The TLS configurations of an application: all trust the server; one says nothing of its name, the others carry the word of the registry. */
    private TlsConfigurationRegistry registry() {

        return new TlsConfigurationRegistry() {

            @Override
            public Optional<TlsConfiguration> get(final String name) {

                return Optional.of(new BaseTlsConfiguration() {

                    @Override
                    public ClientSSLOptions getClientSSLOptions() {

                        final ClientSSLOptions options = new ClientSSLOptions().setTrustOptions(new PemTrustOptions().addCertPath(certificate.toString()));
                        return TRUSTED.equals(name) ? options : options.setHostnameVerificationAlgorithm(name);
                    }
                });
            }

            @Override
            public Optional<TlsConfiguration> getDefault() {

                return Optional.empty();
            }

            @Override
            public void register(final String name, final TlsConfiguration configuration) {

                throw new UnsupportedOperationException(name);
            }
        };
    }

    /** Reads as the default tenant, whose TLS configuration has this name; none when it is empty. */
    private Buffer read(final String configuration, final String address) {

        return read(configuration, address, BUDGET);
    }

    private Buffer read(final String configuration, final String address, final Duration budget) {

        final Map<String, String> settings = configuration.isEmpty() ? Map.of() : Map.of("quarkus.oidc.tls.tls-configuration-name", configuration);
        final ProviderReader reader = new ProviderReader(vertx, registry(),
            new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(settings, "service", 250)).build());
        final WebClient quarkus = WebClient.create(vertx);
        try {
            return reader.read(OidcTenants.DEFAULT, quarkus.getAbs(address), budget).await();
        }
        finally {
            quarkus.close();
            reader.close();
        }
    }

    private String address(final String host) {

        return "https://" + host + ":" + server.getAddress().getPort() + "/keys";
    }

    @Test
    void theTlsConfigurationOfTheTenantIsUsed() {

        assertEquals("{}", read(TRUSTED, address("localhost")).toString());
        final String host = address("localhost");
        assertThrows(KeyReadException.class, () -> read("", host), "an authority the JVM does not know");
    }

    @Test
    void theHostNameIsVerifiedUnlessTheConfigurationSaysNot() {

        final String other = address("127.0.0.1");
        assertThrows(KeyReadException.class, () -> read(TRUSTED, other), "nothing said: verified");
        assertThrows(KeyReadException.class, () -> read(VERIFIED, other));
        assertEquals("{}", read(UNVERIFIED, other).toString());
    }

    @Test
    void aHandshakeWithoutAnAnswerEndsWithItsRead() throws Exception {

        final Duration budget = Duration.ofMillis(300);
        final WebClient quarkus = WebClient.create(vertx);
        final ProviderReader reader = new ProviderReader(vertx, registry(), new SmallRyeConfigBuilder().build());
        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            final Future<Buffer> answer = reader.read(OidcTenants.DEFAULT, quarkus.getAbs("https://127.0.0.1:" + silent.getLocalPort() + "/keys"), budget);
            try (Socket attempt = silent.accept()) {
                attempt.setSoTimeout(5000);
                attempt.getInputStream().readAllBytes(); // up to the end of the connection, which Vert.x alone waits for 10 s: a time-out of this read fails the test
            }
            assertThrows(KeyReadException.class, answer::await);
        }
        finally {
            quarkus.close();
            reader.close();
        }
    }

    @Test
    void aConnectionIsNotWaitedForAfterTheEndOfItsRead() {

        assertEquals(6000, ProviderReader.options(Duration.ofSeconds(9)).getConnectTimeout());
        assertEquals(1, ProviderReader.options(Duration.ZERO).getConnectTimeout(), "0 is no limit for Vert.x");
        assertEquals(Integer.MAX_VALUE, ProviderReader.options(Duration.ofDays(365)).getConnectTimeout());
    }

    @Test
    void theHeadNeverTakesTheReadOverItsTime() {

        final Duration timeout = Duration.ofSeconds(9);
        for (final Duration spent : List.of(Duration.ZERO, Duration.ofSeconds(3), ProviderReadFilter.forDocument(timeout))) {
            final Duration head = Duration.ofMillis(ProviderReadFilter.forHead(timeout, spent));
            assertEquals(timeout, spent.plus(head).plus(head), "the connection, then the headers");
        }
        assertEquals(1, ProviderReadFilter.forHead(timeout, timeout.plusSeconds(1)), "0 is no limit for Vert.x");
    }

    @Test
    void aServerThatIsNotThereIsAFailedReadThatNamesNothingOfTheAddress() throws IOException {

        final int port;
        try (ServerSocket closed = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = closed.getLocalPort();
        }
        final String nobody = "http://127.0.0.1:" + port + "/keys";
        assertFalse(assertThrows(KeyReadException.class, () -> read("", nobody)).getMessage().contains("127.0.0.1"));
    }
}
