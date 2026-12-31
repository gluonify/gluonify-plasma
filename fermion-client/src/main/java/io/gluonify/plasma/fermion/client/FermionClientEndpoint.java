package io.gluonify.plasma.fermion.client;

import io.gluonify.plasma.fermion.FermionMsg;
import io.quarkus.logging.Log;
import io.quarkus.websockets.next.InboundProcessingMode;
import io.quarkus.websockets.next.OnClose;
import io.quarkus.websockets.next.OnError;
import io.quarkus.websockets.next.OnPongMessage;
import io.quarkus.websockets.next.OnTextMessage;
import io.quarkus.websockets.next.WebSocketClient;
import io.quarkus.websockets.next.WebSocketClientConnection;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.common.annotation.NonBlocking;
import io.vertx.core.buffer.Buffer;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Client side of the channel: runs the {@code Command}s (off the event thread) and answers with a {@code Result}, relays the {@code Error}s.
 * Authentication and the {@code Hello} are sent by {@link FermionClient} as soon as the connection is obtained.
 * <p>
 * {@link InboundProcessingMode#CONCURRENT} processing: each {@code Command} is run on a worker thread as soon as it is received, without waiting for the
 * end of the previous ones. A long skill (native build, waiting for a human decision) therefore no longer blocks the node's other tasks; each
 * {@code Result} is sent as soon as its task ends, in order of completion and not of arrival (fermion matches them by {@code correlationId}).
 * A handler must therefore be safe under concurrent access (as stateless {@code @ApplicationScoped} beans already are).
 * <p>
 * Heartbeat: while a task is running, a {@code Progress} is sent every {@code gluonify.fermion.client.heartbeat-interval} (60 s by
 * default); fermion therefore does not resend a long task to another node as long as this one gives a sign of life. A handler may also send
 * structured events ({@link TaskContext#progress(Map)}).
 * <p>
 * Cancellation: a {@code Cancel} reaches the handler of the running task through {@link SkillHandler#onCancel}; when the task is not running
 * here (already finished, or lost by a restart), the endpoint acknowledges it at once with a failure of kind {@code interrupted}.
 * <p>
 * Task entry ({@code taskId}, since round 79): every {@code Result} and {@code Progress} repeats the {@code taskId} of its {@code Command}; a
 * running task is known by its {@code taskId} when the command carries one (by {@code correlationId} and {@code stepId} otherwise), so a
 * {@code Cancel} that names an entry stops that entry only, even when another entry of the same step runs beside it; its acknowledgement
 * repeats the {@code taskId}.
 * <p>
 * Reconnection: everything a running task sends (heartbeats, events, its {@code Result}) goes through {@link FermionClient}'s connection of the
 * moment, not the one its command came on; a result that ends during an outage waits in the client's bounded queue and follows the next
 * {@code Hello}. A command fermion sends again for an entry ({@code taskId}) that still runs here is not run a second time: a heartbeat
 * answers it; one for an entry whose success is known here (waiting, or sent and remembered, {@link ResultOutbox}) is answered with that
 * result. One for an entry that failed here runs. A {@code Cancel} for a task whose result is known drops that result and is acknowledged as for a
 * task that does not run here.
 *
 * @author David CABILLIC
 */
@WebSocketClient(path = "/ws/fermion/{nodeId}", inboundProcessingMode = InboundProcessingMode.CONCURRENT)
public class FermionClientEndpoint {

    private static final String KEY_SEPARATOR = "/";

    /** Prefix of the key of a task known by its entry ({@code taskId}). */
    private static final String TASK_KEY = "task:";

    /** Prefix of the key of a task known by its instance and step (a command without {@code taskId}). */
    private static final String STEP_KEY = "step:";

    @Inject
    SkillHandlerRegistry registry;

    @Inject
    FermionClient client;

    @Inject
    ObjectMapper mapper;

    @Inject
    FermionClientConfig config;

    /** Heartbeat thread, shared by all tasks (created on the first task, never statically). */
    private volatile ScheduledExecutorService heartbeats;

    /** Tasks in progress, by {@code taskId} or else by {@code correlationId} and {@code stepId}: where a {@code Cancel} finds its handler. */
    private final Map<String, Running> running = new ConcurrentHashMap<>();

    /** A task in progress: its handler, its context and its heartbeat frame ({@code null} if it could not be written). */
    private record Running(SkillHandler handler, TaskContext context, String beat) {
    }

    /**
     * Handles one frame from fermion: runs a {@code Command} (its result goes through the client, see the class comment), passes a
     * {@code Cancel}, relays {@code Error} and {@code Done}.
     *
     * @param raw        the frame
     * @param connection the connection it came on
     * @return {@code null}: every answer goes through the client, which sends one message at a time (Quarkus would send a returned one beside it)
     */
    @OnTextMessage
    @Blocking
    public String onMessage(final String raw, final WebSocketClientConnection connection) {

        final FermionMsg msg = parsed(raw);
        if (msg != null) {
            client.heard(connection, msg);
            handle(msg);
        }
        return null;
    }

    private FermionMsg parsed(final String raw) {

        try {
            return read(raw);
        }
        catch (final RuntimeException e) {
            Log.errorv(e, "fermion-client=parse error={0}", e.getMessage());
            return null;
        }
    }

    private void handle(final FermionMsg msg) {

        switch (msg) {
            case final FermionMsg.Error error -> client.fireWorkflowError(error);
            case final FermionMsg.Done done -> client.fireWorkflowDone(done);
            case final FermionMsg.Cancel cancel -> cancel(cancel);
            case final FermionMsg.Command command -> run(command);
            case FermionMsg.Auth _, FermionMsg.Hello _, FermionMsg.Start _, FermionMsg.Result _, FermionMsg.Progress _ ->
                    Log.warnv("fermion-client=unexpected frame type={0}", msg.getClass().getSimpleName());
        }
    }

    /** A frame of fermion. An error whose {@code code} is an object or an array is read with an empty one: another value is an unknown end, not an unreadable frame. */
    private FermionMsg read(final String raw) {

        try {
            return mapper.readValue(raw, FermionMsg.class);
        }
        catch (final JacksonException e) {
            if (mapper.readTree(raw) instanceof final ObjectNode frame && frame.path("code").isContainer()) {
                frame.put("code", ""); // a value, so that it is not taken for an earlier fermion's silence
                return mapper.treeToValue(frame, FermionMsg.class);
            }
            throw e;
        }
    }

    /**
     * Runs a command and sends its result through the client; nothing when the same entry already runs here or its success is known. A
     * successful task stays registered until its result is sent or queued (and so known), so a resend in between finds it; a failed one is
     * released before its result goes out, so that the same entry, sent again, runs.
     */
    private void run(final FermionMsg.Command command) {

        client.watchRunning(this::beats);
        final SkillHandler handler = registry.get(command.action());
        if (handler == null) {
            Log.warnv("fermion-client=command action={0} no handler", command.action());
            deliver(failure(command, "No handler for action " + command.action(), "NO_HANDLER"));
            return;
        }
        final TaskContext context = new TaskContext(command.globalTransactionId(), command.correlationId(), command.action(), command.payload(), mapper,
                command.stepId(), data -> sendEvent(command, data), command.taskId());
        final Running task = new Running(handler, context, write(FermionMsg.Progress.of(command, null)));
        final String key = key(command);
        if (!register(key, task, command)) {
            return;
        }
        final ScheduledFuture<?> heartbeat = startHeartbeat(command, task.beat());
        try {
            final FermionMsg.Result result = execute(command, task);
            stop(heartbeat);
            if (!result.success()) {
                // fermion retries under a new taskId, an earlier one under the same: that retry must find the entry free, not be taken for a resend
                running.remove(key, task);
            }
            deliver(result);
        }
        finally {
            stop(heartbeat);
            running.remove(key, task);
        }
    }

    /**
     * Registers a task about to run. A task known by its entry is refused when that entry already runs here (fermion sent the command again,
     * typically after a reconnection: answered by a heartbeat) or when its success is known here, waiting or sent (answered by that result
     * again). The last result of an entry being a failure, the command runs.
     */
    private boolean register(final String key, final Running task, final FermionMsg.Command command) {

        if (command.taskId() == null) {
            running.put(key, task);
            return true;
        }
        if (running.putIfAbsent(key, task) != null) {
            Log.infov("fermion-client=command correlationId={0} taskId={1} already running here, not started again", command.correlationId(),
                    command.taskId());
            client.sendProgress(task.beat());
            return false;
        }
        if (client.successOf(command.taskId()) != null) {
            running.remove(key, task);
            Log.infov("fermion-client=command correlationId={0} taskId={1} already succeeded here, answered with its result", command.correlationId(),
                    command.taskId());
            client.answerWithSuccess(command.taskId());
            return false;
        }
        client.runsAgain(command.taskId());
        return true;
    }

    /** The heartbeat frame of every task running now (sent by the client right after each {@code Hello}). */
    private List<String> beats() {

        return running.values().stream().map(Running::beat).filter(Objects::nonNull).toList();
    }

    private static void stop(final ScheduledFuture<?> heartbeat) {

        if (heartbeat != null) {
            heartbeat.cancel(false);
        }
    }

    /** Sends a result through the client (queued while disconnected). */
    private void deliver(final FermionMsg.Result result) {

        final String frame = write(result);
        if (frame != null) {
            client.sendResult(result, frame);
        }
    }

    private void acknowledge(final FermionMsg.Result result) {

        final String frame = write(result);
        if (frame != null) {
            client.acknowledge(result, frame);
        }
    }

    /** Passes the cancellation to the running handler, or acknowledges it when the task does not run here. */
    private void cancel(final FermionMsg.Cancel cancel) {

        final Running task = find(cancel);
        if (task == null) {
            final int dropped = client.cancelQueued(cancel);
            if (dropped > 0) {
                Log.infov("fermion-client=cancel correlationId={0} taskId={1} queued results dropped={2}", cancel.correlationId(), cancel.taskId(), dropped);
            }
            Log.infov("fermion-client=cancel correlationId={0} step={1} taskId={2} not running, acknowledged", cancel.correlationId(), cancel.stepId(),
                    cancel.taskId());
            acknowledge(FermionMsg.Result.interrupted(cancel));
            return;
        }
        Log.infov("fermion-client=cancel correlationId={0} action={1} taskId={2} resumable={3}", cancel.correlationId(), cancel.action(), cancel.taskId(),
                cancel.resumable());
        try {
            task.handler().onCancel(task.context(), cancel);
        }
        catch (final RuntimeException e) {
            Log.errorv(e, "fermion-client=cancel correlationId={0} handler error={1}", cancel.correlationId(), e.getMessage());
        }
    }

    /**
     * The running task a {@code Cancel} names: by its entry when the cancel carries a {@code taskId} (a task started without one is then found by
     * its step, never a task of another entry), else the first task of the instance and step (of the instance when the step is absent).
     */
    private Running find(final FermionMsg.Cancel cancel) {

        final Running entry = cancel.taskId() == null ? null : running.get(TASK_KEY + cancel.taskId());
        if (entry != null) {
            return entry;
        }
        return running.values().stream()
                .filter(r -> cancel.taskId() == null || r.context().taskId() == null)
                .filter(r -> Objects.equals(cancel.correlationId(), r.context().correlationId()))
                .filter(r -> cancel.stepId() == null || cancel.stepId().equals(r.context().stepId()))
                .findFirst()
                .orElse(null);
    }

    /** Key of a running task: its entry when the command names one, else its instance and step. */
    private static String key(final FermionMsg.Command command) {

        return command.taskId() != null ? TASK_KEY + command.taskId() : stepKey(command.correlationId(), command.stepId());
    }

    private static String stepKey(final String correlationId, final String stepId) {

        return STEP_KEY + correlationId + KEY_SEPARATOR + (stepId == null ? "" : stepId);
    }

    /** Schedules the heartbeats of {@code command} on the client's current connection (skipped while disconnected); {@code null} if disabled. */
    private ScheduledFuture<?> startHeartbeat(final FermionMsg.Command command, final String frame) {

        final Duration every = config.heartbeatInterval();
        if (every == null || every.isZero() || every.isNegative() || frame == null) {
            return null;
        }
        final long millis = every.toMillis();
        return scheduler().scheduleAtFixedRate(() -> {
            if (!client.sendProgress(frame)) {
                Log.debugv("fermion-client=progress correlationId={0} not sent (not connected)", command.correlationId());
            }
        }, millis, millis, TimeUnit.MILLISECONDS);
    }

    @SuppressWarnings("PMD.CloseResource") // one daemon scheduler, created on first use and kept for the endpoint's lifetime
    private ScheduledExecutorService scheduler() {
        ScheduledExecutorService s = heartbeats;
        if (s == null) {
            synchronized (this) {
                s = heartbeats;
                if (s == null) {
                    s = Executors.newSingleThreadScheduledExecutor(r -> {
                        final Thread t = new Thread(r, "fermion-client-heartbeat");
                        t.setDaemon(true);
                        return t;
                    });
                    heartbeats = s;
                }
            }
        }
        return s;
    }

    private static FermionMsg.Result execute(final FermionMsg.Command command, final Running task) {

        try {
            final Map<String, Object> out = task.handler().handle(task.context());
            return FermionMsg.Result.ok(command, out);
        }
        catch (final SkillFailureException e) {
            Log.warnv("fermion-client=task correlationId={0} action={1} errorKind={2} error={3}", command.correlationId(), command.action(), e.errorKind(), e.getMessage());
            return failure(command, e.getMessage(), e.errorKind());
        }
        catch (final Exception e) {
            Log.errorv(e, "fermion-client=task correlationId={0} action={1} error={2}", command.correlationId(), command.action(), e.getMessage());
            return failure(command, e.getMessage() == null ? e.getClass().getName() : e.getMessage(), null);
        }
    }

    /** Sends a structured progress event of {@code command} on the client's current connection; dropped (logged) while disconnected. */
    private void sendEvent(final FermionMsg.Command command, final Map<String, Object> data) {

        if (!client.sendProgress(write(FermionMsg.Progress.of(command, null, data)))) {
            Log.debugv("fermion-client=progress correlationId={0} dropped (not connected)", command.correlationId());
        }
    }

    private static FermionMsg.Result failure(final FermionMsg.Command command, final String error, final String errorKind) {
        return FermionMsg.Result.failure(command, error, errorKind);
    }

    /** The answer to a ping of the client. */
    @OnPongMessage
    @NonBlocking
    void onPong(final Buffer payload, final WebSocketClientConnection connection) {

        client.answered(connection, payload);
    }

    @OnClose
    public void onClose(final WebSocketClientConnection connection) {
        client.connectionLost(connection);
    }

    @OnError
    public void onError(final Throwable t) {
        Log.warnv("fermion-client=error error={0}", t.getMessage());
    }

    private String write(final FermionMsg msg) {
        try {
            return mapper.writeValueAsString(msg);
        }
        catch (final Exception e) {
            Log.errorv(e, "fermion-client=write error={0}", e.getMessage());
            return null;
        }
    }
}
