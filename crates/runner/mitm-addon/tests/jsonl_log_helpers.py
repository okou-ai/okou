"""Helpers for observing async JSONL test logs."""

import json
from pathlib import Path
from typing import Any

import jsonl_writer


def wait_for_jsonl_writes(path: str | Path, *, timeout: float | None = None) -> bool:
    """Wait for accepted attempts, including failures, without using a control slot."""
    with jsonl_writer._condition:
        progress = jsonl_writer._progress_by_path.get(str(path))
        if progress is None:
            return True
        # Keep this object even if the writer prunes and reuses the path before we wake.
        target = progress.accepted
        return jsonl_writer._condition.wait_for(lambda: progress.completed >= target, timeout)


def read_jsonl_text_after_flush(path: Path, *, missing_ok: bool = False) -> str:
    wait_for_jsonl_writes(path)
    try:
        return path.read_text()
    except FileNotFoundError:
        if missing_ok:
            return ""
        raise


def read_jsonl_entries_after_flush(path: Path, *, missing_ok: bool = False) -> list[dict[str, Any]]:
    return [
        json.loads(line)
        for line in read_jsonl_text_after_flush(path, missing_ok=missing_ok).splitlines()
    ]


def jsonl_exists_after_flush(path: Path) -> bool:
    wait_for_jsonl_writes(path)
    return path.exists()
