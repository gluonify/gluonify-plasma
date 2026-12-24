package io.gluonify.plasma.crystallon.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Bounded in-memory response body: a response that is too large is never kept whole (neither announced by {@code Content-Length}, nor
 * sent in chunks); reading stops and the connection is cut. The deadline is the caller's ({@code BoundedExchange}).
 */
final class BoundedBody {
    /** An error body larger than this is ignored (it is not an {@code ErrorBody}). */
    static final long ERROR_LIMIT = 64L * 1024;

    /** The limit of a body whose announced length is already too large: nothing of it is read. */
    private static final long ANNOUNCED_TOO_LARGE = -1;

    /** One byte less than the largest array of the JVM: a larger body does not fit in memory, whatever the limit. */
    private static final int MAX_ARRAY = Integer.MAX_VALUE - 9;

    private static final Body TOO_LARGE = new Body(new byte[0], true);

    /** @param bytes the body (empty if {@code tooLarge}) @param tooLarge the body exceeded the limit */
    record Body(byte[] bytes, boolean tooLarge) {

        @Override
        public boolean equals(final Object other) {

            return other instanceof final Body body && tooLarge == body.tooLarge && Arrays.equals(bytes, body.bytes);
        }

        @Override
        public int hashCode() {

            return 31 * Arrays.hashCode(bytes) + Boolean.hashCode(tooLarge);
        }

        @Override
        public String toString() {

            return "Body[bytes=" + bytes.length + " bytes, tooLarge=" + tooLarge + "]";
        }
    }

    private BoundedBody() {
    }

    static HttpResponse.BodyHandler<Body> handler(final long pdfLimit) {
        return info -> new Limited(limit(info.statusCode(), info.headers(), pdfLimit));
    }

    /**
     * Reads the body of an answer received as a stream, up to the limit of its status.
     *
     * @param answer   the answer
     * @param in       its body
     * @param pdfLimit the limit of a 2xx answer; any other has {@link #ERROR_LIMIT}
     * @return the body, or one marked too large, without its bytes
     * @throws IOException the body cannot be read
     */
    static Body read(final HttpResponse<?> answer, final InputStream in, final long pdfLimit) throws IOException {
        final long limit = limit(answer.statusCode(), answer.headers(), pdfLimit);
        if (limit == ANNOUNCED_TOO_LARGE) {
            return TOO_LARGE;
        }
        final int most = (int) Math.min(limit, MAX_ARRAY) + 1;
        final byte[] bytes = in.readNBytes(most);
        return bytes.length == most ? TOO_LARGE : new Body(bytes, false);
    }

    private static long limit(final int status, final HttpHeaders headers, final long pdfLimit) {
        final long limit = status / 100 == 2 ? pdfLimit : ERROR_LIMIT;
        return headers.firstValueAsLong("Content-Length").orElse(-1) > limit ? ANNOUNCED_TOO_LARGE : limit;
    }

    private static final class Limited implements HttpResponse.BodySubscriber<Body> {
        private final long limit;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final CompletableFuture<Body> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private boolean done;

        Limited(final long limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<Body> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(final Flow.Subscription subscription) {
            if (this.subscription != null) {
                subscription.cancel();
                return;
            }
            this.subscription = subscription;
            if (limit == ANNOUNCED_TOO_LARGE) {
                refuse();
            }
            else {
                subscription.request(Long.MAX_VALUE);
            }
        }

        /** The body is known before the connection is cut. */
        private void refuse() {
            done = true;
            result.complete(TOO_LARGE);
            subscription.cancel();
        }

        @Override
        public void onNext(final List<ByteBuffer> items) {
            if (done) {
                return;
            }
            for (final ByteBuffer item : items) {
                if (buffer.size() + (long) item.remaining() > limit) {
                    refuse();
                    return;
                }
                final byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                buffer.write(chunk, 0, chunk.length);
            }
        }

        @Override
        public void onError(final Throwable error) {
            if (!done) {
                done = true;
                result.completeExceptionally(error);
            }
        }

        @Override
        public void onComplete() {
            if (!done) {
                done = true;
                result.complete(new Body(buffer.toByteArray(), false));
            }
        }
    }
}
