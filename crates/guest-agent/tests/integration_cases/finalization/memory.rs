use super::support::*;
use crate::support::*;
use cli_test_support::tar_fixture::{TarEntry, create_tar_gz_entries};
use httpmock::prelude::*;
use serde_json::json;
use sha2::{Digest, Sha256};
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};

const STORAGE: &str = "00000000-0000-4000-8000-000000000001";

fn file(path: &str, content: &str) -> serde_json::Value {
    json!({"path": path, "hash": hex::encode(Sha256::digest(content.as_bytes())), "size": content.len()})
}

fn version(files: &[serde_json::Value]) -> std::io::Result<String> {
    let mut lines: Vec<_> = files
        .iter()
        .map(|file| {
            let path = file
                .get("path")
                .and_then(serde_json::Value::as_str)
                .ok_or_else(|| std::io::Error::other("test file path is missing"))?;
            let hash = file
                .get("hash")
                .and_then(serde_json::Value::as_str)
                .ok_or_else(|| std::io::Error::other("test file hash is missing"))?;
            Ok(format!("{path}:{hash}"))
        })
        .collect::<std::io::Result<_>>()?;
    lines.sort();
    Ok(hex::encode(Sha256::digest(format!(
        "storage:{STORAGE}\n{}",
        lines.join("\n")
    ))))
}

#[tokio::test]
async fn codex_edit_publishes_from_the_shared_memory_directory() {
    let api = SharedApiMock::new().await;
    let server = api.server();
    let mut runtime = finalization_runtime().unwrap();
    runtime.config.framework = guest_agent::env::Framework::Codex;
    let home = tempfile::tempdir().unwrap();
    let mount = home.path().join(".agents/memory");
    let alias = home.path().join(".codex/memories");
    std::fs::create_dir_all(&mount).unwrap();
    std::fs::create_dir_all(alias.parent().unwrap()).unwrap();
    std::os::unix::fs::symlink(&mount, &alias).unwrap();
    let mount_path = mount.to_str().unwrap();
    let content = "updated notes";
    std::fs::write(mount.join("notes.md"), "previous notes").unwrap();
    std::fs::write(alias.join("notes.md"), content).unwrap();
    let files = [file("notes.md", content)];
    let candidate = version(&files).unwrap();
    let parent = version(&[file("notes.md", "previous notes")]).unwrap();
    runtime
        .config
        .artifacts
        .push(guest_agent::env::ArtifactEnv {
            name: "memory".to_owned(),
            mount_path: mount_path.to_owned(),
            storage_id: STORAGE.to_owned(),
            version_id: parent.clone(),
            missing_root_policy: None,
        });

    let prepare = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/storages/prepare")
            .json_body(json!({"runId": TEST_RUN_ID, "storageId": STORAGE, "files": files}));
        then.json_body(json!({
            "versionId": candidate,
            "existing": false,
            "uploads": {
                "archive": {"key": "archive", "presignedUrl": api.url("/memory-archive")},
                "manifest": {"key": "manifest", "presignedUrl": api.url("/memory-manifest")}
            }
        }));
    });
    let archive = server.mock(|when, then| {
        when.method(PUT).path("/memory-archive");
        then.status(200);
    });
    let manifest = server.mock(|when, then| {
        when.method(PUT)
            .path("/memory-manifest")
            .json_body_includes(json!({"files": files}).to_string());
        then.status(200);
    });
    let commit = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/storages/commit")
            .json_body(json!({
                "runId": TEST_RUN_ID,
                "storageId": STORAGE,
                "versionId": candidate,
                "parentVersionId": parent,
                "files": files,
                "message": format!("Artifact snapshot from run {TEST_RUN_ID}")
            }));
        then.json_body(json!({
            "success": true,
            "versionId": candidate,
            "storageName": "memory",
            "size": content.len(),
            "fileCount": files.len()
        }));
    });
    let complete = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/complete")
            .json_body_includes(
                json!({
                    "exitCode": 0,
                    "completion": {"storageOutputs": [{
                        "name": "memory", "version": candidate
                    }]}
                })
                .to_string(),
            );
        then.json_body(json!({"success": true, "status": "completed"}));
    });

    let metadata = guest_agent::session_metadata::CapturedSessionMetadata::for_test(
        "first-memory-publication",
    );
    let finalization =
        guest_agent::finalization::prepare_finalization_for_runtime(&runtime, &metadata)
            .await
            .unwrap();
    assert!(finalization.memory_published());
    report_prepared_finalization(&runtime, 0, finalization)
        .await
        .unwrap();
    prepare.assert_calls_async(1).await;
    archive.assert_calls_async(1).await;
    manifest.assert_calls_async(1).await;
    commit.assert_calls_async(1).await;
    complete.assert_calls_async(1).await;
}

#[tokio::test]
async fn clearing_memory_reports_the_committed_empty_version_without_a_warmup_hint() {
    let api = SharedApiMock::new().await;
    let server = api.server();
    let mut runtime = finalization_runtime().unwrap();
    runtime.config.framework = guest_agent::env::Framework::Pi;
    let mount = tempfile::tempdir().unwrap();
    let mount_path = mount.path().to_str().unwrap().to_owned();
    let parent = version(&[file("last.md", "previous contents")]).unwrap();
    let empty = version(&[]).unwrap();
    runtime
        .config
        .artifacts
        .push(guest_agent::env::ArtifactEnv {
            name: "memory".to_owned(),
            mount_path: mount_path.clone(),
            storage_id: STORAGE.to_owned(),
            version_id: parent.clone(),
            missing_root_policy: None,
        });
    server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/storages/prepare");
        then.json_body(json!({"versionId": empty, "existing": true}));
    });
    let commit = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/storages/commit")
            .json_body_includes(
                json!({"parentVersionId": parent, "versionId": empty, "files": []}).to_string(),
            );
        then.json_body(json!({
            "success": true,
            "versionId": empty,
            "storageName": "memory",
            "size": 0,
            "fileCount": 0
        }));
    });
    let complete = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/complete")
            .json_body_includes(
                json!({
                    "exitCode": 0,
                    "completion": {"storageOutputs": [{
                        "name": "memory", "version": empty
                    }]}
                })
                .to_string(),
            );
        then.json_body(json!({"success": true, "status": "completed"}));
    });

    let metadata =
        guest_agent::session_metadata::CapturedSessionMetadata::for_test("clear-memory-session");
    let finalization =
        guest_agent::finalization::prepare_finalization_for_runtime(&runtime, &metadata)
            .await
            .unwrap();
    assert!(!finalization.memory_published());
    report_prepared_finalization(&runtime, 0, finalization)
        .await
        .unwrap();
    commit.assert_calls_async(1).await;
    complete.assert_calls_async(1).await;
}

#[tokio::test]
async fn memory_conflict_finalization_requires_merge_inputs_and_reports_the_committed_version() {
    for missing_after in [None, Some(0), Some(1)] {
        let api = SharedApiMock::new().await;
        let server = api.server();
        let mut runtime = finalization_runtime().unwrap();
        runtime.config.framework = guest_agent::env::Framework::Pi;
        let mount = tempfile::tempdir().unwrap();
        std::fs::write(mount.path().join("ours.md"), "our change").unwrap();
        let own_file = file("ours.md", "our change");
        let head_file = file("theirs.md", "their change");
        let base = version(&[]).unwrap();
        let ours = version(std::slice::from_ref(&own_file)).unwrap();
        let head = version(std::slice::from_ref(&head_file)).unwrap();
        let merged = version(&[own_file.clone(), head_file.clone()]).unwrap();
        runtime
            .config
            .artifacts
            .push(guest_agent::env::ArtifactEnv {
                name: "memory".to_string(),
                mount_path: mount.path().to_str().unwrap().to_string(),
                storage_id: STORAGE.to_string(),
                version_id: base.clone(),
                missing_root_policy: None,
            });
        server.mock(|when, then| {
            when.method(GET).path("/merge-head-manifest");
            then.json_body(json!({"files": [head_file]}));
        });
        server.mock(|when, then| {
            when.method(GET).path("/merge-head-archive");
            then.body(
                create_tar_gz_entries(&[TarEntry::File("theirs.md", b"their change")]).unwrap(),
            );
        });
        let origin = server.base_url();
        let prepare_base = base.clone();
        let prepare_head = head.clone();
        let prepare_ours = ours.clone();
        let prepare_merged = merged.clone();
        let requested_contexts = Arc::new(AtomicUsize::new(0));
        let context_requests = Arc::clone(&requested_contexts);
        server.mock(|when, then| {
            when.method(POST).path("/api/webhooks/run/storages/prepare");
            then.respond_with(move |request| {
                let body: serde_json::Value = serde_json::from_slice(request.body_ref()).unwrap();
                let files = body["files"].as_array().unwrap();
                let response = if body["includeMemoryMerge"] == true {
                    let index = context_requests.fetch_add(1, Ordering::SeqCst);
                    if missing_after.is_some_and(|allowed| index >= allowed) {
                        json!({"versionId": prepare_ours, "existing": true})
                    } else {
                        json!({
                            "versionId": prepare_ours,
                            "existing": true,
                            "memoryMerge": {
                                "base": {"versionId": prepare_base, "empty": true},
                                "head": {
                                    "versionId": prepare_head,
                                    "empty": false,
                                    "manifestUrl": format!("{origin}/merge-head-manifest"),
                                    "archiveUrl": format!("{origin}/merge-head-archive")
                                }
                            }
                        })
                    }
                } else {
                    json!({
                        "versionId": if files.len() == 1 { &prepare_ours } else { &prepare_merged },
                        "existing": true
                    })
                };
                HttpMockResponse::builder()
                    .status(200)
                    .body(response.to_string())
                    .build()
            });
        });
        let conflict = server.mock(|when, then| {
            when.method(POST)
                .path("/api/webhooks/run/storages/commit")
                .json_body_includes(
                    json!({"parentVersionId": base, "versionId": ours}).to_string(),
                );
            then.status(409)
                .json_body(json!({"error": {"code": "CONFLICT", "message": "HEAD moved"}}));
        });
        let commit = server.mock(|when, then| {
            when.method(POST)
                .path("/api/webhooks/run/storages/commit")
                .json_body_includes(
                    json!({
                        "parentVersionId": head,
                        "versionId": merged,
                        "files": [own_file, head_file]
                    })
                    .to_string(),
                );
            if missing_after == Some(1) {
                then.status(409).json_body(json!({
                    "error": {"code": "CONFLICT", "message": "HEAD moved again"}
                }));
            } else {
                then.status(200).json_body(json!({
                    "success": true,
                    "versionId": merged,
                    "storageName": "memory",
                    "size": 22,
                    "fileCount": 2
                }));
            }
        });
        let complete = server.mock(|when, then| {
            when.method(POST)
                .path("/api/webhooks/run/complete")
                .json_body_includes(
                    json!({
                        "exitCode": 0,
                        "completion": {"storageOutputs": [{
                            "name": "memory",
                            "version": merged
                        }]}
                    })
                    .to_string(),
                );
            then.status(200)
                .json_body(json!({"success": true, "status": "completed"}));
        });
        let metadata = guest_agent::session_metadata::CapturedSessionMetadata::for_test(
            "memory-merge-session",
        );
        let result =
            guest_agent::finalization::prepare_finalization_for_runtime(&runtime, &metadata).await;
        if let Some(allowed) = missing_after {
            let error = result.err().expect(
                "missing merge inputs must prevent preparing completion for unpublished Memory",
            );
            assert!(matches!(
                error,
                guest_agent::error::AgentError::Finalization(message)
                    if message.contains("merge inputs are missing")
            ));
            assert_eq!(requested_contexts.load(Ordering::SeqCst), allowed + 1);
            complete.assert_calls_async(0).await;
        } else {
            let finalization = result.unwrap();
            assert!(finalization.memory_published());
            report_prepared_finalization(&runtime, 0, finalization)
                .await
                .unwrap();
            complete.assert_calls_async(1).await;
        }
        conflict.assert_calls_async(1).await;
        commit
            .assert_calls_async(usize::from(missing_after != Some(0)))
            .await;
    }
}
