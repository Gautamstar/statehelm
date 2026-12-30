# Architecture

Statehelm is an ASL-compatible and AWS Step Functions API-compatible workflow engine backed by PostgreSQL 16. All workflow state, execution history, join barriers, timers, and task tokens live in PostgreSQL; there is no external broker or cache. Any number of stateless application replicas can serve RPC requests and execute workflow steps against the same database.

## System overview

```mermaid
flowchart LR
    Clients["Clients (boto3 and other SDKs, Studio UI)"]
    subgraph App["statehelm-app (Spring Boot 3.4, Java 21)"]
        API["statehelm-api\nSfnRpcController, SigV4AuthFilter,\nPostgresSfnRpcHandler, ExecutionEventsSseController"]
        Adapter["EngineExecutionCommands"]
        Engine["statehelm-engine\nExecutionEngine, StepRunner, StateExecutor,\nTransitionService, LeaseReaper & Sweepers"]
        ASL["statehelm-asl\nAslCompiler, JsonPathEvaluator,\nChoiceEvaluator, RetryPolicy"]
        Targets["statehelm-targets\nTaskInvokerRouter, HttpTaskInvoker,\nSsrfGuard, SqsTaskInvoker"]
    end
    PG[("PostgreSQL 16\n9 tables (V1, V2)")]
    Ext["HTTP / SQS Targets"]

    Clients -- "POST / (AWS JSON 1.0)" --> API
    Clients -- "GET /api/executions/{arn}/events (SSE)" --> API
    API -- "Reads & CRUD (JdbcClient)" --> PG
    API -- "Write RPCs (ExecutionCommands)" --> Adapter
    Adapter --> Engine
    Engine -- "SKIP LOCKED claim, transitions, events" --> PG
    Engine --> ASL
    Engine --> Targets
    Targets -- "Virtual-thread I/O + DNS SSRF check" --> Ext
```

## Module boundaries

The Maven reactor (`pom.xml`) is split into six Java modules plus the React frontend in `ui/`. Dependencies flow strictly downward so protocol, language, execution, and I/O layers stay decoupled:

| Module | Package(s) | Responsibility | Compile dependencies |
| :--- | :--- | :--- | :--- |
| `statehelm-core` | `dev.statehelm.core.asl`, `.api`, `.error` | Sealed `AslState` AST (`TaskState`, `PassState`, `ChoiceState`, `WaitState`, `ParallelState`, `MapState`, `SucceedState`, `FailState`), `StateMachineDefinition`, `AslContext`, `SfnAction`, `SfnRpcHandler`, `AslDefinitionCompiler`, AWS/ASL error types, and the Flyway migrations (`V1__init.sql`, `V2__resource_tags.sql`). | `jackson-databind`, `jackson-datatype-jsr310`, `slf4j-api`. No Spring Web, no Jayway JsonPath, no HTTP client. |
| `statehelm-asl` | `dev.statehelm.asl` | `AslParser`, `AslValidator`, `AslCompiler`, `JsonPathEvaluator`, `IntrinsicEvaluator` (`States.Format`, `UUID`, `Array`, `JsonToString`, `StringToJson`, `MathAdd`), `PayloadTemplateEvaluator`, `ChoiceEvaluator`, `RetryPolicy`, and in-memory `AslInterpreter`. | `statehelm-core`, `com.jayway.jsonpath:json-path`. |
| `statehelm-targets` | `dev.statehelm.targets` | `TaskInvoker` SPI, `InvocationRequest`, `InvocationResult`, `TaskInvokerRouter`, `HttpTaskInvoker`, `SsrfGuard`, `DemoTargetPolicy`, `SqsTaskInvoker`, `SqsPort`, `TaskPayloads`. | `statehelm-core`, Apache `httpclient5`. |
| `statehelm-engine` | `dev.statehelm.engine` | `ExecutionEngine`, `EngineConfig`, `EngineListener`, `StepClaimRepository`, `StepRunner`, `StateExecutor`, `TransitionService`, `StepRepository`, `EventWriter`, `TaskTokenRepository`, `ExecutionTerminator`, `LeaseReaper`, `TokenTimeoutSweeper`, `ExecutionTimeoutSweeper`. | `statehelm-core`, `statehelm-asl`, `statehelm-targets`, `spring-jdbc`, `slf4j-api`. Does not depend on `statehelm-api`. |
| `statehelm-api` | `dev.statehelm.api`, `.store`, `.events`, `.demo` | `POST /` AWS JSON 1.0 controller (`SfnRpcController`), `SigV4AuthFilter`, `SigV4Verifier`, `PostgresSfnRpcHandler`, `StateMachineStore`, `ExecutionStore`, `DeletingStateMachineFinalizer`, `ExecutionEventsSseController`, `ExecutionEventStream`, and demo guards. | `statehelm-core`, `spring-boot-starter-web`, `spring-boot-starter-actuator`, `spring-jdbc`, `micrometer-registry-prometheus`. Does not depend on `statehelm-engine` or `statehelm-targets`. |
| `statehelm-app` | `dev.statehelm.app` | Executable Spring Boot JAR (`StatehelmApplication`) wiring all five modules (`StatehelmEngineConfig`, `StatehelmAppConfig`, `StatehelmSqsConfig`, `EngineMetrics`, `StepCountSampler`, `EngineDrainLifecycle`, `AwsSqsPort`, `EngineExecutionCommands`, `DemoConfig`, `DemoSeeder`, `StudioController`) and serving built `ui/` assets. | All five modules, Flyway, PostgreSQL JDBC driver, AWS SDK SQS (`url-connection-client`). |

`statehelm-api` and `statehelm-engine` communicate across a narrow port: `ExecutionCommands` (defined in `statehelm-api`) is implemented by `EngineExecutionCommands` in `statehelm-app`, which delegates to `ExecutionEngine` and translates `EngineException` codes to `AwsStepFunctionsException`.

## Request path: StartExecution to SUCCEEDED

1. **Ingress and auth:** A client sends `POST /` with `Content-Type: application/x-amz-json-1.0` and `X-Amz-Target: AWSStepFunctions.StartExecution`. If demo mode is active, `DemoRequestFilter` resolves the client key and attaches it to the request. `SigV4AuthFilter` enforces the request body size limit via `BoundedCachedBodyRequestWrapper` and verifies the AWS SigV4 signature via `SigV4Verifier` (unless `statehelm.auth.mode=DEV_BYPASS`).
2. **RPC dispatch:** `SfnRpcController.invokeRpc` maps `X-Amz-Target` to `SfnAction.START_EXECUTION`, parses the JSON object body, and calls `SfnRpcHandler.handle` (`PostgresSfnRpcHandler`, decorated by `DemoRpcGuard` when demo mode is enabled).
3. **API validation:** `ExecutionStore.start` validates the state machine ARN via `ArnSupport`, loads the state machine via `StateMachineStore.find`, rejects `DELETING` machines, validates that the input is a JSON object, derives the execution ARN, checks for an existing execution with the same name, and calls `ExecutionCommands.startExecution`.
4. **Execution creation:** `EngineExecutionCommands.startExecution` calls `ExecutionEngine.startExecution`, passing the validated `revisionId` and `executionArn` so a concurrent `UpdateStateMachine` cannot swap the definition mid-start. In a single database transaction (`ExecutionEngine.insertExecution`), the engine inserts the `executions` row (`status = 'RUNNING'`), appends `ExecutionStarted` (`event_id = 1`) through `EventWriter.append`, and inserts the root `PENDING` job into `step_jobs` for the definition's `StartAt` state via `StepRepository.insertJob`. The HTTP call returns `{executionArn, startDate}` immediately.
5. **Step claiming:** On any running replica, `StepRunner.pollLoop` calls `StepClaimRepository.claim`. A single CTE statement selects due `PENDING` rows for `RUNNING` executions with `FOR UPDATE OF j SKIP LOCKED`, sets `status = 'IN_FLIGHT'`, sets `lease_until = NOW() + lease`, records the claiming instance identifier, and increments `attempt`.
6. **Concurrent dispatch:** `StepRunner.dispatch` bounds claim size by `permits.availablePermits()` on a `Semaphore` sized to `EngineConfig.maxConcurrentSteps` (default 200), acquires a permit per claimed job, and submits `StepRunner.process` to `Executors.newVirtualThreadPerTaskExecutor()`.
7. **State evaluation (outside a transaction):** `StepRunner.process` loads the `StepContext` via `StepRepository.load` (verifying `attempt`), checks the poison-step guard (`attempt - baseAttempt > maxStepClaims`, default 10), and calls `StateExecutor.execute`. `StateExecutor` evaluates the state using `statehelm-asl` (`JsonPathEvaluator`, `PayloadTemplateEvaluator`, `ChoiceEvaluator`, `RetryPolicy`). For a `TaskState`, it extends the step lease via `StepRepository.extendLease` by the task's `TimeoutSeconds` (or `defaultTaskTimeout`, default 60 s) and runs `TaskInvoker.invoke` (`TaskInvokerRouter` to `HttpTaskInvoker` or `SqsTaskInvoker`) on a virtual thread bounded by the task timeout.
8. **Atomic transition:** `TransitionService.apply` commits the returned `Outcome` in one database transaction. It locks the `executions` row (`SELECT status FROM executions WHERE arn = :a FOR UPDATE`), appends `<Type>StateEntered` (if not already entered on a prior wait/retry/fork visit), marks the current `step_jobs` row `DONE` (guarded by `WHERE id = :id AND status = :st AND attempt = :att`), appends `<Type>StateExited`, and inserts the next `PENDING` job via `StepRepository.insertNext`. If ownership was lost (lease expired and re-claimed), `requireOwned` throws `StaleStepException` and rolls the transaction back.
9. **Completion:** When a terminal state (`SucceedState` or a state with `End: true` at root scope, `barrierId == null`) returns `Outcome.End`, `TransitionService.end` marks the step `DONE`, appends `<Type>StateExited`, updates `executions` to `status = 'SUCCEEDED'`, `output_json`, and `stopped_at = NOW()`, and appends `ExecutionSucceeded`.

For `StartSyncExecution` (EXPRESS state machines), `EngineExecutionCommands.startSyncExecution` starts the execution the same way and then calls `ExecutionEngine.awaitCompletion`, which polls the `executions` row every 20 ms on the calling virtual thread up to the machine's `TimeoutSeconds` (or 5 minutes) and calls `ExecutionTimeoutSweeper.forceTimeOut` if the bound expires.

## Data model

The schema lives in `statehelm-core/src/main/resources/db/migration/V1__init.sql` and defines eight tables, and `V2__resource_tags.sql` adds a ninth, `resource_tags`:

- **`state_machines`**: State machine metadata (`arn` PK, unique `name`, `definition_json`, `role_arn`, `type` in `STANDARD`/`EXPRESS`, `status` in `ACTIVE`/`DELETING`, `current_revision_id` FK to `state_machine_revisions`).
- **`state_machine_revisions`**: Immutable snapshots of `definition_json` (`revision_id` UUID PK, `state_machine_arn` FK `ON DELETE RESTRICT`). Every execution pins a `revision_id` at start so `UpdateStateMachine` never mutates in-flight executions.
- **`executions`**: One row per execution (`arn` PK, `state_machine_arn`, `revision_id`, `status` in `RUNNING`/`SUCCEEDED`/`FAILED`/`TIMED_OUT`/`ABORTED`, `input_json`, `output_json`, `error`, `cause`, `next_event_id`, `started_at`, `stopped_at`, unique `(state_machine_arn, name)`).
- **`execution_events`**: Append-only execution history (`id` BIGSERIAL PK, `execution_arn` FK `ON DELETE CASCADE`, `event_id`, `previous_event_id`, `type`, `details_json`, `timestamp`, unique `(execution_arn, event_id)`). `EventWriter` allocates `event_id` by bumping `executions.next_event_id` with `UPDATE ... RETURNING`, keeping IDs dense and ordered under concurrent branch writers. `details_json` keeps payloads as plain JSON and names the state on failures; `HistoryEventShape` in `statehelm-api` converts each row to the AWS `HistoryEvent` shape when it is read (shared `stateEnteredEventDetails` / `stateExitedEventDetails`, payloads as JSON strings, `ParallelFailed` / `MapFailed` as `ParallelStateFailed` / `MapStateFailed`).
- **`join_barriers`**: Coordination row for each `Parallel` or `Map` invocation (`id` UUID PK, `execution_arn`, `parent_state_name`, `next_state_name`, `remaining_count`, `status` in `OPEN`/`COMPLETED`/`FAILED`).
- **`join_barrier_results`**: Ordered branch outputs (`(barrier_id, branch_index)` PK, `result_json`).
- **`step_jobs`**: The durable work table (`id` UUID PK, `execution_arn`, `branch_id`, `barrier_id`, `branch_index`, `state_name`, `input_json`, `retry_state`, `context_json`, `status` in `PENDING`/`IN_FLIGHT`/`WAITING_TOKEN`/`DONE`, `available_at`, `lease_until`, `attempt`, and an instance owner identifier column). Schema checks enforce `(barrier_id IS NULL) = (branch_index IS NULL)` and `status <> 'IN_FLIGHT' OR lease_until IS NOT NULL`. Partial indexes cover `PENDING` jobs by `available_at` (`idx_step_jobs_pending`) and `IN_FLIGHT` jobs by `lease_until` (`idx_step_jobs_inflight_lease`).
- **`task_tokens`**: Pending and resolved `.waitForTaskToken` callbacks (`token` PK, `step_job_id` FK, `execution_arn` FK, `heartbeat_deadline`, `timeout_deadline`, `status` in `PENDING`/`SUCCEEDED`/`FAILED`/`TIMED_OUT`), with partial indexes on `timeout_deadline` and `heartbeat_deadline` where `status = 'PENDING'`.

## Engine mechanics

### Step claiming, leases, and poison-step capping

`StepClaimRepository.claim` runs outside any long transaction. Its CTE joins `step_jobs` to `executions`, filters `j.status = 'PENDING' AND j.available_at <= NOW() AND e.status = 'RUNNING'`, orders by `available_at`, and locks up to `batchSize` rows (default 20) with `FOR UPDATE OF j SKIP LOCKED`. The outer `UPDATE` sets `status = 'IN_FLIGHT'`, `lease_until` (default 30 s), and `attempt = s.attempt + 1`.

Because `attempt` increments on every claim, a step that repeatedly crashes or throws unexpected runtime exceptions accumulates attempts. `StepRunner.isPoison` checks `c.attempt() - c.retryState().path("baseAttempt").asInt(0) > config.maxStepClaims()` (default 10). When exceeded, `StepRunner` fails the execution with `States.Runtime` instead of retrying forever. Whenever a step makes legitimate deferred progress (Wait or Retry backoff), `TransitionService.defer` advances `baseAttempt` to the current `attempt`.

### One transaction per transition

`StateExecutor` never writes to the database (aside from registering a task token before invoking a `.waitForTaskToken` target and extending a task lease). All state transitions happen inside `TransitionService.apply`, which locks the execution row first (`SELECT status FROM executions WHERE arn = :a FOR UPDATE`) to establish a consistent lock order across all writers (`TransitionService`, `TaskTokenCallbacks.resolveToken`, `ExecutionEngine.stopExecution`, `TokenTimeoutSweeper`, `ExecutionTimeoutSweeper`). Every `step_jobs` update includes `WHERE id = :id AND status = :st AND attempt = :att`; if zero rows match, `StaleStepException` aborts the transaction.

### Join barriers for Parallel and Map

When `StateExecutor` evaluates a `ParallelState` or `MapState`, it returns `Outcome.Fork` containing a list of `BranchSpec` items (each with `branch_index`, `startAt`, input, and `context_json` carrying the nesting path and, for `Map`, `mapItem.index` / `mapItem.value`). `TransitionService.fork` inserts one `join_barriers` row with `remaining_count = branches.size()`, parks the parent `step_jobs` row as `WAITING_TOKEN` with `retry_state.barrierId`, and inserts one child `step_jobs` row per branch. If `MapState.maxConcurrency` is positive, branches with `index >= maxConcurrency` are inserted as `WAITING_TOKEN` with `retry_state.parked = true`.

When a branch finishes (`Outcome.End` with `barrierId != null`), `TransitionService.completeBranch` inserts its output into `join_barrier_results` (`ON CONFLICT DO NOTHING`) and atomically decrements the barrier:

```sql
UPDATE join_barriers SET remaining_count = remaining_count - 1
WHERE id = :b AND status = 'OPEN' AND remaining_count > 0
RETURNING remaining_count
```

PostgreSQL row locking serializes concurrent branch finishers so exactly one transaction observes `remaining_count == 0`. That transaction loads all results ordered by `branch_index`, marks the barrier `COMPLETED`, and advances the parent state via `StateExecutor.finishFork`. If `remaining_count > 0`, `TransitionService.promoteParked` releases the next parked `Map` item (ordered by `branch_index`, using `FOR UPDATE SKIP LOCKED`) to `PENDING`.

If any branch fails (`Outcome.Fail` with `barrierId != null`), `TransitionService.failBranch` flips the barrier from `OPEN` to `FAILED`, recursively cancels sibling and nested barrier jobs (`cancelBarrierJobs`), and passes the error to the parent state's `Retry`/`Catch` rules via `StateExecutor.onError`.

### Durable Wait and Retry

Neither `WaitState` nor `Retry` backoff holds a thread asleep. On the first visit to a `WaitState` with a future wake-up time (`Seconds`, `SecondsPath`, `Timestamp`, or `TimestampPath`), `StateExecutor.wait` returns `Outcome.Defer(wakeUp, retryState)` with `waited = true`. Similarly, when `StateExecutor.onError` matches a `RetryRule` with remaining attempts, `RetryPolicy.computeDelaySeconds` computes exponential backoff with jitter and returns `Outcome.Defer` with updated per-rule attempt counts in `retry_state`.

`TransitionService.defer` updates the `step_jobs` row back to `PENDING` with `available_at = wakeUp`, clears `lease_until`, persists `retry_state`, and supersedes any pending task tokens for that job. Once `NOW() >= available_at`, any replica claims and resumes the step.

### Task tokens (`.waitForTaskToken`)

When a `TaskState` resource ends with `.waitForTaskToken`, `StateExecutor.task` generates a UUID token, injects it into `$$.Task.Token` in `AslContext`, registers a `PENDING` row in `task_tokens` (`TaskTokenRepository.register`) with `timeout_deadline` and optional `heartbeat_deadline`, strips the suffix, and invokes the target. `HttpTaskInvoker` sends the token in both the `X-Statehelm-Task-Token` header and the JSON payload (`TaskPayloads.withTaskToken`) and returns `InvocationResult.WaitingForToken` on 2xx. `TransitionService.awaitToken` parks the step as `WAITING_TOKEN` with `retry_state.token`.

External callbacks call `SendTaskSuccess`, `SendTaskFailure`, or `SendTaskHeartbeat` (`ExecutionEngine.sendTaskSuccess`, `sendTaskFailure` and `sendTaskHeartbeat`, which delegate to `TaskTokenCallbacks`). Because a fast target can call back before `HttpTaskInvoker` returns and parks the step, `TaskTokenCallbacks.resolveToken` handles the `IN_FLIGHT` race explicitly: `recordEarlyResult` stores the callback payload under `retry_state.earlyResult`, and `TransitionService.awaitToken` checks `earlyResult` before parking so the callback is never lost.

### Lease reaper and timeout sweepers

`LeaseReaper` runs on a single daemon scheduled thread every `reaperInterval` (default 10 s, configurable via `statehelm.engine.reaper-interval-seconds`):

1. **Expired leases (`LeaseReaper.reapOnce`):** Selects up to 500 `IN_FLIGHT` rows with `lease_until < NOW()` using `FOR UPDATE SKIP LOCKED`, marks any `PENDING` `task_tokens` for those jobs `FAILED`, and returns the `step_jobs` rows to `PENDING` with `available_at = NOW()`. `attempt` is not changed because it increments on the next claim.
2. **Task token timeouts (`TokenTimeoutSweeper.sweep`):** Selects up to 100 `PENDING` tokens past `timeout_deadline` or `heartbeat_deadline`. Each token runs in its own transaction that locks `executions` first and the `task_tokens` row with `FOR UPDATE SKIP LOCKED`, skips `IN_FLIGHT` steps (whose invoker enforces its own timeout), marks the token `TIMED_OUT`, and passes `States.Timeout` into `StateExecutor.onError` so `Retry` and `Catch` still apply.
3. **Execution timeouts (`ExecutionTimeoutSweeper.sweep`):** Selects up to 100 `RUNNING` executions whose `started_at + definition_json->>'TimeoutSeconds'` is in the past, locks each with `FOR UPDATE OF e SKIP LOCKED`, and cancels the execution, its unfinished `step_jobs`, open `join_barriers`, and pending `task_tokens` via `ExecutionTerminator.cancel` (`status = 'TIMED_OUT'`, `ExecutionTimedOut` event).

Separately, in `statehelm-api`, `DeletingStateMachineFinalizer` purges `DELETING` state machines once they have no `RUNNING` executions.

### Shutdown and metrics

`ExecutionEngine.drain` stops claiming and waits a bounded time for claimed steps to commit; `ExecutionEngine.close` abandons whatever is left, so an error caused by closing resources is never recorded as a workflow failure. `EngineDrainLifecycle` in `statehelm-app` calls `drain` in the same phase as the graceful HTTP shutdown. The engine has no metrics dependency: it reports to an `EngineListener`, which `EngineMetrics` in `statehelm-app` implements with Micrometer. See `docs/kubernetes.md`.

## SSE event stream

`ExecutionEventsSseController` exposes `GET /api/executions/{arn}/events` (`text/event-stream`). Because any replica may execute steps, the stream reads directly from PostgreSQL (`execution_events`) rather than using an in-process event bus.

Each subscriber acquires a lease from `SubscriberLimits` (defaults: 16 per execution ARN, 512 global) and runs an `ExecutionEventStream` pump on its own virtual thread:

- Sends an initial `event: connected` message.
- Starts from `Last-Event-ID` header, else `?after=` query parameter, else `0`.
- Reads `ExecutionStore.outcome(arn)` and a page of up to 500 events (`ExecutionEventStream.PAGE_SIZE`) with `event_id > cursor` in `event_id` order, emitting each as `event: <type>`, `id: <event_id>`, and the same JSON shape returned by `GetExecutionHistory` plus a top-level `stateName`, because AWS failure events do not say which state failed.
- Polls every 250 ms (`statehelm.sse.poll-millis`) when caught up, emits `: keepalive` comments every 5 s (`statehelm.sse.heartbeat-millis`), and times out after 300 s (`statehelm.sse.timeout-millis`).
- When the replica shuts down, completes the stream without an `end` event, so the client reconnects and resumes from its cursor.
- Once the execution is terminal and no unread events remain, emits `event: end` with `{status, output, error, cause}` and completes the stream.

## Demo mode

Setting `statehelm.demo.enabled=true` activates `DemoAutoConfiguration` (in `statehelm-api`), `DemoConfig` (in `statehelm-app`), and demo target wiring in `StatehelmEngineConfig`:

- **Startup refusal (`DemoStartupValidator` and `StatehelmEngineConfig`):** Refuses to boot if `statehelm.targets.allow-private-addresses=true`, if `statehelm.sqs.enabled=true`, or if `statehelm.auth.mode=DEV_BYPASS` is used without explicitly setting `statehelm.demo.allow-anonymous=true`.
- **Target allowlist (`DemoTargetPolicy` + `HttpTaskInvoker`):** Evaluated before any DNS lookup. Only `http://127.0.0.1:<selfPort>/demo/*` (plain normalized path, no `%`, `\`, `;`, `.`, `..`, or user-info) or hosts listed in `statehelm.demo.allowed-hosts` pass. Built-in `/demo/*` endpoints (`/demo/echo`, `/demo/delay/{ms}` capped at 5000 ms, `/demo/fail`, `/demo/callback-token`) are served by `DemoRequestFilter` only to direct loopback callers with no forwarding headers, and are called by `HttpTaskInvoker` through a dedicated `LoopbackOnlyDnsResolver` client. SQS tasks are disabled.
- **Rate limits and shape caps (`DemoRequestFilter`, `DemoRpcGuard`, `DemoDefinitionGuard`, `DemoRunningCounter`):** Per-client token-bucket limits (`TokenBucketRateLimiter`, keyed on remote address or `CF-Connecting-IP` when `statehelm.demo.trust-cf-header=true`) on `StartExecution`, `CreateStateMachine`, and SSE connects; caps on definition bytes, input bytes, state count, `Parallel` branches, `Map` items, `Wait` seconds, `TimeoutSeconds`, and concurrent `RUNNING` executions.
- **Seeded examples and TTL purge (`DemoSeeder`, `DemoSeeds`, `DemoPurgeJob`):** Seeds `demo-linear`, `demo-choice`, and `demo-parallel-catch` at startup, blocks `UpdateStateMachine`/`DeleteStateMachine` on them, and purges non-seeded state machines and executions older than `statehelm.demo.ttl` (default 1 h) every minute using `FOR UPDATE SKIP LOCKED`.
