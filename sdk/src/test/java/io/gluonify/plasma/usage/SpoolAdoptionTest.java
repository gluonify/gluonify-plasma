package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link UsageSpool#adopt(Path, Path)}: the batches left in a service's former spool folder move to the folder in use, lines unchanged, so the
 * records the calorimeter had not acknowledged are sent from there; a batch that cannot be moved stays where it is, said by one WARN; nothing when
 * both folders are the same. Ported from gluonify-bup's {@code SpoolAdoptionTest} (round 68).
 *
 * @author David CABILLIC
 */
class SpoolAdoptionTest {

    private static final long AT = 1_760_000_000_000L;
    private static final String LINE_1 = "{\"id\":\"r1\",\"seq\":7}";
    private static final String LINE_2 = "{\"id\":\"r2\",\"seq\":8}";
    private static final String NAME_1 = "b-" + AT + "-0-1.jsonl";
    private static final String NAME_2 = "b-" + (AT + 1) + "-1-1.jsonl";
    private static final String POSIX = "posix";
    private static final String OWNER_ALL = "rwx------";

    @TempDir
    Path tmp;

    private final List<String> warnings = new CopyOnWriteArrayList<>();

    private final List<String> infos = new CopyOnWriteArrayList<>();

    private final Handler capture = new Handler() {

        @Override
        public void publish(final LogRecord logRecord) {

            (logRecord.getLevel().intValue() >= Level.WARNING.intValue() ? warnings : infos).add(logRecord.getMessage());
        }

        @Override
        public void flush() {

            // Nothing buffered: records are kept in memory as they come.
        }

        @Override
        public void close() {

            // Nothing to release.
        }
    };

    private final Logger log = Logger.getLogger(SpoolAdoption.class.getName());

    @BeforeEach
    void attach() {

        log.addHandler(capture);
    }

    @AfterEach
    void detach() {

        log.removeHandler(capture);
    }

    private static void write(final Path file, final String line) throws IOException {

        Files.createDirectories(file.getParent());
        Files.writeString(file, line + "\n", StandardCharsets.UTF_8);
    }

    private static UsageSpool spool(final Path dir) {

        return new UsageSpool(dir, 10_000, Long.MAX_VALUE / 2, () -> AT + 2);
    }

    /** The lines pending in {@code dir}, as the spool reads them, oldest first. */
    private static List<String> pending(final Path dir) {

        final List<String> lines = new ArrayList<>();
        spool(dir).pending().forEach(b -> lines.addAll(b.lines()));
        return lines;
    }

    private static List<String> names(final Path dir) throws IOException {

        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private static boolean posix() {

        return FileSystems.getDefault().supportedFileAttributeViews().contains(POSIX);
    }

    @Test
    void leftBatchesMoveWithTheirLinesAndTheOtherFilesStay() throws IOException {

        final Path own = tmp.resolve("data").resolve("usage");
        final Path node = tmp.resolve("gluonify-usage").resolve("gluonify-app-photon-0");
        write(own.resolve(NAME_1), LINE_1);
        write(own.resolve(NAME_2), LINE_2);
        write(own.resolve("seq"), "1759999000000 8");
        write(own.resolve("dropped"), "0");
        write(node.resolve(NAME_1 + SpoolAdoption.PART), "half"); // a copy cut by a stop: overwritten
        assertEquals(2, UsageSpool.adopt(own, node));
        assertEquals(List.of(LINE_1, LINE_2), pending(node), "the same lines, ids and seq, in their order");
        assertEquals(List.of("dropped", "seq"), names(own), "the batches left, the sequence and drop counters stay");
        assertEquals(List.of(NAME_1, NAME_2), names(node), "names kept, no temporary copy left");
        assertEquals(List.of("usage: 2 spooled batches moved from " + own + " to " + node), infos);
        assertTrue(warnings.isEmpty());
    }

    @Test
    void aNameTheFolderAlreadyHoldsGetsAFreshNumber() throws IOException {

        final Path own = tmp.resolve("own");
        final Path node = tmp.resolve("node");
        write(own.resolve(NAME_1), LINE_1);
        write(node.resolve(NAME_1), LINE_2);
        assertEquals(1, UsageSpool.adopt(own, node));
        assertEquals(List.of(NAME_1, "b-" + AT + "-1-1.jsonl"), names(node), "write date and record count kept, number after the highest");
        assertEquals(List.of(LINE_2, LINE_1), pending(node), "both batches pending");
        assertEquals(2, spool(node).pendingRecords());
    }

    @Test
    void twoAdoptionsIntoOneFolderNeverOverwriteABatch() throws IOException {

        final Path first = tmp.resolve("first");
        final Path second = tmp.resolve("second");
        final Path node = tmp.resolve("node");
        write(first.resolve(NAME_1), LINE_1);
        write(second.resolve(NAME_1), LINE_2);
        assertEquals(1, UsageSpool.adopt(first, node));
        assertEquals(1, UsageSpool.adopt(second, node), "the name is taken: a fresh number, never a replacement");
        assertEquals(List.of(NAME_1, "b-" + AT + "-1-1.jsonl"), names(node), "no temporary copy left");
        assertEquals(List.of(LINE_1, LINE_2), pending(node), "both batches kept");
    }

    @Test
    void copiesLeftByACutAdoptionAreRemovedAtTheNextOne() throws IOException {

        final Path own = tmp.resolve("own");
        final Path node = tmp.resolve("node");
        write(own.resolve(NAME_1), LINE_1);
        write(node.resolve(NAME_1), LINE_2);
        write(node.resolve("b-" + AT + "-7-1.jsonl" + SpoolAdoption.PART), "half"); // a renumbered copy cut by a stop
        write(node.resolve("seq.adopting"), "not a batch copy");
        assertEquals(1, UsageSpool.adopt(own, node));
        assertEquals(List.of(NAME_1, "b-" + AT + "-1-1.jsonl", "seq.adopting"), names(node), "the orphan copy removed, nothing else");
        assertEquals(List.of(LINE_2, LINE_1), pending(node));
    }

    @Test
    void theSpoolOpenedAfterTheAdoptionNumbersItsBatchesAfterTheAdoptedOnes() throws IOException {

        final Path own = tmp.resolve("own");
        final Path node = tmp.resolve("node");
        write(own.resolve(NAME_1), LINE_1);
        write(own.resolve(NAME_2), LINE_2);
        assertEquals(2, UsageSpool.adopt(own, node));
        final UsageSpool spool = spool(node);
        final UsageRecord.Emitter emitter = new UsageRecord.Emitter("photon", "p1", null, null, spool.epoch());
        final UsageRecord.Subject nobody = new UsageRecord.Subject(null, null, null, null);
        spool.append(List.of(new UsageRecord("r3", spool.next(), emitter, "PRD", AT, nobody, "photon.hooks", null, BigDecimal.ONE, false, null,
                "billable")));
        assertEquals(3, spool.pendingRecords(), "no adopted batch overwritten by the first new one");
        assertEquals(List.of(LINE_1, LINE_2), pending(node).subList(0, 2), "the adopted batches go first");
    }

    @Test
    void theSameFolderOrNoBatchMovesNothing() throws IOException {

        final Path own = tmp.resolve("own");
        write(own.resolve(NAME_1), LINE_1);
        assertEquals(0, UsageSpool.adopt(own, own.resolve("..").resolve("own")), "the same folder, written differently");
        assertEquals(0, UsageSpool.adopt(tmp.resolve("missing"), tmp.resolve("node")), "no old folder");
        write(tmp.resolve("other").resolve("seq"), "1 1");
        write(tmp.resolve("other").resolve("b-1-x-1.jsonl"), LINE_1);
        assertEquals(0, UsageSpool.adopt(tmp.resolve("other"), tmp.resolve("node")), "no batch, only names the spool does not write");
        assertFalse(Files.exists(tmp.resolve("node")), "no folder created for nothing");
        assertEquals(List.of(NAME_1), names(own));
        assertTrue(warnings.isEmpty());
        assertTrue(infos.isEmpty());
    }

    @Test
    void aLinkToTheSameFolderMovesNothing() throws IOException {

        final Path own = tmp.resolve("own");
        write(own.resolve(NAME_1), LINE_1);
        final Path alias = tmp.resolve("alias");
        try {
            Files.createSymbolicLink(alias, own);
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "symbolic links");
        }
        assertEquals(0, UsageSpool.adopt(own, alias), "one folder under two names");
        assertEquals(List.of(NAME_1), names(own), "no batch renumbered in place");
        assertTrue(infos.isEmpty());
    }

    @Test
    void aBatchThatCannotBeMovedStaysWithOneWarn() throws IOException {

        final Path own = tmp.resolve("own");
        write(own.resolve(NAME_1), LINE_1);
        final Path blocked = tmp.resolve("blocked");
        Files.writeString(blocked, "a file where the folder should be");
        assertEquals(0, UsageSpool.adopt(own, blocked));
        assertEquals(List.of(NAME_1), names(own), "the batch stays where it is");
        assertEquals(List.of("usage: 1 spooled batches could not be moved from " + own + " to " + blocked + "; they stay there"), warnings);
        assertTrue(infos.isEmpty());
    }

    @Test
    void aBatchCopiedButNotRemovedIsSentTwiceUnderTheSameIds() throws IOException {

        assumeTrue(posix(), "POSIX permissions");
        final Path own = tmp.resolve("own");
        final Path node = tmp.resolve("node");
        write(own.resolve(NAME_1), LINE_1);
        Files.setPosixFilePermissions(own, PosixFilePermissions.fromString("r-x------"));
        try {
            assumeFalse(Files.isWritable(own), "not running as root");
            assertEquals(1, UsageSpool.adopt(own, node), "copied: in the new spool");
            assertEquals(1, UsageSpool.adopt(own, node), "left behind too: copied again at the next start");
        } finally {
            Files.setPosixFilePermissions(own, PosixFilePermissions.fromString(OWNER_ALL));
        }
        assertEquals(List.of(LINE_1, LINE_1), pending(node), "the same id twice: the calorimeter counts it once, nothing is lost");
        assertTrue(warnings.isEmpty());
    }

    @Test
    void anUnreadableOldFolderMovesNothing() throws IOException {

        assumeTrue(posix(), "POSIX permissions");
        final Path own = tmp.resolve("own");
        write(own.resolve(NAME_1), LINE_1);
        Files.setPosixFilePermissions(own, PosixFilePermissions.fromString("---------"));
        try {
            assumeFalse(Files.isReadable(own), "not running as root");
            assertEquals(0, UsageSpool.adopt(own, tmp.resolve("node")));
        } finally {
            Files.setPosixFilePermissions(own, PosixFilePermissions.fromString(OWNER_ALL));
        }
        assertEquals(List.of(NAME_1), names(own));
    }
}
