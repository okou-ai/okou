"""Shared OpenAI-compatible usage normalization."""

from .model_tokens import InputTokenPartition, partition_input_tokens

__all__ = [
    "InputTokenPartition",
    "partition_input_tokens",
    "update_openai_usage_metadata",
]


def update_openai_usage_metadata(
    target: dict,
    *,
    model: object,
    message_id: object,
    service_tier: object,
) -> None:
    """Copy nonempty metadata strings into normalized usage."""
    if isinstance(model, str) and model:
        target["model"] = model
    if isinstance(message_id, str) and message_id:
        target["message_id"] = message_id
    if isinstance(service_tier, str) and service_tier:
        target["service_tier"] = service_tier
