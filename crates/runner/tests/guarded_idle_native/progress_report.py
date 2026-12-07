"""Shared physical-observation and heartbeat receipts for held native work."""

import pressure_report
import report

def identifier(value):
    return isinstance(value, str) and report.is_canonical_uuid(value)


def observer(value, begin, end):
    if (not isinstance(value, dict) or set(value) != {"started_ns", "completed_ns", "available_bytes",
            "age_ns", "read_duration_ns", "joined"} or value["joined"] is not True
            or any(not pressure_report.integer(value[k]) for k in value if k != "joined")
            or not begin < value["started_ns"] < value["completed_ns"] < end
            or not 0 < value["available_bytes"]
            or not value["read_duration_ns"] <= value["age_ns"] <= value["completed_ns"]-value["started_ns"]
            or value["age_ns"] >= 5_000_000_000):
        raise ValueError("foreground observer did not complete a new joined real read inside the held wait")


def strict_held_lock_clocks(evidence, begin, end, *, clock):
    """Validate strictly ordered pool and status lock clocks in one window."""
    held = clock(evidence.get("pool_held_ns"), begin, end)
    status_held = clock(evidence.get("status_held_ns"), held, end)
    return held, status_held


def held_pool_observer(pool, begin, end, message):
    """Validate clocks and a joined read while the pool and status locks are held."""
    held, status_held, heartbeat_pending = [
        pool.get(key) for key in ("pool_held_ns", "status_held_ns", "heartbeat_pending_ns")
    ]
    if (not all(report.positive_integer(t) for t in (held, status_held, heartbeat_pending))
            or not begin < held <= status_held < heartbeat_pending < end):
        raise ValueError(message)
    observer(pool.get("observer"), heartbeat_pending, end)
    return held, status_held, heartbeat_pending


def heartbeat(value, sequence, begin, end, allocated=(2, 4096)):
    if (not isinstance(value, dict) or set(value) != {"receipt", "send_joined", "completed_ns"}
            or value["send_joined"] is not True or not report.positive_integer(value["completed_ns"])):
        raise ValueError("foreground heartbeat send was not positively joined")
    receipt = value["receipt"]
    if (not isinstance(receipt, dict) or set(receipt) != {"received_ns", "acknowledgement_status", "state"}
            or type(receipt["acknowledgement_status"]) is not int or receipt["acknowledgement_status"] != 204
            or not report.positive_integer(receipt["received_ns"])
            or not begin < receipt["received_ns"] < value["completed_ns"] < end):
        raise ValueError("foreground heartbeat request/acknowledgement is outside the held wait")
    state = receipt["state"]
    if (not isinstance(state, dict) or not identifier(state.get("runnerId"))
            or not pressure_report.integer(state.get("snapshotGeneration"), 1)
            or type(state.get("snapshotSequence")) is not int or state["snapshotSequence"] != sequence
            or state.get("group") != "native-foreground" or state.get("mode") != "running"
            or type(state.get("allocatedVcpu")) is not int or state["allocatedVcpu"] != allocated[0]
            or type(state.get("allocatedMemoryMb")) is not int or state["allocatedMemoryMb"] != allocated[1]):
        raise ValueError("foreground heartbeat lost its original generation/sequence/full lease")
    return state["runnerId"], state["snapshotGeneration"]


def claim_heartbeat_identity(original, subsequent, seen, message):
    """Require one unchanged and previously unclaimed identity for the case."""
    if any(original != identity for identity in subsequent) or original in seen:
        raise ValueError(message)
    seen.add(original)
