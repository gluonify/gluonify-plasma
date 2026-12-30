package io.gluonify.plasma.ws;

import io.gluonify.plasma.AppSpec;
import io.gluonify.plasma.AppTokensResponse;
import io.gluonify.plasma.Instance;
import io.gluonify.plasma.ServiceToken;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.util.List;
import java.util.Map;

/**
 * Protocol between a node (agent) and a control-plane, over WebSocket (text, JSON, field "t" = type).
 * The node opens the (outgoing) connection then authenticates in its first message — never in the URL:
 * <ul>
 *   <li>node -> CP: {@link Hello} (known identity) or {@link Enroll} (first start, single-use token), then {@link Ready} (an instance becomes ready, or no longer is: immediately) and {@link State}
 *       every 5 s, {@link TokensRequest}, {@link ServiceTokensRequest} and {@link Redeploy} (the top redeployed a namespace) on demand;</li>
 *   <li>CP -> node: {@link Welcome} or {@link Enrolled}, then {@link Desired} (desired state) whenever it changes, {@link Tokens} and {@link ServiceTokens} as replies,
 *       {@link InstanceReportRequest} and {@link UsageRequest} on demand (report and usage, never waking an application), and {@link Error} (followed by the close) on refusal.</li>
 * </ul>
 *
 * @author David CABILLIC
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
@JsonSubTypes({
        @JsonSubTypes.Type(value = Msg.Hello.class, name = "hello"),
        @JsonSubTypes.Type(value = Msg.Enroll.class, name = "enroll"),
        @JsonSubTypes.Type(value = Msg.State.class, name = "state"),
        @JsonSubTypes.Type(value = Msg.Ready.class, name = "ready"),
        @JsonSubTypes.Type(value = Msg.Slept.class, name = "slept"),
        @JsonSubTypes.Type(value = Msg.TokensRequest.class, name = "tokens-request"),
        @JsonSubTypes.Type(value = Msg.ServiceTokensRequest.class, name = "service-tokens-request"),
        @JsonSubTypes.Type(value = Msg.LockRequest.class, name = "lock-request"),
        @JsonSubTypes.Type(value = Msg.LockReply.class, name = "lock-reply"),
        @JsonSubTypes.Type(value = Msg.Redeploy.class, name = "redeploy"),
        @JsonSubTypes.Type(value = Msg.Usage.class, name = "usage"),
        @JsonSubTypes.Type(value = Msg.UsageAck.class, name = "usage-ack"),
        @JsonSubTypes.Type(value = Msg.WgKey.class, name = "wg-key"),
        @JsonSubTypes.Type(value = Msg.Logs.class, name = "logs"),
        @JsonSubTypes.Type(value = Msg.LogsRequest.class, name = "logs-request"),
        @JsonSubTypes.Type(value = Msg.LogsFollow.class, name = "logs-follow"),
        @JsonSubTypes.Type(value = Msg.LogsChunk.class, name = "logs-chunk"),
        @JsonSubTypes.Type(value = Msg.LogsStop.class, name = "logs-stop"),
        @JsonSubTypes.Type(value = Msg.InstanceReportRequest.class, name = "instance-report-request"),
        @JsonSubTypes.Type(value = Msg.InstanceReport.class, name = "instance-report"),
        @JsonSubTypes.Type(value = Msg.UsageRequest.class, name = "usage-request"),
        @JsonSubTypes.Type(value = Msg.UsageReport.class, name = "usage-report"),
        @JsonSubTypes.Type(value = Msg.BootstrapHello.class, name = "bootstrap-hello"),
        @JsonSubTypes.Type(value = Msg.BootstrapAccepted.class, name = "bootstrap-accepted"),
        @JsonSubTypes.Type(value = Msg.BootstrapDone.class, name = "bootstrap-done"),
        @JsonSubTypes.Type(value = Msg.TaskRun.class, name = "task-run"),
        @JsonSubTypes.Type(value = Msg.TaskProgress.class, name = "task-progress"),
        @JsonSubTypes.Type(value = Msg.TaskResult.class, name = "task-result"),
        @JsonSubTypes.Type(value = Msg.TaskCancel.class, name = "task-cancel"),
        @JsonSubTypes.Type(value = Msg.Welcome.class, name = "welcome"),
        @JsonSubTypes.Type(value = Msg.Enrolled.class, name = "enrolled"),
        @JsonSubTypes.Type(value = Msg.Desired.class, name = "desired"),
        @JsonSubTypes.Type(value = Msg.Tokens.class, name = "tokens"),
        @JsonSubTypes.Type(value = Msg.ServiceTokens.class, name = "service-tokens"),
        @JsonSubTypes.Type(value = Msg.Error.class, name = "error")
})
public sealed interface Msg {
    // ---- node -> control-plane
    /**
     * Optional function of the agent, announced in {@link Hello#features()}: the agent writes gDown's Bolt certificate pair as files of the instance and renews them
     * in place, without a restart, when the deployment carries {@code GLUONIFY_GDOWN_BOLT_TLS_DELIVERY=files} (GLU-119). A control-plane may then skip the redeploy
     * of a gDown member whose only change is a renewed Bolt pair, on a node that announces it.
     */
    String AGENT_FEATURE_BOLT_PAIR_FILES = "bolt-pair-files";

    /**
     * Optional function of the agent, announced in {@link Hello#features()} (and {@link Enroll#features()}): the agent writes gDown's Raft certificate pair and its
     * authority as files of the instance ({@code raft.crt}, {@code raft.key}, {@code raft-ca.crt}) and renews them in place, without a restart, when the deployment
     * carries {@code GLUONIFY_GDOWN_CLUSTER_TLS_DELIVERY=files} (GLU-119). A control-plane may then skip the redeploy of a gDown member whose only change is a renewed
     * Raft pair, on a node that announces it.
     */
    String AGENT_FEATURE_RAFT_PAIR_FILES = "raft-pair-files";

    /**
     * Optional function of the agent, announced in {@link Hello#features()}: it reads {@link io.gluonify.plasma.Instance#stateful()} and
     * {@link io.gluonify.plasma.Instance#initialize()} and refuses to start a stateful replica whose state directory is missing on the node, unless the replica
     * carries {@code initialize} (its first placement). A control-plane sends both fields only to an agent that announces it.
     */
    String AGENT_FEATURE_STATEFUL_INSTANCES = "stateful-instances";

    /**
     * Optional function of the agent, announced in {@link Hello#features()}: it reads {@link io.gluonify.plasma.Instance#freshState()} and, for a replica that is
     * stateful, carries {@code initialize} and a {@code freshState} identity, renames an existing state directory to {@code <directory>.set-aside-<stamp>} (never
     * deleted) before starting it with an empty one, once per identity (a later restart under the same identity keeps the new directory). A control-plane sends
     * the field only to an agent that announces it, and may then place such a replica on a node that still holds an old state directory of the same name (a gDown
     * member under a new identity).
     */
    String AGENT_FEATURE_FRESH_STATE = "fresh-state-folders";

    /**
     * Optional function of the agent, announced in {@link Hello#features()} (and {@link Enroll#features()}): it reads
     * {@link io.gluonify.plasma.Instance#stateIdentity()} and {@link io.gluonify.plasma.Instance#nameReused()}, marks the state it keeps for a replica with that
     * identity, sets aside (renamed, never deleted at that time) state marked with another identity instead of handing it over, keeps a uid per identity, and
     * executes {@link Desired#purge()}, answering in {@link State#purged()}. A control-plane sends those fields only to an agent that announces it.
     */
    String AGENT_FEATURE_APP_IDENTITY = "app-identity";

    /**
     * Optional function of the agent, announced in {@link Hello#features()} (and {@link Enroll#features()}): it names the application identity (an
     * {@link io.gluonify.plasma.Instance#stateIdentity()}) in its messages: the identity it starts in {@link TokensRequest#identities()} and
     * {@link ServiceTokensRequest#identities()}, the identity a Top change was meant for in {@link Redeploy#identities()}, and, as an echo, the identity it
     * actually read in {@link Logs#identity()}, {@link LogsChunk#identity()} and {@link InstanceReport#identity()}. Facing such an agent, an absent echo on a
     * 200 means "the agent cannot tell which identity it read", not "older agent"; an application absent from an {@code identities} map has an unknown
     * identity (a replica without one).
     */
    String AGENT_FEATURE_IDENTITY_ECHO = "identity-echo";

    /**
     * Cause of a held instance in {@link State#held()}: its process exited with status 78 ({@code EX_CONFIG}, a configuration the application refuses), so the
     * agent does not start it again until its deployment changes (a new generation or specification).
     */
    String HELD_EXIT_78 = "exit-78";

    /**
     * First message from an already enrolled node.
     *
     * <p>{@code features}: optional functions the agent supports (see {@link #AGENT_FEATURE_BOLT_PAIR_FILES}); empty for an older agent, which does not send the field.
     * An older control-plane ignores the field (unknown properties are not refused on this channel). Since {@link Enroll#features()}, an agent announces its functions at enrolment to a
     * control-plane that announces {@link #FEATURE_ENROLL_FEATURES}; an older control-plane learns them at the next {@code Hello}.
     *
     * @param node identifier of the node
     * @param secret the node's secret, received in {@link Enrolled}
     * @param features optional functions of the agent; {@code null} reads as empty
     * @author David CABILLIC
     */
    record Hello(String node, String secret, List<String> features) implements Msg {

        /**
         * A hello whose feature list is never null and cannot be changed.
         *
         * @param node identifier of the node
         * @param secret the node's secret
         * @param features optional functions of the agent; {@code null} reads as empty
         */
        public Hello {

            features = features == null ? List.of() : List.copyOf(features);
        }

        /**
         * Compatibility: a hello without features (an agent that announces none).
         *
         * @param node identifier of the node
         * @param secret the node's secret
         */
        public Hello(final String node, final String secret) {

            this(node, secret, null);
        }

        /**
         * Whether the agent announced a function.
         *
         * @param feature name of the function, for example {@link #AGENT_FEATURE_BOLT_PAIR_FILES}
         * @return true when {@code features} lists it
         */
        public boolean supports(final String feature) {

            return features.contains(feature);
        }
    }

    /**
     * First message from a new node: consumes a single-use token; empty address = source address of the connection.
     *
     * <p>{@code features}: optional functions the agent supports, the same names as {@link Hello#features()}, so that a control-plane knows them from the enrolment on
     * instead of at the agent's next {@code Hello}. Empty for an older agent, which does not send the field. An older control-plane ignores the field (unknown
     * properties are not refused on this channel) and treats the node as an agent without features until its next {@code Hello}; an agent therefore keeps saying
     * {@code Hello} right after its enrolment unless the {@link Enrolled} reply announces {@link #FEATURE_ENROLL_FEATURES}.
     *
     * @param token the single-use enrolment token
     * @param address the node's address; empty = source address of the connection
     * @param memoryMb memory of the node, in MiB
     * @param arch architecture of the node
     * @param role role of the node; {@code null} for none
     * @param features optional functions of the agent; {@code null} reads as empty
     * @author David CABILLIC
     */
    record Enroll(String token, String address, int memoryMb, String arch, String role, List<String> features) implements Msg {

        /**
         * An enrolment whose feature list is never null and cannot be changed.
         *
         * @param token the single-use enrolment token
         * @param address the node's address; empty = source address of the connection
         * @param memoryMb memory of the node, in MiB
         * @param arch architecture of the node
         * @param role role of the node; {@code null} for none
         * @param features optional functions of the agent; {@code null} reads as empty
         */
        public Enroll {

            features = features == null ? List.of() : List.copyOf(features);
        }

        /**
         * Compatibility: an enrolment without features (an agent that announces none at enrolment).
         *
         * @param token the single-use enrolment token
         * @param address the node's address; empty = source address of the connection
         * @param memoryMb memory of the node, in MiB
         * @param arch architecture of the node
         * @param role role of the node; {@code null} for none
         */
        public Enroll(final String token, final String address, final int memoryMb, final String arch, final String role) {

            this(token, address, memoryMb, arch, role, null);
        }

        /**
         * Compatibility: an enrolment without role nor features.
         *
         * @param token the single-use enrolment token
         * @param address the node's address; empty = source address of the connection
         * @param memoryMb memory of the node, in MiB
         * @param arch architecture of the node
         */
        public Enroll(final String token, final String address, final int memoryMb, final String arch) {

            this(token, address, memoryMb, arch, null, null);
        }

        /**
         * Whether the agent announced a function at its enrolment.
         *
         * @param feature name of the function, for example {@link #AGENT_FEATURE_BOLT_PAIR_FILES}
         * @return true when {@code features} lists it
         */
        public boolean supports(final String feature) {

            return features.contains(feature);
        }
    }

    /**
     * First message from an INSTALLATION agent (Strange installer mode, before any enrollment): the token is that of the bootstrap request (POST /nodes/bootstrap); it
     * is not consumed here (the node's later enrollment consumes it). See gluonify-codex/docs/BOOTSTRAP.md.
     */
    record BootstrapHello(String token, String arch, String os, String version) implements Msg {}

    /** Result of a task: status = ok, unchanged (already done: idempotence), failed or cancelled; short message, no secret. */
    record TaskResult(String id, String status, String message) implements Msg {}

    /** Progress of a task (output line of the installer, no secret). */
    record TaskProgress(String id, String message) implements Msg {}

    /**
     * Running instances, ready ones (Quarkus health check UP) and the generation with which each started; also serves as a heartbeat.
     * {@code pins}: digests of the images designated by a tag that THIS node resolved (application -> {@link ImagePin}); the control-plane records the first one
     * for the whole cluster (gluonify-codex/provenance.md § 8). Absent from an old agent: empty. Each pin carries the state identity of the application it
     * was resolved for ({@link ImagePin#identity()}) when the replica has one.
     *
     * <p>{@code held}: instances the agent holds stopped on purpose (instance name -> cause code, today only {@link #HELD_EXIT_78}): it does not start them again
     * until their deployment changes, and the control-plane shows them as held rather than failing. Absent from an older agent: empty; an older control-plane
     * ignores the field (unknown properties are not refused on this channel).
     *
     * @param running instances whose process runs
     * @param ready running instances whose readiness probe answers 200
     * @param generations generation with which each instance started
     * @param metrics measurements of the node and its instances; {@code null} reads as empty
     * @param failures last failure text per instance; {@code null} reads as empty
     * @param host description of the host; {@code null} for an old agent
     * @param startups startup times per instance; {@code null} reads as empty
     * @param pins image digests resolved by this node, per application; {@code null} reads as empty
     * @param held held instances and their cause code; {@code null} reads as empty
     * @param purged identities of the last {@link Desired#purge()} list of which nothing marked remains on the node (an agent that announces
     *               {@link #AGENT_FEATURE_APP_IDENTITY}); {@code null} reads as empty, and an empty list is not written
     * @author David CABILLIC
     */
    record State(List<String> running, List<String> ready, Map<String, Long> generations, Map<String, Double> metrics, Map<String, String> failures, Host host, Map<String, Startup> startups,
                 Map<String, ImagePin> pins, Map<String, String> held, @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> purged) implements Msg {

        /**
         * A state whose maps are never null; {@code held} cannot be changed.
         *
         * @param running instances whose process runs
         * @param ready running instances whose readiness probe answers 200
         * @param generations generation with which each instance started
         * @param metrics measurements; {@code null} reads as empty
         * @param failures last failure text per instance; {@code null} reads as empty
         * @param host description of the host; {@code null} for an old agent
         * @param startups startup times per instance; {@code null} reads as empty
         * @param pins image digests per application; {@code null} reads as empty
         * @param held held instances and their cause code; {@code null} reads as empty
         * @param purged identities purged from the node; {@code null} reads as empty; never validated (an unreadable heartbeat would make the node look down)
         */
        public State {

            metrics = metrics == null ? Map.of() : metrics;
            failures = failures == null ? Map.of() : failures;
            startups = startups == null ? Map.of() : startups;
            pins = pins == null ? Map.of() : pins;
            held = held == null ? Map.of() : Map.copyOf(held);
            purged = purged == null ? List.of() : List.copyOf(purged);
        }

        /**
         * Compatibility: state without purged identities (an agent that purged nothing, or an older one).
         *
         * @param running instances whose process runs
         * @param ready running instances whose readiness probe answers 200
         * @param generations generation with which each instance started
         * @param metrics measurements; {@code null} reads as empty
         * @param failures last failure text per instance; {@code null} reads as empty
         * @param host description of the host; {@code null} for an old agent
         * @param startups startup times per instance; {@code null} reads as empty
         * @param pins image digests per application; {@code null} reads as empty
         * @param held held instances and their cause code; {@code null} reads as empty
         */
        public State(final List<String> running, final List<String> ready, final Map<String, Long> generations, final Map<String, Double> metrics, final Map<String, String> failures, final Host host, final Map<String, Startup> startups,
                     final Map<String, ImagePin> pins, final Map<String, String> held) {

            this(running, ready, generations, metrics, failures, host, startups, pins, held, null);
        }

        /**
         * Compatibility: state without held instances (an agent that holds none, or an older one).
         *
         * @param running instances whose process runs
         * @param ready running instances whose readiness probe answers 200
         * @param generations generation with which each instance started
         * @param metrics measurements; {@code null} reads as empty
         * @param failures last failure text per instance; {@code null} reads as empty
         * @param host description of the host; {@code null} for an old agent
         * @param startups startup times per instance; {@code null} reads as empty
         * @param pins image digests per application; {@code null} reads as empty
         */
        public State(final List<String> running, final List<String> ready, final Map<String, Long> generations, final Map<String, Double> metrics, final Map<String, String> failures, final Host host, final Map<String, Startup> startups,
                     final Map<String, ImagePin> pins) {

            this(running, ready, generations, metrics, failures, host, startups, pins, null);
        }

        /** Compatibility: state without image digests. */
        public State(final List<String> running, final List<String> ready, final Map<String, Long> generations, final Map<String, Double> metrics, final Map<String, String> failures, final Host host, final Map<String, Startup> startups) {
            this(running, ready, generations, metrics, failures, host, startups, Map.of());
        }

        /** Compatibility: state without startup times. */
        public State(final List<String> running, final List<String> ready, final Map<String, Long> generations, final Map<String, Double> metrics, final Map<String, String> failures, final Host host) {
            this(running, ready, generations, metrics, failures, host, Map.of());
        }

        /** Compatibility: state without host description. */
        public State(final List<String> running, final List<String> ready, final Map<String, Long> generations, final Map<String, Double> metrics, final Map<String, String> failures) {
            this(running, ready, generations, metrics, failures, null, Map.of());
        }

        /** Compatibility: state without measurements. */
        public State(final List<String> running, final List<String> ready, final Map<String, Long> generations) {
            this(running, ready, generations, Map.of(), Map.of(), null, Map.of());
        }

        /** Compatibility: state without generations. */
        public State(final List<String> running, final List<String> ready) {
            this(running, ready, Map.of(), Map.of(), Map.of(), null, Map.of());
        }
    }

    /**
     * Startup times of an instance (attached to {@link State}, key = instance name), measured by the agent on the LAST start: {@code prepare} (start of startup ->
     * unit launched: environment, executable, sandbox), {@code listen} (unit launched -> the port accepts), {@code ready} (unit launched -> readiness probe answering 200) and
     * {@code total} (start -> 200), in seconds; -1 for a phase not reached. {@code at}: end of the startup (epoch ms); {@code ok} false = failure ({@code error}: short cause).
     * {@code history}: the {@code total}s of the last successful starts (most recent last, bounded); {@code starts} and {@code failures}: counters since the agent was launched.
     */
    record Startup(long at, boolean ok, double prepare, double listen, double ready, double total, String error, long starts, long failures, List<Double> history) {
        public Startup {
            history = history == null ? List.of() : history;
        }
    }

    /**
     * Availability change of ONE instance, reported immediately (without waiting for the 5 s cycle {@link State}): {@code ready} true when the readiness probe
     * answers 200 for the first time after a start, false when a periodic check sees it fall back. {@code generation}: generation with which the instance
     * started; {@code sinceStart}: seconds elapsed between the start order and the observation on the agent side (-1 for a fall back). The control-plane applies it at once
     * (the ingress routes to the instance); the next {@link State} remains the reference and corrects any discrepancy. No reply.
     */
    record Ready(String instance, boolean ready, long generation, double sinceStart) implements Msg {}

    /**
     * Acknowledgement from the agent after applying the desired sleep state of ONE instance (see {@link Desired#sleeping()}): {@code state} = "frozen", "stopped" or "active"
     * (the state reached); {@code ok} false: the transition failed ({@code error}: short cause, for example cgroup.freeze missing); {@code ms}: duration of the transition on the agent side.
     * Used for events and measurements; the control-plane never blocks on it. No reply.
     */
    record Slept(String instance, String state, boolean ok, String error, double ms) implements Msg {}

    /**
     * Description of the host attached to every {@link State} (read from /proc by the agent): agent version, number of processors, memory used (MB), 1-minute load,
     * free disk space of the data directory (MB) and machine uptime (seconds). An unknown value is -1 (0 for {@code cpuCount}).
     * {@code x86Level}: x86-64 level of the processor ("v1" to "v4", read from the /proc/cpuinfo flags); null on arm64, macOS, Windows and for an old
     * agent: the scheduler never places an executable of a higher level on this node (see {@link io.gluonify.plasma.AppSpec#artifactLevel}). {@code pythonVersion}: minor
     * version of the node's {@code python3} ("3.13"); null: no python3 (or old agent): the scheduler places no Python application there, and a Python application goes there only
     * if its version ({@link io.gluonify.plasma.AppSpec#pythonVersion}) is the same.
     */
    record Host(String version, int cpuCount, int memoryUsedMb, double load, int diskFreeMb, long uptimeSec, String x86Level, String pythonVersion) {
        /** Compatibility: without Python version. */
        public Host(final String version, final int cpuCount, final int memoryUsedMb, final double load, final int diskFreeMb, final long uptimeSec, final String x86Level) {
            this(version, cpuCount, memoryUsedMb, load, diskFreeMb, uptimeSec, x86Level, null);
        }

        /** Compatibility: without x86-64 level. */
        public Host(final String version, final int cpuCount, final int memoryUsedMb, final double load, final int diskFreeMb, final long uptimeSec) {
            this(version, cpuCount, memoryUsedMb, load, diskFreeMb, uptimeSec, null);
        }
    }

    /**
     * Last lines of the log of the instance {@code instance} of this node, or its Prometheus metrics ({@code what} = "metrics": what the application exposes on
     * /q/metrics; empty or "logs": the log). Reply: {@link Logs}.
     */
    record LogsRequest(long id, String instance, int tail, String what) implements Msg {
        public LogsRequest(final long id, final String instance, final int tail) {
            this(id, instance, tail, null);
        }
    }

    /**
     * Reply to {@link LogsRequest}: status 200 + text, 404 unknown instance, 501 not supported by this runtime, 500 error.
     *
     * <p>{@code identity} (echo, round 77): the {@link io.gluonify.plasma.Instance#stateIdentity()} of the instance whose log lines (or metrics) the agent
     * actually read, set by an agent that announces {@link #AGENT_FEATURE_IDENTITY_ECHO} on a 200 only, and only when it can vouch that every returned line
     * belongs to that identity; the control-plane reads it on a 200 only. Absent from an older agent; blank or malformed reads as absent; not written when
     * absent.
     *
     * @param id identifier of the request
     * @param status HTTP-like status
     * @param text log lines or metrics, secrets masked
     * @param identity state identity of the instance read, or null when unknown
     * @author David CABILLIC
     */
    record Logs(long id, int status, String text, @JsonInclude(JsonInclude.Include.NON_NULL) String identity) implements Msg {

        /**
         * A reply as received, which never refuses: a blank or malformed identity reads as absent. Writers use {@link #withIdentity(String)}.
         *
         * @param id identifier of the request
         * @param status HTTP-like status
         * @param text log lines or metrics
         * @param identity state identity of the instance read, or null
         */
        public Logs {

            identity = AppIdentities.received(identity);
        }

        /**
         * Compatibility: a reply without echo (an older agent, or an identity the agent cannot vouch for).
         *
         * @param id identifier of the request
         * @param status HTTP-like status
         * @param text log lines or metrics
         */
        public Logs(final long id, final int status, final String text) {

            this(id, status, text, null);
        }

        /**
         * The same reply with the identity the agent read, checked.
         *
         * @param echo state identity of the instance read; null or blank: unknown
         * @return the copy
         * @throws IllegalArgumentException when the identity is present and malformed
         */
        public Logs withIdentity(final String echo) {

            return new Logs(id, status, text, AppIdentities.checked(echo, "logs"));
        }
    }

    /**
     * Report on an instance, requested by the control-plane (control-plane -> node): only the agent can provide it for a sleeping instance (frozen or stopped), whose process no longer
     * answers or no longer exists. NEVER touches the application (neither /q/metrics nor its port): it is therefore never woken by this request. {@code tail}: wanted log lines
     * (bounded on the agent side). Reply: {@link InstanceReport}.
     */
    record InstanceReportRequest(long id, String instance, int tail) implements Msg {}

    /**
     * Reply to {@link InstanceReportRequest}: {@code status} 200 (404 unknown instance on this node, 500 error). {@code state}: active | frozen | stopped | absent (desired but without a unit,
     * outside sleep); {@code since}: start of this state (epoch ms, 0 if unknown); {@code running}: the unit exists (a frozen one is still running). {@code cpuSeconds} and {@code memoryBytes}: read
     * from the cgroup (counters of a running instance, frozen included) or, for a stopped instance, last known values ({@code lastKnown} true, measured at {@code measuredAt}, ms
     * epoch); null if never measured. {@code startup}: last measured start (see {@link Startup}); {@code starts}: starts since the agent was launched;
     * {@code logs}: the last log lines (journald keeps those of a stopped instance), secrets masked; {@code at}: epoch ms of the reply.
     *
     * <p>{@code identity} (echo, round 77): the {@link io.gluonify.plasma.Instance#stateIdentity()} of the instance measured (state, counters, last known
     * values, startup and log tail), set by an agent that announces {@link #AGENT_FEATURE_IDENTITY_ECHO} on a 200 only, and only when it can vouch for all of
     * them; the control-plane reads it on a 200 only. Absent from an older agent; blank or malformed reads as absent; not written when absent.
     *
     * @param id identifier of the request
     * @param status HTTP-like status
     * @param error short failure text, or null
     * @param instance instance name
     * @param state active, frozen, stopped or absent
     * @param since start of this state, epoch ms; 0 if unknown
     * @param running whether the unit exists
     * @param cpuSeconds cumulative CPU seconds, or null if never measured
     * @param memoryBytes memory in bytes, or null if never measured
     * @param lastKnown whether the counters are the last known values of a stopped instance
     * @param measuredAt when the last known values were measured, epoch ms
     * @param startup last measured start, or null
     * @param starts starts since the agent was launched
     * @param logs last log lines, secrets masked
     * @param at epoch ms of the reply
     * @param identity state identity of the instance measured, or null when unknown
     * @author David CABILLIC
     */
    record InstanceReport(long id, int status, String error, String instance, String state, long since, boolean running, Double cpuSeconds, Double memoryBytes, boolean lastKnown,
                          long measuredAt, Startup startup, long starts, List<String> logs, long at, @JsonInclude(JsonInclude.Include.NON_NULL) String identity) implements Msg {

        /**
         * A report as received, which never refuses: a blank or malformed identity reads as absent. Writers use {@link #withIdentity(String)}.
         *
         * @param id identifier of the request
         * @param status HTTP-like status
         * @param error short failure text, or null
         * @param instance instance name
         * @param state active, frozen, stopped or absent
         * @param since start of this state, epoch ms
         * @param running whether the unit exists
         * @param cpuSeconds cumulative CPU seconds, or null
         * @param memoryBytes memory in bytes, or null
         * @param lastKnown whether the counters are last known values
         * @param measuredAt when the last known values were measured
         * @param startup last measured start, or null
         * @param starts starts since the agent was launched
         * @param logs last log lines
         * @param at epoch ms of the reply
         * @param identity state identity of the instance measured, or null
         */
        public InstanceReport {

            identity = AppIdentities.received(identity);
        }

        /**
         * Compatibility: a report without echo (an older agent, or an identity the agent cannot vouch for).
         *
         * @param id identifier of the request
         * @param status HTTP-like status
         * @param error short failure text, or null
         * @param instance instance name
         * @param state active, frozen, stopped or absent
         * @param since start of this state, epoch ms
         * @param running whether the unit exists
         * @param cpuSeconds cumulative CPU seconds, or null
         * @param memoryBytes memory in bytes, or null
         * @param lastKnown whether the counters are last known values
         * @param measuredAt when the last known values were measured
         * @param startup last measured start, or null
         * @param starts starts since the agent was launched
         * @param logs last log lines
         * @param at epoch ms of the reply
         */
        public InstanceReport(final long id, final int status, final String error, final String instance, final String state, final long since, final boolean running,
                              final Double cpuSeconds, final Double memoryBytes, final boolean lastKnown, final long measuredAt, final Startup startup, final long starts,
                              final List<String> logs, final long at) {

            this(id, status, error, instance, state, since, running, cpuSeconds, memoryBytes, lastKnown, measuredAt, startup, starts, logs, at, null);
        }

        /**
         * The same report with the identity the agent measured, checked.
         *
         * @param echo state identity of the instance measured; null or blank: unknown
         * @return the copy
         * @throws IllegalArgumentException when the identity is present and malformed
         */
        public InstanceReport withIdentity(final String echo) {

            return new InstanceReport(id, status, error, instance, state, since, running, cpuSeconds, memoryBytes, lastKnown, measuredAt, startup, starts, logs, at,
                    AppIdentities.checked(echo, "instance report"));
        }
    }

    /**
     * Usage of the node, requested by the control-plane (control-plane -> node) for the aggregation behind Higgs' {@code GET /usage} (gluonify-codex/plans/usage-mcp.md
     * § 5.1 and § 5.2): the {@code gluonify-usage/1} usage contract of the agent's own process, plus the cgroup counters of EVERY instance of the node, asleep ones included
     * (frozen or stopped: last known values). Like {@link InstanceReportRequest}, it NEVER touches an application (neither its port nor {@code /q/metrics}): no wake-up.
     * {@code apps}: application names wanted; empty or absent = every instance of the node. Reply: {@link UsageReport} with the same {@code id}. Additive message of the
     * {@link #FEATURE_USAGE} family: only a control-plane announcing that feature knows it, and an older agent ignores it without replying (the control-plane applies a
     * timeout and reports the node as {@code reachable: false}, never a global error).
     */
    record UsageRequest(long id, List<String> apps) implements Msg {
        public UsageRequest {
            apps = apps == null ? List.of() : List.copyOf(apps);
        }

        /** Every instance of the node. */
        public UsageRequest(final long id) {
            this(id, null);
        }
    }

    /**
     * Reply to {@link UsageRequest}: {@code status} 200 (500: failure, short {@code error}, never a secret); {@code node}: node id; {@code at}: epoch ms of the reply;
     * {@code agent}: the {@code gluonify-usage/1} contract of the agent's process ({@code process}, {@code cgroup}, per-application shares of what the agent can attribute:
     * the {@code /distributed/*} gateway pro rata of relayed bytes, indicative), {@code null} when the agent could not read it; {@code instances}: one line per instance
     * desired on this node ({@link UsageInstance}), never an unknown instance. The "billable" CPU and memory of an instance are those lines (cgroup read by the agent), not
     * the instance's own {@code /q/usage}.
     */
    record UsageReport(long id, int status, String error, String node, long at, io.gluonify.plasma.usage.UsageReport agent, List<UsageInstance> instances) implements Msg {
        public UsageReport {
            instances = instances == null ? List.of() : List.copyOf(instances);
        }
    }

    /**
     * Usage of one instance in {@link UsageReport}: {@code app} and {@code uuid} (the platform's attribution key; null with an older control-plane that does not send it);
     * {@code state}: active | frozen | stopped | absent (desired but without a unit, outside sleep); {@code running}: the unit exists (a frozen one is still running);
     * {@code reservedMb}: reserved memory (memoryMb + scratchMb); {@code cpuSeconds} (CUMULATIVE counter, never a percentage; null with the {@code nerdctl} runtime) and
     * {@code memoryBytes}: read from the cgroup of a running instance (frozen included) or, for a stopped one, last known values ({@code lastKnown} true, measured at
     * {@code measuredAt}, epoch ms); null if never measured; {@code tasks}: cgroup threads (null if unknown). Same source and same rules as {@link InstanceReport}.
     */
    record UsageInstance(String instance, String app, String uuid, String state, boolean running, int reservedMb, Double cpuSeconds, Double memoryBytes, Double tasks, boolean lastKnown,
                         long measuredAt) {}

    /**
     * Continuous log follow (control-plane -> node): the node replies with a series of {@link LogsChunk} with identifier {@code id} (the last {@code tail} lines, then the
     * new ones), until {@link LogsStop}, the end of the {@code maxMs} duration or the disappearance of the instance.
     */
    record LogsFollow(long id, String instance, int tail, long maxMs) implements Msg {}

    /**
     * Chunk of a follow ({@link LogsFollow}): {@code status} 200 + text (complete lines, secrets masked); {@code end} = last message of the follow (status
     * 404/501/500 on failure).
     *
     * <p>{@code identity} (echo, round 77): the {@link io.gluonify.plasma.Instance#stateIdentity()} of the unit whose lines this chunk holds, set by an agent
     * that announces {@link #AGENT_FEATURE_IDENTITY_ECHO} on a 200 chunk when it can vouch for every line; a chunk never mixes two identities, and the agent
     * ends the follow (status 404, {@code end}) when the followed instance's identity changes. Absent from an older agent; blank or malformed reads as absent;
     * not written when absent.
     *
     * @param id identifier of the follow
     * @param status HTTP-like status
     * @param text complete log lines, secrets masked
     * @param end whether this is the last message of the follow
     * @param identity state identity of the unit read, or null when unknown
     * @author David CABILLIC
     */
    record LogsChunk(long id, int status, String text, boolean end, @JsonInclude(JsonInclude.Include.NON_NULL) String identity) implements Msg {

        /**
         * A chunk as received, which never refuses: a blank or malformed identity reads as absent. Writers use {@link #withIdentity(String)}.
         *
         * @param id identifier of the follow
         * @param status HTTP-like status
         * @param text log lines
         * @param end whether this is the last message of the follow
         * @param identity state identity of the unit read, or null
         */
        public LogsChunk {

            identity = AppIdentities.received(identity);
        }

        /**
         * Compatibility: a chunk without echo (an older agent, or an identity the agent cannot vouch for).
         *
         * @param id identifier of the follow
         * @param status HTTP-like status
         * @param text log lines
         * @param end whether this is the last message of the follow
         */
        public LogsChunk(final long id, final int status, final String text, final boolean end) {

            this(id, status, text, end, null);
        }

        /**
         * The same chunk with the identity of the unit the agent read, checked.
         *
         * @param echo state identity of the unit read; null or blank: unknown
         * @return the copy
         * @throws IllegalArgumentException when the identity is present and malformed
         */
        public LogsChunk withIdentity(final String echo) {

            return new LogsChunk(id, status, text, end, AppIdentities.checked(echo, "logs chunk"));
        }
    }

    /** Stop of a follow ({@link LogsFollow}) requested by the control-plane (client gone, duration elapsed, too slow). */
    record LogsStop(long id) implements Msg {}

    /** WireGuard public key of the node (sent at every connection as long as inter-node encryption is enabled): the control-plane assigns it a mesh address. */
    record WgKey(String publicKey) implements Msg {}

    /**
     * The top redeployed namespace ns (revision rev, increasing): the control-plane restarts the affected apps, one replica at a time.
     *
     * <p>{@code identities} (round 77): application name -> {@link io.gluonify.plasma.Instance#stateIdentity()} of each application of namespace {@code ns}
     * placed on the node when the agent saw the Top change, the identities the order was meant for (a namespace may be shared by several applications); set
     * by an agent that announces {@link #AGENT_FEATURE_IDENTITY_ECHO}, taken at the Top event and kept with an unsent order. A control-plane that announces
     * {@link #FEATURE_IDENTITY_ECHO} ignores the order for an application listed with another identity than its current one; an application not listed has an
     * unknown identity. Absent from an older agent; entries with a blank or malformed identity are dropped on read; never null, cannot be changed, not written
     * when empty.
     *
     * @param ns the Top namespace redeployed
     * @param rev revision of the namespace, increasing
     * @param identities identity per application of the namespace on the node; {@code null} reads as empty
     * @author David CABILLIC
     */
    record Redeploy(String ns, long rev, @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> identities) implements Msg {

        /**
         * An order as received, which never refuses: entries with a malformed identity are dropped. Writers use {@link #withIdentities(Map)}.
         *
         * @param ns the Top namespace redeployed
         * @param rev revision of the namespace
         * @param identities identity per application; {@code null} reads as empty
         */
        public Redeploy {

            identities = AppIdentities.receivedMap(identities);
        }

        /**
         * Compatibility: an order without identities (an older agent).
         *
         * @param ns the Top namespace redeployed
         * @param rev revision of the namespace
         */
        public Redeploy(final String ns, final long rev) {

            this(ns, rev, null);
        }

        /**
         * The same order with the identities it was meant for, checked: a null or blank identity is left out (unknown).
         *
         * @param byApp application name -> state identity
         * @return the copy
         * @throws IllegalArgumentException when an identity is malformed or a key is not an application name
         */
        public Redeploy withIdentities(final Map<String, String> byApp) {

            return new Redeploy(ns, rev, AppIdentities.checkedMap(byApp, AppSpec::isName, "redeploy"));
        }
    }

    /**
     * Short-lived tokens for applications of the node; id links the reply to the request.
     *
     * <p>{@code identities} (round 77): application name -> {@link io.gluonify.plasma.Instance#stateIdentity()} the agent is starting (or renewing for) on
     * this node, for the requested applications whose replica has one; set by an agent that announces {@link #AGENT_FEATURE_IDENTITY_ECHO}. A control-plane
     * that announces {@link #FEATURE_IDENTITY_ECHO} issues tokens for an application only when that identity is its current one (otherwise the application is
     * left out of the answer); an application not listed has an unknown identity and follows the by-name rules. Absent from an older agent; entries with a
     * blank or malformed identity are dropped on read; never null, cannot be changed, not written when empty.
     *
     * @param id identifier linking the reply to the request
     * @param apps application names
     * @param identities identity per requested application; {@code null} reads as empty
     * @author David CABILLIC
     */
    record TokensRequest(long id, List<String> apps, @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> identities) implements Msg {

        /**
         * A request as received, which never refuses: entries with a malformed identity are dropped. Writers use {@link #withIdentities(Map)}.
         *
         * @param id identifier linking the reply to the request
         * @param apps application names
         * @param identities identity per requested application; {@code null} reads as empty
         */
        public TokensRequest {

            identities = AppIdentities.receivedMap(identities);
        }

        /**
         * Compatibility: a request without identities (an older agent).
         *
         * @param id identifier linking the reply to the request
         * @param apps application names
         */
        public TokensRequest(final long id, final List<String> apps) {

            this(id, apps, null);
        }

        /**
         * The same request with the identities the agent starts, checked: a null or blank identity is left out (unknown).
         *
         * @param byApp application name -> state identity
         * @return the copy
         * @throws IllegalArgumentException when an identity is malformed or names an application the request does not list
         */
        public TokensRequest withIdentities(final Map<String, String> byApp) {

            return new TokensRequest(id, apps, AppIdentities.checkedMap(byApp, AppIdentities.listedIn(apps), "tokens request"));
        }
    }

    /**
     * Application-to-service tokens ({@link ServiceToken}) for applications of the node: one per service of their {@code uses} that the control-plane
     * policy covers. An older control-plane ignores this message: the agent never blocks a start on the reply.
     *
     * <p>{@code identities} (round 77): as {@link TokensRequest#identities()}; a control-plane that announces {@link #FEATURE_IDENTITY_ECHO} leaves an
     * application given with another identity than its current one out of {@link ServiceTokens#tokens()}.
     *
     * @param id identifier linking the reply to the request
     * @param apps application names
     * @param identities identity per requested application; {@code null} reads as empty
     * @author David CABILLIC
     */
    record ServiceTokensRequest(long id, List<String> apps, @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> identities) implements Msg {

        /**
         * A request as received, which never refuses: entries with a malformed identity are dropped. Writers use {@link #withIdentities(Map)}.
         *
         * @param id identifier linking the reply to the request
         * @param apps application names
         * @param identities identity per requested application; {@code null} reads as empty
         */
        public ServiceTokensRequest {

            identities = AppIdentities.receivedMap(identities);
        }

        /**
         * Compatibility: a request without identities (an older agent).
         *
         * @param id identifier linking the reply to the request
         * @param apps application names
         */
        public ServiceTokensRequest(final long id, final List<String> apps) {

            this(id, apps, null);
        }

        /**
         * The same request with the identities the agent starts, checked: a null or blank identity is left out (unknown).
         *
         * @param byApp application name -> state identity
         * @return the copy
         * @throws IllegalArgumentException when an identity is malformed or names an application the request does not list
         */
        public ServiceTokensRequest withIdentities(final Map<String, String> byApp) {

            return new ServiceTokensRequest(id, apps, AppIdentities.checkedMap(byApp, AppIdentities.listedIn(apps), "service tokens request"));
        }
    }

    /**
     * Cross-node file lock (node -> control-plane), requested by the application's mount daemon. {@code op}: "set" (set; 409 if another owner is in the way),
     * "test" (F_GETLK: 200, with the blocking lock if there is one), "unset" (unlocks the range), "release" (removes everything this owner holds on the file),
     * "release-app" (removes everything THIS node holds for the application: mount stopped). {@code key}: "application/kind/path"; {@code end}: {@link Long#MAX_VALUE} = end of file.
     */
    record LockRequest(long id, String op, String key, boolean flock, String owner, boolean write, long start, long end) implements Msg {}

    /**
     * Batch of usage records from the agent (metering.md § 4.3), relayed by the control-plane to the calorimeter: {@code body} is exactly the body
     * {@code {"records":[…]}} of {@code UsageEmitter}. Reply: {@link UsageAck} with the same {@code id}. An old control-plane ignores it (the agent keeps its spool).
     */
    record Usage(long id, String body) implements Msg {}
    // only sent to a control-plane that announces FEATURE_USAGE

    // ---- control-plane -> node
    /** Reply to {@link Usage}: HTTP-like status (2xx accepted, 413 too big, 422 refused, 503 calorimeter unreachable…). */
    record UsageAck(long id, int status) implements Msg {}

    /** Reply to {@link LockRequest}: 200, 409 (blocked: the blocking lock is described) or 400. */
    record LockReply(long id, int status, String conflictOwner, boolean conflictWrite, long conflictStart, long conflictEnd, String error) implements Msg {}

    /**
     * Optional protocol features that the control-plane understands, announced in {@link Welcome} and {@link Enrolled}: an agent only sends an additive message
     * to a control-plane that announces it (an old control-plane refuses an unknown message and closes the connection).
     */
    String FEATURE_USAGE = "usage";

    /**
     * Optional feature of the control-plane, announced in {@link Enrolled} (and {@link Welcome}): it reads {@link Enroll#features()}, so an agent that has just
     * enrolled need not say {@code Hello} again to announce its functions. An agent facing a control-plane that does not announce it says {@code Hello} right after
     * its enrolment, as before.
     */
    String FEATURE_ENROLL_FEATURES = "enroll-features";

    /**
     * Optional feature of the control-plane, announced in {@link Welcome} and {@link Enrolled}: it sends {@link io.gluonify.plasma.Instance#stateIdentity()} to
     * an agent that announces {@link #AGENT_FEATURE_APP_IDENTITY}. Facing such a control-plane, the agent holds a replica that arrives without an identity
     * instead of treating it as state from before the upgrade (an older control-plane member, during a rolling upgrade, sends none).
     */
    String FEATURE_APP_IDENTITY = "app-identity";

    /**
     * Optional feature of the control-plane, announced in {@link Welcome} and {@link Enrolled}: it checks the application identities the agent names (see
     * {@link #AGENT_FEATURE_IDENTITY_ECHO}): it issues tokens for an application of a {@link TokensRequest} or {@link ServiceTokensRequest} only when the
     * identity given for it is the application's current one (an application given with another identity is left out of the answer), applies a
     * {@link Redeploy} only to the applications listed with their current identity or not listed, and relays logs and reports only when the echo is the
     * target's identity. Facing such a control-plane, an answer to a request that carried an identity was issued for that identity; facing an older one the
     * answer is by name, as before.
     */
    String FEATURE_IDENTITY_ECHO = "identity-echo";

    /** {@code features}: see {@link #FEATURE_USAGE}; empty for an old control-plane. */
    record Welcome(String node, List<String> features) implements Msg {
        public Welcome {
            features = features == null ? List.of() : List.copyOf(features);
        }

        public Welcome(final String node) { this(node, null); }
    }

    record Enrolled(String node, String secret, List<String> features) implements Msg {
        public Enrolled {
            features = features == null ? List.of() : List.copyOf(features);
        }

        public Enrolled(final String node, final String secret) { this(node, secret, null); }
    }

    /** {@code sleeping}: desired sleep state of THIS node's instances (instance -> "frozen" or "stopped"; an absent instance is active): the agent freezes or stops, never restarts a "stopped" instance, and thaws or starts it when it becomes active again. Sleep mode: see gluonify-codex/ARCHITECTURE.md.
     * Desired state of the node, API URLs of the member control-planes (for failover), cluster environment (GLUONIFY_ENVIRONMENT) and address of a ready instance of each application (services: app -> http://host:port, for GLUONIFY_SERVICE_<APP>_URL), address of this node (GLUONIFY_SELF_URL), addresses of all live nodes (peers of the additional ports), WireGuard mesh (wireguard) and addresses of the control-planes in the mesh (overlayControlPlanes: the agent reconnects there, the secrets travel through it) and startup secrets requested by THIS node's instances (name -> value; held by the control-plane, never written in the Raft state). */
    record Desired(List<Instance> desired, List<String> controlPlanes, String envName, Map<String, String> services, Map<String, String> secrets, String nodeAddress, List<String> nodes, Wg wireguard, List<String> overlayControlPlanes, Store store, Map<String, String> sleeping,
                   Map<String, ImagePin> pins, String tokenPolicy, @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Purge> purge) implements Msg {

        /**
         * A desired state whose sleep states, pins and purge list are never null; the purge list cannot be changed.
         *
         * <p>{@code purge}: data of deleted applications the agent erases from the node (see {@link Purge}); sent only to an agent that announces
         * {@link #AGENT_FEATURE_APP_IDENTITY}; {@code null} reads as empty, and an empty list is not written.
         */
        public Desired {

            sleeping = sleeping == null ? Map.of() : sleeping;
            pins = pins == null ? Map.of() : pins;
            purge = purge == null ? List.of() : List.copyOf(purge);
        }

        /**
         * Compatibility: without purge list (an older control-plane, or a node whose agent does not announce {@link #AGENT_FEATURE_APP_IDENTITY}).
         *
         * @param desired instances placed on the node
         * @param controlPlanes API URLs of the member control-planes
         * @param envName cluster environment
         * @param services address of a ready instance of each application
         * @param secrets startup secrets of the node's instances
         * @param nodeAddress address of this node
         * @param nodes addresses of the live nodes
         * @param wireguard WireGuard mesh, or null
         * @param overlayControlPlanes addresses of the control-planes in the mesh
         * @param store storage nodes, or null
         * @param sleeping desired sleep state per instance
         * @param pins image digests pinned for the cluster
         * @param tokenPolicy digest of the service-token policy, or null
         */
        public Desired(final List<Instance> desired, final List<String> controlPlanes, final String envName, final Map<String, String> services, final Map<String, String> secrets, final String nodeAddress, final List<String> nodes, final Wg wireguard, final List<String> overlayControlPlanes, final Store store, final Map<String, String> sleeping,
                       final Map<String, ImagePin> pins, final String tokenPolicy) {

            this(desired, controlPlanes, envName, services, secrets, nodeAddress, nodes, wireguard, overlayControlPlanes, store, sleeping, pins, tokenPolicy, null);
        }

        /**
         * Compatibility: without service-token policy digest. {@code tokenPolicy}: short digest (effective catalogue and platform applications) of the control-plane's
         * application-to-service token policy; when it changes, the agent forgets the tokens it holds and requests them again.
         * Absent ({@code null}, older control-plane): the agent behaves as before (renewal as the expiry approaches).
         */
        public Desired(final List<Instance> desired, final List<String> controlPlanes, final String envName, final Map<String, String> services, final Map<String, String> secrets, final String nodeAddress, final List<String> nodes, final Wg wireguard, final List<String> overlayControlPlanes, final Store store, final Map<String, String> sleeping,
                       final Map<String, ImagePin> pins) {
            this(desired, controlPlanes, envName, services, secrets, nodeAddress, nodes, wireguard, overlayControlPlanes, store, sleeping, pins, null);
        }

        /** Compatibility: without image digests pinned for the cluster. */
        public Desired(final List<Instance> desired, final List<String> controlPlanes, final String envName, final Map<String, String> services, final Map<String, String> secrets, final String nodeAddress, final List<String> nodes, final Wg wireguard, final List<String> overlayControlPlanes, final Store store, final Map<String, String> sleeping) {
            this(desired, controlPlanes, envName, services, secrets, nodeAddress, nodes, wireguard, overlayControlPlanes, store, sleeping, Map.of(), null);
        }

        /** Compatibility: without sleeping instances. */
        public Desired(final List<Instance> desired, final List<String> controlPlanes, final String envName, final Map<String, String> services, final Map<String, String> secrets, final String nodeAddress, final List<String> nodes, final Wg wireguard, final List<String> overlayControlPlanes, final Store store) {
            this(desired, controlPlanes, envName, services, secrets, nodeAddress, nodes, wireguard, overlayControlPlanes, store, Map.of(), Map.of(), null);
        }

        /** Compatibility: without storage nodes. */
        public Desired(final List<Instance> desired, final List<String> controlPlanes, final String envName, final Map<String, String> services, final Map<String, String> secrets, final String nodeAddress, final List<String> nodes, final Wg wireguard, final List<String> overlayControlPlanes) {
            this(desired, controlPlanes, envName, services, secrets, nodeAddress, nodes, wireguard, overlayControlPlanes, null);
        }

        /** Compatibility: without environment name or service addresses. */
        public Desired(final List<Instance> desired, final List<String> controlPlanes) {
            this(desired, controlPlanes, null, Map.of(), Map.of(), null, List.of(), null, List.of(), null);
        }

        public Desired(final List<Instance> desired, final List<String> controlPlanes, final String envName) {
            this(desired, controlPlanes, envName, Map.of(), Map.of(), null, List.of(), null, List.of(), null);
        }

        public Desired(final List<Instance> desired, final List<String> controlPlanes, final String envName, final Map<String, String> services) {
            this(desired, controlPlanes, envName, services, Map.of(), null, List.of(), null, List.of(), null);
        }

        public Desired(final List<Instance> desired, final List<String> controlPlanes, final String envName, final Map<String, String> services, final Map<String, String> secrets) {
            this(desired, controlPlanes, envName, services, secrets, null, List.of(), null, List.of(), null);
        }
    }

    /**
     * Data a deleted application left on the node, to erase (an entry of {@link Desired#purge()}, after the deletion's grace): the agent erases only what it
     * marked with exactly {@code identity} for {@code app} (state folders, live or set aside, usage folders, the retired uid and its account, the journald
     * namespace), never data marked otherwise, unmarked, or marked {@code legacy}; it computes every path itself from {@code app} and its marks, and refuses an
     * identity still present in its desired state or running. It answers in {@link State#purged()} once nothing marked with the identity remains.
     *
     * <p>{@code dryRun}: only an explicit {@code false} erases; {@code true}, absent or {@code null} reads as a dry run (the agent lists what it would erase and
     * erases nothing), so a reader that loses the field never erases. It is always written, whatever a mapper's default inclusion: a global {@code NON_DEFAULT}
     * dropping {@code false} would turn every real purge into a dry run.
     *
     * @param app name of the deleted application
     * @param identity state identity of the deleted application (its uuid); see {@link #valid()}
     * @param dryRun false: erase; true or null: list only
     * @author David CABILLIC
     */
    record Purge(String app, String identity, @JsonInclude(JsonInclude.Include.ALWAYS) Boolean dryRun) {

        /**
         * A purge entry as received, whose {@code dryRun} is never null. It never refuses: one malformed entry must not make the whole desired state unreadable.
         * The agent skips an entry for which {@link #valid()} is false (skipping erases nothing); writers use {@link #of(String, String, boolean)}.
         *
         * @param app name of the deleted application
         * @param identity state identity of the deleted application
         * @param dryRun false: erase; true or null: list only
         */
        public Purge {

            dryRun = Boolean.FALSE.equals(dryRun) ? Boolean.FALSE : Boolean.TRUE;
        }

        /**
         * A purge entry for the control-plane to send, checked.
         *
         * @param app name of the deleted application
         * @param identity state identity of the deleted application
         * @param erase true: erase; false: list only (dry run)
         * @return the entry
         * @throws IllegalArgumentException when the entry is not {@link #valid()}
         */
        public static Purge of(final String app, final String identity, final boolean erase) {

            final Purge purge = new Purge(app, identity, !erase);
            if (!purge.valid()) {
                throw new IllegalArgumentException("purge: invalid entry (DNS label application name and well-formed state identity expected)");
            }
            return purge;
        }

        /**
         * Whether the agent may act on this entry: its application name is a DNS label (the agent builds paths from it) and its identity is well-formed and not
         * a platform identity ({@link io.gluonify.plasma.Instance#PLATFORM_PREFIX}: platform state is never purged).
         *
         * @return true when the entry may be acted on; false: the agent skips it with a warning
         */
        public boolean valid() {

            return AppSpec.isName(app) && Instance.isStateIdentity(identity)
                    && !identity.startsWith(Instance.PLATFORM_PREFIX);
        }

        /**
         * Whether the agent erases, rather than lists, the data.
         *
         * @return true only when {@code dryRun} is an explicit false
         */
        public boolean erases() {

            return Boolean.FALSE.equals(dryRun);
        }
    }

    /**
     * Digest of an image designated by a tag ({@code image}: the AppSpec string, {@code repository:1.0}; {@code digest}: {@code sha256:…} of the manifest).
     * In {@link State}: resolved by the node at the first start. In {@link Desired}: cluster pin (the first one reported), which every node launches by
     * {@code repository@digest} without resolving the tag any more (gluonify-codex/provenance.md § 8).
     *
     * <p>{@code identity}: the {@link Instance#stateIdentity()} of the application the digest was resolved for, so that the control-plane tells the pin of a
     * deleted application from the pin of the application recreated under the same name, and records a reported pin only for the application's current
     * identity. Absent for a replica without identity and from an older agent, which sends none; in {@link Desired}, absent unless the control-plane sends
     * the identity the cluster pin was recorded for. Not written when absent, so an older peer reads the same bytes as before; an older reader ignores it
     * (unknown properties are not refused on this channel).
     *
     * @param image the image string of the specification, a tag
     * @param digest the {@code sha256:} digest of the manifest the tag designated
     * @param identity state identity of the application the pin was resolved for; see {@link ImagePin#ImagePin(String, String, String)}
     * @author David CABILLIC
     */
    record ImagePin(String image, String digest, @JsonInclude(JsonInclude.Include.NON_NULL) String identity) {

        /**
         * A pin as received, which never refuses: a blank or malformed identity (see {@link Instance#isStateIdentity(String)}) reads as absent, so one bad
         * pin never makes a whole {@link State} unreadable (an unreadable heartbeat would make the node look down). Writers use
         * {@link #of(String, String, String)}.
         *
         * @param image the image string of the specification
         * @param digest the digest of the manifest
         * @param identity state identity of the application, or null
         */
        public ImagePin {

            identity = Instance.isStateIdentity(identity) ? identity : null;
        }

        /**
         * Compatibility: a pin without identity (a replica without identity, an older agent, or a cluster pin sent without it).
         *
         * @param image the image string of the specification
         * @param digest the digest of the manifest
         */
        public ImagePin(final String image, final String digest) {

            this(image, digest, null);
        }

        /**
         * A pin for the agent to report, checked: null or blank is a pin without identity, any other identity must be well-formed.
         *
         * @param image the image string of the specification
         * @param digest the digest of the manifest
         * @param identity state identity of the application the pin was resolved for, or null
         * @return the pin
         * @throws IllegalArgumentException when the identity is present and not a well-formed state identity
         */
        public static ImagePin of(final String image, final String digest, final String identity) {

            if (identity != null && !identity.isBlank() && !Instance.isStateIdentity(identity)) {
                throw new IllegalArgumentException("image pin: invalid state identity (at most " + Instance.STATE_IDENTITY_MAX_LENGTH
                        + " characters among a-z, 0-9, ':', '.', '_' and '-', starting with a-z or 0-9, other than legacy and legacy-*)");
            }
            return new ImagePin(image, digest, identity);
        }
    }

    /**
     * Storage nodes (addresses of the "store" service instances) and their access token (under WireGuard, only through the tunnel). The agent downloads the
     * {@code gluonify-rup:<sha256>} executables from the ready ones.
     *
     * <p>{@code expected} and {@code copies} are additive and absent from the JSON when null: an older agent ignores them, and a message of an older
     * control-plane reads with both null. Nothing is checked here: the agent decides what it accepts.
     *
     * @param urls     Ready storage nodes
     * @param token    Access token, or null
     * @param expected Every storage node of the cluster, ready or not, and those that left while their files are not yet proved to be elsewhere; null: the
     *                 control-plane does not know, the agent keeps its own memory
     * @param copies   Number of owners per application that {@link StoreNode#filled()} covers, or null
     */
    record Store(List<String> urls, String token, @JsonInclude(JsonInclude.Include.NON_NULL) List<StoreNode> expected,
                 @JsonInclude(JsonInclude.Include.NON_NULL) Integer copies) {

        /**
         * The ready nodes alone: {@code expected} and {@code copies} null.
         *
         * @param urls  Ready storage nodes
         * @param token Access token, or null
         */
        public Store(final List<String> urls, final String token) {

            this(urls, token, null, null);
        }
    }

    /**
     * A storage node the cluster expects (see {@link Store#expected()}).
     *
     * @param url    Current or last known address
     * @param rank   Name used to rank the owners of the complete cluster (the address of the node when the set was last proved); null: a newcomer, not ranked
     * @param filled True: what answers at {@code url} holds everything {@code rank} owns, which requires a rank; null reads as false
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record StoreNode(String url, String rank, Boolean filled) {}

    /** WireGuard mesh of the node: its address, the UDP port and its peers (the other nodes and the control-planes). */
    record Wg(String self, int port, List<WgPeer> peers) {}

    record WgPeer(String id, String publicKey, String endpoint, String overlay) {}

    /** status 200: tokens filled in; 501: gluonify-charm not configured; 503: gluonify-charm unreachable. */
    record Tokens(long id, int status, Map<String, AppTokensResponse.AppToken> tokens, String error) implements Msg {}

    /**
     * Reply to {@link ServiceTokensRequest}: application -> its tokens (empty list: no service covered; application absent: not placed on this
     * node or unknown). status 200: tokens filled in; 501: gluonify-charm not configured; 503: gluonify-charm unreachable; 403: refused (outside the encrypted tunnel).
     */
    record ServiceTokens(long id, int status, Map<String, List<ServiceToken>> tokens, String error, String policy) implements Msg {
        public ServiceTokens {
            tokens = tokens == null ? Map.of() : tokens;
        }

        /** Compatibility: without {@code policy}, the digest of the policy under which the tokens were issued (see {@link Desired#tokenPolicy()}). */
        public ServiceTokens(final long id, final int status, final Map<String, List<ServiceToken>> tokens, final String error) {
            this(id, status, tokens, error, null);
        }
    }

    /** Recognized bootstrap request: identifier, target role, expected distribution version and lowest manifest sequence accepted (anti-rollback). */
    record BootstrapAccepted(String request, String role, String release, long minSequence) implements Msg {}

    /** A task of the closed catalogue (see TaskCatalogue): a single type at a time; the agent revalidates everything and refuses what is not in the catalogue. */
    record TaskRun(String id, String type, Map<String, String> params, int timeoutSec) implements Msg {
        public TaskRun {
            params = params == null ? Map.of() : params;
        }
    }

    /** Cancels the current task (the agent stops the installer process). */
    record TaskCancel(String id) implements Msg {}

    /** End of bootstrap: ok = all the tasks succeeded; otherwise error says why. The installation agent then hands over (or stops). */
    record BootstrapDone(String request, boolean ok, String error) implements Msg {}

    /** Refusal; the connection is closed afterwards. 401: unknown identity (the node must re-enroll); 403: invalid token. */
    record Error(int code, String message) implements Msg {}
}
