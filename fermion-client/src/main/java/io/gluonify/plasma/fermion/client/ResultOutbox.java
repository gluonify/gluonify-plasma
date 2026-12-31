package io.gluonify.plasma.fermion.client;

import io.gluonify.plasma.fermion.FermionMsg;
import io.quarkus.logging.Log;
import io.quarkus.websockets.next.WebSocketClientConnection;
import io.smallrye.mutiny.Uni;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import tools.jackson.databind.ObjectMapper;

/**
 * Where the task {@code Result}s go out: on the connection held now, after any result still waiting; while disconnected (or when the send
 * fails) into a bounded queue ({@code result-queue-size}, {@code result-queue-bytes}) replayed after the next {@code Hello}. The successful
 * results sent are remembered, bounded ({@link #REMEMBERED_COUNT} results, {@link #REMEMBERED_BYTES} bytes, oldest forgotten first), so
 * that a command fermion sends again for an entry whose success it has not received (a resend after a reconnection, a result lost with
 * its connection) is answered with that result instead of running the task again. A failed result is never used as an answer: a fermion
 * that did not receive it wants the task run again, and an earlier one retries a failure under the same {@code taskId}.
 * <p>
 * Nothing answers an accepted {@code auth}: until fermion says something on a connection it may still refuse it. The results sent meanwhile are
 * kept (same bounds as the memory) and wait again after a refusal, in their order. Fermion says the same when it closes, after an error, a
 * connection it had accepted, unless it adds a code ({@link Ending}): a result it took may so be sent twice, and it drops the second by its
 * {@code taskId}. What fermion says counts
 * only for the connection it said it on.
 * <p>
 * A result whose send fails waits again, first in the queue. One that fails on {@link #FAILED_CONNECTIONS} connections in a row, all accepted by
 * fermion, is given up with a WARN, so that it does not hold the others back for ever: a success is then remembered as if it were sent, a
 * failure is dropped and its task runs again. A connection fermion has said nothing on does not
 * count: a refused token looks the same, and loses nothing.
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

    /** Accepted connections in a row on which the send of one result may fail before it is given up. */
    static final int FAILED_CONNECTIONS = 10;

    /** The largest message that goes out in one WebSocket frame: a longer one may be refused for its size, which ends the connection. */
    static final int ONE_FRAME = 65_536;

    /** {@code errorKind} of the failure sent in the place of a result fermion cannot take (the Rust kit's too). */
    private static final String NOT_DELIVERABLE = "RESULT_NOT_DELIVERABLE";

    /** What fermion has said on the connection held now. */
    private enum Peer {

        /** Nothing yet: it may still refuse the connection. */
        SILENT,

        /** Something else than a refusal. */
        ACCEPTED,

        /** A refusal, or the end of the connection: it is being closed, nothing more is sent on it. */
        OVER
    }

    /**
     * The connection held now.
     *
     * @param id   its identifier, {@code null} before the first one
     * @param peer what fermion has said on it
     * @author David CABILLIC
     */
    private record Session(String id, Peer peer) {

        private boolean silent(final String connection) {

            return peer == Peer.SILENT && Objects.equals(id, connection);
        }

        private boolean endedBy(final String connection) {

            return peer != Peer.OVER && Objects.equals(id, connection);
        }
    }

    /**
     * The connection before the one held now.
     *
     * @param id    its identifier
     * @param taken the results taken for delivered at its end though fermion had said nothing on it, those no memory answers for: the ids of their tasks, for the log
     * @author David CABILLIC
     */
    private record Former(String id, List<String> taken) {
    }

    /**
     * A result that does not pass.
     *
     * @param entry       the result, {@code null} before the first failure
     * @param connection  the last connection it failed on
     * @param connections how many it failed on in a row
     * @author David CABILLIC
     */
    private record Stuck(ResultQueue.Queued entry, String connection, int connections) {
    }

    /** Held while a message is cut into frames: one node has one connection. */
    private static final Object HANDING_OVER = new Object();

    private static final Stuck NOT_STUCK = new Stuck(null, null, 0);

    private final Object lock = new Object();

    private final Supplier<FermionClientConfig> config;

    private final Supplier<ObjectMapper> mapper;

    /** Successful results waiting for a connection, by entry: read without the lock. */
    private final Map<String, String> waitingSuccesses = new ConcurrentHashMap<>();

    /** Successful results sent and remembered, by entry: read without the lock. */
    private final Map<String, String> sentSuccesses = new ConcurrentHashMap<>();

    private final ResultQueue waiting = new ResultQueue(this::onDropped);

    private final ResultQueue sent = new ResultQueue(e -> forget(sentSuccesses, e));

    /** Results sent while fermion was silent on the connection; past the bounds the oldest is taken for delivered. Its successes are in the index of the sent ones. */
    private final ResultQueue early = new ResultQueue(this::takeForDelivered);

    /** The tasks of the last results past those bounds that no memory answers for, bounded as well: named if the connection is refused. */
    private final Deque<String> passedOver = new ArrayDeque<>();

    /** Read and written under the lock. */
    private Former former = new Former(null, List.of());

    /** Read and written under the lock. */
    private Stuck stuck = NOT_STUCK;

    /** The long result blamed for the ends of the last signed-in connections. Read and written under the lock. */
    private Stuck blamed = NOT_STUCK;

    private final AtomicReference<Session> session = new AtomicReference<>(new Session(null, Peer.SILENT));

    /**
     * An empty outbox.
     *
     * @param config the client's configuration (read at each use: bounds and send timeout)
     * @param mapper reads and writes the frames
     */
    ResultOutbox(final Supplier<FermionClientConfig> config, final Supplier<ObjectMapper> mapper) {

        this.config = config;
        this.mapper = mapper;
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
     * Sends a message, bounded by {@code send-timeout}: a send that does not complete in time fails as on a closed connection. A long message leaves in
     * several frames, and one of another message in between breaks the connection: every send goes through here, handed over one at a time, without
     * waiting for its end.
     *
     * @param target the connection
     * @param frame  the frame
     * @param limit  the bound
     */
    static void sendBounded(final WebSocketClientConnection target, final String frame, final Duration limit) {

        final CompletableFuture<Void> sent;
        synchronized (HANDING_OVER) {
            sent = target.sendText(frame).subscribeAsCompletionStage();
        }
        Uni.createFrom().completionStage(sent).await().atMost(limit);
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
            if (current != null && current.isOpen() && session.get().peer() != Peer.OVER) {
                try {
                    replay(current);
                    sendResult(current, entry);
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

    /**
     * A new connection, before its first frame: the previous one ended without a refusal, or its results already wait again.
     *
     * @param connection its identifier
     */
    void opened(final String connection) {

        synchronized (lock) {
            final Session last = session.get();
            if (last.peer() == Peer.SILENT) {
                final List<ResultQueue.Queued> taken = early.drain();
                former = new Former(last.id(), Stream.concat(passedOver.stream(), taken.stream().filter(e -> !remembered(e)).map(ResultOutbox::task)).toList());
                taken.forEach(this::remember);
            }
            else {
                former = new Former(null, List.of());
            }
            deliverEarly();
            session.set(new Session(connection, Peer.SILENT));
        }
    }

    /**
     * Fermion said something on a connection: it did not refuse it, and what was sent on it is delivered (noted at the next send). Without the
     * lock, which a replay may hold: the frame does not wait for it.
     *
     * @param connection its identifier
     */
    void accepted(final String connection) {

        final Session now = session.get();
        if (now.silent(connection)) {
            session.compareAndSet(now, new Session(connection, Peer.ACCEPTED));
        }
    }

    /**
     * Whether fermion has accepted a connection.
     *
     * @param connection its identifier
     * @return true once it said something else than a refusal on it, while it is the one held now
     */
    boolean isAccepted(final String connection) {

        final Session now = session.get();
        return now.peer() == Peer.ACCEPTED && Objects.equals(now.id(), connection);
    }

    /**
     * Fermion ends a connection. The results sent on it before it said anything wait again, before the others: fermion drops the second of two
     * by its {@code taskId}. One without a {@code taskId} does so only after a refusal.
     *
     * @param connection its identifier
     * @param ending     what fermion says of it
     * @return whether this ends the connection held now: not a former one, nor one that had ended already
     */
    boolean ended(final String connection, final Ending ending) {

        synchronized (lock) {
            final Session before = session.getAndUpdate(now -> now.endedBy(connection) ? new Session(connection, Peer.OVER) : now);
            if (!before.endedBy(connection)) {
                endedTooLate(connection, ending);
                return false;
            }
            if (before.peer() == Peer.ACCEPTED) {
                deliverEarly();
                return true;
            }
            final List<ResultQueue.Queued> again = new ArrayList<>();
            for (final ResultQueue.Queued entry : early.drain()) {
                forget(sentSuccesses, entry);
                if (ending != Ending.REFUSED && entry.taskId() == null) {
                    lost(task(entry), ending);
                }
                else {
                    again.add(entry);
                }
            }
            if (ending == Ending.ENDED) {
                blame(connection, again);
            }
            again.addAll(waiting.drain());
            again.forEach(this::await);
            passedOver.forEach(task -> lost(task, ending));
            passedOver.clear();
            return true;
        }
    }

    /**
     * Fermion ended a connection it had signed in, without another word: a result over its limit does that each time. The oldest long one sent there is
     * blamed, one at a time: fermion reads in order, so those before the cause were taken, and it becomes the oldest. The last connection allowed puts a
     * short failure in its place. Neither a refusal nor an end without a known code counts: a wrong token would so lose results.
     */
    private void blame(final String connection, final List<ResultQueue.Queued> sentThere) {

        final int oldest = IntStream.range(0, sentThere.size()).filter(i -> sentThere.get(i).size() > ONE_FRAME).findFirst().orElse(-1);
        if (oldest < 0) {
            return;
        }
        final ResultQueue.Queued entry = sentThere.get(oldest);
        blamed = new Stuck(entry, connection, entry.equals(blamed.entry()) ? blamed.connections() + 1 : 1);
        if (blamed.connections() >= FAILED_CONNECTIONS) {
            Log.warnv("fermion-client=result-given-up {0} success={1} bytes={2}: fermion ended {3} connections in a row after it, a failure {4} goes in its place",
                    task(entry), entry.success(), entry.size(), FAILED_CONNECTIONS, NOT_DELIVERABLE);
            blamed = NOT_STUCK;
            sentThere.set(oldest, notDeliverable(entry));
        }
    }

    /** The short failure sent in the place of a result. */
    private ResultQueue.Queued notDeliverable(final ResultQueue.Queued entry) {

        final FermionMsg.Result result = (FermionMsg.Result) mapper.get().readValue(entry.frame(), FermionMsg.class);
        final FermionMsg.Result failure = new FermionMsg.Result(result.correlationId(), result.globalTransactionId(), result.action(), false,
                "the result could not be delivered: " + entry.size() + " bytes", NOT_DELIVERABLE, null, result.stepId(), result.taskId());
        return ResultQueue.Queued.of(failure, mapper.get().writeValueAsString(failure));
    }

    /** The end of a connection read after the next one opened: too late to send its results again, those no memory answers for are named. */
    private void endedTooLate(final String connection, final Ending ending) {

        if (Objects.equals(former.id(), connection)) {
            former.taken().forEach(task -> lost(task, ending));
            former = new Former(null, List.of());
        }
    }

    private static void lost(final String task, final Ending ending) {

        if (ending == Ending.REFUSED) {
            Log.warnv("fermion-client=result-lost {0}: its connection was refused, too late to send it once more; fermion sends the task again, which runs again", task);
        }
        else {
            Log.warnv("fermion-client=result-unknown {0}: its connection ended, fermion may have taken it; not sent again, the task runs again if it had not", task);
        }
    }

    /** A result past the bounds of the early ones: taken for delivered. */
    private void takeForDelivered(final ResultQueue.Queued entry) {

        if (remembered(entry)) {
            remember(entry);
            return;
        }
        passedOver.addLast(task(entry));
        if (passedOver.size() > REMEMBERED_COUNT) {
            passedOver.removeFirst();
        }
    }

    private static String task(final ResultQueue.Queued entry) {

        return "correlationId=" + entry.correlationId() + " step=" + entry.stepId() + " taskId=" + entry.taskId();
    }

    /** Whether a result, once sent, answers a command fermion sends again: a success with a {@code taskId}, not larger than the memory. */
    private static boolean remembered(final ResultQueue.Queued entry) {

        return entry.success() && entry.taskId() != null && entry.size() <= REMEMBERED_BYTES;
    }

    private void deliverEarly() {

        early.drain().forEach(this::remember);
        passedOver.clear();
    }

    private void await(final ResultQueue.Queued entry) {

        index(waitingSuccesses, entry);
        waiting.add(entry, config.get().resultQueueSize(), config.get().resultQueueBytes().asLongValue());
    }

    /**
     * Sends a result. The last frame of a long one still leaves when the server says, while it reads the first ones, that it closes the connection: that is not
     * a delivery. Fermion drops the second of two by its {@code taskId}; without one it cannot, so the result is named and counts as sent: only a refusal of
     * the connection sends it again.
     */
    private void sendResult(final WebSocketClientConnection target, final ResultQueue.Queued entry) {

        sendBounded(target, entry.frame(), config.get().sendTimeout());
        if (target.isOpen()) {
            return;
        }
        if (entry.taskId() != null) {
            throw new IllegalStateException("closed while the result was being sent");
        }
        lost(task(entry), Ending.ENDED);
    }

    /** Sends the oldest result waiting; a failure is noted, then thrown. */
    private void deliver(final WebSocketClientConnection target, final ResultQueue.Queued entry) {

        try {
            sendResult(target, entry);
        }
        catch (final RuntimeException e) {
            failed(entry);
            throw e;
        }
    }

    /** The send of the oldest result waiting failed: counted once for each accepted connection; the last one allowed takes it out of the queue. */
    private void failed(final ResultQueue.Queued entry) {

        final Session now = session.get();
        final boolean again = entry.equals(stuck.entry());
        if (now.peer() != Peer.ACCEPTED || again && Objects.equals(now.id(), stuck.connection())) {
            return;
        }
        stuck = new Stuck(entry, now.id(), again ? stuck.connections() + 1 : 1);
        if (stuck.connections() >= FAILED_CONNECTIONS) {
            Log.warnv("fermion-client=result-given-up correlationId={0} step={1} taskId={2} success={3} bytes={4}: its send failed on {5} connections in a row",
                    entry.correlationId(), entry.stepId(), entry.taskId(), entry.success(), entry.size(), FAILED_CONNECTIONS);
            stuck = NOT_STUCK;
            giveUp(entry);
        }
    }

    /** The oldest result waiting leaves the queue: remembered as if it were sent when it can answer a resend, else dropped. */
    private void giveUp(final ResultQueue.Queued oldest) {

        if (remembered(oldest)) {
            remember(oldest);
            forget(waitingSuccesses, waiting.poll());
        }
        else {
            waiting.giveUp();
        }
    }

    /** The send of a result succeeded: it is delivered, unless fermion may still refuse the connection. */
    private void passed(final ResultQueue.Queued entry) {

        stuck = NOT_STUCK;
        if (session.get().peer() == Peer.ACCEPTED) {
            deliverEarly();
            remember(entry);
            return;
        }
        if (remembered(entry)) {
            index(sentSuccesses, entry);
        }
        early.add(entry, REMEMBERED_COUNT, REMEMBERED_BYTES);
    }

    private void remember(final ResultQueue.Queued entry) {

        if (remembered(entry)) {
            index(sentSuccesses, entry);
            sent.add(entry, REMEMBERED_COUNT, REMEMBERED_BYTES);
        }
    }

    /**
     * Sends the results waiting, oldest first; each leaves the queue once sent. A failure stops the replay and leaves the rest waiting. Nothing on
     * a connection fermion ended.
     *
     * @param target the connection
     * @throws RuntimeException when a send fails or times out
     */
    void replay(final WebSocketClientConnection target) {

        synchronized (lock) {
            if (session.get().peer() == Peer.OVER) {
                return;
            }
            final int count = waiting.size();
            ResultQueue.Queued next;
            while ((next = waiting.peek()) != null) {
                deliver(target, next);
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
     * Number of results dropped since start-up: the queue was full, or they were given up and no memory can hold them.
     *
     * @return the count
     */
    long dropped() {

        synchronized (lock) {
            return waiting.dropped();
        }
    }
}
