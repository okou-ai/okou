"""Recovery decisions through HTTP terminal hooks and the private control socket."""

import pytest
from mitmproxy.flow import Error

import flow_metadata_keys as metadata_keys
import mitm_addon
import registry
from tests.control_helpers import control_request, exchange
from tests.run_usage_helpers import control as control
from tests.run_usage_helpers import read_network, read_usage, write_registration

_CODEX = "model-provider:codex-oauth-token"
_AGY = "model-provider:antigravity"
_CHECK = "https://chatgpt.com/backend-api/wham/accounts/check"
_CLOUD = "https://daily-cloudcode-pa.googleapis.com/v1internal:"
_EMPTY = {"state": "available", "runId": "run-1"}


@pytest.fixture
def terminal(control, tmp_path, real_flow, mitm_ctx):
    path = write_registration(tmp_path)
    registry.load_registry_state(str(path))

    def send(
        url=_CHECK,
        *,
        method="GET",
        owner=_CODEX,
        action="ALLOW",
        status=502,
        error="auth_failed",
        interrupted=False,
        run_id="run-1",
    ):
        # The terminal hook must use captured identity, even when auth has
        # replaced the upstream request. No network log path is installed.
        flow = real_flow(method=method, response_status=status)
        flow.metadata.update(
            {
                metadata_keys.SANDBOX_RUN_ID: run_id,
                metadata_keys.ORIGINAL_URL: url,
                metadata_keys.TRUSTED_AUTHORITY_HOST: url.split("/")[2].split(":")[0],
                metadata_keys.FIREWALL_BASE: "https://managed.example",
                metadata_keys.FIREWALL_NAME: owner,
                metadata_keys.FIREWALL_ACTION: action,
                metadata_keys.FIREWALL_ERROR: error,
            }
        )
        if interrupted:
            flow.error = Error("connection reset")
            flow.metadata[metadata_keys.FIREWALL_ORIGINAL_STATUS] = status
            mitm_addon.error(flow)
        else:
            mitm_addon.response(flow)

    with mitm_ctx(registry_path=str(path)):
        yield send


@pytest.mark.parametrize(
    ("url", "method", "owner", "provider"),
    [
        (_CHECK + "?workspace=private", "GET", _CODEX, "codex"),
        (_CLOUD + "loadCodeAssist", "POST", _AGY, "antigravity"),
        (_CLOUD + "fetchAvailableModels", "POST", _AGY, "antigravity"),
        (_CLOUD + "streamGenerateContent", "POST", _AGY, "antigravity"),
        ("https://www.googleapis.com/oauth2/v2/userinfo?alt=json", "GET", _AGY, "antigravity"),
        ("https://www.googleapis.com/oauth2/v2/userinfo/", "GET", _AGY, "antigravity"),
        ("https://aicode.googleapis.com/v1alpha:fetchConfig", "GET", _AGY, "antigravity"),
    ],
)
def test_matching_terminal_result_supersedes_evidence_without_logs(
    control, terminal, url, method, owner, provider
):
    terminal(url, method=method, owner=owner, error=f"{provider}_oauth_reconnect_required")
    assert read_network(control) == {**_EMPTY, provider: "reconnect_required"}
    terminal(url, method=method, owner=owner, interrupted=True)
    assert read_network(control) == {**_EMPTY, provider: "firewall_auth_failed"}
    terminal(url, method=method, owner=owner, status=200, error=None)
    assert read_network(control) == _EMPTY
    assert read_usage(control)["observedResponses"] == 0


def test_denied_refresh_and_late_intermediate_error_preserve_the_final_outcome(control, terminal):
    target = _CLOUD + "streamGenerateContent"
    terminal(target, method="POST", owner=_AGY, error="antigravity_oauth_reconnect_required")
    terminal(target, method="POST", owner=_AGY, action="DENY", status=403, error=None)
    terminal("https://oauth2.googleapis.com/token", method="POST", owner=_AGY, status=403)
    terminal(
        target,
        method="POST",
        owner=_AGY,
        status=401,
        error="antigravity_oauth_retry",
        interrupted=True,
    )
    terminal()
    assert read_network(control) == {
        **_EMPTY,
        "codex": "firewall_auth_failed",
        "antigravity": "reconnect_required",
    }
    terminal(target, method="POST", owner=_AGY, status=401, error=None)
    assert read_network(control) == {**_EMPTY, "codex": "firewall_auth_failed"}


@pytest.mark.parametrize(
    ("status", "error", "action", "expected"),
    [
        (502, "auth_failed", "ALLOW", True),
        (502, "invalid_auth_expiry", "ALLOW", True),
        (502, "invalid_resolved_auth_header", "ALLOW", True),
        (503, "firewall_auth_fetch_saturated", "ALLOW", True),
        (502, "auth_failed", "BLOCK", False),
        (502, "auth_failed", "", False),
        (503, "auth_failed", "ALLOW", False),
        (502, "firewall_auth_fetch_saturated", "ALLOW", False),
        (502, "TOKEN_REFRESH_FAILED", "ALLOW", False),
        (502, None, "ALLOW", False),
        (424, "connector_not_configured", "ALLOW", False),
    ],
)
def test_only_confirmed_local_auth_failures_survive(
    control, terminal, status, error, action, expected
):
    terminal(error="codex_oauth_reconnect_required")
    terminal(status=status, error=error, action=action)
    assert read_network(control) == (
        {**_EMPTY, "codex": "firewall_auth_failed"} if expected else _EMPTY
    )


def test_target_identity_and_registry_scope(control, terminal):
    terminal(owner=_AGY)
    terminal(error="antigravity_oauth_reconnect_required")
    terminal(_CLOUD + "loadCodeAssist", method="POST", owner=_CODEX)
    assert read_network(control) == _EMPTY

    terminal(error="codex_oauth_reconnect_required")
    terminal(method="POST")
    terminal(_CHECK + "/other")
    terminal(_CHECK.replace("https:", "http:"))
    terminal(_CHECK.replace("chatgpt.com", "chatgpt.com:8443"))
    terminal(_CHECK.replace("chatgpt.com", "example.com"))
    terminal(_CLOUD + "loadCodeAssist", method="GET", owner=_AGY)
    terminal(_CLOUD.replace(".com/", ".com:8443/") + "loadCodeAssist", method="POST", owner=_AGY)
    terminal(run_id="unknown")
    assert read_network(control) == {**_EMPTY, "codex": "reconnect_required"}
    assert read_network(control, "unknown") == {"state": "unavailable", "runId": "unknown"}


def test_wrong_launch_and_malformed_queries_cannot_produce_evidence(control, tmp_path):
    registry.load_registry_state(str(write_registration(tmp_path, generation="older-launch")))
    assert read_network(control) == {"state": "unavailable", "runId": "run-1"}
    for params in [{}, {"runId": "a/b"}, {"runId": "run-1", "path": "extra"}]:
        reply = exchange(control, control_request("network.snapshot", params=params))
        assert reply["code"] == "invalid_request"
