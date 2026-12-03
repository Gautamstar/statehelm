# Statehelm boto3 Conformance Suite

This pytest suite exercises Statehelm through the official AWS `boto3` Step Functions client, covering all 19 JSON 1.0 RPC actions:

- State machines: `CreateStateMachine`, `DescribeStateMachine`, `ListStateMachines`, `UpdateStateMachine`, `DeleteStateMachine`
- Executions: `StartExecution`, `StartSyncExecution`, `DescribeExecution`, `ListExecutions`, `GetExecutionHistory`, `StopExecution`
- Task tokens: `SendTaskSuccess`, `SendTaskFailure`, `SendTaskHeartbeat`
- Tags, validation and versions: `TagResource`, `UntagResource`, `ListTagsForResource`, `ValidateStateMachineDefinition`, `ListStateMachineVersions`

## Prerequisites

1. Python 3.11+ with `venv`
2. A running PostgreSQL 16 database and `statehelm-app` configured with `STATEHELM_AUTH_MODE=DEV_BYPASS`

## Setup

Create a virtual environment and install dependencies:

```sh
python3 -m venv tests/boto3-compat/.venv
tests/boto3-compat/.venv/bin/pip install -r tests/boto3-compat/requirements.txt
```

## Running Against Statehelm

1. Start PostgreSQL 16 (for example via Docker):

```sh
docker run --rm -d --name statehelm-pg \
  -e POSTGRES_DB=statehelm \
  -e POSTGRES_USER=statehelm \
  -e POSTGRES_PASSWORD=statehelm \
  -p 5432:5432 \
  postgres:16-alpine
```

2. Start `statehelm-app` with `DEV_BYPASS` authentication:

```sh
JAVA_HOME="$(/usr/libexec/java_home -v 21)" \
STATEHELM_AUTH_MODE=DEV_BYPASS \
mvn -pl statehelm-app -am spring-boot:run
```

3. Run pytest:

```sh
tests/boto3-compat/.venv/bin/pytest -v tests/boto3-compat
```

## Configuration

- `STATEHELM_ENDPOINT`: Target endpoint URL (default: `http://localhost:8080`).
- The boto3 client sets `Config(inject_host_prefix=False)` so `StartSyncExecution` posts to `STATEHELM_ENDPOINT` instead of rewriting the host to `sync-<host>`.
- If the endpoint is unreachable, the entire suite skips cleanly with a clear message.
- Tests that require the M2 execution engine to advance an execution to `SUCCEEDED` are marked `@pytest.mark.xfail(reason="needs engine (M2)")`.
