"""Tests for the asynchronous JSONL writer state machine."""

import threading
from unittest.mock import patch

import jsonl_writer
from tests.jsonl_log_helpers import wait_for_jsonl_writes
from tests.thread_helpers import ThreadUnderTest


class _BlockedAppend:
    def __init__(self) -> None:
        self.started = threading.Event()
        self.release = threading.Event()
        self._append_lines = jsonl_writer._append_lines

    def __call__(self, path: str, lines: list[bytes]) -> None:
        self.started.set()
        self.release.wait()
        self._append_lines(path, lines)


def test_control_prefix_excludes_later_writes_and_survives_path_pruning(tmp_path):
    path = str(tmp_path / "network.jsonl")
    first_started = threading.Event()
    second_started = threading.Event()
    release_first = threading.Event()
    release_second = threading.Event()
    original = jsonl_writer.os.writev

    def writev(fd, buffers):
        if not first_started.is_set():
            first_started.set()
            assert release_first.wait(3)
        else:
            second_started.set()
            assert release_second.wait(3)
        return original(fd, buffers)

    with patch.object(jsonl_writer.os, "writev", side_effect=writev):
        try:
            jsonl_writer.write_jsonl_line(path, b"first\n", "network")
            assert first_started.wait(1)
            boundary = jsonl_writer.capture_flush_boundary(path)
            assert boundary is not None
            assert boundary.pending_count() == 1
            jsonl_writer.write_jsonl_line(path, b"second\n", "network")
            later = jsonl_writer.capture_flush_boundary(path)
            assert later is not None
            assert later.pending_count() == 2
            release_first.set()
            assert second_started.wait(1)
            assert boundary.pending_count() == 0
            assert later.pending_count() == 1
            assert (tmp_path / "network.jsonl").read_bytes() == b"first\n"
            assert not wait_for_jsonl_writes(path, timeout=0)
        finally:
            release_first.set()
            release_second.set()
            assert wait_for_jsonl_writes(path, timeout=2)
    # Once accounting prunes the quiescent path, the completed ticket remains
    # a stable result, not a lookup into a new path sequence epoch.
    assert later.pending_count() == 0
    assert boundary.pending_count() == 0
    jsonl_writer.write_jsonl_line(path, b"third\n", "network")
    assert wait_for_jsonl_writes(path, timeout=1)
    assert boundary.pending_count() == 0


def test_worker_start_failure_does_not_publish_or_consume_retry_capacity(tmp_path, mitm_ctx):
    log_path = tmp_path / "proxy.jsonl"
    line = b'{"message":"retry"}\n'

    with (
        patch.object(jsonl_writer, "MAX_PENDING_JSONL_WRITES", 1),
        patch.object(jsonl_writer, "MAX_PENDING_JSONL_BYTES", len(line)),
        mitm_ctx() as log,
    ):
        with patch.object(
            jsonl_writer.threading.Thread,
            "start",
            side_effect=RuntimeError("can't start new thread"),
        ):
            jsonl_writer.write_jsonl_line(str(log_path), line, "proxy")

        assert wait_for_jsonl_writes(log_path, timeout=0)
        assert jsonl_writer._worker is None
        assert not log_path.exists()

        jsonl_writer.write_jsonl_line(str(log_path), line, "proxy")
        assert wait_for_jsonl_writes(log_path, timeout=1)

        log.warn.assert_called_once_with("Failed to start JSONL writer for proxy log")
        assert log_path.read_bytes() == line


def test_writer_appends_vectored_batch_across_partial_writes(tmp_path, mitm_ctx):
    log_path = str(tmp_path / "network.jsonl")
    gate_started = threading.Event()
    release_gate = threading.Event()
    writev_calls: list[tuple[bytes, ...]] = []
    original_writev = jsonl_writer.os.writev

    def writev(fd: int, buffers: list[bytes | memoryview]) -> int:
        writev_calls.append(tuple(bytes(buffer) for buffer in buffers))
        if not gate_started.is_set():
            gate_started.set()
            release_gate.wait()

        remaining = 3
        limited_buffers: list[memoryview] = []
        for buffer in buffers:
            if not buffer:
                continue
            chunk_size = min(len(buffer), remaining)
            limited_buffers.append(memoryview(buffer)[:chunk_size])
            remaining -= chunk_size
            if remaining == 0:
                break
        return original_writev(fd, limited_buffers)

    with (
        patch.object(jsonl_writer, "MAX_JSONL_IOVECS", 2),
        patch.object(jsonl_writer.os, "writev", side_effect=writev),
        mitm_ctx() as log,
    ):
        try:
            jsonl_writer.write_jsonl_line(log_path, b"gate\n", "network")
            assert gate_started.wait(timeout=1)

            jsonl_writer.write_jsonl_line(log_path, b"first\n", "network")
            jsonl_writer.write_jsonl_line(log_path, b"", "network")
            jsonl_writer.write_jsonl_line(log_path, b"second\n", "network")
            jsonl_writer.write_jsonl_line(log_path, b"third\n", "network")
        finally:
            release_gate.set()

        assert wait_for_jsonl_writes(log_path, timeout=1)

    assert (tmp_path / "network.jsonl").read_bytes() == b"gate\nfirst\nsecond\nthird\n"
    assert all(len(buffers) <= 2 for buffers in writev_calls)
    assert any(len(buffers) == 2 and all(buffers) for buffers in writev_calls)
    log.warn.assert_not_called()


def test_writer_warns_and_retires_batch_when_writev_returns_zero(tmp_path, mitm_ctx):
    log_path = str(tmp_path / "network.jsonl")

    with (
        patch.object(jsonl_writer.os, "writev", return_value=0),
        mitm_ctx() as log,
    ):
        jsonl_writer.write_jsonl_line(log_path, b'{"action":"ALLOW"}\n', "network")
        assert wait_for_jsonl_writes(log_path, timeout=1)

    log.warn.assert_called_once_with("Failed to write network log: OSError: write returned 0 bytes")
    assert (tmp_path / "network.jsonl").read_bytes() == b""


def test_writer_rate_limits_append_failures_until_stable_recovery(tmp_path, mitm_ctx):
    missing_dir = tmp_path / "missing"
    failing_path = missing_dir / "network.jsonl"
    first_failing_path = tmp_path / "missing-0" / "network.jsonl"
    healthy_path = tmp_path / "healthy.jsonl"
    now = 0.0

    def monotonic() -> float:
        return now

    def write_and_flush(path: str, line: bytes) -> None:
        jsonl_writer.write_jsonl_line(path, line, "network")
        assert wait_for_jsonl_writes(path)

    with (
        patch.object(jsonl_writer.time, "monotonic", side_effect=monotonic),
        mitm_ctx() as log,
    ):
        for index in range(1000):
            path = tmp_path / f"missing-{index}" / "network.jsonl"
            write_and_flush(str(path), b"{}\n")

        assert log.warn.call_count == 1

        now = 59.0
        write_and_flush(str(healthy_path), b"healthy-before-interval\n")
        assert log.warn.call_count == 1

        now = 60.0
        write_and_flush(str(failing_path), b"{}\n")
        assert log.warn.call_count == 2

        now = 119.0
        write_and_flush(str(healthy_path), b"healthy-before-recovery\n")
        assert log.warn.call_count == 2

        missing_dir.mkdir()
        now = 120.0
        write_and_flush(str(failing_path), b"recovered\n")
        assert failing_path.read_bytes() == b"recovered\n"
        assert log.warn.call_args_list[2].args == ("JSONL log writes recovered",)

        failing_path.unlink()
        missing_dir.rmdir()
        write_and_flush(str(failing_path), b"{}\n")

    assert log.warn.call_count == 4
    for warning_index, expected_path in (
        (0, first_failing_path),
        (1, failing_path),
        (3, failing_path),
    ):
        warning = log.warn.call_args_list[warning_index].args[0]
        assert warning.startswith("Failed to write network log: FileNotFoundError: ")
        assert str(expected_path) in warning
    assert healthy_path.read_bytes() == b"healthy-before-interval\nhealthy-before-recovery\n"
    assert jsonl_writer._pending_bytes == 0
    assert jsonl_writer._queued_writes == 0
    assert not jsonl_writer._progress_by_path


def test_writer_does_not_recover_from_mixed_path_batch(tmp_path, mitm_ctx):
    initial_failure_path = tmp_path / "initial-missing" / "network.jsonl"
    gate_path = tmp_path / "gate.jsonl"
    healthy_path = tmp_path / "healthy.jsonl"
    mixed_failure_path = tmp_path / "mixed-missing" / "network.jsonl"
    gate_started = threading.Event()
    release_gate = threading.Event()
    mixed_batch_started = threading.Event()
    release_mixed_batch = threading.Event()
    original_writev = jsonl_writer.os.writev
    writev_calls = 0
    now = 0.0

    def monotonic() -> float:
        return now

    def write_and_flush(path: str, line: bytes) -> None:
        jsonl_writer.write_jsonl_line(path, line, "network")
        assert wait_for_jsonl_writes(path)

    def writev(fd: int, buffers: list[bytes | memoryview]) -> int:
        nonlocal writev_calls

        writev_calls += 1
        if writev_calls == 1:
            gate_started.set()
            release_gate.wait()
        elif writev_calls == 2:
            mixed_batch_started.set()
            release_mixed_batch.wait()
        return original_writev(fd, buffers)

    with (
        patch.object(jsonl_writer.time, "monotonic", side_effect=monotonic),
        mitm_ctx() as log,
    ):
        write_and_flush(str(initial_failure_path), b"{}\n")
        assert log.warn.call_count == 1

        now = 59.0
        with patch.object(jsonl_writer.os, "writev", side_effect=writev):
            try:
                jsonl_writer.write_jsonl_line(str(gate_path), b"gate\n", "network")
                assert gate_started.wait(timeout=1)

                jsonl_writer.write_jsonl_line(str(healthy_path), b"healthy\n", "network")
                jsonl_writer.write_jsonl_line(str(mixed_failure_path), b"{}\n", "network")
                release_gate.set()
                assert mixed_batch_started.wait(timeout=1)

                now = 60.0
                release_mixed_batch.set()
                assert wait_for_jsonl_writes(healthy_path)
                assert wait_for_jsonl_writes(mixed_failure_path)
            finally:
                release_gate.set()
                release_mixed_batch.set()

        assert gate_path.read_bytes() == b"gate\n"
        assert healthy_path.read_bytes() == b"healthy\n"
        assert log.warn.call_count == 2
        mixed_failure_warning = log.warn.call_args_list[1].args[0]
        assert mixed_failure_warning.startswith("Failed to write network log: FileNotFoundError: ")
        assert str(mixed_failure_path) in mixed_failure_warning

        now = 120.0
        write_and_flush(str(healthy_path), b"recovered\n")
        assert log.warn.call_args_list[2].args == ("JSONL log writes recovered",)


def test_writer_publishes_backlog_completion_once_per_batch(tmp_path):
    class ObservedCondition(threading.Condition):
        acquisitions = 0
        notifications = 0

        def __enter__(self):
            self.acquisitions += 1
            return super().__enter__()

        def notify_all(self) -> None:
            self.notifications += 1
            super().notify_all()

    gate_path = str(tmp_path / "gate.jsonl")
    pruned_path = str(tmp_path / "pruned.jsonl")
    waiter_path = str(tmp_path / "waiter.jsonl")
    later_write_path = str(tmp_path / "later.jsonl")
    gate_started = threading.Event()
    release_gate = threading.Event()
    target_batch_started = threading.Event()
    release_target_batch = threading.Event()
    later_batch_started = threading.Event()
    release_later_batch = threading.Event()
    condition = ObservedCondition()
    later_line = b"later-2\n"
    original_append_lines = jsonl_writer._append_lines

    def append_lines(path: str, lines: list[bytes]) -> None:
        if path == gate_path:
            gate_started.set()
            release_gate.wait()
        elif path == pruned_path:
            target_batch_started.set()
            release_target_batch.wait()
        elif path == later_write_path and lines == [later_line]:
            later_batch_started.set()
            release_later_batch.wait()
        original_append_lines(path, lines)

    with (
        patch.object(jsonl_writer, "_condition", condition),
        patch.object(jsonl_writer, "_append_lines", side_effect=append_lines),
    ):
        try:
            jsonl_writer.write_jsonl_line(gate_path, b"gate\n", "proxy")
            assert gate_started.wait(timeout=1)

            jsonl_writer.write_jsonl_line(pruned_path, b"pruned-1\n", "proxy")
            jsonl_writer.write_jsonl_line(pruned_path, b"pruned-2\n", "proxy")
            jsonl_writer.write_jsonl_line(waiter_path, b"waiter-1\n", "proxy")
            jsonl_writer.write_jsonl_line(waiter_path, b"waiter-2\n", "proxy")
            jsonl_writer.write_jsonl_line(later_write_path, b"later-1\n", "proxy")

            ticket = jsonl_writer.capture_flush_boundary(waiter_path)
            assert ticket is not None
            assert ticket.pending_count() == 2

            release_gate.set()
            assert target_batch_started.wait(timeout=1)

            jsonl_writer.write_jsonl_line(later_write_path, later_line, "proxy")
            later_ticket = jsonl_writer.capture_flush_boundary(later_write_path)
            assert later_ticket is not None
            assert later_ticket.pending_count() == 2
            condition.acquisitions = 0
            condition.notifications = 0
            release_target_batch.set()
            assert later_batch_started.wait(timeout=1)

            assert condition.acquisitions == 1
            assert condition.notifications == 1
            assert ticket.pending_count() == 0
            assert later_ticket.pending_count() == 1
            assert pruned_path not in jsonl_writer._progress_by_path
            assert waiter_path not in jsonl_writer._progress_by_path
            assert jsonl_writer._pending_bytes == len(later_line)
            assert jsonl_writer._queued_writes == 1

            release_later_batch.set()
            assert wait_for_jsonl_writes(later_write_path, timeout=1)
            assert later_ticket.pending_count() == 0

            assert (tmp_path / "pruned.jsonl").read_bytes() == b"pruned-1\npruned-2\n"
            assert (tmp_path / "waiter.jsonl").read_bytes() == b"waiter-1\nwaiter-2\n"
            assert (tmp_path / "later.jsonl").read_bytes() == b"later-1\nlater-2\n"
        finally:
            release_gate.set()
            release_target_batch.set()
            release_later_batch.set()
            jsonl_writer.shutdown_writer(timeout=None)


def test_completed_write_prunes_path_state_without_explicit_flush(tmp_path):
    log_path = str(tmp_path / "proxy.jsonl")

    def path_state_pruned() -> bool:
        return log_path not in jsonl_writer._progress_by_path and jsonl_writer._pending_bytes == 0

    jsonl_writer.write_jsonl_line(log_path, b'{"message":"done"}\n', "proxy")
    with jsonl_writer._condition:
        assert jsonl_writer._condition.wait_for(path_state_pruned, timeout=1)

    assert log_path not in jsonl_writer._progress_by_path
    assert jsonl_writer._pending_bytes == 0
    assert (tmp_path / "proxy.jsonl").read_bytes().splitlines()


def test_delayed_observer_finishes_after_a_later_prefix_and_path_reuse(tmp_path):
    log_path = str(tmp_path / "net.jsonl")
    waiting = threading.Event()
    woke = threading.Event()
    resume = threading.Event()

    class DelayedCondition(threading.Condition):
        def wait(self, timeout: float | None = None) -> bool:
            if threading.current_thread().name != "first-observer":
                return super().wait(timeout)
            waiting.set()
            notified = super().wait(timeout)
            # Let a later observer finish and the same path start a new sequence
            # before the first observer checks its captured progress again.
            self.release()
            try:
                woke.set()
                assert resume.wait(timeout=3)
            finally:
                self.acquire()
            return notified

    def observe_first() -> None:
        assert wait_for_jsonl_writes(log_path, timeout=2)

    first = ThreadUnderTest(target=observe_first, name="first-observer", daemon=True)
    blocked = _BlockedAppend()
    reused = _BlockedAppend()
    with (
        patch.object(jsonl_writer, "_condition", DelayedCondition()),
        patch.object(jsonl_writer, "_append_lines", side_effect=blocked) as append,
    ):
        try:
            jsonl_writer.write_jsonl_line(log_path, b"first\n", "network")
            assert blocked.started.wait(timeout=1)
            first.start()
            assert waiting.wait(timeout=1)

            jsonl_writer.write_jsonl_line(log_path, b"second\n", "network")
            ticket = jsonl_writer.capture_flush_boundary(log_path)
            assert ticket is not None
            assert ticket.pending_count() == 2
            blocked.release.set()
            assert woke.wait(timeout=1)
            assert wait_for_jsonl_writes(log_path, timeout=1)
            assert ticket.pending_count() == 0
            assert log_path not in jsonl_writer._progress_by_path

            append.side_effect = reused
            jsonl_writer.write_jsonl_line(log_path, b"third\n", "network")
            assert reused.started.wait(timeout=1)
            resume.set()
            first.join_and_raise(timeout=1)
            assert ticket.pending_count() == 0
            assert not wait_for_jsonl_writes(log_path, timeout=0)
        finally:
            resume.set()
            blocked.release.set()
            reused.release.set()
            first.join(timeout=1)
            assert wait_for_jsonl_writes(log_path, timeout=2)

    assert log_path not in jsonl_writer._progress_by_path
    assert jsonl_writer._pending_bytes == 0
    assert jsonl_writer._queued_writes == 0
    assert (tmp_path / "net.jsonl").read_bytes() == b"first\nsecond\nthird\n"


def test_shutdown_writer_returns_when_normal_write_backlog_is_full(tmp_path):
    log_path = str(tmp_path / "net.jsonl")
    line = b'{"action":"ALLOW"}\n'
    shutdown_thread: ThreadUnderTest | None = None
    blocked_append = _BlockedAppend()

    def shutdown_writer() -> None:
        jsonl_writer.shutdown_writer(timeout=0.01)

    with (
        patch.object(jsonl_writer, "_append_lines", side_effect=blocked_append),
    ):
        try:
            jsonl_writer.write_jsonl_line(log_path, line, "network")
            assert blocked_append.started.wait(timeout=1)

            for _ in range(jsonl_writer.MAX_PENDING_JSONL_WRITES):
                jsonl_writer.write_jsonl_line(log_path, line, "network")

            assert (
                jsonl_writer._progress_by_path[log_path].accepted
                == jsonl_writer.MAX_PENDING_JSONL_WRITES
            )
            assert jsonl_writer._queued_writes == jsonl_writer.MAX_PENDING_JSONL_WRITES
            assert jsonl_writer._pending_bytes == jsonl_writer.MAX_PENDING_JSONL_WRITES * len(line)

            shutdown_thread = ThreadUnderTest(
                target=shutdown_writer,
                daemon=True,
            )
            shutdown_thread.start()
            shutdown_thread.join(timeout=0.5)
            shutdown_thread.raise_if_failed()
            assert not shutdown_thread.is_alive()
        finally:
            blocked_append.release.set()
            if shutdown_thread is not None:
                shutdown_thread.join(timeout=2)
            jsonl_writer.reset_for_tests()

    assert len((tmp_path / "net.jsonl").read_bytes().splitlines()) == (
        jsonl_writer.MAX_PENDING_JSONL_WRITES
    )


def test_shutdown_writer_timeout_preserves_state_for_retry(tmp_path):
    log_path = str(tmp_path / "net.jsonl")
    accepted_line = b'{"action":"ALLOW"}\n'
    rejected_line = b'{"action":"BLOCK"}\n'
    blocked_append = _BlockedAppend()

    with patch.object(jsonl_writer, "_append_lines", side_effect=blocked_append):
        try:
            jsonl_writer.write_jsonl_line(log_path, accepted_line, "network")
            assert blocked_append.started.wait(timeout=1)

            worker = jsonl_writer._worker
            assert worker is not None
            assert worker.is_alive()

            assert jsonl_writer.shutdown_writer(timeout=0) is False
            assert jsonl_writer._worker is worker
            assert worker.is_alive()
            assert jsonl_writer._stop_enqueued

            jsonl_writer.write_jsonl_line(log_path, rejected_line, "network")
        finally:
            blocked_append.release.set()

        assert jsonl_writer.shutdown_writer(timeout=None) is True

    assert jsonl_writer._worker is None
    assert not jsonl_writer._stop_enqueued
    assert (tmp_path / "net.jsonl").read_bytes() == accepted_line


def test_observer_timeout_leaves_writer_ticket_pending(tmp_path):
    log_path = str(tmp_path / "net.jsonl")
    blocked_append = _BlockedAppend()

    with patch.object(jsonl_writer, "_append_lines", side_effect=blocked_append):
        try:
            jsonl_writer.write_jsonl_line(log_path, b'{"action":"ALLOW"}\n', "network")
            assert blocked_append.started.wait(timeout=1)

            ticket = jsonl_writer.capture_flush_boundary(log_path)
            assert ticket is not None
            assert not wait_for_jsonl_writes(log_path, timeout=0.01)
            assert ticket.pending_count() == 1
        finally:
            blocked_append.release.set()
            assert wait_for_jsonl_writes(log_path, timeout=1)

    assert ticket.pending_count() == 0
    assert log_path not in jsonl_writer._progress_by_path
