package io.gluonify.plasma.fermion;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.util.List;
import java.util.Map;

/**
 * Protocol between an application node and gluonify-fermion (BPMN workflow and DMN rules engine), over WebSocket (text, JSON, field "t").
 * The node opens the connection then authenticates in its first message — never in the URL:
 * <ul>
 *   <li>node -> fermion: {@link Auth} (Charm token), then {@link Hello} (skills and workflows used), {@link Start} (submit a workflow),
 *       {@link Result} (a task is finished), {@link Progress} (a long task is still running, optionally with structured {@code data});</li>
 *   <li>fermion -> node: {@link Command} (run a task), {@link Cancel} (stop the task in progress), {@link Done} (a workflow this node started
 *       ended successfully), {@link Error} (workflow refused or abandoned, or connection refused).</li>
 * </ul>
 * {@code globalTransactionId} anchors an entire business transaction across a fan-out (a submission that becomes N documents, each with its own
 * {@code correlationId}): set at {@link Start} (by default the first {@code correlationId}) and inherited as is by all the branches.
 * <p>
 * {@link Done}, {@link Cancel}, {@link Progress#data()}, {@link Hello#capacity()}, {@link Hello#matrix()}, {@link SkillDescriptor#requires()}, {@link Command#taskId()},
 * {@link Done#executionId()}, {@link Error#executionId()}, {@link Error#code()} and the {@code taskId} echoed by {@link Result}, {@link Progress} and {@link Cancel} were added without
 * changing {@link #PROTOCOL}: every record ignores unknown fields, and a node that does not know a frame type logs a read error and goes on.
 *
 * @author David CABILLIC
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
@JsonSubTypes({
        @JsonSubTypes.Type(value = FermionMsg.Auth.class, name = "auth"),
        @JsonSubTypes.Type(value = FermionMsg.Hello.class, name = "hello"),
        @JsonSubTypes.Type(value = FermionMsg.Start.class, name = "start"),
        @JsonSubTypes.Type(value = FermionMsg.Command.class, name = "command"),
        @JsonSubTypes.Type(value = FermionMsg.Result.class, name = "result"),
        @JsonSubTypes.Type(value = FermionMsg.Progress.class, name = "progress"),
        @JsonSubTypes.Type(value = FermionMsg.Done.class, name = "done"),
        @JsonSubTypes.Type(value = FermionMsg.Cancel.class, name = "cancel"),
        @JsonSubTypes.Type(value = FermionMsg.Error.class, name = "error")
})
public sealed interface FermionMsg {
    /** Protocol version, announced in {@link Auth}. */
    int PROTOCOL = 1;

    /** First message from the node: Charm token (audience {@code gluonify-fermion}) and protocol version. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Auth(String token, int protocol) implements FermionMsg {
        public Auth(final String token) {
            this(token, PROTOCOL);
        }
    }

    /**
     * Announcement from the node, on connection then on every change: skills, workflows used, address of its OpenAPI and, optionally, its
     * {@link NodeCapacity} (slots and closed windows, extension E4; {@code null} or empty: placement by capability and round robin only) and the
     * gluonify-matrix bundle version it was built against ({@code matrix}: fermion loads that verified bundle when it is above its own,
     * {@code null}: no announcement).
     *
     * @param appId         application of the node
     * @param nodeId        node within the application
     * @param skills        skills the node runs
     * @param usedWorkflows workflows the node submits
     * @param openApiUrl    address of the node's OpenAPI, or {@code null}
     * @param capacity      slots and closed windows, or {@code null}
     * @param matrix        version of the gluonify-matrix bundle (default BPMN2/DMN models) the node was built against, or {@code null}
     * @author David CABILLIC
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Hello(String appId, String nodeId, List<SkillDescriptor> skills, List<WorkflowDescriptor> usedWorkflows, String openApiUrl,
                 NodeCapacity capacity, String matrix) implements FermionMsg {

        /**
         * Normalises the lists ({@code null} becomes empty), an empty capacity and a blank matrix version to {@code null}.
         *
         * @param appId         application of the node
         * @param nodeId        node within the application
         * @param skills        skills the node runs
         * @param usedWorkflows workflows the node submits
         * @param openApiUrl    address of the node's OpenAPI, or {@code null}
         * @param capacity      slots and closed windows, or {@code null}
         * @param matrix        version of the gluonify-matrix bundle the node was built against, or {@code null}
         */
        public Hello {

            skills = skills == null ? List.of() : skills;
            usedWorkflows = usedWorkflows == null ? List.of() : usedWorkflows;
            capacity = capacity == null || capacity.isEmpty() ? null : capacity;
            matrix = matrix == null || matrix.isBlank() ? null : matrix.strip();
        }

        /**
         * Announcement without a matrix version (the form of the nodes before the automatic schema updates).
         *
         * @param appId         application of the node
         * @param nodeId        node within the application
         * @param skills        skills the node runs
         * @param usedWorkflows workflows the node submits
         * @param openApiUrl    address of the node's OpenAPI, or {@code null}
         * @param capacity      slots and closed windows, or {@code null}
         */
        public Hello(final String appId, final String nodeId, final List<SkillDescriptor> skills, final List<WorkflowDescriptor> usedWorkflows,
                     final String openApiUrl, final NodeCapacity capacity) {

            this(appId, nodeId, skills, usedWorkflows, openApiUrl, capacity, null);
        }

        /**
         * Announcement without capacity (the form of the nodes before E4).
         *
         * @param appId         application of the node
         * @param nodeId        node within the application
         * @param skills        skills the node runs
         * @param usedWorkflows workflows the node submits
         * @param openApiUrl    address of the node's OpenAPI, or {@code null}
         */
        public Hello(final String appId, final String nodeId, final List<SkillDescriptor> skills, final List<WorkflowDescriptor> usedWorkflows,
                     final String openApiUrl) {

            this(appId, nodeId, skills, usedWorkflows, openApiUrl, null, null);
        }
    }

    /**
     * Submits a workflow. {@code organization} (optional) is the organization of the execution, set by the trusted node that submits
     * (Prism, Bup): fermion passes it to every task in place of any {@code organization} value of the payload.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Start(String workflow, String correlationId, String globalTransactionId, Map<String, Object> payload, String organization) implements FermionMsg {
        public Start {
            payload = payload == null ? Map.of() : payload;
        }

        public Start(final String workflow, final String correlationId, final String globalTransactionId, final Map<String, Object> payload) {
            this(workflow, correlationId, globalTransactionId, payload, null);
        }

        public Start(final String workflow, final String correlationId, final Map<String, Object> payload) {
            this(workflow, correlationId, null, payload, null);
        }
    }

    /**
     * Order to run a task: {@code action} is the skill name, {@code stepId} the identifier of the step in the workflow (id of the
     * BPMN node; optional). The same skill may appear several times in a workflow ({@code BUP_DEPLOY} in SBX then in QUA): the node
     * returns {@code stepId} as is in its {@link Result}. {@code taskId} (optional, opaque) names one entry of the engine into a step:
     * fermion keeps it across every resend of that entry (result deadline, a node that reconnects, a stuck task dispatched again)
     * and mints a new one when the engine enters a step again (advance, loop iteration, fork branch, call activity, multi-instance item),
     * when it retries a failed task and when an operator resumes a failed execution. A node that must not repeat a side effect
     * keys it on {@code taskId}, never on {@code correlationId} with {@code stepId}: a loop enters the same step of the same instance
     * again under the same pair. {@code taskId} is {@code null} from a fermion that does not send it: the node then behaves as before.
     *
     * @param correlationId       instance of the workflow
     * @param globalTransactionId business transaction, or {@code null}
     * @param action              skill of the task
     * @param payload             input variables (never {@code null})
     * @param stepId              step of the task, or {@code null}
     * @param taskId              entry of the engine into the step, or {@code null}
     * @author David CABILLIC
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Command(String correlationId, String globalTransactionId, String action, Map<String, Object> payload, String stepId,
                   String taskId) implements FermionMsg {

        /**
         * Normalises a {@code null} payload to empty.
         *
         * @param correlationId       instance of the workflow
         * @param globalTransactionId business transaction, or {@code null}
         * @param action              skill of the task
         * @param payload             input variables
         * @param stepId              step of the task, or {@code null}
         * @param taskId              entry of the engine into the step, or {@code null}
         */
        public Command {

            payload = payload == null ? Map.of() : payload;
        }

        /**
         * Order without a task entry (the form of the fermions before {@code taskId}).
         *
         * @param correlationId       instance of the workflow
         * @param globalTransactionId business transaction, or {@code null}
         * @param action              skill of the task
         * @param payload             input variables
         * @param stepId              step of the task, or {@code null}
         */
        public Command(final String correlationId, final String globalTransactionId, final String action, final Map<String, Object> payload,
                       final String stepId) {

            this(correlationId, globalTransactionId, action, payload, stepId, null);
        }

        /**
         * Order without step nor task entry.
         *
         * @param correlationId       instance of the workflow
         * @param globalTransactionId business transaction, or {@code null}
         * @param action              skill of the task
         * @param payload             input variables
         */
        public Command(final String correlationId, final String globalTransactionId, final String action, final Map<String, Object> payload) {

            this(correlationId, globalTransactionId, action, payload, null, null);
        }
    }

    /**
     * End of a task: success with a payload, or failure with a message and a machine-readable kind ({@code errorKind}).
     * {@code stepId} repeats that of the {@link Command} (optional: without it, fermion finds the step it entrusted to the node).
     * {@code taskId} (optional, since round 79) repeats {@link Command#taskId()}: fermion drops a result whose {@code taskId} names another entry
     * into the step than the one it waits for (a late answer of an entry the engine has left); {@code null} from a node that does not echo it,
     * and fermion then matches the result by {@code correlationId} and {@code stepId} as before.
     *
     * @param correlationId       instance of the task
     * @param globalTransactionId business transaction, or {@code null}
     * @param action              skill of the task
     * @param success             whether the task succeeded
     * @param error               why it failed (readable), or {@code null}
     * @param errorKind           machine-readable kind of the failure, or {@code null}
     * @param payload             output variables (never {@code null})
     * @param stepId              step of the task, or {@code null}
     * @param taskId              entry of the engine into the step the result answers, or {@code null}
     * @author David CABILLIC
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Result(String correlationId, String globalTransactionId, String action, boolean success, String error, String errorKind, Map<String, Object> payload,
                  String stepId, String taskId) implements FermionMsg {

        /**
         * Normalises a {@code null} payload to empty.
         *
         * @param correlationId       instance of the task
         * @param globalTransactionId business transaction, or {@code null}
         * @param action              skill of the task
         * @param success             whether the task succeeded
         * @param error               why it failed, or {@code null}
         * @param errorKind           kind of the failure, or {@code null}
         * @param payload             output variables
         * @param stepId              step of the task, or {@code null}
         * @param taskId              entry of the engine into the step, or {@code null}
         */
        public Result {

            payload = payload == null ? Map.of() : payload;
        }

        /**
         * Result without a task entry (the form of the nodes before {@code taskId}).
         *
         * @param correlationId       instance of the task
         * @param globalTransactionId business transaction, or {@code null}
         * @param action              skill of the task
         * @param success             whether the task succeeded
         * @param error               why it failed, or {@code null}
         * @param errorKind           kind of the failure, or {@code null}
         * @param payload             output variables
         * @param stepId              step of the task, or {@code null}
         */
        public Result(final String correlationId, final String globalTransactionId, final String action, final boolean success, final String error,
                      final String errorKind, final Map<String, Object> payload, final String stepId) {

            this(correlationId, globalTransactionId, action, success, error, errorKind, payload, stepId, null);
        }

        /**
         * Result without step nor task entry.
         *
         * @param correlationId       instance of the task
         * @param globalTransactionId business transaction, or {@code null}
         * @param action              skill of the task
         * @param success             whether the task succeeded
         * @param error               why it failed, or {@code null}
         * @param errorKind           kind of the failure, or {@code null}
         * @param payload             output variables
         */
        public Result(final String correlationId, final String globalTransactionId, final String action, final boolean success, final String error,
                      final String errorKind, final Map<String, Object> payload) {

            this(correlationId, globalTransactionId, action, success, error, errorKind, payload, null, null);
        }

        /**
         * Success without step nor task entry.
         *
         * @param correlationId instance of the task
         * @param action        skill of the task
         * @param payload       output variables
         * @return the result
         */
        public static Result ok(final String correlationId, final String action, final Map<String, Object> payload) {

            return new Result(correlationId, null, action, true, null, null, payload, null, null);
        }

        /**
         * Failure without step nor task entry.
         *
         * @param correlationId instance of the task
         * @param action        skill of the task
         * @param error         why it failed
         * @param errorKind     kind of the failure, or {@code null}
         * @return the result
         */
        public static Result failure(final String correlationId, final String action, final String error, final String errorKind) {

            return new Result(correlationId, null, action, false, error, errorKind, null, null, null);
        }

        /**
         * Success in response to {@code command}: repeats its transaction, its action, its {@code stepId} and its {@code taskId}.
         *
         * @param command the task that ended
         * @param payload output variables
         * @return the result
         */
        public static Result ok(final Command command, final Map<String, Object> payload) {

            return new Result(command.correlationId(), command.globalTransactionId(), command.action(), true, null, null, payload, command.stepId(),
                    command.taskId());
        }

        /**
         * Failure in response to {@code command}: repeats its transaction, its action, its {@code stepId} and its {@code taskId}.
         *
         * @param command   the task that failed
         * @param error     why it failed
         * @param errorKind kind of the failure, or {@code null}
         * @return the result
         */
        public static Result failure(final Command command, final String error, final String errorKind) {

            return new Result(command.correlationId(), command.globalTransactionId(), command.action(), false, error, errorKind, null, command.stepId(),
                    command.taskId());
        }

        /**
         * Acknowledgement of {@code cancel} for a task that does not run (or no longer runs) on the node: a failure of kind
         * {@link Cancel#INTERRUPTED} that repeats its step and its {@code taskId}.
         *
         * @param cancel the cancellation
         * @return the acknowledgement
         */
        public static Result interrupted(final Cancel cancel) {

            return new Result(cancel.correlationId(), null, cancel.action(), false, cancel.reason(), Cancel.INTERRUPTED, null, cancel.stepId(),
                    cancel.taskId());
        }
    }

    /**
     * Heartbeat of a task in progress (node -> fermion): the node is still working on the {@link Command} {@code correlationId} + {@code stepId}.
     * Fermion then pushes back the deadline beyond which it deems the node silent and resends the task; a node that never sends one remains
     * compatible (the deadline comes from the duration announced by the skill, {@link SkillDescriptor#expectedDuration()}, or from fermion's setting).
     * {@code message} is an optional free text (readable progress); {@code data} (optional, extension E2) is a structured event (phase, tool call,
     * cost so far) that fermion keeps in the execution's timeline, bounded in size and number. An earlier fermion ignores the frame (read error
     * logged); an earlier fermion that knows the frame ignores {@code data}. {@code taskId} (optional, since round 79) repeats
     * {@link Command#taskId()}: fermion ignores the heartbeat of an entry into the step it no longer waits for; {@code null} from a node that
     * does not echo it.
     *
     * @param correlationId       instance of the task
     * @param globalTransactionId business transaction, or {@code null}
     * @param action              skill of the task
     * @param stepId              step of the task, or {@code null}
     * @param message             free text, or {@code null}
     * @param data                structured event, or {@code null}
     * @param taskId              entry of the engine into the step, or {@code null}
     * @author David CABILLIC
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Progress(String correlationId, String globalTransactionId, String action, String stepId, String message,
                    Map<String, Object> data, String taskId) implements FermionMsg {

        /**
         * Normalises an empty {@code data} to {@code null}: a plain heartbeat carries none.
         *
         * @param correlationId       instance of the task
         * @param globalTransactionId business transaction, or {@code null}
         * @param action              skill of the task
         * @param stepId              step of the task, or {@code null}
         * @param message             free text, or {@code null}
         * @param data                structured event, or {@code null}
         * @param taskId              entry of the engine into the step, or {@code null}
         */
        public Progress {

            data = data == null || data.isEmpty() ? null : data;
        }

        /**
         * Progress without a task entry (the form of the nodes before {@code taskId}).
         *
         * @param correlationId       instance of the task
         * @param globalTransactionId business transaction, or {@code null}
         * @param action              skill of the task
         * @param stepId              step of the task, or {@code null}
         * @param message             free text, or {@code null}
         * @param data                structured event, or {@code null}
         */
        public Progress(final String correlationId, final String globalTransactionId, final String action, final String stepId, final String message,
                        final Map<String, Object> data) {

            this(correlationId, globalTransactionId, action, stepId, message, data, null);
        }

        /**
         * Heartbeat without structured data nor task entry (the form before E2).
         *
         * @param correlationId       instance of the task
         * @param globalTransactionId business transaction, or {@code null}
         * @param action              skill of the task
         * @param stepId              step of the task, or {@code null}
         * @param message             free text, or {@code null}
         */
        public Progress(final String correlationId, final String globalTransactionId, final String action, final String stepId, final String message) {

            this(correlationId, globalTransactionId, action, stepId, message, null, null);
        }

        /**
         * Heartbeat in response to {@code command}: repeats its transaction, its action, its {@code stepId} and its {@code taskId}.
         *
         * @param command the task in progress
         * @param message free text, or {@code null}
         * @return the heartbeat
         */
        public static Progress of(final Command command, final String message) {

            return of(command, message, null);
        }

        /**
         * Structured progress event in response to {@code command}: repeats its transaction, its action, its {@code stepId} and its {@code taskId}.
         *
         * @param command the task in progress
         * @param message free text, or {@code null}
         * @param data    structured event, or {@code null}
         * @return the progress frame
         */
        public static Progress of(final Command command, final String message, final Map<String, Object> data) {

            return new Progress(command.correlationId(), command.globalTransactionId(), command.action(), command.stepId(), message, data,
                    command.taskId());
        }
    }

    /**
     * Successful end of a workflow (fermion -> the node that submitted it with {@link Start}, when it is online; extension E1): the symmetric of
     * the {@link Error} sent on an abandon. {@code payload} is the final state of the instance. {@code executionId} (optional, opaque) names
     * one run of the execution: fermion mints it at the execution's start and at every resume, and sends the same value in every report of
     * that run, so that a repeated report can be told from the end of a resumed run; {@code null} from a fermion that does not send it.
     *
     * @param correlationId       the instance, as given in {@link Start}
     * @param globalTransactionId business transaction, or {@code null}
     * @param workflow            the workflow that ended
     * @param payload             final variables of the instance (never {@code null})
     * @param executionId         run of the execution, or {@code null}
     * @author David CABILLIC
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Done(String correlationId, String globalTransactionId, String workflow, Map<String, Object> payload, String executionId) implements FermionMsg {

        /**
         * Normalises a {@code null} payload to empty.
         *
         * @param correlationId       the instance
         * @param globalTransactionId business transaction, or {@code null}
         * @param workflow            the workflow that ended
         * @param payload             final variables of the instance
         * @param executionId         run of the execution, or {@code null}
         */
        public Done {

            payload = payload == null ? Map.of() : payload;
        }

        /**
         * End without a run identifier (the form of the fermions before {@code executionId}).
         *
         * @param correlationId       the instance
         * @param globalTransactionId business transaction, or {@code null}
         * @param workflow            the workflow that ended
         * @param payload             final variables of the instance
         */
        public Done(final String correlationId, final String globalTransactionId, final String workflow, final Map<String, Object> payload) {

            this(correlationId, globalTransactionId, workflow, payload, null);
        }
    }

    /**
     * Order to stop the task in progress (fermion -> the node the task is assigned to; extension E3): sent when the execution is deleted,
     * abandoned or interrupted. The node stops as soon as it can and answers with a {@link Result} failure of kind {@link #INTERRUPTED}, which
     * fermion takes as the step's terminal state without resending it. {@code resumable} says that the work may be resumed later (a kill
     * switch), so the node keeps its checkpoint. {@code taskId} (optional, since round 79) names the entry of the engine into the step to stop
     * ({@link Command#taskId()}): the node stops that entry only, never another entry of the same step of the same instance, and its
     * acknowledgement repeats it; {@code null} from a fermion that does not send it: the node finds the task by {@code correlationId} and
     * {@code stepId} as before.
     *
     * @param correlationId the instance of the task
     * @param stepId        the step of the task, or {@code null}
     * @param action        the skill of the task
     * @param reason        why the task is stopped (readable)
     * @param resumable     whether the node should keep what it needs to resume
     * @param taskId        the entry of the engine into the step to stop, or {@code null}
     * @author David CABILLIC
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Cancel(String correlationId, String stepId, String action, String reason, boolean resumable, String taskId) implements FermionMsg {

        /** {@code errorKind} of the {@link Result} that acknowledges a cancelled task. */
        public static final String INTERRUPTED = "interrupted";

        /**
         * Cancellation without a task entry (the form of the fermions before {@code taskId}).
         *
         * @param correlationId the instance of the task
         * @param stepId        the step of the task, or {@code null}
         * @param action        the skill of the task
         * @param reason        why the task is stopped
         * @param resumable     whether the node should keep what it needs to resume
         */
        public Cancel(final String correlationId, final String stepId, final String action, final String reason, final boolean resumable) {

            this(correlationId, stepId, action, reason, resumable, null);
        }
    }

    /**
     * Refusal: connection (invalid token, unknown protocol) or workflow (missing, inactive, abandoned). {@code correlationId} is empty for a
     * connection refusal. {@code executionId} (optional) names the run of the execution the report belongs to, as in {@link Done}; {@code null}
     * for a connection refusal and from a fermion that does not send it. {@code code} (optional) is only on the frame that ends a connection:
     * {@code SIGN_IN_REFUSED} when it was never signed in, so that nothing sent on it was applied, {@code CONNECTION_ENDED} when it had been, so that
     * what was sent may have been. {@code null} (an earlier fermion) or another value says neither: never read it as a refusal.
     *
     * @param correlationId the instance, or {@code null} for a connection refusal
     * @param message       why (readable)
     * @param executionId   run of the execution, or {@code null}
     * @param code          how the connection ends, or {@code null}
     * @author David CABILLIC
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Error(String correlationId, String message, String executionId, String code) implements FermionMsg {

        /**
         * Refusal without a code (the form of the fermions before {@code code}, and of every error about an execution).
         *
         * @param correlationId the instance, or {@code null} for a connection refusal
         * @param message       why (readable)
         * @param executionId   run of the execution, or {@code null}
         */
        public Error(final String correlationId, final String message, final String executionId) {

            this(correlationId, message, executionId, null);
        }

        /**
         * Refusal without a run identifier (the form of the fermions before {@code executionId}).
         *
         * @param correlationId the instance, or {@code null} for a connection refusal
         * @param message       why (readable)
         */
        public Error(final String correlationId, final String message) {

            this(correlationId, message, null, null);
        }
    }
}
