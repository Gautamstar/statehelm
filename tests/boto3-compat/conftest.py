"""Shared pytest fixtures and helpers for the Statehelm boto3 conformance suite."""

from __future__ import annotations

import json
import os
import socket
import uuid
from collections.abc import Collection, Generator
from urllib.parse import urlparse

import boto3
import pytest
from botocore.config import Config
from botocore.exceptions import ClientError

DEFAULT_ENDPOINT = "http://localhost:8080"
DEFAULT_REGION = "us-east-1"

DUMMY_ROLE_ARN = "arn:aws:iam::123456789012:role/statehelm-test-role"
UNKNOWN_STATE_MACHINE_ARN = (
    "arn:aws:states:us-east-1:123456789012:stateMachine:does-not-exist-0000"
)
UNKNOWN_EXECUTION_ARN = (
    "arn:aws:states:us-east-1:123456789012:execution:does-not-exist-0000:exec-0000"
)

PASS_DEFINITION = json.dumps(
    {
        "Comment": "Simple Pass state machine for boto3 conformance tests",
        "StartAt": "Hello",
        "States": {
            "Hello": {
                "Type": "Pass",
                "Result": {"ok": True},
                "End": True,
            }
        },
    }
)

UPDATED_PASS_DEFINITION = json.dumps(
    {
        "Comment": "Updated Pass state machine for boto3 conformance tests",
        "StartAt": "HelloUpdated",
        "States": {
            "HelloUpdated": {
                "Type": "Pass",
                "Result": {"ok": True, "version": 2},
                "End": True,
            }
        },
    }
)

WAIT_DEFINITION = json.dumps(
    {
        "Comment": "Wait state machine for StopExecution tests",
        "StartAt": "Hold",
        "States": {
            "Hold": {
                "Type": "Wait",
                "Seconds": 60,
                "Next": "Done",
            },
            "Done": {
                "Type": "Succeed",
            },
        },
    }
)

INVALID_ASL_DEFINITION = json.dumps(
    {
        "StartAt": "MissingState",
        "States": {},
    }
)


def unique_name(prefix: str) -> str:
    """Return a unique AWS-safe resource name for test isolation."""
    return f"{prefix}-{uuid.uuid4().hex[:10]}"


def assert_aws_error(
    exc_info: pytest.ExceptionInfo[ClientError],
    expected_codes: str | Collection[str],
) -> None:
    """Assert that a boto3 ClientError carries one of the expected AWS error codes."""
    codes = {expected_codes} if isinstance(expected_codes, str) else set(expected_codes)
    response = exc_info.value.response
    actual_code = response.get("Error", {}).get("Code")
    assert actual_code in codes, (
        f"Expected AWS error code in {sorted(codes)}, got {actual_code!r} "
        f"(full response: {response})"
    )
    request_id = response.get("ResponseMetadata", {}).get("RequestId")
    assert request_id, f"Missing RequestId in ResponseMetadata: {response}"


def _check_endpoint_reachable(endpoint_url: str, timeout_seconds: float = 2.0) -> None:
    parsed = urlparse(endpoint_url)
    host = parsed.hostname
    if not host:
        pytest.skip(f"Invalid STATEHELM_ENDPOINT URL: {endpoint_url!r}")
    port = parsed.port or (443 if parsed.scheme == "https" else 80)
    try:
        with socket.create_connection((host, port), timeout=timeout_seconds):
            return
    except OSError as exc:
        pytest.skip(
            f"Statehelm endpoint unreachable at {endpoint_url} ({exc}). "
            "Start statehelm-app or set STATEHELM_ENDPOINT."
        )


@pytest.fixture(scope="session")
def statehelm_endpoint() -> str:
    """Resolve and verify reachability of the Statehelm HTTP endpoint."""
    endpoint = os.environ.get("STATEHELM_ENDPOINT", DEFAULT_ENDPOINT)
    _check_endpoint_reachable(endpoint)
    return endpoint


@pytest.fixture(scope="session")
def client(statehelm_endpoint: str):
    """Return a boto3 Step Functions client pointed at the Statehelm endpoint."""
    return boto3.client(
        "stepfunctions",
        endpoint_url=statehelm_endpoint,
        region_name=DEFAULT_REGION,
        aws_access_key_id="test",
        aws_secret_access_key="test",
        config=Config(
            inject_host_prefix=False,
            retries={"max_attempts": 1},
        ),
    )


@pytest.fixture
def created_state_machines(client) -> Generator[list[str], None, None]:
    """Track state machine ARNs created in a test and best-effort delete them afterward."""
    arns: list[str] = []
    yield arns
    for arn in reversed(arns):
        try:
            client.delete_state_machine(stateMachineArn=arn)
        except ClientError:
            pass
