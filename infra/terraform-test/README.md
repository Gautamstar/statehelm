# Terraform / OpenTofu smoke test

Points the AWS provider's `stepfunctions` endpoint at Statehelm (DEV_BYPASS, dummy credentials), applies an
`aws_sfn_state_machine`, starts an execution with boto3, asserts `SUCCEEDED`, then destroys.

    infra/terraform-test/run.sh                       # starts Postgres (docker :54330) + the app jar itself
    STATEHELM_ENDPOINT=http://localhost:8080 infra/terraform-test/run.sh   # use a running instance

Uses `tofu` if installed, else `terraform`. Needs docker, Java 21, Python 3 and network access (provider download).
The jar is built on demand with `mvn -pl statehelm-app -am package -DskipTests`.

The provider talks to Statehelm directly. Statehelm implements the RPCs it calls beyond the core actions
(`ValidateStateMachineDefinition`, `ListStateMachineVersions`, `ListTagsForResource`, `TagResource`, `UntagResource`).
