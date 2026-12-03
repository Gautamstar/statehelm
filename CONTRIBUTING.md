# Contributing to Statehelm

Thank you for your interest in contributing to Statehelm. Before making large changes, read [docs/architecture.md](docs/architecture.md) and [docs/design-decisions.md](docs/design-decisions.md) to align with the module boundaries and persistence model.

## Prerequisites

- **JDK 21** (required; `pom.xml` sets `<maven.compiler.release>21</maven.compiler.release>`)
- **Maven** 3.9+
- **Docker** (used by Testcontainers `postgres:16-alpine`, `tests/chaos/`, `bench/`, and `docker-compose.yml`)
- **Node.js and npm** (for `ui/` Studio frontend development and tests)
- **Python 3.11+** with `venv` (for `tests/boto3-compat/` and `tests/chaos/`)
- **Optional:** `k6` (for `bench/`), `terraform` or `tofu` (for `infra/terraform-test/`)

### Java 21 and Docker socket discovery (`scripts/env.sh`)

If your system default `java` is not JDK 21 (for example, Homebrew `openjdk@21` on macOS) or your Docker daemon uses a non-default socket (OrbStack, Colima, or Docker Desktop), source `scripts/env.sh` or export `JAVA_HOME` and `DOCKER_HOST` before running Maven:

```sh
source scripts/env.sh
```

`scripts/env.sh` respects any `JAVA_HOME` or `DOCKER_HOST` you already set, and otherwise locates JDK 21 and checks `/var/run/docker.sock`, `~/.orbstack/run/docker.sock`, `~/.colima/default/docker.sock`, and `~/.docker/run/docker.sock`. The helper scripts (`tests/chaos/run.sh`, `bench/run.sh`, `infra/terraform-test/run.sh`) source it automatically.

## Build and test on a fresh clone

```sh
# 1. Run all Java unit and Testcontainers tests
mvn test

# 2. Run tests for a single module and its upstream dependencies
mvn -pl statehelm-asl -am test
mvn -pl statehelm-engine -am test

# 3. Package the executable Spring Boot JAR
mvn -pl statehelm-app -am package -DskipTests

# 4. Run Studio UI unit tests and type-check/build
cd ui && npm ci && npm test && npm run build
```

### Running locally

Start PostgreSQL 16 via Docker Compose (published on `127.0.0.1:5433` by default in `docker-compose.yml` to avoid colliding with a local Postgres on `5432`), then run the packaged JAR:

```sh
docker compose up -d postgres
STATEHELM_AUTH_MODE=DEV_BYPASS \
STATEHELM_DB_URL=jdbc:postgresql://localhost:5433/statehelm \
java -jar statehelm-app/target/statehelm-app-0.1.0-SNAPSHOT.jar
```

For local Studio UI development without running the backend:

```sh
cd ui && npm ci && npm run mock   # mock RPC + SSE server on port 8080
cd ui && npm run dev              # Vite dev server
```

### Running the `boto3` conformance suite

With PostgreSQL running on `localhost:5432` (or adjust `STATEHELM_DB_URL`) and `statehelm-app` running on `http://localhost:8080` with `STATEHELM_AUTH_MODE=DEV_BYPASS`:

```sh
python3 -m venv tests/boto3-compat/.venv
tests/boto3-compat/.venv/bin/pip install -r tests/boto3-compat/requirements.txt
STATEHELM_ENDPOINT=http://localhost:8080 \
tests/boto3-compat/.venv/bin/pytest -v tests/boto3-compat
```

## Running the chaos test

`tests/chaos/run.sh` builds the JAR if needed, sets up `tests/chaos/.venv`, starts a temporary PostgreSQL 16 Docker container and three `statehelm-app` replicas, and repeatedly `SIGKILL`s replicas while running executions:

```sh
tests/chaos/run.sh
```

You can override the execution count, lease duration (seconds), or random seed:

```sh
tests/chaos/run.sh --executions 200 --lease 3 --seed 7
```

To run the same command used by GitHub Actions (`.github/workflows/ci.yml`), install `tests/chaos/requirements.txt` and run:

```sh
python3 tests/chaos/run_chaos.py --executions 100 --postgres docker
```

See [docs/testing.md](docs/testing.md) for full details on all test layers and known verification gaps.

## Module boundaries

Keep dependencies strictly within the existing module graph:

- **`statehelm-core`**: Shared ASL AST (`AslState` sealed hierarchy), RPC/compiler interfaces (`SfnAction`, `SfnRpcHandler`, `AslDefinitionCompiler`), error types, and Flyway SQL migrations (`V1__init.sql`). Do not add Spring Web, Jayway JsonPath, or HTTP clients here.
- **`statehelm-asl`**: Pure ASL parsing, validation, JSONPath, intrinsics, `Choice`/`Retry`, and in-memory interpretation. Depends only on `statehelm-core` and Jayway JsonPath.
- **`statehelm-targets`**: HTTP/SQS task invokers, `SsrfGuard`, and `DemoTargetPolicy`. Depends only on `statehelm-core` and Apache HttpClient 5.
- **`statehelm-engine`**: PostgreSQL durable step claiming, `TransitionService`, barriers, timers, and sweepers. Depends on `statehelm-core`, `statehelm-asl`, `statehelm-targets`, and `spring-jdbc`. Must not depend on `statehelm-api`.
- **`statehelm-api`**: HTTP RPC controller, SigV4 filter/verifier, Postgres read/CRUD stores, SSE event stream, and demo guards. Must not depend on `statehelm-engine` or `statehelm-targets`; write-side execution calls go through `ExecutionCommands`.
- **`statehelm-app`**: Spring Boot wiring, SQS AWS SDK adapter, and static asset hosting for `ui/`.

## Code style and engineering expectations

- **Clean-room implementation:** Never copy code from AWS Step Functions Local or reproduce Amazon States Language specification text. Describe Statehelm as ASL-compatible and AWS Step Functions API-compatible.
- **Persistence:** Use Spring `JdbcClient` and explicit SQL with Flyway migrations. Do not introduce JPA or Hibernate on the hot path.
- **Clarity and structure:** Prefer small, single-purpose methods and immutable Java 21 `record` / `sealed` types. Avoid duplicating logic across modules.
- **Documentation:** Add concise Javadoc on public classes, interfaces, and methods.
- **Tests:** Name test methods for the behavior they prove (for example, what happens on a concurrent claim, expired lease, or DNS rebinding attempt). When adding or changing ASL semantics, add or update a golden fixture in `statehelm-asl/src/test/resources/golden/`.

## Proposing a change

1. **Open an issue first** for large features, new RPC actions, schema migrations, or changes to `statehelm-core` contracts so the design can be discussed before implementation.
2. **Branch from `main`** with a descriptive branch name (for example `feat/<name>`, `fix/<name>`, or `docs/<name>`).
3. **Keep pull requests focused** on one logical change.

### Pull request checklist

- [ ] No behavior change without a test covering it (unit, Testcontainers, `boto3`, or UI test as appropriate).
- [ ] `mvn test` passes locally; `cd ui && npm test` passes if `ui/` was touched.
- [ ] `tests/boto3-compat` and `tests/chaos/run.sh` pass if API, persistence, or engine behavior changed.
- [ ] Documentation (`docs/`, `README.md`, or `CONTRIBUTING.md`) is updated if configuration, module boundaries, or behavior changed.
- [ ] Module boundaries are preserved and no unrelated files are modified.
