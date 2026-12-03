"""Focused AWS-aware rules for the standard compiled firewall matcher."""

from collections.abc import Iterable
from unittest.mock import patch

import pytest

import matching
from tests.aws_sigv4_helpers import (
    aws_sigv4_authorization,
    aws_sigv4_header_auth_headers,
    aws_sigv4_presigned_url,
)
from tests.firewall_helpers import firewall_api, firewall_permission, wrap_firewalls

_AWS_AUTH = {
    "awsSigv4": {
        "accessKeyId": "${{ secrets.AWS_ACCESS_KEY_ID }}",
        "secretAccessKey": "${{ secrets.AWS_SECRET_ACCESS_KEY }}",
    }
}


def _headers(
    *,
    host: str,
    service: str,
    content_type: str | None = None,
    extra: Iterable[tuple[str, str]] = (),
) -> tuple[tuple[str, str], ...]:
    return tuple(
        aws_sigv4_header_auth_headers(
            host=host,
            authorization=aws_sigv4_authorization(service=service),
            content_type=content_type,
            extra_headers=tuple(extra),
        )
    )


def _match(
    *,
    base: str,
    permissions: list[dict[str, object]],
    url: str,
    method: str,
    headers: tuple[tuple[str, str], ...],
    body: bytes | None = None,
    allow: Iterable[str] = (),
    deny: Iterable[str] = (),
    ask: Iterable[str] = (),
    unknown_policy: str = "ask",
    indexed: bool = True,
    aws_inspection_available: bool = True,
) -> object | None:
    firewalls = wrap_firewalls(
        [firewall_api(base, permissions, auth=_AWS_AUTH)],
        name="aws",
    )
    policies = {
        "aws": {
            "allow": list(allow),
            "deny": list(deny),
            "ask": list(ask),
            "unknownPolicy": unknown_policy,
        }
    }
    matcher = (
        matching.match_compiled_firewall_request
        if indexed
        else matching._match_compiled_firewall_request_linear
    )
    return matcher(
        url,
        method,
        matching.compile_firewalls(firewalls),
        policies,
        request_context=matching.FirewallRequestContext(
            headers=headers,
            body=body,
            aws_inspection_available=aws_inspection_available,
        ),
    )


def _assert_allowed(result: object, permission: str) -> None:
    assert isinstance(result, matching.FirewallAllow)
    assert result.permission == permission


def _assert_unknown(result: object) -> None:
    assert isinstance(result, matching.FirewallBlock)
    assert result.reason == "unknown_endpoint"
    assert result.permissions == ()


@pytest.mark.parametrize("indexed", [True, False])
@pytest.mark.parametrize(
    ("service", "available", "expected"),
    [("s3", True, "unsafe_path"), ("ec2", True, "allow"), ("s3", False, "allow")],
)
def test_uri_alias_compares_applicable_conditional_routes(
    indexed: bool, service: str, available: bool, expected: str
) -> None:
    with patch.object(matching, "parse_qsl", wraps=matching.parse_qsl) as selector_parse:
        result = _match(
            base="https://s3.example.com",
            permissions=[
                firewall_permission("ordinary", "GET /files/a"),
                firewall_permission("restricted", "GET /files/%61 AWS sigv4=s3"),
            ],
            url="https://s3.example.com/files/a",
            method="GET",
            headers=_headers(host="s3.example.com", service=service),
            allow=("ordinary",),
            deny=("restricted",),
            indexed=indexed,
            aws_inspection_available=available,
        )
    assert selector_parse.call_count == (1 if service == "s3" and available else 0)
    if expected == "allow":
        _assert_allowed(result, "ordinary")
    else:
        assert isinstance(result, matching.FirewallBlock)
        assert result.reason == "unsafe_path"


@pytest.mark.parametrize("indexed", [True, False])
@pytest.mark.parametrize("version", ["readable", "restricted"])
def test_uri_alias_reuses_query_selectors_without_losing_denied_routes(
    indexed: bool, version: str
) -> None:
    read_rule = "GET /files/a?versionId=* AWS sigv4=s3"
    with patch.object(matching, "parse_qsl", wraps=matching.parse_qsl) as selector_parse:
        result = _match(
            base="https://s3.example.com",
            permissions=[
                firewall_permission("read", read_rule),
                firewall_permission(
                    "restricted", "GET /files/%61?versionId=restricted AWS sigv4=s3"
                ),
            ],
            url=f"https://s3.example.com/files/a?versionId={version}",
            method="GET",
            headers=_headers(host="s3.example.com", service="s3"),
            allow=("read",),
            deny=("restricted",),
            indexed=indexed,
        )
    assert selector_parse.call_count == 1
    if version == "readable":
        assert isinstance(result, matching.FirewallAllow)
        assert result.permission == "read"
        assert result.rule == read_rule
    else:
        assert isinstance(result, matching.FirewallBlock)
        assert result.reason == "unsafe_path"


def test_query_action_distinguishes_ec2_permissions_with_index_parity() -> None:
    permissions = [
        firewall_permission(
            "describe-instances",
            "POST / AWS sigv4=ec2 action=DescribeInstances",
        ),
        firewall_permission(
            "start-instances",
            "POST / AWS sigv4=ec2 action=StartInstances",
        ),
    ]
    args = {
        "base": "https://ec2.amazonaws.com",
        "permissions": permissions,
        "url": ("https://ec2.amazonaws.com/?Action=DescribeInstances&Version=2016-11-15"),
        "method": "POST",
        "headers": _headers(host="ec2.amazonaws.com", service="ec2"),
        "allow": ("describe-instances",),
    }

    indexed = _match(**args)
    linear = _match(**args, indexed=False)

    _assert_allowed(indexed, "describe-instances")
    assert indexed == linear


@pytest.mark.parametrize("indexed", [True, False])
def test_action_rule_also_requires_declared_url_query(indexed: bool) -> None:
    permissions = [
        firewall_permission(
            "describe-instances",
            "POST /?Version=2016-11-15 AWS sigv4=ec2 action=DescribeInstances",
        )
    ]
    args = {
        "base": "https://ec2.amazonaws.com",
        "permissions": permissions,
        "method": "POST",
        "headers": _headers(host="ec2.amazonaws.com", service="ec2"),
        "allow": ("describe-instances",),
        "indexed": indexed,
    }

    _assert_allowed(
        _match(
            **args,
            url="https://ec2.amazonaws.com/?Action=DescribeInstances&Version=2016-11-15",
        ),
        "describe-instances",
    )
    for url in (
        "https://ec2.amazonaws.com/?Action=DescribeInstances",
        "https://ec2.amazonaws.com/?Action=DescribeInstances&Version=wrong",
        "https://ec2.amazonaws.com/?Action=DescribeInstances&Version=2016-11-15&Version=2016-11-15",
    ):
        _assert_unknown(_match(**args, url=url))

    body = b"Action=DescribeInstances"
    form_args = {
        **args,
        "headers": _headers(
            host="ec2.amazonaws.com",
            service="ec2",
            content_type="application/x-www-form-urlencoded",
            extra=(("Content-Length", str(len(body))),),
        ),
        "body": body,
    }
    _assert_allowed(
        _match(**form_args, url="https://ec2.amazonaws.com/?Version=2016-11-15"),
        "describe-instances",
    )
    _assert_unknown(_match(**form_args, url="https://ec2.amazonaws.com/"))


@pytest.mark.parametrize("indexed", [True, False])
def test_target_rule_also_requires_declared_url_query(indexed: bool) -> None:
    target = "DynamoDB_20120810.GetItem"
    permissions = [
        firewall_permission(
            "get-item",
            f"POST /?Version=2012-08-10 AWS sigv4=dynamodb target={target}",
        )
    ]
    args = {
        "base": "https://dynamodb.us-east-1.amazonaws.com",
        "permissions": permissions,
        "method": "POST",
        "headers": _headers(
            host="dynamodb.us-east-1.amazonaws.com",
            service="dynamodb",
            extra=(("X-Amz-Target", target),),
        ),
        "allow": ("get-item",),
        "indexed": indexed,
    }

    _assert_allowed(
        _match(**args, url="https://dynamodb.us-east-1.amazonaws.com/?Version=2012-08-10"),
        "get-item",
    )
    for url in (
        "https://dynamodb.us-east-1.amazonaws.com/",
        "https://dynamodb.us-east-1.amazonaws.com/?Version=wrong",
        "https://dynamodb.us-east-1.amazonaws.com/?Version=2012-08-10&Version=2012-08-10",
    ):
        _assert_unknown(_match(**args, url=url))


def test_path_only_rule_does_not_inspect_aws_query_context(monkeypatch) -> None:
    def reject_query_inspection(*args, **kwargs):
        raise AssertionError("path-only matching must not parse AWS selector context")

    monkeypatch.setattr(matching, "parse_qsl", reject_query_inspection)
    result = _match(
        base="https://s3.example.com",
        permissions=[firewall_permission("ordinary", "GET /files/{id}")],
        url="https://s3.example.com/files/object?caller=opaque%2Fdata",
        method="GET",
        headers=(),
        allow=("ordinary",),
    )
    _assert_allowed(result, "ordinary")


def test_query_action_inspects_form_body_at_most_once(monkeypatch) -> None:
    permissions = [
        firewall_permission(
            f"action-{index}",
            f"POST / AWS sigv4=ec2 action=Action{index}",
        )
        for index in range(256)
    ]
    inspection_count = 0
    original = matching._form_action_values

    def counting_form_action_values(headers, body):
        nonlocal inspection_count
        inspection_count += 1
        return original(headers, body)

    monkeypatch.setattr(matching, "_form_action_values", counting_form_action_values)

    result = _match(
        base="https://ec2.amazonaws.com",
        permissions=permissions,
        url="https://ec2.amazonaws.com/?Action=Action255",
        method="POST",
        headers=_headers(host="ec2.amazonaws.com", service="ec2"),
        allow=("action-255",),
    )

    _assert_allowed(result, "action-255")
    assert inspection_count == 1


@pytest.mark.parametrize("indexed", [True, False])
def test_form_action_matches_iam_and_uninspectable_body_fails_closed(indexed: bool) -> None:
    body = b"Action=ListUsers&Version=2010-05-08"
    permissions = [
        firewall_permission(
            "list-users",
            "POST / AWS sigv4=iam action=ListUsers",
        )
    ]
    headers = _headers(
        host="iam.amazonaws.com",
        service="iam",
        content_type="application/x-www-form-urlencoded; charset=utf-8",
        extra=(("Content-Length", str(len(body))),),
    )

    allowed = _match(
        base="https://iam.amazonaws.com",
        permissions=permissions,
        url="https://iam.amazonaws.com/",
        method="POST",
        headers=headers,
        body=body,
        allow=("list-users",),
        indexed=indexed,
    )
    missing_body = _match(
        base="https://iam.amazonaws.com",
        permissions=permissions,
        url="https://iam.amazonaws.com/",
        method="POST",
        headers=headers,
        allow=("list-users",),
        indexed=indexed,
    )

    _assert_allowed(allowed, "list-users")
    _assert_unknown(missing_body)
    assert isinstance(missing_body, matching.FirewallBlock)
    assert missing_body.aws_sigv4_body_pending


@pytest.mark.parametrize("indexed", [True, False])
@pytest.mark.parametrize("body", [None, b""], ids=["unavailable", "empty"])
@pytest.mark.parametrize(
    ("lengths", "allowed"),
    [
        pytest.param((), True, id="missing"),
        pytest.param(("0",), True, id="zero"),
        pytest.param((" \t000\t ",), True, id="zero-with-optional-whitespace"),
        pytest.param(("0, 000", "00"), True, id="repeated-zero"),
        pytest.param(("1",), False, id="positive"),
        pytest.param(("001",), False, id="leading-zero-positive"),
        pytest.param(("1, 01", "001"), False, id="repeated-positive"),
        pytest.param(("0, 1",), False, id="conflicting-comma-list"),
        pytest.param(("0", "1"), False, id="conflicting-fields"),
        pytest.param(("",), False, id="empty-field"),
        pytest.param(("0,",), False, id="empty-list-part"),
        pytest.param(("+0",), False, id="signed-zero"),
        pytest.param(("-1",), False, id="negative"),
        pytest.param(("\u0660",), False, id="unicode-zero"),
        pytest.param(("\v0",), False, id="non-http-whitespace"),
        pytest.param(("9" * 5000,), False, id="long-positive"),
        pytest.param(("0" * 5000,), True, id="long-zero"),
        pytest.param(("0" * 5000 + "1",), False, id="long-leading-zero-positive"),
    ],
)
def test_query_action_requires_no_declared_body(
    indexed: bool,
    body: bytes | None,
    lengths: tuple[str, ...],
    allowed: bool,
) -> None:
    result = _match(
        base="https://sts.amazonaws.com",
        permissions=[
            firewall_permission("identity", "POST / AWS sigv4=sts action=GetCallerIdentity")
        ],
        url="https://sts.amazonaws.com/?Action=GetCallerIdentity",
        method="POST",
        headers=_headers(
            host="sts.amazonaws.com",
            service="sts",
            extra=tuple(("cOnTeNt-LeNgTh", value) for value in lengths),
        ),
        body=body,
        allow=("identity",),
        indexed=indexed,
    )

    if allowed:
        _assert_allowed(result, "identity")
    else:
        _assert_unknown(result)


def test_conflicting_query_and_form_actions_fail_closed() -> None:
    body = b"Action=DeleteUser&Version=2010-05-08"
    permissions = [
        firewall_permission(
            "list-users",
            "POST / AWS sigv4=iam action=ListUsers",
        )
    ]
    headers = _headers(
        host="iam.amazonaws.com",
        service="iam",
        content_type="application/x-www-form-urlencoded",
        extra=(("Content-Length", str(len(body))),),
    )

    result = _match(
        base="https://iam.amazonaws.com",
        permissions=permissions,
        url="https://iam.amazonaws.com/?Action=ListUsers",
        method="POST",
        headers=headers,
        body=body,
        allow=("list-users",),
    )

    _assert_unknown(result)


def test_json_target_requires_one_exact_header() -> None:
    target = "DynamoDB_20120810.GetItem"
    permissions = [
        firewall_permission(
            "get-item",
            f"POST / AWS sigv4=dynamodb target={target}",
        )
    ]
    base_headers = _headers(
        host="dynamodb.us-east-1.amazonaws.com",
        service="dynamodb",
        extra=(("X-Amz-Target", target),),
    )

    allowed = _match(
        base="https://dynamodb.us-east-1.amazonaws.com",
        permissions=permissions,
        url="https://dynamodb.us-east-1.amazonaws.com/",
        method="POST",
        headers=base_headers,
        allow=("get-item",),
    )
    duplicate = _match(
        base="https://dynamodb.us-east-1.amazonaws.com",
        permissions=permissions,
        url="https://dynamodb.us-east-1.amazonaws.com/",
        method="POST",
        headers=(*base_headers, ("x-amz-target", target)),
        allow=("get-item",),
    )

    _assert_allowed(allowed, "get-item")
    _assert_unknown(duplicate)


def test_s3_rest_query_selector_does_not_fall_through_to_base_operation() -> None:
    permissions = [
        firewall_permission(
            "get-object",
            "GET /{Bucket}/{Key+} AWS sigv4=s3",
        ),
        firewall_permission(
            "get-object-acl",
            "GET /{Bucket}/{Key+}?acl AWS sigv4=s3",
        ),
        firewall_permission(
            "get-object-version",
            "GET /{Bucket}/{Key+}?versionId=* AWS sigv4=s3",
        ),
    ]
    headers = _headers(host="s3.amazonaws.com", service="s3")

    acl = _match(
        base="https://s3.amazonaws.com",
        permissions=permissions,
        url="https://s3.amazonaws.com/bucket/key?acl",
        method="GET",
        headers=headers,
        allow=("get-object-acl",),
    )
    version = _match(
        base="https://s3.amazonaws.com",
        permissions=permissions,
        url="https://s3.amazonaws.com/bucket/key?versionId=v1",
        method="GET",
        headers=headers,
        allow=("get-object-version",),
    )
    duplicate_version = _match(
        base="https://s3.amazonaws.com",
        permissions=permissions,
        url="https://s3.amazonaws.com/bucket/key?versionId=v1&versionId=v2",
        method="GET",
        headers=headers,
        allow=("get-object-version",),
    )
    unknown_selector = _match(
        base="https://s3.amazonaws.com",
        permissions=permissions,
        url="https://s3.amazonaws.com/bucket/key?torrent",
        method="GET",
        headers=headers,
        allow=("get-object",),
    )

    _assert_allowed(acl, "get-object-acl")
    _assert_allowed(version, "get-object-version")
    _assert_unknown(duplicate_version)
    _assert_unknown(unknown_selector)


def test_s3_permission_selecting_headers_fail_closed() -> None:
    permissions = [
        firewall_permission(
            "put-object",
            "PUT /{Bucket}/{Key+} AWS sigv4=s3",
        )
    ]
    for header_name, header_value in (
        ("X-Amz-Copy-Source", "/source/key"),
        ("X-Amz-Bypass-Governance-Retention", "true"),
    ):
        result = _match(
            base="https://s3.amazonaws.com",
            permissions=permissions,
            url="https://s3.amazonaws.com/bucket/key",
            method="PUT",
            headers=_headers(
                host="s3.amazonaws.com",
                service="s3",
                extra=((header_name, header_value),),
            ),
            allow=("put-object",),
        )

        _assert_unknown(result)


def test_aws_rule_requires_matching_valid_sigv4_service() -> None:
    permissions = [
        firewall_permission(
            "describe-instances",
            "POST / AWS sigv4=ec2 action=DescribeInstances",
        )
    ]
    result = _match(
        base="https://ec2.amazonaws.com",
        permissions=permissions,
        url="https://ec2.amazonaws.com/?Action=DescribeInstances",
        method="POST",
        headers=_headers(host="ec2.amazonaws.com", service="iam"),
        allow=("describe-instances",),
    )

    _assert_unknown(result)


def test_unavailable_aws_inspection_rejects_presigned_query_rule() -> None:
    permissions = [
        firewall_permission(
            "describe-instances",
            "POST / AWS sigv4=ec2 action=DescribeInstances",
        )
    ]
    result = _match(
        base="https://ec2.amazonaws.com",
        permissions=permissions,
        url=aws_sigv4_presigned_url(
            "ec2.amazonaws.com",
            service="ec2",
            leading_query="Action=DescribeInstances",
        ),
        method="POST",
        headers=(),
        allow=("describe-instances",),
        aws_inspection_available=False,
    )

    _assert_unknown(result)


@pytest.mark.parametrize("indexed", [True, False])
@pytest.mark.parametrize("allowed_first", [True, False])
@pytest.mark.parametrize(
    "alias_rule",
    [
        "POST / AWS sigv4=ec2 action=DescribeInstances",
        "POST / AWS action=DescribeInstances sigv4=ec2",
    ],
)
def test_duplicate_aws_permissions_follow_allow_first(
    indexed: bool, allowed_first: bool, alias_rule: str
) -> None:
    primary = firewall_permission(
        "describe-primary", "POST / AWS sigv4=ec2 action=DescribeInstances"
    )
    alias = firewall_permission("describe-alias", alias_rule)
    permissions = [primary, alias] if allowed_first else [alias, primary]

    result = _match(
        base="https://ec2.amazonaws.com",
        permissions=permissions,
        url="https://ec2.amazonaws.com/?Action=DescribeInstances",
        method="POST",
        headers=_headers(host="ec2.amazonaws.com", service="ec2"),
        allow=("describe-primary",),
        deny=("describe-alias",),
        indexed=indexed,
    )

    _assert_allowed(result, "describe-primary")


@pytest.mark.parametrize("blocked_state", ["deny", "ask"])
def test_same_aws_permission_in_allow_and_blocked_state_stays_blocked(
    blocked_state: str,
) -> None:
    result = _match(
        base="https://ec2.amazonaws.com",
        permissions=[
            firewall_permission(
                "describe-instances", "POST / AWS sigv4=ec2 action=DescribeInstances"
            )
        ],
        url="https://ec2.amazonaws.com/?Action=DescribeInstances",
        method="POST",
        headers=_headers(host="ec2.amazonaws.com", service="ec2"),
        allow=("describe-instances",),
        deny=("describe-instances",) if blocked_state == "deny" else (),
        ask=("describe-instances",) if blocked_state == "ask" else (),
    )

    assert isinstance(result, matching.FirewallBlock)
    assert result.reason == "permission_denied"
    assert result.permissions == ("describe-instances",)


def test_different_aws_action_does_not_inherit_allowed_alias() -> None:
    permissions = [
        firewall_permission("describe-instances", "POST / AWS sigv4=ec2 action=DescribeInstances"),
        firewall_permission("start-instances", "POST / AWS sigv4=ec2 action=StartInstances"),
    ]
    result = _match(
        base="https://ec2.amazonaws.com",
        permissions=permissions,
        url="https://ec2.amazonaws.com/?Action=StartInstances",
        method="POST",
        headers=_headers(host="ec2.amazonaws.com", service="ec2"),
        allow=("describe-instances",),
        deny=("start-instances",),
    )

    assert isinstance(result, matching.FirewallBlock)
    assert result.reason == "permission_denied"
    assert result.permissions == ("start-instances",)


def test_more_specific_aws_base_deny_blocks_broad_base_allow() -> None:
    rule = "POST / AWS sigv4=ec2 action=DescribeInstances"
    firewalls = wrap_firewalls(
        [
            firewall_api(
                "https://{awsHost+}.amazonaws.com",
                [firewall_permission("broad", rule)],
                auth=_AWS_AUTH,
            ),
            firewall_api(
                "https://ec2.amazonaws.com",
                [firewall_permission("specific", rule)],
                auth=_AWS_AUTH,
            ),
        ],
        name="aws",
    )
    result = matching.match_compiled_firewall_request(
        "https://ec2.amazonaws.com/?Action=DescribeInstances",
        "POST",
        matching.compile_firewalls(firewalls),
        {"aws": {"allow": ["broad"], "deny": ["specific"], "unknownPolicy": "ask"}},
        request_context=matching.FirewallRequestContext(
            headers=_headers(host="ec2.amazonaws.com", service="ec2")
        ),
    )

    assert isinstance(result, matching.FirewallBlock)
    assert result.reason == "permission_denied"
    assert result.permissions == ("specific",)


def test_more_specific_aws_rule_deny_blocks_broad_rule_allow() -> None:
    result = _match(
        base="https://ec2.amazonaws.com",
        permissions=[
            firewall_permission("broad", "POST /{rest*} AWS sigv4=ec2 action=DescribeInstances"),
            firewall_permission("specific", "POST / AWS sigv4=ec2 action=DescribeInstances"),
        ],
        url="https://ec2.amazonaws.com/?Action=DescribeInstances",
        method="POST",
        headers=_headers(host="ec2.amazonaws.com", service="ec2"),
        allow=("broad",),
        deny=("specific",),
    )

    assert isinstance(result, matching.FirewallBlock)
    assert result.reason == "permission_denied"
    assert result.permissions == ("specific",)


def test_distinct_aws_rule_methods_keep_allowed_permission() -> None:
    permissions = [
        firewall_permission(
            "describe-primary",
            "POST / AWS sigv4=ec2 action=DescribeInstances",
        ),
        firewall_permission(
            "describe-any",
            "ANY / AWS sigv4=ec2 action=DescribeInstances",
        ),
    ]

    result = _match(
        base="https://ec2.amazonaws.com",
        permissions=permissions,
        url="https://ec2.amazonaws.com/?Action=DescribeInstances",
        method="POST",
        headers=_headers(host="ec2.amazonaws.com", service="ec2"),
        allow=("describe-primary",),
        deny=("describe-any",),
    )

    _assert_allowed(result, "describe-primary")


def test_aws_rule_on_non_sigv4_api_is_malformed_firewall_config() -> None:
    firewalls = wrap_firewalls(
        [
            firewall_api(
                "https://api.example.com",
                [
                    firewall_permission(
                        "describe-instances",
                        "POST / AWS sigv4=ec2 action=DescribeInstances",
                    )
                ],
            )
        ],
        name="aws",
    )
    result = matching.match_compiled_firewall_request(
        "https://api.example.com/?Action=DescribeInstances",
        "POST",
        matching.compile_firewalls(firewalls),
        {
            "aws": {
                "allow": ["describe-instances"],
                "deny": [],
                "ask": [],
                "unknownPolicy": "allow",
            }
        },
        request_context=matching.FirewallRequestContext(
            headers=_headers(host="api.example.com", service="ec2")
        ),
    )

    assert isinstance(result, matching.FirewallBlock)
    assert result.reason == "malformed_firewall_config"
