"""Boto3 conformance tests for Step Functions execution RPCs."""

from __future__ import annotations

import json
import time
from datetime import datetime

import pytest
from botocore.exceptions import ClientError

from conftest import (
    DUMMY_ROLE_ARN,
    PASS_DEFINITION,
    UNKNOWN_EXECUTION_ARN,
    UNKNOWN_STATE_MACHINE_ARN,
    WAIT_DEFINITION,
    assert_aws_error,
    unique_name,
)


def _create_sm(
    client,
    created_state_machines: list[str],
    definition: str = PASS_DEFINITION,
    sm_type: str = "STANDARD",
) -> str:
    resp = client.create_state_machine(
        name=unique_name(f"sm-{sm_type.lower()}"),
        definition=definition,
        roleArn=DUMMY_ROLE_ARN,
        type=sm_type,
    )
    arn = resp["stateMachineArn"]
    created_state_machines.append(arn)
    return arn


def test_start_execution(client, created_state_machines):
    sm_arn = _create_sm(client, created_state_machines)
    exec_name = unique_name("exec")

    resp = client.start_execution(
        stateMachineArn=sm_arn,
        name=exec_name,
        input=json.dumps({"hello": "statehelm"}),
    )
    assert isinstance(resp["executionArn"], str) and resp["executionArn"]
    assert isinstance(resp["startDate"], datetime)


def test_start_execution_duplicate_name(client, created_state_machines):
    sm_arn = _create_sm(client, created_state_machines)
    exec_name = unique_name("exec-dup")

    client.start_execution(
        stateMachineArn=sm_arn,
        name=exec_name,
        input=json.dumps({"step": 1}),
    )

    with pytest.raises(ClientError) as exc_info:
        client.start_execution(
            stateMachineArn=sm_arn,
            name=exec_name,
            input=json.dumps({"step": 2}),
        )
    assert_aws_error(exc_info, "ExecutionAlreadyExists")


def test_start_execution_unknown_state_machine(client):
    with pytest.raises(ClientError) as exc_info:
        client.start_execution(
            stateMachineArn=UNKNOWN_STATE_MACHINE_ARN,
            name=unique_name("exec-missing"),
            input="{}",
        )
    assert_aws_error(exc_info, "StateMachineDoesNotExist")


@pytest.mark.xfail(reason="needs engine (M2)")
def test_start_sync_execution(client, created_state_machines):
    sm_arn = _create_sm(client, created_state_machines, sm_type="EXPRESS")

    resp = client.start_sync_execution(
        stateMachineArn=sm_arn,
        name=unique_name("sync-exec"),
        input=json.dumps({"sync": True}),
    )
    assert isinstance(resp["executionArn"], str) and resp["executionArn"]
    assert resp["status"] == "SUCCEEDED"
    assert json.loads(resp["output"]) == {"ok": True}
    assert isinstance(resp["startDate"], datetime)
    assert isinstance(resp["stopDate"], datetime)


def test_start_sync_execution_unknown_state_machine(client):
    with pytest.raises(ClientError) as exc_info:
        client.start_sync_execution(
            stateMachineArn=UNKNOWN_STATE_MACHINE_ARN,
            name=unique_name("sync-missing"),
            input="{}",
        )
    assert_aws_error(exc_info, "StateMachineDoesNotExist")


def test_describe_execution(client, created_state_machines):
    sm_arn = _create_sm(client, created_state_machines)
    exec_name = unique_name("exec-desc")
    payload = json.dumps({"key": "value"})

    started = client.start_execution(
        stateMachineArn=sm_arn,
        name=exec_name,
        input=payload,
    )
    exec_arn = started["executionArn"]

    desc = client.describe_execution(executionArn=exec_arn)
    assert desc["executionArn"] == exec_arn
    assert desc["stateMachineArn"] == sm_arn
    assert desc["name"] == exec_name
    assert desc["status"] in ("RUNNING", "SUCCEEDED")
    assert isinstance(desc["startDate"], datetime)
    assert json.loads(desc["input"]) == {"key": "value"}


@pytest.mark.xfail(reason="needs engine (M2)")
def test_describe_execution_reaches_succeeded(client, created_state_machines):
    sm_arn = _create_sm(client, created_state_machines)
    started = client.start_execution(
        stateMachineArn=sm_arn,
        name=unique_name("exec-run"),
        input=json.dumps({"run": True}),
    )
    exec_arn = started["executionArn"]

    deadline = time.monotonic() + 10.0
    desc = client.describe_execution(executionArn=exec_arn)
    while desc["status"] == "RUNNING" and time.monotonic() < deadline:
        time.sleep(0.2)
        desc = client.describe_execution(executionArn=exec_arn)

    assert desc["status"] == "SUCCEEDED"
    assert json.loads(desc["output"]) == {"ok": True}
    assert isinstance(desc["stopDate"], datetime)


def test_describe_execution_unknown_arn(client):
    with pytest.raises(ClientError) as exc_info:
        client.describe_execution(executionArn=UNKNOWN_EXECUTION_ARN)
    assert_aws_error(exc_info, "ExecutionDoesNotExist")


def test_list_executions(client, created_state_machines):
    sm_arn = _create_sm(client, created_state_machines)
    exec_name = unique_name("exec-list")
    started = client.start_execution(
        stateMachineArn=sm_arn,
        name=exec_name,
        input="{}",
    )
    exec_arn = started["executionArn"]

    resp = client.list_executions(stateMachineArn=sm_arn)
    executions = resp.get("executions", [])
    matched = [e for e in executions if e["executionArn"] == exec_arn]
    assert len(matched) == 1
    assert matched[0]["stateMachineArn"] == sm_arn
    assert matched[0]["name"] == exec_name
    assert matched[0]["status"] in ("RUNNING", "SUCCEEDED")
    assert isinstance(matched[0]["startDate"], datetime)


def test_list_executions_unknown_state_machine(client):
    with pytest.raises(ClientError) as exc_info:
        client.list_executions(stateMachineArn=UNKNOWN_STATE_MACHINE_ARN)
    assert_aws_error(exc_info, "StateMachineDoesNotExist")


def test_get_execution_history(client, created_state_machines):
    sm_arn = _create_sm(client, created_state_machines)
    started = client.start_execution(
        stateMachineArn=sm_arn,
        name=unique_name("exec-hist"),
        input=json.dumps({"trace": 1}),
    )
    exec_arn = started["executionArn"]

    resp = client.get_execution_history(executionArn=exec_arn)
    events = resp.get("events", [])
    assert len(events) >= 1
    first = events[0]
    assert first["id"] == 1
    assert first["type"] == "ExecutionStarted"
    assert isinstance(first["timestamp"], datetime)
    assert "previousEventId" in first


def test_get_execution_history_unknown_arn(client):
    with pytest.raises(ClientError) as exc_info:
        client.get_execution_history(executionArn=UNKNOWN_EXECUTION_ARN)
    assert_aws_error(exc_info, "ExecutionDoesNotExist")


def test_stop_execution(client, created_state_machines):
    sm_arn = _create_sm(client, created_state_machines, definition=WAIT_DEFINITION)
    started = client.start_execution(
        stateMachineArn=sm_arn,
        name=unique_name("exec-stop"),
        input="{}",
    )
    exec_arn = started["executionArn"]

    stopped = client.stop_execution(
        executionArn=exec_arn,
        error="UserCancelled",
        cause="Stopped by boto3 conformance test",
    )
    assert isinstance(stopped["stopDate"], datetime)

    desc = client.describe_execution(executionArn=exec_arn)
    assert desc["status"] == "ABORTED"


def test_stop_execution_unknown_arn(client):
    with pytest.raises(ClientError) as exc_info:
        client.stop_execution(executionArn=UNKNOWN_EXECUTION_ARN)
    assert_aws_error(exc_info, "ExecutionDoesNotExist")
