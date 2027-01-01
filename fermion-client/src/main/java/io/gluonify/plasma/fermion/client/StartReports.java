package io.gluonify.plasma.fermion.client;

import io.quarkus.logging.Log;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/**
 * Tells the application of the starts whose outcome is unknown, each once, on a thread of its own: {@link #tell} only queues the call, so the client may hold
 * its lock. Thread-safe.
 *
 * @author David CABILLIC
 */
final class StartReports {

    private static final String THREAD = "fermion-start-unknown";

    private final AtomicReference<BiConsumer<List<String>, Boolean>> sink = new AtomicReference<>();

    private final Object lock = new Object();

    /** Created by the first batch, {@code null} before. Guarded by {@code lock}. */
    private ExecutorService calls;

    /** Guarded by {@code lock}. */
    private boolean closed;

    /**
     * Who is told from now on.
     *
     * @param callback the application's callback, or {@code null} for nobody
     */
    void to(final BiConsumer<List<String>, Boolean> callback) {

        sink.set(callback);
    }

    /**
     * Tells a batch of starts, without those told already. Nothing without a callback, nor after {@link #close}.
     *
     * @param starts         the starts
     * @param mayHaveStarted whether fermion may have received them
     */
    void tell(final List<WrittenStart.Id> starts, final boolean mayHaveStarted) {

        final BiConsumer<List<String>, Boolean> callback = sink.get();
        if (callback == null) {
            return;
        }
        synchronized (lock) {
            if (closed) {
                return;
            }
            final List<String> ids = starts.stream().filter(WrittenStart.Id::toTell).map(WrittenStart.Id::correlationId).toList();
            if (ids.isEmpty()) {
                return;
            }
            if (calls == null) {
                calls = Executors.newSingleThreadExecutor(Thread.ofVirtual().name(THREAD).factory());
            }
            calls.execute(() -> call(callback, ids, mayHaveStarted));
        }
    }

    private static void call(final BiConsumer<List<String>, Boolean> callback, final List<String> ids, final boolean mayHaveStarted) {

        try {
            callback.accept(ids, mayHaveStarted);
        }
        catch (final Exception e) { // whatever the application throws, a checked exception thrown sneakily included
            Log.errorv(e, "fermion-client=start-unknown-sink count={0} first={1} error={2}", ids.size(), ids.getFirst(), e.getMessage());
        }
    }

    /**
     * Waits for the calls under way, then tells nothing more. Past the bound the one that runs is interrupted and a WARN counts the others.
     *
     * @param limit the bound
     */
    @SuppressWarnings("PMD.CloseResource") // shut down below: its close() would wait for the callback without a bound
    void close(final Duration limit) {

        final ExecutorService last;
        synchronized (lock) {
            closed = true;
            last = calls;
            calls = null;
        }
        if (last == null) {
            return;
        }
        last.shutdown();
        try {
            if (last.awaitTermination(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                return;
            }
        }
        catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        Log.warnv("fermion-client=start-unknown-sink batches={0} not told: the callback still ran when the application stopped, interrupted", last.shutdownNow().size());
    }
}
