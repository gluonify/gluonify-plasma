package io.gluonify.plasma.usage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Durable queue of unacknowledged usage batches ({@code metering.md} § 4.2), on the emitter's LOCAL disk (never on {@code /distributed/*}):
 * one {@code b-<ms>-<n>-<count>.jsonl} file per batch (one JSON line per record), written to a temporary file then moved (a reader never sees a half-written batch).
 * Bounded: beyond {@code maxRecords} records or {@code maxAgeMs}, the oldest batches are removed and COUNTED ({@link #dropped()}, persisted):
 * the loss is in the customer's favour, and visible to the calorimeter through the {@code seq} gap.
 * <p>Also keeps the emitter's {@code seq} sequence ({@code seq} file: {@code <epoch> <last>}, rewritten at each batch): it survives a restart without a gap.
 * Without a directory ({@code dir == null}), everything stays in memory (lost at restart, same bounds).
 *
 * @author David CABILLIC
 */
public final class UsageSpool implements UsageMeter.SeqSource {

    /**
     * The variable that names a durable spool folder for the whole instance: an absolute folder, kept across restarts and redeploys, private to the
     * instance, set by Strange's process runtime for an instance that holds a calorimeter service token ({@link #defaultDir(UnaryOperator, Path)}).
     */
    public static final String DIR_VARIABLE = "GLUONIFY_USAGE_SPOOL_DIR";

    /** The WARN of a {@link #DIR_VARIABLE} that names no absolute folder (the value itself is not logged). */
    static final String NOT_ABSOLUTE = DIR_VARIABLE + " is set but does not name an absolute folder: the service's own spool folder is used";

    /** Set once {@link #NOT_ABSOLUTE} was logged: one WARN per process (reset by tests). */
    static final AtomicBoolean WARNED = new AtomicBoolean();

    private static final Logger LOG = Logger.getLogger(UsageSpool.class.getName());

    /** A batch file name: {@code b-<ms>-<n>-<count>.jsonl}, each number at most 18 digits (it always fits a long). */
    private static final Pattern NAME = Pattern.compile("b-(\\d{1,18})-(\\d{1,18})-(\\d{1,18})\\.jsonl");

    private final Path dir;
    private final int maxRecords;
    private final long maxAgeMs;
    private final LongSupplier clock;
    private final AtomicLong dropped = new AtomicLong();
    private final List<Batch> memory = new ArrayList<>();
    private long counter;
    private long epoch;
    private long seq;
    /** The records of the batch files at the last listing, or {@code -1} when the spool changed since (guarded by this spool's monitor). */
    private long filed = -1;
    /** The write date of the oldest batch file at the last listing, {@code Long.MAX_VALUE} for none; meaningful while {@code filed >= 0}. */
    private long filedOldest = Long.MAX_VALUE;

    /** A pending batch: its JSON lines, its write date, and its file (null in memory). */
    public record Batch(long at, List<String> lines, Path file) {}

    public UsageSpool(final Path dir, final int maxRecords, final long maxAgeMs, final LongSupplier clock) {
        this.dir = dir;
        this.maxRecords = Math.max(1, maxRecords);
        this.maxAgeMs = Math.max(60_000, maxAgeMs);
        this.clock = clock;
        long now = clock.getAsLong();
        epoch = now;
        if (dir != null) {
            try {
                Files.createDirectories(dir);
                Path f = dir.resolve("seq");
                if (Files.isRegularFile(f)) {
                    String[] p = Files.readString(f, StandardCharsets.UTF_8).trim().split("\\s+");
                    epoch = Long.parseLong(p[0]);
                    seq = Long.parseLong(p[1]);
                }
                Path d = dir.resolve("dropped");
                if (Files.isRegularFile(d)) dropped.set(Long.parseLong(Files.readString(d, StandardCharsets.UTF_8).trim()));
                for (Batch b : pending()) counter = Math.max(counter, seqOf(b.file()) + 1);
            } catch (IOException | RuntimeException e) {
                epoch = now; // unreadable sequence: a new epoch (the calorimeter does not look for a gap between two epochs)
                seq = 0;
            }
        }
    }

    /**
     * The spool folder a service uses when its own spool property is not set: the folder of {@link #DIR_VARIABLE} when the variable holds an
     * absolute path (normalised: no {@code .} nor {@code ..}), otherwise {@code fallback} (the service's current default). An unset or blank
     * variable gives the fallback silently; a relative or malformed value gives it without an exception and with one WARN per process (the value
     * is not logged); the caller logs the folder it uses at start. A service with several spools puts them in subfolders of the folder returned
     * here, with the names it uses today: two spools on one folder would share its {@code seq} file and epoch.
     *
     * @param env      reads an environment variable ({@code System::getenv} in a service)
     * @param fallback the service's current default folder, returned when the variable does not name an absolute folder
     * @return the folder of the variable, or {@code fallback}
     */
    public static Path defaultDir(final UnaryOperator<String> env, final Path fallback) {

        final String value = env.apply(DIR_VARIABLE);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        final Path dir = absolute(value);
        if (dir == null) {
            if (WARNED.compareAndSet(false, true)) {
                LOG.warning(NOT_ABSOLUTE);
            }
            return fallback;
        }
        return dir;
    }

    /** The value as a normalised absolute path, or null when it is relative or not a path. */
    private static Path absolute(final String value) {

        try {
            final Path dir = Path.of(value);
            return dir.isAbsolute() ? dir.normalize() : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    /**
     * {@link #defaultDir(UnaryOperator, Path)} read from the process environment.
     *
     * @param fallback the service's current default folder
     * @return the folder of {@link #DIR_VARIABLE}, or {@code fallback}
     */
    public static Path defaultDir(final Path fallback) {

        return defaultDir(System::getenv, fallback);
    }

    /**
     * Moves the batches left in a service's former spool folder into the folder its spool uses now, so that the records the calorimeter had not
     * acknowledged before the switch are sent from there instead of staying behind, never sent. <b>Caller rule</b>: a service whose resolved spool
     * folder ({@link #defaultDir(UnaryOperator, Path)}) differs from its default before round 67 calls
     * {@code adopt(<former default>, <folder in use>)} once, before it constructs its {@code UsageSpool} on the folder in use (the spool then numbers
     * its own batches after the adopted ones).
     * <p>Each batch keeps its lines (ids and {@code seq} unchanged) and its name, unless {@code to} already holds that name (then a fresh number, the
     * write date and the record count kept, also when another adoption takes the name meanwhile: a batch is never overwritten); it is copied to
     * {@code <name>.adopting} in {@code to}, written to the disk, given its name there in one step (the spool never reads a half-written batch),
     * then removed from {@code from}. The other files of {@code from} ({@code seq}, {@code dropped}) stay. Nothing when both name
     * the same folder or {@code from} holds no batch.
     * <p>Billing: a stop (or a failed delete) between the copy and the removal leaves the batch in both folders: the next start adopts it again and
     * sends it a second time under the same ids, which the calorimeter counts once; nothing is lost and nothing counted twice. A batch that cannot be
     * moved stays in {@code from}, unsent while the service uses {@code to}: one WARN says how many ({@code usage: <n> spooled batches could not be
     * moved from <from> to <to>; they stay there}); the moved ones are said by one INFO. Adopted batches keep their write date: those older than the
     * spool's age bound are dropped at its first trim, counted in {@link #dropped()} (a {@code seq} gap for the calorimeter). Never throws.
     *
     * @param from the service's former spool folder
     * @param to   the folder the spool uses now
     * @return the number of batches moved
     */
    public static int adopt(final Path from, final Path to) {

        return SpoolAdoption.adopt(from, to);
    }

    @Override
    public synchronized long epoch() { return epoch; }

    @Override
    public synchronized long next() {
        return ++seq;
    }

    /** Records dropped since the beginning (persisted), exposed as {@code gluonify_usage_dropped_total}. */
    public long dropped() { return dropped.get(); }

    /** Appends a batch (never an exception: a failing disk keeps the batch in memory). */
    public synchronized void append(final List<UsageRecord> records) {
        if (records.isEmpty()) return;
        List<String> lines = new ArrayList<>(records.size());
        for (UsageRecord r : records) lines.add(r.toJson());
        long now = clock.getAsLong();
        Path file = null;
        if (dir != null) {
            try {
                file = dir.resolve("b-" + now + "-" + (counter++) + "-" + lines.size() + ".jsonl");
                filed = -1;
                write(file, (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                file = null;
            }
        }
        if (file == null) memory.add(new Batch(now, lines, null));
        if (dir != null) {
            try {
                write(dir.resolve("seq"), (epoch + " " + seq).getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                // failing disk: the sequence continues in memory
            }
        }
        trim(now);
    }

    /** Pending batches, from the oldest to the newest. */
    public synchronized List<Batch> pending() {
        List<Batch> out = new ArrayList<>(memory);
        if (dir != null) {
            final List<Path> files = batchFiles();
            for (Path p : files) {
                final Batch b = readBatch(p);
                if (b != null) out.add(b);
            }
        }
        out.sort((a, b) -> a.at() != b.at() ? Long.compare(a.at(), b.at()) : Long.compare(seqOf(a.file()), seqOf(b.file())));
        return out;
    }

    /** The batch files of the directory (regular files named as the spool names them), or an empty list if it cannot be listed. */
    private List<Path> batchFiles() {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "b-*.jsonl")) {
            for (Path p : s) if (NAME.matcher(p.getFileName().toString()).matches() && Files.isRegularFile(p)) files.add(p);
        } catch (IOException e) {
            return List.of();
        }
        return files;
    }

    /** The batch of a file, or {@code null} if it was sent in the meantime ({@code NoSuchFileException}) or is unreadable: left there, removed by age. */
    private static Batch readBatch(final Path p) {
        Matcher m = NAME.matcher(p.getFileName().toString());
        m.matches();
        try {
            List<String> lines = new ArrayList<>();
            for (String l : Files.readAllLines(p, StandardCharsets.UTF_8)) if (!l.isBlank()) lines.add(l);
            return new Batch(Long.parseLong(m.group(1)), lines, p);
        } catch (IOException e) {
            return null;
        }
    }

    /** Number of pending records. */
    public synchronized int size() {
        int n = 0;
        for (Batch b : pending()) n += b.lines().size();
        return n;
    }

    /**
     * Number of pending records, counted from the batch file names ({@code b-<ms>-<n>-<count>.jsonl}) and the batches in memory, without reading any file:
     * cheap enough for {@code GET /q/usage}: the folder is listed again only after a change of this spool (a file another process drops there is
     * seen at the next change). {@link #size()} reads the files and skips a batch that cannot be read. Saturates at {@code Long.MAX_VALUE}.
     *
     * @return the records waiting in the spool
     */
    public synchronized long pendingRecords() {

        long n = 0;
        for (final Batch b : memory) {
            n += b.lines().size();
        }
        if (dir != null) {
            listFiled();
            n = saturated(n, filed);
        }
        return n;
    }

    /**
     * The write date of the oldest pending batch, read like {@link #pendingRecords()} from the batch file names and the batches in memory, without
     * reading any file (the folder is listed again only after a change of this spool).
     *
     * @return the write date in milliseconds of the oldest pending batch, or {@code -1} when the spool is empty
     */
    synchronized long oldestPendingAt() {

        long oldest = Long.MAX_VALUE;
        for (final Batch b : memory) {
            oldest = Math.min(oldest, b.at());
        }
        if (dir != null) {
            listFiled();
            oldest = Math.min(oldest, filedOldest);
        }
        return oldest == Long.MAX_VALUE ? -1 : oldest;
    }

    /** Lists the batch files again when the spool changed since the last listing: their record count (saturated) and oldest write date. */
    private void listFiled() {

        if (filed >= 0) {
            return;
        }
        long n = 0;
        long oldest = Long.MAX_VALUE;
        for (final Path p : batchFiles()) {
            n = saturated(n, countOf(p));
            oldest = Math.min(oldest, atOf(p));
        }
        filedOldest = oldest;
        filed = n;
    }

    /** The write date a batch file name carries (a name that matched {@link #NAME}: at most 18 digits, it fits a long). */
    private static long atOf(final Path p) {

        final String name = p.getFileName().toString();
        return Long.parseLong(name.substring(2, name.indexOf('-', 2))); // after "b-", up to the next dash
    }

    /** {@code a + b} for two counts, or {@code Long.MAX_VALUE} beyond. */
    private static long saturated(final long a, final long b) {

        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }

    /** The record count a batch file name carries (a name that matched {@link #NAME}: at most 18 digits, it fits a long). */
    private static long countOf(final Path p) {

        final String name = p.getFileName().toString();
        return Long.parseLong(name.substring(name.lastIndexOf('-') + 1, name.length() - ".jsonl".length()));
    }

    /** The batch has been acknowledged by the calorimeter. */
    public synchronized void remove(final Batch b) {
        memory.remove(b);
        if (b.file() != null) {
            filed = -1;
            try {
                Files.deleteIfExists(b.file());
            } catch (IOException e) {
                // deleted on the next pass (a resend has no effect: idempotence by id)
            }
        }
    }

    /** Drops a batch refused as a whole (400: it will never go through), counting it. */
    public synchronized void drop(final Batch b) {
        addDropped(b.lines().size());
        remove(b);
    }

    /** Applies the bounds: age, then number of records, removing the oldest. */
    public synchronized void trim(final long now) {
        List<Batch> all = pending();
        int total = 0;
        for (Batch b : all) total += b.lines().size();
        for (Batch b : all) {
            if (now - b.at() <= maxAgeMs && total <= maxRecords) break;
            total -= b.lines().size();
            drop(b);
        }
    }

    private void addDropped(final long n) {
        long v = dropped.addAndGet(n);
        if (dir != null) {
            try {
                write(dir.resolve("dropped"), Long.toString(v).getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                // counted in memory
            }
        }
    }

    private static long seqOf(final Path p) {
        if (p == null) return -1;
        Matcher m = NAME.matcher(p.getFileName().toString());
        return m.matches() ? Long.parseLong(m.group(2)) : -1;
    }

    private void write(final Path target, final byte[] data) throws IOException {
        Path tmp = Files.createTempFile(dir, ".w-", ".tmp");
        try {
            Files.write(tmp, data);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
