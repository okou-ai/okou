"""Deterministic usage webhook materialization, projection and partition bounds."""

from collections.abc import Iterator

from ..idempotency import USAGE_EVENT_NAMESPACE_AGGREGATE, derive_usage_idempotency_key
from ..webhook import WEBHOOK_JSON_ITEM_SEPARATOR_SIZE, encode_webhook_json
from .models import (
    MAX_RESOURCE_BATCH_BYTES,
    MAX_RESOURCE_IDS_PER_BATCH,
    USAGE_EVENT_BATCH_SIZE,
    UsageEvent,
    _AggregateBucket,
    _AggregateKey,
    _DestinationKey,
    _FlushBatch,
    _FlushEvent,
    _SourceBatch,
)


def _batch_payload[Event](run_id: str, events: list[Event]) -> dict[str, str | list[Event]]:
    return {"runId": run_id, "events": events}


def _payload_size(run_id: str, events: list[UsageEvent]) -> int:
    return len(encode_webhook_json(_batch_payload(run_id, events)))


def source_event_size(run_id: str, event: UsageEvent) -> int | None:
    """Return the event bytes for packing, zero for legacy, or None if it cannot fit."""
    if event.get("protocol") != "x-resource-v1":
        return 0
    if len(event.get("resources", [])) > MAX_RESOURCE_IDS_PER_BATCH:
        return None
    event_bytes = len(encode_webhook_json(event))
    if _payload_size(run_id, []) + event_bytes > MAX_RESOURCE_BATCH_BYTES:
        return None
    return event_bytes


class SourceBatches:
    """Pack live sources once, so the threshold counts the batches we will send."""

    def __init__(self) -> None:
        self._groups: dict[tuple[_DestinationKey, str, str, str], list[_SourceBatch]] = {}
        self.count = 0

    def append(
        self, destination: _DestinationKey, run_id: str, event: UsageEvent, encoded_size: int
    ) -> None:
        protocol = event.get("protocol", "")
        day = event.get("observedAt", "")[:10] if protocol else ""
        batches = self._groups.setdefault((destination, run_id, protocol, day), [])
        batch = batches[-1] if batches else None
        resource_count = len(event.get("resources", []))
        appended_bytes = WEBHOOK_JSON_ITEM_SEPARATOR_SIZE + encoded_size
        if (
            batch is None
            or len(batch.events) >= USAGE_EVENT_BATCH_SIZE
            or (
                protocol == "x-resource-v1"
                and (
                    batch.resource_count + resource_count > MAX_RESOURCE_IDS_PER_BATCH
                    or batch.payload_bytes + appended_bytes > MAX_RESOURCE_BATCH_BYTES
                )
            )
        ):
            batch = _SourceBatch(payload_bytes=_payload_size(run_id, []) if protocol else 0)
            batches.append(batch)
            self.count += 1
            appended_bytes = encoded_size
        batch.events.append(event)
        batch.resource_count += resource_count
        batch.payload_bytes += appended_bytes

    def flush_batches(self) -> Iterator[_FlushBatch]:
        # The final stable sort by destination and run preserves protocol and day order.
        for key in sorted(self._groups, key=lambda key: key[2:]):
            destination, run_id, _protocol, _day = key
            for batch in self._groups[key]:
                yield _FlushBatch(
                    destination=destination,
                    payload=_batch_payload(
                        run_id, [_source_event_payload(event) for event in batch.events]
                    ),
                    source_event_count=len(batch.events),
                )


def build_flush_batches(
    buffer_id: str,
    buckets: dict[_DestinationKey, dict[_AggregateKey, list[_AggregateBucket]]],
    source_batches: SourceBatches,
    flush_sequence: int,
) -> list[_FlushBatch]:
    """Materialize detached stores without owning mutable buffer lifecycle state."""
    batches = [
        *_build_aggregate_flush_batches(buffer_id, buckets, flush_sequence),
        *source_batches.flush_batches(),
    ]
    batches.sort(key=_flush_batch_sort_key)
    return batches


def _build_aggregate_flush_batches(
    buffer_id: str,
    buckets: dict[_DestinationKey, dict[_AggregateKey, list[_AggregateBucket]]],
    flush_sequence: int,
) -> list[_FlushBatch]:
    batches: list[_FlushBatch] = []
    for destination in sorted(buckets, key=_destination_sort_key):
        events_by_run = _events_by_run(buffer_id, destination, buckets[destination], flush_sequence)
        for run_id in sorted(events_by_run):
            events = events_by_run[run_id]
            for start in range(0, len(events), USAGE_EVENT_BATCH_SIZE):
                batch_events = events[start : start + USAGE_EVENT_BATCH_SIZE]
                batches.append(
                    _FlushBatch(
                        destination=destination,
                        payload=_batch_payload(run_id, [event.payload for event in batch_events]),
                        source_event_count=sum(event.source_event_count for event in batch_events),
                    )
                )
    return batches


def _events_by_run(
    buffer_id: str,
    destination: _DestinationKey,
    buckets: dict[_AggregateKey, list[_AggregateBucket]],
    flush_sequence: int,
) -> dict[str, list[_FlushEvent]]:
    events_by_run: dict[str, list[_FlushEvent]] = {}
    for aggregate_key in sorted(
        buckets,
        key=lambda item: (
            item.run_id,
            item.kind,
            item.provider,
            item.category,
        ),
    ):
        segments = buckets[aggregate_key]
        for segment_index, bucket in enumerate(segments):
            event = _FlushEvent(
                payload={
                    "idempotencyKey": _aggregate_idempotency_key(
                        buffer_id,
                        destination,
                        aggregate_key,
                        flush_sequence,
                        segment_index,
                    ),
                    "provider": aggregate_key.provider,
                    "category": aggregate_key.category,
                    "quantity": bucket.quantity,
                    "kind": aggregate_key.kind,
                },
                source_event_count=bucket.source_event_count,
            )
            events_by_run.setdefault(aggregate_key.run_id, []).append(event)
    return events_by_run


def _aggregate_idempotency_key(
    buffer_id: str,
    destination: _DestinationKey,
    aggregate_key: _AggregateKey,
    flush_sequence: int,
    segment_index: int,
) -> str:
    return derive_usage_idempotency_key(
        USAGE_EVENT_NAMESPACE_AGGREGATE,
        (
            buffer_id,
            str(flush_sequence),
            destination.url,
            destination.sandbox_token,
            destination.proxy_log_path,
            aggregate_key.run_id,
            aggregate_key.kind,
            aggregate_key.provider,
            aggregate_key.category,
            str(segment_index),
        ),
    )


def copy_source_event(event: UsageEvent) -> UsageEvent:
    copied: UsageEvent = {
        "idempotencyKey": event["idempotencyKey"],
        "kind": event["kind"],
        "provider": event["provider"],
        "category": event["category"],
        "quantity": event["quantity"],
    }
    if "protocol" in event:
        copied["protocol"] = event["protocol"]
    if "observedAt" in event:
        copied["observedAt"] = event["observedAt"]
    if "resources" in event:
        copied["resources"] = [resource.copy() for resource in event["resources"]]
    if "remainder" in event:
        copied["remainder"] = [item.copy() for item in event["remainder"]]
    return copied


def _source_event_payload(event: UsageEvent) -> dict:
    return dict(copy_source_event(event))


def _destination_sort_key(destination: _DestinationKey) -> tuple[str, str, str]:
    return destination.url, destination.sandbox_token, destination.proxy_log_path


def _flush_batch_sort_key(batch: _FlushBatch) -> tuple[str, str, str, str]:
    run_id = batch.payload.get("runId")
    return (*_destination_sort_key(batch.destination), run_id if isinstance(run_id, str) else "")
