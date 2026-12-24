package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The usage transport against a server that speaks HTTP/2, whose error body is longer than what is read of it. Here because this module has such a server
 * (Vert.x) on its classpath.
 *
 * @author David CABILLIC
 */
@Timeout(120)
class UsageHttpTransportHttp2Test {

    /** Over HTTP/2 about one status in six was lost: one call proves nothing. */
    private static final int CALLS = 200;

    @Test
    void theStatusOfALongRefusalIsNeverLost() throws Exception {

        final Vertx vertx = Vertx.vertx();
        try {
            final HttpServer server = vertx.createHttpServer().requestHandler(
                    request -> request.response().setStatusCode(422).end(Buffer.buffer(new byte[5 * UsageEmitter.MAX_ERROR_BODY])));
            server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
            final UsageHttpTransport transport = new UsageHttpTransport(URI.create("http://127.0.0.1:" + server.actualPort() + "/"), null, Duration.ofSeconds(30));
            for (int i = 0; i < CALLS; i++) {
                assertEquals(422, transport.send("[]").status());
            }
        }
        finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        }
    }
}
