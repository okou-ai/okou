use super::*;
use httpmock::prelude::*;
use serde_json::json;
use std::time::Duration;

#[tokio::test]
async fn finalization_missing_mount_fails_before_final_completion() {
    let _sandbox_ops_guard = crate::SandboxOpsTestGuard::lock().await;
    let server = MockServer::start();
    let dir = tempfile::tempdir().unwrap();

    let prepare = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/storages/prepare");
        then.status(200).json_body(json!({"unreachable": true}));
    });
    let commit = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/storages/commit");
        then.status(200).json_body(json!({"unreachable": true}));
    });
    let http = HttpClient::with_api_config(
        server.base_url(),
        "test-token",
        "test-run-001",
        Duration::ZERO,
    )
    .unwrap();
    let missing_mount = dir.path().join("missing");
    let entries = vec![env::ArtifactEnv {
        name: "workspace".to_string(),
        mount_path: missing_mount.to_string_lossy().into_owned(),
        storage_id: "storage-id".to_string(),
        version_id: "parent-version".to_string(),
        missing_root_policy: None,
    }];

    let inputs = FinalizationInputs {
        run_id: "finalization-missing-mount",
        artifact_entries: &entries,
    };

    let err = prepare_finalization_impl(&http, FinalizationMode::Success, &inputs)
        .await
        .err()
        .expect("missing artifact mount should fail finalization preparation");

    assert!(
        err.to_string().contains("Failed to walk artifact files"),
        "got: {err}"
    );
    prepare.assert_calls(0);
    commit.assert_calls(0);
}

#[tokio::test]
async fn ordinary_recovery_finalization_still_snapshots_changed_artifacts() {
    let _sandbox_ops_guard = crate::SandboxOpsTestGuard::lock().await;
    let server = MockServer::start();
    let prepare = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/storages/prepare");
        then.status(500);
    });
    let commit = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/storages/commit");
        then.status(200).json_body(json!({"success": true}));
    });
    let http = HttpClient::with_api_config(
        server.base_url(),
        "test-token",
        "ordinary-recovery-run",
        Duration::ZERO,
    )
    .unwrap();
    let dir = tempfile::tempdir().unwrap();
    let workspace_root = dir.path().join("workspace");
    std::fs::create_dir_all(&workspace_root).unwrap();
    std::fs::write(workspace_root.join("result.txt"), "recover me").unwrap();
    let entries = vec![env::ArtifactEnv {
        name: "workspace".to_string(),
        mount_path: workspace_root.to_string_lossy().into_owned(),
        storage_id: "1d09f0c9-a5c6-4f21-9664-d80a3ca3ae63".to_string(),
        version_id: "a".repeat(64),
        missing_root_policy: None,
    }];
    let inputs = FinalizationInputs {
        run_id: "ordinary-recovery-run",
        artifact_entries: &entries,
    };

    prepare_recovery_finalization_with_inputs(&http, &inputs)
        .await
        .err()
        .expect("fixture intentionally rejects the ordinary upload");

    assert!(prepare.calls() > 0);
    commit.assert_calls(0);
}
