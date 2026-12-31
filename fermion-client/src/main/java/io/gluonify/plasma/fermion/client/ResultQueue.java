package io.gluonify.plasma.fermion.client;

import io.gluonify.plasma.fermion.FermionMsg;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Task {@code Result}s, oldest first, bounded in count and in bytes (UTF-8 size of the frames, about the heap they hold for JSON text): when a
 * bound is passed the oldest entry is evicted and handed to the eviction callback; an entry larger than the byte bound on its own is evicted at
 * once. The acknowledgements of a {@code Cancel} have the same bounds for themselves: they push out no result, and no result pushes them out. Used by {@link ResultOutbox} for the results waiting for a connection and for the memory of the results sent. Not thread-safe: the
 * outbox calls it under its lock.
 *
 * @author David CABILLIC
 */
final class ResultQueue {

    /** {@code errorKind} of a node that has no room for the task: fermion gives it to another one. */
    private static final String BUSY = "busy";

    private final Deque<Queued> entries = new ArrayDeque<>();

    private final Consumer<Queued> evicted;

    private final Share results = new Share();

    private final Share acknowledgements = new Share();

    private long dropped;

    /** What the entries of one kind take. */
    private static final class Share {

        private int count;

        private long bytes;
    }

    /**
     * An empty queue.
     *
     * @param evicted called with each entry a bound evicts (never with an entry removed by {@link #poll()} or {@link #cancel})
     */
    ResultQueue(final Consumer<Queued> evicted) {

        this.evicted = evicted;
    }

    /**
     * A result: what identifies it, the frame to send, and its send on the connection held now.
     *
     * @param about        the result without its payload nor its error text, which only the frame holds
     * @param frame        the serialized {@code Result}
     * @param size         UTF-8 size of the frame
     * @param sentAt       when it was handed over, 0 while it waits
     * @param named        whether the log already says that it may be lost
     * @param acknowledges whether it only answers a {@code Cancel} for a task that did not run here: no task runs again when it is lost
     * @author David CABILLIC
     */
    record Queued(FermionMsg.Result about, String frame, long size, long sentAt, boolean named, boolean acknowledges) {

        /**
         * The entry of a result.
         *
         * @param result the result
         * @param frame  its serialized form
         * @return the entry
         */
        static Queued of(final FermionMsg.Result result, final String frame) {

            return of(result, frame, false);
        }

        /**
         * The entry of the answer to a {@code Cancel} for a task that does not run here.
         *
         * @param result the answer
         * @param frame  its serialized form
         * @return the entry
         */
        static Queued acknowledgement(final FermionMsg.Result result, final String frame) {

            return of(result, frame, true);
        }

        private static Queued of(final FermionMsg.Result result, final String frame, final boolean acknowledges) {

            final FermionMsg.Result about = new FermionMsg.Result(result.correlationId(), result.globalTransactionId(), result.action(), result.success(), null,
                    result.errorKind(), null, result.stepId(), result.taskId());
            return new Queued(about, frame, frame.getBytes(StandardCharsets.UTF_8).length, 0, false, acknowledges);
        }

        /** Entry of the task, {@code null} from a fermion before {@code taskId}. */
        String taskId() {

            return about.taskId();
        }

        /** Whether the task succeeded. */
        boolean success() {

            return about.success();
        }

        /** The ids of the task, for the log. */
        String task() {

            return "correlationId=" + about.correlationId() + " step=" + about.stepId() + " taskId=" + about.taskId();
        }

        /** Whether it leaves in several frames. */
        boolean isLong() {

            return size > ResultOutbox.ONE_FRAME;
        }

        /** Whether it is a {@code busy} or an {@code interrupted}: fermion may keep the {@code taskId} after it, so a second one could answer a new command. */
        boolean once() {

            return BUSY.equals(about.errorKind()) || FermionMsg.Cancel.INTERRUPTED.equals(about.errorKind());
        }

        /** Whether, once sent, it answers a command fermion sends again: a success with a {@code taskId}, not larger than the memory. */
        boolean answers() {

            return success() && taskId() != null && size <= ResultOutbox.REMEMBERED_BYTES;
        }

        /** Handed over at that time. */
        Queued sent(final long at) {

            return new Queued(about, frame, size, at, named, acknowledges);
        }

        /** Named in the log as perhaps lost. */
        Queued asNamed() {

            return new Queued(about, frame, size, sentAt, true, acknowledges);
        }

        /** To be sent again, as if it had never been. */
        Queued unsent() {

            return new Queued(about, frame, size, 0, false, acknowledges);
        }

        /**
         * Whether a {@code Cancel} names this result's task, as the endpoint finds a running task: by entry when both carry a {@code taskId},
         * else by instance and step (by instance when the cancel names no step).
         *
         * @param cancel the cancel
         * @return true when the cancel is about this task
         */
        boolean cancelledBy(final FermionMsg.Cancel cancel) {

            if (cancel.taskId() != null && cancel.taskId().equals(taskId())) {
                return true;
            }
            if (cancel.taskId() != null && taskId() != null) {
                return false;
            }
            return cancel.correlationId() != null && cancel.correlationId().equals(about.correlationId())
                    && (cancel.stepId() == null || cancel.stepId().equals(about.stepId()));
        }
    }

    /**
     * Adds an entry, then evicts the oldest ones of its kind until both bounds hold.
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
        final Share share = share(entry);
        share.count++;
        share.bytes += entry.size();
        while (share.count > maxCount || share.bytes > maxBytes) {
            evict(removeOldest(entry.acknowledges()));
        }
    }

    private Queued removeOldest(final boolean acknowledgement) {

        final Iterator<Queued> it = entries.iterator();
        Queued oldest = it.next();
        while (oldest.acknowledges() != acknowledgement) {
            oldest = it.next();
        }
        it.remove();
        return left(oldest);
    }

    private Share share(final Queued entry) {

        return entry.acknowledges() ? acknowledgements : results;
    }

    /** An entry is no longer in the queue. */
    private Queued left(final Queued entry) {

        final Share share = share(entry);
        share.count--;
        share.bytes -= entry.size();
        return entry;
    }

    private void evict(final Queued entry) {

        if (!entry.acknowledges()) {
            dropped++;
        }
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
        return sent == null ? null : left(sent);
    }

    /** Evicts the oldest entry of a queue that has one, as a bound does. */
    void giveUp() {

        evict(left(entries.removeFirst()));
    }

    /**
     * Removes every entry.
     *
     * @return the entries, oldest first
     */
    List<Queued> drain() {

        final List<Queued> all = new ArrayList<>(entries);
        entries.clear();
        all.forEach(this::left);
        return all;
    }

    /**
     * Removes the entries of the task a {@code Cancel} names.
     *
     * @param cancel the cancel
     * @return the entries removed
     */
    List<Queued> cancel(final FermionMsg.Cancel cancel) {

        return removeIf(entry -> entry.cancelledBy(cancel));
    }

    /**
     * Removes the results of one entry.
     *
     * @param taskId the entry
     * @return the entries removed
     */
    List<Queued> remove(final String taskId) {

        return removeIf(entry -> taskId.equals(entry.taskId()));
    }

    private List<Queued> removeIf(final Predicate<Queued> named) {

        final List<Queued> removed = new ArrayList<>();
        final Iterator<Queued> it = entries.iterator();
        while (it.hasNext()) {
            final Queued entry = it.next();
            if (named.test(entry)) {
                it.remove();
                removed.add(left(entry));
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

        return results.bytes + acknowledgements.bytes;
    }

    /**
     * Number of results evicted by a bound since start-up, acknowledgements not counted.
     *
     * @return the count
     */
    long dropped() {

        return dropped;
    }
}
