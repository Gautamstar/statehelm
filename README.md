# Statehelm

[![CI](https://github.com/Gautamstar/statehelm/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Gautamstar/statehelm/actions/workflows/ci.yml)

Project page: <https://gautamstar.github.io/statehelm/>

A self-hosted workflow engine that is **ASL-compatible** and **AWS Step Functions API-compatible**, backed only by PostgreSQL 16.

Point `boto3` or another AWS SDK at Statehelm with an endpoint override, and run Amazon States Language state machines on infrastructure you control, with no per-transition pricing. A built-in Studio UI draws each state machine as a graph and updates it live while it runs.

> **Status: early (0.1).** The core engine, the 19 Step Functions RPC actions and the Studio UI work, and the engine survives replica crashes in a repeatable test. It supports a subset of ASL, it has not been run under production load, and a few integrations are untested (see [Known gaps](#known-gaps)).

Statehelm is a clean-room implementation. It does not use AWS Step Functions Local code and does not reproduce the Amazon States Language specification text. It is not affiliated with Amazon Web Services; see `NOTICE`.

## Why it exists

- **Cost and control.** Step Functions Standard bills per state transition. Statehelm runs the same style of state machine on a Postgres you already operate.
- **Same tools.** The API speaks the Step Functions JSON 1.0 protocol with SigV4, so existing SDK code needs only a different endpoint. The test suite uses boto3. The AWS Terraform provider works against it (`infra/terraform-test/`).
- **One moving part.** Postgres is the only datastore. No queue, cache or coordinator service sits next to it.
- **Durable by construction.** Every step is a row. If a replica dies, another one resumes the work.

## Quick start

With Docker:

```sh
docker compose up -d --build        # Postgres, the app (Studio UI included) and Prometheus
open http://localhost:8080          # Studio
```

The compose file publishes ports on `127.0.0.1` only. The default `STATEHELM_AUTH_MODE=DEV_BYPASS` skips signature checks, which is fine on your own machine and not on an exposed one.

Create and run a state machine with `boto3`:

```python
import boto3, json, time

sfn = boto3.client(
    "stepfunctions",
    endpoint_url="http://localhost:8080",
    region_name="us-east-1",
    aws_access_key_id="local",
    aws_secret_access_key="local",
)
machine = sfn.create_state_machine(
    name="hello",
    roleArn="arn:aws:iam::123456789012:role/unused",
    definition=json.dumps({
        "StartAt": "Greet",
        "States": {"Greet": {"Type": "Pass", "Result": "hello", "End": True}},
    }),
)
run = sfn.start_execution(stateMachineArn=machine["stateMachineArn"], input="{}")
while (
    status := sfn.describe_execution(executionArn=run["executionArn"])["status"]
) == "RUNNING":
    time.sleep(0.5)
print(status)  # SUCCEEDED
```

From source (JDK 21 and Docker):

```sh
docker compose up -d postgres
mvn -pl statehelm-app -am package -DskipTests
STATEHELM_DB_URL=jdbc:postgresql://localhost:5433/statehelm \
  java -jar statehelm-app/target/statehelm-app-0.1.0-SNAPSHOT.jar
```

## What is supported

| Area | Supported |
| :-- | :-- |
| API actions | `CreateStateMachine`, `UpdateStateMachine`, `DeleteStateMachine`, `DescribeStateMachine`, `ListStateMachines`, `StartExecution`, `StartSyncExecution`, `StopExecution`, `DescribeExecution`, `ListExecutions`, `GetExecutionHistory`, `SendTaskSuccess`, `SendTaskFailure`, `SendTaskHeartbeat`, `ValidateStateMachineDefinition`, `ListStateMachineVersions`, `ListTagsForResource`, `TagResource`, `UntagResource` |
| States | `Task`, `Choice`, `Wait`, `Pass`, `Parallel`, `Map` (inline, with `MaxConcurrency`), `Succeed`, `Fail` |
| Data flow | `InputPath`, `Parameters`, `ResultSelector`, `ResultPath`, `OutputPath`, the `$$` context object |
| Intrinsics | `States.Format`, `States.UUID`, `States.Array`, `States.JsonToString`, `States.StringToJson`, `States.MathAdd` |
| Error handling | `Retry` (exponential backoff with jitter), `Catch`, `TimeoutSeconds`, `HeartbeatSeconds`, `.waitForTaskToken` |
| Task targets | HTTP and HTTPS endpoints, and SQS through an optional AWS SDK adapter (`statehelm.sqs.enabled`) |

Not supported: distributed S3 Map, JSONata, activity polling (`GetActivityTask`) and the 200+ native AWS service integrations.

## Studio UI

`ui/` is a React 19, TypeScript and React Flow app that the Spring Boot application serves at `/`. Pick a state machine to see its graph (labelled Choice branches, dashed Catch edges, collapsible Parallel and Map groups), start an execution, and watch states turn blue, green or red as events stream in. Selecting a state shows its input, its output and a diff between them. Reads use the same JSON RPC as any SDK, and live updates come from `GET /api/executions/{arn}/events` (server-sent events with replay and `Last-Event-ID`).

![Statehelm Studio showing the choice-demo state machine mid-run: Validate and Route finished, Approve running, the remaining states idle, and the event log on the right.](ui/docs/choice-mid-run.png)

For UI development: `cd ui && npm ci && npm run mock`, then `npm run dev`.

## Design

PostgreSQL is the single source of truth, and any number of replicas can run against it.

```mermaid
flowchart LR
    Client["boto3, SDKs, Studio"]
    subgraph R["Replicas (any number)"]
        API["API: POST / and SSE"]
        Eng["Engine: claim and run steps"]
        Reap["Reaper and sweepers"]
    end
    subgraph PG["PostgreSQL 16"]
        Steps[("step_jobs")]
        Tokens[("task_tokens")]
        Events[("execution_events")]
    end
    Targets["HTTP and SQS targets"]

    Client --> API
    Eng -- "claim with SKIP LOCKED, lease" --> Steps
    Eng -- "one transaction per transition" --> Events
    Eng -- "calls, SSRF-guarded" --> Targets
    Reap -- "expired leases back to PENDING" --> Steps
    Reap -- "timed-out tokens" --> Tokens
    Events -- "polled by each replica" --> API
    API -. "SSE stream" .-> Client
```

```
statehelm-core/      sealed AslState AST, contracts, error types, Flyway migrations
statehelm-asl/       ASL parser, validator, JSONPath, intrinsics, interpreter
statehelm-engine/    step claiming, Wait, Retry/Catch, join barriers, lease reaper
statehelm-targets/   HTTP and SQS invokers, SSRF guard, waitForTaskToken
statehelm-api/       AWS-style RPC endpoint, SigV4, SSE, demo-mode guards
statehelm-app/       Spring Boot application that wires the modules together
ui/                  Studio UI
tests/               boto3 conformance suite, crash-recovery test
bench/               k6 benchmarks
infra/               Terraform smoke test
```

- A replica claims due steps with `SELECT ... FOR UPDATE SKIP LOCKED` in a single statement, takes a lease, and runs the step outside any transaction.
- Applying a step's result (history events, marking the step done, creating the next step) is one transaction, guarded by the step's status and attempt number.
- If a replica dies, its lease expires and a reaper returns the step to `PENDING`. Steps therefore run **at least once**, and task targets must tolerate a repeated call.
- `Parallel` and `Map` branches join through an atomic `remaining_count` decrement, so exactly one branch advances the parent state.
- The SSRF guard checks the address the HTTP client is about to connect to, not a separate earlier lookup, so DNS rebinding cannot swap it.

Details, diagrams and the reasoning behind these choices are in `docs/`.

## Performance

One run per row on an Apple M4 Pro laptop (24 GB), with Postgres, the replicas, a stub target and the `k6` load generator all on the same machine, 32 virtual users, 30 seconds each. Treat the numbers as a floor, and note the high run-to-run variance described in `bench/results/RESULTS.md`.

| Machine | Replicas | Transitions/s | p99 latency |
| :-- | :-- | :-- | :-- |
| Pass-only | 1 | 374 | 1082 ms |
| Pass-only | 3 | 851 | 544 ms |
| Task (HTTP) | 1 | 234 | 675 ms |
| Task (HTTP) | 3 | 394 | 643 ms |

Latency is dominated by the 200 ms default poll interval and the shared machine, not by Postgres. No other engine was measured, so there are no comparison numbers.

## Testing

```sh
mvn test                           # all modules; Testcontainers starts postgres:16-alpine
tests/chaos/run.sh                 # 3 replicas, random SIGKILLs, then checks every execution
cd ui && npm ci && npm test        # UI unit tests
```

- About 400 JUnit tests across the modules.
- A 42-test `boto3` conformance suite (`tests/boto3-compat/`) that runs against the built application.
- A crash-recovery test: 200 executions across 3 replicas with 8 `SIGKILL`s ended with all 200 succeeded, no lost transitions, no duplicate events and no stuck steps.
- CI runs the Java tests, the `boto3` suite, the crash-recovery test, the UI build and tests, and a Docker image build with a smoke test on every push.

## Configuration

Defaults live in `statehelm-app/src/main/resources/application.yml`.

| Variable | Default | Purpose |
| :-- | :-- | :-- |
| `STATEHELM_DB_URL` | `jdbc:postgresql://localhost:5432/statehelm` | PostgreSQL JDBC URL |
| `STATEHELM_DB_USER` / `STATEHELM_DB_PASSWORD` | `statehelm` / `statehelm` | Database credentials. Change them outside local development. |
| `STATEHELM_AUTH_MODE` | `DEV_BYPASS` | `DEV_BYPASS` skips signature checks (local use only). Use SigV4 mode on any shared or exposed instance. |
| `STATEHELM_REGION` | `us-east-1` | Region expected in SigV4 credential scopes |
| `STATEHELM_BIND_ADDRESS` | `127.0.0.1` | Address the HTTP server binds to |
| `STATEHELM_ENGINE_DRAIN_SECONDS` | `20` | On SIGTERM, how long running steps and HTTP requests may take to finish |
| `STATEHELM_METRICS_SAMPLE_INTERVAL_SECONDS` | `5` | How often the step gauges are read from Postgres |
| `MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE` | `readinessState` | Checks behind the readiness probe. Add `,db` to include Postgres. |
| `statehelm.sqs.enabled` | `false` | Enables the AWS SDK SQS adapter (credentials from the default AWS chain) |

Metrics are exposed at `/actuator/prometheus`. Besides the standard JVM, HTTP and connection pool metrics there are:

- `statehelm_steps_pending` and `statehelm_steps_in_flight`: gauges read from the shared database. Every replica reports the same total, so aggregate them with `max()`, not `sum()`.
- `statehelm_leases_expired_total`: leases the reaper returned to `PENDING`.
- `statehelm_step_duration_seconds`: histogram by `state_type` and `outcome`.

Liveness and readiness probes are at `/actuator/health/liveness` and `/actuator/health/readiness`. `docs/kubernetes.md` covers probes, graceful shutdown and metrics in detail.

## Public demo mode

`statehelm.demo.enabled=true` prepares an instance for the public internet: HTTP task targets are limited to a few built-in `/demo/*` endpoints (checked before any DNS lookup), SQS is off, and there are rate limits, size and count caps, and an hourly purge of demo data. The demo runs anonymously, so its guards, not authentication, protect it. Deploy it only as described in `docs/deploy.md`, which includes a pre-launch security checklist.

## Known gaps

- Published state machine versions are not supported. `ListStateMachineVersions` always returns an empty list, and `publish` and `versionDescription` on `CreateStateMachine` are ignored.
- `traceHeader` on `StartExecution` is accepted and dropped.
- SQS is tested against ElasticMQ, an SQS-compatible server, but not against AWS SQS itself.
- Demo-mode execution caps are enforced per process, so several replicas could slightly exceed them.
- The Cloudflare Tunnel deployment in `docs/deploy.md` has not been tested end to end.

## Contributing and security

See `CONTRIBUTING.md` for how to build, test and propose changes, and `SECURITY.md` for reporting vulnerabilities.

## License

Apache License 2.0. See `LICENSE` and `NOTICE`.
