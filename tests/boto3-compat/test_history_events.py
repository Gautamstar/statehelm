"""Boto3 conformance tests for the event shapes returned by GetExecutionHistory.

boto3 drops response fields that are not in the AWS service model, so a wrongly named or typed
field shows up here as a missing detail instead of an error.
"""

from __future__ import annotations

import json
import time

import pytest

from conftest import DUMMY_ROLE_ARN, WAIT_DEFINITION, unique_name

# Loopback is refused by the default SSRF guard and nothing listens on port 1, so this task always fails.
FAILING_RESOURCE = "http://127.0.0.1:1/fail"

ALL_PASSING_TYPES = {
    "StartAt": "Receive",
    "States": {
        "Receive": {"Type": "Pass", "Result": {"n": 2}, "ResultPath": "$.received", "Next": "Route"},
        "Route": {
            "Type": "Choice",
            "Choices": [{"Variable": "$.received.n", "NumericEquals": 2, "Next": "Pause"}],
            "Default": "Finish",
        },
        "Pause": {"Type": "Wait", "Seconds": 0, "Next": "Both"},
        "Both": {
            "Type": "Parallel",
            "Branches": [{"StartAt": "Left", "States": {"Left": {"Type": "Pass", "End": True}}}],
            "ResultPath": "$.both",
            "Next": "Each",
        },
        "Each": {
            "Type": "Map",
            "ItemsPath": "$.items",
            "ItemProcessor": {"StartAt": "Item", "States": {"Item": {"Type": "Pass", "End": True}}},
            "ResultPath": "$.each",
            "Next": "Finish",
        },
        "Finish": {"Type": "Succeed"},
    },
}

FAILING_TASK = {"StartAt": "Call", "States": {"Call": {"Type": "Task", "Resource": FAILING_RESOURCE, "End": True}}}


def _caught(state: dict) -> dict:
    state = {**state, "Catch": [{"ErrorEquals": ["States.ALL"], "Next": "Recovered"}], "End": True}
    return {"StartAt": "Outer", "States": {"Outer": state, "Recovered": {"Type": "Pass", "End": True}}}


CAUGHT_PARALLEL = _caught({"Type": "Parallel", "Branches": [FAILING_TASK]})
CAUGHT_MAP = _caught({"Type": "Map", "ItemsPath": "$.items", "ItemProcessor": FAILING_TASK})


@pytest.fixture
def raw_histories(client):
    """Collect the undecoded GetExecutionHistory bodies, before boto3 drops unknown fields."""
    bodies: list[dict] = []

    def collect(response_dict, **_):
        bodies.append(json.loads(response_dict["body"]))

    client.meta.events.register("before-parse.sfn.GetExecutionHistory", collect)
    yield bodies
    client.meta.events.unregister("before-parse.sfn.GetExecutionHistory", collect)


def _start(client, created_state_machines, definition, payload) -> str:
    machine = client.create_state_machine(
        name=unique_name("sm-history"),
        definition=definition if isinstance(definition, str) else json.dumps(definition),
        roleArn=DUMMY_ROLE_ARN,
    )["stateMachineArn"]
    created_state_machines.append(machine)
    return client.start_execution(stateMachineArn=machine, input=json.dumps(payload))["executionArn"]


def _finished_history(client, arn: str, expected_status: str) -> list[dict]:
    deadline = time.monotonic() + 20.0
    status = client.describe_execution(executionArn=arn)["status"]
    while status == "RUNNING" and time.monotonic() < deadline:
        time.sleep(0.1)
        status = client.describe_execution(executionArn=arn)["status"]
    assert status == expected_status
    return client.get_execution_history(executionArn=arn, maxResults=1000)["events"]


def _of_type(events: list[dict], event_type: str) -> list[dict]:
    return [e for e in events if e["type"] == event_type]


def _assert_matches_model(client, raw_histories: list[dict]) -> None:
    """Every raw event uses only AWS event types and fields, with AWS JSON types and required members."""
    model = client.meta.service_model
    event_shape = model.shape_for("HistoryEvent")
    event_types = set(model.shape_for("HistoryEventType").enum)
    json_types = {"string": str, "integer": int, "long": int, "boolean": bool, "timestamp": (int, float)}

    def check(value, shape, path):
        if shape.type_name != "structure":
            assert isinstance(value, json_types[shape.type_name]), f"{path} is {value!r}, not {shape.type_name}"
            return
        assert isinstance(value, dict), f"{path} is {value!r}, not a structure"
        assert not set(value) - set(shape.members), f"{path} has fields unknown to AWS: {value}"
        assert not set(shape.required_members) - set(value), f"{path} lacks required fields: {value}"
        for key, item in value.items():
            check(item, shape.members[key], f"{path}.{key}")

    events = [event for body in raw_histories for event in body["events"]]
    assert events
    for event in events:
        assert event["type"] in event_types, f"{event['type']} is not an AWS event type"
        check(event, event_shape, event["type"])


def test_history_keeps_state_names_input_and_output(client, created_state_machines, raw_histories):
    payload = {"order": "a-1", "items": [1]}
    arn = _start(client, created_state_machines, ALL_PASSING_TYPES, payload)
    events = _finished_history(client, arn, "SUCCEEDED")

    assert json.loads(events[0]["executionStartedEventDetails"]["input"]) == payload

    names = {"Pass": ["Receive", "Left", "Item"], "Choice": ["Route"], "Wait": ["Pause"],
             "Parallel": ["Both"], "Map": ["Each"], "Succeed": ["Finish"]}
    for kind, expected in names.items():
        entered = [e["stateEnteredEventDetails"] for e in _of_type(events, f"{kind}StateEntered")]
        exited = [e["stateExitedEventDetails"] for e in _of_type(events, f"{kind}StateExited")]
        assert [d["name"] for d in entered] == expected
        assert [d["name"] for d in exited] == expected
        for d in entered:
            json.loads(d["input"])
        for d in exited:
            json.loads(d["output"])

    received = {**payload, "received": {"n": 2}}
    assert json.loads(_of_type(events, "PassStateEntered")[0]["stateEnteredEventDetails"]["input"]) == payload
    assert json.loads(_of_type(events, "PassStateExited")[0]["stateExitedEventDetails"]["output"]) == received
    assert json.loads(_of_type(events, "MapStateExited")[0]["stateExitedEventDetails"]["output"])["each"] == [1]

    assert events[-1]["type"] == "ExecutionSucceeded"
    final = json.loads(events[-1]["executionSucceededEventDetails"]["output"])
    assert final == json.loads(client.describe_execution(executionArn=arn)["output"])
    _assert_matches_model(client, raw_histories)


def test_history_of_a_failed_task(client, created_state_machines, raw_histories):
    arn = _start(client, created_state_machines, FAILING_TASK, {})
    events = _finished_history(client, arn, "FAILED")

    entered = _of_type(events, "TaskStateEntered")[0]["stateEnteredEventDetails"]
    assert entered["name"] == "Call"
    assert json.loads(entered["input"]) == {}
    failed = _of_type(events, "TaskFailed")[0]["taskFailedEventDetails"]
    assert failed["resourceType"] == "http"
    assert failed["resource"] == FAILING_RESOURCE
    assert failed["error"] == "States.TaskFailed"
    assert failed["cause"]
    assert events[-1]["executionFailedEventDetails"]["error"] == "States.TaskFailed"
    _assert_matches_model(client, raw_histories)


@pytest.mark.parametrize("kind, definition", [("Parallel", CAUGHT_PARALLEL), ("Map", CAUGHT_MAP)])
def test_history_of_a_caught_container_failure(client, created_state_machines, raw_histories, kind, definition):
    arn = _start(client, created_state_machines, definition, {"items": [1]})
    events = _finished_history(client, arn, "SUCCEEDED")

    assert len(_of_type(events, f"{kind}StateFailed")) == 1
    exited = _of_type(events, f"{kind}StateExited")[0]["stateExitedEventDetails"]
    assert exited["name"] == "Outer"
    assert json.loads(exited["output"])["Error"] == "States.TaskFailed"
    _assert_matches_model(client, raw_histories)


def test_history_of_a_stopped_execution(client, created_state_machines, raw_histories):
    arn = _start(client, created_state_machines, WAIT_DEFINITION, {})
    client.stop_execution(executionArn=arn, error="UserCancelled", cause="not needed")
    without_reason = _start(client, created_state_machines, WAIT_DEFINITION, {})
    client.stop_execution(executionArn=without_reason)

    events = _finished_history(client, arn, "ABORTED")
    assert events[-1]["type"] == "ExecutionAborted"
    assert events[-1]["executionAbortedEventDetails"] == {"error": "UserCancelled", "cause": "not needed"}
    assert _finished_history(client, without_reason, "ABORTED")[-1]["type"] == "ExecutionAborted"
    _assert_matches_model(client, raw_histories)
