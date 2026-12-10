"""Translate operation-scoped Expensify routes at the trusted auth.base boundary."""

import json
from urllib.parse import parse_qsl, urlencode

ENDPOINT = "https://integrations.expensify.com/Integration-Server/ExpensifyIntegrations"
ROUTE_BASE = "https://integrations.expensify.com/__okou/expensify/v1/"
HEADER_NAME = "X-Okou-Expensify-AuthToken"
_MAX_BODY_BYTES = 4 * 1024 * 1024

# Each route is independently permissioned in the catalog. Never dispatch from
# the caller's job type alone: that would let a read grant authorize a write.
_OPERATIONS = {
    "policies-list": ("get", "policyList"),
    "policies-get": ("get", "policy"),
    "domain-cards-list": ("get", "domainCardList"),
    "reports-export": ("file", "combinedReportData"),
    "reconciliation-export": ("reconciliation", None),
    "files-download": ("download", None),
    "reports-create": ("create", "report"),
    "expenses-create": ("create", "expenses"),
    "policies-create": ("create", "policy"),
    "expense-rules-create": ("create", "expenseRules"),
    "policies-update": ("update", "policy"),
    "expense-rules-update": ("update", "expenseRules"),
    "report-status-update": ("update", "reportStatus"),
    "tag-approvers-update": ("update", "tagApprovers"),
}
_READ_FIELDS = {
    "policyList": {"type", "adminOnly", "userEmail"},
    "policy": {"type", "fields", "policyIDList", "userEmail"},
    "domainCardList": {"type", "domain"},
}
_JOB_FIELDS = {
    "get": {"type", "credentials", "inputSettings"},
    "file": {"type", "credentials", "inputSettings", "outputSettings", "onReceive", "onFinish"},
    "reconciliation": {
        "type",
        "credentials",
        "inputSettings",
        "outputSettings",
        "onReceive",
        "onFinish",
    },
    "download": {"type", "credentials", "fileName", "fileSystem"},
    "create": {"type", "credentials", "inputSettings"},
    "update": {
        "type",
        "credentials",
        "inputSettings",
        "categories",
        "tags",
        "reportFields",
        "tagApprovers",
    },
}


def _object(pairs: list[tuple[str, object]]) -> dict:
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Duplicate Expensify JSON property")
        result[key] = value
    return result


def _reject_constant(_value: str) -> None:
    raise ValueError("Invalid Expensify JSON number")


def prepare_request(
    *,
    firewall_name: str,
    firewall_base: str,
    url: str,
    method: str,
    headers: list[tuple[str, str]],
    body: bytes | None,
) -> tuple[list[tuple[str, str]], bytes | None]:
    """Consume the host-resolved token header, validate the job, and encode it.

    Other auth.base integrations pass through. The private header is never sent
    upstream. Older runners forward a placeholder job with an unrecognized
    header, which the Integration Server cannot authenticate.
    """
    tokens = [value for key, value in headers if key.lower() == HEADER_NAME.lower()]
    is_route = firewall_base.startswith(ROUTE_BASE)
    if not tokens and not is_route:
        return headers, body
    operation = _OPERATIONS.get(firewall_base.removeprefix(ROUTE_BASE))
    if (
        firewall_name != "expensify"
        or not is_route
        or operation is None
        or url != ENDPOINT
        or method != "POST"
        or len(tokens) != 1
        or not tokens[0]
    ):
        raise ValueError("Invalid Expensify operation route")
    content_types = [value for key, value in headers if key.lower() == "content-type"]
    if (
        len(content_types) != 1
        or content_types[0].split(";")[0].strip().lower() != "application/x-www-form-urlencoded"
        or any(key.lower() == "content-encoding" for key, _ in headers)
        or body is None
        or len(body) > _MAX_BODY_BYTES
    ):
        raise ValueError("Expensify requires a bounded uncompressed form body")
    fields = parse_qsl(
        body.decode("utf-8"),
        keep_blank_values=True,
        strict_parsing=True,
        errors="strict",
        max_num_fields=4,
    )
    parameters = dict(fields)
    allowed = {"requestJobDescription"}
    if operation[0] in {"file", "reconciliation"}:
        allowed.add("template")
    if operation == ("update", "policy"):
        allowed.add("file")
    if len(parameters) != len(fields) or parameters.keys() - allowed:
        raise ValueError("Unexpected Expensify form parameters")
    job = json.loads(
        parameters.get("requestJobDescription", ""),
        object_pairs_hook=_object,
        parse_constant=_reject_constant,
    )
    if not isinstance(job, dict) or job.keys() - _JOB_FIELDS[operation[0]]:
        raise ValueError("Unexpected Expensify job properties")
    settings = job.get("inputSettings")
    if job.get("type") != operation[0]:
        raise ValueError("Expensify job does not match the authorized route")
    if operation[1] is not None and (
        not isinstance(settings, dict) or settings.get("type") != operation[1]
    ):
        raise ValueError("Expensify input type does not match the authorized route")
    if operation[0] == "get" and (
        not isinstance(settings, dict) or settings.keys() - _READ_FIELDS[operation[1]]
    ):
        raise ValueError("Unexpected Expensify read settings")
    # Replace the whole credentials object, including any caller-supplied keys.
    job["credentials"] = {"authToken": tokens[0]}
    parameters["requestJobDescription"] = json.dumps(job, separators=(",", ":"), allow_nan=False)
    encoded = urlencode(parameters).encode("utf-8")
    if len(encoded) > _MAX_BODY_BYTES:
        raise ValueError("Expensify encoded form exceeds the body limit")
    headers = [
        (key, value)
        for key, value in headers
        if key.lower() not in {HEADER_NAME.lower(), "content-length", "transfer-encoding"}
    ]
    return headers, encoded
