"""Require human confirmation for Microsoft Graph mail sends."""

from posixpath import normpath
from typing import Literal
from urllib.parse import unquote

from path_security import has_unsafe_path

_USER_RESOURCE_SEGMENTS = 2
_SEND_ACTIONS = frozenset(("send", "reply", "replyall", "forward"))


def classify_outlook_send(host: str, request_path: str) -> Literal["allow", "block", "batch"]:
    """Classify the request path before firewall matching; batches need an owner decision."""
    if host != "graph.microsoft.com":
        return "allow"
    query_start = request_path.find("?")
    path = request_path[:query_start] if query_start >= 0 else request_path
    if has_unsafe_path(path):
        return "block"
    for _ in range(5):
        try:
            decoded = unquote(path, errors="strict")
        except UnicodeDecodeError:
            return "block"
        if decoded == path:
            break
        path = decoded
    segments = [segment.lower() for segment in normpath(path).split("/") if segment]
    if segments[:1] not in (["v1.0"], ["beta"]):
        return "allow"
    resource = segments[1:]
    if resource == ["$batch"]:
        return "batch"
    if resource[:1] == ["me"]:
        resource = resource[1:]
    elif resource[:1] == ["users"] and len(resource) >= _USER_RESOURCE_SEGMENTS:
        resource = resource[2:]
    elif resource and resource[0].startswith("users("):
        resource = resource[1:]
    else:
        return "allow"
    if not resource:
        return "allow"
    if resource[:1] == ["microsoft.graph.user"]:
        resource = resource[1:]
    if not resource:
        return "allow"
    if len(resource) == 1:
        return "block" if resource[0].rsplit(".", 1)[-1] == "sendmail" else "allow"
    if resource[0].split("(", 1)[0] not in ("messages", "mailfolders"):
        return "allow"
    match resource:
        case [*_, "messages", _, action] | [*_, "messages", _, "microsoft.graph.message", action]:
            return "block" if action.rsplit(".", 1)[-1] in _SEND_ACTIONS else "allow"
        case [*_, bound, "microsoft.graph.message", action] | [*_, bound, action]:
            if bound.startswith("messages(") and action.rsplit(".", 1)[-1] in _SEND_ACTIONS:
                return "block"
            return "allow"
        case _:
            return "allow"


def allows_batch_for_builtin(connector_name: str) -> bool:
    """Identify the independently routed built-ins without Mail.Send permission."""
    return connector_name in ("microsoft-365", "outlook-calendar")
