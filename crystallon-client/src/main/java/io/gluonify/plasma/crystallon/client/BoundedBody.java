package io.gluonify.plasma.crystallon.client;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.util.Arrays;

/**
 * Bounded in-memory response body: a response that is too large is never kept whole (neither announced by {@code Content-Length}, nor
 * sent in chunks); reading stops and the connection is cut. The deadline is the caller's ({@code BoundedExchange}).
 */
final class BoundedBody {
    /** An error body larger than this is ignored (it is not an {@code ErrorBody}). */
    static final long ERROR_LIMIT = 64L * 1024;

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

    /**
     * Reads the body of an answer, up to the limit of its status.
     *
     * @param answer   the answer
     * @param in       its body
     * @param pdfLimit the limit of a 2xx answer; any other has {@link #ERROR_LIMIT}
     * @return the body, or one marked too large, without its bytes
     * @throws IOException the body cannot be read
     */
    static Body read(final HttpResponse<?> answer, final InputStream in, final long pdfLimit) throws IOException {

        final long limit = answer.statusCode() / 100 == 2 ? pdfLimit : ERROR_LIMIT;
        if (answer.headers().firstValueAsLong("Content-Length").orElse(-1) > limit) {
            return TOO_LARGE;
        }
        final int most = (int) Math.min(limit, MAX_ARRAY) + 1;
        final byte[] bytes = in.readNBytes(most);
        return bytes.length == most ? TOO_LARGE : new Body(bytes, false);
    }
}
