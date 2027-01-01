package io.gluonify.plasma.fermion.client;

import io.quarkus.logging.Log;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * Tells the application of the starts whose outcome is unknown, each once, on a virtual thread that lives while there is something to tell: {@link #tell} only
 * queues the call, so the client may hold its lock. Thread-safe.
 *
 * @author David CABILLIC
 */
final class StartReports {

    private static final String THREAD = "fermion-start-unknown";

    private final AtomicReference<BiConsumer<List<String>, Boolean>> sink = new AtomicReference<>();

    private final ReentrantLock lock = new ReentrantLock();

    private final Condition idle = lock.newCondition();

    /** Guarded by {@code lock}, as all that follows. */
    private final Deque<Batch> batches = new ArrayDeque<>();

    /** Calls the application, {@code null} when there is nothing to tell. */
    private Thread caller;

    /** The batch being told is a start submitted after the stop. */
    private boolean answersStopped;

    private boolean closed;

    /**
     * One call.
     *
     * @param callback       the application's callback
     * @param ids            the {@code correlationId}s
     * @param mayHaveStarted whether fermion may have received them
     * @param stopped        whether it was submitted after the stop
     * @author David CABILLIC
     */
    private record Batch(BiConsumer<List<String>, Boolean> callback, List<String> ids, boolean mayHaveStarted, boolean stopped) {
    }

    /**
     * Who is told from now on.
     *
     * @param callback the application's callback, or {@code null} for nobody
     */
    void to(final BiConsumer<List<String>, Boolean> callback) {

        sink.set(callback);
    }

    /**
     * Tells a batch of starts, without those told already, an instance once. Nothing without a callback, nor after {@link #close}.
     *
     * @param starts         the starts
     * @param mayHaveStarted whether fermion may have received them
     */
    void tell(final List<WrittenStart.Id> starts, final boolean mayHaveStarted) {

        tell(starts, mayHaveStarted, false);
    }

    /**
     * Tells that a start submitted after the stop did not start. Not when the callback submits it in answer to such a call: it would go on for ever.
     *
     * @param start the start
     * @return whether the application is told
     */
    boolean tellStopped(final WrittenStart.Id start) {

        return tell(List.of(start), false, true);
    }

    private boolean tell(final List<WrittenStart.Id> starts, final boolean mayHaveStarted, final boolean stopped) {

        final BiConsumer<List<String>, Boolean> callback = sink.get();
        if (callback == null) {
            return false;
        }
        lock.lock();
        try {
            if (closed || stopped && answersStopped && Thread.currentThread().equals(caller)) {
                return false;
            }
            final List<String> ids = starts.stream().filter(WrittenStart.Id::toTell).map(WrittenStart.Id::correlationId).distinct().toList();
            if (ids.isEmpty()) {
                return false;
            }
            batches.addLast(new Batch(callback, ids, mayHaveStarted, stopped));
            if (caller == null) {
                caller = Thread.ofVirtual().name(THREAD).unstarted(this::tellAll);
                caller.start();
            }
            return true;
        }
        finally {
            lock.unlock();
        }
    }

    private void tellAll() {

        Batch batch;
        while ((batch = next()) != null) {
            call(batch);
        }
    }

    /** Calls the application; whatever it throws, an {@code Error} included, is logged. */
    private static void call(final Batch batch) {

        final FutureTask<Void> call = new FutureTask<>(() -> batch.callback().accept(batch.ids(), batch.mayHaveStarted()), null);
        call.run();
        if (call.state() == Future.State.FAILED) {
            final Throwable e = call.exceptionNow();
            Log.errorv(e, "fermion-client=start-unknown-sink count={0} first={1} error={2}", batch.ids().size(), batch.ids().getFirst(), e);
        }
    }

    private Batch next() {

        lock.lock();
        try {
            final Batch batch = batches.pollFirst();
            answersStopped = batch != null && batch.stopped();
            if (batch == null) {
                caller = null;
                idle.signalAll();
            }
            return batch;
        }
        finally {
            lock.unlock();
        }
    }

    /**
     * Waits for the calls, those the callback itself causes included, then tells nothing more. Past the bound the one that runs is interrupted and a WARN names
     * the starts of the others.
     *
     * @param limit the bound, for all of them
     */
    void close(final Duration limit) {

        lock.lock();
        try {
            final boolean told = waitUntilIdle(limit.toNanos());
            closed = true;
            if (!told) {
                final List<String> left = new ArrayList<>();
                batches.forEach(batch -> left.addAll(batch.ids()));
                Log.warnv("fermion-client=start-unknown-sink batches={0} not told correlationIds={1}: the callback still ran after {2} s when the application stopped,"
                        + " it was interrupted", batches.size(), SentStarts.Named.of(left).names(), limit.toSeconds());
                batches.clear();
                caller.interrupt();
            }
        }
        finally {
            lock.unlock();
        }
    }

    private boolean waitUntilIdle(final long limit) {

        long left = limit;
        try {
            while (caller != null && left > 0) {
                left = idle.awaitNanos(left);
            }
        }
        catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        return caller == null;
    }
}
