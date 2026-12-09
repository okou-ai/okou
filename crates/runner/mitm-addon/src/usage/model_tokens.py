"""Model token categories and quantity rules shared by provider extractors.

Extractors write only the base categories in ``MODEL_USAGE_CATEGORIES``.
Model-provider reporting may remap those keys to reporter-owned billing
categories after selecting a tier.
"""

from typing import NamedTuple

from .json_selective import ScalarField
from .quantities import MAX_USAGE_QUANTITY, is_positive_usage_quantity, is_usage_quantity

MODEL_USAGE_CATEGORY_INPUT = "tokens.input"
MODEL_USAGE_CATEGORY_OUTPUT = "tokens.output"
MODEL_USAGE_CATEGORY_CACHE_READ = "tokens.cache_read"
MODEL_USAGE_CATEGORY_CACHE_CREATION = "tokens.cache_creation"

MODEL_USAGE_IDENTITY_FIELD = ScalarField("string", max_bytes=1024)
MODEL_USAGE_QUANTITY_FIELD = ScalarField("int", max_bytes=64, max_int_value=MAX_USAGE_QUANTITY)

# Canonical normalized category keys accepted from provider extractors.
MODEL_USAGE_CATEGORIES = (
    MODEL_USAGE_CATEGORY_INPUT,
    MODEL_USAGE_CATEGORY_OUTPUT,
    MODEL_USAGE_CATEGORY_CACHE_READ,
    MODEL_USAGE_CATEGORY_CACHE_CREATION,
)


class InputTokenPartition(NamedTuple):
    uncached_tokens: int | None
    cache_read_tokens: int | None
    cache_creation_tokens: int | None
    overlaps: bool


def has_model_usage_category(source_usage: dict) -> bool:
    """Return whether normalized usage includes a token category, including zero."""
    return any(category in source_usage for category in MODEL_USAGE_CATEGORIES)


def has_positive_model_provider_usage(source_usage: dict) -> bool:
    """Return whether a normalized model usage source has a positive token count."""
    for category in MODEL_USAGE_CATEGORIES:
        if is_positive_usage_quantity(source_usage.get(category)):
            return True
    return False


def update_model_usage_quantity(target: dict, category: str, value: object) -> None:
    """Apply a positive-wins model usage update to one normalized category.

    Provider updates may report zero after an earlier positive quantity. Preserve
    the recorded value in that case, while retaining zero for a missing category.
    """
    if is_usage_quantity(value) and (value > 0 or category not in target):
        target[category] = value


def partition_input_tokens(
    input_tokens: object,
    cached_tokens: object,
    cache_write_tokens: object,
) -> InputTokenPartition:
    """Partition input counts and report whether either cache count was clamped."""
    if not is_usage_quantity(input_tokens):
        return InputTokenPartition(None, None, None, False)

    remaining_input_tokens = input_tokens
    cached_input_tokens = None
    overlaps = False
    if is_usage_quantity(cached_tokens):
        cached_input_tokens = min(cached_tokens, remaining_input_tokens)
        remaining_input_tokens -= cached_input_tokens
        overlaps = cached_input_tokens < cached_tokens

    cache_creation_tokens = None
    if is_usage_quantity(cache_write_tokens):
        cache_creation_tokens = min(cache_write_tokens, remaining_input_tokens)
        remaining_input_tokens -= cache_creation_tokens
        overlaps = overlaps or cache_creation_tokens < cache_write_tokens

    return InputTokenPartition(
        remaining_input_tokens, cached_input_tokens, cache_creation_tokens, overlaps
    )


def _normalized_input_snapshot(values: dict) -> tuple[int, int | None, int | None] | None:
    ordinary_input_tokens = values.get(MODEL_USAGE_CATEGORY_INPUT)
    if not is_usage_quantity(ordinary_input_tokens):
        return None

    cached_tokens = values.get(MODEL_USAGE_CATEGORY_CACHE_READ)
    if not is_usage_quantity(cached_tokens):
        cached_tokens = None

    cache_write_tokens = values.get(MODEL_USAGE_CATEGORY_CACHE_CREATION)
    if not is_usage_quantity(cache_write_tokens):
        cache_write_tokens = None

    input_tokens = ordinary_input_tokens
    if cached_tokens is not None:
        input_tokens += cached_tokens
    if cache_write_tokens is not None:
        input_tokens += cache_write_tokens
    return input_tokens, cached_tokens, cache_write_tokens


def _merge_input_partition(target: dict, source: dict) -> None:
    source_snapshot = _normalized_input_snapshot(source)
    if source_snapshot is None:
        return

    merged_raw: dict = {}
    for snapshot in (_normalized_input_snapshot(target), source_snapshot):
        if snapshot is None:
            continue
        input_tokens, cached_tokens, cache_write_tokens = snapshot
        update_model_usage_quantity(merged_raw, MODEL_USAGE_CATEGORY_INPUT, input_tokens)
        update_model_usage_quantity(merged_raw, MODEL_USAGE_CATEGORY_CACHE_READ, cached_tokens)
        update_model_usage_quantity(
            merged_raw,
            MODEL_USAGE_CATEGORY_CACHE_CREATION,
            cache_write_tokens,
        )

    partition = partition_input_tokens(
        merged_raw.get(MODEL_USAGE_CATEGORY_INPUT),
        merged_raw.get(MODEL_USAGE_CATEGORY_CACHE_READ),
        merged_raw.get(MODEL_USAGE_CATEGORY_CACHE_CREATION),
    )
    if partition.uncached_tokens is None:
        return

    target[MODEL_USAGE_CATEGORY_INPUT] = partition.uncached_tokens
    for category, value in (
        (MODEL_USAGE_CATEGORY_CACHE_READ, partition.cache_read_tokens),
        (MODEL_USAGE_CATEGORY_CACHE_CREATION, partition.cache_creation_tokens),
    ):
        if value is None:
            target.pop(category, None)
        else:
            target[category] = value


def merge_partitioned_model_usage(target: dict, source: dict) -> None:
    """Fold a partitioned-input usage snapshot into a per-response accumulator.

    Output uses positive-wins semantics directly. Input is reconstructed into
    total input, cache reads, and cache writes, merged with positive-wins
    semantics, and repartitioned atomically so a later snapshot that omits
    cache details cannot double-count cached tokens.
    """
    if source.get("input_partition_incomplete") is True:
        target["input_partition_incomplete"] = True
    _merge_input_partition(target, source)
    update_model_usage_quantity(
        target,
        MODEL_USAGE_CATEGORY_OUTPUT,
        source.get(MODEL_USAGE_CATEGORY_OUTPUT),
    )


ANTHROPIC_USAGE_FIELD_CATEGORIES = {
    "input_tokens": MODEL_USAGE_CATEGORY_INPUT,
    "output_tokens": MODEL_USAGE_CATEGORY_OUTPUT,
    "cache_read_input_tokens": MODEL_USAGE_CATEGORY_CACHE_READ,
    "cache_creation_input_tokens": MODEL_USAGE_CATEGORY_CACHE_CREATION,
}
