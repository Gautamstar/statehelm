# Terraform / OpenTofu smoke test

Points the AWS provider's `stepfunctions` endpoint at Statehelm (DEV_BYPASS, dummy credentials), applies an
`aws_sfn_state_machine`, starts an execution with boto3, asserts `SUCCEEDED`, then destroys.

    infra/terraform-test/run.sh                       # starts Postgres (docker :54330) + the app jar itself
    STATEHELM_ENDPOINT=http://localhost:8080 infra/terraform-test/run.sh   # use a running instance

Uses `tofu` if installed, else `terraform`. Needs docker, Java 21, Python 3 and network access (provider download).
The jar is built on demand with `mvn -pl statehelm-app -am package -DskipTests`.

## Known gap (API finding)

The AWS provider calls RPCs outside Statehelm's 14 v1 actions: `ValidateStateMachineDefinition` (provider 5.x),
`ListStateMachineVersions` (5.x), `ListTagsForResource` (4.x and 5.x), plus `TagResource`/`UntagResource`.
Statehelm returns `UnknownOperationException` for them, so a bare `apply` fails (`run.sh --no-shim` shows it).
`shim.py` is a test-only proxy that answers those with canned empty/OK responses and forwards everything else,
so the real CreateStateMachine/Describe/Delete/StartExecution flow is exercised. Remove the shim once the API implements them.
