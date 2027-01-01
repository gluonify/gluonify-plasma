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

    private boolean closed;

    /**
     * One call.
     *
     * @param callback       the application's callback
     * @param ids            the {@code correlationId}s
     * @param mayHaveStarted whether fermion may have received them
     * @author David CABILLIC
     */
    private record Batch(BiConsumer<List<String>, Boolean> callback, List<String> ids, boolean mayHaveStarted) {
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

        final BiConsumer<List<String>, Boolean> callback = sink.get();
        if (callback == null) {
            return;
        }
        lock.lock();
        try {
            if (closed) {
                return;
            }
            final List<String> ids = starts.stream().filter(WrittenStart.Id::toTell).map(WrittenStart.Id::correlationId).distinct().toList();
            if (ids.isEmpty()) {
                return;
            }
            batches.addLast(new Batch(callback, ids, mayHaveStarted));
            if (caller == null) {
                caller = Thread.ofVirtual().name(THREAD).unstarted(this::tellAll);
                caller.start();
            }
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
            Thread.interrupted(); // left set by the call before; under the lock, so never the one of close, which leaves no batch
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
     * Waits for the calls, then tells nothing more. Past the bound the one that runs is interrupted and a WARN names the starts of the others.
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
