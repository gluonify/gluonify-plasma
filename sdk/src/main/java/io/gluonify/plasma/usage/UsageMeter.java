package io.gluonify.plasma.usage;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongSupplier;

/**
 * Usage counters of an emitter, per one-minute window aligned on the clock ({@code metering.md} § 4.2) and per key {@code (env, org, app, appUuid, kind, unit, dims)}.
 * {@link #add} never blocks (one concurrent table per window; it waits only while a drain seals that very window); {@link #drain} returns the closed windows
 * as records, numbered by an increasing {@code seq}. An add that lands in a window already drained (late) is drained at the next pass: see {@link Mode}.
 * A unit outside THIS service's catalog, or a non-enumerated dimension, is refused ({@link #invalid()} counts it, never an exception).
 * Beyond {@code maxKeysPerWindow} keys in a window, the following ones are merged into {@code app = _overflow} of the same organization (§ 4.4): never dropped.
 *
 * @author David CABILLIC
 */
public final class UsageMeter {
    private static final String INTERNAL_SUFFIX = "|internal";
    public static final String OVERFLOW = "_overflow";

    /** How long a counting meter keeps the sums of a drained window after its end, for a late add (five windows). */
    static final long RETAINED_MS = 5 * UsageRecord.WINDOW_MS;
    /** The source of the counting meters' start components, created at its first use (see {@link #random()}). */
    private static final AtomicReference<SecureRandom> SOURCE = new AtomicReference<>();

    /**
     * What the meter holds, which decides the record ids and what a late add becomes ({@code metering.md} § 4.1).
     *
     * @author David CABILLIC
     */
    public enum Mode {

        /**
         * Readings, and the default: {@code id = sha256(service|replica|window|key)}, the same in every process that reads the same quantity under the same
         * (logical) replica, so that the calorimeter counts it once. A late add is drained as a record of its own with the same id, which replaces the
         * first one when it comes from the same emitter sequence (a re-read replaces a reading). An add of the current time (the overloads without a
         * time) that a drain overtakes (its window drained since the clock was read, or sealed at the moment the add reached it) moves to the window
         * after the latest sealed one, so that it never becomes a record of the drained window's id (the calorimeter would take that record as a
         * revision and replace the drained sum by the add alone). An add at an explicit time always stays in its window, drained or sealed under it
         * (since round 68): it is drained as a record of that window's id with the emitter's next {@code seq}, so that a reading of the same slot by
         * another emitter sequence (a failover, a restart) has the same id and is counted once; before round 68 an explicit-time add that a seal
         * overtook moved to the next window, a second id for the same slot. An explicit-time caller therefore adds one reading per key and window
         * (a later one of the same sequence replaces it): several explicit-time adds of one key in one window are summed only while the window is
         * open; use {@link #COUNTING} for counts.
         */
        SHARED,

        /**
         * Counts (additive quantities): the id also carries a component drawn when the meter is created, so that a restart, a replacement or a second
         * replica under the same name counting in the same window is a record of its own, counted too. A late add is drained as the window's full revised
         * sum under the same id with the next {@code seq} (a revision, which replaces the first record); five minutes after the window's
         * end, the meter no longer knows that sum and the late add gets an id of its own, counted beside the first record.
         */
        COUNTING
    }

    private final String service;
    private final String replica;
    private final String node;
    private final String version;
    private final String env;
    private final int maxKeysPerWindow;
    private final LongSupplier clock;
    private final SeqSource seqs;
    private final Mode mode;
    /** Component of the counting ids drawn at creation (null when {@link Mode#SHARED}). */
    private final String start;
    private final ConcurrentHashMap<Long, Window> windows = new ConcurrentHashMap<>();
    private final AtomicLong invalid = new AtomicLong();
    private final AtomicLong overflowed = new AtomicLong();
    /** Counting mode: the sums of the windows drained in the last {@link #RETAINED_MS}, per window and key (guarded by this meter's monitor). */
    private final TreeMap<Long, Map<String, BigDecimal>> drained = new TreeMap<>();
    /** Counting mode: the latest window whose sums were forgotten (guarded by this meter's monitor). */
    private long forgottenThrough = Long.MIN_VALUE;
    /** The start of the latest window a drain sealed: a stale add of a shared meter moves past it. */
    private final AtomicLong lastSealed = new AtomicLong(Long.MIN_VALUE);
    /** Test seam: runs before the lookup of an add's window, where a drain can remove that window. */
    private final AtomicReference<Runnable> lookupHook = new AtomicReference<>(UsageMeter::noHook);
    /** Test seam: runs between the lookup of an add's window and its lock, where a drain can seal that window. */
    private final AtomicReference<Runnable> lockHook = new AtomicReference<>(UsageMeter::noHook);

    /** Source of sequence numbers (persisted by {@link UsageSpool}, in memory otherwise). */
    public interface SeqSource {
        long next();

        long epoch();
    }

    /** In-memory sequence, restarting from 1 at each startup (epoch = creation date). */
    public static SeqSource memorySeq(final long epoch) {
        AtomicLong n = new AtomicLong();
        return new SeqSource() {
            @Override
            public long next() { return n.incrementAndGet(); }

            @Override
            public long epoch() { return epoch; }
        };
    }

    private static final class Cell {
        final UsageRecord.Subject subject;
        final String unit;
        final TreeMap<String, String> dims;
        final boolean internal;
        final String onBehalfOf;
        BigDecimal sum = BigDecimal.ZERO;

        Cell(final UsageRecord.Subject subject, final String unit, final TreeMap<String, String> dims, final boolean internal, final String onBehalfOf) {
            this.subject = subject;
            this.unit = unit;
            this.dims = dims;
            this.internal = internal;
            this.onBehalfOf = onBehalfOf;
        }

        synchronized void add(final BigDecimal q) { sum = sum.add(q); }

        synchronized BigDecimal total() { return sum; }

        /** The cell's key in its window, which also names its record ({@link UsageRecord#key} plus the attribution). */
        String key(final String env) {
            return UsageRecord.key(env, subject, unit, dims) + (internal ? INTERNAL_SUFFIX : "") + (onBehalfOf == null ? "" : "|for=" + onBehalfOf);
        }
    }

    /** The cells of one window; sealed by the drain under the write lock, after which an add takes a fresh window (a late add). */
    private static final class Window {
        final ConcurrentHashMap<String, Cell> cells = new ConcurrentHashMap<>();
        final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        /** Guarded by {@link #lock}. */
        boolean closed;
    }

    /** Who emits: the service, its replica and node, its version and the environment (null or blank: {@code PRD}). */
    public record Identity(String service, String replica, String node, String version, String env) {
    }

    /** What is measured: the unit, its dimensions and the quantity. */
    public record Measure(String unit, Map<String, String> dims, BigDecimal quantity) {
    }

    /** How a measure is attributed: usage by a platform service ({@code internal}) and the organisation it acts for, or null. */
    public record Attribution(boolean internal, String onBehalfOf) {
    }

    /**
     * Creates a meter.
     *
     * @param identity        who emits
     * @param maxKeysPerWindow most keys kept per window; beyond, they are merged into {@code _overflow}
     * @param clock           the time source, in milliseconds
     * @param seqs            the source of the record numbers
     */
    public UsageMeter(final Identity identity, final int maxKeysPerWindow, final LongSupplier clock, final SeqSource seqs) {
        this(identity, maxKeysPerWindow, clock, seqs, Mode.SHARED);
    }

    /**
     * Creates a meter of the given mode: {@link Mode#COUNTING} for a service's counts, {@link Mode#SHARED} for readings. A counting meter draws its
     * start component here: create it at run time (at startup), never in a static initializer of a native image, where every process would share it.
     *
     * @param identity         who emits
     * @param maxKeysPerWindow most keys kept per window; beyond, they are merged into {@code _overflow}
     * @param clock            the time source, in milliseconds
     * @param seqs             the source of the record numbers
     * @param mode             what the meter holds; null: {@link Mode#SHARED}
     */
    public UsageMeter(final Identity identity, final int maxKeysPerWindow, final LongSupplier clock, final SeqSource seqs, final Mode mode) {
        this.mode = mode == null ? Mode.SHARED : mode;
        this.start = this.mode == Mode.COUNTING ? drawStart() : null;
        this.service = identity.service();
        this.replica = identity.replica();
        this.node = identity.node();
        this.version = identity.version();
        this.env = identity.env() == null || identity.env().isBlank() ? "PRD" : identity.env();
        this.maxKeysPerWindow = Math.max(1, maxKeysPerWindow);
        this.clock = clock;
        this.seqs = seqs;
    }

    public String service() { return service; }

    /**
     * What the meter holds.
     *
     * @return its mode
     */
    public Mode mode() { return mode; }

    /** 128 random bits in hexadecimal, never logged nor serialized as such (only hashed into the ids). */
    private static String drawStart() {
        final byte[] bits = new byte[16];
        random().nextBytes(bits);
        return HexFormat.of().formatHex(bits);
    }

    /**
     * The class's source of random bits, created at its first use (at run time: a {@code SecureRandom} built while the native image is built would
     * be frozen into it) and shared by every meter and by the emitters' jitter ({@code SecureRandom} is thread-safe).
     *
     * @return the shared source
     */
    static SecureRandom random() {
        final SecureRandom known = SOURCE.get();
        if (known != null) return known;
        SOURCE.compareAndSet(null, new SecureRandom());
        return SOURCE.get();
    }

    private static final BigDecimal GB_HOUR_BYTE_SECONDS = BigDecimal.valueOf(1L << 30).multiply(BigDecimal.valueOf(3600));
    private static final BigDecimal MB = BigDecimal.valueOf(1L << 20);

    /** GB x h of a volume of {@code bytes} kept for {@code seconds} s (GB = 2^30 bytes), 9 decimal places, rounded down. */
    public static BigDecimal gbHours(final long bytes, final long seconds) {
        return BigDecimal.valueOf(bytes).multiply(BigDecimal.valueOf(seconds)).divide(GB_HOUR_BYTE_SECONDS, 9, java.math.RoundingMode.DOWN);
    }

    /** MB x s of {@code bytes} kept for {@code seconds} s (MB = 2^20 bytes), 9 decimal places, rounded down. */
    public static BigDecimal mbSeconds(final long bytes, final double seconds) {
        return BigDecimal.valueOf(bytes).multiply(BigDecimal.valueOf(seconds)).divide(MB, 9, java.math.RoundingMode.DOWN);
    }

    /** Refused units (not in the service's catalog, unknown dimension, negative quantity). */
    public long invalid() { return invalid.get(); }

    /** Keys merged into {@code _overflow}. */
    public long overflowed() { return overflowed.get(); }

    /**
     * Adds {@code quantity} to the current window. In {@link Mode#SHARED}, an add whose window a drain sealed after the clock was read goes to the
     * window after the latest sealed one: it is never a record of an already drained window's id.
     */
    public boolean add(final UsageRecord.Subject subject, final String unit, final Map<String, String> dims, final BigDecimal quantity) {
        return add(clock.getAsLong(), subject, new Measure(unit, dims, quantity), new Attribution(false, null), true);
    }

    public boolean add(final UsageRecord.Subject subject, final String unit, final Map<String, String> dims, final long quantity) {
        return add(subject, unit, dims, BigDecimal.valueOf(quantity));
    }

    /**
     * Adds {@code quantity} to the window that contains {@code at} (ms). {@code internal}/{@code onBehalfOf}: usage by a platform service (§ 3.5).
     * False if the unit is refused.
     *
     * @param at          the time, in milliseconds
     * @param subject     who the usage is for
     * @param measure     the unit, dimensions and quantity
     * @param attribution internal usage and on-behalf-of organisation
     * @return false if the unit is refused
     */
    public boolean add(final long at, final UsageRecord.Subject subject, final Measure measure, final Attribution attribution) {
        return add(at, subject, measure, attribution, false);
    }

    /**
     * Adds a measure.
     *
     * @param at          the time, in milliseconds
     * @param subject     who the usage is for
     * @param measure     the unit, dimensions and quantity
     * @param attribution internal usage and on-behalf-of organisation
     * @param current     true when {@code at} is the clock read by this meter (shared mode: a window drained since moves the add forward)
     * @return false if the unit is refused
     */
    private boolean add(final long at, final UsageRecord.Subject subject, final Measure measure, final Attribution attribution, final boolean current) {
        final String unit = measure.unit();
        final Map<String, String> dims = measure.dims();
        final BigDecimal quantity = measure.quantity();
        final boolean internal = attribution.internal();
        final String onBehalfOf = attribution.onBehalfOf();
        final UsageUnit u = UsageCatalog.get(unit);
        if (u == null || !u.service().equals(service) || quantity == null || quantity.signum() < 0 || subject == null || !dimsAllowed(u, dims)) {
            invalid.incrementAndGet();
            return false;
        }
        if (quantity.signum() == 0) return true;
        final long window = at - Math.floorMod(at, UsageRecord.WINDOW_MS);
        final Cell entry = new Cell(subject, unit, new TreeMap<>(dims == null ? Map.of() : dims), internal || u.internal(), onBehalfOf);
        final boolean forward = current && mode == Mode.SHARED;
        long target = window;
        boolean strict = forward;
        while ((strict && target <= lastSealed.get()) || !addTo(target, entry, quantity, strict)) {
            target = retarget(target, forward);
            strict = forward && target < aheadLimit();
        }
        return true;
    }

    /**
     * The latest window a shared add may move to: the one after the current window (the calorimeter refuses a record dated more than five minutes
     * ahead). Without a clock, no limit.
     *
     * @return the start of that window
     */
    private long aheadLimit() {
        final long now = safeNow();
        return now == Long.MIN_VALUE ? Long.MAX_VALUE : now - Math.floorMod(now, UsageRecord.WINDOW_MS) + UsageRecord.WINDOW_MS;
    }

    /**
     * Where an add goes when a drain sealed its window before the add reached it (a stale add). Counting: the same window, which the drain
     * forgot nothing of: the next drain revises its full sum. Shared, at an explicit time: the same window (a fresh one, the sealed one was
     * removed), drained as a record of that window's id, the id any other reader of the same slot gives (since round 68). Shared, at the current
     * time: the window after the latest one sealed, so that no record of the drained window's id carries only this add (the calorimeter would
     * take it as a revision and replace the drained sum by it); the count stays, shifted by at most the add's own delay. Never beyond the window
     * after the current one ({@link #aheadLimit()}): after two full drains in the same minute (a shutdown that drains more than {@code spoolAll}
     * then {@code close}), an add of that minute is again a record of a drained window's id.
     *
     * @param window  the window that was sealed
     * @param forward true for a shared add of the current time
     * @return the window to try next
     */
    private long retarget(final long window, final boolean forward) {
        return forward ? Math.min(Math.max(window, lastSealed.get()) + UsageRecord.WINDOW_MS, aheadLimit()) : window;
    }

    /** The default test seam: nothing. */
    private static void noHook() {
        // no test hook installed
    }

    /**
     * Test seam: {@code hook} runs once per window lookup of {@link #add}, between the lookup and the lock (a drain run there seals the window the add
     * holds). Null removes it.
     *
     * @param hook what to run
     */
    void beforeLock(final Runnable hook) {
        lockHook.set(hook == null ? UsageMeter::noHook : hook);
    }

    /**
     * Test seam: {@code hook} runs once per window lookup of {@link #add}, before the lookup (a drain run there removes the window, and the lookup
     * creates a fresh one). Null removes it.
     *
     * @param hook what to run
     */
    void beforeLookup(final Runnable hook) {
        lookupHook.set(hook == null ? UsageMeter::noHook : hook);
    }

    /**
     * Adds {@code quantity} to the cell of {@code entry} in the window that starts at {@code start}, unless a drain sealed it after the lookup.
     *
     * @param start    the window's start
     * @param entry    the key's cell, used when the window has none yet
     * @param quantity the quantity
     * @param forward  true when a window already drained counts as sealed (a fresh one created after the drain removed it)
     * @return false if the window was sealed (nothing added)
     */
    private boolean addTo(final long start, final Cell entry, final BigDecimal quantity, final boolean forward) {
        lookupHook.get().run();
        final Window w = windows.computeIfAbsent(start, x -> new Window());
        lockHook.get().run();
        final Lock read = w.lock.readLock();
        read.lock();
        try {
            if (w.closed || (forward && start <= lastSealed.get())) return false;
            cellOf(w.cells, entry).add(quantity);
            return true;
        } finally {
            read.unlock();
        }
    }

    /** The window's cell for {@code entry}; beyond {@code maxKeysPerWindow} keys, the {@code _overflow} cell of its organization. */
    private Cell cellOf(final ConcurrentHashMap<String, Cell> cells, final Cell entry) {
        final String k = entry.key(env);
        final Cell c = cells.get(k);
        if (c != null) return c;
        if (cells.size() < maxKeysPerWindow) return cells.computeIfAbsent(k, x -> entry);
        overflowed.incrementAndGet();
        final Cell o = new Cell(new UsageRecord.Subject(entry.subject.org(), OVERFLOW, null, entry.subject.kind(), null), entry.unit, entry.dims, entry.internal, null);
        return cells.computeIfAbsent(o.key(env), x -> o);
    }

    /**
     * Adds {@code quantity} to the window that contains {@code at} (ms).
     *
     * @deprecated since 0.7.2, use {@link #add(long, UsageRecord.Subject, Measure, Attribution)}; removed in the version after.
     */
    @Deprecated(since = "0.7.2", forRemoval = true)
    @SuppressWarnings({"java:S107", "gluonify-native:GN13"})
    public boolean add(final long at, final UsageRecord.Subject subject, final String unit, final Map<String, String> dims, final BigDecimal quantity, final boolean internal, final String onBehalfOf) {
        return add(at, subject, new Measure(unit, dims, quantity), new Attribution(internal, onBehalfOf));
    }

    private static boolean dimsAllowed(final UsageUnit u, final Map<String, String> dims) {
        if (dims == null || dims.isEmpty()) return true;
        return u.acceptsDims(dims);
    }

    /**
     * The records of one closed window, in key order. Counting mode: a window drained before (still known) gives the
     * revised sum under the same id; a forgotten one gives records of their own.
     *
     * @param w         the window's start
     * @param cells     its cells, sealed
     * @param em        the emitter of the records
     * @param forgotten counting mode: the window may have been drained before and its sums are no longer known
     * @param out       where the records go
     */
    private void records(final long w, final Map<String, Cell> cells, final UsageRecord.Emitter em, final boolean forgotten, final List<UsageRecord> out) {
        final List<Map.Entry<String, Cell>> entries = new ArrayList<>(cells.entrySet());
        entries.sort(Map.Entry.comparingByKey());
        for (Map.Entry<String, Cell> e : entries) {
            final String k = e.getKey();
            final Cell c = e.getValue();
            final BigDecimal sum = c.total(); // positive: a cell is created and added to under one read lock, which the drain waits for
            final UsageUnit u = UsageCatalog.get(c.unit);
            final long seq = seqs.next();
            final BigDecimal quantity = mode == Mode.COUNTING && !forgotten ? drained.computeIfAbsent(w, x -> new HashMap<>()).merge(k, sum, BigDecimal::add) : sum;
            out.add(new UsageRecord(UsageRecord.id(service, replica, w, idKey(k, forgotten, seq)), seq, em, env, w, c.subject, c.unit, c.dims, quantity, c.internal,
                    c.onBehalfOf, u.billable() ? "billable" : "indicative"));
        }
    }

    /** What the id is computed from besides the service, the replica and the window: the key, plus the start and a late mark in counting mode. */
    private String idKey(final String key, final boolean forgotten, final long seq) {
        if (mode == Mode.SHARED) return key;
        final String counted = key + "|start=" + start;
        return forgotten ? counted + "|late=" + seq : counted;
    }

    /** Records of the closed windows (end <= now), removed from the counters. */
    public List<UsageRecord> drain() {
        return drain(clock.getAsLong());
    }

    /**
     * Every window, the current one and any later one included (service shutdown, {@link UsageEmitter#spoolAll(long)}).
     *
     * @param now the time of the drain, in milliseconds (counting mode: the drained sums are kept {@link #RETAINED_MS} after the window's end from then)
     * @return the records of every window
     */
    synchronized List<UsageRecord> drainAll(final long now) {
        return drainUpTo(Long.MAX_VALUE, now);
    }

    /** All the windows closed at {@code now}; with {@code now = Long.MAX_VALUE}, the current window too (service shutdown). */
    public synchronized List<UsageRecord> drain(final long now) {
        return drainUpTo(now, now == Long.MAX_VALUE ? safeNow() : now);
    }

    /**
     * Seals and drains the windows that end at or before {@code cutoff} (all of them for {@code Long.MAX_VALUE}), oldest first, then forgets the drained
     * sums older than {@link #RETAINED_MS} at {@code now}. Called under this meter's monitor.
     */
    private List<UsageRecord> drainUpTo(final long cutoff, final long now) {
        final List<Map.Entry<Long, Window>> closed = new ArrayList<>();
        for (Map.Entry<Long, Window> e : windows.entrySet()) if (cutoff == Long.MAX_VALUE || e.getKey() + UsageRecord.WINDOW_MS <= cutoff) closed.add(e);
        closed.sort(Map.Entry.comparingByKey());
        final UsageRecord.Emitter em = new UsageRecord.Emitter(service, replica, node, version, seqs.epoch());
        final List<UsageRecord> out = new ArrayList<>();
        for (Map.Entry<Long, Window> e : closed) {
            final long w = e.getKey();
            seal(w, e.getValue());
            records(w, e.getValue().cells, em, w <= forgottenThrough && !drained.containsKey(w), out);
        }
        forget(now);
        return out;
    }

    /** The clock, or {@code Long.MIN_VALUE} when it fails (a shutdown drain still drains: it only keeps no sums). */
    private long safeNow() {
        try {
            return clock.getAsLong();
        } catch (RuntimeException e) {
            return Long.MIN_VALUE;
        }
    }

    /** Seals {@code win} and removes it: an add that took it before waits here, an add after it creates a fresh window. */
    private void seal(final long w, final Window win) {
        final Lock write = win.lock.writeLock();
        write.lock();
        try {
            win.closed = true;
            lastSealed.accumulateAndGet(w, Math::max);
            windows.remove(w, win);
        } finally {
            write.unlock();
        }
    }

    /** Counting mode: drops the sums of the windows that ended more than {@link #RETAINED_MS} before {@code now}. */
    private void forget(final long now) {
        final long horizon = now - UsageRecord.WINDOW_MS - RETAINED_MS;
        if (horizon > now) return; // a clock at the bottom of the range (a failing clock): nothing is old
        final SortedMap<Long, Map<String, BigDecimal>> old = drained.headMap(horizon, true);
        if (old.isEmpty()) return;
        forgottenThrough = Math.max(forgottenThrough, old.lastKey());
        old.clear();
    }
}
