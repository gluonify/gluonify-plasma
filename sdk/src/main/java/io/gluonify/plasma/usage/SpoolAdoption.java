package io.gluonify.plasma.usage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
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

        if (from.toAbsolutePath().normalize().equals(to.toAbsolutePath().normalize())) {
            return 0;
        }
        final List<Path> batches = batches(from);
        if (batches.isEmpty()) {
            return 0;
        }
        long next = Math.max(highestNumber(batches), highestNumber(batches(to))) + 1;
        int moved = 0;
        for (final Path batch : batches) {
            final String name = batch.getFileName().toString();
            Path target = to.resolve(name);
            if (Files.exists(target)) {
                target = to.resolve(renumbered(name, next++));
            }
            if (move(batch, target)) {
                moved++;
            }
        }
        report(from, to, moved, batches.size());
        return moved;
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
     * Copies {@code batch} to a temporary name beside {@code target}, writes it to the disk, renames it to {@code target}, writes the folder's entry
     * to the disk, then removes {@code batch}: after a power loss the target is either absent (the source is still there) or whole, never an empty
     * file named as a batch while the source is gone.
     *
     * @return false if not moved
     */
    private static boolean move(final Path batch, final Path target) {

        final Path part = target.resolveSibling(target.getFileName() + PART);
        try {
            Files.createDirectories(target.getParent());
            Files.copy(batch, part, StandardCopyOption.REPLACE_EXISTING);
            force(part);
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // not moved: the batch stays in the old folder, counted in the WARN of adopt
            return false;
        }
        forceFolder(target.getParent());
        try {
            Files.delete(batch);
        } catch (IOException e) {
            // moved, but left behind too: the next start moves it again and sends the same ids, which the calorimeter counts once
        }
        return true;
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
            // best effort: the rename is still atomic, only its durability across a power loss is not ensured here
        }
    }

    /** The batch files directly in {@code dir}, sorted by name; empty if the folder is missing or cannot be listed. */
    private static List<Path> batches(final Path dir) {

        final List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "b-*.jsonl")) {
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
