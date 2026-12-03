"""Boto3 conformance tests for tagging, definition validation and version listing."""

from __future__ import annotations

import pytest
from botocore.exceptions import ClientError

from conftest import (
    DUMMY_ROLE_ARN,
    INVALID_ASL_DEFINITION,
    PASS_DEFINITION,
    UNKNOWN_STATE_MACHINE_ARN,
    assert_aws_error,
    unique_name,
)


@pytest.fixture
def machine_arn(client, created_state_machines) -> str:
    arn = client.create_state_machine(
        name=unique_name("sm-tags"), definition=PASS_DEFINITION, roleArn=DUMMY_ROLE_ARN
    )["stateMachineArn"]
    created_state_machines.append(arn)
    return arn


def test_tag_list_and_untag_resource(client, machine_arn):
    client.tag_resource(
        resourceArn=machine_arn,
        tags=[{"key": "env", "value": "dev"}, {"key": "team", "value": "a"}],
    )
    client.tag_resource(resourceArn=machine_arn, tags=[{"key": "env", "value": "prod"}])
    tags = client.list_tags_for_resource(resourceArn=machine_arn)["tags"]
    assert {t["key"]: t["value"] for t in tags} == {"env": "prod", "team": "a"}

    client.untag_resource(resourceArn=machine_arn, tagKeys=["team", "missing"])
    tags = client.list_tags_for_resource(resourceArn=machine_arn)["tags"]
    assert tags == [{"key": "env", "value": "prod"}]


def test_create_state_machine_stores_tags(client, created_state_machines):
    arn = client.create_state_machine(
        name=unique_name("sm-create-tags"),
        definition=PASS_DEFINITION,
        roleArn=DUMMY_ROLE_ARN,
        tags=[{"key": "owner", "value": "me"}],
    )["stateMachineArn"]
    created_state_machines.append(arn)
    assert client.list_tags_for_resource(resourceArn=arn)["tags"] == [{"key": "owner", "value": "me"}]


def test_tag_resource_rejects_more_than_fifty_tags(client, machine_arn):
    client.tag_resource(
        resourceArn=machine_arn, tags=[{"key": f"k{i}", "value": "v"} for i in range(50)]
    )
    with pytest.raises(ClientError) as exc_info:
        client.tag_resource(resourceArn=machine_arn, tags=[{"key": "one-too-many", "value": "v"}])
    assert_aws_error(exc_info, "TooManyTags")


def test_tag_operations_on_unknown_resource_fail(client):
    with pytest.raises(ClientError) as exc_info:
        client.list_tags_for_resource(resourceArn=UNKNOWN_STATE_MACHINE_ARN)
    assert_aws_error(exc_info, "ResourceNotFound")
    with pytest.raises(ClientError) as exc_info:
        client.tag_resource(resourceArn="not-an-arn", tags=[{"key": "a", "value": "b"}])
    assert_aws_error(exc_info, "InvalidArn")


def test_validate_state_machine_definition_ok(client):
    resp = client.validate_state_machine_definition(definition=PASS_DEFINITION, type="STANDARD")
    assert resp["result"] == "OK"
    assert resp["diagnostics"] == []


def test_validate_state_machine_definition_fail_reports_diagnostics(client):
    resp = client.validate_state_machine_definition(definition=INVALID_ASL_DEFINITION)
    assert resp["result"] == "FAIL"
    assert resp["diagnostics"]
    assert resp["diagnostics"][0]["severity"] == "ERROR"
    assert resp["diagnostics"][0]["message"]


def test_list_state_machine_versions_is_empty_for_unversioned_machine(client, machine_arn):
    assert client.list_state_machine_versions(stateMachineArn=machine_arn)["stateMachineVersions"] == []


def test_list_state_machine_versions_unknown_machine_fails(client):
    with pytest.raises(ClientError) as exc_info:
        client.list_state_machine_versions(stateMachineArn=UNKNOWN_STATE_MACHINE_ARN)
    assert_aws_error(exc_info, "StateMachineDoesNotExist")
