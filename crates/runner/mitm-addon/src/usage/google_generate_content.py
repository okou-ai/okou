"""Google Cloud Code / Gemini GenerateContent usage parsing primitives."""

from collections.abc import Callable

from .json_limits import MODEL_JSON_MAX_WORK_UNITS
from .json_selective import (
    FIRST_ARRAY_ELEMENT,
    JSON_INTEGER_VALUE_LIMIT_EXCEEDED,
    JsonExtractionResult,
    JsonSelectiveExtractor,
    Path,
    ScalarField,
)
from .model_tokens import (
    MODEL_USAGE_CATEGORY_CACHE_READ,
    MODEL_USAGE_CATEGORY_INPUT,
    MODEL_USAGE_CATEGORY_OUTPUT,
    MODEL_USAGE_IDENTITY_FIELD,
    MODEL_USAGE_QUANTITY_FIELD,
    has_model_usage_category,
    has_positive_model_provider_usage,
    merge_partitioned_model_usage,
    partition_input_tokens,
)
from .quantities import MAX_USAGE_QUANTITY, is_usage_quantity
from .sse import SseUsageScanner

_SseUsageParseErrorCallback = Callable[[str, str], None]

_WRAPPED_PREFIX: tuple[str, ...] = ("response",)
_UNWRAPPED_PREFIX: tuple[str, ...] = ()
_ENVELOPE_PREFIXES = (_WRAPPED_PREFIX, _UNWRAPPED_PREFIX)

_UNSPECIFIED_FINISH_REASON = "FINISH_REASON_UNSPECIFIED"
_UNSPECIFIED_BLOCK_REASON = "BLOCK_REASON_UNSPECIFIED"
_CACHED_WITHOUT_PROMPT_ERROR = "cachedContentTokenCount requires promptTokenCount"

_USAGE_QUANTITY_FIELDS = (
    "promptTokenCount",
    "cachedContentTokenCount",
    "toolUsePromptTokenCount",
    "candidatesTokenCount",
    "thoughtsTokenCount",
)

_MODEL_JSON_SCALAR_FIELDS: dict[Path, ScalarField] = {
    **{(*prefix, "responseId"): MODEL_USAGE_IDENTITY_FIELD for prefix in _ENVELOPE_PREFIXES},
    **{(*prefix, "modelVersion"): MODEL_USAGE_IDENTITY_FIELD for prefix in _ENVELOPE_PREFIXES},
    **{
        (*prefix, "usageMetadata", field): MODEL_USAGE_QUANTITY_FIELD
        for prefix in _ENVELOPE_PREFIXES
        for field in _USAGE_QUANTITY_FIELDS
    },
}

_SSE_SCALAR_FIELDS: dict[Path, ScalarField] = {
    **_MODEL_JSON_SCALAR_FIELDS,
    **{
        (*prefix, "candidates", FIRST_ARRAY_ELEMENT, "finishReason"): ScalarField(
            "string", max_bytes=1024
        )
        for prefix in _ENVELOPE_PREFIXES
    },
    **{
        (*prefix, "promptFeedback", "blockReason"): ScalarField("string", max_bytes=1024)
        for prefix in _ENVELOPE_PREFIXES
    },
}

_OBJECT_PRESENCE_PATHS: set[Path] = {
    _WRAPPED_PREFIX,
    (*_WRAPPED_PREFIX, "usageMetadata"),
    (*_UNWRAPPED_PREFIX, "usageMetadata"),
}


def _envelope_prefix(result: JsonExtractionResult) -> tuple[str, ...]:
    if _WRAPPED_PREFIX in result.object_present:
        return _WRAPPED_PREFIX
    return _UNWRAPPED_PREFIX


def _extract_usage_snapshot(
    result: JsonExtractionResult, prefix: tuple[str, ...]
) -> tuple[dict | None, str | None]:
    usage_path = (*prefix, "usageMetadata")
    if usage_path not in result.object_present:
        return None, None

    prompt_tokens = result.values.get((*usage_path, "promptTokenCount"))
    cached_tokens = result.values.get((*usage_path, "cachedContentTokenCount"))
    tool_use_prompt_tokens = result.values.get((*usage_path, "toolUsePromptTokenCount"))
    candidates_tokens = result.values.get((*usage_path, "candidatesTokenCount"))
    thoughts_tokens = result.values.get((*usage_path, "thoughtsTokenCount"))

    partition = partition_input_tokens(prompt_tokens, cached_tokens, None)
    overlaps = partition.overlaps

    input_tokens: int | None
    if partition.uncached_tokens is None:
        if is_usage_quantity(cached_tokens):
            return None, _CACHED_WITHOUT_PROMPT_ERROR
        input_tokens = tool_use_prompt_tokens if is_usage_quantity(tool_use_prompt_tokens) else None
    elif is_usage_quantity(prompt_tokens) and is_usage_quantity(tool_use_prompt_tokens):
        if prompt_tokens + tool_use_prompt_tokens > MAX_USAGE_QUANTITY:
            return None, JSON_INTEGER_VALUE_LIMIT_EXCEEDED
        input_tokens = partition.uncached_tokens + tool_use_prompt_tokens
    else:
        input_tokens = partition.uncached_tokens

    output_tokens: int | None
    if is_usage_quantity(candidates_tokens) and is_usage_quantity(thoughts_tokens):
        combined_output = candidates_tokens + thoughts_tokens
        if combined_output > MAX_USAGE_QUANTITY:
            return None, JSON_INTEGER_VALUE_LIMIT_EXCEEDED
        output_tokens = combined_output
    elif is_usage_quantity(candidates_tokens):
        output_tokens = candidates_tokens
    elif is_usage_quantity(thoughts_tokens):
        output_tokens = thoughts_tokens
    else:
        output_tokens = None

    snapshot: dict = {}
    if input_tokens is not None:
        snapshot[MODEL_USAGE_CATEGORY_INPUT] = input_tokens
    if partition.cache_read_tokens is not None:
        snapshot[MODEL_USAGE_CATEGORY_CACHE_READ] = partition.cache_read_tokens
    if output_tokens is not None:
        snapshot[MODEL_USAGE_CATEGORY_OUTPUT] = output_tokens
    if overlaps:
        snapshot["input_partition_incomplete"] = True

    if not has_model_usage_category(snapshot):
        return None, None

    model_version = result.values.get((*prefix, "modelVersion"))
    if isinstance(model_version, str) and model_version:
        snapshot["model"] = model_version
    response_id = result.values.get((*prefix, "responseId"))
    if isinstance(response_id, str) and response_id:
        snapshot["message_id"] = response_id

    return snapshot, None


def _is_terminal_event(result: JsonExtractionResult, prefix: tuple[str, ...]) -> bool:
    finish_reason = result.values.get((*prefix, "candidates", FIRST_ARRAY_ELEMENT, "finishReason"))
    if (
        isinstance(finish_reason, str)
        and finish_reason
        and finish_reason != _UNSPECIFIED_FINISH_REASON
    ):
        return True
    block_reason = result.values.get((*prefix, "promptFeedback", "blockReason"))
    return (
        isinstance(block_reason, str)
        and bool(block_reason)
        and block_reason != _UNSPECIFIED_BLOCK_REASON
    )


class _GoogleGenerateContentSseUsageHandler:
    def __init__(
        self,
        usage: dict,
        *,
        on_parse_error: _SseUsageParseErrorCallback | None = None,
        on_usage: Callable[[dict, bool], None] | None = None,
        on_done: Callable[[], None] | None = None,
    ) -> None:
        self._usage = usage
        self._on_parse_error = on_parse_error
        self._on_usage = on_usage
        self._on_done = on_done
        self._extractor = JsonSelectiveExtractor(
            scalar_fields=_SSE_SCALAR_FIELDS,
            object_presence_paths=_OBJECT_PRESENCE_PATHS,
            max_work_units=MODEL_JSON_MAX_WORK_UNITS,
        )
        self._seen_response_id: str | None = None
        self._observed_usage = False
        self._observed_message_id: str | None = None

    def should_capture_event(self, event_name: str | None) -> bool:
        """Capture named and eventless SSE frames."""
        return True

    def on_event_start(self, event_name: str | None) -> None:
        return

    def on_data(self, chunk: bytes) -> None:
        self._extractor.feed(chunk)

    def on_event_end(self, event_name: str | None) -> None:
        result = self._extractor.finish()
        self._extractor.reset()
        if not result.complete:
            if result.error is not None and self._on_parse_error is not None:
                self._on_parse_error(event_name or "eventless", result.error)
            return

        prefix = _envelope_prefix(result)
        raw_response_id = result.values.get((*prefix, "responseId"))
        chunk_response_id = (
            raw_response_id if isinstance(raw_response_id, str) and raw_response_id else None
        )
        if (
            not self._observed_usage
            and chunk_response_id is not None
            and self._seen_response_id is None
        ):
            self._seen_response_id = chunk_response_id

        conflicting_response_id = (
            self._observed_message_id is not None
            and chunk_response_id is not None
            and chunk_response_id != self._observed_message_id
        )
        terminal = _is_terminal_event(result, prefix)
        snapshot, error = _extract_usage_snapshot(result, prefix)
        if error is not None:
            if self._on_parse_error is not None:
                self._on_parse_error(event_name or "eventless", error)
            if terminal and not conflicting_response_id and self._on_done is not None:
                self._on_done()
            return
        if snapshot is None:
            if terminal and not conflicting_response_id and self._on_done is not None:
                self._on_done()
            return

        if not self._observed_usage:
            effective_id = chunk_response_id or self._seen_response_id
            if effective_id is not None:
                snapshot["message_id"] = effective_id
                self._observed_message_id = effective_id
            self._observed_usage = True
        elif self._observed_message_id is None:
            # Keep flow-scoped identity once usage was observed without a responseId.
            snapshot.pop("message_id", None)
        elif conflicting_response_id:
            # Surface conflicting responseId values without corrupting prior state
            # or letting a foreign response satisfy terminal completion.
            if self._on_usage is not None:
                self._on_usage(snapshot, False)
            return

        target_has_positive = has_positive_model_provider_usage(self._usage)
        source_has_positive = has_positive_model_provider_usage(snapshot)
        merge_partitioned_model_usage(self._usage, snapshot)

        if not target_has_positive or source_has_positive:
            model = snapshot.get("model")
            if isinstance(model, str) and model:
                self._usage["model"] = model
            message_id = snapshot.get("message_id")
            if isinstance(message_id, str) and message_id and "message_id" not in self._usage:
                self._usage["message_id"] = message_id

        if self._on_usage is not None:
            self._on_usage(self._usage, terminal)
        elif terminal and self._on_done is not None:
            self._on_done()

    def on_event_discard(self, event_name: str | None) -> None:
        self._extractor.reset()
        if self._on_parse_error is not None:
            self._on_parse_error(event_name or "eventless", "sse event discarded")


def create_google_generate_content_sse_usage_extractor(
    on_parse_error: _SseUsageParseErrorCallback | None = None,
    *,
    on_usage: Callable[[dict, bool], None] | None = None,
    on_done: Callable[[], None] | None = None,
) -> tuple[SseUsageScanner, dict]:
    """Create an incremental usage parser for Gemini / Cloud Code SSE bytes.

    Supports both Cloud Code wrapped ``{"response": {...}}`` and direct Gemini
    ``{...}`` eventless SSE frames. ``on_usage(usage, terminal)`` receives the
    reconciled accumulator and whether the chunk carried a terminal
    ``finishReason`` or ``promptFeedback.blockReason``. ``on_done()`` runs when
    a terminal chunk contains no usable token update.
    """
    usage: dict = {}
    parser = SseUsageScanner(
        _GoogleGenerateContentSseUsageHandler(
            usage,
            on_parse_error=on_parse_error,
            on_usage=on_usage,
            on_done=on_done,
        ),
        capture_data_without_event=True,
    )
    return parser, usage


def model_json_scalar_fields() -> dict[Path, ScalarField]:
    """Return Google / Cloud Code JSON fields selected for usage inspection."""
    return dict(_MODEL_JSON_SCALAR_FIELDS)


def model_json_object_presence_paths() -> set[Path]:
    return set(_OBJECT_PRESENCE_PATHS)


def model_json_inspect_result(
    result: JsonExtractionResult,
) -> tuple[dict | None, str | None]:
    """Map one complete shared JSON extraction into usage and optional error."""
    return _extract_usage_snapshot(result, _envelope_prefix(result))
