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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.ConfigProvider;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Permanent connection to gluonify-fermion and workflow submission API. A node can submit, run tasks (beans
 * {@link SkillHandler}), or both. Automatic reconnection; the {@code Start} messages emitted during a disconnection wait in a bounded queue.
 * The connection is closed when the application stops ({@link ShutdownEvent}), and never reopened after.
 * <p>
 * Everything a running task sends goes through the connection held NOW ({@link #sendProgress}, {@link #sendResult}), not the one its
 * command came on: a task that spans a reconnection keeps beating on the new connection, and its result, when it ends while the node is
 * disconnected, waits in a bounded queue replayed right after the next {@code Hello}, followed by one heartbeat per task still running
 * ({@link ResultOutbox}). Every send made under a lock or on the heartbeat thread is bounded ({@code send-timeout}).
 *
 * @author David CABILLIC
 */
@ApplicationScoped
public class FermionClient {

    private static final Duration PING_TIMEOUT = Duration.ofSeconds(5);
    /** What the stop waits for the application's callback. */
    private static final Duration STOP_REPORTS = Duration.ofSeconds(5);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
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
    private final Deque<WrittenStart> pending = new ArrayDeque<>();
    /** Task results: sent on the connection held now, waiting for the next one, and the successes remembered (its own lock). */
    private final ResultOutbox outbox;
    /** The {@code Start}s sent before fermion said anything on their connection (its own lock). */
    private final SentStarts starts = new SentStarts();
    /** The connection the send of a {@code Start} failed on: the next ones wait until it takes a ping. Guarded by {@code lock}. */
    private String doubted;
    /** The heartbeat frames of the tasks running now, one per task (set by the endpoint), sent right after each {@code Hello}. */
    private final AtomicReference<Supplier<List<String>>> runningBeats = new AtomicReference<>();
    private final AtomicReference<WebSocketClientConnection> connection = new AtomicReference<>();
    private final AtomicReference<BiConsumer<String, String>> errorSink = new AtomicReference<>();
    private final AtomicReference<BiConsumer<String, Map<String, Object>>> doneSink = new AtomicReference<>();
    private final AtomicReference<Consumer<FermionMsg.Error>> errorMessageSink = new AtomicReference<>();
    private final AtomicReference<Consumer<FermionMsg.Done>> doneMessageSink = new AtomicReference<>();
    private final StartReports startReports = new StartReports();
    /** The starts to tell the application of when the connection ends (its own lock). */
    private final UnansweredStarts unanswered;
    /** How long fermion's last frame, which says how it ends the connection, may be read after the close. */
    Duration lastWord = Duration.ofSeconds(1);
    private final AtomicInteger connectorsCreated = new AtomicInteger();
    private final AtomicReference<Optional<String>> resolvedUrl = new AtomicReference<>();
    private final Object matrixLock = new Object();
    /** The version {@link #matrix()} settled on, {@code null} for none; meaningful once {@code matrixRead}. Guarded by {@code matrixLock}. */
    private String matrixVersion;
    private boolean matrixRead;
    /** Set once the application stops: no connection, reconnection nor replay of the queue after it. */
    private volatile boolean closing;

    /** The bean. */
    public FermionClient() {

        this(System::nanoTime);
    }

    /**
     * With another clock, for the tests.
     *
     * @param clock nanoseconds, from any origin
     */
    FermionClient(final LongSupplier clock) {

        outbox = new ResultOutbox(() -> config, () -> mapper, clock);
        unanswered = new UnansweredStarts(clock);
    }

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

    /**
     * Number of {@code Start} messages waiting for reconnection. Not counted: those sent on a connection fermion has said nothing on since, which wait
     * again if it turns out to have refused that connection, nor those whose send failed or timed out, which are not sent again otherwise. So 0 does not say
     * that every {@code Start} has reached fermion.
     *
     * @return the count
     */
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

        return outbox.waiting();
    }

    /**
     * Number of task results dropped since start-up because the result queue was full ({@code result-queue-size},
     * {@code result-queue-bytes}), or because their send failed on too many connections and they cannot answer a resend: fermion sends those tasks again once its result deadline passes.
     *
     * @return the count
     */
    public long droppedResultCount() {

        return outbox.dropped();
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
     * ({@code null} from a fermion that does not send it), and, for the end of a connection (no {@code correlationId}),
     * {@link FermionMsg.Error#code()}. Only one: the last replaces the previous; independent of
     * {@link #onWorkflowError(BiConsumer)}, both are called when both are set.
     *
     * @param sink the callback, or {@code null} to remove it
     */
    public void onWorkflowErrorMessage(final Consumer<FermionMsg.Error> sink) {

        errorMessageSink.set(sink);
    }

    /**
     * Notes a frame of fermion: an error without an instance ends the connection, any other frame shows that it is accepted. A connection that
     * ends is closed here too, as fermion's contract asks: an error without a {@code code} may also answer a {@code Start} sent with a {@code null}
     * instance (a blank one comes back blank), and fermion then does not close. That costs one reconnection. A frame of a former connection says nothing of the one
     * held now.
     *
     * @param from the connection it came on
     * @param msg  the frame
     */
    void heard(final WebSocketClientConnection from, final FermionMsg msg) {

        if (msg instanceof FermionMsg.Error(final String correlationId, _, _, final String code) && correlationId == null) {
            ended(from, Ending.of(code));
        }
        else {
            outbox.accepted(from.id());
            starts.heard(from.id());
            unanswered.heard(from.id(), instanceOf(msg));
        }
    }

    /** The execution a frame of fermion is about, {@code null} for none. */
    private static String instanceOf(final FermionMsg msg) {

        return switch (msg) {
            case final FermionMsg.Command command -> command.correlationId();
            case final FermionMsg.Cancel cancel -> cancel.correlationId();
            case final FermionMsg.Done done -> done.correlationId();
            case final FermionMsg.Error error -> error.correlationId();
            default -> null;
        };
    }

    private void ended(final WebSocketClientConnection from, final Ending ending) {

        unanswered.closed(from.id());
        if (outbox.ended(from.id(), ending)) {
            Log.warnv("fermion-client=connection-ended node={0} ending={1}: closed, tried again at the reconnect interval", identity.id(), ending);
            closeQuietly(from); // before taking the lock, as in end
        }
        synchronized (lock) { // a start being sent on it is noted before the lock is free, and no connection opens before its starts are settled
            connectionLost(from);
            settle(from, ending);
        }
    }

    /** What becomes of the {@code Start}s sent on a connection that ended. Under the client's lock. */
    private void settle(final WebSocketClientConnection ended, final Ending ending) {

        final SentStarts.Sent sent = starts.take(ended.id());
        final List<WrittenStart.Id> inDoubt = unanswered.take(ended.id());
        if (ending == Ending.REFUSED) {
            // one the application was told of belongs to it: it may have submitted it again
            sent.starts().reversed().stream().filter(start -> !start.id().isTold()).forEach(pending::addFirst);
            final SentStarts.Named lost = sent.beyond();
            if (lost.count() > 0) {
                Log.warnv("fermion-client=starts-lost count={0} correlationIds={1}: their connection was refused, so fermion did not start them, and they"
                        + " were past queue-size or the 16 MiB kept: submit them again", lost.count(), lost.names());
                startReports.tell(without(sent.beyondIds(), pending.stream().map(WrittenStart::id).toList()), false);
            }
            return;
        }
        startReports.tell(inDoubt, true);
        name(sent, "ended");
    }

    /** These starts without those of an instance the others name: the application reads one answer for each. */
    private static List<WrittenStart.Id> without(final List<WrittenStart.Id> starts, final List<WrittenStart.Id> others) {

        final Set<String> named = others.stream().map(WrittenStart.Id::correlationId).collect(Collectors.toSet());
        return starts.stream().filter(start -> !named.contains(start.correlationId())).toList();
    }

    private static void name(final SentStarts.Sent sent, final String how) {

        unknown(sent.unknown(), how);
        final SentStarts.Named old = sent.outlived();
        if (old.count() > 0) {
            Log.infov("fermion-client=start-unconfirmed count={0} correlationIds={1}: their connection {2}, but it had answered a ping sent after them: fermion"
                    + " probably started them, not sent again", old.count(), old.names(), how);
        }
    }

    private static void unknown(final SentStarts.Named starts, final String how) {

        if (starts.count() > 0) {
            Log.warnv("fermion-client=start-unknown count={0} correlationIds={1}: their connection {2}, fermion may have started them; not sent again unless it says"
                    + " that it had refused that connection, look for their executions first", starts.count(), starts.names(), how);
        }
    }

    /** Closes a connection and lets go of it, even when it cannot be closed: the next one opens at the reconnect interval. */
    private void end(final WebSocketClientConnection ended) {

        closeQuietly(ended); // before taking the lock: a send stalled under it then fails at once and frees its holder
        synchronized (lock) {
            connectionLost(ended);
        }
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

    /**
     * Callback invoked with the {@code correlationId}s of the starts this client gave up without an answer, and whether fermion may have started them.
     * {@code true}: their connection ended, or the application stops, before fermion answered; look for their executions, and submit again those that have
     * none. {@code false}: fermion did not start them (it refused their connection and they were too many to be kept, or the application stops while they wait);
     * they can be submitted again, after the restart when it stops.
     * <p>
     * Once told of, a start is never sent again by this client, and at most one call names it for each {@link #startWorkflow}. So none comes while the client may
     * still deliver it: one whose send failed is told when its connection ends, and not at all when fermion says that it had refused that connection, since it
     * then goes out again. Never for a start fermion answered for before; an answer read after the call is still given to the other callbacks.
     * <p>
     * Called on a thread of its own ({@code fermion-start-unknown}), one batch at a time: it may block and may call this client; whatever it throws is logged.
     * The stop of the application waits at most 5 s for it. Only one: the last replaces the previous, and is not told of what came before it.
     *
     * @param sink the callback, or {@code null} to remove it
     */
    public void onWorkflowStartUnknown(final BiConsumer<List<String>, Boolean> sink) {

        startReports.to(sink);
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
        FrameLimit.check(ConfigProvider.getConfig().getOptionalValue(FrameLimit.PROPERTY, Integer.class));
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
        // Closed before taking the lock: a send stalled under it then fails at once and frees its holder.
        closeQuietly(connection.getAndSet(null));
        synchronized (lock) {
            closeQuietly(connection.getAndSet(null)); // opened by an attempt that held the lock meanwhile
            tellAtStop();
            if (!pending.isEmpty()) {
                Log.warnv("fermion-client=shutdown node={0} pending={1} not submitted", identity.id(), pending.size());
            }
        }
        // Not counted: the results sent before fermion said anything on the connection, probably delivered
        final int waiting = outbox.waiting();
        if (waiting > 0) {
            Log.warnv("fermion-client=shutdown node={0} results={1} not delivered", identity.id(), waiting);
        }
        startReports.close(STOP_REPORTS); // outside the lock: the callback may call this client
    }

    /** Nothing says that what was sent on the connection the stop closes has arrived; what waits will not leave. Under the client's lock. */
    private void tellAtStop() {

        final List<WrittenStart.Id> inDoubt = unanswered.stopped();
        if (!inDoubt.isEmpty()) {
            final SentStarts.Named named = SentStarts.Named.of(inDoubt.stream().map(WrittenStart.Id::correlationId).toList());
            Log.infov("fermion-client=shutdown node={0} starts={1} sent, not confirmed correlationIds={2}", identity.id(), named.count(), named.names());
        }
        startReports.tell(inDoubt, true);
        startReports.tell(without(pending.stream().map(WrittenStart::id).toList(), inDoubt), false);
    }

    private void closeQuietly(final WebSocketClientConnection current) {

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

    @Scheduled(every = "${gluonify.fermion.client.reconnect-interval:10s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void reconnect() {
        if (closing || !isActive()) {
            return;
        }
        final WebSocketClientConnection current = connection.get();
        // isOpen() can stay true on a half-dead TCP connection: probe with a BOUNDED ping and reconnect if it cannot be written. Its answer comes to answered().
        if (current != null && current.isOpen()) {
            try {
                current.sendPing(Buffer.buffer().appendLong(starts.mark())).await().atMost(PING_TIMEOUT);
                flush(current);
                return;
            }
            catch (final Exception e) {
                Log.warnv("fermion-client=ping node={0} error={1} stale connection, reconnecting", identity.id(), e.getMessage());
                connectionLost(current); // now: the callback of its close may come late, or never
                try {
                    current.close().await().atMost(PING_TIMEOUT);
                }
                catch (final Exception _) {
                    // already dead
                }
            }
        }
        connect();
    }

    /**
     * A pong: the answer to one of the pings of {@link #reconnect()}, which carries what had been sent before it. Another one says nothing.
     *
     * @param from    the connection it came on
     * @param payload what the ping carried
     */
    void answered(final WebSocketClientConnection from, final Buffer payload) {

        unanswered.alive(from.id());
        if (payload.length() == Long.BYTES) {
            starts.answered(from.id(), payload.getLong(0));
        }
    }

    /** How many ids are kept of the {@code Start}s that may be lost with the connection held now. */
    int startsInDoubt() {

        return starts.idsInDoubt();
    }

    /**
     * Called when the channel closes, or a ping fails: forgets the connection (compared by identifier, so as not to overwrite a more recent connection). Nothing
     * once the application stops: {@link #onStop} has already forgotten the connection it closes.
     */
    void connectionLost(final WebSocketClientConnection closed) {
        if (closed != null) {
            outbox.closed(closed.id());
        }
        if (closing) {
            return;
        }
        if (closed != null && unanswered.closed(closed.id())) {
            Thread.ofVirtual().name("fermion-last-word").start(() -> settleCut(closed.id()));
        }
        final WebSocketClientConnection current = connection.get();
        if (current != null && closed != null && current.id().equals(closed.id())) {
            connection.compareAndSet(current, null);
            Log.infov("fermion-client=connection-lost node={0}", identity.id());
        }
    }

    /**
     * Tells the application of the starts of a connection that closed, once fermion's last frame had the time to be read: when it says that the connection was
     * refused, they go out again instead. Nothing when that frame, the next connection or the stop came first.
     */
    private void settleCut(final String closed) {

        try {
            Thread.sleep(lastWord);
        }
        catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        synchronized (lock) {
            startReports.tell(unanswered.take(closed), true);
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
                outbox.opened(opened.id());
                startReports.tell(unanswered.opened(opened.id()), true);
                name(starts.opened(opened.id()), "was cut");
                send(opened, mapper.writeValueAsString(new FermionMsg.Auth(token)));
                send(opened, mapper.writeValueAsString(hello()));
                connection.set(opened);
                Log.infov("fermion-client=connected node={0} url={1}", identity.id(), url);
                outbox.replay(opened);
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

    /** Sends the starts waiting, oldest first; a send that fails stops there, and leaves the rest waiting. Under the client's lock. */
    private void replay(final WebSocketClientConnection target) {

        doubted = null;
        WrittenStart next;
        while ((next = pending.peekFirst()) != null) {
            submit(target, next);
            pending.pollFirst();
            if (doubted != null) {
                throw new IllegalStateException("the connection no longer takes the starts");
            }
        }
    }

    private WrittenStart write(final FermionMsg.Start start) {

        try {
            final String frame = mapper.writeValueAsString(start);
            return new WrittenStart(start.correlationId(), start.workflow(), frame, frame.getBytes(StandardCharsets.UTF_8).length);
        }
        catch (final JacksonException e) {
            final FermionClientException refused = new FermionClientException("the start of workflow " + start.workflow() + " cannot be written as JSON");
            refused.initCause(e);
            throw refused;
        }
    }

    /**
     * Sends a {@code Start}, and keeps it until fermion says something on the connection. A send that fails or times out does not say whether fermion received
     * it, and a second one runs the workflow twice once the first is over: it counts as sent, a WARN names it, and only a refusal of the connection sends it
     * again. Under the client's lock.
     *
     * @throws RuntimeException when the connection had closed before: it never left
     */
    private void submit(final WebSocketClientConnection target, final WrittenStart start) {

        final boolean open = target.isOpen();
        final UnansweredStarts.Entry entry = unanswered.sending(start.id());
        try {
            send(target, start.frame());
        }
        catch (final RuntimeException e) {
            if (!open) {
                unanswered.neverLeft(entry);
                throw e;
            }
            doubted = target.id();
            starts.doubted(start, config.queueSize());
            unknown(new SentStarts.Named(1, start.correlationId()), "failed its send (" + e + ")");
            return;
        }
        unanswered.sent(entry);
        starts.sent(start, config.queueSize());
    }

    /** A send bounded by {@code send-timeout}: a stalled connection fails it instead of holding the lock. */
    private void send(final WebSocketClientConnection target, final String frame) {

        ResultOutbox.sendBounded(target, frame, config.sendTimeout());
    }

    /** The bound of a heartbeat or an event: the shared heartbeat thread waits at most 5 s for one. */
    private Duration progressTimeout() {

        final Duration limit = config.sendTimeout();
        return limit.compareTo(PING_TIMEOUT) < 0 ? limit : PING_TIMEOUT;
    }

    /** One heartbeat per task still running, so that fermion keeps them where they run instead of sending them again. */
    private void beatRunning(final WebSocketClientConnection target) {

        final Supplier<List<String>> beats = runningBeats.get();
        if (beats == null) {
            return;
        }
        for (final String beat : beats.get()) {
            send(target, beat);
        }
    }

    /**
     * Sends what a failed replay left queued (results, then {@code Start}s) on a connection that took its ping, answered or not; a failure leaves the
     * rest queued for the next attempt. When a result fails on a connection fermion had accepted, the connection is closed although it took the ping: a
     * failed result counts once for each connection ({@link ResultOutbox#FAILED_CONNECTIONS}), and would hold the others back on this one.
     */
    private void flush(final WebSocketClientConnection target) {

        try {
            outbox.replay(target);
        }
        catch (final RuntimeException e) {
            final boolean accepted = outbox.isAccepted(target.id());
            Log.warnv("fermion-client=flush node={0} error={1}, results kept for the next attempt, connection closed={2}", identity.id(), e.getMessage(), accepted);
            if (accepted) {
                end(target);
            }
            return;
        }
        try {
            synchronized (lock) {
                replay(target);
            }
        }
        catch (final RuntimeException e) {
            Log.warnv("fermion-client=flush node={0} error={1}, kept for the next attempt", identity.id(), e.getMessage());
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
            ResultOutbox.sendBounded(current, frame, progressTimeout());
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
     * Once the application stops it is still sent while the connection is open, and dropped with a WARN otherwise.
     *
     * @param result the result
     * @param frame  its serialized form
     */
    void sendResult(final FermionMsg.Result result, final String frame) {

        outbox.send(connection.get(), closing, result, frame);
    }

    /**
     * Answers a {@code Cancel} for a task that does not run here, as {@link #sendResult} does: it waits like a result, within a bound of its own.
     *
     * @param result the answer
     * @param frame  its serialized form
     */
    void acknowledge(final FermionMsg.Result result, final String frame) {

        outbox.send(connection.get(), closing, ResultQueue.Queued.acknowledgement(result, frame));
    }

    /**
     * The successful result of a task entry this node already produced (waiting for a connection, or sent and remembered): a command fermion
     * sends again for that entry is answered with it instead of running the task again. Lock-free.
     *
     * @param taskId the entry
     * @return the result frame, {@code null} when none is known
     */
    String successOf(final String taskId) {

        return outbox.successOf(taskId);
    }

    /**
     * Answers a command sent again for an entry whose success is known here (see {@link #successOf(String)}).
     *
     * @param taskId the entry
     */
    void answerWithSuccess(final String taskId) {

        outbox.answer(connection.get(), taskId);
    }

    /**
     * An entry whose last result here was a failure runs again: that failure is not sent once more.
     *
     * @param taskId the entry
     */
    void runsAgain(final String taskId) {

        outbox.runsAgain(taskId);
    }

    /**
     * Drops the results of the task a {@code Cancel} names, waiting or remembered: fermion no longer waits for them.
     *
     * @param cancel the cancel
     * @return how many waiting results were dropped
     */
    int cancelQueued(final FermionMsg.Cancel cancel) {

        return outbox.cancel(cancel);
    }

    /** Submits a workflow; the global transaction defaults to the first {@code correlationId} (on the fermion side). */
    public void startWorkflow(final String workflow, final String correlationId, final Map<String, Object> payload) {
        startWorkflow(workflow, correlationId, null, payload);
    }

    /**
     * Submits a workflow attached to an existing business transaction. During a disconnection, the {@code Start} is kept in the bounded queue and replayed on
     * reconnection. A return does not say that fermion received it: one whose send failed or timed out, or whose connection ended just after, is named by a
     * WARN ({@code start-unknown}) and not sent again, since a second one could run the workflow twice. Once the application stops nothing leaves: the
     * callback of {@link #onWorkflowStartUnknown} says so, or a WARN ({@code start-not-sent}), and this method returns.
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
        final WrittenStart start = write(new FermionMsg.Start(workflow, correlationId, globalTransactionId, payload, organization));
        synchronized (lock) {
            if (closing) {
                notSent(start);
                return;
            }
            final WebSocketClientConnection current = connection.get();
            if (pending.isEmpty() && current != null && current.isOpen() && !current.id().equals(doubted)) {
                try {
                    submit(current, start);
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

    /** A start submitted once the application stops: nothing leaves any more. */
    private void notSent(final WrittenStart start) {

        if (!startReports.tellStopped(start.id())) {
            Log.warnv("fermion-client=start-not-sent correlationId={0}: submitted after the stop of the client, submit it again after the restart", start.correlationId());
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
                send(connection.get(), mapper.writeValueAsString(hello()));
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
