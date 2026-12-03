# Statehelm: project rules

Guidance for contributors and for AI coding tools working in this repository.

## Scope and legal hygiene
- Statehelm is a clean-room implementation. Never copy AWS Step Functions Local code or reproduce Amazon States Language specification text.
- Describe the project as "ASL-compatible" and "AWS Step Functions API-compatible". It is not affiliated with Amazon Web Services.

## Tech stack
- Java 21, Spring Boot 3.4+ with virtual threads (`spring.threads.virtual.enabled=true`).
- PostgreSQL 16 is the only datastore (no Redis, no Kafka). Access it with Spring `JdbcClient` and Flyway migrations. No JPA or Hibernate on the hot path.
- Jackson and Jayway JsonPath for JSON and paths. Micrometer with Prometheus at `/actuator/prometheus`.
- UI in `ui/`: React 19, TypeScript, Vite and React Flow (`@xyflow/react`), built to static files and served by `statehelm-app`.
- Tests: JUnit 5, AssertJ, Testcontainers (`postgres:16-alpine`), Python `pytest` with `boto3`, Terraform, `k6`.

## Modules and boundaries
- `statehelm-core`: sealed `AslState` AST, records, error types, the `SfnAction`, `SfnRpcHandler` and `AslDefinitionCompiler` contracts, and the Flyway migrations. Must not depend on Spring Web, Jayway JsonPath or HTTP clients.
- `statehelm-asl`: ASL parser and validator, JSONPath evaluation, `States.*` intrinsics, `Choice` and `Retry` evaluators, in-memory interpreter.
- `statehelm-engine`: `FOR UPDATE SKIP LOCKED` step claiming, durable `Wait`, `Retry` and `Catch`, `Parallel` and `Map` join barriers, lease reaper, timeout sweepers.
- `statehelm-targets`: virtual-thread HTTP and SQS invokers, the SSRF guard, `.waitForTaskToken`.
- `statehelm-api`: `POST /` with `X-Amz-Target` (the 19 RPCs), AWS JSON 1.0 errors, SigV4 verification (and the `DEV_BYPASS` mode), the SSE event stream, demo-mode guards.
- `statehelm-app`: the executable Spring Boot application that wires the modules together.

A change should stay inside one module where possible. Changes to `statehelm-core` contracts or migrations affect every module, so call them out in the pull request.

## Build and test
```sh
mvn test                          # whole workspace (needs JDK 21 and Docker for Testcontainers)
mvn -pl <module> -am test         # one module and the modules it depends on
tests/chaos/run.sh                # 3-replica crash-recovery test
```
`scripts/env.sh` finds JDK 21 and Docker for the helper scripts. If you run Maven yourself, make sure `JAVA_HOME` points at a JDK 21.

## Quality bar
- Small single-purpose methods, Javadoc on public API that states what it guarantees, no duplicated logic.
- Tests are named for behavior and every bug fix comes with a test that fails without it.
- `statehelm-asl` must keep passing the golden fixtures in `statehelm-asl/src/test/resources/golden/`.
- Steps run at least once, so engine and target code must be safe to retry.
