package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The emitter's HTTP transport ({@link UsageHttpTransport}) against a local server answering as the calorimeter does
 * ({@code UsageResource.records}: 503 with {@code Retry-After: 5} and {@code {"code":…,"error":…}}).
 *
 * @author David CABILLIC
 */
class UsageHttpTransportTest {

    static final long T0 = 1_791_000_000_000L - (1_791_000_000_000L % 60_000);

    static final String RETRY_AFTER = "Retry-After";

    /**
     * What the server answers.
     *
     * @param status  the status
     * @param headers the headers
     * @param body    the body (empty: none)
     * @author David CABILLIC
     */
    record Answer(int status, Map<String, String> headers, byte[] body) {

        static Answer calorimeter(final int status, final String code) {

            final String json = "{\"code\":\"" + code + "\",\"error\":\"part of the batch must be sent again\"}";
            return new Answer(status, Map.of(RETRY_AFTER, "5", "Content-Type", "application/json"), json.getBytes(StandardCharsets.UTF_8));
        }
    }

    HttpServer server;

    final java.util.concurrent.ExecutorService handlers = java.util.concurrent.Executors.newCachedThreadPool();

    final AtomicReference<Answer> answer = new AtomicReference<>(new Answer(202, Map.of(), new byte[0]));

    /** Released at the end of each test: a handler told to hang waits on it. */
    final CountDownLatch release = new CountDownLatch(1);

    final AtomicBoolean hang = new AtomicBoolean();

    final java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();

    @AfterEach
    void stop() {

        release.countDown();
        if (server != null) {
            server.stop(0);
        }
        handlers.shutdownNow();
    }

    String start() throws IOException {

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(handlers);
        server.createContext("/", this::handle);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void handle(final HttpExchange ex) throws IOException {

        requests.incrementAndGet();
        ex.getRequestBody().readAllBytes();
        if (hang.get()) {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        final Answer a = answer.get();
        a.headers().forEach(ex.getResponseHeaders()::add);
        ex.sendResponseHeaders(a.status(), a.body().length == 0 ? -1 : a.body().length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(a.body());
        } catch (IOException e) {
            // the client stopped reading: expected for a capped body
        }
        ex.close();
    }

    UsageEmitter.Transport transport(final String base) {

        return UsageEmitter.http(base, null, Duration.ofSeconds(10));
    }

    @Test
    void aLateBookingConflictReachesTheEmitterWithItsRetryAfterAndCode() throws Exception {

        final String base = start();
        answer.set(Answer.calorimeter(503, UsageEmitter.LATE_BOOKING_CONFLICT));
        assertEquals(new UsageEmitter.Reply(503, 5_000, UsageEmitter.LATE_BOOKING_CONFLICT), transport(base).send("{}"));
        answer.set(Answer.calorimeter(503, UsageEmitter.LATE_BATCH_PARTIAL));
        assertEquals(new UsageEmitter.Reply(503, 5_000, UsageEmitter.LATE_BATCH_PARTIAL), transport(base).send("{}"));
        assertEquals(503, transport(base).post("{}"), "post keeps its status");
    }

    @Test
    void anAcceptedBatchIsReadForItsStatusOnly() throws Exception {

        final String base = start();
        answer.set(new Answer(202, Map.of(RETRY_AFTER, "5"), "{\"code\":\"ignored\"}".getBytes(StandardCharsets.UTF_8)));
        assertEquals(new UsageEmitter.Reply(202, 5_000, null), transport(base).send("{}"));
    }

    @Test
    void anHttpDateOrGarbageRetryAfterIsIgnored() throws Exception {

        final String base = start();
        for (final String value : List.of("Wed, 21 Oct 2026 07:28:00 GMT", "soon", "-5", "1e3")) {
            answer.set(new Answer(503, Map.of(RETRY_AFTER, value), new byte[0]));
            assertEquals(UsageEmitter.Reply.of(503), transport(base).send("{}"), value);
        }
    }

    @Test
    void aHugeErrorBodyIsReadOnlyForItsFirstBytes() throws Exception {

        final String base = start();
        final byte[] huge = new byte[1 << 20];
        final byte[] head = "{\"code\":\"late-batch-partial\",\"error\":\"".getBytes(StandardCharsets.UTF_8);
        java.util.Arrays.fill(huge, (byte) 'x');
        System.arraycopy(head, 0, huge, 0, head.length);
        answer.set(new Answer(503, Map.of(), huge));
        assertEquals(new UsageEmitter.Reply(503, UsageEmitter.Reply.NO_RETRY_AFTER, UsageEmitter.LATE_BATCH_PARTIAL), transport(base).send("{}"));
        final byte[] late = new byte[UsageEmitter.MAX_ERROR_BODY + 100];
        java.util.Arrays.fill(late, (byte) ' ');
        final byte[] code = "{\"code\":\"late-batch-partial\"}".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(code, 0, late, UsageEmitter.MAX_ERROR_BODY, code.length);
        answer.set(new Answer(503, Map.of(), late));
        assertNull(transport(base).send("{}").code(), "a code beyond the bytes read is not seen");
    }

    @Test
    void aBodyThatIsNotTheCalorimetersHasNoCode() throws Exception {

        final String base = start();
        answer.set(new Answer(502, Map.of(), "<html>Bad gateway</html>".getBytes(StandardCharsets.UTF_8)));
        assertEquals(UsageEmitter.Reply.of(502), transport(base).send("{}"));
    }

    @Test
    void aCalorimeterThatDoesNotAnswerTimesOut() throws Exception {

        final String base = start();
        hang.set(true);
        final UsageEmitter.Transport t = UsageEmitter.http(base, null, Duration.ofMillis(300));
        final long started = System.nanoTime();
        assertThrows(HttpTimeoutException.class, () -> t.send("{}"));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000);
    }

    @Test
    void anErrorBodyThatNeverEndsIsBoundedByTheTimeout() throws Exception {

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(handlers);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(503, 100);
            final OutputStream out = ex.getResponseBody();
            out.write("{\"code\":".getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                release.await(); // the rest of the body never comes
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        server.start();
        final UsageEmitter.Transport t = UsageEmitter.http("http://127.0.0.1:" + server.getAddress().getPort(), null, Duration.ofMillis(500));
        final long started = System.nanoTime();
        assertThrows(HttpTimeoutException.class, () -> t.send("{}"), "the headers came in time, the body did not");
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000);
    }

    @Test
    void anUnreachableCalorimeterThrows() {

        assertThrows(IOException.class, () -> UsageEmitter.http("http://127.0.0.1:1", null, Duration.ofSeconds(2)).send("{}"));
    }

    @Test
    void theEmitterWaitsTheConflictsRetryAfterThenSends() throws Exception {

        final String base = start();
        answer.set(Answer.calorimeter(503, UsageEmitter.LATE_BOOKING_CONFLICT));
        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(null, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, clock::get, spool);
        m.add(new UsageRecord.Subject("acme", "shop", null, "service"), "rup.vfs.stored_bytes", Map.of("kind", "std"), 1);
        final UsageEmitter.Transport t = transport(base);
        final UsageEmitter e = new UsageEmitter(m, spool, () -> t, clock::get, () -> 0);
        clock.set(T0 + 60_000);
        e.tick();
        e.tick();
        assertEquals(503, e.lastStatus());
        answer.set(new Answer(202, Map.of(), new byte[0]));
        clock.addAndGet(4_999);
        e.tick();
        assertEquals(503, e.lastStatus(), "not before the Retry-After");
        clock.addAndGet(1);
        e.tick();
        assertEquals(202, e.lastStatus());
        assertEquals(0, spool.size());
    }

    @Test
    void aMalformedAddressNeverThrowsAtStartAndNeverShowsTheAddress() {

        for (final String address : new String[]{"http://user:s3cret@bad host", "not a url", "ftp://calorimeter", "http:///v1", "/relative", ""}) {
            final UsageEmitter.Transport t = UsageEmitter.http(address, null);
            final IOException e = assertThrows(IOException.class, () -> t.send("{}"), address);
            assertEquals(UsageHttpTransport.INVALID_ADDRESS, e.getMessage());
            assertThrows(IOException.class, () -> t.post("{}"), address);
        }
        assertThrows(IOException.class, () -> UsageEmitter.http(null, null).send("{}"));
    }

    @Test
    void anEmitterOnAMalformedAddressKeepsItsBatches() {

        final AtomicLong clock = new AtomicLong(T0 + 1_000);
        final UsageSpool spool = new UsageSpool(null, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 100, clock::get, spool);
        m.add(new UsageRecord.Subject("acme", "shop", null, "service"), "rup.vfs.stored_bytes", Map.of("kind", "std"), 1);
        final UsageEmitter.Transport t = UsageEmitter.http("http://bad host", null);
        final UsageEmitter e = new UsageEmitter(m, spool, () -> t, clock::get);
        clock.set(T0 + 60_000);
        e.tick();
        assertEquals(-1, e.lastStatus());
        assertEquals(1, spool.size());
    }

    @Test
    void aTokenThatIsNotVisibleAsciiFailsWithoutShowingIt(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path dir) throws Exception {

        final String base = start();
        final String secret = "tok-" + java.util.UUID.randomUUID();
        final java.nio.file.Path file = dir.resolve("token");
        final List<byte[]> contents = List.of((secret + "\nsecond-line").getBytes(StandardCharsets.UTF_8),
                (secret + "\u0007x").getBytes(StandardCharsets.UTF_8), (secret + "\u00e9").getBytes(StandardCharsets.UTF_8),
                (secret + " x").getBytes(StandardCharsets.UTF_8), concat(secret.getBytes(StandardCharsets.UTF_8), new byte[]{(byte) 0xff}));
        for (final byte[] content : contents) {
            java.nio.file.Files.write(file, content);
            final IOException e = assertThrows(IOException.class, () -> UsageEmitter.http(base, file).send("{}"));
            assertEquals(UsageHttpTransport.INVALID_TOKEN, e.getMessage());
            for (Throwable c = e; c != null; c = c.getCause()) {
                assertFalse(String.valueOf(c.getMessage()).contains(secret), "no message of the chain holds the token");
            }
        }
        assertEquals(0, requests.get(), "nothing was sent");
    }

    static byte[] concat(final byte[] a, final byte[] b) {

        final byte[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    @Test
    void retryAfterReadsPlainSecondsOnly() {

        assertEquals(7_000, UsageHttpTransport.retryAfter(" 7 "));
        assertEquals(0, UsageHttpTransport.retryAfter("0"));
        assertEquals(999_999_999_000L, UsageHttpTransport.retryAfter("999999999"));
        for (final String value : new String[]{null, "", "  ", "1234567890", "+5", "5s"}) {
            assertEquals(UsageEmitter.Reply.NO_RETRY_AFTER, UsageHttpTransport.retryAfter(value), String.valueOf(value));
        }
    }

    @Test
    void codeOfReadsAPlainCodeFieldOutsideStrings() {

        assertEquals("late-batch-partial", UsageHttpTransport.codeOf("{ \"code\" : \"late-batch-partial\" }".getBytes(StandardCharsets.UTF_8)));
        for (final String body : new String[]{"{\"error\":\"x\"}", "{\"code\":\"two words\"}", "{\"code\":42}",
                "{\"error\":\"see \\\"code\\\":\\\"x\\\"\"}", "{\"code\":\"" + "a".repeat(65) + "\"}"}) {
            assertNull(UsageHttpTransport.codeOf(body.getBytes(StandardCharsets.UTF_8)), body);
        }
        assertNull(UsageHttpTransport.codeOf(null));
        assertNull(UsageHttpTransport.codeOf(new byte[0]));
    }

    @Test
    void millisIsAtLeastOneAndNeverOverflows() {

        assertEquals(1, UsageHttpTransport.millis(Duration.ZERO));
        assertEquals(60_000, UsageHttpTransport.millis(UsageEmitter.SEND_TIMEOUT));
        assertEquals(Long.MAX_VALUE, UsageHttpTransport.millis(Duration.ofSeconds(Long.MAX_VALUE)));
    }

    /**
     * A subscription that counts requests and cancellations.
     *
     * @author David CABILLIC
     */
    static final class Counting implements Flow.Subscription {

        int requested;

        boolean cancelled;

        @Override
        public void request(final long n) {

            requested++;
        }

        @Override
        public void cancel() {

            cancelled = true;
        }
    }

    static ByteBuffer bytes(final String s) {

        return ByteBuffer.wrap(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void theCappedBodyKeepsItsFirstBytesThenCancels() throws Exception {

        final UsageHttpTransport.Capped capped = new UsageHttpTransport.Capped(4);
        final Counting s = new Counting();
        capped.onSubscribe(s);
        capped.onNext(List.of(bytes("ab")));
        assertFalse(s.cancelled);
        assertEquals(2, s.requested);
        capped.onNext(List.of(bytes("cd"), bytes("ef")));
        assertTrue(s.cancelled);
        assertArrayEquals("abcd".getBytes(StandardCharsets.UTF_8), capped.getBody().toCompletableFuture().get());
    }

    @Test
    void aSecondSubscriptionIsCancelled() {

        final UsageHttpTransport.Capped capped = new UsageHttpTransport.Capped(4);
        final Counting first = new Counting();
        final Counting second = new Counting();
        capped.onSubscribe(first);
        capped.onSubscribe(second);
        assertTrue(second.cancelled);
        assertEquals(0, second.requested);
        assertFalse(first.cancelled);
    }

    @Test
    void aBodyCutShortGivesWhatCame() throws Exception {

        final UsageHttpTransport.Capped capped = new UsageHttpTransport.Capped(4);
        capped.onSubscribe(new Counting());
        capped.onNext(List.of(bytes("ab")));
        capped.onError(new IOException("connection reset"));
        assertArrayEquals("ab".getBytes(StandardCharsets.UTF_8), capped.getBody().toCompletableFuture().get());
        final UsageHttpTransport.Capped whole = new UsageHttpTransport.Capped(4);
        whole.onSubscribe(new Counting());
        whole.onNext(List.of(bytes("a")));
        whole.onComplete();
        assertArrayEquals("a".getBytes(StandardCharsets.UTF_8), whole.getBody().toCompletableFuture().get());
    }
}
