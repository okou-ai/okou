use super::{
    ExecResult, SandboxError, SandboxFinalExecParkHandoff, SandboxFinalExecParkHandoffPoint,
    SandboxFinalExecParkTransitionOutcome, SandboxIdleTransition,
};

#[test]
fn parked_only_final_exec_rejects_fenced_running_outcomes() {
    let outcomes = [
        SandboxFinalExecParkTransitionOutcome::Terminal {
            exec_result: ExecResult::new(0, Vec::new(), Vec::new()),
        },
        SandboxFinalExecParkTransitionOutcome::Handoff {
            exec_result: ExecResult::new(0, Vec::new(), Vec::new()),
            point: SandboxFinalExecParkHandoffPoint::BeforeBalloon,
        },
    ];
    for outcome in outcomes {
        assert!(matches!(
            outcome.into_parked("expected a parked sandbox"),
            Err(SandboxError::IdleTransition {
                transition: SandboxIdleTransition::Park,
                message,
            }) if message == "expected a parked sandbox"
        ));
    }
}

#[test]
fn final_exec_park_handoff_accepts_only_one_request() {
    let handoff = SandboxFinalExecParkHandoff::new();

    assert!(handoff.request());
    assert!(!handoff.request());
    assert!(handoff.accept_if_requested());
    assert!(!handoff.cancel());
}

#[test]
fn final_exec_park_handoff_cancellation_closes_unaccepted_request() {
    let handoff = SandboxFinalExecParkHandoff::new();

    assert!(handoff.request());
    assert!(handoff.cancel());
    assert!(!handoff.accept_if_requested());
    assert!(!handoff.request());
}

#[test]
fn final_exec_park_handoff_cancellation_closes_before_request() {
    let handoff = SandboxFinalExecParkHandoff::new();

    assert!(handoff.cancel());
    assert!(!handoff.request());
    assert!(!handoff.accept_if_requested());
}
