package io.gluonify.plasma.usage;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Usage emitter of a service ({@code metering.md} § 4.2): {@link UsageMeter} to {@link UsageSpool} to the calorimeter's {@code POST /v1/usage/records}.
 * The service calls {@link #tick()} every few seconds from ITS scheduler (no scheduler thread is created here): closed windows go into the spool,
 * then pending batches are sent from the oldest to the newest, with an increasing delay after a failure (5 s, doubled up to 5 min, each wait with up
 * to 20 % added at random; the calorimeter's {@code Retry-After} and its late-booking codes are honoured, see {@link Transport#send(String)}). Never
 * throws, never blocks beyond the timeout of a request; without a {@link Transport}, the spool keeps everything within its bounds. The only thread
 * it starts is the last send of {@link #closeWithin(Duration)}.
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

        /**
         * Posts a batch.
         *
         * @param body the {@code {"records":[…]}} body
         * @return the HTTP status
         * @throws IOException          the calorimeter is unreachable or the request timed out
         * @throws InterruptedException the thread was interrupted
         */
        int post(String body) throws IOException, InterruptedException;

        /**
         * Posts a batch and returns the calorimeter's whole answer: its status, its {@code Retry-After} and the {@code code} of its error body. The
         * emitter calls this method; the default wraps {@link #post(String)} (no {@code Retry-After}, no code), so a transport written before it
         * keeps working unchanged.
         *
         * @param body the {@code {"records":[…]}} body
         * @return the answer (null is taken as unreachable)
         * @throws IOException          the calorimeter is unreachable or the request timed out
         * @throws InterruptedException the thread was interrupted
         */
        default Reply send(final String body) throws IOException, InterruptedException {

            return Reply.of(post(body));
        }
    }

    /**
     * The calorimeter's answer to a batch ({@link Transport#send(String)}).
     *
     * @param status       the HTTP status
     * @param retryAfterMs the {@code Retry-After} in milliseconds when the answer gave a number of seconds, {@link #NO_RETRY_AFTER} otherwise
     * @param code         the {@code code} field of the answer's JSON error body ({@code {"code":…,"error":…}}), or null
     * @author David CABILLIC
     */
    public record Reply(int status, long retryAfterMs, String code) {

        /** {@link #retryAfterMs()} of an answer without a usable {@code Retry-After} (absent, an HTTP-date, or not a number). */
        public static final long NO_RETRY_AFTER = -1;

        /**
         * An answer that carries only a status.
         *
         * @param status the HTTP status
         * @return the answer, without {@code Retry-After} nor code
         */
        public static Reply of(final int status) {

            return new Reply(status, NO_RETRY_AFTER, null);
        }
    }

    /**
     * The send timeout every service should give its transport: 60 s, above the calorimeter's late wait (15 s by default, about 38 s when two
     * replicas contend for one late id), so that a late batch is answered rather than sent again while its first request still waits.
     */
    public static final Duration SEND_TIMEOUT = Duration.ofSeconds(60);

    /**
     * The time a {@link #tick()} pass may spend sending before it stops at its next batch (the next tick resumes): a calorimeter that answers
     * slowly (late waits of 15 to 38 s per batch) never holds the service's scheduler thread longer than this plus one send.
     */
    static final long PASS_BUDGET_MS = SEND_TIMEOUT.toMillis();

    /** Batches of at most 1,000 (the calorimeter accepts 5,000). */
    public static final int MAX_BATCH = 1000;
    static final long MIN_BACKOFF = 5_000;
    static final long MAX_BACKOFF = 300_000;
    /** The calorimeter's 503 code when another replica books the same late ids: tried again after its {@code Retry-After}, without doubling. */
    static final String LATE_BOOKING_CONFLICT = "late-booking-conflict";
    /** The calorimeter's 503 code when part of a late batch was booked: progress was made, the backoff starts again from its floor. */
    static final String LATE_BATCH_PARTIAL = "late-batch-partial";
    /**
     * The consecutive {@link #LATE_BOOKING_CONFLICT} answers that wait their {@code Retry-After} without doubling; from the next one the backoff
     * doubles as after any failure (the calorimeter also answers that code for long states: a booking held 15 min by a replica that died in its
     * wait, counted files not readable yet, a lost {@code late/} folder until it is restored).
     */
    static final int SHORT_CONFLICTS = 3;
    /** The largest random share added to a wait (20 %): emitters that failed together do not try again together. */
    static final double JITTER = 0.2;
    /** The most of an error body read for its code, in bytes. */
    static final int MAX_ERROR_BODY = 4096;
    /** The answer of an unreachable calorimeter. */
    private static final Reply UNREACHABLE = Reply.of(-1);
    /** The longest budget {@link #closeWithin(Duration)} can wait in milliseconds; a longer one waits that long. */
    private static final Duration LONGEST = Duration.ofMillis(Long.MAX_VALUE);

    private final UsageMeter meter;
    private final UsageSpool spool;
    private final Supplier<Transport> transport;
    private final LongSupplier clock;
    /** The random share of each wait, in {@code [0, 1)}. */
    private final DoubleSupplier shares;
    private long nextTry;
    private long backoff;
    /** Consecutive {@link #LATE_BOOKING_CONFLICT} answers for the head batch; any other answer resets it. */
    private int conflicts;
    /** The head batch answered "later", watched for the hourly WARN (guarded by this emitter's monitor, like the send passes). */
    private final HeldBatch held = new HeldBatch();
    private volatile int lastStatus;
    private final AtomicLong sent = new AtomicLong();
    /** Set once a bounded close gave up: no send pass of this emitter posts again, what is left waits in the spool for the next start. */
    private final AtomicBoolean shut = new AtomicBoolean();
    /** Guards {@link #poster} and {@link #cancelled}: a cut never interrupts a thread that has left the transport. */
    private final Object postGuard = new Object();
    /** The thread inside the transport now, or null (guarded by {@link #postGuard}). */
    private Thread poster;
    /** True when a cut interrupted {@link #poster} (guarded by {@link #postGuard}): that interrupt is cleared when its post returns. */
    private boolean cancelled;

    /**
     * An emitter.
     *
     * @param meter     the meter
     * @param spool     the spool
     * @param transport the transport supplier, read on each send (null, or a null transport: nothing is sent, the spool keeps everything)
     * @param clock     the clock, in milliseconds
     */
    public UsageEmitter(final UsageMeter meter, final UsageSpool spool, final Supplier<Transport> transport, final LongSupplier clock) {

        this(meter, spool, transport, clock, UsageEmitter::draw);
    }

    /**
     * An emitter whose waits take their random share from {@code shares} (tests).
     *
     * @param meter     the meter
     * @param spool     the spool
     * @param transport the transport supplier (null or a null transport: nothing is sent)
     * @param clock     the clock, in milliseconds
     * @param shares    the random share of each wait, in {@code [0, 1)} (any other value counts as 0)
     */
    UsageEmitter(final UsageMeter meter, final UsageSpool spool, final Supplier<Transport> transport, final LongSupplier clock, final DoubleSupplier shares) {

        this.meter = meter;
        this.spool = spool;
        this.transport = transport;
        this.clock = clock;
        this.shares = shares;
    }

    /** A random share in {@code [0, 1)} from the usage package's shared source (never a new generator per call). */
    private static double draw() {

        return UsageMeter.random().nextDouble();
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

        return new Status(lastStatus, sent.get(), spool.dropped(), spool.pendingRecords(), meter.invalid(), meter.overflowed(),
                ageOf(spool.oldestPendingAt()));
    }

    /**
     * The age of a pending batch by the emitter's clock.
     *
     * @param at the batch's write date, or a negative value for none
     * @return its age in milliseconds (never negative), or null without a batch or when the clock fails
     */
    private Long ageOf(final long at) {

        if (at < 0) {
            return null;
        }
        try {
            return Math.max(0, clock.getAsLong() - at);
        } catch (RuntimeException e) {
            return null; // a failing clock: no age rather than a made-up one
        }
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
     * @param oldestPendingAgeMs age in milliseconds of the oldest batch waiting in the spool (since round 68: batches go oldest first, so a batch
     *                   the calorimeter keeps answering "later" holds the newer ones and this age grows), or null when nothing waits, the clock
     *                   fails or the figures come from an emitter before round 68 (left out of the JSON)
     * @author David CABILLIC
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Status(int lastStatus, long sent, long dropped, long pending, long invalid, long overflowed, Long oldestPendingAgeMs) {

        /**
         * Figures without the age of the oldest pending batch (the form before round 68).
         *
         * @param lastStatus last HTTP status of the calorimeter: 0 never reached, -1 unreachable
         * @param sent       records acknowledged since startup
         * @param dropped    records dropped by the spool since it began
         * @param pending    records waiting in the spool
         * @param invalid    measures the meter refused
         * @param overflowed keys merged into {@code _overflow}
         */
        public Status(final int lastStatus, final long sent, final long dropped, final long pending, final long invalid, final long overflowed) {

            this(lastStatus, sent, dropped, pending, invalid, overflowed, null);
        }

        /**
         * The figures of two emitters of one component (counters and readings): counts summed; the status that tells the most: a failure
         * (unreachable or not 2xx) before a success, a success before "never reached"; the older of the two oldest pending batches.
         *
         * @param other the other emitter's figures; null: these
         * @return the sum
         */
        public Status plus(final Status other) {

            if (other == null) {
                return this;
            }
            return new Status(telling(lastStatus, other.lastStatus), sent + other.sent, dropped + other.dropped, pending + other.pending,
                    invalid + other.invalid, overflowed + other.overflowed, older(oldestPendingAgeMs, other.oldestPendingAgeMs));
        }

        /** The larger of two ages, either of which may be absent. */
        private static Long older(final Long a, final Long b) {

            if (a == null) {
                return b;
            }
            return b == null ? a : Long.valueOf(Math.max(a, b));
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

    /**
     * Moves the closed windows into the spool, then tries to send. A pass stops before its next batch once it has spent {@link #PASS_BUDGET_MS}
     * (60 s) by the emitter's clock: the service's scheduler is held at most that plus one send, and the next tick goes on from the oldest batch
     * left. A send in progress is cut by {@link #closeWithin(Duration)} once its budget has passed; after that cut, a tick still spools but posts
     * nothing.
     */
    public synchronized void tick() {

        try {
            final long started = clock.getAsLong();
            final List<UsageRecord> closed = meter.drain(started);
            for (int i = 0; i < closed.size(); i += MAX_BATCH) {
                spool.append(closed.subList(i, Math.min(closed.size(), i + MAX_BATCH)));
            }
            send(() -> stopped() || after(started) - started >= PASS_BUDGET_MS);
        } catch (RuntimeException e) {
            // never an exception towards the service
        }
    }

    /**
     * On service shutdown: the current window too (incomplete, but counted), then one last send of every pending batch, each bounded only by the
     * transport's own request timeout, after a {@link #tick()} that is sending. Kept as it was for the services that want everything flushed before they
     * stop (a replica that may never start again leaves nothing behind when the calorimeter answers); {@link #closeWithin(Duration)} bounds the wait.
     * A failing clock still spools every window (nothing is sent: the send reads the clock); after a bounded close that gave up, nothing is sent.
     */
    public synchronized void close() {

        try {
            spoolAll(nowOrFloor());
            nextTry = 0;
            send(this::stopped);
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
     * Bounded shutdown: {@link #spoolAll(long)}, then at most one send pass of the pending batches, on a daemon thread. Once {@code budget} has
     * passed, the emitter is cut: the last send is interrupted, and so is a {@link #tick()} that is sending on the service's scheduler (its request
     * is cancelled, the interrupt this causes is cleared when its post returns, so the scheduler's thread leaves as it came); no send pass of this
     * emitter posts again, even through a transport that ignores interrupts (its post in progress ends when the transport returns, and an answer
     * it still gets is applied). A batch whose request was cut stays in the spool and is sent by the next emitter on the same folder: if the
     * calorimeter had taken it, the resend is a duplicate by id, counted once; a kill during the send gives the same. Never throws; returns within
     * {@code budget} plus the spool's disk write. A null, zero or negative budget spools, sends nothing and cuts at once; a failing clock spools and
     * sends nothing (the send reads the clock). A service's own interrupt that reaches the thread after the cut's and before its post returns is
     * cleared with it (unavoidable without the thread's cooperation; harmless for an executor being shut down, whose worker checks its state).
     *
     * @param budget the longest wait for the last send, a tick that is sending included
     */
    public void closeWithin(final Duration budget) {

        spoolAll(nowOrFloor());
        if (budget == null || budget.isZero() || budget.isNegative()) {
            cut(null);
            return;
        }
        final Thread last = new Thread(this::lastSend, "gluonify-usage-last-send");
        last.setDaemon(true);
        last.start();
        if (!joined(last, budget)) {
            cut(last);
        }
    }

    /**
     * Gives up sending: no pass posts again; the last send and the post in progress, a tick's included, are interrupted.
     *
     * @param last the thread of the last send, or null
     */
    private void cut(final Thread last) {

        shut.set(true);
        if (last != null) {
            last.interrupt();
        }
        synchronized (postGuard) {
            if (poster != null && !poster.isInterrupted()) {
                cancelled = true;
                poster.interrupt();
            }
        }
    }

    /** True when the current pass must end before its next batch: the emitter was cut, or the current thread was interrupted. */
    private boolean stopped() {

        return shut.get() || Thread.currentThread().isInterrupted();
    }

    /** The clock, or {@code Long.MIN_VALUE} when it fails: a shutdown still spools every window. */
    private long nowOrFloor() {

        try {
            return clock.getAsLong();
        } catch (RuntimeException e) {
            return Long.MIN_VALUE;
        }
    }

    /**
     * Waits for {@code last} at most {@code budget}.
     *
     * @param last   the thread of the last send
     * @param budget the longest wait (at least one millisecond: {@code join(0)} would wait forever; at most {@code Long.MAX_VALUE} ms)
     * @return true if the thread ended in time
     */
    private static boolean joined(final Thread last, final Duration budget) {

        try {
            last.join(budget.compareTo(LONGEST) >= 0 ? Long.MAX_VALUE : Math.max(1, budget.toMillis()));
            return !last.isAlive();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** The last send pass of {@link #closeWithin(Duration)}: skipped, or stopped before its next batch, once the closing service gave up waiting. */
    private synchronized void lastSend() {

        if (stopped()) {
            return;
        }
        try {
            nextTry = 0;
            send(this::stopped);
        } catch (RuntimeException e) {
            // shut down anyway: the spool keeps what it holds
        }
    }

    /**
     * Sends the pending batches from the oldest, until a failure, an interrupted post or {@code stop}, checked before each batch.
     *
     * @param stop true when the pass must end before its next batch
     */
    private void send(final BooleanSupplier stop) {

        final long now = clock.getAsLong();
        spool.trim(now);
        if (now < nextTry) {
            return;
        }
        final Transport t = transport == null ? null : transport.get();
        if (t == null) {
            return;
        }
        for (final UsageSpool.Batch b : spool.pending()) {
            if (stop.getAsBoolean()) {
                return;
            }
            final Reply reply = post(t, b);
            if (reply == null) {
                return;
            }
            lastStatus = reply.status();
            if (!settle(b, reply.status())) {
                final long answered = after(now);
                held.refused(b, reply, answered);
                nextTry = answered + jittered(retryWait(reply), asked(reply));
                return;
            }
            held.passed(b);
        }
    }

    /**
     * The time a post ended, from which the wait before the next try counts (a post may take up to the send timeout).
     *
     * @param before the time the pass started
     * @return the clock now, never before {@code before}; {@code before} if the clock fails
     */
    private long after(final long before) {

        try {
            return Math.max(before, clock.getAsLong());
        } catch (RuntimeException e) {
            return before;
        }
    }

    /**
     * Posts a batch, unless the emitter was cut; a cut during the post interrupts it.
     *
     * @param t the transport
     * @param b the batch
     * @return the answer ({@link #UNREACHABLE} on a failure), or null if the emitter was cut (before the post, or during it without an answer:
     *         a transport that turns the interrupt into an exception is not "unreachable") or the thread interrupted (an interrupt that does not
     *         come from a cut is kept)
     */
    private Reply post(final Transport t, final UsageSpool.Batch b) {

        if (!enter()) {
            return null;
        }
        final Reply reply;
        final boolean cutDuring;
        try {
            reply = attempt(t, b);
        } finally {
            cutDuring = leave() || shut.get(); // the last send's own cut: interrupted before the guard, so not marked
        }
        return cutDuring && (reply == null || reply.status() < 0) ? null : reply;
    }

    /**
     * One call of the transport.
     *
     * @param t the transport
     * @param b the batch
     * @return the answer, {@link #UNREACHABLE} on a failure, or null if the thread was interrupted (the flag is restored)
     */
    private static Reply attempt(final Transport t, final UsageSpool.Batch b) {

        try {
            final Reply reply = t.send(body(b.lines()));
            return reply == null ? UNREACHABLE : reply;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | RuntimeException e) {
            return UNREACHABLE;
        }
    }

    /**
     * Registers the current thread as the one inside the transport, unless the emitter was cut.
     *
     * @return false when the emitter was cut: nothing is posted
     */
    private boolean enter() {

        synchronized (postGuard) {
            if (shut.get()) {
                return false;
            }
            poster = Thread.currentThread();
            return true;
        }
    }

    /**
     * The current thread has left the transport: the interrupt a cut gave it, if any, is cleared.
     *
     * @return true if a cut interrupted this post
     */
    private boolean leave() {

        synchronized (postGuard) {
            poster = null;
            if (!cancelled) {
                return false;
            }
            cancelled = false;
            Thread.interrupted(); // the cut's own interrupt: the service's thread leaves as it came
            return true;
        }
    }

    /** Applies the answer to the batch: {@code true} if the batch is done with (sent or dropped), {@code false} if the sending must wait. */
    private boolean settle(final UsageSpool.Batch b, final int status) {

        if (status >= 200 && status < 300) {
            spool.remove(b);
            sent.addAndGet(b.lines().size());
            backoff = 0;
            conflicts = 0;
            return true;
        }
        if (status == 400 || status == 413 || status == 422) { // the batch will never go through: dropped and counted (the seq gap shows it to the calorimeter)
            spool.drop(b);
            conflicts = 0;
            return true;
        }
        return false; // 401, 403, 429, 5xx, unreachable: tried again later
    }

    /**
     * The wait before the next try after an answer that means "later" ({@link #settle} false), before its random share; updates the doubling backoff.
     * A {@code Retry-After} is honoured within {@code [MIN_BACKOFF, MAX_BACKOFF]}. The first {@link #SHORT_CONFLICTS} consecutive 503
     * {@link #LATE_BOOKING_CONFLICT} (another replica books the same late ids) wait the {@code Retry-After} (or {@code MIN_BACKOFF}) and leave the
     * backoff as it is; from the next one the backoff doubles from the larger of itself and the {@code Retry-After}, up to {@code MAX_BACKOFF}
     * (a long or permanent conflict backs off like a 5xx). A 503 {@link #LATE_BATCH_PARTIAL} (part of the batch was booked) waits the
     * {@code Retry-After} and resets the backoff; any other answer doubles it, from {@code MIN_BACKOFF} to {@code MAX_BACKOFF}, and waits at
     * least the {@code Retry-After}. Any answer but a conflict resets the count of conflicts.
     *
     * @param reply the answer
     * @return the wait in milliseconds, in {@code [MIN_BACKOFF, MAX_BACKOFF]}
     */
    private long retryWait(final Reply reply) {

        final long asked = asked(reply);
        if (reply.status() == 503 && LATE_BOOKING_CONFLICT.equals(reply.code())) {
            return conflictWait(asked);
        }
        conflicts = 0;
        if (reply.status() == 503 && LATE_BATCH_PARTIAL.equals(reply.code())) {
            backoff = 0;
            return asked;
        }
        backoff = Math.max(asked, backoff == 0 ? MIN_BACKOFF : Math.min(MAX_BACKOFF, backoff * 2));
        return backoff;
    }

    /**
     * The wait after a {@link #LATE_BOOKING_CONFLICT}: its {@code Retry-After} for the first {@link #SHORT_CONFLICTS} in a row, then doubling.
     *
     * @param asked the answer's {@code Retry-After}, within the bounds
     * @return the wait in milliseconds
     */
    private long conflictWait(final long asked) {

        conflicts = Math.min(conflicts + 1, SHORT_CONFLICTS + 1);
        if (conflicts <= SHORT_CONFLICTS) {
            return asked;
        }
        backoff = Math.max(asked, Math.min(MAX_BACKOFF, Math.max(backoff, asked) * 2));
        return backoff;
    }

    /** The answer's {@code Retry-After} within {@code [MIN_BACKOFF, MAX_BACKOFF]}, or {@code MIN_BACKOFF} without one. */
    private static long asked(final Reply reply) {

        final long retryAfter = reply.retryAfterMs();
        return retryAfter < 0 ? MIN_BACKOFF : Math.max(MIN_BACKOFF, Math.min(MAX_BACKOFF, retryAfter));
    }

    /**
     * A wait with its random share of up to {@link #JITTER} of it: added below the cap, never above {@code MAX_BACKOFF}; taken off at the cap, never
     * below {@code floor}, so emitters that reach the cap together do not try again together.
     *
     * @param wait  the wait, in {@code [MIN_BACKOFF, MAX_BACKOFF]}
     * @param floor the shortest wait allowed: the answer's {@code Retry-After} within the bounds, or {@code MIN_BACKOFF}
     * @return the wait to apply
     */
    private long jittered(final long wait, final long floor) {

        final double drawn = shares.getAsDouble();
        final double share = drawn >= 0 && drawn < 1 ? drawn : 0;
        final long part = (long) (wait * JITTER * share);
        return wait < MAX_BACKOFF ? Math.min(MAX_BACKOFF, wait + part) : Math.max(floor, wait - part);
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
     * {@link #http(String, Path, Duration)} with {@link #SEND_TIMEOUT}.
     *
     * @param url       the calorimeter's address
     * @param tokenFile the file of the calorimeter service token, re-read on each send (null: no token)
     * @return the transport
     */
    public static Transport http(final String url, final Path tokenFile) {

        return http(url, tokenFile, SEND_TIMEOUT);
    }

    /**
     * HTTP transport to {@code <url>/v1/usage/records} with the token re-read on each send from {@code tokenFile} (a service token is renewed by
     * the platform without a restart). HTTP client created on the first send (native image: never in a static field). The token is never logged.
     * {@link Transport#send(String)} reads a 2xx answer's status only; of any other answer it reads the {@code Retry-After} (a number of seconds:
     * an HTTP-date or anything else is ignored) and at most {@link #MAX_ERROR_BODY} bytes of the body for its JSON {@code code} field, never
     * logged. The whole exchange, body included, is bounded by {@code timeout}; an interrupted send cancels its request. A malformed address
     * (not an absolute {@code http} or {@code https} URL with a host) never throws here: every send of the transport returned then fails with an
     * {@code IOException} whose fixed message names the setting, never the address. A token that is not visible ASCII (an inner line break, a
     * control or non-ASCII character) fails the send with a fixed message, never the token.
     *
     * @param url       the calorimeter's address
     * @param tokenFile the file of the calorimeter service token (null: no token)
     * @param timeout   the timeout of a send ({@link #SEND_TIMEOUT} recommended)
     * @return the transport
     */
    public static Transport http(final String url, final Path tokenFile, final Duration timeout) {

        return UsageHttpTransport.of(url == null ? null : stripTrailingSlashes(url) + "/v1/usage/records", tokenFile, timeout);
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

    /**
     * {@link #fromEnvironment(java.util.function.UnaryOperator, Duration)} with {@link #SEND_TIMEOUT}.
     *
     * @param env reads an environment variable
     * @return the transport supplier
     */
    public static Supplier<Transport> fromEnvironment(final java.util.function.UnaryOperator<String> env) {

        return fromEnvironment(env, SEND_TIMEOUT);
    }

    /** For tests: the body of a batch. */
    static List<String> lines(final List<UsageRecord> records) {
        List<String> out = new ArrayList<>();
        for (UsageRecord r : records) out.add(r.toJson());
        return out;
    }
}
