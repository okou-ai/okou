"""Expensify routing, credential placement and permission boundaries."""

import json
from unittest.mock import AsyncMock, patch
from urllib.parse import parse_qs, urlencode

import pytest
from mitmproxy import http

import auth
import expensify
import mitm_addon
from tests.auth_endpoint_helpers import FakeAuthEndpoint, firewall_auth_success_response
from tests.request_handler_helpers import _single_firewall_sandbox, _write_registry

_READ = {"type": "get", "inputSettings": {"type": "policyList"}}


def _body(job: dict) -> bytes:
    return urlencode({"requestJobDescription": json.dumps(job)}).encode()


@pytest.mark.parametrize(
    ("route", "job", "allowed"),
    [
        ("policies-list", _READ, True),
        ("policies-list", {"type": "create", "inputSettings": {"type": "expenses"}}, False),
        ("policies-list", {**_READ, "onFinish": [{"actionName": "email"}]}, False),
        (
            "policies-list",
            {"type": "get", "inputSettings": {"type": "policyList", "futureWrite": True}},
            False,
        ),
        (
            "policies-get",
            {"type": "get", "inputSettings": {"type": "policy", "policyIDList": ["1"]}},
            True,
        ),
        (
            "domain-cards-list",
            {"type": "get", "inputSettings": {"type": "domainCardList", "domain": "example.com"}},
            True,
        ),
        ("expenses-create", {"type": "create", "inputSettings": {"type": "expenses"}}, True),
        (
            "reports-export",
            {
                "type": "file",
                "inputSettings": {"type": "combinedReportData"},
                "onFinish": [{"actionName": "email"}],
            },
            True,
        ),
        (
            "files-download",
            {"type": "download", "fileName": "report.csv", "fileSystem": "integrationServer"},
            True,
        ),
        ("future-operation", _READ, False),
    ],
)
def test_validates_job_before_attaching_credentials(route, job, allowed):
    args = {
        "firewall_name": "expensify",
        "firewall_base": expensify.ROUTE_BASE + route,
        "url": expensify.ENDPOINT,
        "method": "POST",
        "headers": [
            ("Content-Type", "application/x-www-form-urlencoded"),
            (expensify.HEADER_NAME, "host-only-token"),
        ],
        "body": _body({**job, "credentials": {"partnerUserSecret": "discard"}}),
    }
    if not allowed:
        with pytest.raises(ValueError, match="Expensify"):
            expensify.prepare_request(**args)
        return
    headers, body = expensify.prepare_request(**args)
    assert body is not None
    parsed = json.loads(parse_qs(body.decode())["requestJobDescription"][0])
    assert parsed["credentials"] == {"authToken": "host-only-token"}
    assert all(key.lower() != expensify.HEADER_NAME.lower() for key, _ in headers)


@pytest.mark.parametrize(
    "body",
    [
        b'requestJobDescription={"type":"create","type":"get","inputSettings":{"type":"policyList"}}',
        _body(_READ) + b"&requestJobDescription=%7B%7D",
        _body(_READ) + b"&onFinish=email",
        b"requestJobDescription=%FF",
    ],
)
def test_rejects_ambiguous_form_and_json(body):
    with pytest.raises((ValueError, UnicodeError)):
        expensify.prepare_request(
            firewall_name="expensify",
            firewall_base=expensify.ROUTE_BASE + "policies-list",
            url=expensify.ENDPOINT,
            method="POST",
            headers=[
                ("Content-Type", "application/x-www-form-urlencoded"),
                (expensify.HEADER_NAME, "secret"),
            ],
            body=body,
        )


@pytest.mark.parametrize("attempt", ["read", "write-through-read", "ungranted-write"])
async def test_real_request_hook_enforces_permission_and_dispatch(
    tmp_path, real_flow, mitm_ctx, attempt
):
    route = "expenses-create" if attempt == "ungranted-write" else "policies-list"
    job = _READ if attempt == "read" else {"type": "create", "inputSettings": {"type": "expenses"}}
    permission = "expenses-create" if route == "expenses-create" else "policies-read"
    registry = _write_registry(
        tmp_path,
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            firewall_name="expensify",
            api_entry={
                "base": expensify.ROUTE_BASE + route,
                "auth": {
                    "base": expensify.ENDPOINT,
                    "headers": {expensify.HEADER_NAME: "${{ secrets.EXPENSIFY_TOKEN }}"},
                },
                "permissions": [{"name": permission, "rules": ["POST /"]}],
            },
            network_policy={
                "allow": ["policies-read"],
                "deny": ["expenses-create"],
                "ask": [],
                "unknownPolicy": "deny",
            },
        ),
    )
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="integrations.expensify.com",
        path="/__okou/expensify/v1/" + route,
    )
    flow.request.method = "POST"
    flow.request.headers["Content-Type"] = "application/x-www-form-urlencoded"
    flow.request.content = _body(job)
    endpoint = FakeAuthEndpoint()
    endpoint.queue_json_response(
        {
            **firewall_auth_success_response({expensify.HEADER_NAME: "managed-token"}),
            "base": expensify.ENDPOINT,
        }
    )
    forward = AsyncMock(
        return_value=(200, b'{"responseCode":200}', http.Headers(content_type="application/json"))
    )
    with (
        endpoint.run(),
        mitm_ctx(registry_path=str(registry), api_url=endpoint.api_url),
        patch.object(auth, "forward_request", forward),
    ):
        await mitm_addon.request(flow)
    assert flow.response is not None
    if attempt != "read":
        forward.assert_not_awaited()
        assert flow.response.status_code >= 400
        return
    forward.assert_awaited_once()
    args = forward.call_args.args
    assert args[:2] == (expensify.ENDPOINT, "POST")
    assert expensify.HEADER_NAME not in dict(args[2])
    assert json.loads(parse_qs(args[3].decode())["requestJobDescription"][0])["credentials"] == {
        "authToken": "managed-token"
    }
    assert flow.response.status_code == 200
