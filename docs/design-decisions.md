# Design Decisions

This document records the core architectural choices in Statehelm, the constraints behind them, and the trade-offs accepted.

## 1. PostgreSQL as the only store, with `FOR UPDATE SKIP LOCKED` claiming

**Context:** A durable workflow engine needs transactional state transitions, scheduled wake-ups, barrier coordination, and an ordered event log. Adding a message broker (Kafka, RabbitMQ) or cache (Redis) introduces dual-write consistency problems and extra operational moving parts for self-hosted deployments.

**Decision:** Store all state in PostgreSQL 16 (`statehelm-core/src/main/resources/db/migration/V1__init.sql`). `StepClaimRepository.claim` claims runnable `step_jobs` in a single CTE statement using `FOR UPDATE OF j SKIP LOCKED`, backed by the partial index `idx_step_jobs_pending` on `(available_at) WHERE status = 'PENDING'`. The same `SKIP LOCKED` pattern is used in `LeaseReaper`, `TokenTimeoutSweeper`, `ExecutionTimeoutSweeper`, `TransitionService.promoteParked`, and `DemoPurgeJob`.

**Consequences:**
- One database transaction atomically updates execution state, appends history events, and enqueues the next step; there is no outbox or broker drift.
- Any number of stateless `statehelm-app` replicas can scale horizontally against one PostgreSQL instance without leader election.
- Polling adds baseline latency bounded by `EngineConfig.pollInterval` (default 200 ms) when the queue is quiet; `bench/results/RESULTS.md` shows p50/p99 latency on short workflows is dominated by polling rather than SQL execution.
- Very high transition rates are ultimately bounded by a single PostgreSQL primary's write IOPS and `VACUUM` throughput on `step_jobs`.

## 2. At-least-once step execution

**Context:** In a distributed engine where replicas can crash (`SIGKILL`), lose network connectivity, or stall during GC, a replica may invoke an external HTTP or SQS target and die before committing the transition to PostgreSQL.

**Decision:** Guarantee at-least-once execution for every `step_jobs` row. `StepClaimRepository` grants a time-bounded lease (`lease_until`, default 30 s) and increments `attempt` at claim time. If the claiming replica dies or stalls past `lease_until`, `LeaseReaper.reapOnce` returns the row to `PENDING` so another replica runs it again. `StepRunner.isPoison` bounds repeated crashes without progress using `attempt - baseAttempt > maxStepClaims` (default 10) and fails the execution with `States.Runtime`.

**Consequences:**
- Crash recovery loses zero transitions (verified by `tests/chaos/run_chaos.py` across 3 replicas with repeated `SIGKILL`s).
- External `Task` targets (HTTP endpoints and SQS consumers) can be called more than once for the same step and must be idempotent or deduplicate on their own.
- `StateExecutor` is kept free of persistent state mutations (except registering a task token before invoking `.waitForTaskToken` and extending a task lease) so re-running a step is safe inside the engine.

## 3. One transaction per transition, guarded by `status` and `attempt`

**Context:** Holding a database transaction open while invoking an external HTTP endpoint ties up PostgreSQL connections and row locks for seconds or minutes. Conversely, committing events and next-step inserts in separate transactions risks partial advances on crash.

**Decision:** Split each step into three phases: (1) a single-statement claim (`StepClaimRepository.claim`), (2) state evaluation and task I/O outside any transaction (`StateExecutor.execute`), and (3) a single commit transaction (`TransitionService.apply`). Every transition transaction locks `executions` first (`SELECT status FROM executions WHERE arn = :a FOR UPDATE`) for a uniform lock order, and guards every `step_jobs` update with `WHERE id = :id AND status = :st AND attempt = :att`. If zero rows match, `TransitionService.requireOwned` throws `StaleStepException` and rolls back the entire transaction.

**Consequences:**
- Slow or timed-out tasks never hold database transactions or locks.
- A slow replica whose lease expired cannot overwrite a newer claim or append duplicate history events; its stale commit rolls back cleanly.
- `EventWriter.append` bumps `executions.next_event_id` inside the same transaction, keeping `execution_events.event_id` dense and gap-free even across concurrent `Parallel` and `Map` branches.
- Locking the `executions` row serializes concurrent branch completions within a single execution; workflows with very wide `Parallel`/`Map` fan-in contend briefly on that row at branch exit.

## 4. Spring `JdbcClient` instead of JPA/Hibernate on the hot path

**Context:** The engine's correctness depends on exact SQL constructs: `FOR UPDATE OF j SKIP LOCKED`, `UPDATE ... RETURNING`, `jsonb_set`, `ON CONFLICT DO NOTHING`, partial-index predicates, and explicit row-count checks for fencing (`status = :st AND attempt = :att`).

**Decision:** Use Spring `JdbcClient` with explicit SQL and Flyway migrations (`statehelm-core`, `statehelm-engine`, `statehelm-api`). Hibernate and Spring Data JPA are not included in any module POM.

**Consequences:**
- Every SQL statement in `StepClaimRepository`, `TransitionService`, `EventWriter`, `LeaseReaper`, `ExecutionStore`, and `StateMachineStore` is directly readable and auditable, with predictable query plans and no hidden lazy loads or dirty-checking flushes.
- PostgreSQL-specific features (`jsonb`, `make_interval`, `RETURNING`, `SKIP LOCKED`) are used directly without dialect workarounds.
- Schema changes require hand-written SQL migrations and manual row-mapping code, and the engine is intentionally tied to PostgreSQL rather than portable across SQL dialects.

## 5. Java 21 virtual threads for step and task I/O, bounded by a `Semaphore`

**Context:** Workflow steps spend most of their wall-clock time blocked on outbound HTTP/SQS calls or waiting for JDBC responses. Platform thread pools either waste memory at high concurrency or starve when slow tasks occupy all threads.

**Decision:** Enable Spring Boot virtual threads (`spring.threads.virtual.enabled=true` in `statehelm-app/src/main/resources/application.yml`) and dispatch claimed steps on `Executors.newVirtualThreadPerTaskExecutor()` in `StepRunner`, task invocations in `StateExecutor` and `HttpTaskInvoker`, and SSE pumps in `ExecutionEventStream`. In `StepRunner`, bound in-flight steps per replica with a `Semaphore` sized to `EngineConfig.maxConcurrentSteps` (default 200), and cap each claim batch to `Math.min(batchSize, permits.availablePermits())`.

**Consequences:**
- Blocking HTTP, JDBC, and SSE code stays straightforward and synchronous without reactive frameworks, while scaling to hundreds of concurrent in-flight tasks and SSE clients per replica.
- The `Semaphore` in `StepRunner` prevents a replica from claiming more steps than it can execute concurrently, avoiding lease timeouts caused by local queuing.
- Concurrency is still bounded by the JDBC connection pool (HikariCP) and PostgreSQL `max_connections`; mis-sizing `maxConcurrentSteps` far above the DB pool can cause connection-acquisition waits during bursts of fast transitions.

## 6. SSRF guard inside Apache HttpClient 5's `DnsResolver`

**Context:** `Task` states accept user-supplied HTTP/HTTPS URLs. A naive check-then-connect SSRF filter (resolve DNS, check the IP, then hand the hostname to an HTTP client) is vulnerable to DNS rebinding: an attacker's DNS server returns a public IP on the first lookup and `169.254.169.254` or `127.0.0.1` on the second lookup when the socket connects.

**Decision:** In `HttpTaskInvoker`, install `GuardedDnsResolver` (wrapping `SsrfGuard`) directly on Apache HttpClient 5's `PoolingHttpClientConnectionManagerBuilder.setDnsResolver(...)`. `SsrfGuard` performs a fresh lookup on every call and rejects loopback, RFC 1918 private ranges, link-local (including `169.254.169.254`), carrier-grade NAT, unspecified, multicast, reserved ranges, IPv6 unique-local/link-local/loopback, IPv4-mapped IPv6, NAT64, and 6to4 embeddings. `HttpTaskInvoker` also disables redirects (`disableRedirectHandling()`), disables automatic retries and cookies, enforces `http`/`https` schemes, and caps response bodies at 256 KiB (`DEFAULT_MAX_RESPONSE_BYTES`).

**Consequences:**
- The exact `InetAddress` validated by `SsrfGuard` is the address Apache HttpClient 5 opens the TCP socket to, closing the DNS-rebinding TOCTOU gap while preserving normal TLS hostname verification against the original host.
- Redirects cannot bounce a validated public URL onto an internal host.
- Legitimate targets that rely on HTTP 3xx redirects or live on private networks fail by default. Private-network deployments must explicitly opt in via `statehelm.targets.allow-private-addresses=true` (which is forbidden in demo mode).

## 7. Demo mode guards and a dedicated loopback-only client

**Context:** Running a public, anonymous sandbox with the Studio UI requires letting visitors execute example workflows that call HTTP tasks without exposing the host network, cloud metadata, or third-party internet hosts to SSRF or abuse. Because the browser UI has no SigV4 credentials, the public demo runs with `DEV_BYPASS` and relies on guards rather than authentication.

**Decision:** Gate all demo behavior behind `statehelm.demo.enabled=true` (`DemoAutoConfiguration`, `DemoConfig`, `StatehelmEngineConfig`). `DemoStartupValidator` refuses to start if `allow-private-addresses=true`, if `statehelm.sqs.enabled=true`, or if `DEV_BYPASS` is active without explicit `statehelm.demo.allow-anonymous=true`. `DemoTargetPolicy` evaluates every HTTP target before any DNS lookup and allows only `http://127.0.0.1:<selfPort>/demo/*` (plain normalized path, no `%`, `\`, `;`, `.`, `..`, or user-info) or explicitly configured `statehelm.demo.allowed-hosts`. Built-in `/demo/*` calls route through a separate `HttpTaskInvoker` client whose `LoopbackOnlyDnsResolver` can only ever resolve literal `127.0.0.1`, and `DemoRequestFilter` serves `/demo/*` only to direct loopback callers with no forwarding headers.

**Consequences:**
- The normal `SsrfGuard` stays strict (`allow-private-addresses=false`) even in demo mode; loopback access is narrowly scoped to `/demo/*` on the app's own port.
- Rate limits (`TokenBucketRateLimiter`), definition/input/state/branch/item/wait/timeout caps (`DemoDefinitionGuard`), and a 1-hour TTL purge (`DemoPurgeJob`) bound resource usage.
- `DemoRunningCounter` and `DemoRpcGuard`'s `ReentrantLock` are in-process, so running multiple replicas in demo mode can slightly exceed `maxRunningTotal` / `maxRunningPerClient`, and per-client counters reset on restart.
- `DemoDefinitionGuard` checks `Map` item limits on static `Items` and input arrays, not dynamically inside the engine, and requires a top-level `TimeoutSeconds` on every demo state machine.

## 8. Clean-room ASL implementation

**Context:** Statehelm targets Amazon States Language compatibility and the AWS Step Functions JSON 1.0 RPC protocol while remaining Apache-2.0 licensed and free of proprietary AWS Step Functions Local code or copied specification text.

**Decision:** Implement the ASL AST (`dev.statehelm.core.asl.AslState` sealed interface and eight state records), parser/validator (`AslParser`, `AslValidator`), JSONPath/intrinsic/choice/retry evaluators (`statehelm-asl`), and SigV4 verifier (`SigV4Verifier` in `statehelm-api`) from scratch. Pin ASL behavior with 15 golden JSON input-to-output fixtures in `statehelm-asl/src/test/resources/golden/` and verify API compatibility against the official AWS `boto3` client in `tests/boto3-compat/`.

**Consequences:**
- Clear Apache-2.0 provenance and a compact, Java-21-idiomatic codebase (pattern matching over sealed `AslState` and `Outcome` types).
- Subtle edge cases of AWS Step Functions behavior (such as error ordering or uncommon JSONPath/intrinsic corner cases) can differ from AWS until covered by a golden fixture or `boto3` conformance test.
- Scope is intentionally focused on the v1 core: distributed S3 Map, JSONata, activity polling, and native AWS service integrations beyond HTTP and optional SQS are out of scope.

## Terraform provider RPCs: tags, validation and versions

**Context:** The AWS Terraform provider calls `ValidateStateMachineDefinition`, `ListStateMachineVersions`, `ListTagsForResource`, `TagResource` and `UntagResource` around every `aws_sfn_state_machine` apply. Without them `apply` fails with `UnknownOperationException`.

**Decision:**
- **Tags are persisted.** `V2__resource_tags.sql` adds `resource_tags (resource_arn, tag_key, tag_value)` with a cascading foreign key to `state_machines`, so `purgeLocked` needs no extra delete. `TagStore` enforces the public limits: at most 50 tags per resource, keys of 1 to 128 characters, values of 0 to 256 characters, no `aws:` key prefix, no duplicate keys in one request. Character-set rules for keys and values are not enforced. `TagResource` upserts and runs in one transaction under a row lock on the machine, so a request that would exceed 50 tags fails with `TooManyTags` and changes nothing. `CreateStateMachine` accepts `tags` and stores them in the same transaction as the machine. Only state machine ARNs are taggable (Statehelm has no activities). Unknown ARNs return `ResourceNotFound`, malformed ones `InvalidArn`.
- **No published versions.** Statehelm keeps internal revisions (`state_machine_revisions`) so running executions keep their definition, but it has no numbered, immutable, published versions or aliases. `ListStateMachineVersions` validates the ARN, returns `StateMachineDoesNotExist` for unknown machines and otherwise returns an empty `stateMachineVersions` list, which is the correct shape for a machine with no versions. `publish` and `versionDescription` on `CreateStateMachine` are ignored. Versioning was left out on purpose instead of shipping a half-working version of it.
- **Validation reuses the compiler.** `ValidateStateMachineDefinition` calls the same `AslDefinitionCompiler` as `CreateStateMachine` and returns `result: OK` or `FAIL` with one `ERROR` diagnostic per validator message (`INVALID_JSON_DESCRIPTION` for JSON syntax problems, `SCHEMA_VALIDATION_FAILED` otherwise). The `type` field is checked against `STANDARD` and `EXPRESS`, but the validator applies the same rules to both because the engine does. `maxResults` limits the diagnostics and sets `truncated`. Diagnostics have no `location` yet.

**Consequences:**
- `infra/terraform-test/run.sh` applies, runs and destroys a state machine with no proxy in front of Statehelm.
- Tags are not yet returned by `DescribeStateMachine` (the public API does not return them there either).
- Adding real versions later needs a new table and ARN form (`<arn>:<n>`), which `ArnSupport` does not accept today.

