# gluonify-plasma-fermion-client

WebSocket client for **gluonify-fermion** (BPMN workflow and DMN rule engine) for the platform's Quarkus applications. A node can submit workflows (`startWorkflow`), run tasks (`SkillHandler` beans), or both. Protocol: `io.gluonify.plasma.fermion.FermionMsg` (SDK).

```xml
<dependency>
  <groupId>io.gluonify.plasma</groupId>
  <artifactId>gluonify-plasma-fermion-client</artifactId>
</dependency>
```

## Configuration

| Property | Default | Role |
|---|---|---|
| `gluonify.fermion.client.url` | `${GLUONIFY_SERVICE_FERMION_URL:}` | fermion URL; empty = resolved by `GluonifyServices` (if `discover`), otherwise the client is inactive; plaintext `http`/`ws` is accepted only toward a loopback, private or link-local address (the internal network, `FermionTransport`), any other plaintext URL leaves the client inactive (`fermion-client=insecure-url`) |
| `gluonify.fermion.client.discover` | `true` | without `url`, look for fermion through `GluonifyServices.optional("fermion")` (override, platform, developer workstation after `gluonify login`), once; `false`: inactive without `url` |
| `gluonify.fermion.client.enabled` | `true` | `false` disables the client |
| `gluonify.fermion.client.app-id` | `quarkus.application.name` | application identifier |
| `gluonify.fermion.client.node-id` | `${GLUONIFY_REPLICA:0}` | replica identifier; the path is `/ws/fermion/<app-id>-<node-id>` |
| `gluonify.fermion.client.self-url` | `${GLUONIFY_SELF_URL:}` | announced with `/q/openapi` in `Hello` |
| `gluonify.fermion.client.queue-size` | `100` | `Start` messages kept during a disconnection |
| `gluonify.fermion.client.result-queue-size` | `100` | task `Result`s kept while disconnected (tasks that ended during an outage), replayed after the next `Hello`; past it the oldest is dropped (WARN `fermion-client=result-dropped`, `FermionClient#droppedResultCount()`) and fermion sends that task again, which runs again; `0`: none kept |
| `gluonify.fermion.client.result-queue-bytes` | `16M` | total UTF-8 size of those results (about the heap they hold for JSON text, at most twice for non-Latin-1 text); past it the oldest is dropped, a single result larger than it is dropped at once; a dropped result makes fermion send the task again, and it runs again |
| `gluonify.fermion.client.send-timeout` | `30s` | bound on one send made under the client's lock (`Auth`, `Hello`, `Start`, results, replays); a heartbeat or event waits at most the smaller of this and 5 s; a stalled connection then fails the send instead of blocking the client |
| `gluonify.fermion.client.reconnect-interval` | `10s` | ping and reconnection period |
| `gluonify.fermion.client.heartbeat-interval` | `60s` | period of the heartbeat (`progress`) sent while a handler is running (the first one is sent after one period: a short task sends none); `0s` disables the periodic one (the heartbeat right after a `Hello` and the answer to a resent command stay) |
| `gluonify.fermion.client.capacity.slots.<name>` | none | concurrent tasks per resource name (`heavy=1`, `claude=3`), announced in `Hello`; a skill holds them through `SkillHandler#requires()` |
| `gluonify.fermion.client.capacity.closed` | none | comma-separated windows without new tasks, `[DAYS ]HH:mm-HH:mm` (`23:30-07:00`, `MON 00:00-06:00`) |
| `gluonify.fermion.client.capacity.zone` | `Europe/Paris` | time zone of the windows |
| `gluonify.fermion.client.matrix` | `${gluonify.matrix.version:}` | gluonify-matrix bundle version announced in `Hello.matrix` (the component filters `gluonify.matrix.version=@gluonify.matrix.version@` into its `application.properties`); only a release version `x.y.z` (one to four digits each) is announced, in its canonical form (`01.2.3` as `1.2.3`); blank: nothing; an unfiltered placeholder (quarkus:dev, an IDE): nothing, one INFO line at start-up; any other value (`1.2`, `1.2.3-rc1`, a range): nothing, one WARN line; never a failed start (`MatrixVersion`) |

Add to the application (large messages are fragmented):

```properties
quarkus.websockets-next.client.max-frame-size=4194304
quarkus.websockets-next.client.max-message-size=83886080
```

**No bean to write for the token**: without an application `FermionTokenProvider`, the module produces `FermionTokenProvider.gluonify()` (`@Reserve` bean, class `GluonifyTokenProducer`): the token resolved by `GluonifyServices` on each connection, that is the application token on the platform (`"uses": ["fermion"]`) and the developer token (`gluonify login`, renewed) on the workstation. An application `FermionTokenProvider` bean (Charm token with audience `gluonify-fermion`) replaces it: the token goes in the first `Auth` frame, never in the URL, then comes the `Hello` (skills, workflows used, OpenAPI). With `"uses": ["fermion"]` in the appspec, the platform provides this token (subject `app:<name>`, role `gluonify:fermion:user`, renewed by the node agent) (file from `GLUONIFY_FERMION_TOKEN_FILE`, re-read on each connection), which the default provider already reads; `FermionTokenProvider.platform()` is its strict version (variable absent: `IllegalStateException`).

## Handler example

```java
@ApplicationScoped
public class StoreDocument implements SkillHandler {
    public String action() { return "DOC_STORE"; }
    public List<SkillParam> inputs() { return List.of(SkillParam.of("uuid", "STRING")); }
    public List<SkillParam> outputs() { return List.of(SkillParam.of("size", "LONG")); }
    public List<Translation> descriptions() {   // all five languages, or none
        return SkillHandler.translations("Store a document", "Archive un document", "Archiva un documento", "Archivia un documento", "Archiviert ein Dokument");
    }
    public Map<String, Object> handle(TaskContext ctx) {
        String uuid = ctx.getString("uuid");     // SkillFailureException MISSING_PARAMETER if absent
        if (!storage.up()) throw new SkillFailureException("STORAGE_UNAVAILABLE", "storage is down");
        return Map.of("size", storage.put(uuid));
    }
}
```

`TaskContext`: `getString`, `getLong`, `getBoolean`, `getMap`, `getList(key, type)`, `get(key, type)`, `optional(key, type)`, `has`. Handlers run off the event thread, **in parallel** (`InboundProcessingMode.CONCURRENT`): a long task (native build, waiting for a human decision) does not delay the node's other commands, and each `Result` is sent as soon as its task ends (fermion matches them by `correlationId`). A handler must therefore be safe under concurrent access.
It also carries `stepId()` (the BPMN step, since the same skill can be used twice in a workflow; the `Result` returns it by itself) and `organization()` (the organization of the execution, set by fermion). `taskId()` (since round 68; `null` from an older fermion) names one entry of the engine into the step: fermion keeps it when it resends that entry (a node that reconnects, a missed result deadline) and mints a new one when the step is entered again (a loop, a fork branch, a multi-instance item, the automatic retry of a failed task, an operator's resume). It is the idempotency key of a side effect that must happen once per entry; a retry after a failure is another entry, with another id; `correlationId` with `stepId` is not, since a loop enters the same step of the same instance again. `startWorkflow(workflow, correlationId, globalTransactionId, payload, organization)` sets the organization of the execution (platform nodes).

## Behavior

- Structured progress: `TaskContext.progress(Map)` sends a `Progress` with `data` (phase, tool call, cost so far; never a secret); fermion keeps it in the execution's timeline, bounded, and counts it as a heartbeat. An empty map is not sent.
- Cancellation: fermion sends `Cancel` when the execution is deleted, abandoned or interrupted; the running handler's `onCancel(context, cancel)` is called on another thread and should make `handle` throw `SkillFailureException(FermionMsg.Cancel.INTERRUPTED, …)` (keep a checkpoint when `cancel.resumable()`). The default `onCancel` does nothing. A `Cancel` for a task that does not run on this node is acknowledged at once with a failure of kind `interrupted`.
- Task entry echo (since round 79): every `Result` and `Progress` (heartbeats and `TaskContext.progress` events) repeats the command's `taskId`. A running task is known by its `taskId` when the command carries one, else by `correlationId` and `stepId`: a `Cancel` with a `taskId` stops that entry only (a task started without `taskId` is then found by its step, never a task of another entry) and its not-running acknowledgement repeats the `taskId`; a `Cancel` without `taskId` (an older fermion) finds the first task of the step, or of the instance when it names no step. Code that writes its own frames instead of returning from `handle` builds them with `TaskContext.ok(payload)` and `TaskContext.failure(error, errorKind)`, which repeat the task's ids, `taskId` included.
- End of a submitted workflow: `client.onWorkflowDone((correlationId, payload) -> …)` receives fermion's `Done` frame (final variables); `onWorkflowError` the refusals and abandons. One callback each, the last one wins. `onWorkflowDoneMessage(done -> …)` and `onWorkflowErrorMessage(error -> …)` (round 68) receive the whole frame, whose `executionId` names the run of the execution (minted by fermion at the start and at every resume; `null` from an older fermion): a repeated report carries the same value, the end of a resumed run a new one. They are independent of the former callbacks: both are called when both are set.
- Heartbeat: while a handler runs, a `Progress` (`correlationId`, `action`, `stepId`) is sent every `heartbeat-interval`; fermion does not resend a task whose node is beating. `SkillHandler.expectedDuration()` (optional, announced in `Hello` in ISO-8601) covers what the heartbeat cannot see, for example a multi-day human validation that the node keeps outside the handler.

- Reconnection: a scheduled task that pings (5 s) and reconnects; a NEW connector per attempt (a reused connector accumulates headers until HTTP 431).
- A task that spans a reconnection (since round 81): everything a running task sends (heartbeats, `TaskContext.progress` events, its `Result`) goes through the connection the client holds at that moment, never the one its command came on. After each `Hello` the client sends, in this order: the `Result`s of the tasks that ended during the outage (bounded queue, `result-queue-size` and `result-queue-bytes`, oldest first, each with its `taskId`), the queued `Start`s, then one heartbeat per task still running, so that fermion keeps those tasks here instead of sending them again. Heartbeats and events are not queued (one heartbeat per running task after the `Hello` carries the latest state); an event sent while disconnected is dropped. Results go out under the outbox's own lock, after any result still queued (in order); a replay that fails leaves the rest queued and the next successful ping sends it; when a result fails there too, on a connection fermion had accepted, the client closes that connection and opens another at the next `reconnect-interval`. A result whose own send fails on ten connections in a row that fermion had accepted is given up (WARN `result-given-up`, with its `taskId`), so that it does not hold the others back; a connection fermion said nothing on does not count, since its token may be refused. Nothing answers an accepted `auth`, so the client cannot know at once that a connection is refused (its token): the results sent before fermion says anything on a connection are kept (100, 4 MiB at most, past that the oldest is taken for delivered), and after a refusal they wait again, in their order, for the next connection (since round 91; before, they counted as delivered, and the handler of a failed one ran again). Fermion says the same when it closes, after an error, a connection it had accepted: a result it took may then arrive twice, and it drops the second by its `taskId`. A refusal read only after the next connection opened comes too late: each result lost with it (a failure, or a success without `taskId`) is named by a WARN `result-lost`. The refusal is an `Error` without `correlationId`, the first thing fermion says on the connection; the client then closes the connection too, so always give `startWorkflow` a `correlationId`: the error of one with `null` may cost a reconnection. A result dropped from the queue (full, or larger than `result-queue-bytes`) never reaches fermion: the task stops beating, fermion sends it again after its reconnection window or result deadline, and **the handler runs a second time**. At shutdown a result is still sent while the connection is open, and dropped with a WARN otherwise; the results still queued are counted (`fermion-client=shutdown ... results=N not delivered`). `FermionClient#queuedResultCount()` and `#droppedResultCount()` expose the queue.
- Resend or retry (since round 81): fermion keeps a `taskId` when it sends the same entry again (reconnection, missed deadline); an automatic retry after a failure has a new one (since gluonify-fermion ffe90bd, 2026-12-21), so it is an unknown entry here and runs. An earlier fermion kept the id for a retry too, and the client still works with it. What it does with a command, by what it knows of the entry: running here: a resend, answered by one heartbeat and not started again; succeeded here (its result waiting in the queue, or sent and remembered: the last 100 successes, 4 MiB at most, oldest forgotten first, a larger one not remembered): a resend, answered by that same result frame (fermion drops a duplicate result), the handler does not run; failed here, or unknown: run. A failed task leaves the running set before its result goes out, so a retry under the same id (an earlier fermion) that follows at once is not taken for a resend. A resend of a failure that fermion never received runs the task again (as the retry would have). A failure that reached fermion although its send timed out here is replayed: fermion drops it, since it names an entry it has left; only an earlier fermion may take it for the failure of the retry already sent. A command without `taskId` (an older fermion) cannot be told from a new entry and runs. A `Cancel` for a task whose result is known here forgets it (queued or remembered) and is acknowledged as for a task that does not run here.
- Bounded sends: every send made while the client holds a lock (`Auth`, `Hello`, `Start`, `announceUsage`, results, replays, the heartbeats after the `Hello`) waits at most `send-timeout` (30 s), and a heartbeat or event at most 5 s (one thread beats for every task): a connection whose peer stops reading fails the send (the result or `Start` stays queued) instead of holding the reconnection, the other tasks and the stop back. At shutdown the connection is closed before the client's lock is taken, so a send stalled under it fails at once. The wire contract (`FermionMsg`) is unchanged.
- Shutdown: on Quarkus's `ShutdownEvent` the client closes its connection (bounded wait of 5 s) while Vert.x still runs, then neither connects nor reconnects; the `Start` messages still queued are not replayed (`fermion-client=shutdown ... pending=N not submitted`, WARN). Left open, the channel was closed by Vert.x after its executors had stopped (`RejectedExecutionException: Executor is being shut down` logged at each redeployment).
- `startWorkflow(workflow, correlationId, [globalTransactionId], payload)`: during a disconnection, the `Start` goes into a bounded queue, replayed in order after `Auth` and `Hello`. Queue full: `FermionQueueFullException`. Inactive client: `FermionClientException`.
- `announceUsage()` re-announces skills and workflows (`WorkflowUsage`); `onWorkflowError((correlationId, message) -> …)` receives refusals; `isConnected()`.
- Native: the SDK types are in `Reflection.java`; no static `HttpClient` or `Random`.

Tests: `mvn clean verify` (fake WebSocket server in the tests, no external service).
