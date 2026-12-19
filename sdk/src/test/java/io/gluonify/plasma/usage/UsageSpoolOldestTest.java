package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link UsageSpool#oldestPendingAt()}: the write date of the oldest pending batch, read from the batch file names and the batches in memory, the
 * folder listed again after a change of the spool.
 *
 * @author David CABILLIC
 */
class UsageSpoolOldestTest {

    private static final long AT = 1_760_000_000_000L;

    @TempDir
    Path tmp;

    private static List<UsageRecord> one(final UsageSpool spool, final String id) {

        final UsageRecord.Emitter emitter = new UsageRecord.Emitter("rup", "r1", null, null, spool.epoch());
        final UsageRecord.Subject nobody = new UsageRecord.Subject(null, null, null, null);
        return List.of(new UsageRecord(id, spool.next(), emitter, "PRD", AT, nobody, "rup.vfs.stored_bytes", null, BigDecimal.ONE, false, null,
                "billable"));
    }

    @Test
    void theOldestFiledBatchIsReadFromTheNamesAndListedAgainAfterAChange() throws IOException {

        final AtomicLong clock = new AtomicLong(AT + 5_000);
        Files.createDirectories(tmp);
        Files.writeString(tmp.resolve("b-" + (AT + 1_000) + "-0-1.jsonl"), "{\"id\":\"left\"}\n", StandardCharsets.UTF_8);
        final UsageSpool spool = new UsageSpool(tmp, 10_000, 86_400_000L, clock::get);
        assertEquals(AT + 1_000, spool.oldestPendingAt(), "a batch left by the previous run");
        spool.append(one(spool, "r1"));
        assertEquals(AT + 1_000, spool.oldestPendingAt());
        spool.remove(spool.pending().get(0));
        assertEquals(AT + 5_000, spool.oldestPendingAt(), "listed again after the removal");
        spool.remove(spool.pending().get(0));
        assertEquals(-1, spool.oldestPendingAt(), "empty");
    }

    @Test
    void theOldestBatchInMemoryCounts() {

        final AtomicLong clock = new AtomicLong(AT + 7_000);
        final UsageSpool spool = new UsageSpool(null, 10_000, 86_400_000L, clock::get);
        assertEquals(-1, spool.oldestPendingAt());
        spool.append(one(spool, "r1"));
        clock.addAndGet(1_000);
        spool.append(one(spool, "r2"));
        assertEquals(AT + 7_000, spool.oldestPendingAt());
    }
}
