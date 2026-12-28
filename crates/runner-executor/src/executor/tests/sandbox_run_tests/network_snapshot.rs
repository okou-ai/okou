use std::os::unix::fs::PermissionsExt;

use runner_types::types::ExecutionContext;
use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::UnixListener;

use super::*;
use crate::executor::{ExecuteOutcome, ExecutorConfig};
use crate::telemetry::JobTelemetry;

/// Serve the private control boundary during an actual executor run. Ineligible
/// failures must never ask the addon for a decision.
pub(super) async fn run_with_network_snapshot(
    factory: &MockSandboxFactory,
    context: &ExecutionContext,
    config: &ExecutorConfig,
    snapshot: Option<Value>,
) -> ExecuteOutcome {
    let mut telemetry = test_telemetry(config, context);
    run_with_network_snapshot_and_telemetry(factory, context, config, snapshot, &mut telemetry)
        .await
}

pub(super) async fn run_with_network_snapshot_and_telemetry(
    factory: &MockSandboxFactory,
    context: &ExecutionContext,
    config: &ExecutorConfig,
    snapshot: Option<Value>,
    telemetry: &mut JobTelemetry,
) -> ExecuteOutcome {
    let directory = tempfile::Builder::new()
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir()
        .unwrap();
    let listener = UnixListener::bind(directory.path().join("control.sock")).unwrap();
    config
        .registry
        .set_control_target_for_test(directory.path().into(), "generation-1".into());
    let mut requested = false;
    let serve = async {
        loop {
            let (mut stream, _) = listener.accept().await.unwrap();
            let mut bytes = vec![0; stream.read_u32().await.unwrap() as usize];
            stream.read_exact(&mut bytes).await.unwrap();
            let query: Value = serde_json::from_slice(&bytes).unwrap();
            if query["method"] == "registry.apply" {
                // Optional background registry observations have no receipt in this fixture.
                continue;
            }
            assert_eq!(query["method"], "network.snapshot");
            assert_eq!(query["generation"], "generation-1");
            assert_eq!(query["params"], json!({"runId": context.run_id}));
            assert!(!requested);
            requested = true;
            let mut data = snapshot.clone().expect("unexpected auth lookup");
            data["runId"] = json!(context.run_id);
            let reply = serde_json::to_vec(&json!({
                "type": "result", "requestId": query["requestId"],
                "generation": query["generation"], "data": data,
            }))
            .unwrap();
            stream.write_u32(reply.len() as u32).await.unwrap();
            stream.write_all(&reply).await.unwrap();
            stream.shutdown().await.unwrap();
        }
    };
    let params = default_params();
    let outcome = tokio::select! {
        result = execute_new_sandbox(
            factory,
            context,
            NewSandboxDispatch {
                id: SandboxId::new_v4(),
                reuse_result: SandboxReuseResult::PoolMiss,
            },
            config,
            &params,
            telemetry,
            tokio_util::sync::CancellationToken::new(),
        ) => result.unwrap(),
        () = serve => panic!("network snapshot server stopped before the executor finished"),
    };
    assert_eq!(requested, snapshot.is_some());
    assert!(!config.log_paths.network_log(context.run_id).exists());
    outcome
}
