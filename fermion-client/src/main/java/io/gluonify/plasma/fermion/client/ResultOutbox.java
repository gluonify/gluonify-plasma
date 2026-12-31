package io.gluonify.plasma.fermion.client;

import io.gluonify.plasma.fermion.FermionMsg;
import io.quarkus.logging.Log;
import io.quarkus.websockets.next.WebSocketClientConnection;
import io.smallrye.mutiny.Uni;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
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
 * Nothing answers an accepted {@code auth}, nor a result: until fermion says something on a connection it may still refuse it, and when it ends one it had
 * accepted it may have left the last results unread. Those are kept ({@link RecentResults}, same bounds as the memory); when fermion says how it ends the
 * connection, {@link Ending#mayRepeat} tells which wait again, in their order, and a WARN names the others. After a connection cut without a word, none is
 * sent again and those no memory answers for are named. What fermion says counts only for the connection it said it on.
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
     * @param id       its identifier, {@code null} before the first one
     * @param peer     what fermion has said on it
     * @param since    when it first spoke
     * @param closedAt when the connection was seen closed, {@code null} before
     * @author David CABILLIC
     */
    private record Session(String id, Peer peer, long since, Long closedAt) {

        private boolean endedBy(final String connection) {

            return peer != Peer.OVER && Objects.equals(id, connection);
        }
    }

    /**
     * The connection before the one held now.
     *
     * @param id    its identifier
     * @param taken the results named at its end though fermion had said nothing on it: the ids of their tasks, for the log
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

    private final LongSupplier clock;

    /** The results with a {@code taskId} waiting for a connection, by entry: read without the lock. */
    private final Map<String, ResultQueue.Queued> waitingResults = new ConcurrentHashMap<>();

    /** The results with a {@code taskId} just sent, and the successes remembered, by entry: read without the lock. */
    private final Map<String, ResultQueue.Queued> sentResults = new ConcurrentHashMap<>();

    private final ResultQueue waiting = new ResultQueue(this::onDropped);

    private final ResultQueue sent = new ResultQueue(e -> forget(sentResults, e));

    private final RecentResults recent = new RecentResults(this::remember);

    /** Read and written under the lock. */
    private Former former = new Former(null, List.of());

    /** Read and written under the lock. */
    private Stuck stuck = NOT_STUCK;

    /** The long result blamed for the ends of the last signed-in connections. Read and written under the lock. */
    private Stuck blamed = NOT_STUCK;

    private final AtomicReference<Session> session = new AtomicReference<>(new Session(null, Peer.SILENT, 0, null));

    /**
     * An empty outbox.
     *
     * @param config the client's configuration (read at each use: bounds and send timeout)
     * @param mapper writes the frames
     * @param clock  nanoseconds, from any origin
     */
    ResultOutbox(final Supplier<FermionClientConfig> config, final Supplier<ObjectMapper> mapper, final LongSupplier clock) {

        this.config = config;
        this.mapper = mapper;
        this.clock = clock;
    }

    private void onDropped(final ResultQueue.Queued entry) {

        forget(waitingResults, entry);
        if (entry.acknowledges()) {
            Log.infov("fermion-client=acknowledgement-dropped {0}: fermion does without it", entry.task());
            return;
        }
        Log.warnv("fermion-client=result-dropped {0} dropped={1}: fermion sends the task again, which runs again, unless it has cancelled it", entry.task(), waiting.dropped());
    }

    private static void forget(final Map<String, ResultQueue.Queued> index, final ResultQueue.Queued entry) {

        if (entry.taskId() != null) {
            index.computeIfPresent(entry.taskId(), (_, known) -> known.frame().equals(entry.frame()) ? null : known);
        }
    }

    private static void index(final Map<String, ResultQueue.Queued> index, final ResultQueue.Queued entry) {

        if (entry.taskId() != null) {
            index.put(entry.taskId(), entry);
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

        send(current, closing, ResultQueue.Queued.of(result, frame));
    }

    /**
     * The same for an entry already made.
     *
     * @param current the connection held now, or {@code null}
     * @param closing whether the application stops (nothing is queued then)
     * @param entry   the result
     */
    void send(final WebSocketClientConnection current, final boolean closing, final ResultQueue.Queued entry) {

        final FermionMsg.Result result = entry.about();
        synchronized (lock) {
            if (current != null && current.isOpen() && session.get().peer() != Peer.OVER) {
                try {
                    replay(current);
                    sendResult(current, entry);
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
     * A new connection, before its first frame: the previous one ended without a word, or its results already wait again.
     *
     * @param connection its identifier
     */
    void opened(final String connection) {

        synchronized (lock) {
            final Session last = session.get();
            settle(last);
            final RecentResults.Beyond beyond = recent.drainBeyond();
            final List<ResultQueue.Queued> taken = recent.drain();
            final List<ResultQueue.Queued> unknown = taken.stream().filter(e -> !e.answers()).toList();
            lost(beyond, Ending.UNKNOWN);
            unknown.stream().filter(e -> !e.named()).forEach(e -> lost(e.task(), Ending.UNKNOWN));
            former = last.peer() == Peer.SILENT ? new Former(last.id(), Stream.concat(beyond.tasks().stream(), unknown.stream().map(ResultQueue.Queued::task)).toList())
                    : new Former(null, List.of());
            taken.forEach(this::remember);
            session.set(new Session(connection, Peer.SILENT, 0, null));
        }
    }

    /**
     * Fermion said something on a connection: it did not refuse it. What was sent on it counts as delivered once the connection has outlived it. Without the
     * lock, which a replay may hold: the frame does not wait for it.
     *
     * @param connection its identifier
     */
    void accepted(final String connection) {

        session.updateAndGet(now -> now.peer() == Peer.SILENT && Objects.equals(now.id(), connection)
                ? new Session(connection, Peer.ACCEPTED, clock.getAsLong(), now.closedAt()) : now);
    }

    /**
     * A connection closed: a result does not outlive it after that, however late the next one opens. Without the lock.
     *
     * @param connection its identifier
     */
    void closed(final String connection) {

        session.updateAndGet(now -> now.closedAt() == null && Objects.equals(now.id(), connection) ? new Session(connection, now.peer(), now.since(), clock.getAsLong())
                : now);
    }

    private void settle(final Session now) {

        if (now.peer() == Peer.ACCEPTED) {
            recent.settle(now.since(), now.closedAt() == null ? clock.getAsLong() : now.closedAt());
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
     * Fermion ends a connection. The results it may have left unread wait again, before the others, when a second one does no harm
     * ({@link Ending#mayRepeat}); a WARN names the others.
     *
     * @param connection its identifier
     * @param ending     what fermion says of it
     * @return whether this ends the connection held now: not a former one, nor one that had ended already
     */
    boolean ended(final String connection, final Ending ending) {

        synchronized (lock) {
            final Session before = session.getAndUpdate(now -> now.endedBy(connection) ? new Session(connection, Peer.OVER, now.since(), now.closedAt()) : now);
            if (!before.endedBy(connection)) {
                endedTooLate(connection, ending);
                return false;
            }
            settle(before);
            final boolean spoken = before.peer() == Peer.ACCEPTED;
            lost(recent.drainBeyond(), ending);
            final List<ResultQueue.Queued> again = new ArrayList<>();
            for (final ResultQueue.Queued entry : recent.drain()) {
                forget(sentResults, entry);
                if (ending.mayRepeat(entry, spoken)) {
                    again.add(entry.unsent());
                }
                else if (!entry.named()) {
                    lost(entry.task(), ending);
                }
            }
            if (ending == Ending.ENDED || spoken && ending != Ending.REFUSED) {
                blame(connection, again);
            }
            again.addAll(waiting.drain());
            again.forEach(this::await);
            return true;
        }
    }

    /**
     * Fermion ended a connection it had signed in: a result over its limit does that each time. The oldest long one it may have left unread is blamed, one at a
     * time: fermion reads in order, so those before the cause were taken, and it becomes the oldest. The last connection allowed puts a short failure in its
     * place. Neither a refusal counts, nor an end without a known code when fermion had said nothing else: a wrong token would so lose results.
     */
    private void blame(final String connection, final List<ResultQueue.Queued> sentThere) {

        final int oldest = IntStream.range(0, sentThere.size()).filter(i -> sentThere.get(i).isLong()).findFirst().orElse(-1);
        if (oldest < 0) {
            return;
        }
        final ResultQueue.Queued entry = sentThere.get(oldest);
        blamed = new Stuck(entry, connection, entry.equals(blamed.entry()) ? blamed.connections() + 1 : 1);
        if (blamed.connections() >= FAILED_CONNECTIONS) {
            Log.warnv("fermion-client=result-given-up {0} success={1} bytes={2}: fermion ended {3} connections in a row after it, a failure {4} goes in its place",
                    entry.task(), entry.success(), entry.size(), FAILED_CONNECTIONS, NOT_DELIVERABLE);
            blamed = NOT_STUCK;
            sentThere.set(oldest, notDeliverable(entry));
        }
    }

    /** The short failure sent in the place of a result. */
    private ResultQueue.Queued notDeliverable(final ResultQueue.Queued entry) {

        final FermionMsg.Result result = entry.about(); // not read from the frame: Jackson refuses to read some of what it writes
        final FermionMsg.Result failure = new FermionMsg.Result(result.correlationId(), result.globalTransactionId(), result.action(), false,
                "the result could not be delivered: " + entry.size() + " bytes", NOT_DELIVERABLE, null, result.stepId(), result.taskId());
        return ResultQueue.Queued.of(failure, mapper.get().writeValueAsString(failure));
    }

    /** The end of a connection read after the next one opened: too late to send its results again, those no memory answers for are named (already, but not that it was refused). */
    private void endedTooLate(final String connection, final Ending ending) {

        if (Objects.equals(former.id(), connection)) {
            if (ending == Ending.REFUSED) {
                former.taken().forEach(task -> lost(task, ending));
            }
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

    private static void lost(final RecentResults.Beyond beyond, final Ending ending) {

        beyond.tasks().forEach(task -> lost(task, ending));
        if (beyond.others() > 0) {
            Log.warnv("fermion-client=results-unknown others={0} at most: sent on the same connection before those named, more than are followed", beyond.others());
        }
    }

    private void await(final ResultQueue.Queued entry) {

        index(waitingResults, entry);
        waiting.add(entry, config.get().resultQueueSize(), config.get().resultQueueBytes().asLongValue());
    }

    /**
     * Sends a result. A send that fails, or whose connection is closed by its end, does not say whether fermion read the result (the last frame of a long one
     * still leaves when the server says, while it reads the first ones, that it closes the connection): it waits again when fermion would recognise a second one,
     * else it is named and counts as sent, so that only a refusal of the connection sends it again.
     *
     * @return false when it counts as sent on a connection that no longer works
     */
    private boolean sendResult(final WebSocketClientConnection target, final ResultQueue.Queued entry) {

        final boolean open = target.isOpen();
        try {
            sendBounded(target, entry.frame(), config.get().sendTimeout());
        }
        catch (final RuntimeException e) {
            if (!open || Ending.ENDED.mayRepeat(entry, true)) {
                throw e;
            }
            return named(entry);
        }
        if (!target.isOpen()) {
            if (Ending.ENDED.mayRepeat(entry, true)) {
                throw new IllegalStateException("closed while the result was being sent");
            }
            return named(entry);
        }
        passed(entry);
        return true;
    }

    private boolean named(final ResultQueue.Queued entry) {

        lost(entry.task(), Ending.ENDED);
        passed(entry.asNamed());
        return false;
    }

    /** Sends the oldest result waiting, which then leaves the queue; a failure is noted, then thrown. */
    private void deliver(final WebSocketClientConnection target, final ResultQueue.Queued entry) {

        final boolean works;
        try {
            works = sendResult(target, entry);
        }
        catch (final RuntimeException e) {
            failed(entry);
            throw e;
        }
        forget(waitingResults, waiting.poll());
        if (!works) {
            throw new IllegalStateException("the connection no longer takes the results");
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
            Log.warnv("fermion-client=result-given-up {0} success={1} bytes={2}: its send failed on {3} connections in a row", entry.task(), entry.success(), entry.size(),
                    FAILED_CONNECTIONS);
            stuck = NOT_STUCK;
            giveUp(entry);
        }
    }

    /** The oldest result waiting leaves the queue: remembered as if it were sent when it can answer a resend, else dropped. */
    private void giveUp(final ResultQueue.Queued oldest) {

        if (oldest.answers()) {
            remember(oldest);
            forget(waitingResults, waiting.poll());
        }
        else {
            waiting.giveUp();
        }
    }

    /** A result was handed over: it is delivered once its connection has outlived it. */
    private void passed(final ResultQueue.Queued entry) {

        stuck = NOT_STUCK;
        settle(session.get());
        final ResultQueue.Queued now = entry.sent(clock.getAsLong());
        index(sentResults, now);
        recent.add(now);
    }

    /** A result taken for delivered: a success answers the command fermion sends again. */
    private void remember(final ResultQueue.Queued entry) {

        if (entry.answers()) {
            index(sentResults, entry);
            sent.add(entry, REMEMBERED_COUNT, REMEMBERED_BYTES);
        }
        else {
            forget(sentResults, entry);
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
        final ResultQueue.Queued known = waitingResults.getOrDefault(taskId, sentResults.get(taskId));
        return known != null && known.success() ? known.frame() : null;
    }

    /**
     * An entry runs again here: its former result, a failure, must not be sent once more, it would end the new run. Without the lock when there is none.
     *
     * @param taskId the entry
     */
    void runsAgain(final String taskId) {

        if (waitingResults.containsKey(taskId) || sentResults.containsKey(taskId)) {
            synchronized (lock) {
                recent.remove(taskId).forEach(e -> forget(sentResults, e));
                waiting.remove(taskId).forEach(e -> forget(waitingResults, e));
            }
        }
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
                if (waitingResults.containsKey(taskId)) {
                    replay(current);
                    return;
                }
                final String frame = successOf(taskId);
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
            sent.cancel(cancel).forEach(e -> forget(sentResults, e));
            recent.cancel(cancel).forEach(e -> forget(sentResults, e));
            final List<ResultQueue.Queued> removed = waiting.cancel(cancel);
            removed.forEach(e -> forget(waitingResults, e));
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
