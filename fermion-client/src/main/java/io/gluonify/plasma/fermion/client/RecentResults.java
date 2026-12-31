package io.gluonify.plasma.fermion.client;

import io.gluonify.plasma.fermion.FermionMsg;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;

/**
 * The results handed over on the connection held now that its end may still call into question: all of them while fermion has said nothing on it, those of
 * the last {@link #PROBATION} once it spoke (it stops reading a connection before it says that it ends it). Bounded as the memory of the successes; past
 * the bounds the oldest is taken for delivered, and the last tasks that no memory answers for are kept by name. Not thread-safe: {@link ResultOutbox} calls
 * it under its lock.
 *
 * @author David CABILLIC
 */
final class RecentResults {

    /** How long the connection must live after a result, once fermion spoke on it, for the result to count as delivered (the other kits' too). */
    static final Duration PROBATION = Duration.ofSeconds(10);

    /**
     * A result past the bounds.
     *
     * @param task   the ids of its task, for the log
     * @param sentAt when it was handed over
     * @author David CABILLIC
     */
    private record Passed(String task, long sentAt) {
    }

    /**
     * The results past the bounds that no memory answers for.
     *
     * @param tasks  the ids of the last ones
     * @param others how many more there were, at most
     * @author David CABILLIC
     */
    record Beyond(List<String> tasks, int others) {
    }

    private final Consumer<ResultQueue.Queued> delivered;

    private final ResultQueue entries = new ResultQueue(this::pastTheBounds);

    private final Deque<Passed> passed = new ArrayDeque<>();

    private int others;

    /**
     * None yet.
     *
     * @param delivered called with each result taken for delivered
     */
    RecentResults(final Consumer<ResultQueue.Queued> delivered) {

        this.delivered = delivered;
    }

    /**
     * A result handed over now.
     *
     * @param entry the result, with the time of its send
     */
    void add(final ResultQueue.Queued entry) {

        entries.add(entry, ResultOutbox.REMEMBERED_COUNT, ResultOutbox.REMEMBERED_BYTES);
    }

    private void pastTheBounds(final ResultQueue.Queued entry) {

        if (!entry.answers() && !entry.named()) {
            passed.addLast(new Passed(entry.task(), entry.sentAt()));
            if (passed.size() > ResultOutbox.REMEMBERED_COUNT) {
                passed.removeFirst();
                others++;
            }
        }
        delivered.accept(entry);
    }

    /**
     * Takes for delivered the results the connection has outlived. Only once fermion spoke on it.
     *
     * @param since when it first spoke
     * @param until now, or when the connection closed
     */
    void settle(final long since, final long until) {

        while (entries.peek() != null && outlived(entries.peek().sentAt(), since, until)) {
            delivered.accept(entries.poll());
        }
        while (!passed.isEmpty() && outlived(passed.peekFirst().sentAt(), since, until)) {
            passed.removeFirst();
        }
        if (passed.isEmpty()) {
            others = 0; // older than those named
        }
    }

    private static boolean outlived(final long sentAt, final long since, final long until) {

        return until - Math.max(sentAt, since) >= PROBATION.toNanos();
    }

    /**
     * Removes every result.
     *
     * @return the results, oldest first
     */
    List<ResultQueue.Queued> drain() {

        return entries.drain();
    }

    /**
     * Removes the names of the results past the bounds.
     *
     * @return those names
     */
    Beyond drainBeyond() {

        final Beyond beyond = new Beyond(passed.stream().map(Passed::task).toList(), others);
        passed.clear();
        others = 0;
        return beyond;
    }

    /**
     * Removes the results of one task.
     *
     * @param cancel the cancel that names it
     * @return the results removed
     */
    List<ResultQueue.Queued> cancel(final FermionMsg.Cancel cancel) {

        return entries.cancel(cancel);
    }

    /**
     * Removes the results of one entry.
     *
     * @param taskId the entry
     * @return the results removed
     */
    List<ResultQueue.Queued> remove(final String taskId) {

        return entries.remove(taskId);
    }
}
