package io.gluonify.plasma.fermion.client;

import io.quarkus.runtime.configuration.MemorySize;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Client configuration: {@code gluonify.fermion.client.*}. */
@ConfigMapping(prefix = "gluonify.fermion.client")
public interface FermionClientConfig {

    /** The client is inactive if {@code false} or if the URL is empty. */
    @WithDefault("true")
    boolean enabled();

    /**
     * Base URL of fermion (http(s):// or ws(s)://), without the {@code /ws/fermion} path. Provided by the platform. Empty: the address comes from
     * the {@code GluonifyServices} resolution if {@link #discover()} (developer workstation: public address of the {@code gluonify login} zone).
     */
    @WithDefault("${GLUONIFY_SERVICE_FERMION_URL:}")
    Optional<String> url();

    /**
     * Without {@link #url()}, look for fermion through {@code GluonifyServices} (override, platform, developer workstation). {@code false}: inactive
     * without an explicit URL.
     */
    @WithDefault("true")
    boolean discover();

    /** Application identifier (default: {@code quarkus.application.name}). */
    Optional<String> appId();

    /** Node identifier (default: {@code GLUONIFY_REPLICA}, otherwise {@code 0}). */
    @WithDefault("${GLUONIFY_REPLICA:0}")
    String nodeId();

    /** Base URL of the application, announced with {@code /q/openapi} (default: {@code GLUONIFY_SELF_URL}). */
    @WithDefault("${GLUONIFY_SELF_URL:}")
    Optional<String> selfUrl();

    /**
     * Version of the gluonify-matrix bundle (default BPMN2/DMN models) this component was built against, announced in {@code Hello}: fermion
     * then loads that verified bundle when it is above its own. Defaults to {@code gluonify.matrix.version}, the gluonify-plasma parent property
     * a component filters into its {@code application.properties}; empty: no announcement. Only a release version ({@code x.y.z}, one to four
     * digits each) is announced, in its canonical form; an unfiltered placeholder or another value is announced as nothing, with one start-up
     * line that says why ({@code MatrixVersion}).
     *
     * @return the configured version, empty when none is configured
     */
    @WithDefault("${gluonify.matrix.version:}")
    Optional<String> matrix();

    /** Maximum number of {@code Start} messages kept during a disconnection. */
    @WithDefault("100")
    int queueSize();

    /**
     * Maximum number of task {@code Result}s kept while disconnected, replayed after the next {@code Hello}; past it the oldest is dropped
     * (WARN, {@link FermionClient#droppedResultCount()}). {@code 0}: none kept.
     *
     * @return the bound
     */
    @WithDefault("100")
    int resultQueueSize();

    /**
     * Maximum total size of the task {@code Result}s kept while disconnected (UTF-8 size of the frames); past it the oldest is dropped, and a
     * single result larger than it is dropped at once.
     *
     * @return the bound
     */
    @WithDefault("16M")
    MemorySize resultQueueBytes();

    /**
     * Bound on one send made while the client holds a lock or on the shared heartbeat thread ({@code Auth}, {@code Hello}, a {@code Start}, a
     * {@code Result}, a replay; heartbeats and events take the smaller of this and 5 s): a connection whose peer stops reading fails the send
     * instead of holding the reconnection, the other tasks and the application's stop back.
     *
     * @return the bound
     */
    @WithDefault("30s")
    Duration sendTimeout();

    /** Period of the ping and reconnection task. */
    @WithDefault("10s")
    String reconnectInterval();

    /**
     * Period of the heartbeat ({@code progress}) sent while a task is running: fermion does not resend a task whose node has given
     * a sign of life recently. {@code 0s} disables it (fermion then relies on {@link SkillHandler#expectedDuration()} or on its own timeout).
     * The first heartbeat is sent one period after the task starts: a short task sends none.
     */
    @WithDefault("60s")
    Duration heartbeatInterval();

    /**
     * What the node can take at once and when it takes nothing, announced in {@code Hello} (fermion's capacity-aware placement).
     *
     * @return the capacity group
     */
    Capacity capacity();

    /**
     * Capacity of the node: {@code gluonify.fermion.client.capacity.*}.
     *
     * @author David CABILLIC
     */
    interface Capacity {

        /**
         * Concurrent tasks per resource name ({@code capacity.slots.heavy=1}); a skill holds them through {@link SkillHandler#requires()}.
         *
         * @return the slots, empty for none
         */
        Map<String, Integer> slots();

        /**
         * Windows during which the node takes no new task, {@code [DAYS ]HH:mm-HH:mm} ({@code 23:30-07:00}, {@code MON 00:00-06:00}).
         *
         * @return the windows
         */
        Optional<List<String>> closed();

        /**
         * Time zone of the windows.
         *
         * @return an IANA zone
         */
        @WithDefault("Europe/Paris")
        String zone();
    }
}
