package io.gluonify.plasma.crystallon.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/**
 * The timeout of a call covers the body of the answer: a Crystallon that sends the headers, then stalls, does not hold the caller.
 *
 * @author David CABILLIC
 */
class CrystallonClientDeadlineTest {

    /** Far above the timeout of the calls, far below the time the server holds its answer. */
    private static final Duration PATIENCE = Duration.ofSeconds(15);

    private final CountDownLatch end = new CountDownLatch(1);
    private HttpServer server;

    @AfterEach
    void stop() {

        end.countDown();
        server.stop(0);
    }

    /** A template of a server that announces a length, sends the beginning of a PDF, then holds. */
    private TemplateRef stalled(final int status, final long announced, final Duration timeout, final long maxPdfBytes) throws IOException {

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            ex.sendResponseHeaders(status, announced);
            ex.getResponseBody().write("%PDF".getBytes(StandardCharsets.US_ASCII));
            ex.getResponseBody().flush();
            try {
                end.await(60, TimeUnit.SECONDS);
            }
            catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        server.start();
        return CrystallonClient.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).timeout(timeout).maxPdfBytes(maxPdfBytes).build().byId("t1");
    }

    private static CrystallonException failure(final TemplateRef template) {

        final Map<String, Object> data = Map.of();
        return assertTimeoutPreemptively(PATIENCE, () -> assertThrows(CrystallonException.class, () -> template.render(data)));
    }

    @RepeatedTest(5)
    void aPdfThatStallsEndsAtTheTimeout() throws Exception {

        final CrystallonException e = failure(stalled(200, 100, Duration.ofMillis(400), 1000));
        assertTrue(e.getMessage().startsWith("Crystallon did not answer within"), e.getMessage());
    }

    @Test
    void aPdfAnnouncedOverTheLimitIsRefusedWithoutWaitingForItsEnd() throws Exception {

        final CrystallonException e = failure(stalled(200, 2000, Duration.ofSeconds(60), 1000));
        assertEquals("The PDF is larger than the limit of 1000 bytes", e.getMessage());
    }

    @Test
    void anErrorPageAnnouncedOverItsLimitKeepsItsStatusWithoutWaitingForItsEnd() throws Exception {

        final CrystallonException e = failure(stalled(502, BoundedBody.ERROR_LIMIT + 1, Duration.ofSeconds(60), 1000));
        assertEquals("Crystallon answered HTTP 502", e.getMessage());
    }
}
