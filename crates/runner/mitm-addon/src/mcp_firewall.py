"""Bind tool admission to the exact JSON-RPC message the host will forward."""

import json
import math
import re
from typing import Literal

from mitmproxy import http

from request_authority import get_trusted_authority

MAX_REQUEST_BYTES = 256 * 1024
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
    if (
        request.stream
        or raw is None
        or len(raw) > MAX_REQUEST_BYTES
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
    message = _message(raw)
    method = message.get("method")
    params = message.get("params", {})
    if (
        not isinstance(method, str)
        or not isinstance(params, dict)
        or set(message) - {"jsonrpc", "id", "method", "params"}
        or request.headers.get("Mcp-Method", method) != method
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
