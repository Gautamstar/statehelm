# Statehelm

A self-hosted, open-source workflow engine that is **ASL-compatible** and **AWS Step Functions API-compatible**, running on PostgreSQL 16.

Point the AWS CLI, `boto3` or Terraform at Statehelm with `--endpoint-url` and run Amazon States Language state machines on your own infrastructure, with no per-transition pricing.

> **Status: M1 to M4 complete.** You can run state machines end to end, watch them run live in the Studio UI, and deploy a locked-down public demo. The engine, AWS API, HTTP/SQS targets, boto3 conformance suite, crash-recovery test, benchmarks and UI are done. CI runs the Java tests, the boto3 suite and the chaos test.

Statehelm is a clean-room implementation. It does not use AWS Step Functions Local code and does not reproduce the Amazon States Language specification text.

## What works today

- **ASL compiler** (`statehelm-asl`): parser and validator, JSONPath (`InputPath`, `Parameters`, `ResultSelector`, `ResultPath`, `OutputPath`, `$$` context), `States.*` intrinsics (`Format`, `UUID`, `Array`, `JsonToString`, `StringToJson`, `MathAdd`), `Choice` and `Retry` evaluators. 15 golden fixtures cover all eight state types.
- **Durable engine** (`statehelm-engine`): `FOR UPDATE SKIP LOCKED` step claiming, durable `Wait`, `Retry`/`Catch`, `Parallel` and `Map` through join barriers (with `MaxConcurrency`), a lease reaper, `.waitForTaskToken` with timeouts and heartbeats, `TimeoutSeconds` per task and per state machine, and `StartSyncExecution`.
- **Targets** (`statehelm-targets`): virtual-thread HTTP invoker with an SSRF guard that validates the resolved address inside the HTTP client's DNS lookup (so DNS rebinding cannot swap the address), redirects disabled, response size cap. SQS through an optional AWS SDK adapter (`statehelm.sqs.enabled`, off by default).
- **API** (`statehelm-api`): all 14 Step Functions RPC actions on `POST /`, AWS JSON 1.0 errors, SigV4 verification (plus `DEV_BYPASS` for local use), request size limits, and a Postgres-backed SSE stream of execution events (replay, `Last-Event-ID`).
- **Tests:** about 280 JUnit tests, a 29-test `boto3` conformance suite (`tests/boto3-compat/`), and a 3-replica crash-recovery test (`tests/chaos/run.sh`): 200 executions with 8 `SIGKILL`s gave 200 SUCCEEDED, 0 lost transitions, 0 duplicate events.

## Known gaps

- Terraform `aws_sfn_state_machine` works only through a test shim (`infra/terraform-test/`). The AWS provider also calls `ValidateStateMachineDefinition`, `ListStateMachineVersions`, `ListTagsForResource`, `TagResource` and `UntagResource`, which the API does not implement yet.
- `traceHeader` on `StartExecution` is accepted and dropped.
- SQS has not been tested against a real queue.
- CI does not build the Docker image or the UI yet, and the Cloudflare Tunnel deployment has not been tested end to end.

## Roadmap

| Milestone | Scope | Status |
| :-- | :-- | :-- |
| M1 | Core, ASL compiler, API skeleton | Done |
| M2 | Durable engine, targets, API handlers, `boto3` suite | Done |
| M3 | Crash-recovery test, Terraform test, CI, `k6` benchmarks | Done |
| M4 | Live DAG debugger (React Flow), SSRF-locked demo mode, Docker Compose + Cloudflare Tunnel | Done (tunnel untested) |

Out of scope for v1: distributed S3 Map, JSONata, activity polling and the 200+ native AWS service integrations.

## Quick start

```sh
docker compose up -d postgres
mvn -pl statehelm-app -am package -DskipTests
STATEHELM_AUTH_MODE=DEV_BYPASS java -jar statehelm-app/target/statehelm-app-0.1.0-SNAPSHOT.jar

aws stepfunctions list-state-machines --endpoint-url http://localhost:8080 --region us-east-1
```

`DEV_BYPASS` skips signature checks, so use it only on a machine you control. Any AWS SDK or `boto3` client works the same way with `endpoint_url`.

## Studio UI

`ui/` is a React 19 + TypeScript + React Flow app served from the Spring Boot JAR at `/`. Pick a state machine to see its graph (Choice branches, dashed Catch edges, collapsible Parallel and Map groups), start an execution, and watch states turn blue, green or red as events stream in. Click a state to see its Input, Output and a JSON diff. Reads use the same AWS JSON RPC as any SDK, live updates use `GET /api/executions/{arn}/events` (SSE).

```sh
docker compose up -d --build        # postgres + app (UI included) + prometheus
open http://localhost:8080
```

Local UI development: `cd ui && npm ci && npm run mock` (mock server on 8080), then `npm run dev`.

## Public demo mode

`statehelm.demo.enabled=true` turns on guards for an internet-facing sandbox: HTTP task targets are limited to a built-in set of `/demo/*` endpoints (checked before any DNS lookup), SQS is off, and there are rate limits, input and definition size caps, execution caps and a TTL purge of demo data. Three example machines are seeded. The demo has no signing credentials in the browser, so it runs with `DEV_BYPASS` and `statehelm.demo.allow-anonymous=true`; the guards, not authentication, protect it. Run it only behind the tunnel overlay (`docker-compose.demo.yml`, no published host ports). See `docs/deploy.md`, including the pre-launch security checklist.

## Performance

Measured on an M4 Pro MacBook (24 GB) with Postgres, the replicas and the load generator all on the same machine, 32 virtual users (`bench/`, `k6`). Run-to-run variance is high, see `bench/results/RESULTS.md`.

| Machine | Replicas | Transitions/s | p99 latency |
| :-- | :-- | :-- | :-- |
| Pass-only | 1 | 374 | 1082 ms |
| Pass-only | 3 | 851 | 544 ms |
| Task (HTTP) | 1 | 234 | 675 ms |
| Task (HTTP) | 3 | 394 | 643 ms |

## Architecture

PostgreSQL is the single source of truth. There is no Redis or Kafka.

```
statehelm-core/      sealed AslState AST, contracts, error types, Flyway migrations
statehelm-asl/       ASL parser, validator, JSONPath, intrinsics, interpreter
statehelm-engine/    SKIP LOCKED worker loop, Wait, Retry/Catch, barriers, lease reaper
statehelm-targets/   virtual-thread HTTP/SQS invoker, SSRF guard, waitForTaskToken
statehelm-api/       AWS-style RPC endpoint, SigV4, SSE
statehelm-app/       Spring Boot executable wiring all modules
tests/               boto3 conformance suite, chaos test
bench/               k6 benchmarks
infra/               Terraform smoke test
ui/                  Studio UI (React 19 + React Flow)
docs/deploy.md       Docker Compose and demo deployment
```

Workers claim `PENDING` step jobs with `SELECT ... FOR UPDATE SKIP LOCKED`, take a lease, and run the step. If a replica dies, its lease expires and the job becomes claimable again, so steps must be safe to retry. Parallel and Map branches join through an atomic `remaining_count` decrement on `join_barriers`. See `docs/architecture.excalidraw` for the diagram.

**Stack:** Java 21, Spring Boot 3.4+ with virtual threads, Spring `JdbcClient` and Flyway (no JPA on the hot path), Jackson, Jayway JsonPath, Micrometer with Prometheus.

## Build and test

Requirements: Java 21, Maven, and Docker (Testcontainers starts `postgres:16-alpine`).

```sh
mvn test                           # whole workspace
mvn -pl statehelm-asl -am test     # one module and its dependencies
tests/chaos/run.sh                 # 3-replica SIGKILL crash-recovery test
cd ui && npm ci && npm test        # Studio UI unit tests
```

The `boto3` suite is described in `tests/boto3-compat/README.md`; CI runs it against the built jar.

## Configuration

Defaults live in `statehelm-app/src/main/resources/application.yml`.

| Variable | Default | Purpose |
| :-- | :-- | :-- |
| `STATEHELM_DB_URL` | `jdbc:postgresql://localhost:5432/statehelm` | PostgreSQL JDBC URL |
| `STATEHELM_DB_USER` / `STATEHELM_DB_PASSWORD` | `statehelm` / `statehelm` | Database credentials |
| `STATEHELM_AUTH_MODE` | `DEV_BYPASS` | `DEV_BYPASS` skips signature checks and is for local use only. Use SigV4 mode anywhere else. |
| `STATEHELM_REGION` | `us-east-1` | Region expected in SigV4 credential scopes |
| `statehelm.sqs.enabled` | `false` | Turns on the AWS SDK SQS adapter (credentials from the default AWS chain) |

Metrics are exposed at `/actuator/prometheus`.

## Contributing

Project and worker rules, including module boundaries, are in `CLAUDE.md`. Milestone status and handoff notes are in `HANDOFF.md`.
