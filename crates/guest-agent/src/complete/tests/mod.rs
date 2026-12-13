use super::*;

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
