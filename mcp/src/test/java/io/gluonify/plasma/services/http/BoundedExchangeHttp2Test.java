package io.gluonify.plasma.services.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link BoundedExchange} over HTTP/2, the version the JDK's client asks for when nobody sets one: cancelling a stream there fails the whole exchange at once,
 * before the body can tell why. Here because this module has a server that speaks HTTP/2 (Vert.x) on its classpath, and {@code services} has no dependency.
 *
 * @author David CABILLIC
 */
@Timeout(120)
class BoundedExchangeHttp2Test {

    /** The order of the two failures is a race: one call proves nothing. */
    private static final int CALLS = 200;

    private static final int BODY = 100_000;

    private static Vertx vertx;
    private static HttpServer server;

    private final HttpClient client = HttpClient.newHttpClient();

    /** A server that answers the status of its path with a body of {@link #BODY} bytes. */
    @BeforeAll
    static void start() throws Exception {

        vertx = Vertx.vertx();
        server = vertx.createHttpServer().requestHandler(
                request -> request.response().setStatusCode(Integer.parseInt(request.path().substring(1))).end(Buffer.buffer(new byte[BODY])));
        server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stop() throws Exception {

        vertx.close().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    private static HttpRequest request(final int status) throws IOException {

        return BoundedExchange.request("the test address", "http://127.0.0.1:" + server.actualPort() + "/" + status).timeout(Duration.ofSeconds(30)).build();
    }

    private void tooLarge(final int status, final HttpResponse.BodyHandler<?> handler) throws IOException {

        final HttpRequest request = request(status);
        for (int i = 0; i < CALLS; i++) {
            final AnswerTooLargeException e = assertThrows(AnswerTooLargeException.class, () -> BoundedExchange.send(client, request, handler, 10));
            assertEquals(status, e.status());
            final AnswerTooLargeException through = assertThrows(AnswerTooLargeException.class, () -> BoundedExchange.sendThrough(client, request, handler, 10));
            assertEquals(status, through.status());
        }
    }

    @Test
    void aBodyOverTheSizeIsAlwaysReportedAsSuch() throws Exception {

        tooLarge(200, BodyHandlers.ofString());
    }

    @Test
    void anErrorPageOverTheSizeAlwaysKeepsItsStatus() throws Exception {

        tooLarge(404, BodyHandlers.ofByteArray());
    }

    @Test
    void theStatusAloneIsAlwaysRead() throws Exception {

        final HttpRequest request = request(404);
        for (int i = 0; i < CALLS; i++) {
            final HttpResponse<Void> answer = BoundedExchange.send(client, request, BodyHandlers.discarding(), Long.MAX_VALUE);
            assertEquals(404, answer.statusCode());
            assertEquals(HttpClient.Version.HTTP_2, answer.version(), "otherwise this test proves nothing");
        }
    }

    @Test
    void theBeginningOfABodyIsAlwaysReadWithItsStatus() throws Exception {

        final HttpRequest request = request(502);
        for (int i = 0; i < CALLS; i++) {
            final long started = System.nanoTime();
            final HttpResponse<InputStream> answer = client.send(request, BodyHandlers.ofInputStream());
            assertEquals(502, answer.statusCode());
            assertArrayEquals(new byte[10], BoundedExchange.read(request, answer, started, in -> in.readNBytes(10)));
        }
    }
}
