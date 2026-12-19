package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The emitter's figures ({@link UsageEmitter#status()}, {@link UsageEmitter.Status}) and their place in the {@code gluonify-usage/1} report:
 * the optional {@code emitter} object, its sum over contributors, its compatibility with readers and the native registration of its type.
 *
 * @author David CABILLIC
 */
class UsageEmitterStatusTest {

    static final long T0 = 1_791_000_000_000L - (1_791_000_000_000L % 60_000);

    static final UsageRecord.Subject SHOP = new UsageRecord.Subject("acme", "shop", null, "service");

    static final String UNIT = "rup.vfs.stored_bytes";

    static final Map<String, String> STD = Map.of("kind", "std");

    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String METADATA = "/META-INF/native-image/io.gluonify.plasma/gluonify-plasma-sdk/reachability-metadata.json";

    static final String EMITTER = "emitter";

    @TempDir
    Path dir;

    /**
     * A reader built before round 65: the report's twelve components, without {@code emitter}.
     *
     * @param contract          the contract identifier
     * @param component         the component
     * @param version           its version
     * @param instance          its instance
     * @param node              its node
     * @param at                time of the measure
     * @param process           measures of the process
     * @param cgroup            measures of the cgroup
     * @param attribution       confidence of the attribution
     * @param byApp             shares per application
     * @param unattributedShare what is attributed to no application
     * @param storageBytes      occupied storage
     * @author David CABILLIC
     */
    @SuppressWarnings({"java:S107", "gluonify-native:GN13"})
    record OldReport(String contract, String component, String version, String instance, String node, long at, UsageReport.Process process,
            UsageReport.Cgroup cgroup, String attribution, List<UsageReport.AppShare> byApp, UsageReport.Share unattributedShare, Long storageBytes) {
    }

    static UsageEmitter.Status status(final int lastStatus, final long n) {

        return new UsageEmitter.Status(lastStatus, n, n, n, n, n);
    }

    static UsageContributor withEmitter(final UsageEmitter.Status s) {

        return new UsageContributor() {

            @Override
            public List<UsageReport.AppShare> byApp() {

                return List.of();
            }

            @Override
            public UsageEmitter.Status emitter() {

                return s;
            }
        };
    }

    @Test
    void theFiguresFollowTheMeterTheSpoolAndTheCalorimeter() {

        final AtomicLong clock = new AtomicLong(T0);
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 1, clock::get, spool);
        final int[] answer = {503};
        final UsageEmitter e = new UsageEmitter(m, spool, () -> body -> answer[0], clock::get);
        assertEquals(new UsageEmitter.Status(0, 0, 0, 0, 0, 0), e.status(), "nothing yet");

        m.add(SHOP, UNIT, STD, 1);
        m.add(new UsageRecord.Subject("acme", "cart", null, "service"), UNIT, STD, 1); // beyond the ceiling of one key: merged
        m.add(SHOP, "rup.nothing", STD, 1);
        clock.set(T0 + 60_000);
        e.tick();
        assertEquals(new UsageEmitter.Status(503, 0, 0, 2, 1, 1, 0L), e.status(), "refused for now: both records wait, written just now");
        clock.addAndGet(1_000);
        assertEquals(1_000L, e.status().oldestPendingAgeMs(), "the age of the batch waiting");

        answer[0] = 202;
        clock.addAndGet(UsageEmitter.MAX_BACKOFF - 1_000);
        e.tick();
        assertEquals(new UsageEmitter.Status(202, 2, 0, 0, 1, 1), e.status());

        m.add(SHOP, UNIT, STD, 1);
        clock.addAndGet(60_000);
        answer[0] = 400;
        e.tick();
        assertEquals(new UsageEmitter.Status(400, 2, 1, 0, 1, 1), e.status(), "refused as a whole: dropped");
    }

    @Test
    void pendingRecordsAreCountedFromTheFileNamesWithoutReadingThem() throws Exception {

        final AtomicLong clock = new AtomicLong(T0);
        Files.writeString(dir.resolve("b-100-0-3.jsonl"), "not json, never read\n");
        Files.writeString(dir.resolve("b-100-1-99999999999999999999.jsonl"), "{}\n");
        Files.writeString(dir.resolve("other.jsonl"), "{}\n");
        final UsageSpool spool = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        assertEquals(3, spool.pendingRecords(), "the count the spool wrote; an impossible count is none");

        final UsageSpool memory = new UsageSpool(null, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 10, clock::get, memory);
        m.add(SHOP, UNIT, STD, 1);
        m.add(SHOP, UNIT, Map.of("kind", "tmp"), 1);
        clock.set(T0 + 60_000);
        memory.append(m.drain());
        assertEquals(2, memory.pendingRecords());
        assertEquals(memory.size(), memory.pendingRecords());
    }

    @Test
    void twoEmittersAddUpAndTheStatusThatTellsTheMostWins() {

        final UsageEmitter.Status a = status(202, 1);
        assertSame(a, a.plus(null));
        assertEquals(new UsageEmitter.Status(202, 3, 3, 3, 3, 3), a.plus(status(0, 2)));
        assertEquals(202, status(0, 0).plus(a).lastStatus(), "a success before never reached");
        assertEquals(-1, a.plus(status(-1, 0)).lastStatus(), "unreachable before a success");
        assertEquals(503, status(503, 0).plus(a).lastStatus(), "a failure before a success");
        assertEquals(401, status(401, 0).plus(status(503, 0)).lastStatus(), "two failures: the first");
        assertEquals(0, status(0, 0).plus(status(0, 0)).lastStatus());
        assertEquals(301, a.plus(status(301, 0)).lastStatus(), "not 2xx is a failure");
    }

    @Test
    void theReportCarriesTheSumOfItsContributorsFigures() {

        final UsageReport r = UsageResourceTest.resource(withEmitter(status(202, 1)), withEmitter(null), withEmitter(status(-1, 2))).report();
        assertEquals(new UsageEmitter.Status(-1, 3, 3, 3, 3, 3), r.emitter());

        final JsonNode n = JSON.readTree(JSON.writeValueAsBytes(r));
        assertEquals(-1, n.at("/emitter/lastStatus").asInt());
        assertEquals(3, n.at("/emitter/pending").asLong());
        assertEquals(Set.of("lastStatus", "sent", "dropped", "pending", "invalid", "overflowed"), Set.copyOf(n.get(EMITTER).propertyNames()));
        assertEquals(List.of(), UsageContract.check(JSON.writeValueAsBytes(r)), "an additive field: still the contract");
    }

    @Test
    void withoutFiguresTheReportHasNoEmitterObject() {

        final UsageReport r = UsageResourceTest.resource(UsageResourceTest.CONTRIBUTOR).report();
        assertNull(r.emitter());
        assertNull(JSON.readTree(JSON.writeValueAsBytes(r)).get(EMITTER));
    }

    @Test
    void aFailingContributorDropsTheFiguresWithTheShares() {

        final UsageContributor failing = () -> {
            throw new IllegalStateException("broken");
        };
        assertNull(UsageResourceTest.resource(withEmitter(status(202, 1)), failing).report().emitter());
    }

    @Test
    void readersOfEitherVersionUnderstandEachOther() {

        final UsageReport old = new UsageReport(UsageReport.CONTRACT_ID, "rup", "1.0", null, null, T0, new UsageReport.Process(1.0, 2L, "rss", null, null, null),
                null, UsageReport.NONE, List.of(), null, 7L);
        assertNull(old.emitter(), "the twelve-argument constructor reports no figures");
        final UsageReport read = JSON.readValue(JSON.writeValueAsBytes(old), UsageReport.class);
        assertNull(read.emitter());
        assertEquals(7L, read.storageBytes());

        final UsageReport carried = JSON.readValue(JSON.writeValueAsBytes(old.withEmitter(status(202, 4))), UsageReport.class);
        assertEquals(status(202, 4), carried.emitter());
        assertEquals(old, carried.withEmitter(null));
    }

    @Test
    void aReaderOfTheTwelveComponentsReadsTheNewReport() {

        final UsageReport r = new UsageReport(UsageReport.CONTRACT_ID, "rup", "1.0", null, null, T0, new UsageReport.Process(1.0, 2L, "rss", null, null, null),
                null, UsageReport.NONE, List.of(), null, 7L).withEmitter(status(202, 4));
        final OldReport old = JsonMapper.builder().build().readValue(JSON.writeValueAsBytes(r), OldReport.class);
        assertEquals("rup", old.component());
        assertEquals(7L, old.storageBytes());
        assertEquals(r.process(), old.process());
    }

    @Test
    void oddEntriesOfTheSpoolFolderNeitherWedgeTheEmitterNorOverflowThePendingCount() throws Exception {

        final AtomicLong clock = new AtomicLong(T0);
        final UsageSpool first = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        final UsageMeter m = new UsageMeter(new UsageMeter.Identity("rup", "fs", "n1", "1.0", "PRD"), 10, clock::get, first);
        m.add(SHOP, UNIT, STD, 1);
        clock.set(T0 + 60_000);
        first.append(m.drain());
        Files.writeString(dir.resolve("b-99999999999999999999-0-1.jsonl"), "{}\n"); // beyond a long: not a name the spool writes
        Files.writeString(dir.resolve("b-100-99999999999999999999-1.jsonl"), "{}\n");
        Files.createDirectory(dir.resolve("b-100-7-5.jsonl")); // a directory named like a batch
        final List<Path> huge = new ArrayList<>();
        for (int i = 10; i < 20; i++) {
            huge.add(Files.writeString(dir.resolve("b-100-" + i + "-999999999999999999.jsonl"), "{}\n")); // ten counts of 10^18 overflow a long
        }

        final UsageSpool again = new UsageSpool(dir, 10_000, 86_400_000L, clock::get);
        assertEquals(first.epoch(), again.epoch(), "the sequence is read back, not reset by an odd name");
        assertEquals(Long.MAX_VALUE, again.pendingRecords(), "huge counts saturate instead of wrapping");
        for (final Path p : huge) {
            Files.delete(p);
        }
        assertEquals(Long.MAX_VALUE, again.pendingRecords(), "listed again only after a change of the spool");

        final List<String> bodies = new ArrayList<>();
        final UsageEmitter e = new UsageEmitter(m, again, () -> body -> {
            bodies.add(body);
            return 202;
        }, clock::get);
        e.tick();
        assertEquals(1, bodies.size(), "the real batch is sent");
        assertEquals(1, e.sent());
        assertEquals(0, e.status().pending(), "the odd entries are not batches");
        assertTrue(Files.isDirectory(dir.resolve("b-100-7-5.jsonl")), "left where it is");
    }

    @Test
    void everyTypeOfTheReportIsRegisteredForNative() throws Exception {

        final String json;
        try (InputStream in = getClass().getResourceAsStream(METADATA)) {
            assertNotNull(in, METADATA);
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (final RecordComponent c : UsageReport.class.getRecordComponents()) {
            final Class<?> t = c.getType();
            if (t.isRecord()) {
                assertTrue(json.contains("\"type\": \"" + t.getName() + "\""), t.getName() + " in " + METADATA);
            }
        }
        assertTrue(json.contains("\"type\": \"io.gluonify.plasma.usage.UsageEmitter$Status\""));
    }
}
