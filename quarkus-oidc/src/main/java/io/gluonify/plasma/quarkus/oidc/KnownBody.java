package io.gluonify.plasma.quarkus.oidc;

import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.WriteStream;
import io.vertx.ext.web.codec.BodyCodec;
import io.vertx.ext.web.codec.spi.BodyStream;

/**
 * The body Quarkus receives from its own request, a {@code HEAD}: the one {@link ProviderReader} has read before.
 *
 * @param body The body
 * @author David CABILLIC
 */
record KnownBody(Buffer body) implements BodyCodec<Buffer> {

    @Override
    public BodyStream<Buffer> stream() {

        return new Known(body);
    }

    /**
     * A stream that ignores what it is given.
     *
     * @param body The body
     * @author David CABILLIC
     */
    private record Known(Buffer body) implements BodyStream<Buffer> {

        @Override
        public Future<Buffer> result() {

            return Future.succeededFuture(body);
        }

        @Override
        public void handle(final Throwable failure) {

            // The request fails by itself: this body is complete.
        }

        @Override
        public Future<Void> write(final Buffer data) {

            return Future.succeededFuture();
        }

        @Override
        public Future<Void> end() {

            return Future.succeededFuture();
        }

        @Override
        public WriteStream<Buffer> exceptionHandler(final Handler<Throwable> handler) {

            return this;
        }

        @Override
        public WriteStream<Buffer> setWriteQueueMaxSize(final int maxSize) {

            return this;
        }

        @Override
        public boolean writeQueueFull() {

            return false;
        }

        @Override
        public WriteStream<Buffer> drainHandler(final Handler<Void> handler) {

            return this;
        }
    }
}
