package io.gluonify.plasma.fermion.client;

import io.gluonify.plasma.fermion.FermionMsg;
import io.quarkus.logging.Log;
import io.quarkus.websockets.next.WebSocketClientConnection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Where the task {@code Result}s go out: on the connection held now, after any result still waiting; while disconnected (or when the send
 * fails) into a bounded queue ({@code result-queue-size}, {@code result-queue-bytes}) replayed after the next {@code Hello}. The successful
 * results sent are remembered, bounded ({@link #REMEMBERED_COUNT} results, {@link #REMEMBERED_BYTES} bytes, oldest forgotten first), so
 * that a command fermion sends again for an entry whose success it has not received (a resend after a reconnection, a result lost with
 * its connection) is answered with that result instead of running the task again. A failed result is never used as an answer: a fermion
 * that did not receive it wants the task run again, and an earlier one retries a failure under the same {@code taskId}.
 * <p>
 * Nothing answers an accepted {@code auth}: until fermion says something on a connection it may still refuse it, and then it took nothing of
 * what was sent there. The results sent meanwhile are kept (same bounds as the memory) and wait again after a refusal, in their order.
 * <p>
 * Thread-safe: every change happens under the outbox's own lock, every send under it is bounded ({@code send-timeout}); the lookup of a
 * successful result by entry ({@link #successOf(String)}) reads concurrent maps without the lock.
 *
 * @author David CABILLIC
 */
final class ResultOutbox {

    /** Bound on the number of successful results remembered after they were sent. */
    static final int REMEMBERED_COUNT = 100;

    /** Bound on the total UTF-8 size of the successful results remembered after they were sent (4 MiB). */
    static final long REMEMBERED_BYTES = 4L << 20;

    /** What fermion has said on the connection held now. */
    private enum Peer {

        /** Nothing yet: it may still refuse the connection. */
        SILENT,

        /** Something else than a refusal. */
        ACCEPTED,

        /** A refusal: it closes the connection and takes nothing from it. */
        REFUSED
    }

    private final Object lock = new Object();

    private final Supplier<FermionClientConfig> config;

    /** Successful results waiting for a connection, by entry: read without the lock. */
    private final Map<String, String> waitingSuccesses = new ConcurrentHashMap<>();

    /** Successful results sent and remembered, by entry: read without the lock. */
    private final Map<String, String> sentSuccesses = new ConcurrentHashMap<>();

    private final ResultQueue waiting = new ResultQueue(this::onDropped);

    private final ResultQueue sent = new ResultQueue(e -> forget(sentSuccesses, e));

    /** Results sent while fermion was silent on the connection; past the bounds the oldest is taken for delivered. Its successes are in the index of the sent ones. */
    private final ResultQueue early = new ResultQueue(this::remember);

    private final AtomicReference<Peer> peer = new AtomicReference<>(Peer.SILENT);

    /**
     * An empty outbox.
     *
     * @param config the client's configuration (read at each use: bounds and send timeout)
     */
    ResultOutbox(final Supplier<FermionClientConfig> config) {

        this.config = config;
    }

    private void onDropped(final ResultQueue.Queued entry) {

        forget(waitingSuccesses, entry);
        Log.warnv("fermion-client=result-dropped correlationId={0} step={1} taskId={2} dropped={3}: fermion sends the task again, which runs again",
                entry.correlationId(), entry.stepId(), entry.taskId(), waiting.dropped());
    }

    private static void forget(final Map<String, String> index, final ResultQueue.Queued entry) {

        if (entry.taskId() != null) {
            index.remove(entry.taskId(), entry.frame());
        }
    }

    private static void index(final Map<String, String> index, final ResultQueue.Queued entry) {

        if (entry.taskId() != null && entry.success()) {
            index.put(entry.taskId(), entry.frame());
        }
    }

    /**
     * Sends a frame, bounded by {@code send-timeout}: a send that does not complete in time fails as on a closed connection.
     *
     * @param target the connection
     * @param frame  the frame
     * @param limit  the bound
     */
    static void sendBounded(final WebSocketClientConnection target, final String frame, final Duration limit) {

        target.sendText(frame).await().atMost(limit);
    }

    /**
     * Sends a result on {@code current} after the results still waiting; when that is not possible it waits for the next connection, or is
     * dropped with a WARN once the application stops.
     *
     * @param current the connection held now, or {@code null}
     * @param closing whether the application stops (nothing is queued then)
     * @param result  the result
     * @param frame   its serialized form
     */
    void send(final WebSocketClientConnection current, final boolean closing, final FermionMsg.Result result, final String frame) {

        final ResultQueue.Queued entry = ResultQueue.Queued.of(result, frame);
        synchronized (lock) {
            if (current != null && current.isOpen() && peer.get() != Peer.REFUSED) {
                try {
                    replay(current);
                    sendBounded(current, frame, config.get().sendTimeout());
                    passed(entry);
                    return;
                }
                catch (final RuntimeException e) {
                    Log.warnv("fermion-client=result correlationId={0} taskId={1} error={2}", result.correlationId(), result.taskId(), e.getMessage());
                }
            }
            if (closing) {
                Log.warnv("fermion-client=shutdown correlationId={0} taskId={1} result not delivered", result.correlationId(), result.taskId());
                return;
            }
            await(entry);
            Log.infov("fermion-client=result-queued correlationId={0} taskId={1} queued={2}", result.correlationId(), result.taskId(), waiting.size());
        }
    }

    /** A new connection, before its first frame: the previous one ended without a refusal, or its results already wait again. */
    void opened() {

        synchronized (lock) {
            deliverEarly();
            peer.set(Peer.SILENT);
        }
    }

    /** Fermion said something on the connection: it did not refuse it, and what was sent on it is delivered. */
    void accepted() {

        if (peer.get() != Peer.SILENT) {
            return; // without the lock, which a stalled send may hold
        }
        synchronized (lock) {
            if (peer.compareAndSet(Peer.SILENT, Peer.ACCEPTED)) {
                deliverEarly();
            }
        }
    }

    /** Fermion refused the connection. The results sent on it wait again, before the others; nothing once it had accepted it. */
    void refused() {

        synchronized (lock) {
            if (!peer.compareAndSet(Peer.SILENT, Peer.REFUSED)) {
                return;
            }
            final List<ResultQueue.Queued> again = early.drain();
            if (again.isEmpty()) {
                return;
            }
            again.forEach(e -> forget(sentSuccesses, e));
            again.addAll(waiting.drain());
            again.forEach(this::await);
            Log.infov("fermion-client=connection-refused queued={0}: the results sent on it wait again", waiting.size());
        }
    }

    private void deliverEarly() {

        early.drain().forEach(this::remember);
    }

    private void await(final ResultQueue.Queued entry) {

        index(waitingSuccesses, entry);
        waiting.add(entry, config.get().resultQueueSize(), config.get().resultQueueBytes().asLongValue());
    }

    /** The send of a result succeeded: it is delivered, unless fermion may still refuse the connection. */
    private void passed(final ResultQueue.Queued entry) {

        if (peer.get() == Peer.ACCEPTED) {
            remember(entry);
            return;
        }
        index(sentSuccesses, entry);
        early.add(entry, REMEMBERED_COUNT, REMEMBERED_BYTES);
    }

    private void remember(final ResultQueue.Queued entry) {

        if (entry.success() && entry.taskId() != null) {
            index(sentSuccesses, entry);
            sent.add(entry, REMEMBERED_COUNT, REMEMBERED_BYTES);
        }
    }

    /**
     * Sends the results waiting, oldest first; each leaves the queue once sent. A failure stops the replay and leaves the rest waiting. Nothing on
     * a connection fermion refused.
     *
     * @param target the connection
     * @throws RuntimeException when a send fails or times out
     */
    void replay(final WebSocketClientConnection target) {

        synchronized (lock) {
            if (peer.get() == Peer.REFUSED) {
                return;
            }
            final int count = waiting.size();
            ResultQueue.Queued next;
            while ((next = waiting.peek()) != null) {
                sendBounded(target, next.frame(), config.get().sendTimeout());
                forget(waitingSuccesses, waiting.poll());
                passed(next);
            }
            if (count > 0) {
                Log.infov("fermion-client=results-replayed count={0}", count);
            }
        }
    }

    /**
     * The successful result of a task entry known here, waiting or sent: the answer to a command fermion sends again for it. Without the lock.
     *
     * @param taskId the entry
     * @return the frame, {@code null} when no success of that entry is known
     */
    String successOf(final String taskId) {

        if (taskId == null) {
            return null;
        }
        final String waitingFrame = waitingSuccesses.get(taskId);
        return waitingFrame != null ? waitingFrame : sentSuccesses.get(taskId);
    }

    /**
     * Answers a command fermion sent again for an entry whose success is known here: the waiting results go out (that one among them), or the
     * remembered result is sent again. A failure is only logged: fermion sends the command again.
     *
     * @param current the connection held now, or {@code null}
     * @param taskId  the entry
     */
    void answer(final WebSocketClientConnection current, final String taskId) {

        synchronized (lock) {
            if (current == null || !current.isOpen()) {
                return;
            }
            try {
                if (waitingSuccesses.containsKey(taskId)) {
                    replay(current);
                    return;
                }
                final String frame = sentSuccesses.get(taskId);
                if (frame != null) {
                    sendBounded(current, frame, config.get().sendTimeout());
                }
            }
            catch (final RuntimeException e) {
                Log.debugv("fermion-client=result taskId={0} answer not sent error={1}", taskId, e.getMessage());
            }
        }
    }

    /**
     * Drops the results, waiting or remembered, of the task a {@code Cancel} names: fermion no longer waits for them.
     *
     * @param cancel the cancel
     * @return how many waiting results were dropped
     */
    int cancel(final FermionMsg.Cancel cancel) {

        synchronized (lock) {
            sent.cancel(cancel).forEach(e -> forget(sentSuccesses, e));
            early.cancel(cancel).forEach(e -> forget(sentSuccesses, e));
            final List<ResultQueue.Queued> removed = waiting.cancel(cancel);
            removed.forEach(e -> forget(waitingSuccesses, e));
            return removed.size();
        }
    }

    /**
     * Number of results waiting for a connection.
     *
     * @return the count
     */
    int waiting() {

        synchronized (lock) {
            return waiting.size();
        }
    }

    /**
     * Number of results dropped since start-up because the queue was full.
     *
     * @return the count
     */
    long dropped() {

        synchronized (lock) {
            return waiting.dropped();
        }
    }
}
