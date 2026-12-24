package io.gluonify.plasma.usage;

import io.gluonify.plasma.services.GluonifyTls;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The HTTP transport of {@link UsageEmitter#http(String, Path, Duration)}: {@code POST <url>/v1/usage/records} with the calorimeter service token
 * re-read on each send. Of an answer that is not 2xx it reads the {@code Retry-After} (seconds only) and at most
 * {@link UsageEmitter#MAX_ERROR_BODY} bytes of the body for its JSON {@code code} field; the body is never logged. The whole exchange, body
 * included, is bounded by the timeout, and an interrupted send cancels its request.
 *
 * @author David CABILLIC
 */
final class UsageHttpTransport implements UsageEmitter.Transport {

    /**
     * The {@code code} field of a JSON error body: a short name of letters, digits, dots, dashes or underscores (possessive: bounded). The first
     * {@code "code"} key at any depth outside a string: the calorimeter's error body is flat.
     */
    private static final Pattern CODE = Pattern.compile("\"code\"\\s*+:\\s*+\"([A-Za-z0-9._-]{1,64}+)\"");

    /** The most digits of a {@code Retry-After} in seconds that is read (beyond, the value is ignored: no overflow). */
    private static final int MAX_RETRY_DIGITS = 9;

    /** The message of every send through a malformed address: the setting is named, never the address (it may hold credentials). */
    static final String INVALID_ADDRESS = "invalid calorimeter address: check GLUONIFY_SERVICE_CALORIMETER_URL or the service's calorimeter URL property";

    /** The message of a send whose token file holds no valid token: never the token. */
    static final String INVALID_TOKEN = "the calorimeter token file does not hold a valid token (visible ASCII on one line)";

    /** The body of a 2xx answer, never read. */
    private static final byte[] NO_BODY = new byte[0];

    private final URI target;

    private final Path tokenFile;

    private final Duration timeout;

    /** Created on the first send (native image: never in a static field); guarded by this transport. */
    private HttpClient client;

    /**
     * A transport to {@code target}.
     *
     * @param target    the calorimeter's records route
     * @param tokenFile the file of the calorimeter service token (null: no token)
     * @param timeout   the bound of one exchange
     */
    UsageHttpTransport(final URI target, final Path tokenFile, final Duration timeout) {

        this.target = target;
        this.tokenFile = tokenFile;
        this.timeout = timeout;
    }

    /**
     * The transport to {@code address}, or one whose every send fails with {@link #INVALID_ADDRESS} when the address is not an absolute
     * {@code http} or {@code https} URL with a host (a service that reads a bad address at start keeps starting: its batches wait in the spool).
     *
     * @param address   the records route, or null
     * @param tokenFile the file of the calorimeter service token (null: no token)
     * @param timeout   the bound of one exchange
     * @return the transport
     */
    static UsageEmitter.Transport of(final String address, final Path tokenFile, final Duration timeout) {

        final URI target = target(address);
        if (target == null) {
            return body -> {
                throw new IOException(INVALID_ADDRESS);
            };
        }
        return new UsageHttpTransport(target, tokenFile, timeout);
    }

    /** The address as an absolute {@code http} or {@code https} URI with a host, or null. */
    private static URI target(final String address) {

        if (address == null) {
            return null;
        }
        try {
            final URI uri = new URI(address);
            final boolean web = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            return web && uri.getHost() != null ? uri : null;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    @Override
    public int post(final String body) throws IOException, InterruptedException {

        return send(body).status();
    }

    @Override
    public UsageEmitter.Reply send(final String body) throws IOException, InterruptedException {

        final CompletableFuture<HttpResponse<byte[]>> answer = client().sendAsync(request(body), UsageHttpTransport::bodyOf);
        final HttpResponse<byte[]> response = await(answer);
        return new UsageEmitter.Reply(response.statusCode(), retryAfter(response.headers().firstValue("Retry-After").orElse(null)),
                codeOf(response.body()));
    }

    private synchronized HttpClient client() {

        if (client == null) {
            // over HTTP/2, giving up the rest of a long error body may fail the exchange and lose its status
            client = GluonifyTls.builder(timeout, HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build();
        }
        return client;
    }

    /** The request, with the token of the file when it holds one (never logged). */
    private HttpRequest request(final String body) throws IOException {

        final HttpRequest.Builder r = HttpRequest.newBuilder(target).timeout(timeout).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (tokenFile != null && Files.isReadable(tokenFile)) {
            final String token = tokenOf(tokenFile);
            if (!token.isEmpty()) {
                r.header("Authorization", "Bearer " + visible(token));
            }
        }
        return r.build();
    }

    /**
     * The trimmed content of the token file.
     *
     * @param file the token file
     * @return the token, possibly empty
     * @throws IOException the file cannot be read, or is not UTF-8 (a fixed message, never its bytes)
     */
    private static String tokenOf(final Path file) throws IOException {

        try {
            return Files.readString(file, StandardCharsets.UTF_8).trim();
        } catch (CharacterCodingException e) {
            throw new IOException(INVALID_TOKEN);
        }
    }

    /**
     * The token when every character is visible ASCII ({@code 0x21} to {@code 0x7e}); otherwise an exception with a fixed message (the HTTP client's
     * own refusal of a header value would carry the token).
     *
     * @param token the trimmed token
     * @return the token
     * @throws IOException the token holds another character
     */
    static String visible(final String token) throws IOException {

        for (int i = 0; i < token.length(); i++) {
            final char c = token.charAt(i);
            if (c < 0x21 || c > 0x7e) {
                throw new IOException(INVALID_TOKEN);
            }
        }
        return token;
    }

    /**
     * Waits for the answer at most the timeout; cancels the request when the wait is interrupted or too long.
     *
     * @param answer the exchange
     * @return the answer
     * @throws IOException          the calorimeter is unreachable, or did not answer within the timeout
     * @throws InterruptedException the thread was interrupted (the request is cancelled)
     */
    private HttpResponse<byte[]> await(final CompletableFuture<HttpResponse<byte[]>> answer) throws IOException, InterruptedException {

        try {
            return answer.get(millis(timeout), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            answer.cancel(true);
            throw e;
        } catch (TimeoutException e) {
            answer.cancel(true);
            throw new HttpTimeoutException("no answer within the timeout");
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        }
    }

    /** {@code d} in milliseconds, at least 1 and at most {@code Long.MAX_VALUE}. */
    static long millis(final Duration d) {

        try {
            return Math.max(1, d.toMillis());
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    /** A 2xx answer's body is discarded; any other is read up to {@link UsageEmitter#MAX_ERROR_BODY} bytes. */
    private static HttpResponse.BodySubscriber<byte[]> bodyOf(final HttpResponse.ResponseInfo info) {

        return info.statusCode() / 100 == 2 ? HttpResponse.BodySubscribers.replacing(NO_BODY) : new Capped(UsageEmitter.MAX_ERROR_BODY);
    }

    /**
     * A {@code Retry-After} in seconds, in milliseconds.
     *
     * @param value the header, or null
     * @return the milliseconds, or {@link UsageEmitter.Reply#NO_RETRY_AFTER} when absent, an HTTP-date, or not a plain number of seconds
     */
    static long retryAfter(final String value) {

        if (value == null) {
            return UsageEmitter.Reply.NO_RETRY_AFTER;
        }
        final String v = value.strip();
        if (v.isEmpty() || v.length() > MAX_RETRY_DIGITS) {
            return UsageEmitter.Reply.NO_RETRY_AFTER;
        }
        for (int i = 0; i < v.length(); i++) {
            if (v.charAt(i) < '0' || v.charAt(i) > '9') {
                return UsageEmitter.Reply.NO_RETRY_AFTER;
            }
        }
        return Long.parseLong(v) * 1000;
    }

    /**
     * The {@code code} field of a JSON error body.
     *
     * @param body at most {@link UsageEmitter#MAX_ERROR_BODY} bytes of the body
     * @return the code, or null
     */
    static String codeOf(final byte[] body) {

        if (body == null || body.length == 0) {
            return null;
        }
        final Matcher m = CODE.matcher(new String(body, StandardCharsets.UTF_8));
        return m.find() ? m.group(1) : null;
    }

    /**
     * A body subscriber that keeps the first {@code cap} bytes and then cancels the rest: an endless or huge error body is never held. A body that
     * fails after its status gives what came (the status is what matters).
     *
     * @author David CABILLIC
     */
    static final class Capped implements HttpResponse.BodySubscriber<byte[]> {

        private final CompletableFuture<byte[]> body = new CompletableFuture<>();

        private final ByteArrayOutputStream kept = new ByteArrayOutputStream();

        private final int cap;

        private Flow.Subscription subscription;

        /**
         * A subscriber keeping at most {@code cap} bytes.
         *
         * @param cap the most bytes kept
         */
        Capped(final int cap) {

            this.cap = cap;
        }

        @Override
        public CompletionStage<byte[]> getBody() {

            return body;
        }

        @Override
        public void onSubscribe(final Flow.Subscription s) {

            if (subscription != null) {
                s.cancel(); // one subscription only (Flow rule 2.5)
                return;
            }
            subscription = s;
            s.request(1);
        }

        @Override
        public void onNext(final List<ByteBuffer> items) {

            for (final ByteBuffer item : items) {
                final int n = Math.min(item.remaining(), cap - kept.size());
                final byte[] chunk = new byte[n];
                item.get(chunk);
                kept.write(chunk, 0, n);
            }
            if (kept.size() >= cap) {
                subscription.cancel();
                body.complete(kept.toByteArray());
            } else {
                subscription.request(1);
            }
        }

        @Override
        public void onError(final Throwable error) {

            body.complete(kept.toByteArray());
        }

        @Override
        public void onComplete() {

            body.complete(kept.toByteArray());
        }
    }
}
