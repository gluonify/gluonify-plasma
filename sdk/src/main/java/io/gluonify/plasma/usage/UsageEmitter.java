package io.gluonify.plasma.usage;

import io.gluonify.plasma.services.GluonifyTls;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Usage emitter of a service ({@code metering.md} § 4.2): {@link UsageMeter} to {@link UsageSpool} to the calorimeter's {@code POST /v1/usage/records}.
 * The service calls {@link #tick()} every few seconds from ITS scheduler (no scheduler thread is created here): closed windows go into the spool,
 * then pending batches are sent from the oldest to the newest, with an increasing delay after a failure (5 s, doubled up to 5 min). Never throws, never blocks
 * beyond the timeout of a request; without a {@link Transport}, the spool keeps everything within its bounds. The only thread it starts is the last send of
 * {@link #closeWithin(Duration)}.
 *
 * @author David CABILLIC
 */
public final class UsageEmitter {
    /**
     * Sends a batch; returns the HTTP status (an exception: calorimeter unreachable).
     *
     * @author David CABILLIC
     */
    public interface Transport {
        int post(String body) throws IOException, InterruptedException;
    }

    /** Batches of at most 1,000 (the calorimeter accepts 5,000). */
    public static final int MAX_BATCH = 1000;
    static final long MIN_BACKOFF = 5_000;
    /** Answer of {@link #post} when the thread was interrupted (no HTTP status has this value). */
    private static final int INTERRUPTED = Integer.MIN_VALUE;
    static final long MAX_BACKOFF = 300_000;

    private final UsageMeter meter;
    private final UsageSpool spool;
    private final Supplier<Transport> transport;
    private final LongSupplier clock;
    private long nextTry;
    private long backoff;
    private volatile int lastStatus;
    private final AtomicLong sent = new AtomicLong();

    public UsageEmitter(final UsageMeter meter, final UsageSpool spool, final Supplier<Transport> transport, final LongSupplier clock) {
        this.meter = meter;
        this.spool = spool;
        this.transport = transport;
        this.clock = clock;
    }

    public UsageMeter meter() { return meter; }

    public UsageSpool spool() { return spool; }

    /** Last HTTP status of the calorimeter (0: never reached, -1: unreachable). */
    public int lastStatus() { return lastStatus; }

    /** Records acknowledged since startup. */
    public long sent() { return sent.get(); }

    /**
     * The emitter's figures, for a health check or the {@code emitter} object of {@code GET /q/usage} ({@link UsageReport#emitter()}): counts and the last
     * HTTP status, never an address nor a token. Cheap: the spool's pending records are counted from its file names, never read.
     *
     * @return the figures of this emitter now
     */
    public Status status() {

        return new Status(lastStatus, sent.get(), spool.dropped(), spool.pendingRecords(), meter.invalid(), meter.overflowed());
    }

    /**
     * Figures of a usage emitter ({@link #status()}). Additive in the {@code gluonify-usage/1} contract: a reader ignores it when it does not know it.
     *
     * @param lastStatus last HTTP status of the calorimeter: 0 never reached, -1 unreachable
     * @param sent       records acknowledged since startup
     * @param dropped    records dropped by the spool since it began (persisted): refused as a whole, or past its bounds
     * @param pending    records waiting in the spool
     * @param invalid    measures the meter refused (unit outside the catalogue, unknown dimension, negative quantity)
     * @param overflowed keys merged into {@code _overflow} beyond the per-window ceiling
     * @author David CABILLIC
     */
    public record Status(int lastStatus, long sent, long dropped, long pending, long invalid, long overflowed) {

        /**
         * The figures of two emitters of one component (counters and readings): counts summed; the status that tells the most: a failure
         * (unreachable or not 2xx) before a success, a success before "never reached".
         *
         * @param other the other emitter's figures; null: these
         * @return the sum
         */
        public Status plus(final Status other) {

            if (other == null) {
                return this;
            }
            return new Status(telling(lastStatus, other.lastStatus), sent + other.sent, dropped + other.dropped, pending + other.pending,
                    invalid + other.invalid, overflowed + other.overflowed);
        }

        private static int telling(final int a, final int b) {

            return rank(b) > rank(a) ? b : a;
        }

        /** 2 a failure, 1 a success, 0 never reached. */
        private static int rank(final int status) {

            if (status == 0) {
                return 0;
            }
            return status >= 200 && status < 300 ? 1 : 2;
        }
    }

    /** Moves the closed windows into the spool, then tries to send. */
    public synchronized void tick() {
        try {
            List<UsageRecord> closed = meter.drain(clock.getAsLong());
            for (int i = 0; i < closed.size(); i += MAX_BATCH) spool.append(closed.subList(i, Math.min(closed.size(), i + MAX_BATCH)));
            send();
        } catch (RuntimeException e) {
            // never an exception towards the service
        }
    }

    /**
     * On service shutdown: the current window too (incomplete, but counted), then one last send of every pending batch, each bounded only by the
     * transport's own request timeout, after a {@link #tick()} that is sending. Kept as it was for the services that want everything flushed before they
     * stop (a replica that may never start again leaves nothing behind when the calorimeter answers); {@link #closeWithin(Duration)} bounds the wait.
     */
    public synchronized void close() {
        try {
            spoolAll(clock.getAsLong());
            nextTry = 0;
            send();
        } catch (RuntimeException e) {
            // shut down anyway
        }
    }

    /**
     * Moves every window of the meter into the spool, the current one (and any later one) included, without sending and without waiting for a
     * {@link #tick()} that is sending. Never throws: a failing disk keeps the batches in memory ({@link UsageSpool#append}).
     *
     * @param now the time of the move, in milliseconds (the meter keeps the windows it drains from then on, for a late add)
     */
    public void spoolAll(final long now) {

        try {
            final List<UsageRecord> all = meter.drainAll(now);
            for (int i = 0; i < all.size(); i += MAX_BATCH) {
                spool.append(all.subList(i, Math.min(all.size(), i + MAX_BATCH)));
            }
        } catch (RuntimeException e) {
            // never an exception towards the service: what was drained and not spooled is the loss of an abrupt stop
        }
    }

    /**
     * Bounded shutdown: {@link #spoolAll(long)}, then at most one send pass of the pending batches, on a daemon thread, interrupted once
     * {@code budget} has passed (its HTTP request ends at once and its batch stays in the spool, sent by the next emitter on the same folder: the
     * calorimeter keeps the first record of an id, so a batch sent twice is counted once). Never waits for a {@link #tick()} that is sending: the
     * last send then waits for it on its own thread, and gives up once interrupted. Never throws; returns within {@code budget} plus the spool's
     * disk write. A null, zero or negative budget spools and sends nothing.
     *
     * @param budget the longest wait for the last send
     */
    public void closeWithin(final Duration budget) {

        try {
            spoolAll(clock.getAsLong());
        } catch (RuntimeException e) {
            // a clock that fails: the windows stay in the meter, the spool is still sent
        }
        if (budget == null || budget.isZero() || budget.isNegative()) {
            return;
        }
        final Thread last = new Thread(this::lastSend, "gluonify-usage-last-send");
        last.setDaemon(true);
        last.start();
        if (!joined(last, budget)) {
            last.interrupt();
        }
    }

    /**
     * Waits for {@code last} at most {@code budget}.
     *
     * @param last   the thread of the last send
     * @param budget the longest wait (at least one millisecond: {@code join(0)} would wait forever)
     * @return true if the thread ended in time
     */
    private static boolean joined(final Thread last, final Duration budget) {

        try {
            last.join(Math.max(1, budget.toMillis()));
            return !last.isAlive();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** The last send pass of {@link #closeWithin(Duration)}: skipped when the closing service already gave up waiting (interrupted). */
    private synchronized void lastSend() {

        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        try {
            nextTry = 0;
            send();
        } catch (RuntimeException e) {
            // shut down anyway: the spool keeps what it holds
        }
    }

    private void send() {
        long now = clock.getAsLong();
        spool.trim(now);
        if (now < nextTry) return;
        Transport t = transport == null ? null : transport.get();
        if (t == null) return;
        for (UsageSpool.Batch b : spool.pending()) {
            final int status = post(t, b);
            if (status == INTERRUPTED) return;
            lastStatus = status;
            if (!settle(b, status)) {
                nextTry = now + backoff;
                return;
            }
        }
    }

    /** Status of the post, {@code -1} if it failed, {@link #INTERRUPTED} if the thread was interrupted (the flag is restored). */
    private static int post(final Transport t, final UsageSpool.Batch b) {
        try {
            return t.post(body(b.lines()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return INTERRUPTED;
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    /** Applies the answer to the batch: {@code true} if the batch is done with (sent or dropped), {@code false} if the sending must wait. */
    private boolean settle(final UsageSpool.Batch b, final int status) {
        if (status >= 200 && status < 300) {
            spool.remove(b);
            sent.addAndGet(b.lines().size());
            backoff = 0;
            return true;
        }
        if (status == 400 || status == 413 || status == 422) { // the batch will never go through: dropped and counted (the seq gap shows it to the calorimeter)
            spool.drop(b);
            return true;
        }
        backoff = backoff == 0 ? MIN_BACKOFF : Math.min(MAX_BACKOFF, backoff * 2); // 401, 403, 5xx, unreachable: retry later
        return false;
    }

    /** {@code s} without its trailing slashes (a loop, not a regular expression anchored at the end). */
    private static String stripTrailingSlashes(final String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') end--;
        return s.substring(0, end);
    }

    static String body(final List<String> lines) {
        StringBuilder b = new StringBuilder(lines.size() * 400 + 16).append("{\"records\":[");
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) b.append(',');
            b.append(lines.get(i));
        }
        return b.append("]}").toString();
    }

    /**
     * HTTP transport to {@code <url>/v1/usage/records} with the token re-read on each send from {@code tokenFile} (a service token is renewed by
     * the platform without a restart). HTTP client created on the first send (native image: never in a static field). The token is never logged.
     */
    public static Transport http(final String url, final Path tokenFile, final Duration timeout) {
        String target = stripTrailingSlashes(url) + "/v1/usage/records";
        return new Transport() {
            private HttpClient client;

            @Override
            public synchronized int post(final String body) throws IOException, InterruptedException {
                if (client == null) client = GluonifyTls.builder(timeout, HttpClient.Redirect.NEVER).build();
                HttpRequest.Builder r = HttpRequest.newBuilder(URI.create(target)).timeout(timeout).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
                if (tokenFile != null && Files.isReadable(tokenFile)) {
                    String tok = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
                    if (!tok.isEmpty()) r.header("Authorization", "Bearer " + tok);
                }
                return client.send(r.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            }
        };
    }

    /**
     * Transport taken from the platform environment: {@code GLUONIFY_SERVICE_CALORIMETER_URL} and {@code GLUONIFY_CALORIMETER_TOKEN_FILE}
     * ({@code uses: ["calorimeter"]}); null without an address. Re-read on each call by the emitter (the token file may arrive after startup).
     *
     * @param env     reads an environment variable
     * @param timeout the timeout of the transport
     * @return the transport supplier
     */
    public static Supplier<Transport> fromEnvironment(final java.util.function.UnaryOperator<String> env, final Duration timeout) {
        Transport[] cached = new Transport[1];
        String[] key = new String[1];
        return () -> {
            String url = env.apply("GLUONIFY_SERVICE_CALORIMETER_URL");
            if (url == null || url.isBlank()) return null;
            String tf = env.apply("GLUONIFY_CALORIMETER_TOKEN_FILE");
            String k = url + "|" + tf;
            if (cached[0] == null || !k.equals(key[0])) {
                cached[0] = http(url, tf == null || tf.isBlank() ? null : Path.of(tf), timeout);
                key[0] = k;
            }
            return cached[0];
        };
    }

    /** For tests: the body of a batch. */
    static List<String> lines(final List<UsageRecord> records) {
        List<String> out = new ArrayList<>();
        for (UsageRecord r : records) out.add(r.toJson());
        return out;
    }
}
