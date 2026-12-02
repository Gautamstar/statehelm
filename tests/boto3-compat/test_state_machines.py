"""Boto3 conformance tests for Step Functions state machine lifecycle RPCs."""

from __future__ import annotations

from datetime import datetime

import pytest
from botocore.exceptions import ClientError

from conftest import (
    DUMMY_ROLE_ARN,
    INVALID_ASL_DEFINITION,
    PASS_DEFINITION,
    UNKNOWN_STATE_MACHINE_ARN,
    UPDATED_PASS_DEFINITION,
    assert_aws_error,
    unique_name,
)


def _create_standard_sm(client, created_state_machines: list[str], name: str | None = None) -> tuple[str, str]:
    sm_name = name or unique_name("sm-std")
    resp = client.create_state_machine(
        name=sm_name,
        definition=PASS_DEFINITION,
        roleArn=DUMMY_ROLE_ARN,
        type="STANDARD",
    )
    arn = resp["stateMachineArn"]
    created_state_machines.append(arn)
    return sm_name, arn


def test_create_state_machine_standard(client, created_state_machines):
    name = unique_name("sm-create-std")
    resp = client.create_state_machine(
        name=name,
        definition=PASS_DEFINITION,
        roleArn=DUMMY_ROLE_ARN,
        type="STANDARD",
    )
    arn = resp["stateMachineArn"]
    created_state_machines.append(arn)

    assert isinstance(arn, str) and arn.startswith("arn:aws:states:")
    assert isinstance(resp["creationDate"], datetime)


def test_create_state_machine_express(client, created_state_machines):
    name = unique_name("sm-create-exp")
    resp = client.create_state_machine(
        name=name,
        definition=PASS_DEFINITION,
        roleArn=DUMMY_ROLE_ARN,
        type="EXPRESS",
    )
    arn = resp["stateMachineArn"]
    created_state_machines.append(arn)

    assert isinstance(arn, str) and arn.startswith("arn:aws:states:")
    assert isinstance(resp["creationDate"], datetime)


def test_create_state_machine_invalid_definition(client):
    with pytest.raises(ClientError) as exc_info:
        client.create_state_machine(
            name=unique_name("sm-bad-def"),
            definition=INVALID_ASL_DEFINITION,
            roleArn=DUMMY_ROLE_ARN,
        )
    assert_aws_error(exc_info, "InvalidDefinition")


def test_create_state_machine_duplicate_name(client, created_state_machines):
    name = unique_name("sm-dup")
    _create_standard_sm(client, created_state_machines, name=name)

    with pytest.raises(ClientError) as exc_info:
        client.create_state_machine(
            name=name,
            definition=PASS_DEFINITION,
            roleArn=DUMMY_ROLE_ARN,
        )
    assert_aws_error(exc_info, "StateMachineAlreadyExists")


def test_describe_state_machine(client, created_state_machines):
    name, arn = _create_standard_sm(client, created_state_machines)

    desc = client.describe_state_machine(stateMachineArn=arn)
    assert desc["stateMachineArn"] == arn
    assert desc["name"] == name
    assert desc["status"] == "ACTIVE"
    assert desc["roleArn"] == DUMMY_ROLE_ARN
    assert desc["type"] == "STANDARD"
    assert isinstance(desc["definition"], str)
    assert isinstance(desc["creationDate"], datetime)


def test_describe_state_machine_unknown_arn(client):
    with pytest.raises(ClientError) as exc_info:
        client.describe_state_machine(stateMachineArn=UNKNOWN_STATE_MACHINE_ARN)
    assert_aws_error(exc_info, "StateMachineDoesNotExist")


def test_describe_state_machine_invalid_arn(client):
    with pytest.raises(ClientError) as exc_info:
        client.describe_state_machine(stateMachineArn="not-a-valid-arn")
    assert_aws_error(exc_info, "InvalidArn")


def test_list_state_machines(client, created_state_machines):
    name, arn = _create_standard_sm(client, created_state_machines)

    resp = client.list_state_machines()
    machines = resp.get("stateMachines", [])
    matched = [m for m in machines if m["stateMachineArn"] == arn]
    assert len(matched) == 1
    assert matched[0]["name"] == name
    assert matched[0]["type"] == "STANDARD"
    assert isinstance(matched[0]["creationDate"], datetime)


def test_update_state_machine(client, created_state_machines):
    _, arn = _create_standard_sm(client, created_state_machines)

    resp = client.update_state_machine(
        stateMachineArn=arn,
        definition=UPDATED_PASS_DEFINITION,
    )
    assert isinstance(resp["updateDate"], datetime)

    desc = client.describe_state_machine(stateMachineArn=arn)
    assert "HelloUpdated" in desc["definition"]


def test_update_state_machine_invalid_definition(client, created_state_machines):
    # Uses an existing machine so the result does not depend on whether AWS checks the ARN or the
    # definition first (unverified).
    _, arn = _create_standard_sm(client, created_state_machines)
    with pytest.raises(ClientError) as exc_info:
        client.update_state_machine(
            stateMachineArn=arn,
            definition=INVALID_ASL_DEFINITION,
        )
    assert_aws_error(exc_info, "InvalidDefinition")


def test_update_state_machine_unknown_arn(client):
    with pytest.raises(ClientError) as exc_info:
        client.update_state_machine(
            stateMachineArn=UNKNOWN_STATE_MACHINE_ARN,
            definition=UPDATED_PASS_DEFINITION,
        )
    assert_aws_error(exc_info, "StateMachineDoesNotExist")


def test_delete_state_machine(client, created_state_machines):
    _, arn = _create_standard_sm(client, created_state_machines)

    resp = client.delete_state_machine(stateMachineArn=arn)
    assert resp["ResponseMetadata"]["HTTPStatusCode"] == 200

    try:
        desc = client.describe_state_machine(stateMachineArn=arn)
        assert desc["status"] == "DELETING"
    except ClientError as exc:
        assert exc.response["Error"]["Code"] == "StateMachineDoesNotExist"
