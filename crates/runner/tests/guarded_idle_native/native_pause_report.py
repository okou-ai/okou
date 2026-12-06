#!/usr/bin/env python3
"""Validate original accepted-pause/public-repark-wait custody and required saving."""

import pathlib

import report
import speculative_fault_report as saving
import status_evidence
from cleanup_report import supplied_policy
from native_transition_report import validate_captured_request, validate_interrupted_transition
from report import exact

PREFIX = "NATIVE_PAUSE_WITNESS "
FAULTS = ("PauseDrop", "PauseObserverUnwind", "PauseProducerUnwind")
CASES = {f"{fault}-{mode}" for fault in FAULTS for mode in ("fresh", "snapshot")}
PHASES = ("inputs_verified", "pause_captured", "pause_accepted_waiting", "preparation_lost",
          "native_wait_progress", "request_producer_joined", "terminal_readiness_joined", "tail_blocked", "pool_wait_progress",
          "tail_wait_progress", "saving_joined", "status_wait_progress", "status_published",
          "producers_joined")


def validate(directory):
    directory = pathlib.Path(directory)
    result, collector, terminals = report._validate_cases(directory, CASES, report.PHASES)
    policy = supplied_policy(collector, result, "native_pause_policy_json")
    witnesses = report.collect_case_witnesses(
        directory / 'stdout.log', PREFIX, CASES,
        invalid_message="invalid native physical pause witness",
    )
    identities = report.original_resource_ids(result["cases"])
    paths, runners = set(), set()
    for case, events in witnesses.items():
        terminal = terminals[case]
        report.validate_witness_phases(
            events, PHASES, "missing duplicate or reordered native physical pause phases",
        )
        identity = report.witness_identity(result["cases"][case])
        if report.witness_identity_changed(events, identity):
            raise ValueError("native physical pause changed original physical owner")
        report.validate_terminal_witness_clock_order(
            terminal, events, tail_start_index=7, tail_end_index=10,
            message="native physical pause phase clocks lost ordering",
        )
        initial, captured = [event["evidence"] for event in events[:2]]
        ready = events[6]["evidence"]
        mode = case.rsplit("-", 1)[0]
        baseline = status_evidence.validate_initial_status_receipt(
            initial, policy, identity[0], paths,
            path_error="invalid or replayed native physical pause status path",
            receipt_error="native physical pause changed original inputs",
        )
        history_binding = status_evidence.bind_history_operation(
            captured, identities, baseline, identity[0],
            replay_error="native physical pause replayed run or resource identity",
            binding_error="native physical pause lost original history binding",
        )
        request_sha = validate_captured_request(
            events, sandbox=identity[0], mode=mode, history_binding=history_binding, repark=True,
        )
        runner = validate_interrupted_transition(
            events, repark=True, observer_unwound=mode == "PauseObserverUnwind",
            producer_unwound=mode == "PauseProducerUnwind", request_sha=request_sha,
        )
        exact(ready, {"pause_and_resume_readiness_joined":True,"ordinary_reuse_reopened":False,
            "state":"Uncertain","original_full_lease_active":True,"original_exit_polled_pending":True,
            "allocated":[2,4096,1]}, "original pause/resume readiness did not join under terminal-only custody")
        saving.validate_saving_progress(events[7:],terminal,baseline,policy,identities,runners,2,runner)
    return {**result,"format":"native-pause-report-v1","native_physical_pause_cancellation_complete":True,
            "fault_boundary":"genuine accepted physical pause while actual public repark awaits HTTP response",
            "producer_unwind_boundary":"response relay task after actual response delivery",
            "internal_vmm_execution_inflight_proven":False,"inflight_guest_rpc_cancellation_proven":False,
            "physical_pause_cancellation_proven":True,"full_supervisor_shutdown_proven":False}


if __name__ == "__main__":
    report.run_cli(validate, __doc__, sort_keys=True)
