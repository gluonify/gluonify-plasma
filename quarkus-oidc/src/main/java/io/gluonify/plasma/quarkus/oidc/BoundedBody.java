package io.gluonify.plasma.quarkus.oidc;

import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.WriteStream;
import io.vertx.ext.web.codec.BodyCodec;
import io.vertx.ext.web.codec.spi.BodyStream;
import java.time.Duration;

/**
 * A response body kept in memory, refused when it is not complete in time or over a size: the time-outs of a Vert.x request end with the response's headers.
 * The pieces written stay unconfirmed until the end of the body, so that the timer can still fail them, which resets the request. A server that sends the
 * headers and not one byte of the body escapes it: Vert.x gives the body's receiver nothing to fail before the first piece.
 *
 * @author David CABILLIC
 */
final class BoundedBody implements BodyCodec<Buffer> {

    /** Largest answer accepted, 256 KiB: a set of keys or a discovery document is a few kilobytes. */
    static final int MAX_BYTES = 256 * 1024;

    private final Vertx vertx;

    private final Duration budget;

    private final Runnable ended;

    /**
     * A bounded body.
     *
     * @param vertx  Gives the timer
     * @param budget Time to receive the body, from the response's headers
     * @param ended  Called when the body is complete or lost
     */
    BoundedBody(final Vertx vertx, final Duration budget, final Runnable ended) {

        this.vertx = vertx;
        this.budget = budget;
        this.ended = ended;
    }

    @Override
    public BodyStream<Buffer> stream() throws Exception {

        return new Bounded(BodyCodec.buffer().stream());
    }

    /** The stream of Vert.x, every piece confirmed at the end only. */
    private final class Bounded implements BodyStream<Buffer> {

        private final BodyStream<Buffer> delegate;

        private final Promise<Void> complete = Promise.promise();

        private final long timer;

        private long received;

        private Bounded(final BodyStream<Buffer> delegate) {

            this.delegate = delegate;
            this.timer = vertx.setTimer(Math.max(1, budget.toMillis()), id -> complete.tryFail(new KeyReadException("the provider's answer is not complete in time")));
        }

        @Override
        public Future<Void> write(final Buffer data) {

            received += data.length();
            if (received > MAX_BYTES) {
                complete.tryFail(new KeyReadException("the provider's answer is over " + MAX_BYTES + " bytes"));
            }
            else {
                delegate.write(data);
            }
            return complete.future();
        }

        /** Called at the end of the body, and after a failure as well. */
        @Override
        public Future<Void> end() {

            vertx.cancelTimer(timer);
            complete.tryComplete();
            ended.run();
            return delegate.end();
        }

        @Override
        public Future<Buffer> result() {

            return delegate.result();
        }

        @Override
        public void handle(final Throwable failure) {

            delegate.handle(failure);
        }

        @Override
        public WriteStream<Buffer> exceptionHandler(final Handler<Throwable> handler) {

            delegate.exceptionHandler(handler);
            return this;
        }

        @Override
        public WriteStream<Buffer> setWriteQueueMaxSize(final int maxSize) {

            delegate.setWriteQueueMaxSize(maxSize);
            return this;
        }

        @Override
        public boolean writeQueueFull() {

            return delegate.writeQueueFull();
        }

        @Override
        public WriteStream<Buffer> drainHandler(final Handler<Void> handler) {

            delegate.drainHandler(handler);
            return this;
        }
    }
}
