"""Boto3 conformance tests for Step Functions task token callback RPCs."""

from __future__ import annotations

import json

import pytest
from botocore.exceptions import ClientError

from conftest import assert_aws_error

EXPECTED_TOKEN_ERRORS = ("InvalidToken", "TaskDoesNotExist")


def test_send_task_success_unknown_token(client):
    with pytest.raises(ClientError) as exc_info:
        client.send_task_success(
            taskToken="nonexistent-task-token-0001",
            output=json.dumps({"result": "ok"}),
        )
    assert_aws_error(exc_info, EXPECTED_TOKEN_ERRORS)


def test_send_task_failure_unknown_token(client):
    with pytest.raises(ClientError) as exc_info:
        client.send_task_failure(
            taskToken="nonexistent-task-token-0002",
            error="WorkerFailure",
            cause="Simulated failure on unknown token",
        )
    assert_aws_error(exc_info, EXPECTED_TOKEN_ERRORS)


def test_send_task_heartbeat_unknown_token(client):
    with pytest.raises(ClientError) as exc_info:
        client.send_task_heartbeat(taskToken="nonexistent-task-token-0003")
    assert_aws_error(exc_info, EXPECTED_TOKEN_ERRORS)
