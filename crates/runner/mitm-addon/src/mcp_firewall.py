"""Bind tool admission to the exact JSON-RPC message the host will forward."""

import base64
import hashlib
import json
import math
import re
from typing import Literal

from mitmproxy import http

from request_authority import get_trusted_authority

MAX_REQUEST_BYTES = 256 * 1024
# Keep in sync with MCP_UPLOAD_MAX_BYTES in the MCP contract.
_MAX_FILE_BYTES = 8 * 1024 * 1024
_MAX_ENCODED_BYTES = 4 * ((_MAX_FILE_BYTES + 2) // 3)
# A multiple of four keeps each block on a Base64 quantum boundary.
_BASE64_BLOCK_BYTES = 64 * 1024
_FILE_HEADER = "X-Okou-Mcp-File"
_DRIVE_UPLOADS = frozenset(("create_file", "upload_file_revision"))
_PROTOCOL = frozenset(
    ("initialize", "server/discover", "notifications/initialized", "ping", "tools/list")
)
_CONFIRMATION = "X-Okou-Mcp-Confirmation"
_GMAIL_ACTION = re.compile(
    r"^(?:send(?:_|now|mail|message|draft|as|$)|forward|auto_?reply|vacation|redirect|deliver)",
    re.IGNORECASE,
)


class InvalidMcpRequestError(ValueError):
    """The request cannot be unambiguously authorized as a single MCP operation."""

    def __init__(
        self,
        reason: Literal[
            "policy_missing",
            "endpoint_mismatch",
            "invalid_request",
            "tool_not_allowed",
            "arguments_denied",
            "invalid_confirmation",
            "firewall_binding_missing",
        ] = "invalid_request",
    ) -> None:
        super().__init__(reason)
        self.reason = reason


def _object(pairs: list[tuple[str, object]]) -> dict:
    result = dict(pairs)
    if len(result) != len(pairs):
        raise InvalidMcpRequestError
    return result


def _number(raw: str) -> float:
    value = float(raw)
    if not math.isfinite(value):
        raise InvalidMcpRequestError
    return value


def _message(raw: bytes) -> dict:
    try:
        message = json.loads(
            raw.decode("utf-8"),
            object_pairs_hook=_object,
            parse_constant=_number,
            parse_float=_number,
        )
    except (ValueError, RecursionError) as error:
        raise InvalidMcpRequestError from error
    # A batch could contain several operations with different grants.
    if not isinstance(message, dict) or message.get("jsonrpc") != "2.0":
        raise InvalidMcpRequestError
    return message


def _check_gmail_arguments(arguments: dict) -> None:
    # Match permitsToolArguments for nested actions in filters and batches.
    pending: list[object] = [arguments]
    while pending:
        value = pending.pop()
        if isinstance(value, list):
            pending.extend(value)
        elif isinstance(value, dict):
            for key, child in value.items():
                if _GMAIL_ACTION.match(key) and (child or isinstance(child, (list, dict))):
                    raise InvalidMcpRequestError("arguments_denied")
                pending.append(child)


def request_limit(
    flow: http.HTTPFlow, endpoint: str, connector: str, allowed_tools: frozenset[str] | None
) -> int:
    """Only a granted Drive upload may reserve a larger buffer at header admission."""
    tool = flow.request.headers.get(_FILE_HEADER)
    if (
        connector == "google-workspace-drive-mcp"
        and endpoint == "https://drivemcp.googleapis.com/mcp/v1"
        and flow.request.method == "POST"
        and flow.request.headers.get("Mcp-Method") == "tools/call"
        and tool in _DRIVE_UPLOADS
        and allowed_tools is not None
        and tool in allowed_tools
    ):
        return MAX_REQUEST_BYTES + _MAX_ENCODED_BYTES
    return MAX_REQUEST_BYTES


def _upload_message(raw: bytes) -> dict:
    """Parse metadata without turning the whole file into a Unicode string."""
    if len(raw) <= 2 * MAX_REQUEST_BYTES:
        return _message(raw)

    # The entire envelope must fit within MAX_REQUEST_BYTES. For a larger
    # message the opening and closing quotes of the CLI's literal Base64
    # value must be within the first and last envelope-sized windows.
    start = raw.rfind(b'"', 0, MAX_REQUEST_BYTES) + 1
    end = raw.find(b'"', len(raw) - MAX_REQUEST_BYTES)
    if not start or end < start or start + len(raw) - end > MAX_REQUEST_BYTES:
        raise InvalidMcpRequestError("arguments_denied")

    # Parse the bounded envelope with two distinct values. Both must appear
    # at the exact argument path, so a marker elsewhere cannot stand in for
    # the file. The omitted span is checked as strict Base64 before admission.
    for probe in ("0", "1"):
        message = _message(raw[:start] + probe.encode() + raw[end:])
        params = message.get("params")
        arguments = params.get("arguments") if isinstance(params, dict) else None
        if not isinstance(arguments, dict) or arguments.get("base64Content") != probe:
            raise InvalidMcpRequestError("arguments_denied")
    arguments["base64Content"] = memoryview(raw)[start:end]
    return message


def _project_upload(arguments: dict, size: int) -> dict:
    """Bind the answer to the bytes being forwarded, never a caller-supplied digest."""
    encoded = arguments.get("base64Content")
    if (
        not isinstance(encoded, (str, memoryview))
        or not encoded
        or len(encoded) > _MAX_ENCODED_BYTES
        or size - len(encoded) > MAX_REQUEST_BYTES
        or "content" in arguments
        or "textContent" in arguments
    ):
        raise InvalidMcpRequestError("arguments_denied")
    # Check the provider's exact content without holding another full decoded
    # file or re-encoding it. Only the final block may contain padding.
    digest = hashlib.sha256()
    byte_length = 0
    for offset in range(0, len(encoded), _BASE64_BLOCK_BYTES):
        end = offset + _BASE64_BLOCK_BYTES
        try:
            data = base64.b64decode(encoded[offset:end], validate=True, canonical=True)
        except ValueError as error:
            raise InvalidMcpRequestError("arguments_denied") from error
        if end < len(encoded) and len(data) != _BASE64_BLOCK_BYTES // 4 * 3:
            raise InvalidMcpRequestError("arguments_denied")
        byte_length += len(data)
        digest.update(data)
    if byte_length > _MAX_FILE_BYTES:
        raise InvalidMcpRequestError("arguments_denied")
    reference = {"byteLength": byte_length, "sha256": digest.hexdigest()}
    return {**arguments, "base64Content": reference}


def authorize(
    flow: http.HTTPFlow, endpoint: str, connector: str, allowed_tools: frozenset[str] | None
) -> dict | None:
    """Check every operation locally. Only a saved provider answer needs a callback."""
    request = flow.request
    raw = request.raw_content
    if allowed_tools is None:
        raise InvalidMcpRequestError("policy_missing")
    # Transparent interception can leave the destination IP in request.url.
    # Use the firewall's validated authority and still match the full path and query.
    if get_trusted_authority(flow).url != endpoint:
        raise InvalidMcpRequestError("endpoint_mismatch")
    limit = request_limit(flow, endpoint, connector, allowed_tools)
    file_tool = request.headers.pop(_FILE_HEADER, None)
    if file_tool is not None and limit == MAX_REQUEST_BYTES:
        raise InvalidMcpRequestError("arguments_denied")
    if (
        request.stream
        or raw is None
        or len(raw) > limit
        or "Content-Encoding" in request.headers
        or "Transfer-Encoding" in request.headers
        or "Upgrade" in request.headers
    ):
        raise InvalidMcpRequestError
    confirmation = request.headers.pop(_CONFIRMATION, None)
    if request.method in ("GET", "DELETE") and not raw:
        return None
    if (
        request.method != "POST"
        or request.headers.get("Content-Type", "").partition(";")[0].strip().lower()
        != "application/json"
    ):
        raise InvalidMcpRequestError
    message = _upload_message(raw) if file_tool is not None else _message(raw)
    method = message.get("method")
    params = message.get("params", {})
    if (
        not isinstance(method, str)
        or not isinstance(params, dict)
        or set(message) - {"jsonrpc", "id", "method", "params"}
        or request.headers.get("Mcp-Method", method) != method
        or (file_tool is not None and method != "tools/call")
    ):
        raise InvalidMcpRequestError
    if method in _PROTOCOL:
        if "Mcp-Name" in request.headers:
            raise InvalidMcpRequestError
        return None
    name = params.get("name")
    arguments = params.get("arguments", {})
    if (
        method != "tools/call"
        or "id" not in message
        or not isinstance(name, str)
        or request.headers.get("Mcp-Name", name) != name
        or not isinstance(arguments, dict)
        or set(params) - {"name", "arguments", "_meta", "inputResponses", "requestState"}
    ):
        raise InvalidMcpRequestError
    if name not in allowed_tools:
        raise InvalidMcpRequestError("tool_not_allowed")
    if file_tool is not None:
        if file_tool != name:
            raise InvalidMcpRequestError("arguments_denied")
        arguments = _project_upload(arguments, len(raw))
    if connector in ("gmail", "google-gmail-mcp"):
        # Only the trusted API can bind Google's forward prompt and answer.
        # Never accept a direct call, even with a stale or malformed allowlist.
        if name == "forward":
            raise InvalidMcpRequestError("tool_not_allowed")
        _check_gmail_arguments(arguments)
    if "inputResponses" in params or "requestState" in params:
        if not confirmation or not isinstance(params.get("inputResponses"), dict):
            raise InvalidMcpRequestError("invalid_confirmation")
        call = {
            "name": name,
            "arguments": arguments,
            "confirmationId": confirmation,
            "inputResponses": params["inputResponses"],
        }
        if "requestState" in params:
            call["requestState"] = params["requestState"]
        return call
    return None
