"""Bounded, content-free Run observations independent of billing delivery.

The addon loop owns registry reconciliation and parser updates. The control
thread copies a small projection and prunes expired runs under the same lock.
Flow handles freeze attribution; reads never initialize a run or resolve an IP.
"""

import re
import threading
import time
from collections import deque
from collections.abc import Generator
from dataclasses import dataclass, field
from typing import Literal

from mitmproxy import http

import flow_metadata
import flow_metadata_keys as metadata_keys
import model_usage_request
import network_auth
from usage.json_selective import FIRST_ARRAY_ELEMENT, JsonSelectiveExtractor, Path, ScalarField
from usage.model_tokens import MODEL_USAGE_CATEGORIES, merge_partitioned_model_usage
from usage.quantities import MAX_USAGE_QUANTITY, is_usage_quantity
from usage.sse import SseUsageScanner

MAX_RUNS = 256
MAX_CONNECTORS = 32
MAX_CONNECTOR_LENGTH = 64
MAX_RESPONSES_PER_RUN = 4096
MAX_RESPONSES = 32768
MAX_ID_BYTES = 1024
RETIRED_SECONDS = 300
_SECOND = 1_000_000_000
_HISTORY_SECONDS = 30
_FLOW_STATE = "_run_usage_state"
# Response and error can both arrive for one flow. Keep the marker until flow disposal.
_TRAFFIC_OBSERVED = "_run_traffic_observed"

type Reason = Literal[
    "history_lost",
    "retention_lost",
    "missing_usage",
    "missing_categories",
    "parse_error",
    "ambiguous_response",
    "unsupported_protocol",
    "interrupted",
    "overflow",
    "in_flight",
]


@dataclass(slots=True)
class _Run:
    run_id: str
    auth_failures: dict[network_auth.Provider, network_auth.Failure] = field(default_factory=dict)
    tx_bytes: int = 0
    rx_bytes: int = 0
    connections: int = 0
    longest_ms: int = 0
    connectors: dict[str, None] = field(default_factory=dict)
    responses: dict[tuple[str, str], dict[str, int]] = field(default_factory=dict)
    subscription_reports: set[tuple[str, str]] = field(default_factory=set)
    totals: dict[str, int] = field(default_factory=lambda: dict.fromkeys(MODEL_USAGE_CATEGORIES, 0))
    pending: set[str] = field(default_factory=set)
    reasons: set[Reason] = field(default_factory=set)
    revision: int = 0
    retired_at: float | None = None
    retained: bool = True
    diagnostics: bool = False
    measured: set[tuple[str, str]] = field(default_factory=set)
    generated: int = 0
    generation_ns: int = 0
    measured_deltas: int = 0
    calibrated_tokens: int = 0
    ttft_ns: int = 0
    ttft_count: int = 0
    next_sample: int = 0
    history: deque[float] = field(default_factory=lambda: deque(maxlen=_HISTORY_SECONDS - 1))
    # At most 31 buckets of output events. Never retain generated content.
    recent: dict[int, tuple[int, int]] = field(default_factory=dict)
    tool_calls: int = 0
    first_token_ms: int | None = None
    first_llm_request_at_ms: int | None = None

    def record_first_request(self) -> None:
        # Shared by HTTP and WebSocket dispatch, even without live diagnostics.
        if self.first_llm_request_at_ms is None and "history_lost" not in self.reasons:
            self.first_llm_request_at_ms = time.time_ns() // 1_000_000
            self.revision += 1

    def record_delta(self, timestamp: int) -> None:
        self.advance(timestamp)
        bucket = timestamp // 100_000_000
        slot = bucket % 31
        last, count = self.recent.get(slot, (0, 0))
        self.recent[slot] = (timestamp, count + 1 if last // 100_000_000 == bucket else 1)

    def advance(self, now: int) -> None:
        # Freeze past readings before new output or calibration changes. Fill gaps
        # lazily, even when no viewer was connected. Never run a sampling timer.
        second = now // _SECOND
        if self.next_sample > second:
            return
        start = max(self.next_sample, second - _HISTORY_SECONDS + 2)
        for tick in range(start, second + 1):
            self.history.append(self.rate(tick * _SECOND))
        self.next_sample = second + 1

    def rate(self, now: int) -> float:
        cutoff = now - 3 * _SECOND
        events = sum(count for last, count in self.recent.values() if last > cutoff)
        # Calibrate provider batching against completed responses. Until then,
        # one delta is our only content-free estimate of one output token.
        if self.measured_deltas:
            events = min(
                MAX_USAGE_QUANTITY, round(events * self.calibrated_tokens / self.measured_deltas)
            )
        return round(events / 3, 1)

    def live_rates(self) -> dict[str, object]:
        now = time.monotonic_ns()
        self.advance(now)
        points = [0.0] * (_HISTORY_SECONDS - 1 - len(self.history))
        points.extend(self.history)
        points.append(self.rate(now))
        result: dict[str, object] = {"tps": points}
        if self.ttft_count:
            result["averageTtftMs"] = round(self.ttft_ns / self.ttft_count / 1_000_000)
        return result

    def discard_retained_state(self) -> None:
        """Invalidate flow custody and release details while the caller holds _lock."""
        self.retained = False
        self.responses.clear()
        self.subscription_reports.clear()
        self.measured.clear()
        self.pending.clear()


@dataclass(slots=True)
class _Flow:
    run: _Run
    namespace: str
    flow_id: str
    websocket: bool
    partitioned_input: bool
    http_inference: bool
    pending_response_id: str | None = None
    response_key: tuple[str, str] | None = None
    finished: bool = False
    started: int = 0
    first: int = 0
    calls: int = 0
    deltas: int = 0


_lock = threading.Lock()
_generation: str | None = None
_runs: dict[str, _Run] = {}
_response_count = 0
_history_discarded = False
_last_registry: object | None = None


def initialize(generation: str | None) -> None:
    """Start one addon lifetime before accepting control or provider traffic."""
    global _generation, _response_count, _history_discarded, _last_registry
    with _lock:
        for run in _runs.values():
            run.discard_retained_state()
        _runs.clear()
        _generation = generation
        _response_count = 0
        _history_discarded = False
        _last_registry = None


def _discard(run_id: str) -> None:
    global _response_count, _history_discarded
    run = _runs.pop(run_id)
    _response_count -= len(run.responses)
    run.discard_retained_state()
    _history_discarded = True


def _prune(now: float) -> None:
    for run_id, run in list(_runs.items()):
        if run.retired_at is not None and now - run.retired_at >= RETIRED_SECONDS:
            _discard(run_id)


def reconcile(sandboxes: dict, registry_identity: object) -> None:
    """Initialize from a validated registry publication, never from query input."""
    global _last_registry
    if _generation is None or registry_identity is _last_registry:
        return
    # Do not hold the reader lock while projecting a potentially large registry.
    registrations = {
        entry["runId"]: (entry.get("usageGeneration"), entry.get("runDiagnostics") is True)
        for entry in sandboxes.values()
        if len(entry["runId"].encode()) <= MAX_ID_BYTES
    }
    with _lock:
        if _generation is None or registry_identity is _last_registry:
            return
        _last_registry = registry_identity
        now = time.monotonic()
        _prune(now)
        for run_id, run in _runs.items():
            if run_id in registrations:
                run.retired_at = None
            elif run.retired_at is None:
                run.retired_at = now
        for run_id, (generation, diagnostics) in registrations.items():
            if run_id in _runs:
                continue
            if len(_runs) >= MAX_RUNS:
                retired = next(
                    (key for key, run in _runs.items() if run.retired_at is not None), None
                )
                if retired is None:
                    continue
                _discard(retired)
            run = _Run(run_id, diagnostics=diagnostics)
            if generation != _generation:
                run.reasons.add("history_lost")
            if _history_discarded:
                run.reasons.add("retention_lost")
            _runs[run_id] = run


def _state(flow: http.HTTPFlow, *, include_finished: bool = False) -> _Flow | None:
    """Resolve retained custody, excluding finished flows unless requested."""
    state = flow.metadata.get(_FLOW_STATE)
    return (
        state
        if isinstance(state, _Flow)
        and state.run.retained
        and (include_finished or not state.finished)
        else None
    )


def is_tracking(flow: http.HTTPFlow) -> bool:
    return _state(flow) is not None


def observe_connector(run_id: str, connector: str) -> None:
    """Retain first-use order within the activity panel's wire limits."""
    if len(connector) > MAX_CONNECTOR_LENGTH or not re.fullmatch(r"[a-z0-9:-]+", connector):
        return
    with _lock:
        run = _runs.get(run_id)
        if (
            run
            and run.diagnostics
            and connector not in run.connectors
            and len(run.connectors) < MAX_CONNECTORS
        ):
            run.connectors[connector] = None
            run.revision += 1


def admit(flow: http.HTTPFlow, *, namespace: str | None = None) -> None:
    """Capture one model request before upstream dispatch, without charging it."""
    if _FLOW_STATE in flow.metadata:
        return
    namespace = namespace or flow_metadata.firewall_name(flow.metadata)
    if not flow_metadata.is_model_provider_firewall(namespace):
        return
    websocket = flow.metadata.get(metadata_keys.WEBSOCKET_UPGRADE_REQUEST) is True
    # Model discovery and other read-only HTTP endpoints do not start inference.
    if flow.request.method.upper() != "POST" and not websocket:
        return
    target = model_usage_request.normalized_target(flow)
    if model_usage_request.is_non_inference_antigravity_request(
        flow, namespace=namespace, target=target, websocket=websocket
    ):
        return
    protocol = model_usage_request.explicit_protocol(target)
    partitioned_input = protocol in (
        "openai_chat_completions",
        "openai_responses",
        "google_generate_content",
    )
    with _lock:
        run = _runs.get(flow_metadata.run_id(flow.metadata))
        if run is None:
            return
        if len(namespace.encode()) > MAX_ID_BYTES or len(run.pending) >= MAX_RESPONSES_PER_RUN:
            _mark(run, "retention_lost")
            return
        state = _Flow(
            run,
            namespace,
            flow.id,
            websocket,
            partitioned_input,
            http_inference=not websocket and protocol is not None,
        )
        if run.diagnostics and not websocket:
            state.started = time.monotonic_ns()
        flow.metadata[_FLOW_STATE] = state
        if protocol is None:
            _mark(run, "unsupported_protocol")
        if not websocket:
            run.pending.add(flow.id)
            run.revision += 1


def observe_http_dispatch(flow: http.HTTPFlow) -> None:
    """Admission precedes auth. Only count requests cleared to go upstream."""
    state = _state(flow)
    if state is not None and state.http_inference:
        with _lock:
            state.run.record_first_request()


def _mark(run: _Run, reason: Reason) -> None:
    if reason not in run.reasons:
        run.reasons.add(reason)
        run.revision += 1


def mark(flow: http.HTTPFlow, reason: Reason) -> None:
    with _lock:
        state = _state(flow, include_finished=True)
        if state is not None:
            _mark(state.run, reason)


def mark_inspection_interrupted(flow: http.HTTPFlow) -> None:
    """Record incomplete coverage when model response inspection is abandoned."""
    mark(flow, "parse_error")
    mark(flow, "interrupted")


def observe(
    flow: http.HTTPFlow, quantities: dict | None, *, response_id: str | None = None
) -> None:
    """Replace a logical response's normalized snapshot, retaining known fields."""
    global _response_count
    if quantities is None:
        return
    with _lock:
        state = _state(flow)
        if state is None:
            return
        run = state.run
        if quantities.get("input_partition_incomplete") is True:
            _mark(run, "parse_error")
        selected = {
            key: value
            for key, value in quantities.items()
            if key in MODEL_USAGE_CATEGORIES and is_usage_quantity(value)
        }
        if not selected:
            return
        candidate = response_id or quantities.get("message_id")
        if candidate is not None and (
            not isinstance(candidate, str)
            or not candidate
            or len(candidate.encode()) > MAX_ID_BYTES
        ):
            _mark(run, "ambiguous_response")
            return
        if state.websocket and candidate is None:
            _mark(run, "ambiguous_response")
            return
        key = (state.namespace, "response:" + candidate if candidate else "flow:" + state.flow_id)
        if not state.websocket and state.response_key is not None and key != state.response_key:
            _mark(run, "ambiguous_response")
            return
        # A late snapshot can update its own totals without supplying usage
        # for the response that is still pending on this socket.
        if state.pending_response_id is None or state.pending_response_id == candidate:
            state.response_key = key
        previous = run.responses.get(key)
        if previous is None:
            if len(run.responses) >= MAX_RESPONSES_PER_RUN or _response_count >= MAX_RESPONSES:
                _mark(run, "retention_lost")
                return
            previous = {}
        if state.partitioned_input:
            updated = dict(previous)
            # Reconstruct and repartition total input when a later snapshot
            # omits cache details. Independent per-category merging overlaps it.
            merge_partitioned_model_usage(updated, selected)
        else:
            updated = previous | selected
        # Timing counts output once per response. More input cannot offset
        # a drop in output, even when the total stays the same or grows.
        output_decreased = updated.get("tokens.output", 0) < previous.get("tokens.output", 0)
        if output_decreased or sum(updated.values()) < sum(previous.values()):
            _mark(run, "ambiguous_response")
            return
        totals = {
            category: run.totals[category] + updated.get(category, 0) - previous.get(category, 0)
            for category in MODEL_USAGE_CATEGORIES
        }
        if sum(totals.values()) > MAX_USAGE_QUANTITY:
            _mark(run, "overflow")
            return
        if key not in run.responses:
            _response_count += 1
        if updated != previous or key not in run.responses:
            run.responses[key] = updated
            run.totals = totals
            run.revision += 1


def mark_websocket_pending(
    flow: http.HTTPFlow, *, client_create: bool = False, response_id: str | None = None
) -> None:
    with _lock:
        state = _state(flow)
        if state is None:
            return
        run = state.run
        if client_create:
            run.record_first_request()
        if state.flow_id not in run.pending:
            if len(run.pending) >= MAX_RESPONSES_PER_RUN:
                _mark(run, "retention_lost")
                return
            if run.diagnostics:
                state.started = time.monotonic_ns()
                state.first = state.calls = state.deltas = 0
            run.pending.add(state.flow_id)
            run.revision += 1
        if response_id is not None and response_id != state.pending_response_id:
            # Keep the created ID even if prewarm correlation becomes ambiguous.
            state.pending_response_id = response_id
            state.response_key = None


def terminal_response(flow: http.HTTPFlow, *, response_id: str | None = None) -> None:
    """Settle one response without turning absent usage into provider zero."""
    with _lock:
        state = _state(flow)
        if state is None:
            return
        if (
            response_id is not None
            and state.pending_response_id is not None
            and response_id != state.pending_response_id
        ):
            return
        quantities = state.run.responses.get(state.response_key) if state.response_key else None
        if quantities is None:
            _mark(state.run, "missing_usage")
        elif any(category not in quantities for category in MODEL_USAGE_CATEGORIES):
            _mark(state.run, "missing_categories")
        if (
            state.run.diagnostics
            and quantities
            and state.response_key
            and state.response_key not in state.run.measured
        ):
            run = state.run
            run.measured.add(state.response_key)
            run.tool_calls += state.calls
            output = quantities.get("tokens.output")
            end = time.monotonic_ns()
            if state.started and end > state.started and output is not None:
                # Match provider counts to the entire request, including TTFT.
                # Time spent running tools between requests is outside this span.
                run.generated += output
                run.generation_ns += end - state.started
                if output and state.deltas:
                    run.advance(end)
                    run.calibrated_tokens += output
                    run.measured_deltas += state.deltas
        if state.websocket:
            state.pending_response_id = None
            state.response_key = None
        else:
            state.finished = True
        if state.flow_id in state.run.pending:
            state.run.pending.remove(state.flow_id)
            state.run.revision += 1


def finish(flow: http.HTTPFlow, *, interrupted: bool = False) -> None:
    state = _state(flow)
    if state is None:
        return
    if interrupted or (state.websocket and state.flow_id in state.run.pending):
        mark(flow, "interrupted")
    if not state.websocket or state.flow_id in state.run.pending:
        terminal_response(flow)
    state.finished = True


def observe_terminal_http(flow: http.HTTPFlow, *, interrupted: bool = False) -> None:
    """Record the final HTTP usage before finishing its observation."""
    observe(flow, flow.metadata.get(metadata_keys.MODEL_PROVIDER_USAGE))
    finish(flow, interrupted=interrupted)


def claim_subscription_response(flow: http.HTTPFlow) -> bool:
    """Suppress only known replays. Run history is optional for attribution."""
    with _lock:
        state = _state(flow, include_finished=True)
        if state is None or state.response_key is None:
            return True
        key = state.response_key
        if key not in state.run.responses:
            return True
        if key in state.run.subscription_reports:
            return False
        state.run.subscription_reports.add(key)
        return True


def observe_traffic(
    metadata: dict[str, object], request_size: int, response_size: int, latency_ms: int
) -> None:
    """Count the first terminal observation of an HTTP request or TCP flow."""
    if _TRAFFIC_OBSERVED in metadata:
        return
    metadata[_TRAFFIC_OBSERVED] = True
    run_id = flow_metadata.run_id(metadata)
    with _lock:
        run = _runs.get(run_id)
        if run is None or "history_lost" in run.reasons:
            return
        run.tx_bytes = min(MAX_USAGE_QUANTITY, run.tx_bytes + request_size)
        run.rx_bytes = min(MAX_USAGE_QUANTITY, run.rx_bytes + response_size)
        run.connections = min(MAX_USAGE_QUANTITY, run.connections + 1)
        run.longest_ms = max(run.longest_ms, min(MAX_USAGE_QUANTITY, latency_ms))


def observe_network_auth(flow: http.HTTPFlow, status: int) -> None:
    """Observe discovery and local failures even when no inference was admitted."""
    decision = network_auth.outcome(flow, status)
    if decision is None:
        return
    provider, failure = decision
    with _lock:
        run = _runs.get(flow_metadata.run_id(flow.metadata))
        if run is None:
            return
        if failure is None:
            run.auth_failures.pop(provider, None)
        else:
            run.auth_failures[provider] = failure


def network_snapshot(run_id: str) -> dict[str, object]:
    with _lock:
        _prune(time.monotonic())
        run = _runs.get(run_id)
        if run is None or "history_lost" in run.reasons:
            return {"state": "unavailable", "runId": run_id}
        return {"state": "available", "runId": run_id, **run.auth_failures}


def snapshot(run_id: str) -> dict[str, object]:
    with _lock:
        _prune(time.monotonic())
        run = _runs.get(run_id)
        if run is None:
            return {"state": "unavailable", "runId": run_id}
        reasons = run.reasons | ({"in_flight"} if run.pending else set())
        return {
            "state": "available",
            "runId": run_id,
            "revision": run.revision,
            "sampledAtMs": time.time_ns() // 1_000_000,
            **(
                {
                    "traffic": {
                        "netTxBytes": run.tx_bytes,
                        "netRxBytes": run.rx_bytes,
                        "connCount": run.connections,
                        "maxConnDurationMs": run.longest_ms,
                    }
                }
                if run.connections
                else {}
            ),
            **(
                {"firstLlmRequestAtMs": run.first_llm_request_at_ms}
                if run.first_llm_request_at_ms is not None
                else {}
            ),
            "observedResponses": len(run.responses),
            "outstandingResponses": len(run.pending),
            "complete": not reasons,
            "reasons": sorted(reasons),
            **(
                {
                    "liveRates": run.live_rates(),
                    "timing": {
                        "generated": run.generated,
                        "generationMs": run.generation_ns // 1_000_000,
                        "toolCalls": run.tool_calls,
                        **(
                            {"firstTokenMs": run.first_token_ms}
                            if run.first_token_ms is not None
                            else {}
                        ),
                    },
                }
                if run.diagnostics
                else {}
            ),
            **({"connectors": list(run.connectors)} if run.connectors else {}),
            "totals": {
                "input": run.totals["tokens.input"],
                "cacheRead": run.totals["tokens.cache_read"],
                "cacheCreation": run.totals["tokens.cache_creation"],
                "output": run.totals["tokens.output"],
                "total": sum(run.totals.values()),
            },
        }


# Observe only response shape. Never retain generated text, arguments or reasoning.
_MAX_ITEM_BYTES = 4096
_KIND = ScalarField("string", max_bytes=80, overflow_policy="discard")
_FIRST = FIRST_ARRAY_ELEMENT
_CHAT: Path = ("choices", _FIRST, "delta")
_CHAT_TOOL: Path = (*_CHAT, "tool_calls", _FIRST)
_CHAT_TOOL_ID: Path = (*_CHAT_TOOL, "id")
_CHAT_CONTENT: tuple[Path, ...] = (
    (*_CHAT, "content"),
    (*_CHAT, "reasoning"),
    (*_CHAT, "reasoning_content"),
    (*_CHAT_TOOL, "function", "name"),
    (*_CHAT_TOOL, "function", "arguments"),
    (*_CHAT_TOOL, "custom", "name"),
    (*_CHAT_TOOL, "custom", "input"),
)
_PART: Path = ("candidates", _FIRST, "content", "parts", _FIRST)
_GEMINI_CALLS: tuple[Path, ...] = (
    (*_PART, "functionCall"),
    ("response", *_PART, "functionCall"),
)
_GEMINI_CONTENT: tuple[Path, ...] = (
    (*_PART, "text"),
    ("response", *_PART, "text"),
)


def _output(state: _Flow, timestamp: int, tool: bool = False) -> None:
    if not state.started:
        return
    state.calls += int(tool)
    with _lock:
        if not tool:
            state.deltas += 1
            state.run.record_delta(timestamp)
        if not state.first:
            state.first = timestamp
            elapsed = timestamp - state.started
            state.run.ttft_ns += elapsed
            state.run.ttft_count += 1
            if state.run.first_token_ms is None:
                state.run.first_token_ms = elapsed // 1_000_000


def websocket_output(flow: http.HTTPFlow, kind: str | None, body: bytes) -> None:
    state = _state(flow)
    if not state or not state.run.diagnostics or not kind:
        return
    if kind.endswith(".delta"):
        _output(state, time.monotonic_ns())
    elif kind == "response.output_item.added" and len(body) <= _MAX_ITEM_BYTES:
        parser = JsonSelectiveExtractor(scalar_fields={("item", "type"): _KIND})
        parser.feed(body)
        if parser.finish().values.get(("item", "type")) in ("function_call", "custom_tool_call"):
            _output(state, time.monotonic_ns(), True)


class _OutputEvents:
    def __init__(self, state: _Flow) -> None:
        self.state = state
        self.timestamp = 0
        self.parser = JsonSelectiveExtractor(
            scalar_fields={
                ("type",): _KIND,
                ("item", "type"): _KIND,
                ("content_block", "type"): _KIND,
                **dict.fromkeys((*_CHAT_CONTENT, _CHAT_TOOL_ID), ScalarField("nonempty_string")),
            },
            value_presence_paths=(*_GEMINI_CALLS, *_GEMINI_CONTENT),
            max_work_units=16384,
        )

    def should_capture_event(self, event_name: str | None) -> bool:
        return (
            event_name is None
            or event_name.endswith(".delta")
            or event_name
            in ("content_block_start", "content_block_delta", "response.output_item.added")
        )

    def on_event_start(self, event_name: str | None) -> None:
        self.parser.reset()

    def on_data(self, chunk: bytes) -> None:
        self.parser.feed(chunk)

    def on_event_discard(self, event_name: str | None) -> None:
        self.parser.reset()

    def on_event_end(self, event_name: str | None) -> None:
        result = self.parser.finish()
        if not result.complete:
            return
        kind = event_name or result.values.get(("type",))
        tool = (
            (
                kind == "content_block_start"
                and result.values.get(("content_block", "type")) == "tool_use"
            )
            or (
                kind == "response.output_item.added"
                and result.values.get(("item", "type")) in ("function_call", "custom_tool_call")
            )
            or result.values.get(_CHAT_TOOL_ID) is True
            or any(k in result.value_present for k in _GEMINI_CALLS)
        )
        if (
            tool
            or (
                isinstance(kind, str) and (kind.endswith(".delta") or kind == "content_block_delta")
            )
            or any(result.values.get(k) for k in _CHAT_CONTENT)
            or any(k in result.value_present for k in _GEMINI_CONTENT)
        ):
            _output(self.state, self.timestamp, tool)


class _OutputScanner:
    def __init__(self, state: _Flow) -> None:
        self.events = _OutputEvents(state)
        self.scanner = SseUsageScanner(self.events, capture_data_without_event=True)

    def feed_steps(self, chunk: bytes) -> Generator[None]:
        # Deltas in the same decoded chunk share one arrival time regardless
        # of how long the parser spends on earlier events in the chunk.
        self.events.timestamp = time.monotonic_ns()
        yield from self.scanner.feed_steps(chunk)


def output_scanner(flow: http.HTTPFlow) -> _OutputScanner | None:
    state = _state(flow)
    if not state or not state.run.diagnostics:
        return None
    return _OutputScanner(state)
