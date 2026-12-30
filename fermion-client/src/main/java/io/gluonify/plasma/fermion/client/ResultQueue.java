package io.gluonify.plasma.fermion.client;

import io.gluonify.plasma.fermion.FermionMsg;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;

/**
 * Task {@code Result}s, oldest first, bounded in count and in bytes (UTF-8 size of the frames, about the heap they hold for JSON text): when a
 * bound is passed the oldest entry is evicted and handed to the eviction callback; an entry larger than the byte bound on its own is evicted at
 * once. Used by {@link ResultOutbox} for the results waiting for a connection and for the memory of the results sent. Not thread-safe: the
 * outbox calls it under its lock.
 *
 * @author David CABILLIC
 */
final class ResultQueue {

    private final Deque<Queued> entries = new ArrayDeque<>();

    private final Consumer<Queued> evicted;

    private long bytes;

    private long dropped;

    /**
     * An empty queue.
     *
     * @param evicted called with each entry a bound evicts (never with an entry removed by {@link #poll()} or {@link #cancel})
     */
    ResultQueue(final Consumer<Queued> evicted) {

        this.evicted = evicted;
    }

    /**
     * A result: the ids that identify its task, whether it succeeded, and the frame to send.
     *
     * @param taskId        entry of the task, {@code null} from a fermion before {@code taskId}
     * @param correlationId instance of the task
     * @param stepId        step of the task, or {@code null}
     * @param success       whether the task succeeded
     * @param frame         the serialized {@code Result}
     * @param size          UTF-8 size of the frame
     * @author David CABILLIC
     */
    record Queued(String taskId, String correlationId, String stepId, boolean success, String frame, long size) {

        /**
         * The entry of a result.
         *
         * @param result the result
         * @param frame  its serialized form
         * @return the entry
         */
        static Queued of(final FermionMsg.Result result, final String frame) {

            return new Queued(result.taskId(), result.correlationId(), result.stepId(), result.success(), frame,
                    frame.getBytes(StandardCharsets.UTF_8).length);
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
     * Adds an entry, then evicts the oldest ones until both bounds hold.
     *
     * @param entry    the entry
     * @param maxCount bound on the number of entries
     * @param maxBytes bound on their total UTF-8 size
     */
    void add(final Queued entry, final int maxCount, final long maxBytes) {

        if (entry.size() > maxBytes) {
            evict(entry);
            return;
        }
        entries.addLast(entry);
        bytes += entry.size();
        while (entries.size() > maxCount || bytes > maxBytes) {
            final Queued oldest = entries.pollFirst();
            bytes -= oldest.size();
            evict(oldest);
        }
    }

    private void evict(final Queued entry) {

        dropped++;
        evicted.accept(entry);
    }

    /**
     * The oldest entry, left in the queue.
     *
     * @return the entry, {@code null} when the queue is empty
     */
    Queued peek() {

        return entries.peekFirst();
    }

    /**
     * Removes the oldest entry (once it was sent).
     *
     * @return the entry removed, {@code null} when the queue was empty
     */
    Queued poll() {

        final Queued sent = entries.pollFirst();
        if (sent != null) {
            bytes -= sent.size();
        }
        return sent;
    }

    /** Evicts the oldest entry of a queue that has one, as a bound does. */
    void giveUp() {

        final Queued oldest = entries.removeFirst();
        bytes -= oldest.size();
        evict(oldest);
    }

    /**
     * Removes every entry.
     *
     * @return the entries, oldest first
     */
    List<Queued> drain() {

        final List<Queued> all = new ArrayList<>(entries);
        entries.clear();
        bytes = 0;
        return all;
    }

    /**
     * Removes the entries of the task a {@code Cancel} names.
     *
     * @param cancel the cancel
     * @return the entries removed
     */
    List<Queued> cancel(final FermionMsg.Cancel cancel) {

        final List<Queued> removed = new ArrayList<>();
        final Iterator<Queued> it = entries.iterator();
        while (it.hasNext()) {
            final Queued entry = it.next();
            if (entry.cancelledBy(cancel)) {
                it.remove();
                bytes -= entry.size();
                removed.add(entry);
            }
        }
        return removed;
    }

    /**
     * Whether the queue is empty.
     *
     * @return true when no entry is queued
     */
    boolean isEmpty() {

        return entries.isEmpty();
    }

    /**
     * Number of entries.
     *
     * @return the count
     */
    int size() {

        return entries.size();
    }

    /**
     * Total UTF-8 size of the entries.
     *
     * @return the bytes
     */
    long bytes() {

        return bytes;
    }

    /**
     * Number of entries evicted by a bound since start-up.
     *
     * @return the count
     */
    long dropped() {

        return dropped;
    }
}
