package io.gluonify.plasma.quarkus.oidc;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A stand-in for Charm that rotates its keys: one realm per tenant, each publishing what the test last asked for. The test drives it over HTTP (it runs
 * in another class loader) through {@link KeyControl}: {@code /control/<realm>?a,b} publishes the keys {@code a} and {@code b}, or one of the unusable
 * answers below, and answers how many times the key set was read; {@code /sign/<kid>} signs the claims of the body. The keys are generated here.
 *
 * @author David CABILLIC
 */
public class KeyServer implements QuarkusTestResourceLifecycleManager {

    /** Property of the server's address, for the tests. */
    static final String BASE = "gluonify.test.key-server";

    /** Answer: a set without a key. */
    static final String EMPTY = "empty";

    /** Answer: a JSON object without the member {@code keys}. */
    static final String NO_KEYS = "no-keys";

    /** Answer: status 500. */
    static final String BROKEN = "broken";

    /** Answer: a page, not JSON. */
    static final String NOT_JSON = "not-json";

    /** Answer: a body shorter than announced, then the connection closed. */
    static final String CUT = "cut";

    /** Answer: the headers and the start of the body, then nothing. */
    static final String STALLED = "stalled";

    /** Answer: the headers, then nothing. */
    static final String SILENT = "silent";

    /** Answer: the headers, then nothing, the connection kept until the server stops. */
    static final String SILENT_FOR_EVER = "silent-for-ever";

    /** Answer: a redirection to another server, which publishes other keys. */
    static final String MOVED = "moved";

    /** Answer: the next publication, once it is made. */
    static final String LATE = "late-answer";

    /** The realm of the other server. */
    static final String ELSEWHERE = "elsewhere";

    /** The key of the other server. */
    static final String STRANGER = "stranger";

    /** Answer: one byte at a time, never silent for long and never finished. */
    static final String DRIP = "drip";

    /** Answer: a correct one behind more white space than a document may have. */
    static final String HUGE = "huge";

    /** Answer, for a discovery document: a correct one that does not say who its issuer is. */
    static final String NO_ISSUER = "no-issuer";

    /** Before a realm's name: its discovery document instead of its key set. */
    static final String DISCOVERY = "discovery-";

    /** Start of the name of a realm whose discovery document cannot be read at the start. */
    static final String COLD_REALM = "cold-";

    /** A realm that starts with an empty set. */
    static final String LATE_REALM = "late";

    private static final String CONTROL_PATH = "/control/";

    private static final String SIGN_PATH = "/sign/";

    private static final String REALMS_PATH = "/realms/";

    private static final String CERTS_PATH = "/certs";

    private static final String OPENING = "{\"keys\":[";

    /** The largest answer the module accepts. */
    private static final int ANSWER_LIMIT = 256 * 1024;

    private static final int ANNOUNCED = 4096;

    private static final long PAUSE_MILLIS = 50;

    private final Map<String, KeyPair> keys = new ConcurrentHashMap<>();

    private final Map<String, String> published = new ConcurrentHashMap<>(Map.of(LATE_REALM, EMPTY));

    private final Map<String, Integer> reads = new ConcurrentHashMap<>();

    private final CountDownLatch stopped = new CountDownLatch(1);

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    private HttpServer server;

    private HttpServer elsewhere;

    @Override
    public Map<String, String> start() {

        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            elsewhere = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        }
        catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        final String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.setExecutor(threads);
        server.createContext(REALMS_PATH, exchange -> realm(exchange, base));
        server.createContext(CONTROL_PATH, this::control);
        server.createContext(SIGN_PATH, this::sign);
        server.start();
        elsewhere.setExecutor(threads);
        elsewhere.createContext("/", exchange -> {
            reads.merge(ELSEWHERE, 1, Integer::sum);
            answer(exchange, keySet(STRANGER));
        });
        elsewhere.start();
        return Map.of(BASE, base);
    }

    @Override
    public void stop() {

        stopped.countDown();
        if (server != null) {
            server.stop(0);
            elsewhere.stop(0);
        }
        threads.shutdownNow();
    }

    private void realm(final HttpExchange exchange, final String base) throws IOException {

        final String path = exchange.getRequestURI().getPath();
        final String name = path.substring(REALMS_PATH.length()).split("/")[0];
        if (path.endsWith(CERTS_PATH)) {
            document(exchange, name, this::keySet);
        }
        else {
            final String realm = base + REALMS_PATH + name;
            document(exchange, DISCOVERY + name,
                what -> "{" + (NO_ISSUER.equals(what) ? "" : "\"issuer\":\"" + realm + "\",") + "\"jwks_uri\":\"" + realm + CERTS_PATH + "\"}");
        }
    }

    /** Answers one of the unusable answers when the test asked for it, else the document. */
    private void document(final HttpExchange exchange, final String realm, final UnaryOperator<String> good) throws IOException {

        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        reads.merge(realm, 1, Integer::sum);
        final String what = published.getOrDefault(realm, realm.startsWith(DISCOVERY + COLD_REALM) ? BROKEN : "a");
        switch (what) {
            case BROKEN -> {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
            }
            case EMPTY -> answer(exchange, "{\"keys\":[]}");
            case NO_KEYS -> answer(exchange, "{}");
            case NOT_JSON -> answer(exchange, "<html>maintenance</html>");
            case CUT -> unfinished(exchange, OPENING, () -> { });
            case SILENT -> unfinished(exchange, "", () -> hold(realm, what, () -> { }));
            case SILENT_FOR_EVER -> unfinished(exchange, "", stopped::await);
            case MOVED -> {
                exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + elsewhere.getAddress().getPort() + "/keys");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            }
            case LATE -> {
                pause(realm, what);
                answer(exchange, good.apply(published.get(realm)));
            }
            case STALLED -> unfinished(exchange, OPENING, () -> hold(realm, what, () -> { }));
            case DRIP -> unfinished(exchange, OPENING, () -> hold(realm, what, () -> {
                exchange.getResponseBody().write(' ');
                exchange.getResponseBody().flush();
            }));
            case HUGE -> answer(exchange, " ".repeat(ANSWER_LIMIT) + good.apply("a"));
            default -> answer(exchange, good.apply(what));
        }
    }

    private String keySet(final String kids) {

        return Stream.of(kids.split(",")).map(this::jwk).collect(Collectors.joining(",", OPENING, "]}"));
    }

    /** A step between the start of an unfinished body and the end of its connection. */
    @FunctionalInterface
    private interface Then {

        void run() throws IOException, InterruptedException;
    }

    private static void unfinished(final HttpExchange exchange, final String start, final Then then) throws IOException {

        exchange.sendResponseHeaders(200, ANNOUNCED);
        exchange.getResponseBody().write(start.getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
        try {
            then.run();
        }
        catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        finally {
            exchange.close();
        }
    }

    /** Repeats a step until the realm publishes something else or the server stops: the connection is then closed. */
    private void hold(final String realm, final String what, final Then step) throws IOException, InterruptedException {

        while (what.equals(published.get(realm)) && !stopped.await(PAUSE_MILLIS, TimeUnit.MILLISECONDS)) {
            step.run();
        }
    }

    private void pause(final String realm, final String what) throws IOException {

        try {
            hold(realm, what, () -> { });
        }
        catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void control(final HttpExchange exchange) throws IOException {

        final String name = exchange.getRequestURI().getPath().substring(CONTROL_PATH.length());
        final String what = exchange.getRequestURI().getQuery();
        if (what != null) {
            published.put(name, what);
        }
        answer(exchange, String.valueOf(reads.getOrDefault(name, 0)));
    }

    private void sign(final HttpExchange exchange) throws IOException {

        final String kid = exchange.getRequestURI().getPath().substring(SIGN_PATH.length());
        final String claims = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        final String body = b64("{\"alg\":\"ES256\",\"typ\":\"JWT\",\"kid\":\"" + kid + "\"}") + "." + b64(claims);
        try {
            final Signature signature = Signature.getInstance("SHA256withECDSAinP1363Format");
            signature.initSign(key(kid).getPrivate());
            signature.update(body.getBytes(StandardCharsets.US_ASCII));
            answer(exchange, body + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign()));
        }
        catch (final GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private KeyPair key(final String kid) {

        return keys.computeIfAbsent(kid, k -> generate());
    }

    private static KeyPair generate() {

        try {
            final KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        }
        catch (final GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private String jwk(final String kid) {

        final ECPublicKey key = (ECPublicKey) key(kid).getPublic();
        return "{\"kty\":\"EC\",\"crv\":\"P-256\",\"use\":\"sig\",\"alg\":\"ES256\",\"kid\":\"" + kid + "\",\"x\":\"" + coordinate(key.getW().getAffineX())
            + "\",\"y\":\"" + coordinate(key.getW().getAffineY()) + "\"}";
    }

    /** A coordinate on 32 bytes. */
    private static String coordinate(final BigInteger value) {

        final byte[] bytes = value.toByteArray();
        final byte[] out = new byte[32];
        final int length = Math.min(bytes.length, out.length);
        System.arraycopy(bytes, bytes.length - length, out, out.length - length, length);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
    }

    private static String b64(final String text) {

        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void answer(final HttpExchange exchange, final String text) throws IOException {

        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
