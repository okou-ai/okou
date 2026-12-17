use super::*;
use guest_contracts::reuse_preparation::FilesystemCapacity;

#[tokio::test]
async fn home_recovery_only_delegates_completion_on_pressure_and_positive_acknowledgement() {
    use serde_json::json;

    let outputs = complete::RequestCompletion {
        storage_outputs: None,
    };
    let mut payload = CompletePayload {
        run_id: "current",
        exit_code: 0,
        failure_reason: None,
        last_event_sequence: Some(11),
        sandbox_id: Some("assigned"),
        diagnostics: Some(json!({"usage":{"input":42}})),
        completion: Some(&outputs),
    };
    let healthy = FilesystemCapacity {
        available_bytes: 256 << 20,
        available_inodes: 2048,
    };
    for report in [Some(&payload), None] {
        for capacity in [Ok(healthy), Err(io::Error::other("no Home"))] {
            assert!(
                !defer_for_home_recovery(capacity, "token", report, || async {
                    panic!("ordinary completion must skip the handoff")
                })
                .await
            );
        }
    }
    let full = FilesystemCapacity {
        available_bytes: 0,
        ..healthy
    };
    let no_inodes = FilesystemCapacity {
        available_inodes: 0,
        ..healthy
    };
    for (capacity, accepted, exit_code, reason, completion) in [
        (full, true, 0, None, Some(&outputs)),
        (
            no_inodes,
            true,
            1,
            Some(FailureReason::ProviderRateLimited.into()),
            Some(&outputs),
        ),
        (full, true, 1, None, Some(&outputs)),
        (no_inodes, true, 1, None, None),
        (full, false, 0, None, Some(&outputs)),
    ] {
        payload.exit_code = exit_code;
        payload.failure_reason = reason;
        payload.completion = completion;
        let mut expected = json!({"guest":{
            "exitCode":exit_code, "failureReason":reason,
            "outputs":{"lastEventSequence":11, "diagnostics":payload.diagnostics}
        }});
        if let Some(writeback) = completion {
            expected["guest"]["outputs"]["completion"] = json!(writeback);
        }
        assert_handoff(capacity, Some(&payload), expected, accepted).await;
    }

    // Below reserve but still writable, so the Runner may see only an
    // unrelated failure such as an upload error.
    for capacity in [
        FilesystemCapacity {
            available_bytes: 32 << 20,
            ..healthy
        },
        FilesystemCapacity {
            available_inodes: 64,
            ..healthy
        },
    ] {
        assert_handoff(capacity, None, json!("runner"), true).await;
    }
}

async fn assert_handoff(
    capacity: FilesystemCapacity,
    report: Option<&CompletePayload<'_>>,
    result: serde_json::Value,
    accepted: bool,
) {
    use runner_rpc_proto::{Response, ResponseWriter, read_request};

    let (guest, mut host) = tokio::net::UnixStream::pair().unwrap();
    let runner = async {
        let request = read_request(&mut host).await.unwrap();
        assert_eq!(request.method, "run.deferCompletion");
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(request.params.get()).unwrap(),
            serde_json::json!({"token":"token","result":result})
        );
        ResponseWriter::new(host)
            .send(&Response::Result {
                data: serde_json::value::to_raw_value(&accepted).unwrap(),
            })
            .await
            .unwrap();
    };
    let (deferred, ()) = tokio::join!(
        defer_for_home_recovery(Ok(capacity), "token", report, || async { Ok(guest) }),
        runner
    );
    assert_eq!(deferred, accepted);
}

#[tokio::test(start_paused = true)]
async fn unanswered_cancellation_handoff_falls_back_after_half_a_second() {
    let full = FilesystemCapacity {
        available_bytes: 0,
        available_inodes: 0,
    };
    let payload = CompletePayload {
        run_id: "current",
        exit_code: 1,
        failure_reason: None,
        last_event_sequence: None,
        sandbox_id: None,
        diagnostics: None,
        completion: None,
    };
    let started = tokio::time::Instant::now();
    assert!(
        !defer_for_home_recovery(Ok(full), "token", Some(&payload), std::future::pending).await
    );
    assert_eq!(started.elapsed(), std::time::Duration::from_millis(500));
}

#[test]
fn payload_uses_the_generated_failure_reason_contract() {
    let payload = CompletePayload {
        run_id: "run-123",
        exit_code: 1,
        failure_reason: Some(FailureReason::InputTooLarge.into()),
        last_event_sequence: None,
        sandbox_id: None,
        diagnostics: None,
        completion: None,
    };

    let json = serde_json::to_value(&payload).unwrap();
    assert_eq!(json["failureReason"], "input_too_large");
}

#[tokio::test]
async fn completion_reads_the_snapshot_with_a_valid_runner_deadline() {
    use runner_rpc_proto::{Response, ResponseWriter, read_request};
    let (guest, mut host) = tokio::net::UnixStream::pair().unwrap();
    let snapshot = serde_json::json!({"usage":{"input":42,"output":7}});
    let runner = async {
        let request = read_request(&mut host).await.unwrap();
        assert_eq!(request.method, "run.diagnostics");
        assert!(request.remaining_ms.is_some_and(|ms| ms > 1_000));
        ResponseWriter::new(host)
            .send(&Response::Result {
                data: serde_json::value::to_raw_value(&snapshot).unwrap(),
            })
            .await
            .unwrap();
    };
    let (diagnostics, ()) = tokio::join!(read_diagnostics(|| async { Ok(guest) }), runner);
    assert_eq!(diagnostics, Some(snapshot));
}

#[tokio::test(start_paused = true)]
async fn completion_stops_waiting_for_a_stalled_diagnostics_rpc() {
    let start = tokio::time::Instant::now();
    let diagnostics = read_diagnostics(std::future::pending).await;
    assert!(diagnostics.is_none());
    assert_eq!(start.elapsed(), std::time::Duration::from_millis(500));
}
