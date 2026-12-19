package io.gluonify.plasma.usage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The body of {@link UsageSpool#adopt(Path, Path)}: moves the usage batches left in a service's former spool folder into the folder its spool uses
 * now, before that spool opens. Each batch is copied to a temporary name in the target folder, renamed there (the spool never reads a half-written
 * batch), then removed from the old folder: a stop between the two leaves the batch in both folders, so the next start sends it twice under the same
 * ids, which the calorimeter counts once. Never throws: a batch that cannot be moved stays where it is, said by one WARN. Ported from gluonify-bup's
 * {@code SpoolAdoption} (round 68), wording of its log lines kept.
 *
 * @author David CABILLIC
 */
final class SpoolAdoption {

    /** A batch file of the spool, {@code b-<ms>-<n>-<count>.jsonl} (as {@link UsageSpool} names it). */
    private static final Pattern BATCH = Pattern.compile("b-(\\d{1,18})-(\\d{1,18})-(\\d{1,18})\\.jsonl");

    /** The batch files of a folder, as a glob (each name is then checked against {@link #BATCH}). */
    private static final String GLOB = "b-*.jsonl";

    /** Separator of the parts of a batch name. */
    private static final String DASH = "-";

    /** Suffix of a batch being copied: never matches {@link #BATCH}, overwritten by the next attempt. */
    static final String PART = ".adopting";

    private static final Logger LOG = Logger.getLogger(SpoolAdoption.class.getName());

    private SpoolAdoption() {

        // static helpers only
    }

    /**
     * Moves the batches of {@code from} into {@code to}, keeping each name unless {@code to} already holds it (then a fresh number, the write date and
     * the record count kept); other files ({@code seq}, {@code dropped}) stay. Nothing when both name the same folder or {@code from} holds no batch.
     *
     * @param from the service's former spool folder
     * @param to   the folder the spool uses now
     * @return the number of batches moved
     */
    static int adopt(final Path from, final Path to) {

        if (sameFolder(from, to)) {
            return 0;
        }
        removeOrphans(to);
        final List<Path> batches = batches(from);
        if (batches.isEmpty()) {
            return 0;
        }
        final AtomicLong next = new AtomicLong(Math.max(highestNumber(batches), highestNumber(batches(to))) + 1);
        int moved = 0;
        for (final Path batch : batches) {
            if (move(batch, to, next)) {
                moved++;
            }
        }
        report(from, to, moved, batches.size());
        return moved;
    }

    /**
     * Whether both paths name one folder: the same path once absolute and normalised, or, when both exist, the same file (a symbolic link to the
     * other, a bind mount), which would otherwise renumber every batch in place.
     *
     * @param from the former folder
     * @param to   the folder in use
     * @return true for one folder
     */
    private static boolean sameFolder(final Path from, final Path to) {

        if (from.toAbsolutePath().normalize().equals(to.toAbsolutePath().normalize())) {
            return true;
        }
        try {
            return Files.exists(from) && Files.exists(to) && Files.isSameFile(from, to);
        } catch (IOException e) {
            return false; // not comparable: listed as two folders, as before
        }
    }

    /**
     * Removes the temporary copies ({@code b-*.jsonl.adopting}) an adoption cut by a stop or a crash left in {@code to}: never read by the spool, and
     * never renamed when the next attempt takes a fresh number; their source is still in the former folder.
     *
     * @param to the folder the spool uses now
     */
    private static void removeOrphans(final Path to) {

        if (!Files.isDirectory(to)) {
            return;
        }
        try (DirectoryStream<Path> s = Files.newDirectoryStream(to, GLOB + PART)) {
            for (final Path p : s) {
                deleteQuietly(p);
            }
        } catch (IOException e) {
            // an unreadable folder: the orphans stay, harmless (the spool never reads them)
        }
    }

    /** One INFO with the batches moved, one WARN with those left behind. */
    private static void report(final Path from, final Path to, final int moved, final int found) {

        if (moved > 0) {
            LOG.info(() -> String.format("usage: %d spooled batches moved from %s to %s", moved, from, to));
        }
        if (moved < found) {
            LOG.warning(() -> String.format("usage: %d spooled batches could not be moved from %s to %s; they stay there", found - moved, from, to));
        }
    }

    /** The name {@code b-<ms>-<n>-<count>.jsonl} with {@code number} as its {@code <n>}: the write date and the record count kept. */
    private static String renumbered(final String name, final long number) {

        final String[] parts = name.split(DASH, 4);
        return "b" + DASH + parts[1] + DASH + number + DASH + parts[3];
    }

    /**
     * Copies {@code batch} to a temporary name in {@code to}, writes it to the disk, gives it its batch name without ever replacing a batch
     * {@code to} holds (a name taken gets a fresh number from {@code next}), writes the folder's entry to the disk, then removes {@code batch}: after
     * a power loss the target is either absent (the source is still there) or whole, never an empty file named as a batch while the source is gone.
     *
     * @return false if not moved
     */
    private static boolean move(final Path batch, final Path to, final AtomicLong next) {

        final String name = batch.getFileName().toString();
        final Path part = to.resolve(name + PART);
        try {
            Files.createDirectories(to);
            Files.copy(batch, part, StandardCopyOption.REPLACE_EXISTING);
            force(part);
            Path target = to.resolve(name);
            while (!placed(part, target)) {
                target = to.resolve(renumbered(name, next.getAndIncrement()));
            }
        } catch (IOException e) {
            deleteQuietly(part);
            return false; // not moved: the batch stays in the old folder, counted in the WARN of adopt
        }
        forceFolder(to);
        deleteQuietly(batch); // if it stays, the next start moves it again and sends the same ids, which the calorimeter counts once
        return true;
    }

    /**
     * Gives the complete copy {@code part} the name {@code target} unless that name exists: a hard link, which never replaces a file (two adoptions
     * into one folder cannot overwrite each other's batch), then the temporary name removed; where hard links are not available, a move without
     * {@code REPLACE_EXISTING}.
     *
     * @param part   the complete copy
     * @param target the batch name wanted
     * @return false when {@code target} exists (nothing done)
     * @throws IOException the copy could not be named
     */
    private static boolean placed(final Path part, final Path target) throws IOException {

        try {
            Files.createLink(target, part);
        } catch (FileAlreadyExistsException e) {
            return false;
        } catch (IOException | UnsupportedOperationException e) {
            return movedWithoutReplacing(part, target); // no hard link on this file system
        }
        deleteQuietly(part);
        return true;
    }

    /**
     * Renames {@code part} to {@code target} unless that name exists (a move without {@code REPLACE_EXISTING}).
     *
     * @param part   the complete copy
     * @param target the batch name wanted
     * @return false when {@code target} exists (nothing done)
     * @throws IOException the copy could not be renamed
     */
    private static boolean movedWithoutReplacing(final Path part, final Path target) throws IOException {

        try {
            Files.move(part, target);
            return true;
        } catch (FileAlreadyExistsException e) {
            return false;
        }
    }

    /** Removes {@code file} if it exists, best effort. */
    private static void deleteQuietly(final Path file) {

        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            // left there: a temporary copy is removed by the next adoption, a source batch is adopted again (same ids, counted once)
        }
    }

    /** Writes the content of {@code file} to the disk. */
    private static void force(final Path file) throws IOException {

        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    /** Writes the entries of {@code dir} to the disk, best effort (a platform that cannot open a folder, such as Windows, skips it). */
    private static void forceFolder(final Path dir) {

        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | RuntimeException e) {
            // best effort: the naming is still done in one step, only its durability across a power loss is not ensured here
        }
    }

    /** The batch files directly in {@code dir}, sorted by name; empty if the folder is missing or cannot be listed. */
    private static List<Path> batches(final Path dir) {

        final List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, GLOB)) {
            for (final Path p : s) {
                if (BATCH.matcher(p.getFileName().toString()).matches() && Files.isRegularFile(p)) {
                    out.add(p);
                }
            }
        } catch (IOException e) {
            // an unreadable folder holds nothing to move
            return List.of();
        }
        out.sort(null);
        return out;
    }

    /** The highest batch number ({@code <n>}) among {@code batches}, -1 when there is none. */
    private static long highestNumber(final List<Path> batches) {

        long highest = -1;
        for (final Path p : batches) {
            highest = Math.max(highest, Long.parseLong(p.getFileName().toString().split(DASH, 4)[2]));
        }
        return highest;
    }
}
