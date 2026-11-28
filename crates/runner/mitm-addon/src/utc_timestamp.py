"""Current UTC timestamps for addon records."""

from datetime import UTC, datetime


def utc_millisecond_timestamp() -> str:
    return datetime.now(UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")
