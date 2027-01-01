package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/**
 * The stop of the calls to the application's callback.
 *
 * @author David CABILLIC
 */
class StartReportsTest {

    private static final Duration SHORT = Duration.ofMillis(200);

    private final List<String> told = new CopyOnWriteArrayList<>();

    private final StartReports reports = new StartReports();

    private static List<WrittenStart.Id> ids(final String... ids) {

        return List.of(ids).stream().map(WrittenStart.Id::new).toList();
    }

    @Test
    void theStopDoesNotWaitForEverForACallbackThatBlocks() {

        final CountDownLatch interrupted = new CountDownLatch(1);
        reports.to((ids, mayHaveStarted) -> {
            try {
                new CountDownLatch(1).await();
            }
            catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                interrupted.countDown();
            }
        });
        reports.tell(ids("s-1"), true);
        reports.tell(ids("s-2", "s-3"), true);
        try (CapturedWarnings warnings = new CapturedWarnings(StartReports.class)) {
            assertTimeout(Duration.ofSeconds(10), () -> reports.close(SHORT));
            assertEquals(1, warnings.with("start-unknown-sink batches=1 not told correlationIds=s-2, s-3:").size());
        }
        Waits.until("the call is interrupted", () -> interrupted.getCount() == 0, Duration.ofSeconds(10));
    }

    @Test
    void nothingIsToldAfterTheStop() {

        reports.to((ids, mayHaveStarted) -> told.addAll(ids));
        reports.close(SHORT);
        reports.tell(ids("s-1"), true);
        assertFalse(reports.tellStopped(new WrittenStart.Id("s-2")));
        reports.close(SHORT);
        assertEquals(List.of(), told);
    }

    @Test
    void anInstanceIsInABatchOnce() {

        reports.to((ids, mayHaveStarted) -> told.addAll(ids));
        reports.tell(ids("s-1", "s-2", "s-1"), true);
        reports.close(Duration.ofSeconds(10));
        assertEquals(List.of("s-1", "s-2"), told);
    }

    @Test
    void anInterruptedStopKeepsTheInterruption() {

        final CountDownLatch gate = new CountDownLatch(1);
        reports.to((ids, mayHaveStarted) -> Waits.until("the gate opens", () -> gate.getCount() == 0, Duration.ofSeconds(10)));
        reports.tell(ids("s-1"), true);
        Thread.currentThread().interrupt();
        reports.close(Duration.ofSeconds(10));
        gate.countDown();
        assertTrue(Thread.interrupted());
    }
}
