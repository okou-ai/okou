#!/usr/bin/env python3
"""Validate original accepted-resume/public-API-wait custody and required saving."""

import pathlib

import report
import speculative_fault_report as saving
import status_evidence
from cleanup_report import supplied_policy
from native_transition_report import validate_captured_request, validate_interrupted_transition

PREFIX = "NATIVE_UNPARK_WITNESS "
FAULTS = ("UnparkDrop", "UnparkObserverUnwind", "UnparkProducerUnwind")
CASES = {f"{fault}-{mode}" for fault in FAULTS for mode in ("fresh", "snapshot")}
PHASES = ("inputs_verified", "resume_captured", "resume_accepted_waiting", "preparation_lost",
          "native_wait_progress", "request_producer_joined", "tail_blocked", "pool_wait_progress",
          "tail_wait_progress", "saving_joined", "status_wait_progress", "status_published",
          "producers_joined")


def validate(directory):
    directory = pathlib.Path(directory)
    result, collector, terminals = report._validate_cases(directory, CASES, report.PHASES)
    policy = supplied_policy(collector, result, "native_unpark_policy_json")
    witnesses = report.collect_case_witnesses(
        directory / 'stdout.log', PREFIX, CASES,
        invalid_message="invalid native unpark witness",
    )
    identities = report.original_resource_ids(result["cases"])
    paths, runners = set(), set()
    for case, events in witnesses.items():
        terminal = terminals[case]
        report.validate_witness_phases(
            events, PHASES, "missing duplicate or reordered native unpark phases",
        )
        identity = report.witness_identity(result["cases"][case])
        if report.witness_identity_changed(events, identity):
            raise ValueError("native unpark changed original physical owner")
        report.validate_terminal_witness_clock_order(
            terminal, events, tail_start_index=6, tail_end_index=9,
            message="native unpark phase clocks lost ordering",
        )
        initial, captured = [event["evidence"] for event in events[:2]]
        mode = case.rsplit("-", 1)[0]
        baseline = status_evidence.validate_initial_status_receipt(
            initial, policy, identity[0], paths,
            path_error="invalid or replayed native unpark status path",
            receipt_error="native unpark changed original inputs",
        )
        history_binding = status_evidence.bind_history_operation(
            captured, identities, baseline, identity[0],
            replay_error="native unpark replayed run or resource identity",
            binding_error="native unpark lost original history binding",
        )
        request_sha = validate_captured_request(
            events, sandbox=identity[0], mode=mode, history_binding=history_binding, repark=False,
        )
        runner = validate_interrupted_transition(
            events, repark=False, observer_unwound=mode == "UnparkObserverUnwind",
            producer_unwound=mode == "UnparkProducerUnwind", request_sha=request_sha,
        )
        saving.validate_saving_progress(events[6:],terminal,baseline,policy,identities,runners,2,runner)
    return {**result,"format":"native-unpark-report-v1","native_unpark_api_wait_cancellation_complete":True,
            "fault_boundary":"genuine accepted resume while actual public unpark awaits HTTP response",
            "producer_unwind_boundary":"response relay task after actual response delivery",
            "internal_vmm_execution_inflight_proven":False,"inflight_guest_rpc_cancellation_proven":False,
            "physical_pause_cancellation_proven":False,"full_supervisor_shutdown_proven":False}


if __name__ == "__main__":
    report.run_cli(validate, __doc__, sort_keys=True)
