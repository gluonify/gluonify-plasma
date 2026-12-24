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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.BaseStream;

/**
 * An HTTP call bounded in time and in size: {@link #send} for a client of one's own (the one to prefer), {@link #sendThrough} for a client given by an
 * application, {@link #read} only for a body received as a stream (the status first, or the beginning only); on Java 17 an interruption does not end
 * {@code read} before the deadline. The JDK's {@link HttpRequest#timeout()} ends with the headers: a server that sends them, then stalls or trickles its
 * body, would hold the caller for ever. Here the timeout of the request covers the headers <b>and</b> the body.
 *
 * <p>What a caller tells apart, without reading a message: {@link HttpTimeoutException} (the deadline has passed), {@link AnswerTooLargeException},
 * {@link RequestRefusedException} (a header or an address that cannot be sent), any other {@link IOException} (the exchange failed). The connection (over
 * HTTP/2, the stream) is released in every case, an interruption included. No thread is created: {@link #send} waits on the caller's own, {@link #sendThrough} and
 * {@link #read} use the JDK's single timer thread.
 *
 * <p>The version is the client's, and the JDK's default is HTTP/2. There, a deadline or a size resets one stream of a connection that other calls share, and a
 * server may close that connection after many resets (its protection against floods), which fails the innocent calls too: for short calls to the services of the
 * platform, build the client with {@link HttpClient.Version#HTTP_1_1}.
 *
 * @author David CABILLIC
 */
public final class BoundedExchange {

    private static final String INCOMPLETE = "no complete answer in time";

    private static final String NEGATIVE = "a negative size";

    private static final String STREAM = "a body handler that gives a stream (ofInputStream, ofLines, ofPublisher): use ofInputStream and read;"
            + " a fake client must answer with the body of the handler it is given";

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
     * {@link HttpClient#sendAsync}: for a client given by somebody else, which may wrap {@code send} only, see {@link #sendThrough}.
     *
     * @param client   the client
     * @param request  the request, with a timeout
     * @param handler  reads the body whole ({@code ofString}, {@code ofByteArray}, {@code discarding}); a stream is read with {@link #read}. A stream wrapped in
     *                 an object of the caller's cannot be recognised, and would have neither deadline nor size
     * @param maxBytes the largest body accepted, in bytes; {@link Long#MAX_VALUE} only for a handler that has its own bound
     * @param <T>      the type of the body
     * @return the answer, whatever its status
     * @throws HttpTimeoutException     the answer was not complete in time (its subclass {@code HttpConnectTimeoutException}: the connection was not made)
     * @throws AnswerTooLargeException  the body is longer than {@code maxBytes}
     * @throws IOException              the exchange failed; an {@link IllegalArgumentException} of the caller's own handler is not kept as the cause, since the
     *                                  JDK's quotes the address of a redirection (its subclasses are kept)
     * @throws InterruptedException     interrupted while waiting
     * @throws IllegalArgumentException a request without a timeout, a negative size, or a handler that gives a stream
     */
    public static <T> HttpResponse<T> send(final HttpClient client, final HttpRequest request, final HttpResponse.BodyHandler<T> handler, final long maxBytes)
            throws IOException, InterruptedException {

        final long limit = limit(request);
        if (maxBytes < 0) {
            throw new IllegalArgumentException(NEGATIVE);
        }
        final AtomicReference<AnswerTooLargeException> refused = new AtomicReference<>();
        final CompletableFuture<HttpResponse<T>> exchange = client.sendAsync(request,
                info -> new Limited<>(handler.apply(info), new AnswerTooLargeException(info.statusCode(), maxBytes), maxBytes, refused));
        try {
            final HttpResponse<T> answer = exchange.get(limit, TimeUnit.NANOSECONDS);
            refuseStream(answer.body());
            return answer;
        }
        catch (final TimeoutException e) {
            throw late(e);
        }
        catch (final ExecutionException e) {
            final AnswerTooLargeException tooLarge = refused.get();
            throw tooLarge == null ? failure(e.getCause()) : tooLarge; // over HTTP/2 the exchange fails by the cancellation, before the body tells why
        }
        finally {
            exchange.cancel(true); // releases the connection; no effect on a finished exchange
        }
    }

    /**
     * The same as {@link #send}, by {@link HttpClient#send}: for a client given by an application, which may wrap that method only (a trace, a test). The
     * deadline of the body is the JDK's single timer thread's. It holds only if the client can work: with an executor that has no free thread, or a handler that
     * blocks, the call ends late, where {@link #send} would end in time.
     *
     * @param client   the client
     * @param request  the request, with a timeout
     * @param handler  reads the body whole, as for {@link #send}
     * @param maxBytes the largest body accepted, in bytes
     * @param <T>      the type of the body
     * @return the answer, whatever its status
     * @throws HttpTimeoutException     the answer was not complete in time
     * @throws AnswerTooLargeException  the body is longer than {@code maxBytes}
     * @throws IOException              the exchange failed
     * @throws InterruptedException     interrupted while waiting
     * @throws IllegalArgumentException a request without a timeout, a negative size, or a handler that gives a stream
     */
    public static <T> HttpResponse<T> sendThrough(final HttpClient client, final HttpRequest request, final HttpResponse.BodyHandler<T> handler,
            final long maxBytes) throws IOException, InterruptedException {

        final long started = System.nanoTime();
        final long limit = limit(request);
        if (maxBytes < 0) {
            throw new IllegalArgumentException(NEGATIVE);
        }
        final AtomicReference<AnswerTooLargeException> refused = new AtomicReference<>();
        final CompletableFuture<Void> end = new CompletableFuture<>();
        final HttpResponse<T> answer;
        try {
            answer = client.send(request, info -> new Timed<>(
                    new Limited<>(handler.apply(info), new AnswerTooLargeException(info.statusCode(), maxBytes), maxBytes, refused), end,
                    limit - (System.nanoTime() - started)));
        }
        catch (final InterruptedException e) {
            end.completeExceptionally(e); // releases the connection
            throw e;
        }
        catch (final IOException | RuntimeException e) {
            final AnswerTooLargeException tooLarge = refused.get();
            if (tooLarge != null) {
                throw tooLarge;
            }
            throw end.isCompletedExceptionally() ? late(e) : failure(e);
        }
        finally {
            end.complete(null); // stops the timer
        }
        refuseStream(answer.body());
        return answer;
    }

    /**
     * Reads the body of an answer received as a stream ({@code BodyHandlers.ofInputStream()}), within what is left of its request's timeout, then closes it. For
     * a caller that looks at the status first, or that needs the beginning of the body only; the size is the reader's ({@code in.readNBytes(max + 1)} tells
     * that the body is too long).
     *
     * <p>Two limits come from the JDK. On Java 17 its stream swallows an interruption: the reader then ends at the deadline only, and the interruption is lost
     * ({@link #send} and {@link #sendThrough} have not this limit). And the call that gave the answer is the caller's: with a client that follows
     * redirections, its exception may quote the address of an invalid one, which {@link #send} drops.
     *
     * @param request the request, with a timeout
     * @param answer  its answer
     * @param started {@link System#nanoTime()} when the request was sent
     * @param reader  reads the body
     * @param <T>     what is read
     * @return what the reader returned; never when it ended after the deadline, even if it hid the cut
     * @throws HttpTimeoutException the reader had not finished in time
     * @throws IOException          the body cannot be read; the reader's own exceptions come out as they are
     * @throws InterruptedException interrupted while reading
     */
    public static <T> T read(final HttpRequest request, final HttpResponse<InputStream> answer, final long started, final BodyReader<T> reader)
            throws IOException, InterruptedException {

        final CompletableFuture<Void> end = new CompletableFuture<>();
        try (InputStream in = answer.body()) {
            final long left = limit(request) - (System.nanoTime() - started);
            if (left <= 0) {
                throw late(null);
            }
            end.orTimeout(left, TimeUnit.NANOSECONDS).whenComplete((done, late) -> {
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
        if (body instanceof final Flow.Publisher<?> publisher) {
            publisher.subscribe(new Refusing());
            throw new IllegalArgumentException(STREAM);
        }
    }

    /** Cancels what it is subscribed to: the only way to release the connection behind a publisher. */
    private static final class Refusing implements Flow.Subscriber<Object> {

        @Override
        public void onSubscribe(final Flow.Subscription subscription) {

            subscription.cancel();
        }

        @Override
        public void onNext(final Object item) {
            // nothing was asked for
        }

        @Override
        public void onError(final Throwable error) {
            // given up already
        }

        @Override
        public void onComplete() {
            // given up already
        }
    }

    /**
     * The failure of an exchange as an {@link IOException}. An {@link IllegalArgumentException}, bare or behind {@link IOException}s, is the JDK's
     * refusal of a redirection, which quotes its address: neither its text nor itself as a cause is kept. A subclass is not the JDK's, and is kept.
     *
     * @param failure what went wrong; null when a client's own future gives an exception without a cause: the request may then have been carried out
     */
    static IOException failure(final Throwable failure) {

        if (failure == null) {
            return new IOException("the call failed for an unknown reason: the request may have been carried out");
        }
        final Throwable cause = unwrapped(failure, BoundedExchange::wrapper);
        if (refusal(cause)) {
            return new IOException("the call failed (IllegalArgumentException)");
        }
        return cause instanceof final IOException io ? io : new IOException("the call failed (" + cause.getClass().getSimpleName() + ")", cause);
    }

    /** Whether a failure is the JDK's refusal, which {@link HttpClient#send} wraps in two {@link IOException}s and {@link HttpClient#sendAsync} in one. */
    private static boolean refusal(final Throwable failure) {

        return unwrapped(failure, e -> e instanceof IOException || wrapper(e)).getClass().equals(IllegalArgumentException.class);
    }

    private static boolean wrapper(final Throwable failure) {

        return failure instanceof CompletionException || failure instanceof UncheckedIOException;
    }

    /** The first failure behind the wrappers, or the last wrapper when it has no cause: never null. */
    private static Throwable unwrapped(final Throwable failure, final Predicate<Throwable> wrapper) {

        Throwable cause = failure;
        while (wrapper.test(cause)) {
            final Throwable next = cause.getCause();
            if (next == null) {
                return cause;
            }
            cause = next;
        }
        return cause;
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
     * A subscriber whose body fails when its exchange is given up, the rest of the answer being cancelled. The subscriber behind is left alone: it may be
     * receiving at that moment.
     *
     * @param <T> the type of the body
     */
    private static final class Timed<T> implements HttpResponse.BodySubscriber<T> {

        private final HttpResponse.BodySubscriber<T> downstream;
        private final CompletableFuture<Void> end;
        private final long left;
        private final CompletableFuture<T> body = new CompletableFuture<>();

        Timed(final HttpResponse.BodySubscriber<T> downstream, final CompletableFuture<Void> end, final long left) {

            this.downstream = downstream;
            this.end = end;
            this.left = left;
        }

        @Override
        public CompletionStage<T> getBody() {

            downstream.getBody().whenComplete((read, failure) -> {
                if (failure == null) {
                    body.complete(read);
                }
                else {
                    body.completeExceptionally(failure);
                }
            });
            return body;
        }

        @Override
        public void onSubscribe(final Flow.Subscription given) {

            end.orTimeout(Math.max(0, left), TimeUnit.NANOSECONDS).whenComplete((done, givenUp) -> {
                if (givenUp != null) {
                    body.completeExceptionally(givenUp);
                    given.cancel();
                }
            });
            downstream.onSubscribe(given);
        }

        @Override
        public void onNext(final List<ByteBuffer> items) {

            downstream.onNext(items);
        }

        @Override
        public void onError(final Throwable error) {

            downstream.onError(error);
        }

        @Override
        public void onComplete() {

            downstream.onComplete();
        }
    }

    /**
     * A subscriber that fails when the body is longer than its bound, the rest of the answer being cancelled. The refusal is recorded BEFORE the cancellation:
     * over HTTP/2 this one fails the whole exchange, at once or in a race with the body.
     *
     * @param <T> the type of the body
     */
    static final class Limited<T> implements HttpResponse.BodySubscriber<T> {

        private final HttpResponse.BodySubscriber<T> downstream;
        private final AnswerTooLargeException refusal;
        private final AtomicReference<AnswerTooLargeException> refused;
        private Flow.Subscription subscription;
        private long left;
        private boolean tooLarge;

        Limited(final HttpResponse.BodySubscriber<T> downstream, final AnswerTooLargeException refusal, final long maxBytes,
                final AtomicReference<AnswerTooLargeException> refused) {

            this.downstream = downstream;
            this.refusal = refusal;
            this.refused = refused;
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
                refused.set(refusal);
                subscription.cancel();
                downstream.onError(refusal);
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
