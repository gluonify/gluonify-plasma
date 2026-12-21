package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.fermion.FermionMsg;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The queue of the results that ended while disconnected: its two bounds, the oldest dropped first, and the results a cancel names.
 *
 * @author David CABILLIC
 */
class ResultQueueTest {

    private static final long LARGE = 1L << 20;

    final ResultQueue queue = new ResultQueue();

    static ResultQueue.Queued entry(final String taskId, final String correlationId, final String stepId, final int size) {

        final FermionMsg.Result result = FermionMsg.Result.ok(new FermionMsg.Command(correlationId, null, "A", Map.of(), stepId, taskId), Map.of());
        return ResultQueue.Queued.of(result, "x".repeat(size));
    }

    List<String> taskIds() {

        final List<String> ids = new ArrayList<>();
        ResultQueue.Queued next;
        while ((next = queue.peek()) != null) {
            ids.add(next.taskId());
            queue.poll();
        }
        return ids;
    }

    @Test
    void theOldestResultIsDroppedPastTheCountBound() {

        for (final String id : List.of("t-1", "t-2", "t-3")) {
            queue.add(entry(id, "c", "S", 10), 2, LARGE);
        }
        assertEquals(2, queue.size());
        assertEquals(1, queue.dropped());
        assertEquals(List.of("t-2", "t-3"), taskIds(), "replayed in order");
        assertTrue(queue.isEmpty());
        assertEquals(0, queue.bytes());
    }

    @Test
    void theOldestResultsAreDroppedPastTheByteBound() {

        queue.add(entry("t-1", "c", "S", 40), 10, 100);
        queue.add(entry("t-2", "c", "S", 40), 10, 100);
        assertEquals(80, queue.bytes());
        queue.add(entry("t-3", "c", "S", 50), 10, 100);
        assertEquals(90, queue.bytes());
        assertEquals(1, queue.dropped());
        assertEquals(List.of("t-2", "t-3"), taskIds());
    }

    @Test
    void theSizeIsCountedInUtf8Bytes() {

        final FermionMsg.Result result = FermionMsg.Result.ok(new FermionMsg.Command("c", null, "A", Map.of(), null, "t"), Map.of());
        assertEquals(4, ResultQueue.Queued.of(result, "éé").size());
    }

    @Test
    void aResultLargerThanTheByteBoundIsDroppedAtOnceAndTheOthersKept() {

        queue.add(entry("t-1", "c", "S", 10), 10, 100);
        queue.add(entry("t-big", "c", "S", 101), 10, 100);
        assertEquals(1, queue.dropped());
        assertEquals(List.of("t-1"), taskIds());
    }

    @Test
    void aZeroCountBoundKeepsNothing() {

        queue.add(entry("t-1", "c", "S", 10), 0, LARGE);
        assertTrue(queue.isEmpty());
        assertEquals(1, queue.dropped());
        queue.poll();
        assertNull(queue.peek());
    }

    @Test
    void theQueueTellsWhetherAnEntryWaits() {

        queue.add(entry("t-1", "c", "S", 10), 10, LARGE);
        queue.add(entry(null, "c", "S", 10), 10, LARGE);
        assertTrue(queue.holds("t-1"));
        assertFalse(queue.holds("t-2"));
        assertFalse(queue.holds(null), "an entry without taskId is never matched by entry");
    }

    @Test
    void aCancelNamingAnEntryDropsThatEntryAndResultsOfItsStepWithoutEntry() {

        queue.add(entry("t-1", "c", "S", 10), 10, LARGE);
        queue.add(entry("t-2", "c", "S", 10), 10, LARGE);
        queue.add(entry(null, "c", "S", 10), 10, LARGE);
        queue.add(entry(null, "c", "Other", 10), 10, LARGE);
        assertEquals(2, queue.cancel(new FermionMsg.Cancel("c", "S", "A", "deleted", false, "t-1")));
        assertEquals(20, queue.bytes());
        assertEquals(Arrays.asList("t-2", null), taskIds(), "another entry of the same step stays");
    }

    @Test
    void aCancelWithoutEntryDropsByInstanceAndStep() {

        queue.add(entry("t-1", "c", "S", 10), 10, LARGE);
        queue.add(entry("t-2", "c", "Other", 10), 10, LARGE);
        queue.add(entry("t-3", "d", "S", 10), 10, LARGE);
        assertEquals(1, queue.cancel(new FermionMsg.Cancel("c", "S", "A", "deleted", false)));
        assertEquals(1, queue.cancel(new FermionMsg.Cancel("c", null, "A", "deleted", false)), "no step: the whole instance");
        assertEquals(0, queue.cancel(new FermionMsg.Cancel(null, null, "A", "deleted", false)), "no instance named: nothing");
        assertEquals(List.of("t-3"), taskIds());
    }
}
