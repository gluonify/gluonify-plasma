package io.gluonify.plasma.fermion.client;

import io.gluonify.plasma.fermion.FermionMsg;
import io.gluonify.plasma.fermion.NodeCapacity;
import io.gluonify.plasma.fermion.WorkflowDescriptor;
import io.gluonify.plasma.services.Endpoint;
import io.gluonify.plasma.services.GluonifyServices;
import io.quarkus.logging.Log;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import io.quarkus.websockets.next.WebSocketClientConnection;
import io.gluonify.plasma.quarkus.tls.GluonifyInternalTls;
import io.quarkus.websockets.next.WebSocketConnector;
import io.vertx.core.buffer.Buffer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import tools.jackson.databind.ObjectMapper;

/**
 * Permanent connection to gluonify-fermion and workflow submission API. A node can submit, run tasks (beans
 * {@link SkillHandler}), or both. Automatic reconnection; the {@code Start} messages emitted during a disconnection wait in a bounded queue.
 * The connection is closed when the application stops ({@link ShutdownEvent}), and never reopened after.
 * <p>
 * Everything a running task sends goes through the connection held NOW ({@link #sendProgress}, {@link #sendResult}), not the one its
 * command came on: a task that spans a reconnection keeps beating on the new connection, and its result, when it ends while the node is
 * disconnected, waits in a bounded queue replayed right after the next {@code Hello}, followed by one heartbeat per task still running.
 *
 * @author David CABILLIC
 */
@ApplicationScoped
public class FermionClient {

    private static final Duration PING_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    /** Bound on sending one task result under the lock: a stalled connection must not hold the reconnection back. */
    private static final Duration RESULT_SEND_TIMEOUT = Duration.ofSeconds(30);
    private static final String ERROR_SINK = "workflow-error-sink";
    private static final String DONE_SINK = "workflow-done-sink";

    @Inject
    FermionClientConfig config;

    @Inject
    NodeIdentity identity;

    @Inject
    SkillHandlerRegistry registry;

    @Inject
    Instance<WorkflowUsage> usages;

    @Inject
    Instance<FermionTokenProvider> tokens;

    /**
     * A {@link WebSocketConnector} is a stateful builder: {@code addHeader}, {@code baseUri} and {@code pathParam} accumulate. Reused, it
     * would add headers on every attempt until the server refuses (HTTP 431). So a NEW one is taken for each attempt, then discarded.
     */
    @Inject
    Instance<WebSocketConnector<FermionClientEndpoint>> connectorFactory;

    @Inject
    GluonifyInternalTls internalTls;

    @Inject
    ObjectMapper mapper;

    private final Object lock = new Object();
    private final Object urlLock = new Object();
    private final Deque<FermionMsg.Start> pending = new ArrayDeque<>();
    /** Results of tasks that ended while disconnected. Guarded by {@code lock}. */
    private final ResultQueue results = new ResultQueue();
    /** The heartbeat frames of the tasks running now, one per task (set by the endpoint), sent right after each {@code Hello}. */
    private final AtomicReference<Supplier<List<String>>> runningBeats = new AtomicReference<>();
    private final AtomicReference<WebSocketClientConnection> connection = new AtomicReference<>();
    private final AtomicReference<BiConsumer<String, String>> errorSink = new AtomicReference<>();
    private final AtomicReference<BiConsumer<String, Map<String, Object>>> doneSink = new AtomicReference<>();
    private final AtomicReference<Consumer<FermionMsg.Error>> errorMessageSink = new AtomicReference<>();
    private final AtomicReference<Consumer<FermionMsg.Done>> doneMessageSink = new AtomicReference<>();
    private final AtomicInteger connectorsCreated = new AtomicInteger();
    private final AtomicReference<Optional<String>> resolvedUrl = new AtomicReference<>();
    private final Object matrixLock = new Object();
    /** The version {@link #matrix()} settled on, {@code null} for none; meaningful once {@code matrixRead}. Guarded by {@code matrixLock}. */
    private String matrixVersion;
    private boolean matrixRead;
    /** Set once the application stops: no connection, reconnection nor replay of the queue after it. */
    private volatile boolean closing;

    /** Active client: enabled and fermion URL known (configured, or resolved by {@code GluonifyServices}). */
    public boolean isActive() {
        return config.enabled() && url().isPresent();
    }

    /**
     * Whether the fermion address is encrypted, so that the connector must trust the platform's internal root: {@code wss://}, or the {@code https://} address the
     * platform names the service by (the connector speaks {@code wss} to it).
     *
     * @param url The fermion address
     * @return True for wss and https
     */
    static boolean secureUrl(final String url) {
        return url.startsWith("wss://") || url.startsWith("https://");
    }

    /**
     * The fermion URL: {@code gluonify.fermion.client.url} if set, otherwise (if {@code discover}) the resolution by
     * {@link GluonifyServices#optional(String)}, done once. A resolution failure, or a plaintext URL toward another host than the internal network
     * ({@link FermionTransport}), is logged and leaves the client inactive.
     */
    Optional<String> url() {
        Optional<String> u = resolvedUrl.get();
        if (u == null) {
            synchronized (urlLock) {
                u = resolvedUrl.get();
                if (u == null) {
                    u = config.url().map(String::strip).filter(s -> !s.isEmpty());
                    if (u.isEmpty() && config.discover()) {
                        try {
                            u = GluonifyServices.optional("fermion").map(Endpoint::url).map(Object::toString);
                            u.ifPresent(found -> Log.infov("fermion-client=discovered url={0}", found));
                        }
                        catch (final RuntimeException e) {
                            Log.warnv("fermion-client=discovery error={0}", e.getMessage());
                            u = Optional.empty();
                        }
                    }
                    if (u.isPresent() && !FermionTransport.acceptable(u.get())) {
                        Log.warnv("fermion-client=insecure-url url={0}: plaintext only toward the internal network, use https", u.get());
                        u = Optional.empty();
                    }
                    resolvedUrl.set(u);
                }
            }
        }
        return u;
    }

    public boolean isConnected() {
        final WebSocketClientConnection current = connection.get();
        return current != null && current.isOpen();
    }

    /** Number of {@code Start} messages waiting for reconnection. */
    public int pendingCount() {
        synchronized (lock) {
            return pending.size();
        }
    }

    /**
     * Number of task results waiting for the reconnection (tasks that ended while the node was disconnected).
     *
     * @return the count
     */
    public int queuedResultCount() {

        synchronized (lock) {
            return results.size();
        }
    }

    /**
     * Number of task results dropped since start-up because the result queue was full ({@code result-queue-size},
     * {@code result-queue-bytes}): fermion sends those tasks again once its result deadline passes.
     *
     * @return the count
     */
    public long droppedResultCount() {

        synchronized (lock) {
            return results.dropped();
        }
    }

    /** Number of connectors created since startup (one per connection attempt). */
    int connectorsCreated() {
        return connectorsCreated.get();
    }

    /** Callback invoked when fermion refuses or abandons a submitted workflow (correlationId, message). Only one: the last replaces the previous. */
    public void onWorkflowError(final BiConsumer<String, String> sink) {
        errorSink.set(sink);
    }

    /**
     * Callback invoked with fermion's whole {@code Error} frame when it refuses or abandons a submitted workflow: unlike
     * {@link #onWorkflowError(BiConsumer)} it hands {@link FermionMsg.Error#executionId()}, the run of the execution the report belongs to
     * ({@code null} from a fermion that does not send it). Only one: the last replaces the previous; independent of
     * {@link #onWorkflowError(BiConsumer)}, both are called when both are set.
     *
     * @param sink the callback, or {@code null} to remove it
     */
    public void onWorkflowErrorMessage(final Consumer<FermionMsg.Error> sink) {

        errorMessageSink.set(sink);
    }

    void fireWorkflowError(final FermionMsg.Error error) {

        final BiConsumer<String, String> sink = errorSink.get();
        final Consumer<FermionMsg.Error> messageSink = errorMessageSink.get();
        Log.warnv("fermion-client=workflow-error correlationId={0} message={1} handled={2} executionId={3}", error.correlationId(), error.message(),
                sink != null || messageSink != null, error.executionId());
        if (sink != null) {
            deliver(ERROR_SINK, error.correlationId(), () -> sink.accept(error.correlationId(), error.message()));
        }
        if (messageSink != null) {
            deliver(ERROR_SINK, error.correlationId(), () -> messageSink.accept(error));
        }
    }

    /**
     * Callback invoked when a workflow this node submitted ends successfully (correlationId, final variables), from fermion's {@code Done} frame.
     * Only one: the last replaces the previous. A fermion before extension E1 sends no such frame.
     *
     * @param sink the callback, or {@code null} to remove it
     */
    public void onWorkflowDone(final BiConsumer<String, Map<String, Object>> sink) {
        doneSink.set(sink);
    }

    /**
     * Callback invoked with fermion's whole {@code Done} frame when a workflow this node submitted ends successfully: unlike
     * {@link #onWorkflowDone(BiConsumer)} it hands {@link FermionMsg.Done#executionId()}, the run of the execution the report belongs to, so that
     * a repeated report can be told from the end of a resumed run ({@code null} from a fermion that does not send it). Only one: the last
     * replaces the previous; independent of {@link #onWorkflowDone(BiConsumer)}, both are called when both are set.
     *
     * @param sink the callback, or {@code null} to remove it
     */
    public void onWorkflowDoneMessage(final Consumer<FermionMsg.Done> sink) {

        doneMessageSink.set(sink);
    }

    void fireWorkflowDone(final FermionMsg.Done done) {

        final BiConsumer<String, Map<String, Object>> sink = doneSink.get();
        final Consumer<FermionMsg.Done> messageSink = doneMessageSink.get();
        Log.infov("fermion-client=workflow-done correlationId={0} workflow={1} handled={2} executionId={3}", done.correlationId(), done.workflow(),
                sink != null || messageSink != null, done.executionId());
        if (sink != null) {
            deliver(DONE_SINK, done.correlationId(), () -> sink.accept(done.correlationId(), done.payload()));
        }
        if (messageSink != null) {
            deliver(DONE_SINK, done.correlationId(), () -> messageSink.accept(done));
        }
    }

    /**
     * Calls an application callback; whatever it throws (a checked exception thrown sneakily included, as {@code fireWorkflowError} caught before
     * the message callbacks) is logged, never propagated to the connection.
     */
    private static void deliver(final String sinkName, final String correlationId, final Runnable call) {

        try {
            call.run();
        }
        catch (final Exception e) {
            Log.errorv(e, "fermion-client={0} correlationId={1} error={2}", sinkName, correlationId, e.getMessage());
        }
    }

    void onStart(@Observes final StartupEvent event) {
        if (!isActive()) {
            Log.info("fermion-client=disabled (no URL or enabled=false)");
            return;
        }
        matrix();
        connect();
    }

    /**
     * The gluonify-matrix version announced in {@code Hello}: {@code gluonify.fermion.client.matrix} when it is a release version, in its
     * canonical form, otherwise none ({@code MatrixVersion}). Read once; the first read (at start-up) writes the line that says why.
     *
     * @return the version announced, empty when none
     */
    Optional<String> matrix() {

        synchronized (matrixLock) {
            if (!matrixRead) {
                final String configured = config.matrix().orElse(null);
                matrixVersion = MatrixVersion.canonical(configured).orElse(null);
                MatrixVersion.of(configured).log(configured);
                matrixRead = true;
            }
            return Optional.ofNullable(matrixVersion);
        }
    }

    /**
     * Closes the connection while the application stops and Vert.x still runs: left open, the channel would be closed by Vert.x after its event
     * loops and the worker executor are gone ({@code RejectedExecutionException: Executor is being shut down}). From then on the client neither
     * connects nor reconnects, and the {@code Start} messages still queued are not replayed (a warning counts them). The wait for an attempt in
     * progress and for the close are bounded.
     *
     * @param event the shutdown event
     */
    void onStop(@Observes final ShutdownEvent event) {

        closing = true;
        synchronized (lock) {
            if (!pending.isEmpty()) {
                Log.warnv("fermion-client=shutdown node={0} pending={1} not submitted", identity.id(), pending.size());
            }
            if (!results.isEmpty()) {
                Log.warnv("fermion-client=shutdown node={0} results={1} not delivered", identity.id(), results.size());
            }
            final WebSocketClientConnection current = connection.getAndSet(null);
            if (current == null) {
                return;
            }
            Log.infov("fermion-client=closing node={0}", identity.id());
            try {
                current.close().await().atMost(PING_TIMEOUT);
            }
            catch (final RuntimeException e) {
                Log.debugv("fermion-client=close node={0} error={1}", identity.id(), e.getMessage());
            }
        }
    }

    @Scheduled(every = "${gluonify.fermion.client.reconnect-interval:10s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void reconnect() {
        if (closing || !isActive()) {
            return;
        }
        final WebSocketClientConnection current = connection.get();
        // isOpen() can stay true on a half-dead TCP connection: probe with a BOUNDED ping and reconnect if it fails.
        if (current != null && current.isOpen()) {
            try {
                current.sendPing(Buffer.buffer("fermion")).await().atMost(PING_TIMEOUT);
                flush(current);
                return;
            }
            catch (final Exception e) {
                Log.warnv("fermion-client=ping node={0} error={1} stale connection, reconnecting", identity.id(), e.getMessage());
                try {
                    current.close().await().atMost(PING_TIMEOUT);
                }
                catch (final Exception _) {
                    // already dead
                }
                connection.set(null);
            }
        }
        connect();
    }

    /**
     * Called when the channel closes: forgets the connection (compared by identifier, so as not to overwrite a more recent connection). Nothing
     * once the application stops: {@link #onStop} has already forgotten the connection it closes.
     */
    void connectionLost(final WebSocketClientConnection closed) {
        if (closing) {
            return;
        }
        final WebSocketClientConnection current = connection.get();
        if (current != null && closed != null && current.id().equals(closed.id())) {
            connection.compareAndSet(current, null);
            Log.infov("fermion-client=connection-lost node={0}", identity.id());
        }
    }

    /**
     * Attempts a connection (a new connector); on success: {@code Auth}, {@code Hello}, the task results queued during the outage, the queued
     * {@code Start}s, then one heartbeat per task still running. Nothing once the application stops.
     */
    void connect() {
        synchronized (lock) {
            if (closing || isConnected()) {
                return;
            }
            if (!tokens.isResolvable()) {
                Log.errorv("fermion-client=token node={0} error=no FermionTokenProvider bean", identity.id());
                return;
            }
            final String token = tokens.get().token();
            if (token == null || token.isBlank()) {
                // The platform deposits the token file shortly after the start: not an error, the next attempt reads it again.
                Log.warnv("fermion-client=token-pending node={0}: no token yet, retried", identity.id());
                return;
            }
            final String url = url().orElseThrow();
            final WebSocketConnector<FermionClientEndpoint> connector = connectorFactory.get();
            connectorsCreated.incrementAndGet();
            try {
                connector.baseUri(url).pathParam("nodeId", identity.id());
                if (secureUrl(url)) {
                    internalTls.name().ifPresent(connector::tlsConfigurationName);
                }
                final WebSocketClientConnection opened = connector.connect().await().atMost(CONNECT_TIMEOUT);
                opened.sendTextAndAwait(mapper.writeValueAsString(new FermionMsg.Auth(token)));
                opened.sendTextAndAwait(mapper.writeValueAsString(hello()));
                connection.set(opened);
                Log.infov("fermion-client=connected node={0} url={1}", identity.id(), url);
                replayResults(opened);
                replay(opened);
                beatRunning(opened);
            }
            catch (final Exception e) {
                Log.errorv("fermion-client=connect node={0} url={1} error={2}", identity.id(), url, e.getMessage());
            }
            finally {
                connectorFactory.destroy(connector);
            }
        }
    }

    private void replay(final WebSocketClientConnection target) {
        FermionMsg.Start next;
        while ((next = pending.peekFirst()) != null) {
            target.sendTextAndAwait(mapper.writeValueAsString(next));
            pending.pollFirst();
        }
    }

    /** Sends the task results queued during the outage, oldest first; each leaves the queue once sent. Under {@code lock}. */
    private void replayResults(final WebSocketClientConnection target) {

        final int queued = results.size();
        ResultQueue.Queued next;
        while ((next = results.peek()) != null) {
            sendBounded(target, next.frame());
            results.poll();
        }
        if (queued > 0) {
            Log.infov("fermion-client=results-replayed node={0} count={1}", identity.id(), queued);
        }
    }

    /** Sends a result frame, bounded: a send that does not complete in time fails like a closed connection (the result stays queued). */
    private static void sendBounded(final WebSocketClientConnection target, final String frame) {

        target.sendText(frame).await().atMost(RESULT_SEND_TIMEOUT);
    }

    /** One heartbeat per task still running, so that fermion keeps them where they run instead of sending them again. */
    private void beatRunning(final WebSocketClientConnection target) {

        final Supplier<List<String>> beats = runningBeats.get();
        if (beats == null) {
            return;
        }
        for (final String beat : beats.get()) {
            target.sendTextAndAwait(beat);
        }
    }

    /**
     * Sends what a failed replay left queued (results, then {@code Start}s) on a connection that answered its ping; a failure leaves the rest
     * queued for the next attempt.
     */
    private void flush(final WebSocketClientConnection target) {

        synchronized (lock) {
            if (results.isEmpty() && pending.isEmpty()) {
                return;
            }
            try {
                replayResults(target);
                replay(target);
            }
            catch (final RuntimeException e) {
                Log.warnv("fermion-client=flush node={0} error={1}, kept for the next attempt", identity.id(), e.getMessage());
            }
        }
    }

    /**
     * Tells the client where the heartbeat frames of the running tasks come from (the endpoint, on its first command): one of each is sent
     * right after every {@code Hello}.
     *
     * @param beats the frames, one per running task
     */
    void watchRunning(final Supplier<List<String>> beats) {

        runningBeats.set(beats);
    }

    /**
     * Sends a frame of a running task (a heartbeat or an event) on the connection held now; such a frame is never queued: after a reconnection
     * each running task beats again right after the {@code Hello}.
     *
     * @param frame the serialized {@code Progress}
     * @return true when it was sent, false when the node is disconnected or the send failed
     */
    boolean sendProgress(final String frame) {

        final WebSocketClientConnection current = connection.get();
        if (frame == null || current == null || !current.isOpen()) {
            return false;
        }
        try {
            current.sendTextAndAwait(frame);
            return true;
        }
        catch (final RuntimeException e) {
            Log.debugv("fermion-client=progress node={0} error={1}", identity.id(), e.getMessage());
            return false;
        }
    }

    /**
     * Sends the {@code Result} of a task on the connection held now, after any result still queued; while disconnected (or when the send
     * fails) it is queued, bounded ({@code result-queue-size}, {@code result-queue-bytes}), and replayed right after the next {@code Hello}.
     * Once the application stops it is dropped with a WARN.
     *
     * @param result the result
     * @param frame  its serialized form
     */
    void sendResult(final FermionMsg.Result result, final String frame) {

        synchronized (lock) {
            final WebSocketClientConnection current = connection.get();
            if (!closing && current != null && current.isOpen()) {
                try {
                    replayResults(current);
                    sendBounded(current, frame);
                    return;
                }
                catch (final RuntimeException e) {
                    Log.warnv("fermion-client=result correlationId={0} taskId={1} error={2}, queued", result.correlationId(), result.taskId(), e.getMessage());
                }
            }
            if (closing) {
                Log.warnv("fermion-client=shutdown correlationId={0} taskId={1} result not delivered", result.correlationId(), result.taskId());
                return;
            }
            results.add(ResultQueue.Queued.of(result, frame), config.resultQueueSize(), config.resultQueueBytes().asLongValue());
            Log.infov("fermion-client=result-queued correlationId={0} taskId={1} queued={2}", result.correlationId(), result.taskId(), results.size());
        }
    }

    /**
     * Whether the result of this task entry waits for the reconnection: a command fermion sends again for it must not run it again, the
     * replay answers it.
     *
     * @param taskId the entry
     * @return true when its result is queued
     */
    boolean resultQueued(final String taskId) {

        synchronized (lock) {
            return results.holds(taskId);
        }
    }

    /**
     * Drops the queued results of the task a {@code Cancel} names: fermion no longer waits for them.
     *
     * @param cancel the cancel
     * @return how many were dropped
     */
    int cancelQueued(final FermionMsg.Cancel cancel) {

        synchronized (lock) {
            return results.cancel(cancel);
        }
    }

    /** Submits a workflow; the global transaction defaults to the first {@code correlationId} (on the fermion side). */
    public void startWorkflow(final String workflow, final String correlationId, final Map<String, Object> payload) {
        startWorkflow(workflow, correlationId, null, payload);
    }

    /**
     * Submits a workflow attached to an existing business transaction. During a disconnection, the {@code Start} is kept in the bounded queue and replayed on
     * reconnection.
     *
     * @throws FermionClientException if the client is inactive
     * @throws FermionQueueFullException if the disconnection lasts and the queue is full
     */
    public void startWorkflow(final String workflow, final String correlationId, final String globalTransactionId, final Map<String, Object> payload) {
        startWorkflow(workflow, correlationId, globalTransactionId, payload, null);
    }

    /**
     * Like {@link #startWorkflow(String, String, String, Map)}, setting the organization of the execution: fermion passes it to each task in
     * place of any {@code organization} value in the payload. Reserved for platform nodes that know the caller's organization.
     */
    public void startWorkflow(final String workflow, final String correlationId, final String globalTransactionId, final Map<String, Object> payload,
                              final String organization) {
        if (!isActive()) {
            throw new FermionClientException("fermion client is not active (no URL or enabled=false)");
        }
        final FermionMsg.Start start = new FermionMsg.Start(workflow, correlationId, globalTransactionId, payload, organization);
        synchronized (lock) {
            if (pending.isEmpty() && isConnected()) {
                try {
                    connection.get().sendTextAndAwait(mapper.writeValueAsString(start));
                    return;
                }
                catch (final Exception e) {
                    Log.warnv("fermion-client=send correlationId={0} error={1}, queued", correlationId, e.getMessage());
                }
            }
            if (pending.size() >= config.queueSize()) {
                throw new FermionQueueFullException(config.queueSize());
            }
            pending.addLast(start);
            Log.infov("fermion-client=queued correlationId={0} pending={1}", correlationId, pending.size());
        }
    }

    /** Re-announces skills and workflows used (call when this set changes). No effect while disconnected: the next {@code Hello} carries them. */
    public void announceUsage() {
        synchronized (lock) {
            if (!isConnected()) {
                Log.infov("fermion-client=announce-usage node={0} not connected, deferred to next hello", identity.id());
                return;
            }
            try {
                connection.get().sendTextAndAwait(mapper.writeValueAsString(hello()));
            }
            catch (final Exception e) {
                Log.errorv("fermion-client=announce-usage node={0} error={1}", identity.id(), e.getMessage());
            }
        }
    }

    /** {@code s} without its trailing slashes (a loop, not a regular expression anchored at the end). */
    private static String stripTrailingSlashes(final String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }

    FermionMsg.Hello hello() {
        final List<WorkflowDescriptor> used = new ArrayList<>();
        for (final WorkflowUsage usage : usages) {
            used.addAll(usage.getUsedWorkflows());
        }
        final String self = config.selfUrl().filter(s -> !s.isBlank()).map(s -> stripTrailingSlashes(s) + "/q/openapi").orElse(null);
        return new FermionMsg.Hello(identity.appId(), identity.nodeId(), registry.skills(), used, self, capacity(), matrix().orElse(null));
    }

    /** The capacity of {@code gluonify.fermion.client.capacity.*}; an invalid window or slot fails the connection with a clear message. */
    NodeCapacity capacity() {
        final FermionClientConfig.Capacity capacity = config.capacity();
        return NodeCapacity.of(capacity.slots(), capacity.closed().orElse(List.of()), capacity.zone());
    }
}
