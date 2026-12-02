# Statehelm — Project & Worker Rules

## Mission & Legal Hygiene
- **Clean-room implementation only:** Never copy AWS Step Functions Local code or modify Amazon States Language (ASL) specification text.
- Describe the project accurately as **"ASL-compatible / AWS Step Functions API-compatible"**.

## Locked Tech Stack
- **Java 21 LTS**, **Spring Boot 3.4+** with `spring.threads.virtual.enabled=true`
- **Persistence:** PostgreSQL 16 as single source of truth (no Redis/Kafka), **Spring `JdbcClient` + Flyway** only — **NO Hibernate/JPA on the hot path**
- **JSON & Paths:** Jackson + Jayway JsonPath
- **Observability:** Micrometer + Prometheus (`/actuator/prometheus`)
- **UI (M4):** React 19 + TypeScript + Vite + React Flow (`@xyflow/react`) served as static assets from `statehelm-app`
- **Tests:** JUnit 5 + AssertJ + Testcontainers (`postgres:16-alpine`), Python `pytest` + `boto3`, OpenTofu/Terraform, `k6`

## Module Ownership & Strict Boundaries
- `statehelm-core/` *(Coordinator)* — Sealed `AslState` AST, records, error types, `SfnAction`/`SfnRpcHandler`/`AslDefinitionCompiler` contracts, and Flyway SQL migrations. **Must NOT depend on Spring Web, Jayway JsonPath, or HTTP clients.**
- `statehelm-asl/` *(Worker 1)* — ASL parser/validator, Jayway JsonPath evaluator, `States.*` intrinsics, `Choice`/`Retry` evaluators, and in-memory interpreter. Must not edit `statehelm-core/` or `pom.xml`.
- `statehelm-engine/` *(Worker 1, M2)* — `JdbcClient` `SELECT ... FOR UPDATE SKIP LOCKED` worker loop, durable `Wait`, `Retry`/`Catch`, `Parallel`/`Map` `join_barriers`, and Lease Reaper.
- `statehelm-targets/` *(Worker 2, M2)* — Virtual-thread HTTP/SQS invoker, SSRF private-IP guard, `.waitForTaskToken`.
- `statehelm-api/` *(Worker 2)* — `POST /` `X-Amz-Target` (14 RPCs), AWS JSON 1.0 errors, clean-room SigV4 verification (+ `DEV_BYPASS` mode), SSE event stream. Must not edit `statehelm-core/` or `pom.xml`.
- `statehelm-app/` *(Coordinator)* — Spring Boot main executable JAR (`@SpringBootApplication`) wiring all modules + `spring-boot-maven-plugin`.

## Build & Quota Rules
1. **Always pin Java 21 when running Maven (and OrbStack socket for Testcontainers):**
   ```sh
   DOCKER_HOST=unix://~/.orbstack/run/docker.sock JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home mvn -pl <module> -am test -q
   ```
   (Homebrew `maven` pulls the latest `openjdk` formula; `openjdk@21` is keg-only. OrbStack exposes its Docker socket at `~/.orbstack/run/docker.sock`.)
2. **Targeted Maven builds only:** Workers must run `mvn -pl <module> -am test -q` (and without `-q` once for final summary counts), never full-workspace builds until coordinator milestone verification.
3. **Fresh worker sessions:** Reset worker threads every 1-2 merged milestones to keep context lean.
4. **Golden fixtures first:** `statehelm-asl` must pass all 15 golden ASL JSON fixtures in `statehelm-asl/src/test/resources/golden/`.
5. **Code quality:** Small single-purpose methods, clear docstrings, no duplicated logic, and zero edits outside your assigned module.
