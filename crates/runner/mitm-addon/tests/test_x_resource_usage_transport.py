"""Resource usage survives buffering, bounded batching and delivery retries."""

import contextlib
import copy
import json
import urllib.request
import uuid
from datetime import UTC, datetime
from unittest.mock import patch

import pytest

import usage
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush
from tests.usage_buffer_helpers import RecordingEnqueue, event
from usage.buffer import UsageEvent, batching, seen_source_idempotency_keys
from usage.buffer.models import MAX_RESOURCE_BATCH_BYTES
from usage.counters import delivery_snapshot

_RUN_ID = "00000000-0000-4000-8000-000000000001"
_OTHER_RUN_ID = "00000000-0000-4000-8000-000000000002"


def _resource_event(
    source: str,
    *,
    ids: int = 1,
    observed_at: str = "2026-09-18T12:00:00.000Z",
) -> UsageEvent:
    return {
        "idempotencyKey": str(uuid.uuid5(uuid.NAMESPACE_URL, source)),
        "kind": "connector",
        "provider": "x",
        "category": "posts.read",
        "quantity": ids,
        "protocol": "x-resource-v1",
        "observedAt": observed_at,
        "resources": [{"id": str(index).zfill(32), "occurrences": 1} for index in range(ids)],
        "remainder": [],
    }


def _buffer(tmp_path, events: list[UsageEvent], *, run_id: str = _RUN_ID) -> int:
    # Ordinary admission must also preserve a resource source automatically.
    return usage.buffer_usage_events(
        "https://api.okou.ai/api/webhooks/run/usage-event",
        "token-a",
        run_id,
        events,
        str(tmp_path / "proxy.jsonl"),
    )


def _buffer_sources(tmp_path, events: list[UsageEvent], *, atomic_source_key=None) -> int:
    return usage.buffer_source_usage_events(
        "https://api.okou.ai/api/webhooks/run/usage-event",
        "token-a",
        _RUN_ID,
        events,
        str(tmp_path / "proxy.jsonl"),
        atomic_source_key=atomic_source_key,
    )


class _Clock(datetime):
    current = datetime(2026, 9, 18, 12, tzinfo=UTC)

    @classmethod
    def now(cls, tz=None):
        return cls.current.astimezone(tz)


@pytest.mark.parametrize("atomic_source_key", [None, "group"])
def test_source_admission_encodes_resources_once(tmp_path, atomic_source_key):
    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    source = _resource_event("single", ids=1000)
    encoded_resources = 0

    def count_encodes(value):
        nonlocal encoded_resources
        data = usage.webhook.encode_webhook_json(value)
        if b'"resources"' in data:
            encoded_resources += 1
        return data

    with patch.object(batching, "encode_webhook_json", count_encodes):
        assert _buffer_sources(tmp_path, [source], atomic_source_key=atomic_source_key) == 1
    assert encoded_resources == 1
    assert usage.flush_usage_events(trigger="test") == 1
    assert enqueue.last_call.payload["events"] == [source]


def test_legacy_source_admission_skips_json_sizing(tmp_path):
    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    source = event(source_key="legacy")
    with patch.object(
        batching, "encode_webhook_json", wraps=usage.webhook.encode_webhook_json
    ) as encode:
        assert _buffer_sources(tmp_path, [source]) == 1
    encode.assert_not_called()
    assert usage.flush_usage_events(trigger="test") == 1
    assert enqueue.last_call.payload["events"] == [source]


def test_resource_admission_copies_nested_fields_and_dedupes_after_flush(tmp_path):
    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    source = _resource_event("copy")
    assert "resources" in source
    source["quantity"] = 5
    source["resources"][0]["occurrences"] = 3
    source["remainder"] = [{"reason": "missing_id", "quantity": 2}]
    expected = copy.deepcopy(source)
    assert _buffer(tmp_path, [source]) == 1
    source["resources"][0]["id"] = "999"
    source["resources"].append({"id": "42", "occurrences": 1})
    source["remainder"][0]["quantity"] = 500
    source["observedAt"] = "2026-09-19T00:00:00.000Z"

    assert usage.flush_usage_events(trigger="test") == 1
    assert enqueue.last_call.payload["events"] == [expected]
    assert _buffer(tmp_path, [expected]) == 0
    assert usage.flush_usage_events(trigger="test") == 0


def test_resource_batches_partition_protocol_day_and_run(tmp_path):
    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    sources = [
        _resource_event("today"),
        _resource_event("yesterday", observed_at="2026-09-17T23:59:59.999Z"),
        _resource_event("zero", ids=0),
    ]
    for source in sources:
        assert _buffer(tmp_path, [source]) == 1
    assert _buffer(tmp_path, [event(source_key="legacy-1", quantity=2)]) == 1
    assert _buffer(tmp_path, [event(source_key="legacy-2", quantity=3)]) == 1
    enqueue.assert_not_called()
    other = _resource_event("other-run")
    assert _buffer(tmp_path, [other], run_id=_OTHER_RUN_ID) == 1

    aggregate, yesterday, today, other_run = enqueue.payloads
    assert aggregate["runId"] == _RUN_ID
    assert [item["quantity"] for item in aggregate["events"]] == [5]
    assert yesterday == {"runId": _RUN_ID, "events": [sources[1]]}
    assert today == {"runId": _RUN_ID, "events": [sources[0], sources[2]]}
    assert other_run == {"runId": _OTHER_RUN_ID, "events": [other]}


def test_close_resets_source_batches_across_destinations_and_protocols(tmp_path):
    enqueue = RecordingEnqueue()
    buffer = usage.buffer.UsageEventBuffer(timer_enabled=False, enqueue_webhook=enqueue)
    url = "https://api.okou.ai/api/webhooks/run/usage-event"
    path = str(tmp_path / "proxy.jsonl")
    legacy = event(source_key="legacy")
    first, second = _resource_event("first"), _resource_event("second")
    assert buffer.buffer_usage_events(url, "b", _RUN_ID, [second], path) == 1
    buffer.close()

    assert buffer.buffer_usage_events(url, "b", _RUN_ID, [second], path) == 1
    assert (
        buffer.buffer_usage_events(
            url, "a", _RUN_ID, [first, legacy], path, preserve_source_idempotency=True
        )
        == 2
    )
    enqueue.assert_not_called()
    assert buffer.flush_usage_events(trigger="test") == 3
    assert [(call.sandbox_token, call.payload["events"]) for call in enqueue.calls] == [
        ("a", [legacy]),
        ("a", [first]),
        ("b", [second]),
    ]


@pytest.mark.parametrize("event_count", [100, 101])
def test_resource_event_count_boundary(tmp_path, event_count):
    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    sources = [_resource_event(str(index), ids=0) for index in range(event_count)]
    assert _buffer(tmp_path, sources) == event_count
    usage.flush_usage_events(trigger="test")
    assert [len(payload["events"]) for payload in enqueue.payloads] == (
        [100] if event_count == 100 else [100, 1]
    )
    assert [item for payload in enqueue.payloads for item in payload["events"]] == sources


def test_resource_id_batch_bound_counts_entries_across_sources(tmp_path):
    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    sources = [
        _resource_event("first", ids=600),
        _resource_event("second", ids=400),
        _resource_event("third"),
    ]
    assert _buffer(tmp_path, sources) == 3
    usage.flush_usage_events(trigger="test")
    assert [
        sum(len(item["resources"]) for item in payload["events"]) for payload in enqueue.payloads
    ] == [1000, 1]
    assert [item for payload in enqueue.payloads for item in payload["events"]] == sources


def test_maximum_resource_request_preserves_observations_within_wire_byte_limit(tmp_path):
    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    sources = [_resource_event(f"source-{index}", ids=10) for index in range(100)]
    assert _buffer(tmp_path, sources) == 100
    usage.flush_usage_events(trigger="test")
    enqueue.assert_called_once()
    payload = enqueue.last_call.payload
    assert payload["runId"] == _RUN_ID
    assert payload["events"] == sources
    assert sum(len(item["resources"]) for item in payload["events"]) == 1000
    assert all(
        len(resource["id"]) == 32 for item in sources for resource in item.get("resources", [])
    )
    assert len(json.dumps(payload).encode()) <= MAX_RESOURCE_BATCH_BYTES


def test_oversized_immutable_source_is_rejected_without_rekeying(tmp_path):
    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    source = _resource_event("large", ids=1001)
    with patch.object(
        batching, "encode_webhook_json", wraps=usage.webhook.encode_webhook_json
    ) as encode:
        assert _buffer(tmp_path, [source]) == 0
    encode.assert_not_called()
    assert usage.flush_usage_events(trigger="test") == 0
    enqueue.assert_not_called()
    assert seen_source_idempotency_keys([source["idempotencyKey"]]) == set()
    entries = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
    assert any(entry.get("reason") == "x_resource_event_too_large" for entry in entries)


def test_resource_wire_limit_is_inclusive_before_consuming_atomic_keys(tmp_path):
    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    first = _resource_event("first")
    last = _resource_event("last")
    last["category"] = 'escaped"\\雪'
    size = len(usage.webhook.encode_webhook_json({"runId": _RUN_ID, "events": [last]}))
    last["category"] += "x" * (MAX_RESOURCE_BATCH_BYTES + 1 - size)
    assert _buffer_sources(tmp_path, [first, last], atomic_source_key="group") == 0
    assert _buffer(tmp_path, [last]) == 0
    last["category"] = last["category"][:-1]
    assert _buffer_sources(tmp_path, [first, last], atomic_source_key="group") == 2
    assert usage.flush_usage_events(trigger="test") == 2
    assert [payload["events"] for payload in enqueue.payloads] == [[first], [last]]
    assert (
        len(usage.webhook.encode_webhook_json(enqueue.last_call.payload))
        == MAX_RESOURCE_BATCH_BYTES
    )


def test_resource_id_heavy_batches_trigger_existing_flush_threshold(tmp_path):
    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    for index in range(3):
        assert _buffer(tmp_path, [_resource_event(str(index), ids=1000)]) == 1
    enqueue.assert_not_called()
    assert _buffer(tmp_path, [_resource_event("fourth", ids=1000)]) == 1
    assert enqueue.call_count == 4
    assert delivery_snapshot()["buffered"] == 0


def test_sequential_sources_do_linear_grouping_work_and_flush_on_row_301(tmp_path):
    class CountingRunId(str):
        hashes = 0

        def __hash__(self) -> int:
            self.hashes += 1
            return super().__hash__()

    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    run_id = CountingRunId(_RUN_ID)
    sources = [_resource_event(str(index)) for index in range(302)]
    for source in sources[:300]:
        assert _buffer(tmp_path, [source], run_id=run_id) == 1
    enqueue.assert_not_called()
    # Allow lookups and insertions per new row. Regrouping every prefix hashes 45,150 keys.
    assert run_id.hashes <= 2 * 300

    assert _buffer(tmp_path, [sources[299]], run_id=run_id) == 0
    enqueue.assert_not_called()
    assert _buffer(tmp_path, [sources[300]], run_id=run_id) == 1
    assert [len(payload["events"]) for payload in enqueue.payloads] == [100, 100, 100, 1]
    assert [item for payload in enqueue.payloads for item in payload["events"]] == sources[:301]

    assert _buffer(tmp_path, [sources[301]], run_id=run_id) == 1
    assert usage.flush_usage_events(trigger="test") == 1
    assert enqueue.last_call.payload["events"] == [sources[301]]


def test_resource_batch_threshold_includes_envelope_and_separators(tmp_path):
    enqueue = RecordingEnqueue()
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    sources = [_resource_event(str(index)) for index in range(5)]
    pair_size = len(json.dumps({"runId": _RUN_ID, "events": sources[:2]}).encode())
    # With the small neighbor, the first event fits exactly and the next two miss by one byte.
    padding = "x" * (MAX_RESOURCE_BATCH_BYTES - pair_size)
    sources[0]["category"] += padding
    sources[2]["category"] += padding + "x"
    sources[4]["category"] += padding + "x"
    for source in sources[:4]:
        assert _buffer(tmp_path, [source]) == 1
    enqueue.assert_not_called()
    assert _buffer(tmp_path, [sources[4]]) == 1
    assert [payload["events"] for payload in enqueue.payloads] == [
        sources[:2],
        [sources[2]],
        [sources[3]],
        [sources[4]],
    ]
    assert len(json.dumps(enqueue.payloads[0]).encode()) == MAX_RESOURCE_BATCH_BYTES


def test_partial_saturation_keeps_resource_payload_unchanged(tmp_path):
    def saturate_second(_url, _token, payload, _path, _log_type):
        return payload["events"][0]["idempotencyKey"] == first["idempotencyKey"]

    first = _resource_event("first", ids=1000)
    second = _resource_event("second", ids=1000)
    enqueue = RecordingEnqueue(side_effect=saturate_second)
    usage.reset_usage_buffer_for_tests(enqueue_webhook=enqueue)
    assert _buffer(tmp_path, [first, second]) == 2
    assert usage.flush_usage_events(trigger="test") == 1
    retained = json.dumps(enqueue.last_call.payload).encode()
    assert delivery_snapshot()["buffered"] == 1
    enqueue.side_effect = None
    enqueue.clear()
    assert usage.flush_usage_events(trigger="test") == 1
    assert json.dumps(enqueue.last_call.payload).encode() == retained
    assert delivery_snapshot()["buffered"] == 0


def test_resource_http_retries_and_shutdown_keep_same_wire_payload(tmp_path, sync_usage_executor):
    opened: list[bytes] = []

    def open_request(request, *, timeout):
        assert timeout == 10
        opened.append(request.data)
        if len(opened) <= 2:
            raise TimeoutError("synthetic retry")
        return contextlib.nullcontext()

    _Clock.current = datetime(2026, 9, 18, 12, tzinfo=UTC)
    source = _resource_event("retry")
    _buffer(tmp_path, [source])
    with (
        patch.object(usage.webhook, "datetime", _Clock),
        patch.object(urllib.request.OpenerDirector, "open", side_effect=open_request),
        patch.object(usage.webhook.time, "sleep"),
    ):
        assert usage.flush_usage_events(trigger="test") == 1
        assert delivery_snapshot()["buffered"] == 1
        sync_usage_executor.shutdown(wait=True)
        usage.drain_usage_events_after_executor_shutdown()
    expected = json.dumps({"runId": _RUN_ID, "events": [source]}).encode()
    assert opened == [expected] * 3
    snapshot = delivery_snapshot()
    assert snapshot["buffered"] == snapshot["reports"] == 0
    assert snapshot["outcomes"] == {
        "success": 1,
        "retryable_failure": 1,
        "permanent_failure": 0,
    }
    assert usage.webhook.pending_delivery_payload_count_for_tests() == 0


@pytest.mark.parametrize("expired", [False, True])
def test_resource_observation_uses_two_utc_dates_not_rolling_48_hours(
    tmp_path, sync_usage_executor, expired
):
    del sync_usage_executor
    _Clock.current = datetime(2026, 9, 19, 0, tzinfo=UTC)
    source = _resource_event(
        "expiry", observed_at="2026-09-17T23:59:59.999Z" if expired else "2026-09-18T00:00:00.000Z"
    )
    _buffer(tmp_path, [source])
    with (
        patch.object(usage.webhook, "datetime", _Clock),
        patch.object(
            urllib.request.OpenerDirector, "open", return_value=contextlib.nullcontext()
        ) as opened,
    ):
        assert usage.flush_usage_events(trigger="test") == 1
    assert opened.call_count == (0 if expired else 1)
    assert delivery_snapshot()["buffered"] == delivery_snapshot()["reports"] == 0
    outcomes = delivery_snapshot()["outcomes"]
    assert isinstance(outcomes, dict)
    assert outcomes["permanent_failure"] == int(expired)
    if expired:
        entries = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
        assert any(entry.get("reason") == "x_resource_observation_expired" for entry in entries)
    assert usage.flush_usage_events(trigger="test") == 0


def test_resource_http_retry_rechecks_day_after_first_attempt(tmp_path, sync_usage_executor):
    del sync_usage_executor
    _Clock.current = datetime(2026, 9, 18, 23, 59, 59, tzinfo=UTC)
    source = _resource_event("midnight", observed_at="2026-09-17T23:59:59.999Z")
    opened: list[bytes] = []

    def open_request(request, *, timeout):
        assert timeout == 10
        opened.append(request.data)
        _Clock.current = datetime(2026, 9, 19, 0, tzinfo=UTC)
        raise TimeoutError("response lost across midnight")

    _buffer(tmp_path, [source])
    with (
        patch.object(usage.webhook, "datetime", _Clock),
        patch.object(urllib.request.OpenerDirector, "open", side_effect=open_request),
        patch.object(usage.webhook.time, "sleep"),
    ):
        assert usage.flush_usage_events(trigger="test") == 1
    assert len(opened) == 1
    assert json.loads(opened[0])["events"] == [source]
    snapshot = delivery_snapshot()
    assert snapshot["buffered"] == snapshot["reports"] == 0
    assert snapshot["outcomes"] == {
        "success": 0,
        "retryable_failure": 0,
        "permanent_failure": 1,
    }
    assert usage.webhook.pending_delivery_payload_count_for_tests() == 0
    assert usage.flush_usage_events(trigger="test") == 0


def test_expired_retained_source_does_not_discard_newer_live_source(tmp_path, sync_usage_executor):
    del sync_usage_executor
    _Clock.current = datetime(2026, 9, 18, 23, 59, 59, tzinfo=UTC)
    old_source = _resource_event("retained-old", observed_at="2026-09-17T23:59:59.999Z")
    new_source = _resource_event("live-new", observed_at="2026-09-18T23:59:59.999Z")
    opened: list[bytes] = []

    def open_request(request, *, timeout):
        assert timeout == 10
        opened.append(request.data)
        if len(opened) <= 2:
            raise TimeoutError("synthetic unavailable upstream")
        return contextlib.nullcontext()

    _buffer(tmp_path, [old_source])
    with (
        patch.object(usage.webhook, "datetime", _Clock),
        patch.object(urllib.request.OpenerDirector, "open", side_effect=open_request),
        patch.object(usage.webhook.time, "sleep"),
    ):
        assert usage.flush_usage_events(trigger="test") == 1
        assert delivery_snapshot()["buffered"] == 1
        _buffer(tmp_path, [new_source])
        _Clock.current = datetime(2026, 9, 19, 0, tzinfo=UTC)
        assert usage.flush_usage_events(trigger="test") == 2
    assert len(opened) == 3
    assert opened[0] == opened[1]
    assert json.loads(opened[2])["events"] == [new_source]
    snapshot = delivery_snapshot()
    assert snapshot["buffered"] == snapshot["reports"] == 0
    assert snapshot["outcomes"] == {
        "success": 1,
        "retryable_failure": 1,
        "permanent_failure": 1,
    }
    assert usage.webhook.pending_delivery_payload_count_for_tests() == 0
