"""Response streaming setup and parser state for the mitmproxy addon.

Lifecycle:
- On the general streaming path, ``mitm_addon.responseheaders()`` calls
  ``configure_response_stream()``. The pass-through callback counts bytes
  and feeds optional buffering and inspection. If inspection rejects the
  response during setup, the addon returns an empty 502 and discards the
  upstream body without counting it.
- ``mitm_addon.response()`` finalizes HTTP model and connector usage before
  reporting it.
- ``mitm_addon.error()`` may finalize partial SSE or opted-in connector usage
  before terminal cleanup.
- hook cleanup paths call ``release_response_stream_state()`` to remove parser
  callbacks, byte accounting, and optional buffer metadata from
  ``flow.metadata``.
"""

from collections.abc import Callable, Generator
from typing import NamedTuple

from mitmproxy import http

import body_decoding
import content_encoding
import flow_metadata
import flow_metadata_keys as metadata_keys
import http_response_classification
import model_usage_request
import model_websocket_usage
import openrouter_routing_log
import response_inspection
import run_usage
import stream_capture
import subscription_usage_corroboration
import usage
import websocket_handshake
from body_limits import STREAM_BUFFER_LIMIT
from logging_utils import log_proxy_entry
from usage.parse_error_diagnostics import ParseErrorWarningBudget
from usage.providers.connectors.response_parser import ConnectorResponseParser
from usage.underbilling import log_usage_underbilling

_HTTP_STATUS_OK_MIN = 200
_HTTP_STATUS_REDIRECT_MIN = 300
_HTTP_STATUS_BAD_GATEWAY = 502

_MODEL_JSON_USAGE_FINISH = "model_json_usage_finish"
_MODEL_SSE_USAGE_FINISH = "model_sse_usage_finish"
_CONNECTOR_RESPONSE_FINALIZER = "_connector_response_finalizer"
_RESPONSE_STREAM_CALLBACK = "_response_stream_callback"
_RESPONSE_INSPECTION = "_response_inspection"

_MODEL_SSE_LOG_PROTOCOLS: dict[usage.ModelUsageProtocol, str] = {
    "anthropic_messages": "anthropic_messages_sse",
    "google_generate_content": "google_generate_content_sse",
    "openai_chat_completions": "openai_chat_completions_sse",
    "openai_responses": "openai_responses_sse",
}

_ResponseChunkParser = Callable[[bytes], None]
_SseUsageParseErrorLogger = Callable[[str, str], None]


class _ResponseStreamSetup(NamedTuple):
    parser: _ResponseChunkParser | None
    needs_buffered_fallback: bool
    rejection_reason: str | None = None


def _log_response_inspection_interruption(
    flow: http.HTTPFlow,
    message: str,
    error: str,
    *,
    usage_protocol: str | None = None,
) -> None:
    proxy_log_path = flow_metadata.proxy_log_path(flow.metadata)
    billable = flow_metadata.is_firewall_billable(flow.metadata)
    fields = {
        "run_id": flow_metadata.run_id(flow.metadata),
        "firewall_name": flow_metadata.firewall_name(flow.metadata),
        "firewall_billable": billable,
        "parse_error": error,
    }
    if usage_protocol is not None:
        fields["usage_protocol"] = usage_protocol
    if billable:
        log_usage_underbilling(
            proxy_log_path, message, "response_inspection_interrupted", "risk", **fields
        )
    else:
        log_proxy_entry(
            proxy_log_path,
            "warn",
            message,
            type="usage_event",
            reason="response_inspection_interrupted",
            **fields,
        )


def _record_model_inspection_interruption(
    flow: http.HTTPFlow,
    message: str,
    error: str,
    *,
    usage_protocol: str,
) -> None:
    run_usage.mark_inspection_interrupted(flow)
    _log_response_inspection_interruption(flow, message, error, usage_protocol=usage_protocol)


class _ConnectorResponseFinalizer:
    """Own connector completion and its one-shot interruption opt-in."""

    def __init__(
        self,
        flow: http.HTTPFlow,
        parser: ConnectorResponseParser,
        *,
        report_on_interruption: bool,
        finish_decode: Callable[[], str | None] | None = None,
    ) -> None:
        self._flow = flow
        self._parser = parser
        self._report_on_interruption = report_on_interruption
        self._finish_decode = finish_decode
        self._inspection_failed = False

    def consume_interruption_opt_in(self) -> bool:
        opted_in = self._report_on_interruption
        self._report_on_interruption = False
        return opted_in

    def has_finish_hooks(self) -> bool:
        return self._parser.finish is not None or self._parser.finish_decode_error is not None

    def fail_decode(self, error: str) -> None:
        self._inspection_failed = True
        if self._parser.finish_decode_error is not None:
            self._parser.finish_decode_error(error)

    def interrupt(self, error: str) -> None:
        self.fail_decode(error)
        _log_response_inspection_interruption(
            self._flow,
            "Deferred connector response inspection was interrupted",
            error,
        )

    def finish(self) -> None:
        if self._inspection_failed or not self.has_finish_hooks():
            return
        decode_error = self._finish_decode() if self._finish_decode is not None else None
        if decode_error is not None:
            self.fail_decode(decode_error)
            return
        if self._parser.finish is not None:
            self._parser.finish()


def model_usage_protocol(flow: http.HTTPFlow) -> usage.ModelUsageProtocol | None:
    """Classify model usage from the observed request and CLI fallback."""
    target = model_usage_request.normalized_target(flow)
    firewall_name = flow_metadata.firewall_name(flow.metadata)
    if firewall_name == model_usage_request.ANTIGRAVITY_FIREWALL_NAME:
        if model_usage_request.is_non_inference_antigravity_request(
            flow, namespace=firewall_name, target=target
        ):
            return None
        return model_usage_request.explicit_protocol(target)
    protocol = model_usage_request.explicit_protocol(target)
    if protocol is not None:
        return protocol
    if flow_metadata.cli_agent_type(flow.metadata) == "codex":
        return "openai_responses"
    return "anthropic_messages"


def _make_model_sse_parse_error_logger(
    flow: http.HTTPFlow,
    *,
    model_protocol: usage.ModelUsageProtocol,
) -> _SseUsageParseErrorLogger:
    proxy_log_path = flow_metadata.proxy_log_path(flow.metadata)
    warning_budget = ParseErrorWarningBudget()

    def log_parse_error(event: str, error: str) -> None:
        if warning_budget.is_unused:
            run_usage.mark(flow, "parse_error")
        if not warning_budget.take():
            return
        log_proxy_entry(
            proxy_log_path,
            "warn",
            "Model provider SSE usage extraction failed",
            type="usage_event",
            usage_protocol=_MODEL_SSE_LOG_PROTOCOLS[model_protocol],
            event=event,
            error=error,
        )

    return log_parse_error


def _log_response_encoding_fail_closed(
    flow: http.HTTPFlow,
    upstream_status_code: int,
    skip_reason: str,
) -> None:
    log_usage_underbilling(
        flow_metadata.proxy_log_path(flow.metadata),
        "Response encoding has no bounded usage accounting path",
        "response_encoding_not_stream_decodable",
        "risk",
        run_id=flow_metadata.run_id(flow.metadata),
        firewall_name=flow_metadata.firewall_name(flow.metadata),
        firewall_billable=flow_metadata.is_firewall_billable(flow.metadata),
        status_code=upstream_status_code,
        inspection_disposition="fail_closed",
        request_encoding_negotiation=flow.metadata.get(metadata_keys.RESPONSE_ENCODING_NEGOTIATION),
        decode_skip_reason=skip_reason,
    )


def _configure_buffered_connector_inspection(flow: http.HTTPFlow) -> None:
    """Defer bounded capture inspection to the normal response hook's owner."""
    parser = usage.create_connector_response_parser(flow, buffered_response=True)
    if parser is None or parser.feed_steps is None or parser.finish_decode_error is None:
        raise RuntimeError("buffered connector inspection requires cooperative parser hooks")
    feed_steps = parser.feed_steps
    finalizer = _ConnectorResponseFinalizer(flow, parser, report_on_interruption=False)

    def inspect_body(_chunk: bytes) -> Generator[None]:
        captured = stream_capture.captured_response_stream_body(flow)
        if captured is None or flow.response is None:
            raise RuntimeError("buffered connector inspection requires a response capture")
        body, error = body_decoding.decode_captured_json_usage_body(captured, flow.response.headers)
        if error is not None:
            finalizer.fail_decode(error)
            return
        yield from feed_steps(body)

    inspection = response_inspection.BufferedResponseInspection(
        inspect_body, finalizer.interrupt, allow_interrupted_start=False
    )
    flow.metadata[_RESPONSE_INSPECTION] = inspection
    flow.metadata[_CONNECTOR_RESPONSE_FINALIZER] = finalizer


def _uninspectable_model_response_setup(
    flow: http.HTTPFlow, encoding: str | None, *, reject_uninspectable: bool
) -> _ResponseStreamSetup:
    run_usage.mark(flow, "parse_error")
    return _ResponseStreamSetup(
        None,
        False,
        rejection_reason=(
            body_decoding.stream_decode_skip_reason(encoding) if reject_uninspectable else None
        ),
    )


def _configure_model_sse_inspection(
    flow: http.HTTPFlow,
    response: http.Response,
    *,
    model_protocol: usage.ModelUsageProtocol,
    reject_uninspectable: bool,
) -> _ResponseStreamSetup:
    openai_recoverable_usage: dict = {}
    observed_terminal = False

    def observe_usage(quantities: dict, terminal: bool = False) -> None:
        nonlocal observed_terminal
        observed_terminal = observed_terminal or terminal
        run_usage.observe(flow, quantities)

    def observe_done() -> None:
        nonlocal observed_terminal
        observed_terminal = True

    log_parse_error = _make_model_sse_parse_error_logger(flow, model_protocol=model_protocol)

    if model_protocol == "openai_responses":

        def record_openai_terminal_usage(terminal_usage: dict) -> None:
            usage.merge_openai_responses_usage_result(
                openai_recoverable_usage,
                terminal_usage,
            )

        parser_fn, usage_dict = usage.create_openai_responses_sse_usage_extractor(
            on_parse_error=log_parse_error,
            on_observation=observe_usage,
            on_terminal_usage=record_openai_terminal_usage,
        )
    elif model_protocol == "openai_chat_completions":
        parser_fn, usage_dict = usage.create_openai_chat_completions_sse_usage_extractor(
            on_parse_error=log_parse_error,
            on_usage=observe_usage,
            on_done=observe_done,
        )
    elif model_protocol == "google_generate_content":
        parser_fn, usage_dict = usage.create_google_generate_content_sse_usage_extractor(
            on_parse_error=log_parse_error,
            on_usage=observe_usage,
            on_done=observe_done,
        )
    else:

        def observe_anthropic_event(event: str) -> None:
            observe_usage(usage_dict, event == "message_stop")

        parser_fn, usage_dict = usage.create_anthropic_messages_sse_usage_extractor(
            on_parse_error=log_parse_error,
            on_accounting_event=observe_anthropic_event,
        )
    encoding = content_encoding.read_folded(response.headers)
    decode_session = body_decoding.create_stream_decode_session(encoding, parser_fn)
    if decode_session is None:
        return _uninspectable_model_response_setup(
            flow, encoding, reject_uninspectable=reject_uninspectable
        )

    finished = False
    inspection_failed = False

    def fail_sse_inspection(error: str) -> None:
        nonlocal inspection_failed
        inspection_failed = True
        run_usage.observe(flow, usage_dict)
        _record_model_inspection_interruption(
            flow,
            "Deferred model SSE response inspection was interrupted",
            error,
            usage_protocol=_MODEL_SSE_LOG_PROTOCOLS[model_protocol],
        )

    routing = openrouter_routing_log.observation(flow)
    routing_scanner = routing.sse_scanner() if routing is not None else None

    timing_scanner = run_usage.output_scanner(flow)

    def feed_steps(chunk: bytes) -> Generator[None]:
        if timing_scanner is not None:
            yield from timing_scanner.feed_steps(chunk)
        yield from parser_fn.feed_steps(chunk)
        if routing_scanner is not None:
            yield from routing_scanner.feed_steps(chunk)

    sse_inspection = response_inspection.inspect_decoded_response(
        decode_session.iter_chunks,
        feed_steps
        if routing_scanner is not None or timing_scanner is not None
        else parser_fn.feed_steps,
        fail_sse_inspection,
    )
    flow.metadata[_RESPONSE_INSPECTION] = sse_inspection

    def finish_sse_response() -> None:
        nonlocal finished
        if inspection_failed:
            # Only accepted prefix events survive abandonment. Finishing
            # the scanner here could turn an uninspected suffix into usage.
            finished = True
            return
        if not finished:
            decode_error = decode_session.finish_error()
            if decode_error is None:
                parser_fn.finish()
                run_usage.observe(flow, usage_dict)
            else:
                run_usage.observe(flow, usage_dict)
                log_parse_error("compressed_body", decode_error)
                usage_dict.clear()
                if (
                    model_protocol == "openai_responses"
                    and decode_error == body_decoding.INCOMPLETE_COMPRESSED_BODY
                ):
                    usage.merge_openai_responses_usage_result(
                        usage_dict,
                        openai_recoverable_usage,
                    )
            if not observed_terminal:
                run_usage.mark(flow, "interrupted")
            finished = True

    flow.metadata[metadata_keys.MODEL_PROVIDER_USAGE] = usage_dict
    flow.metadata[_MODEL_SSE_USAGE_FINISH] = finish_sse_response
    return _ResponseStreamSetup(sse_inspection.feed, False)


def _configure_model_json_inspection(
    flow: http.HTTPFlow,
    response: http.Response,
    *,
    model_protocol: usage.ModelUsageProtocol,
    reject_uninspectable: bool,
) -> _ResponseStreamSetup:
    """Select a decoder for a response already dispatched to model JSON."""
    extractor = usage.create_model_json_response_inspector(model_protocol)
    routing = openrouter_routing_log.observation(flow)

    def accepts_more_input() -> bool:
        return extractor.accepts_more_input() or (
            routing is not None and routing.accepts_more_input()
        )

    def feed_steps(chunk: bytes) -> Generator[None]:
        if routing is not None:
            routing.on_data(chunk)
        yield from extractor.feed_steps(chunk)

    encoding = content_encoding.read_folded(response.headers)
    decode_session = body_decoding.create_stream_decode_session(
        encoding,
        extractor.feed,
        should_continue=accepts_more_input if routing is not None else extractor.accepts_more_input,
    )
    if decode_session is None and not body_decoding.can_decode_json_usage_body(encoding):
        return _uninspectable_model_response_setup(
            flow, encoding, reject_uninspectable=reject_uninspectable
        )

    inspection: usage.ModelJsonResponseInspection | None = None
    decode_error: str | None = None
    finished = False

    def fail_json_inspection(error: str) -> None:
        nonlocal decode_error, finished
        # A selected prefix is never authoritative for a JSON document.
        # Do not finish it after closing the pending decoder/parser iterator.
        decode_error = error
        finished = True
        _record_model_inspection_interruption(
            flow,
            "Deferred model JSON response inspection was interrupted",
            error,
            usage_protocol=model_protocol,
        )

    if decode_session is not None:
        json_inspection = response_inspection.inspect_decoded_response(
            decode_session.iter_chunks,
            feed_steps if routing is not None else extractor.feed_steps,
            fail_json_inspection,
        )
    else:

        def inspect_buffered_body(_chunk: bytes) -> Generator[None]:
            nonlocal decode_error, finished
            stream_body = stream_capture.captured_response_stream_body(flow)
            if stream_body is None:
                raise RuntimeError(
                    "buffered model JSON inspection requires a response stream buffer"
                )
            decoded_body, decode_error = body_decoding.decode_captured_json_usage_body(
                stream_body, response.headers
            )
            if decode_error is None:
                if stream_body.buffer:
                    yield from feed_steps(decoded_body)
                else:
                    finished = True

        json_inspection = response_inspection.BufferedResponseInspection(
            inspect_buffered_body, fail_json_inspection, allow_interrupted_start=True
        )

    flow.metadata[_RESPONSE_INSPECTION] = json_inspection

    def finish_json_response() -> None:
        nonlocal decode_error, finished, inspection
        if not finished:
            if decode_session is not None:
                decode_error = decode_session.finish_error()
            if not finished and decode_error is None:
                inspection = extractor.finish()
                run_usage.observe(flow, inspection.usage)
                if inspection.usage_error is not None:
                    run_usage.mark(flow, "parse_error")
            if decode_error is not None:
                run_usage.mark(flow, "parse_error")
            finished = True

    def finish_json_usage() -> tuple[dict | None, str | None]:
        finish_json_response()
        if decode_error is not None:
            return None, decode_error
        if inspection is None:
            return None, None
        return inspection.usage, inspection.usage_error

    flow.metadata[_MODEL_JSON_USAGE_FINISH] = finish_json_usage
    return _ResponseStreamSetup(
        json_inspection.feed if decode_session is not None else None,
        needs_buffered_fallback=decode_session is None,
    )


def _configure_connector_response_inspection(
    flow: http.HTTPFlow,
    response: http.Response,
    *,
    is_billable_flow: bool,
) -> _ResponseStreamSetup:
    if (
        not is_billable_flow
        or not _HTTP_STATUS_OK_MIN <= response.status_code < _HTTP_STATUS_REDIRECT_MIN
        or not usage.has_connector_response_parser(flow_metadata.firewall_name(flow.metadata))
    ):
        return _ResponseStreamSetup(None, False)

    encoding = content_encoding.read_folded(response.headers)
    skip_reason = body_decoding.stream_decode_skip_reason(encoding)
    if skip_reason is not None:
        needs_buffered_fallback = (
            http_response_classification.can_have_body(flow, response)
            and body_decoding.can_decode_json_usage_body(encoding)
            and usage.needs_connector_response_buffer_fallback(flow)
        )
        if needs_buffered_fallback:
            _configure_buffered_connector_inspection(flow)
        return _ResponseStreamSetup(
            None,
            needs_buffered_fallback,
            rejection_reason=None if needs_buffered_fallback else skip_reason,
        )
    connector_parser = usage.create_connector_response_parser(flow, buffered_response=False)
    if connector_parser is not None:
        decode_session = body_decoding.create_stream_decode_session(
            encoding,
            connector_parser.feed,
            should_continue=connector_parser.should_continue,
        )
        if decode_session is None:
            raise RuntimeError("stream-decodable connector response did not create a decoder")
        connector_inspection: response_inspection.CooperativeResponseInspection | None = None
        report_on_interruption = connector_parser.report_on_interruption
        finalizer = _ConnectorResponseFinalizer(
            flow,
            connector_parser,
            report_on_interruption=report_on_interruption,
            finish_decode=decode_session.finish_error,
        )
        if connector_parser.feed_steps is not None:
            feed_steps = connector_parser.feed_steps
            if connector_parser.finish_decode_error is None:
                raise RuntimeError(
                    "cooperative response parser requires an inspection failure hook"
                )

            connector_inspection = response_inspection.inspect_decoded_response(
                decode_session.iter_chunks,
                feed_steps,
                finalizer.interrupt,
            )
            flow.metadata[_RESPONSE_INSPECTION] = connector_inspection
        if report_on_interruption or finalizer.has_finish_hooks():
            flow.metadata[_CONNECTOR_RESPONSE_FINALIZER] = finalizer
        return _ResponseStreamSetup(
            connector_inspection.feed if connector_inspection is not None else decode_session.feed,
            False,
        )

    return _ResponseStreamSetup(None, False)


def _configure_response_inspection_stream(
    flow: http.HTTPFlow,
    *,
    websocket_header_work_limit: int,
) -> _ResponseStreamSetup:
    # Set up model inspection or connector usage extraction for response classes
    # that need it. Parsers consume chunks separately from the optional buffer.
    response = flow.response
    if response is None:
        return _ResponseStreamSetup(None, False)

    # Billing admission remains separate from model usage observation.
    # Connector extraction remains gated by the billing flag.
    is_billable_flow = flow_metadata.is_firewall_billable(flow.metadata)
    is_billable_model_provider = usage.is_model_provider_usage_billable(flow)
    extract_model_usage = flow_metadata.is_model_provider_firewall(
        flow_metadata.firewall_name(flow.metadata)
    )
    model_protocol = model_usage_protocol(flow) if extract_model_usage else None
    if (
        model_protocol == "openai_responses"
        and websocket_handshake.is_confirmed_websocket_upgrade_response(
            flow,
            websocket_header_work_limit=websocket_header_work_limit,
        )
    ):
        model_websocket_usage.activate(flow)
        return _ResponseStreamSetup(None, False)
    if not http_response_classification.can_have_body(flow, response):
        return _ResponseStreamSetup(None, False)
    if model_protocol is not None:
        reject_uninspectable = (
            is_billable_flow
            and is_billable_model_provider
            and _HTTP_STATUS_OK_MIN <= response.status_code < _HTTP_STATUS_REDIRECT_MIN
        )
        if http_response_classification.has_event_stream_media_type(response):
            return _configure_model_sse_inspection(
                flow,
                response,
                model_protocol=model_protocol,
                reject_uninspectable=reject_uninspectable,
            )
        return _configure_model_json_inspection(
            flow,
            response,
            model_protocol=model_protocol,
            reject_uninspectable=reject_uninspectable,
        )
    return _configure_connector_response_inspection(
        flow,
        response,
        is_billable_flow=is_billable_flow,
    )


def _discard_upstream_response_body(_chunk: bytes) -> bytes:
    return b""


def replace_with_empty_bad_gateway(flow: http.HTTPFlow) -> None:
    """Replace the response with an empty 502 and discard the upstream body."""
    subscription_usage_corroboration.release_flow(flow)
    flow.response = http.Response.make(
        _HTTP_STATUS_BAD_GATEWAY,
        b"",
        {"Content-Type": "text/plain"},
    )
    flow.response.stream = _discard_upstream_response_body


def configure_response_stream(
    flow: http.HTTPFlow,
    *,
    websocket_header_work_limit: int,
) -> None:
    """Set up response streaming and body consumers.

    If inspection rejects the response, replace it with an empty 502, install
    a callback that discards upstream chunks and return before publishing
    the byte counter.

    The pass-through callback counts every byte it receives. It retains a
    capped raw-wire body prefix only for network capture or bounded terminal
    inspection that cannot use incremental decoding.
    """
    if not flow.response:
        return

    openrouter_routing_log.observe_headers(flow)
    metrics = stream_capture.empty_stream_byte_count()
    setup = _configure_response_inspection_stream(
        flow,
        websocket_header_work_limit=websocket_header_work_limit,
    )
    if setup.rejection_reason is not None:
        upstream_status_code = flow.response.status_code
        # Diagnostics must not prevent rejection.
        replace_with_empty_bad_gateway(flow)
        _log_response_encoding_fail_closed(flow, upstream_status_code, setup.rejection_reason)
        return

    response_parser = setup.parser
    corroboration_observer = subscription_usage_corroboration.response_stream_observer(flow)
    needs_buffered_fallback = setup.needs_buffered_fallback
    retain_body = flow_metadata.should_capture_body(flow.metadata) or needs_buffered_fallback
    capture = stream_capture.StreamCapture() if retain_body else None

    def stream_and_observe(chunk: bytes) -> bytes:
        metrics["total_bytes"] += len(chunk)
        if capture is not None:
            capture.append(chunk, limit=STREAM_BUFFER_LIMIT)
        if response_parser is not None:
            response_parser(chunk)
            run_usage.observe(flow, flow.metadata.get(metadata_keys.MODEL_PROVIDER_USAGE))
        if corroboration_observer is not None:
            corroboration_observer(chunk)
        return chunk

    flow.response.stream = stream_and_observe
    flow.metadata[metadata_keys.RESPONSE_STREAM_STATE] = metrics
    if capture is not None:
        flow.metadata[metadata_keys.RESPONSE_STREAM_CAPTURE] = capture
    flow.metadata[_RESPONSE_STREAM_CALLBACK] = stream_and_observe


def start_buffered_response_inspection(flow: http.HTTPFlow, *, interrupted: bool = False) -> bool:
    """Start an eligible buffered inspection and report pending work on the flow."""
    inspection = flow.metadata.get(_RESPONSE_INSPECTION)
    if isinstance(inspection, response_inspection.BufferedResponseInspection):
        inspection.start(interrupted=interrupted)
    return has_pending_response_inspection(flow)


def _current_response_inspector(
    flow: http.HTTPFlow,
) -> response_inspection.CooperativeResponseInspection | None:
    inspection = flow.metadata.get(_RESPONSE_INSPECTION)
    if isinstance(inspection, response_inspection.CooperativeResponseInspection):
        return inspection
    return None


def has_pending_response_inspection(flow: http.HTTPFlow) -> bool:
    inspection = _current_response_inspector(flow)
    return inspection is not None and inspection.has_pending()


def _require_response_inspection_complete(flow: http.HTTPFlow) -> None:
    if has_pending_response_inspection(flow):
        raise RuntimeError("pending response inspection must be joined before finalization")


async def drain_response_inspection(flow: http.HTTPFlow) -> None:
    inspection = _current_response_inspector(flow)
    if inspection is not None:
        await inspection.drain()


def abandon_response_inspection(flow: http.HTTPFlow) -> None:
    inspection = _current_response_inspector(flow)
    if inspection is not None:
        inspection.close()


def streamed_response_size(flow: http.HTTPFlow) -> int | None:
    """Return the pass-through byte count, including zero, or ``None`` if absent.

    A callable ``flow.response.stream`` can exist without
    ``metadata_keys.RESPONSE_STREAM_STATE``. After inspection rejects a
    response during setup, the discard callback leaves no counter. Network
    logging then uses the empty 502's Content-Length, so it can log zero
    even when the upstream sent body bytes.
    """
    return stream_capture.streamed_byte_count(
        flow.metadata.get(metadata_keys.RESPONSE_STREAM_STATE)
    )


def _take_completed_model_json_finalizer(
    flow: http.HTTPFlow,
) -> Callable[[], tuple[dict | None, str | None]] | None:
    _require_response_inspection_complete(flow)
    return flow.metadata.pop(_MODEL_JSON_USAGE_FINISH, None)


def finalize_model_json_usage(flow: http.HTTPFlow, proxy_log_path: str) -> None:
    """Finalize incremental or bounded terminal model-provider JSON usage extraction.

    Called from ``response()`` before usage reporting. Pops
    ``_MODEL_JSON_USAGE_FINISH``, so repeated calls after the first are no-ops.
    On success, writes ``metadata_keys.MODEL_PROVIDER_USAGE``. Parse failures
    are logged to ``proxy_log_path``.
    """
    finish = _take_completed_model_json_finalizer(flow)
    if finish is None:
        return
    usage_result, error = finish()
    if usage_result:
        flow.metadata[metadata_keys.MODEL_PROVIDER_USAGE] = usage_result
        return
    if error:
        log_proxy_entry(
            proxy_log_path,
            "warn",
            "Model provider JSON usage extraction failed",
            type="usage_event",
            error=error,
        )


def finalize_model_sse_usage(flow: http.HTTPFlow) -> None:
    """Finalize incremental SSE model-provider usage extraction.

    Called from ``response()`` for normal completion and from ``error()`` to keep
    partial streamed usage when a connection fails. Pops
    ``_MODEL_SSE_USAGE_FINISH``, so repeated calls after the first are no-ops.
    The registered parser finalizer mutates the usage dictionary stored in
    ``metadata_keys.MODEL_PROVIDER_USAGE`` during response stream setup.
    """
    _require_response_inspection_complete(flow)
    finish = flow.metadata.pop(_MODEL_SSE_USAGE_FINISH, None)
    if finish is not None:
        finish()


def observe_interrupted_model_json(flow: http.HTTPFlow) -> None:
    """Preserve complete JSON evidence on errors without changing billing admission."""
    finish = _take_completed_model_json_finalizer(flow)
    if finish is not None:
        finish()


def _finish_connector_response_state(flow: http.HTTPFlow, *, interrupted: bool) -> bool:
    finalizer: _ConnectorResponseFinalizer | None = flow.metadata.get(_CONNECTOR_RESPONSE_FINALIZER)
    opted_in = finalizer is not None and finalizer.consume_interruption_opt_in()
    if interrupted and not opted_in:
        return False
    # A pending inspection retains completion work. A failing completion
    # callback has already consumed that work and must not be retried.
    _require_response_inspection_complete(flow)
    flow.metadata.pop(_CONNECTOR_RESPONSE_FINALIZER, None)
    if finalizer is not None:
        finalizer.finish()
    return True


def finalize_connector_response_state(flow: http.HTTPFlow) -> None:
    """Finalize connector response parser state before connector usage reporting.

    Called from ``response()`` before ``usage.report_connector_usage()``.
    Consumes the interruption opt-in and retires the registered finalizer.
    """
    _finish_connector_response_state(flow, interrupted=False)


def finalize_interrupted_connector_response_state(flow: http.HTTPFlow) -> bool:
    """Finalize state when the active parser opted into interruption reporting.

    Returns whether the caller should run connector usage reporting. The parser
    finalizer handles decoder completion first, so an incomplete compressed body
    can invalidate best-effort state before the reporter observes it.
    """
    return _finish_connector_response_state(flow, interrupted=True)


def release_response_stream_state(flow: http.HTTPFlow) -> None:
    """Release stream callbacks, buffers, and unfinalized parser state.

    Called by ``mitm_addon`` hook cleanup paths after ``response()``,
    ``error()``, and ``websocket_end()``. Safe to call repeatedly. This releases
    stream/parser state even when a 101 response keeps usage tracking alive
    until ``websocket_end()``. Removes ``_RESPONSE_STREAM_CALLBACK``,
    ``metadata_keys.RESPONSE_STREAM_STATE``, optional body-buffer metadata, and
    outstanding model finish callbacks or the connector finalizer. Preserves
    externally replaced ``flow.response.stream`` callbacks and only disables
    the callback installed by this module.
    """
    inspection = flow.metadata.pop(_RESPONSE_INSPECTION, None)
    if isinstance(inspection, response_inspection.CooperativeResponseInspection):
        inspection.close()
    stream_callback = flow.metadata.pop(_RESPONSE_STREAM_CALLBACK, None)
    stream_capture.clear_response_capture_state(flow)
    flow.metadata.pop(_MODEL_JSON_USAGE_FINISH, None)
    flow.metadata.pop(_MODEL_SSE_USAGE_FINISH, None)
    flow.metadata.pop(_CONNECTOR_RESPONSE_FINALIZER, None)
    openrouter_routing_log.release(flow)
    subscription_usage_corroboration.release_flow(flow)
    stream_capture.replace_owned_stream(flow.response, stream_callback)
