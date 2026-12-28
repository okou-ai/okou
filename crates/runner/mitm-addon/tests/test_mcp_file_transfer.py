"""The approved file reference must describe the exact Drive content on the wire."""

import base64
import hashlib
import json

import pytest

import mcp_firewall

_ENDPOINT = "https://drivemcp.googleapis.com/mcp/v1"
_CONNECTOR = "google-workspace-drive-mcp"
_TOOLS = frozenset(("create_file", "upload_file_revision"))
_FILE_HEADER = "X-Okou-Mcp-File"


def _post(real_flow, tool="create_file", data=None):
    flow = real_flow(host="drivemcp.googleapis.com", port=443, path="/mcp/v1", method="POST")
    flow.request.headers["Content-Type"] = "application/json"
    flow.request.headers["Mcp-Method"] = "tools/call"
    flow.request.headers[_FILE_HEADER] = tool
    flow.request.headers["X-Okou-Mcp-Confirmation"] = "approved"
    params = {
        "name": tool,
        "arguments": {
            "title": "report.bin",
            "contentMimeType": "application/octet-stream",
            "base64Content": data
            if data is not None
            else base64.b64encode(b"x" * 300_000).decode(),
        },
        "inputResponses": {"prompt": {"action": "accept"}},
        "requestState": "state",
    }
    flow.request.content = json.dumps(
        {"id": 1, "method": "tools/call", "jsonrpc": "2.0", "params": params}
    ).encode()
    return flow


@pytest.mark.parametrize("tool", sorted(_TOOLS))
def test_file_confirmation_is_compact_and_bound_to_forwarded_bytes(real_flow, tool):
    flow = _post(real_flow, tool)
    wire = flow.request.content
    assert (
        mcp_firewall.MAX_REQUEST_BYTES
        < len(wire)
        <= mcp_firewall.request_limit(flow, _ENDPOINT, _CONNECTOR, _TOOLS)
    )
    confirmation = mcp_firewall.authorize(flow, _ENDPOINT, _CONNECTOR, _TOOLS)
    assert confirmation is not None
    assert confirmation["arguments"] == {
        "title": "report.bin",
        "contentMimeType": "application/octet-stream",
        "base64Content": {
            "byteLength": 300_000,
            "sha256": hashlib.sha256(b"x" * 300_000).hexdigest(),
        },
    }
    assert confirmation["requestState"] == "state"
    assert confirmation["confirmationId"] == "approved"
    assert flow.request.content == wire
    assert _FILE_HEADER not in flow.request.headers
    assert "X-Okou-Mcp-Confirmation" not in flow.request.headers


def test_other_requests_keep_the_ordinary_limit(real_flow):
    flow = _post(real_flow)
    limit = mcp_firewall.MAX_REQUEST_BYTES
    assert mcp_firewall.request_limit(flow, _ENDPOINT, _CONNECTOR, frozenset()) == limit
    assert mcp_firewall.request_limit(flow, _ENDPOINT, "google-drive", _TOOLS) == limit
    assert (
        mcp_firewall.request_limit(
            flow, "https://slidesmcp.googleapis.com/mcp/v1", _CONNECTOR, _TOOLS
        )
        == limit
    )
    del flow.request.headers[_FILE_HEADER]
    with pytest.raises(mcp_firewall.InvalidMcpRequestError):
        mcp_firewall.authorize(flow, _ENDPOINT, _CONNECTOR, _TOOLS)


@pytest.mark.parametrize("invalid", ["", "not_base64", {"sha256": "0" * 64, "byteLength": 1}])
def test_reject_invalid_file_or_client_digest(real_flow, invalid):
    with pytest.raises(mcp_firewall.InvalidMcpRequestError):
        mcp_firewall.authorize(_post(real_flow, data=invalid), _ENDPOINT, _CONNECTOR, _TOOLS)


def test_only_the_file_bytes_are_exempt_from_the_normal_limit(real_flow):
    flow = _post(real_flow)
    flow.request.content = flow.request.content.replace(b"report.bin", b"x" * 270_000)
    with pytest.raises(mcp_firewall.InvalidMcpRequestError):
        mcp_firewall.authorize(flow, _ENDPOINT, _CONNECTOR, _TOOLS)
    flow = _post(real_flow)
    flow.request.headers[_FILE_HEADER] = "upload_file_revision"
    with pytest.raises(mcp_firewall.InvalidMcpRequestError):
        mcp_firewall.authorize(flow, _ENDPOINT, _CONNECTOR, _TOOLS)
