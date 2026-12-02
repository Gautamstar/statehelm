# Statehelm

A self-hosted, open-source workflow engine that is **ASL-compatible** and **AWS Step Functions API-compatible**, running on PostgreSQL 16.

Point the AWS CLI, `boto3` or Terraform at Statehelm with `--endpoint-url` and run Amazon States Language state machines on your own infrastructure, with no per-transition pricing.

> **Status: early development.** Milestone 1 (core, ASL compiler, API skeleton) is complete. The durable execution engine is milestone 2 and is in progress. You cannot run executions end to end yet.

Statehelm is a clean-room implementation. It does not use AWS Step Functions Local code and does not reproduce the Amazon States Language specification text.

## What works today (M1)

- **ASL compiler** (`statehelm-asl`): parser and validator, JSONPath evaluation (`InputPath`, `Parameters`, `ResultSelector`, `ResultPath`, `OutputPath`, `$$` context), `States.*` intrinsics (`Format`, `UUID`, `Array`, `JsonToString`, `StringToJson`, `MathAdd`), `Choice` and `Retry` evaluators, and an in-memory interpreter. It passes 15 golden input/output fixtures covering all eight state types.
- **Schema** (`statehelm-core`): sealed `AslState` AST and a Flyway `V1__init.sql` for state machines and revisions, executions, execution events, step jobs, join barriers and task tokens.
- **API skeleton** (`statehelm-api`): `POST /` with `X-Amz-Target`, the 14 Step Functions RPC actions, AWS JSON 1.0 error responses, SigV4 verification (plus a `DEV_BYPASS` mode for local use), request body size limits and an SSE event stream skeleton.
- **Claim query** (`statehelm-engine`, on the M2 branch): a `FOR UPDATE SKIP LOCKED` step-claim query with a concurrency test.

## What is not built yet

| Milestone | Scope |
| :-- | :-- |
| M2 | Durable engine (worker loop, `Wait`, `Retry`/`Catch`, `Parallel`/`Map` barriers, lease reaper), HTTP/SQS targets with an SSRF guard and `.waitForTaskToken`, API handlers wired to the engine, `boto3` conformance tests |
| M3 | Crash-recovery test across 3 replicas, Terraform `aws_sfn_state_machine` test, CI, `k6` benchmarks |
| M4 | Live DAG debugger UI (React Flow), demo mode, Docker Compose deployment |

Out of scope for v1: distributed S3 Map, JSONata, activity polling and the 200+ native AWS service integrations.

## Architecture

PostgreSQL is the single source of truth. There is no Redis or Kafka.

```
statehelm-core/      sealed AslState AST, contracts, error types, Flyway migrations
statehelm-asl/       ASL parser, validator, JSONPath, intrinsics, interpreter
statehelm-engine/    SKIP LOCKED worker loop, Wait, Retry/Catch, barriers, lease reaper
statehelm-targets/   virtual-thread HTTP/SQS invoker, SSRF guard, waitForTaskToken
statehelm-api/       AWS-style RPC endpoint, SigV4, SSE
statehelm-app/       Spring Boot executable wiring all modules
```

Workers claim `PENDING` step jobs with `SELECT ... FOR UPDATE SKIP LOCKED`, take a lease, and run the step. If a replica dies, its lease expires and the job becomes claimable again, so steps must be safe to retry. Parallel and Map branches join through an atomic `remaining_count` decrement on `join_barriers`. See `docs/architecture.excalidraw` for the diagram.

**Stack:** Java 21, Spring Boot 3.4+ with virtual threads, Spring `JdbcClient` and Flyway (no JPA on the hot path), Jackson, Jayway JsonPath, Micrometer with Prometheus.

## Build and test

Requirements: Java 21, Maven, and Docker (Testcontainers starts `postgres:16-alpine`).

```sh
mvn test                           # whole workspace
mvn -pl statehelm-asl -am test     # one module and its dependencies
```

## Configuration

Defaults live in `statehelm-app/src/main/resources/application.yml`.

| Variable | Default | Purpose |
| :-- | :-- | :-- |
| `STATEHELM_DB_URL` | `jdbc:postgresql://localhost:5432/statehelm` | PostgreSQL JDBC URL |
| `STATEHELM_DB_USER` / `STATEHELM_DB_PASSWORD` | `statehelm` / `statehelm` | Database credentials |
| `STATEHELM_AUTH_MODE` | `DEV_BYPASS` | `DEV_BYPASS` skips signature checks and is for local use only. Use SigV4 mode anywhere else. |
| `STATEHELM_REGION` | `us-east-1` | Region expected in SigV4 credential scopes |

Metrics are exposed at `/actuator/prometheus`.

## Contributing

Project and worker rules, including module boundaries, are in `CLAUDE.md`. Milestone status and handoff notes are in `HANDOFF.md`.
