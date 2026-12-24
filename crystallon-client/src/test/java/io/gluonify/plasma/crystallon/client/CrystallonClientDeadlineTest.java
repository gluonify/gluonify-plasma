package io.gluonify.plasma.crystallon.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The timeout of a call covers the body of the answer: a Crystallon that sends the headers, then stalls, does not hold the caller.
 *
 * @author David CABILLIC
 */
class CrystallonClientDeadlineTest {

    /** Far above the timeout of the calls, far below the time the server holds its answer. */
    private static final Duration PATIENCE = Duration.ofSeconds(15);

    private static final Duration SHORT = Duration.ofMillis(400);
    private static final Duration HOLD = Duration.ofSeconds(60);
    private static final String LATE = "Crystallon did not answer within";
    private static final HttpClient GIVEN = HttpClient.newHttpClient();

    private final CountDownLatch received = new CountDownLatch(1);
    private final CountDownLatch end = new CountDownLatch(1);
    private HttpServer server;

    @AfterEach
    void stop() {

        end.countDown();
        server.stop(0);
    }

    /** A template of a server that announces a length (0: none), sends the beginning of a PDF, then holds; with the client's own HTTP client, or a given one. */
    private TemplateRef stalled(final boolean given, final int status, final long announced, final Duration timeout, final long maxPdfBytes) throws IOException {

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            ex.sendResponseHeaders(status, announced);
            ex.getResponseBody().write("%PDF".getBytes(StandardCharsets.US_ASCII));
            ex.getResponseBody().flush();
            received.countDown();
            try {
                end.await(60, TimeUnit.SECONDS);
            }
            catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        server.start();
        final CrystallonClient.Builder client = CrystallonClient.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).timeout(timeout)
                .maxPdfBytes(maxPdfBytes);
        return (given ? client.httpClient(GIVEN) : client).build().byId("t1");
    }

    private static CrystallonException failure(final TemplateRef template) {

        final Map<String, Object> data = Map.of();
        return assertTimeoutPreemptively(PATIENCE, () -> assertThrows(CrystallonException.class, () -> template.render(data)));
    }

    @RepeatedTest(5)
    void aPdfThatStallsEndsAtTheTimeout() throws Exception {

        final CrystallonException e = failure(stalled(false, 200, 100, SHORT, 1000));
        assertTrue(e.getMessage().startsWith(LATE), e.getMessage());
    }

    @RepeatedTest(5)
    void aPdfThatStallsEndsAtTheTimeoutOfAGivenHttpClientToo() throws Exception {

        final CrystallonException e = failure(stalled(true, 200, 100, SHORT, 1000));
        assertTrue(e.getMessage().startsWith(LATE), e.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"false, 2000", "true, 2000", "false, 0", "true, 0"})
    void aPdfOverTheLimitIsRefusedWithoutWaitingForItsEnd(final boolean given, final long announced) throws Exception {

        final CrystallonException e = failure(stalled(given, 200, announced, HOLD, 3));
        assertEquals("The PDF is larger than the limit of 3 bytes", e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anErrorPageAnnouncedOverItsLimitKeepsItsStatusWithoutWaitingForItsEnd(final boolean given) throws Exception {

        final CrystallonException e = failure(stalled(given, 502, BoundedBody.ERROR_LIMIT + 1, HOLD, 1000));
        assertEquals("Crystallon answered HTTP 502", e.getMessage());
    }

    /** Whether a call has got its headers, or waits for the whole answer at once: an interruption before that proves nothing. */
    private static boolean waitsForTheBody(final Thread caller) {

        return Arrays.stream(caller.getStackTrace()).anyMatch(f -> f.getClassName().endsWith(".BoundedExchange"));
    }

    /**
     * NOT protected by the build, which runs on Java 25: read as a stream, the body passes this test there and fails it on Java 17 only, the target of the SDK,
     * whose stream swallows an interruption. After a change of the way the answer is read, run it by hand on a JDK 17, from the root:
     * {@code mvn -o test -pl .,build-rules,services,sdk,crystallon-client -Djvm=<JDK 17>/bin/java -Dtest=CrystallonClientDeadlineTest
     * -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore} (the last execution, without Jackson, always fails there).
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInterruptedCallEndsAtOnceAndItsThreadStillKnows(final boolean given) throws Exception {

        final TemplateRef template = stalled(given, 200, 100, HOLD, 1000);
        final AtomicReference<String> message = new AtomicReference<>();
        final AtomicBoolean flag = new AtomicBoolean();
        final Thread caller = new Thread(() -> {
            final Map<String, Object> data = Map.of();
            message.set(assertThrows(CrystallonException.class, () -> template.render(data)).getMessage());
            flag.set(Thread.interrupted());
        });
        caller.start();
        assertTrue(received.await(20, TimeUnit.SECONDS));
        assertTimeoutPreemptively(PATIENCE, () -> {
            while (!waitsForTheBody(caller)) {
                Thread.onSpinWait();
            }
        });
        caller.interrupt();
        caller.join(PATIENCE.toMillis());
        assertFalse(caller.isAlive(), "still waiting for the timeout");
        assertEquals("The call to Crystallon was interrupted", message.get());
        assertTrue(flag.get());
    }
}
