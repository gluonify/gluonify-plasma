package io.gluonify.plasma.services.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.BaseStream;

/**
 * An HTTP call bounded in time and in size. The JDK's {@link HttpRequest#timeout()} ends with the headers: a server that sends them, then stalls or trickles its
 * body, would hold the caller for ever. Here the timeout of the request covers the headers <b>and</b> the body.
 *
 * <p>What a caller tells apart, without reading a message: {@link HttpTimeoutException} (the deadline has passed), {@link AnswerTooLargeException},
 * {@link RequestRefusedException} (a header or an address that cannot be sent), any other {@link IOException} (the exchange failed). The connection is
 * released in every case, an interruption included. No thread is created: {@link #send} waits on the caller's own, {@link #read} uses the JDK's single timer
 * thread.
 *
 * @author David CABILLIC
 */
public final class BoundedExchange {

    private static final String INCOMPLETE = "no complete answer in time";

    private static final String STREAM = "a body handler that gives a stream: use read";

    /** A header name that can be quoted in a message (RFC 9110 token). */
    private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,100}");

    private BoundedExchange() {

        // static methods only
    }

    /**
     * Reads the body of an answer.
     *
     * @param <T> what is read
     */
    @FunctionalInterface
    public interface BodyReader<T> {

        /**
         * Reads what is needed of the body.
         *
         * @param in the body, closed by the caller of this method
         * @return what was read
         * @throws IOException the body cannot be read, or is not what was expected
         */
        T read(InputStream in) throws IOException;
    }

    /**
     * Starts a request.
     *
     * @param name    what the address is, for the message of a refusal: the name of its setting, not its value
     * @param address an absolute {@code http} or {@code https} address
     * @return the builder of the request
     * @throws RequestRefusedException the address is missing or malformed; the message has the name only
     */
    public static HttpRequest.Builder request(final String name, final String address) throws RequestRefusedException {

        if (address != null) {
            try {
                return HttpRequest.newBuilder(new URI(address));
            }
            catch (final URISyntaxException | IllegalArgumentException e) {
                // both quote the address, which may hold a signed query or an internal host: dropped, see RequestRefusedException
            }
        }
        throw new RequestRefusedException(name + " is not a valid http or https address");
    }

    /**
     * Adds a header.
     *
     * @param request the builder of the request
     * @param name    the header's name
     * @param value   the header's value, possibly secret
     * @return the builder
     * @throws RequestRefusedException the JDK refuses the header (a line break in a token, for instance); the message has the name only
     */
    public static HttpRequest.Builder header(final HttpRequest.Builder request, final String name, final String value) throws RequestRefusedException {

        if (name == null || !HEADER_NAME.matcher(name).matches()) {
            throw new RequestRefusedException("a header cannot be sent: its name is not valid");
        }
        if (value != null) {
            try {
                return request.header(name, value);
            }
            catch (final IllegalArgumentException e) {
                // quotes the value: dropped, see RequestRefusedException
            }
        }
        throw new RequestRefusedException("the header " + name + " cannot be sent: its name or its value is not valid");
    }

    /**
     * Like {@link HttpClient#send}, with one deadline (the request's timeout) over the headers and the body, and a size. It goes through
     * {@link HttpClient#sendAsync}: a client given by somebody else, which wraps {@code send} only, is called with {@code send} then {@link #read}.
     *
     * @param client   the client
     * @param request  the request, with a timeout
     * @param handler  reads the body whole ({@code ofString}, {@code ofByteArray}, {@code discarding}); a stream is read with {@link #read}
     * @param maxBytes the largest body accepted, in bytes; {@link Long#MAX_VALUE} only for a handler that has its own bound
     * @param <T>      the type of the body
     * @return the answer, whatever its status
     * @throws HttpTimeoutException     the answer was not complete in time (its subclass {@code HttpConnectTimeoutException}: the connection was not made)
     * @throws AnswerTooLargeException  the body is longer than {@code maxBytes}
     * @throws IOException              the exchange failed
     * @throws InterruptedException     interrupted while waiting
     * @throws IllegalArgumentException a request without a timeout, a negative size, or a handler that gives a stream
     */
    public static <T> HttpResponse<T> send(final HttpClient client, final HttpRequest request, final HttpResponse.BodyHandler<T> handler, final long maxBytes)
            throws IOException, InterruptedException {

        final long limit = limit(request);
        if (maxBytes < 0) {
            throw new IllegalArgumentException("a negative size");
        }
        final CompletableFuture<HttpResponse<T>> exchange = client.sendAsync(request,
                info -> new Limited<>(handler.apply(info), info.statusCode(), maxBytes));
        try {
            final HttpResponse<T> answer = exchange.get(limit, TimeUnit.NANOSECONDS);
            refuseStream(answer.body());
            return answer;
        }
        catch (final TimeoutException e) {
            throw late(e);
        }
        catch (final ExecutionException e) {
            throw failure(e.getCause());
        }
        finally {
            exchange.cancel(true); // releases the connection; no effect on a finished exchange
        }
    }

    /**
     * Reads the body of an answer received as a stream ({@code BodyHandlers.ofInputStream()}), within what is left of its request's timeout, then closes it. For
     * a caller that looks at the status first, or that needs the beginning of the body only; the size is the reader's ({@code in.readNBytes(max + 1)} tells
     * that the body is too long).
     *
     * @param answer  the answer, to a request with a timeout
     * @param started {@link System#nanoTime()} when the request was sent
     * @param reader  reads the body
     * @param <T>     what is read
     * @return what the reader returned; never after the deadline, even if the reader hid the cut
     * @throws HttpTimeoutException the reader had not finished in time
     * @throws IOException          the body cannot be read; the reader's own exceptions come out as they are
     * @throws InterruptedException interrupted while reading
     */
    public static <T> T read(final HttpResponse<InputStream> answer, final long started, final BodyReader<T> reader) throws IOException, InterruptedException {

        final CompletableFuture<Void> end = new CompletableFuture<>();
        try (InputStream in = answer.body()) {
            end.orTimeout(Math.max(0, limit(answer.request()) - (System.nanoTime() - started)), TimeUnit.NANOSECONDS).whenComplete((done, late) -> {
                if (late != null) {
                    abandon(in); // wakes a blocked read, which then fails
                }
            });
            final T out = reader.read(in);
            if (end.complete(null)) {
                return out;
            }
        }
        catch (final IOException | RuntimeException e) {
            if (Thread.interrupted()) {
                throw interruption(e);
            }
            end.complete(null); // no effect once the deadline has passed
            if (end.isCompletedExceptionally()) {
                throw late(e);
            }
            throw e;
        }
        finally {
            end.complete(null); // stops the timer
        }
        throw late(null);
    }

    /** The timeout of a request in nanoseconds, the largest number when it is beyond. */
    private static long limit(final HttpRequest request) {

        final Duration timeout = request.timeout().orElseThrow(() -> new IllegalArgumentException("a request without a timeout"));
        try {
            return timeout.toNanos();
        }
        catch (final ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    private static HttpTimeoutException late(final Exception cause) {

        final HttpTimeoutException late = new HttpTimeoutException(INCOMPLETE);
        late.initCause(cause);
        return late;
    }

    private static InterruptedException interruption(final Exception cause) {

        final InterruptedException interrupted = new InterruptedException("interrupted while reading the answer");
        interrupted.initCause(cause);
        return interrupted;
    }

    /** A handler that gives a stream ends with the headers: nothing would bound the body. */
    private static void refuseStream(final Object body) throws IOException {

        if (body instanceof final InputStream in) {
            try (in) {
                throw new IllegalArgumentException(STREAM);
            }
        }
        if (body instanceof final BaseStream<?, ?> lines) {
            try (lines) {
                throw new IllegalArgumentException(STREAM);
            }
        }
    }

    /**
     * The failure of an exchange as an {@link IOException}. An {@link IllegalArgumentException}, bare or as the cause of an {@link IOException}, is the JDK's
     * refusal of a redirection, which quotes its address: neither its text nor itself as a cause is kept.
     */
    static IOException failure(final Throwable failure) {

        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof UncheckedIOException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof IllegalArgumentException || cause.getCause() instanceof IllegalArgumentException) {
            return new IOException("the call failed (IllegalArgumentException)");
        }
        return cause instanceof final IOException io ? io : new IOException("the call failed (" + cause.getClass().getSimpleName() + ")", cause);
    }

    private static void abandon(final InputStream in) {

        try {
            in.close();
        }
        catch (final IOException e) {
            // the answer is given up either way; its reader reports the deadline
        }
    }

    /**
     * A subscriber that fails when the body is longer than its bound, the rest of the answer being cancelled.
     *
     * @param <T> the type of the body
     */
    static final class Limited<T> implements HttpResponse.BodySubscriber<T> {

        private final HttpResponse.BodySubscriber<T> downstream;
        private final int status;
        private final long maxBytes;
        private Flow.Subscription subscription;
        private long left;
        private boolean tooLarge;

        Limited(final HttpResponse.BodySubscriber<T> downstream, final int status, final long maxBytes) {

            this.downstream = downstream;
            this.status = status;
            this.maxBytes = maxBytes;
            this.left = maxBytes;
        }

        @Override
        public CompletionStage<T> getBody() {

            return downstream.getBody();
        }

        @Override
        public void onSubscribe(final Flow.Subscription given) {

            subscription = given;
            downstream.onSubscribe(given);
        }

        @Override
        public void onNext(final List<ByteBuffer> items) {

            if (tooLarge) {
                return;
            }
            for (final ByteBuffer item : items) {
                left -= item.remaining();
            }
            if (left < 0) {
                tooLarge = true;
                subscription.cancel();
                downstream.onError(new AnswerTooLargeException(status, maxBytes));
            }
            else {
                downstream.onNext(items);
            }
        }

        @Override
        public void onError(final Throwable error) {

            if (!tooLarge) {
                downstream.onError(error);
            }
        }

        @Override
        public void onComplete() {

            if (!tooLarge) {
                downstream.onComplete();
            }
        }
    }
}
