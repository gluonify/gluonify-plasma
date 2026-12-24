package io.gluonify.plasma.services.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.X509ExtendedTrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A host is resolved once, every address checked, and the checked address is the one that is dialled, under the host's name and with the host's certificate.
 *
 * @author David CABILLIC
 */
@Timeout(60)
class CheckedHostTest {

    private static final Duration LIMIT = Duration.ofSeconds(20);
    private static final String NAME = "images.example";
    private static final String STORE_KEY = "changeit";

    @TempDir
    Path dir;

    private HttpsServer server;
    private KeyStore certificate;

    @AfterEach
    void stop() {

        if (server != null) {
            server.stop(0);
        }
    }

    /** An HTTPS server on the loopback whose certificate has the given extension; it answers the Host header it received. */
    private int serve(final String extension) throws Exception {

        final Path file = dir.resolve("ks" + System.nanoTime() + ".p12");
        final Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "t", "-keyalg", "EC",
                "-groupname", "secp256r1", "-dname", "CN=" + NAME, "-ext", extension, "-validity", "2", "-keystore", file.toString(), "-storetype", "PKCS12",
                "-storepass", STORE_KEY).redirectErrorStream(true).start();
        keytool.getInputStream().readAllBytes();
        assertTrue(keytool.waitFor(60, TimeUnit.SECONDS));
        final KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            keys.load(in, STORE_KEY.toCharArray());
        }
        certificate = KeyStore.getInstance("PKCS12");
        certificate.load(null, null);
        certificate.setCertificateEntry("t", keys.getCertificate("t"));
        final KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, STORE_KEY.toCharArray());
        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(factory.getKeyManagers(), null, null);
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        server.createContext("/", ex -> {
            final byte[] host = (ex.getRequestHeaders().getFirst("Host") + " " + ex.getRequestURI()).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, host.length);
            ex.getResponseBody().write(host);
            ex.close();
        });
        server.start();
        return server.getAddress().getPort();
    }

    private static CheckedHost.Resolver answers(final String... addresses) {

        return host -> {
            final InetAddress[] out = new InetAddress[addresses.length];
            for (int i = 0; i < out.length; i++) {
                out[i] = InetAddress.getByName(addresses[i]);
            }
            return out;
        };
    }

    private static CheckedHost local(final URI address) throws IOException {

        return CheckedHost.of(address, answers("127.0.0.1"), a -> true);
    }

    private String call(final URI address) throws IOException, InterruptedException {

        final CheckedHost host = local(address);
        final HttpRequest request = host.request(address).timeout(LIMIT).build();
        return BoundedExchange.send(host.client(LIMIT, certificate), request, HttpResponse.BodyHandlers.ofString(), 1000).body();
    }

    // --- the check

    @Test
    void aHostWithPublicAddressesOnlyIsAcceptedWithAllOfThem() throws Exception {

        final CheckedHost host = CheckedHost.of(URI.create("https://Images.Example/a"), answers("8.8.8.8", "2606:4700::1111"), PublicAddress::isPublic);
        assertEquals(2, host.addresses().size());
    }

    @Test
    void aPublicLiteralNeedsNoResolver() throws Exception {

        assertEquals("8.8.8.8", CheckedHost.of(URI.create("https://8.8.8.8/")).addresses().get(0).getHostAddress());
    }

    @Test
    void oneAddressThatIsNotPublicRefusesTheHost() {

        final URI address = URI.create("https://internal.example/a?token=s3cr3t");
        final CheckedHost.Resolver mixed = answers("8.8.8.8", "10.0.0.1");
        final HostRefusedException e = assertThrows(HostRefusedException.class, () -> CheckedHost.of(address, mixed, PublicAddress::isPublic));
        assertEquals("the host does not have public addresses only", e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://127.0.0.1/", "https://2130706433/", "https://[::1]/", "https://[::ffff:127.0.0.1]/", "http://localhost/"})
    void aLiteralOrLocalHostIsCheckedLikeAnyOther(final String address) {

        final URI uri = URI.create(address);
        assertThrows(IOException.class, () -> CheckedHost.of(uri));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://images.example/", "/relative", "https:///no-host", "https://user@images.example/", "https://[fe80::1%25eth0]/", "https://images.example./"})
    void anAddressThatIsNotAPlainWebAddressIsRefusedBeforeAnyResolution(final String address) {

        final AtomicInteger resolutions = new AtomicInteger();
        final URI uri = URI.create(address);
        final CheckedHost.Resolver counting = host -> {
            resolutions.incrementAndGet();
            return new InetAddress[0];
        };
        assertThrows(RequestRefusedException.class, () -> CheckedHost.of(uri, counting, a -> true));
        assertEquals(0, resolutions.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://0177.0.0.1/", "http://177.0.0.01/", "http://010.8.8.8/", "http://017700000001/", "http://00/"})
    void aNumberWithALeadingZeroIsRefusedSinceProgramsReadItDifferently(final String address) {

        final URI uri = URI.create(address);
        final CheckedHost.Resolver resolver = answers("8.8.8.8");
        final RequestRefusedException e = assertThrows(RequestRefusedException.class, () -> CheckedHost.of(uri, resolver, a -> true));
        assertEquals("a number of the address starts with a zero", e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://80.0.10.100/", "http://01.example/", "http://0.0.0.0/"})
    void aZeroThatChangesNothingIsAccepted(final String address) throws Exception {

        assertEquals(1, CheckedHost.of(URI.create(address), answers("8.8.8.8"), a -> true).addresses().size());
    }

    @Test
    void aHostWithoutAnAddressIsNotNamed() {

        final URI uri = URI.create("https://internal.example/");
        final CheckedHost.Resolver failing = host -> {
            throw new UnknownHostException(host);
        };
        for (final CheckedHost.Resolver none : List.<CheckedHost.Resolver>of(failing, host -> new InetAddress[0], host -> null)) {
            final UnknownHostException e = assertThrows(UnknownHostException.class, () -> CheckedHost.of(uri, none, a -> true));
            assertEquals("the host has no address", e.getMessage());
        }
    }

    // --- the call

    @Test
    void theCheckedAddressIsDialledUnderTheNameOfTheHost() throws Exception {

        final int port = serve("san=dns:" + NAME);
        final URI address = URI.create("https://" + NAME + ":" + port + "/a%20b?c=%2F");
        assertEquals(NAME + ":" + port + " /a%20b?c=%2F", call(address), "this name exists in no DNS: only the checked address can have been called");
    }

    @Test
    void theNameIsResolvedOnceSoThatALaterAnswerOfTheDnsChangesNothing() throws Exception {

        final int port = serve("san=dns:" + NAME);
        final URI address = URI.create("https://" + NAME + ":" + port + "/");
        final AtomicInteger resolutions = new AtomicInteger();
        final CheckedHost host = CheckedHost.of(address, name -> new InetAddress[] {
            InetAddress.getByName(resolutions.incrementAndGet() == 1 ? "127.0.0.1" : "10.0.0.1")}, a -> true);
        final HttpClient client = host.client(LIMIT, certificate);
        for (int i = 0; i < 2; i++) {
            final HttpRequest request = host.request(address).timeout(LIMIT).build();
            assertEquals(200, BoundedExchange.send(client, request, HttpResponse.BodyHandlers.discarding(), 1000).statusCode());
        }
        assertEquals(1, resolutions.get());
    }

    @Test
    void aWildcardCertificateCoversTheHost() throws Exception {

        final int port = serve("san=dns:*.example");
        final URI deep = URI.create("https://a." + NAME + ":" + port + "/");
        assertThrows(SSLHandshakeException.class, () -> call(deep), "one label only");
        server.stop(0);
        final int second = serve("san=dns:*." + NAME);
        assertTrue(call(URI.create("https://a." + NAME + ":" + second + "/")).startsWith("a." + NAME));
    }

    @ParameterizedTest
    @ValueSource(strings = {"san=dns:other.example", "san=ip:127.0.0.1", "bc=ca:false"})
    void aCertificateThatDoesNotNameTheHostIsRefused(final String names) throws Exception {

        final URI address = URI.create("https://" + NAME + ":" + serve(names) + "/");
        assertThrows(SSLHandshakeException.class, () -> call(address));
    }

    @Test
    void aLiteralAddressIsCalledWithTheCertificateOfThatAddress() throws Exception {

        final int port = serve("san=ip:127.0.0.1");
        assertTrue(call(URI.create("https://127.0.0.1:" + port + "/")).startsWith("127.0.0.1:" + port));
    }

    @Test
    void aSessionOfOneHostIsNotResumedForAnotherAtTheSameAddress() throws Exception {

        final int port = serve("san=dns:" + NAME);
        call(URI.create("https://" + NAME + ":" + port + "/"));
        final URI other = URI.create("https://other.example:" + port + "/");
        assertThrows(SSLHandshakeException.class, () -> call(other));
    }

    @Test
    void aCertificateWithoutTheAuthoritiesOfTheJdkIsRefusedByDefault() throws Exception {

        final URI address = URI.create("https://" + NAME + ":" + serve("san=dns:" + NAME) + "/");
        final CheckedHost host = local(address);
        final HttpRequest request = host.request(address).timeout(LIMIT).build();
        final HttpClient client = host.client(LIMIT);
        final HttpResponse.BodyHandler<Void> handler = HttpResponse.BodyHandlers.discarding();
        assertThrows(SSLHandshakeException.class, () -> BoundedExchange.send(client, request, handler, 1000));
    }

    @Test
    void aRequestToAnotherHostThanTheCheckedOneIsRefused() throws Exception {

        final CheckedHost host = local(URI.create("https://" + NAME + "/"));
        final URI other = URI.create("https://other.example/");
        assertThrows(RequestRefusedException.class, () -> host.request(other));
    }

    @Test
    void theTargetIsTheLiteralOfTheFirstAddress() throws Exception {

        final URI address = URI.create("https://" + NAME);
        final CheckedHost v6 = CheckedHost.of(address, answers("2606:4700::1111", "8.8.8.8"), PublicAddress::isPublic);
        assertEquals(URI.create("https://[2606:4700:0:0:0:0:0:1111]"), v6.request(address).build().uri());
        assertFalse(v6.request(address).build().headers().firstValue("Host").orElseThrow().contains(":"));
    }

    @Test
    void aRefusedHostHeaderNamesTheMissingPropertyAndNotTheValue() throws Exception {

        final HttpRequest.Builder request = BoundedExchange.request("x", "http://127.0.0.1:1/");
        final RequestRefusedException e = assertThrows(RequestRefusedException.class, () -> CheckedHost.named(request, "s3cr3t\nvalue"));
        assertEquals("a checked host needs a JVM started with -Djdk.httpclient.allowRestrictedHeaders=host", e.getMessage());
    }

    // --- the trust manager alone: the variants the HTTP client does not use

    @Test
    void everyServerCheckAsksForTheNameAndTheClientChecksAreTheJdks() throws Exception {

        serve("san=dns:" + NAME);
        final X509Certificate[] chain = {(X509Certificate) certificate.getCertificate("t")};
        final Recording jdk = new Recording();
        final NamedTrust good = new NamedTrust(jdk, NAME);
        good.checkServerTrusted(chain, "EC");
        good.checkServerTrusted(chain, "EC", (Socket) null);
        good.checkServerTrusted(chain, "EC", (SSLEngine) null);
        good.checkClientTrusted(chain, "EC");
        good.checkClientTrusted(chain, "EC", (Socket) null);
        good.checkClientTrusted(chain, "EC", (SSLEngine) null);
        assertEquals(0, good.getAcceptedIssuers().length);
        assertEquals(7, jdk.calls);
        final NamedTrust wrong = new NamedTrust(jdk, "localhost");
        assertThrows(CertificateException.class, () -> wrong.checkServerTrusted(chain, "EC"));
        assertThrows(CertificateException.class, () -> wrong.checkServerTrusted(chain, "EC", (Socket) null));
    }

    /** A trust manager that accepts and counts: the JDK's part, so that only the check of the name can refuse. */
    private static final class Recording extends X509ExtendedTrustManager {

        private int calls;

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType, final Socket socket) {

            calls++;
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType, final Socket socket) {

            calls++;
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType, final SSLEngine engine) {

            calls++;
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType, final SSLEngine engine) {

            calls++;
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType) {

            calls++;
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType) {

            calls++;
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {

            calls++;
            return new X509Certificate[0];
        }
    }
}
