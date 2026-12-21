package io.gluonify.plasma.fermion.client;

import io.gluonify.plasma.fermion.FermionMsg;
import io.quarkus.logging.Log;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;

/**
 * The {@code Result}s of tasks that ended while the node was disconnected, oldest first, bounded in count and in bytes (UTF-8 size of the
 * frames): when a bound is passed the oldest result is dropped with a WARN and counted; a result larger than the byte bound on its own is
 * dropped at once. Not thread-safe: {@link FermionClient} calls it under its lock.
 *
 * @author David CABILLIC
 */
final class ResultQueue {

    private final Deque<Queued> entries = new ArrayDeque<>();

    private long bytes;

    private long dropped;

    /**
     * A queued result: the ids that identify its task and the frame to send.
     *
     * @param taskId        entry of the task, {@code null} from a fermion before {@code taskId}
     * @param correlationId instance of the task
     * @param stepId        step of the task, or {@code null}
     * @param frame         the serialized {@code Result}
     * @param size          UTF-8 size of the frame
     * @author David CABILLIC
     */
    record Queued(String taskId, String correlationId, String stepId, String frame, long size) {

        /**
         * The queued form of a result.
         *
         * @param result the result
         * @param frame  its serialized form
         * @return the entry
         */
        static Queued of(final FermionMsg.Result result, final String frame) {

            return new Queued(result.taskId(), result.correlationId(), result.stepId(), frame, frame.getBytes(StandardCharsets.UTF_8).length);
        }

        /**
         * Whether a {@code Cancel} names this result's task, as the endpoint finds a running task: by entry when both carry a {@code taskId},
         * else by instance and step (by instance when the cancel names no step).
         *
         * @param cancel the cancel
         * @return true when the cancel is about this task
         */
        boolean cancelledBy(final FermionMsg.Cancel cancel) {

            if (cancel.taskId() != null && cancel.taskId().equals(taskId)) {
                return true;
            }
            if (cancel.taskId() != null && taskId != null) {
                return false;
            }
            return cancel.correlationId() != null && cancel.correlationId().equals(correlationId) && (cancel.stepId() == null || cancel.stepId().equals(stepId));
        }
    }

    /**
     * Queues a result, then drops the oldest ones until both bounds hold.
     *
     * @param entry    the result
     * @param maxCount bound on the number of results
     * @param maxBytes bound on their total UTF-8 size
     */
    void add(final Queued entry, final int maxCount, final long maxBytes) {

        if (entry.size() > maxBytes) {
            drop(entry, "larger than the queue");
            return;
        }
        entries.addLast(entry);
        bytes += entry.size();
        while (entries.size() > maxCount || bytes > maxBytes) {
            final Queued oldest = entries.pollFirst();
            bytes -= oldest.size();
            drop(oldest, "queue full");
        }
    }

    private void drop(final Queued entry, final String reason) {

        dropped++;
        Log.warnv("fermion-client=result-dropped correlationId={0} step={1} taskId={2} reason={3} dropped={4}", entry.correlationId(), entry.stepId(),
                entry.taskId(), reason, dropped);
    }

    /**
     * The oldest result, left in the queue.
     *
     * @return the result, {@code null} when the queue is empty
     */
    Queued peek() {

        return entries.peekFirst();
    }

    /** Removes the oldest result (once it was sent). */
    void poll() {

        final Queued sent = entries.pollFirst();
        if (sent != null) {
            bytes -= sent.size();
        }
    }

    /**
     * Whether the result of this task entry waits in the queue.
     *
     * @param taskId the entry
     * @return true when it is queued
     */
    boolean holds(final String taskId) {

        return taskId != null && entries.stream().anyMatch(e -> taskId.equals(e.taskId()));
    }

    /**
     * Removes the results of the task a {@code Cancel} names: fermion no longer waits for them.
     *
     * @param cancel the cancel
     * @return how many were removed
     */
    int cancel(final FermionMsg.Cancel cancel) {

        int removed = 0;
        final Iterator<Queued> it = entries.iterator();
        while (it.hasNext()) {
            final Queued entry = it.next();
            if (entry.cancelledBy(cancel)) {
                it.remove();
                bytes -= entry.size();
                removed++;
            }
        }
        return removed;
    }

    /**
     * Whether no result is queued.
     *
     * @return true when the queue is empty
     */
    boolean isEmpty() {

        return entries.isEmpty();
    }

    /**
     * Number of results queued.
     *
     * @return the count
     */
    int size() {

        return entries.size();
    }

    /**
     * Total UTF-8 size of the results queued.
     *
     * @return the bytes
     */
    long bytes() {

        return bytes;
    }

    /**
     * Number of results dropped because a bound was passed, since start-up.
     *
     * @return the count
     */
    long dropped() {

        return dropped;
    }
}
