# Testing

Statehelm verifies behavior across six layers: JUnit unit and golden-fixture tests, Testcontainers PostgreSQL 16 integration tests, Studio UI unit tests, an official `boto3` conformance suite, a 3-replica `SIGKILL` crash-recovery chaos test, and `k6` throughput/latency benchmarks (plus a Terraform smoke test).

## Test layers and what each proves

### 1. Unit and golden-fixture tests (Maven + Vitest)

- **`statehelm-core`**: `CoreContractsTest` verifies the sealed `AslState` AST records, `SfnAction` target-header mapping, and AWS error definitions.
- **`statehelm-asl`**: `GoldenFixturesTest` runs 15 JSON fixtures in `statehelm-asl/src/test/resources/golden/` covering all eight state types (`Pass`, `Choice`, `Wait`, `Fail`, `Succeed`, `Task`, `Parallel`, `Map`), JSONPath pipelines (`InputPath`, `Parameters`, `ResultSelector`, `ResultPath`, `OutputPath`, `$$` context), `States.*` intrinsics, `Retry`/`Catch`, and invalid definitions. Companion unit tests (`AslValidatorTest`, `ChoiceEvaluatorTest`, `IntrinsicEvaluatorTest`, `JsonPathEvaluatorTest`, `RetryPolicyTest`, `AslInterpreterTest`) exercise edge cases including `StringMatches` backtracking safety.
- **`statehelm-targets`**: `SsrfGuardTest`, `HttpTaskInvokerTest`, `SqsTaskInvokerTest`, `TaskInvokerRouterTest`, and `DemoTargetPolicyTest` prove private/loopback/metadata/IPv6 CIDR blocking, connect-time DNS-rebinding rejection via an injected `DnsResolver`, redirect blocking, 256 KiB response size enforcement, `.waitForTaskToken` header/payload injection, and demo allowlist path normalization checks.
- **`statehelm-api`**: `SigV4VerifierTest`, `SigV4AuthFilterPreAuthTest`, `SfnRpcControllerTest`, and `DemoGuardsTest` / `DemoRequestFilterTest` prove SigV4 signature verification, clock-skew rejection, bounded request body handling, AWS JSON 1.0 error formatting, and demo rate-limit/shape guards.
- **`statehelm-app`**: `AwsSqsPortTest`, `SqsRealQueueTest` (real SQS API via ElasticMQ in Testcontainers: payload delivery, `.waitForTaskToken` body, missing queue) and `DemoStartupRefusalTest` verify SQS adapter mapping and startup refusal on unsafe demo-mode combinations.
- **`ui/`**: Vitest suite (`ui/src/__tests__/asl.test.ts`, `layout.test.ts`, `coloring.test.tsx`, `diff.test.ts`) proves ASL-to-graph conversion, dagre layout, live status coloring from events, and Input/Output JSON diffing.

Commands:

```sh
# Full Java test suite (unit + Testcontainers)
mvn test

# One module and its upstream dependencies
mvn -pl statehelm-asl -am test
mvn -pl statehelm-targets -am test

# Studio UI unit tests
cd ui && npm ci && npm test
```

### 2. Testcontainers PostgreSQL 16 integration tests

All database-backed tests run against a real `postgres:16-alpine` container started by Testcontainers (requires Docker):

- **`statehelm-core`**: `V1MigrationIntegrationTest` runs Flyway `V1__init.sql` and verifies schema constraints, foreign keys, check constraints, and partial indexes.
- **`statehelm-engine`**: `StepClaimRepositoryTest` (concurrent multi-threaded claiming with zero duplicates), `StepRunnerTest`, `RetryWaitTest`, `JoinBarrierTest` (`Parallel` and `Map` fan-out/fan-in, `MaxConcurrency`, branch failure cancellation), `LeaseReaperTest`, `AuditFixesTest` (early task-token callbacks arriving while `IN_FLIGHT`, token timeout sweeping, poison-step capping, claim vs semaphore permit bounding), `EngineDrainTest` (graceful drain, steps that outlive it), `EngineListenerTest` (step outcomes, reaped leases, step counts), and `FollowUpTest` (heartbeats, state-machine-level `TimeoutSeconds`).
- **`statehelm-api`**: `StateMachineStoreTest`, `ExecutionStoreTest`, `ExecutionEventsSseControllerTest` (DB-backed replay, `Last-Event-ID`, `?after=`, terminal `end` event, subscriber limits), and `DemoPurgeJobTest`.
- **`statehelm-app`**: `StatehelmAppWiringTest`, `DemoDisabledTest`, `DemoModeIntegrationTest`, `DemoLimitsIntegrationTest`, and `KubernetesReadinessTest` (custom metrics, probes with Postgres stopped, shutdown during a running task).

Run with the same `mvn test` command (or `mvn -pl statehelm-engine -am test`, `mvn -pl statehelm-api -am test`, `mvn -pl statehelm-app -am test`).

### 3. `boto3` conformance suite (`tests/boto3-compat/`)

A 42-test `pytest` suite (`test_state_machines.py`, `test_executions.py`, `test_history_events.py`, `test_task_tokens.py`, `test_tags_and_validation.py`) exercising all 19 Step Functions RPC actions through the official AWS `boto3` client against a running `statehelm-app` JAR and PostgreSQL 16. It proves wire-level protocol compatibility (`application/x-amz-json-1.0`, `X-Amz-Target`, timestamps, pagination tokens, AWS error codes, history event shapes checked against the botocore model, and `StartSyncExecution` with `Config(inject_host_prefix=False)`).

Commands (matches `.github/workflows/ci.yml`):

```sh
# 1. Start PostgreSQL 16 on port 5432
docker run --rm -d --name statehelm-pg \
  -e POSTGRES_DB=statehelm \
  -e POSTGRES_USER=statehelm \
  -e POSTGRES_PASSWORD=statehelm \
  -p 5432:5432 \
  postgres:16-alpine

# 2. Build and start statehelm-app in DEV_BYPASS mode
mvn -B -pl statehelm-app -am package -DskipTests
STATEHELM_AUTH_MODE=DEV_BYPASS \
STATEHELM_DB_URL=jdbc:postgresql://localhost:5432/statehelm \
java -jar statehelm-app/target/statehelm-app-0.1.0-SNAPSHOT.jar &

# 3. Install Python dependencies and run pytest
python3 -m venv tests/boto3-compat/.venv
tests/boto3-compat/.venv/bin/pip install -r tests/boto3-compat/requirements.txt
STATEHELM_ENDPOINT=http://localhost:8080 \
tests/boto3-compat/.venv/bin/pytest -v tests/boto3-compat
```

### 4. 3-replica `SIGKILL` crash-recovery chaos test (`tests/chaos/`)

`tests/chaos/run_chaos.py` starts PostgreSQL 16 (via Docker) and three `statehelm-app` JVMs sharing that database, launches N executions of a multi-step state machine (`Pass`, `Wait` 1 s, HTTP `Task` against a local stub, `Parallel`, `Map`), and randomly sends `SIGKILL` to replicas (restarting them after a short pause) while executions run.

At the end it asserts:
- Every execution reached `SUCCEEDED`.
- Every execution's `execution_events` history is ordered, gap-free, and matches a no-fault baseline multiset (0 lost transitions, 0 duplicate events).
- Zero `step_jobs` remain `IN_FLIGHT` or unfinished.

Commands:

```sh
# One-command wrapper (uses scripts/env.sh, builds JAR if missing, creates venv)
tests/chaos/run.sh

# Custom execution count, lease seconds, or RNG seed
tests/chaos/run.sh --executions 200 --lease 3 --seed 7

# Direct invocation (as run in CI)
python3 tests/chaos/run_chaos.py --executions 100 --postgres docker
```

### 5. `k6` load benchmarks (`bench/`)

`bench/run.sh` and `bench/bench.js` measure closed-loop `StartExecution`-to-`SUCCEEDED` transitions/sec and p50/p95/p99 latency (polling `DescribeExecution` every 25 ms) for two workflows: a 5-state `Pass`-only machine and a 3-state HTTP `Task` machine (`Pass` -> HTTP `Task` to `bench/stub.py` -> `Pass`).

Commands:

```sh
# 1 replica, 32 virtual users, 30 s per scenario
bench/run.sh

# 3 replicas, 64 virtual users, 60 s per scenario
REPLICAS=3 VUS=64 DURATION=60s bench/run.sh
```

Recorded laptop numbers and caveats are in `bench/results/RESULTS.md`.

### 6. Terraform / OpenTofu smoke test (`infra/terraform-test/`)

`infra/terraform-test/run.sh` applies an `aws_sfn_state_machine` resource, starts an execution via `boto3`, verifies `SUCCEEDED`, and destroys the resource. It talks to Statehelm directly, with no proxy in between.

```sh
infra/terraform-test/run.sh
```

## CI coverage

GitHub Actions (`.github/workflows/ci.yml`) runs five jobs on pushes to `main` and pull requests:
1. `maven-test`: `mvn -B test` (all JUnit + Testcontainers suites on JDK 21).
2. `boto3-suite`: packages `statehelm-app`, boots the JAR against a `postgres:16-alpine` service container, and runs `pytest -v tests/boto3-compat`.
3. `chaos`: packages `statehelm-app` and runs `python tests/chaos/run_chaos.py --executions 100 --postgres docker`.
4. `ui`: `npm ci`, `npm run build` and `npm test` in `ui/`.
5. `docker-image`: builds the `Dockerfile`, starts it with `docker compose`, and checks that `/actuator/health` is `UP` and `GET /` serves the Studio HTML.

## What is NOT covered

Be aware of the current verification gaps before relying on Statehelm in production:

- **Terraform coverage:** the smoke test applies and destroys one `aws_sfn_state_machine` with provider 5.x. It does not exercise tags, `update`, or other resource types, and it is not part of CI.
- **`traceHeader` persistence:** `StartExecution` accepts `traceHeader` and drops it (`EngineExecutionCommands.begin`); there is no `executions` column for it yet.
- **SQS against AWS itself:** `SqsRealQueueTest` runs `SqsTaskInvoker` and `AwsSqsPort` against ElasticMQ (an SQS-compatible server in a container), not against AWS SQS. LocalStack was not used because its current image needs an auth token.
- **Deployment and observability paths:** The Cloudflare Tunnel overlay (`docker-compose.demo.yml`) and Prometheus scraping of the Compose `app` service have not been verified end to end.
- **UI packaging and mobile viewport:** `mvn package` does not build or embed `ui/dist` (the `Dockerfile` handles that copy into `statehelm-app/src/main/resources/static`), and the Studio UI has not been tested at narrow mobile widths (for example 400 px).
- **Multi-replica demo caps:** `DemoRunningCounter` and `DemoRpcGuard`'s lock are in-process and reset on restart, so multi-replica demo deployments can slightly exceed `maxRunningTotal` or `maxRunningPerClient`.
- **Multi-host / production-scale load testing:** `bench/results/RESULTS.md` was measured with `k6`, PostgreSQL 16, `stub.py`, and the JVM replicas co-located on a single laptop; long-running soak tests and multi-host benchmarks have not been run.
- **Out-of-scope v1 ASL features:** Distributed S3 `Map`, JSONata expressions, activity polling (`GetActivityTask`), and native AWS service integrations beyond HTTP and optional SQS are not implemented or tested.
