package io.gluonify.plasma.services.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * An exchange bounded in time and size: the deadline covers the body, a cut answer is never returned, the connection is released in every branch, and no
 * exception carries what the caller put in a header or an address. The bodies are held until the client leaves, so a deadline that did not work would fail on the
 * time limit of the test, never by a narrow margin.
 *
 * @author David CABILLIC
 */
@Timeout(60)
class BoundedExchangeTest {

    private static final String OK = "HTTP/1.1 200 OK\r\n";
    private static final String TEN = OK + "Content-Length: 10\r\n\r\n";
    private static final String CHUNKED = OK + "Transfer-Encoding: chunked\r\n\r\n";
    private static final Duration SHORT = Duration.ofMillis(400);
    /** For a test that needs the headers in time: they come at once, except on a loaded machine. */
    private static final Duration AFTER_HEADERS = Duration.ofSeconds(2);
    private static final Duration LONG = Duration.ofSeconds(30);
    private static final URI NOWHERE = URI.create("http://127.0.0.1/");
    private static final String SECRET = "s3cr3t-value";

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private static HttpRequest request(final RawServer server, final Duration limit) throws IOException {

        return BoundedExchange.request("the test address", server.address()).timeout(limit).build();
    }

    private static String trace(final Throwable e) {

        final StringWriter out = new StringWriter();
        e.printStackTrace(new PrintWriter(out));
        return out.toString();
    }

    // --- the whole answer

    @Test
    void anAnswerWithinItsBoundsKeepsItsStatusHeadersAndBody() throws Exception {

        try (RawServer server = new RawServer("HTTP/1.1 404 Not Found\r\nX-Reason: gone\r\nContent-Length: 10\r\n\r\n0123456789", RawServer.Then.CLOSE)) {
            final HttpResponse<String> answer = BoundedExchange.send(client, request(server, LONG), BodyHandlers.ofString(), 10);
            assertEquals(404, answer.statusCode());
            assertEquals("gone", answer.headers().firstValue("X-Reason").orElseThrow());
            assertEquals("0123456789", answer.body(), "exactly the bound passes");
        }
    }

    @RepeatedTest(5)
    void aBodyThatStallsEndsAtTheDeadlineAndReleasesTheConnection() throws Exception {

        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.STALL)) {
            final HttpRequest request = request(server, SHORT);
            final HttpResponse.BodyHandler<String> handler = BodyHandlers.ofString();
            assertThrows(HttpTimeoutException.class, () -> BoundedExchange.send(client, request, handler, 100));
            assertTrue(server.released(1));
        }
    }

    @RepeatedTest(5)
    void aBodyThatTricklesEndsAtTheDeadlineAndReleasesTheConnection() throws Exception {

        try (RawServer server = new RawServer(OK + "\r\n", RawServer.Then.TRICKLE)) {
            final HttpRequest request = request(server, SHORT);
            final HttpResponse.BodyHandler<byte[]> handler = BodyHandlers.ofByteArray();
            assertThrows(HttpTimeoutException.class, () -> BoundedExchange.send(client, request, handler, 1_000_000));
            assertTrue(server.released(1));
        }
    }

    @Test
    void headersThatDoNotComeEndAtTheSameDeadline() throws Exception {

        try (RawServer server = new RawServer("", RawServer.Then.STALL)) {
            final HttpRequest request = request(server, SHORT);
            final HttpResponse.BodyHandler<String> handler = BodyHandlers.ofString();
            assertThrows(HttpTimeoutException.class, () -> BoundedExchange.send(client, request, handler, 100));
            assertTrue(server.released(1));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {OK + "Content-Length: 11\r\n\r\n01234567890", CHUNKED + "6\r\n012345\r\n5\r\n67890\r\n"})
    void anAnswerOverTheSizeIsAnErrorWithItsStatusAndReleasesTheConnection(final String answer) throws Exception {

        try (RawServer server = new RawServer(answer, RawServer.Then.STALL)) {
            final HttpRequest request = request(server, LONG);
            final HttpResponse.BodyHandler<String> handler = BodyHandlers.ofString();
            final AnswerTooLargeException e = assertThrows(AnswerTooLargeException.class,
                    () -> BoundedExchange.send(client, request, handler, 10));
            assertEquals(200, e.status());
            assertEquals("response larger than 10 bytes", e.getMessage());
            assertTrue(server.released(1));
        }
    }

    @Test
    void aBrokenBodyIsAnIoErrorAndNotACutAnswer() throws Exception {

        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.CLOSE)) {
            final HttpRequest request = request(server, LONG);
            final HttpResponse.BodyHandler<String> handler = BodyHandlers.ofString();
            final IOException e = assertThrows(IOException.class, () -> BoundedExchange.send(client, request, handler, 100));
            assertFalse(e instanceof HttpTimeoutException || e instanceof AnswerTooLargeException, trace(e));
        }
    }

    @Test
    void anInterruptedCallReleasesTheConnection() throws Exception {

        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.STALL)) {
            final Throwable thrown = interrupted(server.received(), () -> BoundedExchange.send(client, request(server, LONG), BodyHandlers.ofString(), 100));
            assertEquals(InterruptedException.class, thrown.getClass());
            assertTrue(server.released(1));
        }
    }

    /** What a call throws when its thread is interrupted while it waits. */
    private static Throwable interrupted(final CountDownLatch waiting, final Callable<?> call) throws InterruptedException {

        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final Thread caller = new Thread(() -> {
            try {
                call.call();
            }
            catch (final Exception e) {
                thrown.set(e);
            }
        });
        caller.start();
        assertTrue(waiting.await(20, TimeUnit.SECONDS));
        caller.interrupt();
        caller.join(20_000);
        assertFalse(caller.isAlive());
        return thrown.get();
    }

    @RepeatedTest(5)
    void aHundredStalledAnswersEndTogetherWithoutAThreadEach() throws Exception {

        final ExecutorService callers = Executors.newFixedThreadPool(100);
        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.STALL)) {
            final HttpRequest request = request(server, Duration.ofSeconds(2));
            final List<Future<?>> calls = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                calls.add(callers.submit(() -> readAll(request)));
            }
            for (final Future<?> call : calls) {
                final ExecutionException e = assertThrows(ExecutionException.class, call::get);
                assertTrue(e.getCause() instanceof HttpTimeoutException, trace(e));
            }
            assertTrue(server.released(100));
            final long timers = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().toLowerCase(Locale.ROOT).contains("delayscheduler")).count();
            assertTrue(timers <= 1, "one timer thread for every read: " + timers);
        }
        finally {
            callers.shutdownNow();
        }
    }

    /** Reads a stalled answer as a stream: the variant that needs a timer. */
    private byte[] readAll(final HttpRequest request) throws IOException, InterruptedException {

        final long started = System.nanoTime();
        return BoundedExchange.read(request, client.send(request, BodyHandlers.ofInputStream()), started, InputStream::readAllBytes);
    }

    @Test
    void theFailureOfTheCallersOwnHandlerKeepsItsCause() throws Exception {

        final IllegalStateException own = new IllegalStateException("not the expected document");
        try (RawServer server = new RawServer(TEN + "0123456789", RawServer.Then.CLOSE)) {
            final HttpRequest request = request(server, LONG);
            final HttpResponse.BodyHandler<String> failing = info -> HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.ofByteArray(), b -> {
                throw own;
            });
            final IOException e = assertThrows(IOException.class, () -> BoundedExchange.send(client, request, failing, 100));
            assertSame(own, e.getCause());
            assertEquals("the call failed (IllegalStateException)", e.getMessage());
        }
    }

    @Test
    void aHandlerThatEndsBeforeTheBodyIsLeftAlone() throws Exception {

        try (RawServer server = new RawServer(TEN + "0123456789", RawServer.Then.CLOSE)) {
            final HttpResponse<Void> answer = BoundedExchange.send(client, request(server, LONG), BodyHandlers.discarding(), 10);
            assertEquals(200, answer.statusCode());
            assertNull(answer.body());
        }
    }

    @Test
    void aStreamingHandlerIsRefusedSinceNothingWouldBoundItsBody() throws Exception {

        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.STALL)) {
            final HttpRequest request = request(server, LONG);
            final HttpResponse.BodyHandler<InputStream> bytes = BodyHandlers.ofInputStream();
            final HttpResponse.BodyHandler<Stream<String>> lines = BodyHandlers.ofLines();
            assertThrows(IllegalArgumentException.class, () -> BoundedExchange.send(client, request, bytes, 100));
            final HttpResponse.BodyHandler<Flow.Publisher<List<ByteBuffer>>> publisher = BodyHandlers.ofPublisher();
            assertThrows(IllegalArgumentException.class, () -> BoundedExchange.send(client, request, lines, 100));
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> BoundedExchange.send(client, request, publisher, 100));
            assertTrue(e.getMessage().contains("ofPublisher"), e.getMessage());
            assertTrue(server.released(3));
        }
    }

    @Test
    void aPublisherThatGoesOnAfterItsCancellationIsRefusedAllTheSame() throws Exception {

        final AtomicInteger cancelled = new AtomicInteger();
        final Flow.Publisher<String> stubborn = subscriber -> {
            subscriber.onSubscribe(new Flow.Subscription() {

                @Override
                public void request(final long n) {
                    // sends whatever is asked for
                }

                @Override
                public void cancel() {

                    cancelled.incrementAndGet();
                }
            });
            subscriber.onNext("late");
            subscriber.onError(new IOException("late"));
            subscriber.onComplete();
        };
        try (RawServer server = new RawServer(TEN + "0123456789", RawServer.Then.CLOSE)) {
            final HttpRequest request = request(server, LONG);
            final HttpResponse.BodyHandler<Flow.Publisher<String>> handler = info -> HttpResponse.BodySubscribers.replacing(stubborn);
            assertThrows(IllegalArgumentException.class, () -> BoundedExchange.send(client, request, handler, 100));
            assertEquals(1, cancelled.get());
        }
    }

    @Test
    void aRequestWithoutATimeoutAndANegativeSizeAreMistakesOfTheCaller() throws Exception {

        final HttpRequest endless = BoundedExchange.request("x", "http://127.0.0.1:1/").build();
        final HttpResponse.BodyHandler<String> text = BodyHandlers.ofString();
        assertThrows(IllegalArgumentException.class, () -> BoundedExchange.send(client, endless, text, 1));
        final HttpRequest bounded = BoundedExchange.request("x", "http://127.0.0.1:1/").timeout(LONG).build();
        assertThrows(IllegalArgumentException.class, () -> BoundedExchange.send(client, bounded, text, -1));
    }

    @Test
    void aTimeoutBeyondWhatNanosecondsCountIsNoTimeoutAtAll() throws Exception {

        try (RawServer server = new RawServer(TEN + "0123456789", RawServer.Then.CLOSE)) {
            final HttpRequest request = request(server, Duration.ofDays(200_000));
            assertEquals("0123456789", BoundedExchange.send(client, request, BodyHandlers.ofString(), 10).body());
        }
    }

    // --- the whole answer, by the client's own send

    @Test
    void theSameAnswerComesThroughTheSendOfTheClient() throws Exception {

        try (RawServer server = new RawServer("HTTP/1.1 404 Not Found\r\nContent-Length: 10\r\n\r\n0123456789", RawServer.Then.CLOSE)) {
            final HttpResponse<String> answer = BoundedExchange.sendThrough(client, request(server, LONG), BodyHandlers.ofString(), 10);
            assertEquals(404, answer.statusCode());
            assertEquals("0123456789", answer.body());
        }
    }

    @RepeatedTest(5)
    void aBodyThatStallsEndsAtTheDeadlineThroughTheSendOfTheClientToo() throws Exception {

        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.STALL)) {
            final HttpRequest request = request(server, SHORT);
            final HttpResponse.BodyHandler<String> handler = BodyHandlers.ofString();
            assertThrows(HttpTimeoutException.class, () -> BoundedExchange.sendThrough(client, request, handler, 100));
            assertTrue(server.released(1));
        }
    }

    @Test
    void anAnswerOverTheSizeThroughTheSendOfTheClientKeepsItsStatus() throws Exception {

        try (RawServer server = new RawServer("HTTP/1.1 502 Bad Gateway\r\n\r\n01234567890", RawServer.Then.STALL)) {
            final HttpRequest request = request(server, LONG);
            final HttpResponse.BodyHandler<String> handler = BodyHandlers.ofString();
            final AnswerTooLargeException e = assertThrows(AnswerTooLargeException.class, () -> BoundedExchange.sendThrough(client, request, handler, 10));
            assertEquals(502, e.status());
            assertTrue(server.released(1));
        }
    }

    @Test
    void anInterruptedCallThroughTheSendOfTheClientReleasesTheConnection() throws Exception {

        final CountDownLatch receiving = new CountDownLatch(1);
        final HttpResponse.BodyHandler<String> handler = info -> {
            receiving.countDown();
            return HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
        };
        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.STALL)) {
            final Throwable thrown = interrupted(receiving, () -> BoundedExchange.sendThrough(client, request(server, LONG), handler, 100));
            assertEquals(InterruptedException.class, thrown.getClass());
            assertTrue(server.released(1));
        }
    }

    @Test
    void whatIsRefusedIsRefusedThroughTheSendOfTheClientToo() throws Exception {

        final HttpClient following = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.ALWAYS).build();
        final HttpResponse.BodyHandler<String> text = BodyHandlers.ofString();
        final HttpResponse.BodyHandler<InputStream> stream = BodyHandlers.ofInputStream();
        try (RawServer server = new RawServer("HTTP/1.1 302 Found\r\nLocation: http://internal.host/a b?sig=" + SECRET + "\r\nContent-Length: 0\r\n\r\n", RawServer.Then.CLOSE)) {
            final HttpRequest request = request(server, LONG);
            final IOException e = assertThrows(IOException.class, () -> BoundedExchange.sendThrough(following, request, text, 100));
            assertFalse(trace(e).contains(SECRET), trace(e));
            assertThrows(IllegalArgumentException.class, () -> BoundedExchange.sendThrough(client, request, stream, 100));
            assertThrows(IllegalArgumentException.class, () -> BoundedExchange.sendThrough(client, request, text, -1));
        }
    }

    // --- the body as a stream

    @Test
    void aReaderGetsWhatItNeedsAndTheRestIsAbandoned() throws Exception {

        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.STALL)) {
            final long started = System.nanoTime();
            final HttpRequest request = request(server, LONG);
            final HttpResponse<InputStream> answer = client.send(request, BodyHandlers.ofInputStream());
            assertArrayEquals(new byte[] {'0', '1'}, BoundedExchange.read(request, answer, started, in -> in.readNBytes(2)));
            assertTrue(server.released(1));
        }
    }

    @ParameterizedTest
    @EnumSource(value = RawServer.Then.class, names = {"STALL", "TRICKLE"})
    void aStreamThatDoesNotEndIsCutAtTheDeadline(final RawServer.Then then) throws Exception {

        try (RawServer server = new RawServer(OK + "\r\n0", then)) {
            final long started = System.nanoTime();
            final HttpRequest request = request(server, AFTER_HEADERS);
            final HttpResponse<InputStream> answer = client.send(request, BodyHandlers.ofInputStream());
            assertThrows(HttpTimeoutException.class, () -> BoundedExchange.read(request, answer, started, InputStream::readAllBytes));
            assertTrue(server.released(1));
        }
    }

    @Test
    void aReaderThatHidesTheCutStillGetsTheDeadline() throws Exception {

        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.STALL)) {
            final long started = System.nanoTime();
            final HttpRequest request = request(server, AFTER_HEADERS);
            final HttpResponse<InputStream> answer = client.send(request, BodyHandlers.ofInputStream());
            final BoundedExchange.BodyReader<Integer> hiding = in -> {
                try {
                    return in.readAllBytes().length;
                }
                catch (final IOException e) {
                    return -1;
                }
            };
            assertThrows(HttpTimeoutException.class, () -> BoundedExchange.read(request, answer, started, hiding));
        }
    }

    @Test
    void aReaderThatWrapsTheCutInItsOwnExceptionStillGetsTheDeadline() throws Exception {

        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.STALL)) {
            final long started = System.nanoTime();
            final HttpRequest request = request(server, AFTER_HEADERS);
            final HttpResponse<InputStream> answer = client.send(request, BodyHandlers.ofInputStream());
            final BoundedExchange.BodyReader<byte[]> wrapping = in -> {
                try {
                    return in.readAllBytes();
                }
                catch (final IOException e) {
                    throw new IllegalStateException("a parser's own exception", e);
                }
            };
            assertThrows(HttpTimeoutException.class, () -> BoundedExchange.read(request, answer, started, wrapping));
        }
    }

    @Test
    void theFailureOfTheReaderIsItsOwnAndReleasesTheConnection() throws Exception {

        final IllegalStateException own = new IllegalStateException("not a picture");
        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.STALL)) {
            final long started = System.nanoTime();
            final HttpRequest request = request(server, LONG);
            final HttpResponse<InputStream> answer = client.send(request, BodyHandlers.ofInputStream());
            assertSame(own, assertThrows(IllegalStateException.class, () -> BoundedExchange.read(request, answer, started, in -> {
                throw own;
            })));
            assertTrue(server.released(1));
        }
    }

    @Test
    void anInterruptedReadIsAnInterruptionLikeAnInterruptedCall() throws Exception {

        final CountDownLatch reading = new CountDownLatch(1);
        try (RawServer server = new RawServer(TEN + "012", RawServer.Then.STALL)) {
            final long started = System.nanoTime();
            final HttpRequest request = request(server, LONG);
            final HttpResponse<InputStream> answer = client.send(request, BodyHandlers.ofInputStream());
            final Throwable thrown = interrupted(reading, () -> BoundedExchange.read(request, answer, started, in -> {
                reading.countDown();
                return in.readAllBytes();
            }));
            assertEquals(InterruptedException.class, thrown.getClass());
            assertTrue(server.released(1));
        }
    }

    @Test
    void aStreamThatCannotBeClosedIsAnIoErrorAndNotADeadline() {

        final HttpRequest request = HttpRequest.newBuilder(NOWHERE).timeout(LONG).build();
        final IOException broken = new IOException("close");
        final HttpResponse<InputStream> answer = new Received(new InputStream() {

            @Override
            public int read() {

                return -1;
            }

            @Override
            public void close() throws IOException {

                throw broken;
            }
        });
        final long started = System.nanoTime();
        assertSame(broken, assertThrows(IOException.class, () -> BoundedExchange.read(request, answer, started, InputStream::readAllBytes)));
    }

    @Test
    void aDeadlineIsReportedEvenIfTheLateStreamCannotBeClosed() {

        final HttpRequest request = HttpRequest.newBuilder(NOWHERE).timeout(Duration.ofMillis(50)).build();
        final CountDownLatch cut = new CountDownLatch(1);
        final HttpResponse<InputStream> answer = new Received(new InputStream() {

            @Override
            public int read() throws IOException {

                try {
                    cut.await();
                }
                catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IOException("closed");
            }

            @Override
            public void close() throws IOException {

                cut.countDown();
                throw new IOException("close");
            }
        });
        final long started = System.nanoTime();
        assertThrows(HttpTimeoutException.class, () -> BoundedExchange.read(request, answer, started, InputStream::read));
    }

    @Test
    void aBodyThatIsThereAfterTheDeadlineIsNotReturned() {

        final HttpRequest request = HttpRequest.newBuilder(NOWHERE).timeout(Duration.ofSeconds(1)).build();
        final long started = System.nanoTime() - Duration.ofMinutes(1).toNanos();
        for (int i = 0; i < 2000; i++) {
            final HttpResponse<InputStream> answer = new Received(InputStream.nullInputStream());
            assertThrows(HttpTimeoutException.class, () -> BoundedExchange.read(request, answer, started, InputStream::readAllBytes));
        }
    }

    /** An answer already received, with the body of the test. */
    private record Received(InputStream body) implements HttpResponse<InputStream> {

        @Override
        public int statusCode() {

            return 200;
        }

        @Override
        public HttpRequest request() {

            return null; // as a client written by hand may do
        }

        @Override
        public Optional<HttpResponse<InputStream>> previousResponse() {

            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {

            return HttpHeaders.of(Map.of(), (name, value) -> true);
        }

        @Override
        public Optional<SSLSession> sslSession() {

            return Optional.empty();
        }

        @Override
        public URI uri() {

            return NOWHERE;
        }

        @Override
        public HttpClient.Version version() {

            return HttpClient.Version.HTTP_1_1;
        }
    }

    @Test
    void whatStillArrivesAfterTheSizeIsExceededIsIgnored() {

        final AtomicReference<AnswerTooLargeException> refused = new AtomicReference<>();
        final HttpResponse.BodySubscriber<String> body = new BoundedExchange.Limited<>(HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8),
                new AnswerTooLargeException(502, 2), 2, refused);
        final AtomicInteger cancelled = new AtomicInteger();
        body.onSubscribe(new Flow.Subscription() {

            @Override
            public void request(final long n) {
                // the test sends what it wants
            }

            @Override
            public void cancel() {

                assertEquals(502, refused.get().status(), "recorded before the cancellation, which fails an HTTP/2 exchange at once");
                cancelled.incrementAndGet();
            }
        });
        final List<ByteBuffer> three = List.of(ByteBuffer.wrap(new byte[2]), ByteBuffer.wrap(new byte[1]));
        body.onNext(three);
        body.onNext(three);
        body.onError(new IOException("late"));
        body.onComplete();
        final CompletableFuture<String> result = body.getBody().toCompletableFuture();
        final AnswerTooLargeException e = (AnswerTooLargeException) assertThrows(CompletionException.class, result::join).getCause();
        assertEquals(502, e.status());
        assertEquals(1, cancelled.get());
    }

    // --- what the JDK refuses, without what it quotes

    @ParameterizedTest
    @ValueSource(strings = {SECRET + "\nX: y", SECRET + "\u0001", SECRET + "\u20ac"})
    void aHeaderThatCannotBeSentIsNamedAndItsValueIsNowhere(final String value) throws Exception {

        final HttpRequest.Builder builder = BoundedExchange.request("x", "http://127.0.0.1:1/");
        final RequestRefusedException e = assertThrows(RequestRefusedException.class, () -> BoundedExchange.header(builder, "Authorization", "Bearer " + value));
        assertEquals("the header Authorization cannot be sent: its name or its value is not valid", e.getMessage());
        assertFalse(trace(e).contains(SECRET), "neither in the message nor in a cause");
    }

    @Test
    void aHeaderNameThatIsNoNameIsNotQuotedEither() throws Exception {

        final HttpRequest.Builder builder = BoundedExchange.request("x", "http://127.0.0.1:1/");
        final RequestRefusedException e = assertThrows(RequestRefusedException.class, () -> BoundedExchange.header(builder, "X\nforged log line", "v"));
        assertEquals("a header cannot be sent: its name is not valid", e.getMessage());
        assertThrows(RequestRefusedException.class, () -> BoundedExchange.header(builder, null, "v"));
        assertThrows(RequestRefusedException.class, () -> BoundedExchange.header(builder, "X-Empty", null));
    }

    @Test
    void aGoodHeaderIsSent() throws Exception {

        try (RawServer server = new RawServer(TEN + "0123456789", RawServer.Then.CLOSE)) {
            final HttpRequest.Builder builder = BoundedExchange.request("x", server.address()).timeout(LONG);
            BoundedExchange.send(client, BoundedExchange.header(builder, "X-Token", SECRET).build(), BodyHandlers.discarding(), 10);
            assertTrue(server.requests().get(0).contains("X-Token: " + SECRET));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://internal.host/a b?token=" + SECRET, "ftp://internal.host/?token=" + SECRET, "/relative?token=" + SECRET,
        "http:///no-host?token=" + SECRET, "http://internal.host:port/?token=" + SECRET, ""})
    void anAddressThatCannotBeCalledIsNamedByItsSettingOnly(final String address) {

        final RequestRefusedException e = assertThrows(RequestRefusedException.class, () -> BoundedExchange.request("gluonify.x.url", address));
        assertEquals("gluonify.x.url is not a valid http or https address", e.getMessage());
        assertFalse(trace(e).contains(SECRET) || trace(e).contains("internal.host"), "neither in the message nor in a cause");
    }

    @Test
    void noAddressAtAllIsRefusedTheSameWay() {

        assertThrows(RequestRefusedException.class, () -> BoundedExchange.request("gluonify.x.url", null));
    }

    @Test
    void anInvalidRedirectionDoesNotCarryItsAddress() throws Exception {

        final HttpClient following = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.ALWAYS).build();
        try (RawServer server = new RawServer("HTTP/1.1 302 Found\r\nLocation: http://internal.host/a b?sig=" + SECRET + "\r\nContent-Length: 0\r\n\r\n", RawServer.Then.CLOSE)) {
            final HttpRequest request = request(server, LONG);
            final HttpResponse.BodyHandler<String> handler = BodyHandlers.ofString();
            final IOException e = assertThrows(IOException.class, () -> BoundedExchange.send(following, request, handler, 100));
            assertFalse(trace(e).contains(SECRET), trace(e));
        }
    }

    @Test
    void aRefusedConnectionIsAnIoError() throws Exception {

        final String address;
        try (RawServer server = new RawServer("", RawServer.Then.CLOSE)) {
            address = server.address();
        }
        final HttpRequest request = BoundedExchange.request("x", address).timeout(LONG).build();
        final HttpResponse.BodyHandler<String> handler = BodyHandlers.ofString();
        assertThrows(ConnectException.class, () -> BoundedExchange.send(client, request, handler, 100));
    }

    @Test
    void theCausesOfTheClientAreUnwrapped() {

        final IOException io = new IOException("reset");
        assertSame(io, BoundedExchange.failure(new CompletionException(io)));
        assertNull(BoundedExchange.failure(new IllegalArgumentException(SECRET)).getCause());
        final NumberFormatException own = new NumberFormatException("not a count");
        assertSame(own, BoundedExchange.failure(new CompletionException(own)).getCause(), "the JDK refuses a redirection with the exact class only");
        assertSame(io, BoundedExchange.failure(new UncheckedIOException(io)));
        final CompletionException bare = new CompletionException("no cause", null);
        assertSame(bare, BoundedExchange.failure(bare).getCause());
    }

    @Test
    void aFailureWithoutACauseIsUnknownAndNeverSaidNotDone() {

        final IOException e = BoundedExchange.failure(null);
        assertEquals("the call failed for an unknown reason: the request may have been carried out", e.getMessage());
        assertEquals(IOException.class, e.getClass(), "neither a refusal nor a deadline");
    }

    @Test
    void aRefusedRedirectionIsRecognisedBehindAnyWrapper() {

        final IllegalArgumentException jdk = new IllegalArgumentException("http://internal.host/?sig=" + SECRET);
        final Throwable completion = new IOException(new CompletionException(new IOException(jdk)));
        final Throwable unchecked = new IOException(new UncheckedIOException(new IOException(jdk)));
        for (final Throwable failure : List.of(completion, unchecked)) {
            assertFalse(trace(BoundedExchange.failure(failure)).contains(SECRET));
        }
    }

    @Test
    void aFakeClientThatIgnoresTheHandlerIsToldWhatToDo() throws Exception {

        final HttpResponse.BodyHandler<InputStream> stream = BodyHandlers.ofInputStream();
        try (RawServer server = new RawServer(TEN + "0123456789", RawServer.Then.CLOSE)) {
            final HttpRequest request = request(server, LONG);
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> BoundedExchange.sendThrough(client, request, stream, 100));
            assertTrue(e.getMessage().contains("a fake client must answer with the body of the handler it is given"), e.getMessage());
        }
    }
}
