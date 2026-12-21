use cli_test_support::json_fixture::parse_json_lines;

use serde_json::json;

use super::*;

const RUN_ID: &str = "00000000-0000-4000-8000-000000000001";

#[test]
fn queue_pressure_closes_only_the_overflowing_block() {
    let (sender, _rx) = test_channel(1, RUN_ID);
    assert!(sender.try_send("block-a", "first".to_string()));
    assert!(!sender.try_send("block-a", "overflow".to_string()));
    assert!(!sender.try_send("block-a", "later".to_string()));
    assert!(!sender.state.block_failed("block-b"));
}

#[tokio::test]
async fn merged_requests_receive_contiguous_published_indices() {
    let first_delta = format!("{}{}", "a".repeat(2000), "b".repeat(2000));
    let second_delta = "c".repeat(200);
    let (sender, rx) = test_channel(4, RUN_ID);
    let state = Arc::clone(&sender.state);
    assert!(sender.try_send("block-a", "a".repeat(2000)));
    assert!(sender.try_send("block-a", "b".repeat(2000)));
    assert!(sender.try_send("block-a", "c".repeat(200)));
    drop(sender);

    let mut chunks = Vec::new();
    run_worker(
        RUN_ID.to_string(),
        rx,
        state,
        FirstSessionOutputTiming::default(),
        |chunk| {
            chunks.push(chunk);
            std::future::ready(Ok(()))
        },
    )
    .await;

    assert_eq!(chunks.len(), 2);
    assert_eq!(chunks[0].chunk_index, 0);
    assert_eq!(chunks[0].delta, first_delta);
    assert_eq!(chunks[1].chunk_index, 1);
    assert_eq!(chunks[1].delta, second_delta);
}

#[tokio::test]
async fn failed_request_is_never_retried_and_closes_the_block() {
    let (sender, rx) = test_channel(4, RUN_ID);
    let state = Arc::clone(&sender.state);
    assert!(sender.try_send("block-a", "a".repeat(4000)));
    assert!(sender.try_send("block-a", "b".repeat(300)));
    drop(sender);
    let mut calls = 0;
    run_worker(
        RUN_ID.into(),
        rx,
        state.clone(),
        FirstSessionOutputTiming::default(),
        |_| {
            calls += 1;
            std::future::ready(Err(AgentError::Execution("no receipt".into())))
        },
    )
    .await;
    assert_eq!(calls, 1);
    assert!(state.block_failed("block-a"));
}

#[tokio::test]
async fn only_the_first_published_chunk_records_first_output_timing() {
    let telemetry_dir = tempfile::tempdir().expect("telemetry dir");
    let telemetry_path = telemetry_dir.path().join("sandbox-ops.jsonl");
    let _sandbox_ops_guard = crate::SandboxOpsTestGuard::with_override(&telemetry_path).await;
    let startup = Arc::new(OnceLock::new());
    startup
        .set(Instant::now())
        .expect("startup boundary is unset");
    let api_start_time = (timing::current_epoch_ms() - 1_000).to_string();
    let (sender, rx) = test_channel(4, RUN_ID);
    let state = Arc::clone(&sender.state);
    assert!(sender.try_send("block-a", "first".to_string()));
    assert!(sender.try_send("block-b", "second".to_string()));
    drop(sender);

    let mut chunks = Vec::new();
    run_worker(
        RUN_ID.to_string(),
        rx,
        state,
        FirstSessionOutputTiming {
            pi_startup_succeeded_at: Some(startup),
            api_start_time,
        },
        |chunk| {
            chunks.push(chunk);
            std::future::ready(Ok(()))
        },
    )
    .await;

    assert_eq!(chunks.len(), 2);
    let ops: Vec<serde_json::Value> =
        parse_json_lines(&std::fs::read_to_string(&telemetry_path).expect("sandbox ops"))
            .expect("sandbox op JSON");
    let named = |name: &str| {
        ops.iter()
            .filter(|op| op["action_type"] == name)
            .collect::<Vec<_>>()
    };
    let first_output = named("pi_first_session_output");
    assert_eq!(first_output.len(), 1);
    assert_eq!(first_output[0]["success"], true);
    let from_api = named("api_to_first_session_output");
    assert_eq!(from_api.len(), 1);
    assert!(from_api[0]["duration_ms"].as_u64().expect("duration") >= 1_000);
}

#[tokio::test]
async fn rpc_sends_only_chunk_data_and_requires_a_publish_receipt() {
    use runner_rpc_proto::{ResponseWriter, read_request};
    use tokio::net::UnixStream;

    let chunk = SessionOutputDelta {
        run_event_id: "block-a".into(),
        chunk_index: 2,
        delta: "hello".into(),
    };
    for accepted in [true, false] {
        let (guest, mut host) = UnixStream::pair().unwrap();
        let server = async move {
            let request = read_request(&mut host).await.unwrap();
            assert_eq!(request.method, "session.output");
            assert_eq!(
                serde_json::from_str::<serde_json::Value>(request.params.get()).unwrap(),
                json!({"runEventId":"block-a","chunkIndex":2,"delta":"hello"})
            );
            if accepted {
                ResponseWriter::new(host)
                    .send(&Response::Result {
                        data: serde_json::value::RawValue::NULL.to_owned(),
                    })
                    .await
                    .unwrap();
            }
        };
        let (result, ()) = tokio::join!(publish_rpc(&chunk, || async { Ok(guest) }), server);
        assert_eq!(result.is_ok(), accepted);
    }
}
