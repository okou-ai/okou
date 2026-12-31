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


def _post(real_flow, tool="create_file", data=None, title="report.bin"):
    flow = real_flow(host="drivemcp.googleapis.com", port=443, path="/mcp/v1", method="POST")
    flow.request.headers["Content-Type"] = "application/json"
    flow.request.headers["Mcp-Method"] = "tools/call"
    flow.request.headers[_FILE_HEADER] = tool
    flow.request.headers["X-Okou-Mcp-Confirmation"] = "approved"
    params = {
        "name": tool,
        "arguments": {
            "title": title,
            "contentMimeType": "application/octet-stream",
            "base64Content": data
            if data is not None
            else base64.b64encode(b"x" * 300_000).decode(),
        },
        "inputResponses": {"prompt": {"action": "accept"}},
        "requestState": "state",
    }
    flow.request.content = json.dumps(
        {"id": 1, "method": "tools/call", "jsonrpc": "2.0", "params": params},
        ensure_ascii=False,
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


def test_maximum_size_upload_binds_every_block_and_preserves_unicode_metadata(real_flow):
    contents = bytes(range(256)) * (8 * 1024 * 1024 // 256)
    title = "成片🎞.mp4"
    flow = _post(real_flow, data=base64.b64encode(contents).decode(), title=title)
    wire = flow.request.content
    confirmation = mcp_firewall.authorize(flow, _ENDPOINT, _CONNECTOR, _TOOLS)
    assert confirmation is not None
    assert confirmation["arguments"]["title"] == title
    assert confirmation["arguments"]["base64Content"] == {
        "byteLength": len(contents),
        "sha256": hashlib.sha256(contents).hexdigest(),
    }
    assert flow.request.content == wire


def test_reject_oversize_data_even_when_the_encoded_lengths_match(real_flow):
    excess = b"x" * (8 * 1024 * 1024 + 1)
    flow = _post(real_flow, data=base64.b64encode(excess).decode())
    with pytest.raises(mcp_firewall.InvalidMcpRequestError):
        mcp_firewall.authorize(flow, _ENDPOINT, _CONNECTOR, _TOOLS)


def test_large_payload_must_be_the_file_argument(real_flow):
    # A large string in a sibling field must not replace the approved file.
    flow = _post(real_flow, data="0", title="A" * 800_000)
    with pytest.raises(mcp_firewall.InvalidMcpRequestError):
        mcp_firewall.authorize(flow, _ENDPOINT, _CONNECTOR, _TOOLS)


@pytest.mark.parametrize(
    ("before", "invalid", "after"),
    [
        (800_000, "AB==", 0),
        (64 * 1024 - 2, "==", 800_000),
        (400_000, "!", 399_999),
    ],
    ids=["padding-bits", "interior-padding", "invalid-character"],
)
def test_reject_noncanonical_content_in_large_uploads(real_flow, before, invalid, after):
    bad_data = "A" * before + invalid + "A" * after
    with pytest.raises(mcp_firewall.InvalidMcpRequestError):
        mcp_firewall.authorize(_post(real_flow, data=bad_data), _ENDPOINT, _CONNECTOR, _TOOLS)


def test_large_upload_requires_unambiguous_arguments(real_flow):
    flow = _post(real_flow, data="A" * 800_000)
    flow.request.content = flow.request.content.replace(
        b'"base64Content":', b'"base64Content":"AAAA","base64Content":'
    )
    with pytest.raises(mcp_firewall.InvalidMcpRequestError):
        mcp_firewall.authorize(flow, _ENDPOINT, _CONNECTOR, _TOOLS)
