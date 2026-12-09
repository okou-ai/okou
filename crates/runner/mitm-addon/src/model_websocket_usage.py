"""Model-provider WebSocket usage lifecycle state and settlement."""

import time
from dataclasses import dataclass, field
from typing import Literal

from mitmproxy import http

import flow_metadata
import flow_metadata_keys as metadata_keys
import openai_responses_events
import run_usage
import subscription_usage
import usage
from logging_utils import log_proxy_entry
from usage.parse_error_diagnostics import ParseErrorWarningBudget

_MODEL_WEBSOCKET_PREWARM_STATE = "_model_websocket_prewarm_state"
_MAX_IGNORED_RESPONSE_IDS = 100


@dataclass(frozen=True, slots=True)
class _ActiveResponse:
    """Intent and identity bound together at one created response boundary."""

    intent: Literal["normal", "prewarm"]
    response_id: str | None
    effort: str | None
    started_at_ns: int | None


@dataclass(slots=True)
class _OpenAIResponsesPrewarmState:
    pending_intent: Literal["normal", "prewarm"] | None = None
    pending_effort: str | None = None
    pending_started_at_ns: int | None = None
    active_response: _ActiveResponse | None = None
    ignored_response_diagnostics: dict[str, bool] = field(default_factory=dict)
    ambiguous: bool = False
    ambiguity_diagnostic_emitted: bool = False
    parse_error_warnings: ParseErrorWarningBudget = field(default_factory=ParseErrorWarningBudget)


_WebSocketCorrelationReason = Literal[
    "overlapping_request",
    "unknown_client_event",
    "invalid_lifecycle",
    "server_error",
    "correlation_cap",
    "inspection_interrupted",
]


def activate(flow: http.HTTPFlow) -> None:
    """Initialize usage state after a confirmed OpenAI Responses upgrade."""
    flow.metadata[metadata_keys.MODEL_PROVIDER_USAGE] = {}
    flow.metadata[metadata_keys.MODEL_PROVIDER_USAGE_SOURCES] = {}
    flow.metadata[_MODEL_WEBSOCKET_PREWARM_STATE] = _OpenAIResponsesPrewarmState()


def _usage_state(flow: http.HTTPFlow) -> _OpenAIResponsesPrewarmState | None:
    state = flow.metadata.get(_MODEL_WEBSOCKET_PREWARM_STATE)
    return state if isinstance(state, _OpenAIResponsesPrewarmState) else None


def is_enabled(flow: http.HTTPFlow) -> bool:
    """Return whether model-provider WebSocket usage extraction is active.

    After a confirmed HTTP 101 WebSocket upgrade, the flow remains tracked.
    Billable usage with a response ID can enter the usage buffer during
    ``websocket_message()``. The terminal hook (``websocket_end()`` or
    ``error()``) settles remaining flow-level usage and releases tracking.
    """
    return _usage_state(flow) is not None


def release_state(flow: http.HTTPFlow) -> None:
    """Disable usage extraction after a terminal WebSocket or error hook."""
    state = _usage_state(flow)
    if state is not None:
        _report_interrupted_response(flow, state, "interrupted")
    flow.metadata.pop(_MODEL_WEBSOCKET_PREWARM_STATE, None)


def interrupt_inspection(flow: http.HTTPFlow) -> None:
    """Discard incomplete evidence without claiming observed zero usage."""
    state = _usage_state(flow)
    if state is None:
        return
    run_usage.mark_inspection_interrupted(flow)
    _mark_correlation_ambiguous(flow, state, "inspection_interrupted")


def _clear_correlation_candidate(state: _OpenAIResponsesPrewarmState) -> None:
    state.pending_intent = None
    state.pending_effort = None
    state.pending_started_at_ns = None
    state.active_response = None


def _report_interrupted_response(
    flow: http.HTTPFlow, state: _OpenAIResponsesPrewarmState, outcome: str
) -> None:
    if state.ambiguous:
        return
    active = state.active_response
    if active is not None and active.intent == "normal" and active.started_at_ns is not None:
        subscription_usage.report_websocket(
            flow,
            {},
            response_id=active.response_id,
            outcome=outcome,
            effort=active.effort,
            started_at_ns=active.started_at_ns,
        )
    elif state.pending_intent == "normal" and state.pending_started_at_ns is not None:
        subscription_usage.report_websocket(
            flow,
            {},
            response_id=None,
            outcome=outcome,
            effort=state.pending_effort,
            started_at_ns=state.pending_started_at_ns,
        )


def _lifecycle_ambiguity_reason(
    lifecycle: usage.OpenAIResponsesServerLifecycle,
) -> _WebSocketCorrelationReason:
    if lifecycle.work_limit_exceeded:
        return "correlation_cap"
    return "invalid_lifecycle"


def _mark_correlation_ambiguous(
    flow: http.HTTPFlow,
    state: _OpenAIResponsesPrewarmState,
    reason: _WebSocketCorrelationReason,
) -> None:
    """Disable prewarm exclusion after ownership can no longer be proven."""
    state.ambiguous = True
    run_usage.mark(flow, "ambiguous_response")
    _clear_correlation_candidate(state)
    # Fail-open is sticky for the rest of the flow. Previously ignored IDs
    # must not remain capable of suppressing usage after that transition.
    state.ignored_response_diagnostics.clear()
    if state.ambiguity_diagnostic_emitted:
        return
    log_proxy_entry(
        flow_metadata.proxy_log_path(flow.metadata),
        "warn",
        "Model provider WebSocket usage correlation became ambiguous",
        type="model_usage_correlation",
        disposition="ambiguous",
        reason=reason,
        run_id=flow_metadata.run_id(flow.metadata),
        flow_id=flow.id,
        transport="websocket",
        firewall_name=flow_metadata.firewall_name(flow.metadata),
    )
    state.ambiguity_diagnostic_emitted = True


def _retain_ignored_response_id(
    flow: http.HTTPFlow,
    state: _OpenAIResponsesPrewarmState,
    response_id: str,
) -> bool:
    if response_id in state.ignored_response_diagnostics:
        return True
    if len(state.ignored_response_diagnostics) >= _MAX_IGNORED_RESPONSE_IDS:
        _mark_correlation_ambiguous(flow, state, "correlation_cap")
        return False
    state.ignored_response_diagnostics[response_id] = False
    return True


def should_observe_client_event(flow: http.HTTPFlow) -> bool:
    """Return whether prewarm correlation still needs client evidence."""
    state = _usage_state(flow)
    return state is not None and (not state.ambiguous or run_usage.is_tracking(flow))


def observe_client_event(
    flow: http.HTTPFlow,
    event: usage.OpenAIResponsesClientEvent,
) -> None:
    """Track bounded request intent on one WebSocket flow."""
    state = _usage_state(flow)
    if event.request_kind != "unknown" and not event.is_prewarm:
        run_usage.mark_websocket_pending(flow)
    if state is None:
        return

    if event.request_kind == "unknown":
        reason: _WebSocketCorrelationReason = (
            "correlation_cap" if event.work_limit_exceeded else "unknown_client_event"
        )
        _mark_correlation_ambiguous(flow, state, reason)
        return
    if state.ambiguous:
        return
    if state.pending_intent is not None or state.active_response is not None:
        _mark_correlation_ambiguous(flow, state, "overlapping_request")
        return
    state.pending_intent = "prewarm" if event.is_prewarm else "normal"
    state.pending_effort = subscription_usage.normalize_effort(event.effort)
    state.pending_started_at_ns = time.monotonic_ns()


def _observe_server_lifecycle(
    flow: http.HTTPFlow,
    state: _OpenAIResponsesPrewarmState,
    lifecycle: usage.OpenAIResponsesServerLifecycle,
) -> None:
    """Advance request intent state at a server lifecycle boundary."""
    if state.ambiguous:
        return
    if lifecycle.is_error:
        _report_interrupted_response(flow, state, "error")
        reason = "server_error" if lifecycle.is_valid else _lifecycle_ambiguity_reason(lifecycle)
        _mark_correlation_ambiguous(flow, state, reason)
        return
    if lifecycle.is_created:
        if not lifecycle.is_valid:
            _mark_correlation_ambiguous(
                flow,
                state,
                _lifecycle_ambiguity_reason(lifecycle),
            )
            return
        # A retained ID only proves duplicate terminal ownership. Reusing it
        # at a new created boundary cannot be correlated safely.
        if (
            lifecycle.response_id in state.ignored_response_diagnostics
            or state.pending_intent is None
            or state.active_response is not None
        ):
            _mark_correlation_ambiguous(flow, state, "invalid_lifecycle")
            return
        state.active_response = _ActiveResponse(
            intent=state.pending_intent,
            response_id=lifecycle.response_id,
            effort=state.pending_effort,
            started_at_ns=state.pending_started_at_ns,
        )
        state.pending_intent = None
        state.pending_effort = None
        state.pending_started_at_ns = None
        return
    if not lifecycle.is_valid:
        if state.pending_intent is not None or state.active_response is not None:
            _mark_correlation_ambiguous(
                flow,
                state,
                _lifecycle_ambiguity_reason(lifecycle),
            )
        return
    if lifecycle.is_terminal:
        if lifecycle.response_id in state.ignored_response_diagnostics:
            # A pending request has no bound ID yet, so this could be either an
            # old duplicate or that request's terminal after a missing created
            # boundary. Only an idle flow or a differently bound active response
            # can prove that the retained ID is an old duplicate.
            if state.pending_intent is not None:
                _mark_correlation_ambiguous(flow, state, "invalid_lifecycle")
            return
        if (
            state.active_response is None
            and state.pending_intent is not None
            and lifecycle.response_id not in state.ignored_response_diagnostics
        ) or (
            state.active_response is not None
            and lifecycle.response_id != state.active_response.response_id
        ):
            _mark_correlation_ambiguous(flow, state, "invalid_lifecycle")
        return


def should_inspect_server_lifecycle(
    flow: http.HTTPFlow,
    event: usage.OpenAIResponsesEvent,
) -> bool:
    """Return whether usage correlation needs lifecycle evidence for this frame."""
    prewarm_state = _usage_state(flow)
    if prewarm_state is None:
        return False
    if run_usage.is_tracking(flow) and (
        event.event_type is None
        or event.event_type in openai_responses_events.SERVER_LIFECYCLE_EVENTS
    ):
        return True
    return not prewarm_state.ambiguous and (
        prewarm_state.pending_intent is not None
        or prewarm_state.active_response is not None
        or bool(prewarm_state.ignored_response_diagnostics)
        or event.event_type is None
        or event.event_type in openai_responses_events.SERVER_LIFECYCLE_EVENTS
    )


def feed_usage(
    flow: http.HTTPFlow,
    inspection: usage.OpenAIResponsesServerEventInspection,
) -> None:
    """Merge inspected model-provider usage from one server WebSocket frame.

    Called from ``websocket_message()`` only for server-originated frames after
    shared provider event inspection. Temporarily writes per-response sources
    while attempting a source-preserving report, then releases them from flow
    metadata. Frames without a response ID fall back to the per-flow usage
    accumulator. Callers must feed each server frame exactly once.
    """
    prewarm_state = _usage_state(flow)
    if prewarm_state is None:
        return
    lifecycle = inspection.lifecycle
    if lifecycle is not None:
        _observe_server_lifecycle(flow, prewarm_state, lifecycle)
        if (
            lifecycle.is_created
            and lifecycle.is_valid
            and (
                prewarm_state.active_response is None
                or prewarm_state.active_response.intent != "prewarm"
            )
        ):
            run_usage.mark_websocket_pending(flow)

    usage_result = inspection.usage
    inspection_error = inspection.usage_error
    if inspection_error is not None:
        run_usage.mark(flow, "parse_error")
        if inspection_error == usage.OPENAI_RESPONSES_WEBSOCKET_WORK_LIMIT_ERROR:
            _mark_correlation_ambiguous(flow, prewarm_state, "correlation_cap")
        if prewarm_state.parse_error_warnings.take():
            log_proxy_entry(
                flow_metadata.proxy_log_path(flow.metadata),
                "warn",
                "Model provider WebSocket usage extraction failed",
                type="usage_event",
                usage_protocol="openai_responses_websocket",
                error=inspection_error,
            )

    message_id_value = usage_result.get("message_id") if usage_result else None
    message_id = (
        message_id_value if isinstance(message_id_value, str) and message_id_value else None
    )
    has_message_id = message_id is not None
    suppressed = False
    if (
        lifecycle is not None
        and lifecycle.is_terminal
        and lifecycle.is_valid
        and lifecycle.response_id is not None
    ):
        terminal_id = lifecycle.response_id
        if (
            not prewarm_state.ambiguous
            and prewarm_state.active_response is not None
            and prewarm_state.active_response.intent == "prewarm"
            and prewarm_state.active_response.response_id == terminal_id
        ):
            suppressed = _retain_ignored_response_id(flow, prewarm_state, terminal_id)
        elif (
            not prewarm_state.ambiguous
            and terminal_id in prewarm_state.ignored_response_diagnostics
        ):
            suppressed = True
        if (
            suppressed
            and message_id == terminal_id
            and usage_result is not None
            and not prewarm_state.ignored_response_diagnostics[terminal_id]
            and usage.has_positive_model_provider_usage(usage_result)
        ):
            usage.log_ignored_model_provider_usage_source(
                flow,
                flow_metadata.run_id(flow.metadata),
                terminal_id,
                usage_result,
                reason="responses_generate_false",
            )
            prewarm_state.ignored_response_diagnostics[terminal_id] = True
    if (
        not suppressed
        and usage_result is not None
        and (prewarm_state.pending_intent is not None or prewarm_state.active_response is not None)
        and (
            (
                has_message_id
                and prewarm_state.active_response is not None
                and prewarm_state.active_response.response_id != message_id
            )
            or lifecycle is None
            or not lifecycle.is_terminal
        )
    ):
        _mark_correlation_ambiguous(
            flow,
            prewarm_state,
            "invalid_lifecycle",
        )

    if not suppressed and usage_result:
        if lifecycle is None or not lifecycle.is_terminal:
            # Forward-compatible usage extraction does not prove that an
            # uncorrelated response finished, even when the socket looks idle.
            run_usage.mark(flow, "ambiguous_response")
        run_usage.observe(flow, usage_result, response_id=message_id)
        if has_message_id:
            usage_sources = flow.metadata.get(metadata_keys.MODEL_PROVIDER_USAGE_SOURCES)
            if not isinstance(usage_sources, dict):
                usage_sources = {}
                flow.metadata[metadata_keys.MODEL_PROVIDER_USAGE_SOURCES] = usage_sources
            usage_target = usage_sources.get(message_id)
            if not isinstance(usage_target, dict):
                usage_target = {}
                usage_sources[message_id] = usage_target
            usage.merge_openai_responses_usage_result(usage_target, usage_result)
            run_id = flow_metadata.run_id(flow.metadata)
            usage.report_model_provider_usage_source(
                flow,
                run_id,
                message_id,
                usage_target,
            )
            usage_sources.pop(message_id, None)
        else:
            usage_target = flow.metadata.get(metadata_keys.MODEL_PROVIDER_USAGE)
            if not isinstance(usage_target, dict):
                usage_target = {}
                flow.metadata[metadata_keys.MODEL_PROVIDER_USAGE] = usage_target
            usage.merge_openai_responses_usage_result(usage_target, usage_result)

    if lifecycle is not None and lifecycle.is_terminal and not suppressed:
        # A duplicate prewarm terminal can arrive during a different response.
        # It owns no inference observation and cannot settle that active work.
        run_usage.terminal_response(flow)
    elif lifecycle is not None and lifecycle.is_error:
        run_usage.mark(flow, "interrupted")
        run_usage.terminal_response(flow)

    active_response = prewarm_state.active_response
    if (
        lifecycle is not None
        and lifecycle.is_terminal
        and lifecycle.is_valid
        and not prewarm_state.ambiguous
        and active_response is not None
        and active_response.response_id is not None
        and active_response.response_id == lifecycle.response_id
    ):
        if active_response.intent == "prewarm":
            _retain_ignored_response_id(flow, prewarm_state, active_response.response_id)
        elif active_response.started_at_ns is not None:
            subscription_usage.report_websocket(
                flow,
                usage_result
                if usage_result is not None and message_id == lifecycle.response_id
                else {},
                response_id=active_response.response_id,
                outcome=lifecycle.event_type or "terminal",
                effort=active_response.effort,
                started_at_ns=active_response.started_at_ns,
            )
        prewarm_state.active_response = None
