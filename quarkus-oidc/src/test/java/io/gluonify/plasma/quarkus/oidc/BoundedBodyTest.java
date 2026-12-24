package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.ext.web.codec.spi.BodyStream;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A body refused when it is not complete in time, or over its size.
 *
 * @author David CABILLIC
 */
class BoundedBodyTest {

    private final Vertx vertx = Vertx.vertx();

    private final AtomicInteger ended = new AtomicInteger();

    @AfterEach
    void close() {

        vertx.close().await();
    }

    private BodyStream<Buffer> stream(final Duration budget) throws Exception {

        return new BoundedBody(vertx, budget, ended::incrementAndGet).stream();
    }

    @Test
    void aBodyInTimeIsGivenWholeAndItsPiecesConfirmedAtTheEnd() throws Exception {

        final BodyStream<Buffer> stream = stream(Duration.ofHours(1));
        final Future<Void> first = stream.write(Buffer.buffer("{\"keys\""));
        stream.write(Buffer.buffer(":[]}"));
        assertFalse(first.isComplete());
        assertEquals(0, ended.get());
        assertTrue(stream.end().succeeded());
        assertEquals(1, ended.get());
        assertTrue(first.succeeded());
        assertEquals("{\"keys\":[]}", stream.result().result().toString());
    }

    @Test
    void aBodyWithoutItsEndIsRefused() throws Exception {

        final Future<Void> piece = stream(Duration.ofNanos(1)).write(Buffer.buffer("{"));
        KeyControl.await(piece::isComplete, "the timer");
        assertTrue(piece.failed());
    }

    @Test
    void aBodyOverTheSizeIsRefused() throws Exception {

        final BodyStream<Buffer> stream = stream(Duration.ofHours(1));
        assertFalse(stream.write(Buffer.buffer(new byte[BoundedBody.MAX_BYTES])).isComplete());
        assertTrue(stream.write(Buffer.buffer(" ")).failed());
    }

    @Test
    void theRestIsTheStreamOfVertx() throws Exception {

        final BodyStream<Buffer> stream = stream(Duration.ofHours(1));
        assertFalse(stream.writeQueueFull());
        assertSame(stream, stream.setWriteQueueMaxSize(1));
        assertSame(stream, stream.drainHandler(v -> { }));
        assertSame(stream, stream.exceptionHandler(e -> { }));
        final IllegalStateException failure = new IllegalStateException("the connection is lost");
        stream.handle(failure);
        assertSame(failure, stream.result().cause());
    }
}
