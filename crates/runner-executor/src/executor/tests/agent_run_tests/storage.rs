use std::collections::HashMap;
use std::sync::Arc;

use api_contracts::generated::types::runners::storage::ArtifactEntryMissingRootPolicy;
use guest_contracts::{storage_files, storage_manifest::Manifest};
use sandbox::{ExecResult, SandboxError, SandboxOperation, SandboxOperationReason};
use sandbox_mock::MockLifecycleGate;

use super::support::{
    assert_failed_action_error_once, assert_no_action, assert_successful_action_once,
};
use crate::executor::agent_run::{RunControls, RunStart, run_in_sandbox};
use crate::executor::telemetry::RunnerSpawnTiming;
use crate::executor::tests::support::{
    RUN_IN_SANDBOX_TEST_TIMEOUT, api_artifact, api_storage, create_overridden_sandbox,
    minimal_context, sandbox_exec_error, test_executor_config, test_telemetry,
};
use crate::storage_fingerprints::{StorageFingerprint, StorageFingerprints};
use crate::test_fixtures::raw_http::{RawHttpAction, RawHttpTestServer, http_response};
use runner_types::storage_manifest::{StorageEntry, StorageManifest};
use runner_types::types::{HomeReuseResult, SandboxReuseResult, SandboxStartupPath};

async fn storage_archive_fixture(
    name: &str,
    mount_path: &str,
) -> (StorageEntry, RawHttpTestServer) {
    let archive = extracted_archive();
    let server = RawHttpTestServer::spawn(vec![RawHttpAction::Respond(http_response(
        "200 OK", &archive,
    ))])
    .await;
    let archive_url = format!("{}/archive.tar.gz", server.url());
    let mut storage = api_storage(name, mount_path, "v1", &archive_url);
    storage.archive_size = Some(archive.len() as u64);
    (storage, server)
}

fn extracted_archive() -> Vec<u8> {
    let encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::none());
    let mut builder = tar::Builder::new(encoder);
    let mut header = tar::Header::new_ustar();
    header.set_size(7);
    header.set_mode(0o755);
    header.set_mtime(1234);
    header.set_cksum();
    builder
        .append_data(&mut header, "file", &b"content"[..])
        .unwrap();
    builder.into_inner().unwrap().finish().unwrap()
}

#[tokio::test]
async fn run_in_sandbox_inlines_warm_archives_with_artifact_for_fresh_home() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let name = "warm-storage";
    // The Guest entry point tests gzip validation. Here the mock captures the
    // archive bytes selected for transport and their original source binding.
    let mut archive = extracted_archive();
    archive.resize(1024 * 1024, 0);
    let mount = "/home/user/storage";
    let storage_id = "artifact-storage-id";
    let archive_url = "https://r2.example/archive";
    for (startup_path, home_reuse_result, artifact_mount, version, inline) in [
        (
            SandboxStartupPath::Blank,
            HomeReuseResult::NotConfigured,
            "/home/user/artifact",
            "blank",
            true,
        ),
        (
            SandboxStartupPath::Cold,
            HomeReuseResult::CacheMiss,
            "/home/user/artifact",
            "cold",
            true,
        ),
        (
            SandboxStartupPath::Blank,
            HomeReuseResult::NotConfigured,
            "/mnt/custom",
            "blank-custom",
            false,
        ),
        (
            SandboxStartupPath::Cold,
            HomeReuseResult::CacheMiss,
            "/mnt/custom",
            "cold-custom",
            false,
        ),
        (
            SandboxStartupPath::Home,
            HomeReuseResult::Reused,
            "/home/user/artifact",
            "home",
            false,
        ),
        (
            SandboxStartupPath::Sandbox,
            HomeReuseResult::SandboxReused,
            "/home/user/artifact",
            "sandbox",
            false,
        ),
    ] {
        let archive_dir = config.home.storage_cache_dir(name, version);
        std::fs::create_dir_all(&archive_dir).unwrap();
        std::fs::write(archive_dir.join("archive.tar.gz"), &archive).unwrap();
        drop(runner_host::lock::open_lock_file(&config.home.storage_lock(name, version)).unwrap());
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
        let mut ctx = minimal_context();
        ctx.storage_manifest = Some(StorageManifest {
            storages: vec![api_storage(name, mount, version, archive_url)],
            artifacts: vec![api_artifact(
                name,
                artifact_mount,
                storage_id,
                version,
                archive_url,
            )],
        });
        let mut telemetry = test_telemetry(&config, &ctx);
        let mut controls = RunControls::new(tokio_util::sync::CancellationToken::new(), None);
        if startup_path == SandboxStartupPath::Cold {
            controls.prepared_storage = crate::executor::sandbox_run::prepare_storage(
                &ctx,
                None,
                &config,
                &controls.cancel,
                &mut telemetry,
            )
            .await
            .unwrap();
            assert!(controls.prepared_storage.is_some());
        }
        run_in_sandbox(
            sandbox.as_ref(),
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: startup_path,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::PoolMiss,
                home_reuse_result,
                prev_storage: None,
            },
            &mut telemetry,
            controls,
        )
        .await
        .unwrap();

        let calls = overrides.storage_manifest_calls();
        assert_eq!(calls.len(), 1);
        let input = &calls[0].manifest_json;
        let (json, sources) = if inline {
            let (json, payload) = storage_files::split_input(input).unwrap();
            (
                json,
                storage_files::inline_archives::decode(payload).unwrap(),
            )
        } else {
            (input.as_slice(), HashMap::new())
        };
        let manifest: Manifest = serde_json::from_slice(json).unwrap();
        assert_eq!(manifest.storages[0].mount_path, mount);
        let path = manifest.storages[0]
            .archive_url
            .as_deref()
            .unwrap()
            .strip_prefix("file://")
            .unwrap();
        let [artifact] = manifest.artifacts.as_slice() else {
            panic!("expected one writable Artifact");
        };
        assert_eq!(artifact.mount_path, artifact_mount);
        assert_eq!(artifact.vas_storage_id.as_deref(), Some(storage_id));
        assert_eq!(artifact.vas_version_id.as_deref(), Some(version));
        assert_eq!(artifact.archive_url, manifest.storages[0].archive_url);
        if inline {
            assert_eq!(sources.get(path), Some(&archive.as_slice()));
            assert!(overrides.write_files_calls().is_empty());
        } else {
            let writes = overrides.write_files_calls();
            assert_eq!(writes.len(), 1);
            assert_eq!(writes[0].files[0].path, path);
            assert_eq!(writes[0].files[0].content, archive);
        }
        assert_eq!(overrides.start_agent_process_calls().len(), 1);
    }
    config.background_fill.shutdown().await;
    config.decoded_cache.shutdown().await;
}

#[tokio::test]
async fn reused_home_and_sandbox_inline_isolated_warm_archives_including_sub_mib() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let version = "next";
    let url = "https://r2.example/archive";
    let cases = [
        (
            SandboxStartupPath::Home,
            HomeReuseResult::Reused,
            "isolated-home",
            "/home/user/artifact",
            1024 * 1024,
            true,
        ),
        (
            SandboxStartupPath::Sandbox,
            HomeReuseResult::SandboxReused,
            "isolated-sandbox",
            "/home/user/artifact",
            1024 * 1024,
            true,
        ),
        (
            SandboxStartupPath::Home,
            HomeReuseResult::Reused,
            "small-home",
            "/home/user/artifact",
            4096,
            true,
        ),
        (
            SandboxStartupPath::Sandbox,
            HomeReuseResult::SandboxReused,
            "small-sandbox",
            "/home/user/artifact",
            1024 * 1024 - 1,
            true,
        ),
        (
            SandboxStartupPath::Home,
            HomeReuseResult::Reused,
            "custom-home",
            "/mnt/custom",
            1024 * 1024,
            false,
        ),
        (
            SandboxStartupPath::Sandbox,
            HomeReuseResult::SandboxReused,
            "custom-sandbox",
            "/mnt/custom",
            1024 * 1024,
            false,
        ),
    ];
    for (startup_path, home_reuse_result, name, mount, size, inline) in cases {
        let mut archive = extracted_archive();
        archive.resize(size, 0);
        let cache = config.home.storage_cache_dir(name, version);
        std::fs::create_dir_all(&cache).unwrap();
        std::fs::write(cache.join("archive.tar.gz"), &archive).unwrap();
        drop(runner_host::lock::open_lock_file(&config.home.storage_lock(name, version)).unwrap());

        let unchanged_artifacts = (0..12)
            .map(|i| {
                api_artifact(
                    &format!("kept-skill-{i}"),
                    &format!("/home/user/skills/kept-{i}"),
                    &format!("kept-id-{i}"),
                    "v1",
                    url,
                )
            })
            .collect::<Vec<_>>();
        let mut old_artifacts = unchanged_artifacts.clone();
        old_artifacts.push(api_artifact(name, mount, "artifact-id", "old", url));
        let old = StorageManifest {
            storages: vec![],
            artifacts: old_artifacts,
        };
        let previous = StorageFingerprints::from_manifest(&old);
        let mut next_artifacts = unchanged_artifacts;
        next_artifacts.push(api_artifact(name, mount, "artifact-id", version, url));
        let mut ctx = minimal_context();
        ctx.storage_manifest = Some(StorageManifest {
            storages: vec![],
            artifacts: next_artifacts,
        });
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
        let mut telemetry = test_telemetry(&config, &ctx);
        let mut controls = RunControls::new(tokio_util::sync::CancellationToken::new(), None);
        controls.prepared_storage = crate::executor::sandbox_run::prepare_storage(
            &ctx,
            Some(&previous),
            &config,
            &controls.cancel,
            &mut telemetry,
        )
        .await
        .unwrap();
        assert!(controls.prepared_storage.is_some());
        run_in_sandbox(
            sandbox.as_ref(),
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: startup_path,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::PoolMiss,
                home_reuse_result,
                prev_storage: Some(&previous),
            },
            &mut telemetry,
            controls,
        )
        .await
        .unwrap();

        let calls = overrides.storage_manifest_calls();
        let [submitted] = calls.as_slice() else {
            panic!("expected one Storage apply");
        };
        let (json, sources) = if inline {
            let (json, payload) = storage_files::split_input(&submitted.manifest_json).unwrap();
            (
                json,
                storage_files::inline_archives::decode(payload).unwrap(),
            )
        } else {
            (submitted.manifest_json.as_slice(), HashMap::new())
        };
        let manifest: Manifest = serde_json::from_slice(json).unwrap();
        assert_eq!(manifest.cleanup_paths, [mount]);
        assert_eq!(manifest.artifacts.len(), 13);
        let artifact = manifest
            .artifacts
            .iter()
            .find(|entry| entry.mount_path == mount)
            .expect("replacement artifact present");
        assert_eq!(artifact.vas_version_id.as_deref(), Some(version));
        let source = artifact
            .archive_url
            .as_deref()
            .unwrap()
            .strip_prefix("file://")
            .unwrap();
        if inline {
            assert_eq!(sources.len(), 1);
            assert_eq!(sources.get(source), Some(&archive.as_slice()));
            assert!(overrides.write_files_calls().is_empty());
        } else {
            let writes = overrides.write_files_calls();
            assert_eq!(writes.len(), 1);
            assert_eq!(writes[0].files.len(), 1);
            assert_eq!(writes[0].files[0].path, source);
            assert_eq!(writes[0].files[0].content, archive);
        }
        assert_eq!(overrides.start_agent_process_calls().len(), 1);
    }
    config.background_fill.shutdown().await;
    config.decoded_cache.shutdown().await;
}

#[tokio::test]
async fn prepared_blank_applies_a_small_fresh_artifact_inline_or_stages_it_for_a_custom_mount() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let archive = extracted_archive();
    for (mount, version, inline) in [
        ("/home/user/artifact", "inline", true),
        ("/mnt/custom", "staged", false),
    ] {
        let ordinary_dir = config.home.storage_cache_dir("ordinary", version);
        std::fs::create_dir_all(&ordinary_dir).unwrap();
        std::fs::write(ordinary_dir.join("archive.tar.gz"), &archive).unwrap();
        drop(
            runner_host::lock::open_lock_file(&config.home.storage_lock("ordinary", version))
                .unwrap(),
        );
        let server = RawHttpTestServer::spawn(vec![RawHttpAction::Respond(http_response(
            "200 OK", &archive,
        ))])
        .await;
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        // If population requests early eligibility, decline it so both
        // publication orderings exercise the completed handoff.
        overrides.push_storage_manifest_result(Ok(ExecResult::new(
            0,
            b"false\n".to_vec(),
            Vec::new(),
        )));
        let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
        let mut ctx = minimal_context();
        let mut artifact = api_artifact("fresh", mount, "fresh-id", version, &server.url());
        artifact.archive_size = Some(archive.len() as u64);
        ctx.storage_manifest = Some(StorageManifest {
            storages: vec![api_storage(
                "ordinary",
                "/home/user/ordinary",
                version,
                "https://r2.example/archive",
            )],
            artifacts: vec![artifact],
        });
        let mut telemetry = test_telemetry(&config, &ctx);
        let mut controls = RunControls::new(tokio_util::sync::CancellationToken::new(), None);
        controls.prepared_storage = crate::executor::sandbox_run::prepare_storage(
            &ctx,
            None,
            &config,
            &controls.cancel,
            &mut telemetry,
        )
        .await
        .unwrap();
        assert!(controls.prepared_storage.is_some());
        run_in_sandbox(
            sandbox.as_ref(),
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: SandboxStartupPath::Blank,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::PoolMiss,
                home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
                prev_storage: None,
            },
            &mut telemetry,
            controls,
        )
        .await
        .unwrap();
        server.assert_finished().await;

        let calls = overrides.storage_manifest_calls();
        let applied = &calls.last().unwrap().manifest_json;
        let (json, attached) = if inline {
            let (json, payload) = storage_files::split_input(applied).unwrap();
            (
                json,
                storage_files::inline_archives::decode(payload).unwrap(),
            )
        } else {
            (applied.as_slice(), HashMap::new())
        };
        let manifest: Manifest = serde_json::from_slice(json).unwrap();
        assert!(manifest.archive_readiness.is_none());
        let path = |url: &Option<String>| {
            url.as_deref()
                .unwrap()
                .strip_prefix("file://")
                .unwrap()
                .to_owned()
        };
        let ordinary_path = path(&manifest.storages[0].archive_url);
        let artifact_path = path(&manifest.artifacts[0].archive_url);
        let staged = overrides
            .write_files_calls()
            .into_iter()
            .flat_map(|batch| batch.files)
            .collect::<Vec<_>>();
        if inline {
            assert!(staged.is_empty());
            assert_eq!(attached.len(), 2);
            assert_eq!(
                attached.get(ordinary_path.as_str()),
                Some(&archive.as_slice())
            );
            assert_eq!(
                attached.get(artifact_path.as_str()),
                Some(&archive.as_slice())
            );
        } else {
            assert_eq!(staged.len(), 2);
            assert_eq!(staged[0].path, ordinary_path);
            assert_eq!(staged[0].content, archive);
            assert_eq!(staged[1].path, artifact_path);
            assert_eq!(staged[1].content, archive);
        }
        assert_eq!(overrides.start_agent_process_calls().len(), 1);
    }
    config.background_fill.shutdown().await;
    config.decoded_cache.shutdown().await;
    config.fresh_archive_delivery.shutdown().await;
}

#[tokio::test]
async fn run_in_sandbox_applies_decoded_artifact_before_agent_spawn() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let name = "artifact";
    let version = "v1";
    let archive_dir = config.home.storage_cache_dir(name, version);
    std::fs::create_dir_all(&archive_dir).unwrap();
    std::fs::write(archive_dir.join("archive.tar.gz"), extracted_archive()).unwrap();
    drop(runner_host::lock::open_lock_file(&config.home.storage_lock(name, version)).unwrap());
    config
        .decoded_cache
        .warm_from_archive(name, version)
        .await
        .unwrap();
    std::fs::remove_file(archive_dir.join("archive.tar.gz")).unwrap();

    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let start_process_gate = MockLifecycleGate::new();
    overrides.set_start_process_lifecycle_gate(start_process_gate.clone());
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let mut ctx = minimal_context();
    let mount = "/home/user/workspace";
    let mut artifact = api_artifact(
        name,
        mount,
        "artifact-storage-id",
        version,
        "http://127.0.0.1:9/archive-must-not-open.tar.gz",
    );
    artifact.missing_root_policy = Some(ArtifactEntryMissingRootPolicy::PreserveParentVersion);
    ctx.storage_manifest = Some(StorageManifest {
        storages: Vec::new(),
        artifacts: vec![artifact],
    });
    let fingerprints = StorageFingerprints::from_manifest(ctx.storage_manifest.as_ref().unwrap());
    assert!(
        fingerprints
            .artifacts
            .get(mount)
            .unwrap()
            .matches(name, version)
    );
    let mut telemetry = test_telemetry(&config, &ctx);

    {
        let run = run_in_sandbox(
            sandbox.as_ref(),
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::PoolMiss,
                home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
                prev_storage: None,
            },
            &mut telemetry,
            RunControls::new(tokio_util::sync::CancellationToken::new(), None),
        );
        tokio::pin!(run);
        tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, async {
            tokio::select! {
                result = &mut run => {
                    let _ = result;
                    panic!("run finished before the agent start-process barrier");
                },
                entered = start_process_gate.wait_entered(1, RUN_IN_SANDBOX_TEST_TIMEOUT) => {
                    entered.expect("run should reach the agent start-process barrier");
                }
            }
        })
        .await
        .expect("run should reach the agent start-process barrier");

        let calls = overrides.storage_manifest_calls();
        assert_eq!(calls.len(), 1);
        let (json, payload) = storage_files::split_input(&calls[0].manifest_json).unwrap();
        let manifest: Manifest = serde_json::from_slice(json).unwrap();
        assert!(manifest.storages.is_empty());
        assert_eq!(manifest.artifacts.len(), 1);
        let applied = &manifest.artifacts[0];
        assert_eq!(applied.mount_path, mount);
        assert_eq!(applied.vas_storage_name.as_deref(), Some(name));
        assert_eq!(
            applied.vas_storage_id.as_deref(),
            Some("artifact-storage-id")
        );
        assert_eq!(applied.vas_version_id.as_deref(), Some(version));
        assert_eq!(
            applied.missing_root_policy.as_deref(),
            Some("preserveParentVersion")
        );
        let files = storage_files::decode(payload).unwrap();
        assert_eq!(files.len(), 1);
        assert_eq!(files[0].mount_path, mount);
        assert_eq!(files[0].files[0].content, b"content");
        assert_eq!(files[0].files[0].mode, 0o755);
        assert_eq!(files[0].files[0].mtime, 1234);

        start_process_gate.release_one();
        tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, &mut run)
            .await
            .expect("decoded artifact run should complete after agent spawn")
            .unwrap();
    }

    assert_eq!(overrides.start_agent_process_calls().len(), 1);
    assert_successful_action_once(
        &telemetry.pending_ops_snapshot(),
        "storage_cache_artifact_decoded",
    );
    config.background_fill.shutdown().await;
    config.decoded_cache.shutdown().await;
}

#[tokio::test]
async fn run_in_sandbox_starts_deferred_cache_fill_after_agent_spawn() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let start_process_gate = MockLifecycleGate::new();
    overrides.set_start_process_lifecycle_gate(start_process_gate.clone());
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let mut ctx = minimal_context();
    let (storage, mut archive_server) =
        storage_archive_fixture("instructions", "/home/user/.codex").await;
    ctx.storage_manifest = Some(StorageManifest {
        storages: vec![storage],
        artifacts: vec![],
    });
    let mut telemetry = test_telemetry(&config, &ctx);

    {
        let run = run_in_sandbox(
            sandbox.as_ref(),
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::PoolMiss,
                home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
                prev_storage: None,
            },
            &mut telemetry,
            RunControls::new(tokio_util::sync::CancellationToken::new(), None)
                .with_spawn_timing(RunnerSpawnTiming::start(None)),
        );
        tokio::pin!(run);

        tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, async {
            tokio::select! {
                result = &mut run => {
                    let _ = result;
                    panic!("run finished before the start-process barrier");
                },
                entered = start_process_gate.wait_entered(1, RUN_IN_SANDBOX_TEST_TIMEOUT) => {
                    entered.expect("run should reach the start-process barrier");
                }
            }
        })
        .await
        .expect("run should reach the start-process barrier");

        assert!(matches!(
            archive_server.try_next_request(),
            Err(tokio::sync::mpsc::error::TryRecvError::Empty)
        ));
        assert_eq!(overrides.storage_manifest_calls().len(), 1);
        assert!(
            config
                .decoded_cache
                .get_ready("instructions", "v1")
                .await
                .unwrap()
                .is_none()
        );

        start_process_gate.release_one();
        tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, &mut run)
            .await
            .expect("deferred storage run should complete after process spawn")
            .unwrap();
    }

    let request = archive_server
        .next_request("deferred cache fill archive request after spawn")
        .await;
    assert!(request.starts_with("GET /archive.tar.gz "));
    assert!(!request.to_ascii_lowercase().contains("\r\nrange:"));
    archive_server.assert_finished().await;
    // Waiting for the ready entry observes completion, not an arbitrary delay.
    let files = tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, async {
        loop {
            if let Some(files) = config
                .decoded_cache
                .get_ready("instructions", "v1")
                .await
                .unwrap()
            {
                break files;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("post-spawn owner must publish extracted files");
    assert_eq!(files.files[0].content, b"content");
    assert_eq!(files.files[0].mode, 0o755);
    tokio::time::timeout(
        RUN_IN_SANDBOX_TEST_TIMEOUT,
        config.background_fill.wait_idle_for_test(),
    )
    .await
    .unwrap();
    config.background_fill.shutdown().await;
    config.decoded_cache.shutdown().await;
    let ops = telemetry.pending_ops_snapshot();
    assert_successful_action_once(&ops, "runner_storage_manifest_has_work");
    assert_successful_action_once(&ops, "runner_storage_manifest_cache_populate");
    assert_successful_action_once(&ops, "runner_storage_manifest_guest_storage_apply");
    assert_successful_action_once(&ops, "runner_storage_manifest_apply");
    assert_successful_action_once(&ops, "storage_cache_miss_passthrough");
    assert_successful_action_once(&ops, "storage_cache_background_fill_deferred_count_1");
    assert_successful_action_once(&ops, "storage_cache_background_fill_deferred_delay");
    assert_successful_action_once(&ops, "storage_cache_background_fill_scheduled_count_1");
    assert_successful_action_once(&ops, "runner_agent_start_process");
    assert_successful_action_once(&ops, "runner_executor_start_to_spawn");
    assert_no_action(&ops, "storage_cache_miss");
    assert_no_action(&ops, "storage_cache_download");

    let spawn_index = ops
        .iter()
        .position(|op| op.0 == "runner_executor_start_to_spawn")
        .unwrap();
    let deferred_start_index = ops
        .iter()
        .position(|op| op.0 == "storage_cache_background_fill_deferred_delay")
        .unwrap();
    let scheduled_index = ops
        .iter()
        .position(|op| op.0 == "storage_cache_background_fill_scheduled_count_1")
        .unwrap();
    assert!(spawn_index < deferred_start_index);
    assert!(deferred_start_index < scheduled_index);
}

#[tokio::test]
async fn run_in_sandbox_drops_deferred_cache_fill_when_agent_spawn_fails() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_start_process_error(SandboxError::Operation {
        operation: SandboxOperation::StartProcess,
        reason: SandboxOperationReason::Guest,
        message: "agent spawn failed".into(),
    });
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let mut ctx = minimal_context();
    let (storage, mut archive_server) =
        storage_archive_fixture("instructions", "/home/user/.codex").await;
    ctx.storage_manifest = Some(StorageManifest {
        storages: vec![storage],
        artifacts: vec![],
    });
    let mut telemetry = test_telemetry(&config, &ctx);

    let result = run_in_sandbox(
        sandbox.as_ref(),
        &ctx,
        &config,
        RunStart {
            sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
            restore_guest_state: false,
            reuse_result: SandboxReuseResult::PoolMiss,
            home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
            prev_storage: None,
        },
        &mut telemetry,
        RunControls::new(tokio_util::sync::CancellationToken::new(), None)
            .with_spawn_timing(RunnerSpawnTiming::start(None)),
    )
    .await;
    assert!(result.is_err());
    tokio::task::yield_now().await;

    assert!(matches!(
        archive_server.try_next_request(),
        Err(tokio::sync::mpsc::error::TryRecvError::Empty)
    ));
    let ops = telemetry.pending_ops_snapshot();
    assert_successful_action_once(&ops, "storage_cache_background_fill_deferred_count_1");
    assert!(
        ops.iter()
            .any(|op| op.0 == "runner_agent_start_process" && !op.1),
        "expected failed process spawn telemetry, got: {ops:?}"
    );
    assert_no_action(&ops, "storage_cache_background_fill_deferred_delay");
    assert_no_action(&ops, "storage_cache_background_fill_scheduled_count_1");
    assert_no_action(&ops, "runner_executor_start_to_spawn");

    archive_server.cancel_and_reap().await;
}

#[tokio::test]
async fn run_in_sandbox_drops_deferred_cache_fill_when_guest_storage_apply_fails() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let sandbox = sandbox_mock::MockSandbox::new("test");
    sandbox.push_exec_result(Err(sandbox_exec_error("vsock exec failed")));
    let mut ctx = minimal_context();
    let (storage, mut archive_server) =
        storage_archive_fixture("instructions", "/home/user/.codex").await;
    ctx.storage_manifest = Some(StorageManifest {
        storages: vec![storage],
        artifacts: vec![],
    });
    let mut telemetry = test_telemetry(&config, &ctx);

    let result = run_in_sandbox(
        &sandbox,
        &ctx,
        &config,
        RunStart {
            sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
            restore_guest_state: false,
            reuse_result: SandboxReuseResult::PoolMiss,
            home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
            prev_storage: None,
        },
        &mut telemetry,
        RunControls::new(tokio_util::sync::CancellationToken::new(), None),
    )
    .await;
    assert!(result.is_err());
    tokio::task::yield_now().await;

    assert!(matches!(
        archive_server.try_next_request(),
        Err(tokio::sync::mpsc::error::TryRecvError::Empty)
    ));
    let ops = telemetry.pending_ops_snapshot();
    assert_successful_action_once(&ops, "storage_cache_background_fill_deferred_count_1");
    assert_no_action(&ops, "storage_cache_background_fill_deferred_delay");
    assert_no_action(&ops, "storage_cache_background_fill_scheduled_count_1");
    assert_no_action(&ops, "runner_agent_start_process");
    assert_failed_action_error_once(
        &ops,
        "runner_storage_manifest_guest_storage_apply",
        "storage-download-failed",
    );

    archive_server.cancel_and_reap().await;
}

#[tokio::test]
async fn run_in_sandbox_records_storage_manifest_no_work_timing_without_guest_storage_apply() {
    let dir = tempfile::tempdir().unwrap();
    let mut config = test_executor_config(dir.path()).await;
    let axiom = httpmock::MockServer::start_async().await;
    let ingest = axiom
        .mock_async(|when, then| {
            when.method(httpmock::Method::POST);
            then.status(200)
                .body(r#"{"ingested":1,"failed":0,"failures":[]}"#);
        })
        .await;
    let (sink, guard) = crate::run_context_mounts::Sink::start(
        format!(
            "{}/v1/datasets/vm0-run-context-test/ingest",
            axiom.base_url()
        ),
        "test-token".into(),
    )
    .unwrap();
    config.run_context_mounts = Some(sink);
    let sandbox = sandbox_mock::MockSandbox::new("test");
    let mut ctx = minimal_context();
    ctx.storage_manifest = Some(StorageManifest {
        storages: vec![api_storage(
            "instructions",
            "/home/user/.codex",
            "v1",
            "https://example.com/instructions.tar.gz",
        )],
        artifacts: vec![],
    });
    let prev_storage = StorageFingerprints {
        storages: HashMap::from([(
            "/home/user/.codex".into(),
            StorageFingerprint::new("instructions", "v1"),
        )]),
        artifacts: HashMap::new(),
    };
    let mut telemetry = test_telemetry(&config, &ctx);

    run_in_sandbox(
        &sandbox,
        &ctx,
        &config,
        RunStart {
            sandbox_startup_path: runner_types::types::SandboxStartupPath::Sandbox,
            restore_guest_state: false,
            reuse_result: SandboxReuseResult::Reused,
            home_reuse_result: runner_types::types::HomeReuseResult::SandboxReused,
            prev_storage: Some(&prev_storage),
        },
        &mut telemetry,
        RunControls::new(tokio_util::sync::CancellationToken::new(), None),
    )
    .await
    .unwrap();

    guard.shutdown().await;
    ingest.assert_calls_async(0).await;
    assert!(sandbox.storage_manifest_calls().is_empty());
    let ops = telemetry.pending_ops_snapshot();
    assert_successful_action_once(&ops, "runner_storage_manifest_fingerprint_reuse");
    assert_successful_action_once(&ops, "runner_storage_manifest_has_work");
    assert_successful_action_once(&ops, "runner_storage_manifest_apply");
    assert_no_action(&ops, "runner_storage_manifest_cache_populate");
    assert_no_action(&ops, "runner_storage_manifest_guest_storage_apply");
}

#[tokio::test]
async fn run_in_sandbox_records_storage_manifest_guest_storage_apply_failure_timing() {
    for guest_result in [
        Err(sandbox_exec_error("vsock exec failed")),
        Ok(ExecResult::new(
            1,
            Vec::new(),
            b"Required storage preparation failed".to_vec(),
        )),
    ] {
        let dir = tempfile::tempdir().unwrap();
        let config = test_executor_config(dir.path()).await;
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        overrides.push_storage_manifest_result(guest_result);
        let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
        let mut ctx = minimal_context();
        let (storage, archive_server) = storage_archive_fixture("ordinary", "/data").await;
        ctx.storage_manifest = Some(StorageManifest {
            storages: vec![storage],
            artifacts: vec![],
        });
        let prev_storage = StorageFingerprints {
            storages: HashMap::from([("/data".into(), StorageFingerprint::new("ordinary", "v0"))]),
            artifacts: HashMap::new(),
        };
        let mut telemetry = test_telemetry(&config, &ctx);

        let result = run_in_sandbox(
            sandbox.as_ref(),
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: runner_types::types::SandboxStartupPath::Sandbox,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::Reused,
                home_reuse_result: runner_types::types::HomeReuseResult::SandboxReused,
                prev_storage: Some(&prev_storage),
            },
            &mut telemetry,
            RunControls::new(tokio_util::sync::CancellationToken::new(), None),
        )
        .await;

        archive_server.cancel_and_reap().await;

        assert!(
            result.is_err(),
            "guest-storage-apply failure should still fail the storage manifest phase"
        );
        assert!(overrides.start_agent_process_calls().is_empty());
        let ops = telemetry.pending_ops_snapshot();
        assert_successful_action_once(&ops, "runner_storage_manifest_fingerprint_reuse");
        assert_successful_action_once(&ops, "runner_storage_manifest_has_work");
        assert_successful_action_once(&ops, "runner_storage_manifest_cache_populate");
        assert_failed_action_error_once(
            &ops,
            "runner_storage_manifest_guest_storage_apply",
            "storage-download-failed",
        );
        let apply_failures = ops
            .iter()
            .filter(|op| op.0 == "runner_storage_manifest_apply" && !op.1)
            .count();
        assert_eq!(
            apply_failures, 1,
            "top-level storage manifest apply failure should still be recorded once, got: {ops:?}"
        );
    }
}

#[tokio::test]
async fn reused_home_can_start_after_a_local_storage_target_failure() {
    use runner_types::types::HomeReuseResult;

    for reused in [true, false] {
        let home = tempfile::tempdir().unwrap();
        let config = test_executor_config(home.path()).await;
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        overrides.push_storage_manifest_result(Ok(ExecResult::new(
            guest_contracts::storage_manifest::TARGET_UNAVAILABLE_EXIT_CODE,
            Vec::new(),
            b"local destination unavailable".to_vec(),
        )));
        let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
        let mut context = minimal_context();
        let mut memory = api_artifact(
            "memory",
            "/home/user/.codex/memories",
            "member-memory",
            "memory-version",
            "https://example.invalid/unused.tar.gz",
        );
        memory.archive_url = None;
        memory.empty = Some(true);
        context.storage_manifest = Some(StorageManifest {
            storages: Vec::new(),
            artifacts: vec![memory],
        });
        let mut telemetry = test_telemetry(&config, &context);
        let result = run_in_sandbox(
            sandbox.as_ref(),
            &context,
            &config,
            RunStart {
                restore_guest_state: false,
                reuse_result: if reused {
                    SandboxReuseResult::Reused
                } else {
                    SandboxReuseResult::NoReuseKey
                },
                home_reuse_result: if reused {
                    HomeReuseResult::SandboxReused
                } else {
                    HomeReuseResult::NoReuseKey
                },
                sandbox_startup_path: SandboxStartupPath::Blank,
                prev_storage: None,
            },
            &mut telemetry,
            RunControls::new(tokio_util::sync::CancellationToken::new(), None),
        )
        .await;
        if reused {
            assert!(result.unwrap().failure.is_none());
            assert_eq!(overrides.start_agent_process_calls().len(), 1);
            let path = crate::executor::env::guest_run_payload_file_path(context.run_id).unwrap();
            let files = overrides.private_write_files_calls();
            let payload = files
                .iter()
                .flat_map(|batch| &batch.files)
                .find(|file| file.path == path)
                .unwrap();
            let payload: guest_contracts::env::RunPayload =
                serde_json::from_slice(&payload.content).unwrap();
            assert!(payload.artifacts.is_empty());
        } else {
            assert!(matches!(
                result,
                Err(crate::ExecutorError::StorageTargetUnavailable(_))
            ));
            assert!(overrides.start_agent_process_calls().is_empty());
        }
    }
}

#[tokio::test]
async fn run_in_sandbox_rejects_non_empty_artifact_without_archive_url() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let sandbox = sandbox_mock::MockSandbox::new("test");
    let mut ctx = minimal_context();
    let mut artifact = api_artifact(
        "memory",
        "/home/user/.claude/projects/project",
        "storage-id-1",
        "version-2",
        "https://storage.example/artifact.tar.gz",
    );
    artifact.archive_url = None;
    ctx.storage_manifest = Some(StorageManifest {
        storages: vec![],
        artifacts: vec![artifact],
    });
    let mut telemetry = test_telemetry(&config, &ctx);

    let result = run_in_sandbox(
        &sandbox,
        &ctx,
        &config,
        RunStart {
            sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
            restore_guest_state: false,
            reuse_result: SandboxReuseResult::PoolMiss,
            home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
            prev_storage: None,
        },
        &mut telemetry,
        RunControls::new(tokio_util::sync::CancellationToken::new(), None),
    )
    .await;

    let error = match result {
        Ok(_) => panic!("invalid storage manifest should fail"),
        Err(error) => error,
    };
    assert!(
        error
            .to_string()
            .contains("storage manifest artifact memory version version-2 is missing archiveUrl"),
        "got: {error}"
    );
    assert!(sandbox.storage_manifest_calls().is_empty());
    let ops = telemetry.pending_ops_snapshot();
    assert_failed_action_error_once(
        &ops,
        "runner_storage_manifest_apply",
        "internal error: storage manifest artifact memory version version-2 is missing archiveUrl",
    );
    assert_no_action(&ops, "runner_storage_manifest_has_work");
    assert_no_action(&ops, "runner_storage_manifest_guest_storage_apply");
}

#[tokio::test]
async fn run_in_sandbox_emits_actual_storage_mounts_and_cleanup_paths() {
    let dir = tempfile::tempdir().unwrap();
    let mut config = test_executor_config(dir.path()).await;
    let axiom = httpmock::MockServer::start_async().await;
    let captured = Arc::new(std::sync::Mutex::new(Vec::<serde_json::Value>::new()));
    let captured_ref = Arc::clone(&captured);
    let ingest = axiom
        .mock_async(|when, then| {
            when.method(httpmock::Method::POST)
                .path("/v1/datasets/vm0-run-context-test/ingest")
                .header("authorization", "Bearer test-token");
            then.respond_with(move |req: &httpmock::HttpMockRequest| {
                let batch: serde_json::Value = serde_json::from_slice(req.body().as_ref()).unwrap();
                captured_ref.lock().unwrap().push(batch);
                httpmock::HttpMockResponse::builder()
                    .status(200)
                    .header("content-type", "application/json")
                    .body(r#"{"ingested":1,"failed":0,"failures":[]}"#)
                    .build()
            });
        })
        .await;
    let (sink, guard) = crate::run_context_mounts::Sink::start(
        format!(
            "{}/v1/datasets/vm0-run-context-test/ingest",
            axiom.base_url()
        ),
        "test-token".into(),
    )
    .unwrap();
    config.run_context_mounts = Some(sink);

    let (mut slack_entry, _slack_server) =
        storage_archive_fixture("workflow", "/home/user/.gemini/skills/slack").await;
    slack_entry.name = "slack".into();
    let (mut instruction_entry, _instruction_server) = storage_archive_fixture(
        "instruction",
        "/home/user/.vm0/agent-instructions/antigravity",
    )
    .await;
    instruction_entry.name = "instructions".into();
    let mut reused_skill = api_storage(
        "workflow",
        "/home/user/.gemini/skills/github",
        "skill-v1",
        "https://storage.example/github.tar.gz",
    );
    reused_skill.name = "github".into();
    let mut memory = api_artifact(
        "memory",
        "/home/user/.gemini/memory",
        "member-memory",
        "mem-v1",
        "https://storage.example/unused.tar.gz",
    );
    memory.archive_url = None;
    memory.empty = Some(true);

    let mut stale_skill = api_storage(
        "workflow",
        "/home/user/.gemini/skills/old-skill",
        "old-v0",
        "https://storage.example/old-skill.tar.gz",
    );
    stale_skill.name = "old-skill".into();
    let prev = StorageFingerprints::from_manifest(&StorageManifest {
        storages: vec![reused_skill.clone(), stale_skill],
        artifacts: vec![],
    });

    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let mut ctx = minimal_context();
    ctx.debug_run = true;
    ctx.cli_agent_type = "antigravity".into();
    ctx.instruction_file = Some(runner_types::storage_manifest::InstructionFile {
        storage_mount: "/home/user/.vm0/agent-instructions/antigravity".into(),
    });
    ctx.storage_manifest = Some(StorageManifest {
        storages: vec![reused_skill, slack_entry, instruction_entry],
        artifacts: vec![memory],
    });
    let mut telemetry = test_telemetry(&config, &ctx);

    run_in_sandbox(
        sandbox.as_ref(),
        &ctx,
        &config,
        RunStart {
            sandbox_startup_path: SandboxStartupPath::Home,
            restore_guest_state: false,
            reuse_result: SandboxReuseResult::PoolMiss,
            home_reuse_result: HomeReuseResult::Reused,
            prev_storage: Some(&prev),
        },
        &mut telemetry,
        RunControls::new(tokio_util::sync::CancellationToken::new(), None),
    )
    .await
    .unwrap();

    config.background_fill.shutdown().await;
    config.decoded_cache.shutdown().await;
    guard.shutdown().await;

    ingest.assert_calls_async(1).await;
    let batches = captured.lock().unwrap();
    let record = &batches[0].as_array().unwrap()[0];
    assert_eq!(record["runId"], ctx.run_id.to_string());
    assert_eq!(
        record["recordType"],
        crate::run_context_mounts::RUNNER_STORAGE_MOUNTS_RECORD_TYPE
    );
    assert_eq!(
        record["cleanupPaths"],
        serde_json::json!(["/home/user/.gemini/skills/old-skill"])
    );
    let mounts = record["storageMounts"].as_array().unwrap();
    assert_eq!(mounts.len(), 4);
    let find = |kind: &str, name: &str| {
        mounts
            .iter()
            .find(|entry| entry["kind"] == kind && entry["name"] == name)
            .unwrap_or_else(|| panic!("missing mount kind={kind} name={name} in {mounts:?}"))
    };
    let mem = find("memory", "memory");
    assert_eq!(mem["mountPath"], "/home/user/.gemini/memory");
    assert_eq!(mem["writeback"], true);
    assert_eq!(mem["outcome"], "empty");

    let instr = find("instructions", "instructions");
    assert_eq!(instr["mountPath"], "/home/user/.gemini/GEMINI.md");
    assert_eq!(instr["writeback"], false);
    assert_eq!(instr["outcome"], "applied");

    let github = find("skill", "github");
    assert_eq!(github["mountPath"], "/home/user/.gemini/skills/github");
    assert_eq!(github["outcome"], "reused");

    let slack = find("skill", "slack");
    assert_eq!(slack["mountPath"], "/home/user/.gemini/skills/slack");
    assert_eq!(slack["outcome"], "applied");
}

#[tokio::test]
async fn run_in_sandbox_emits_failed_storage_mounts_on_manifest_error() {
    let dir = tempfile::tempdir().unwrap();
    let mut config = test_executor_config(dir.path()).await;
    let axiom = httpmock::MockServer::start_async().await;
    let captured = Arc::new(std::sync::Mutex::new(Vec::<serde_json::Value>::new()));
    let captured_ref = Arc::clone(&captured);
    let ingest = axiom
        .mock_async(|when, then| {
            when.method(httpmock::Method::POST)
                .path("/v1/datasets/vm0-run-context-test/ingest");
            then.respond_with(move |req: &httpmock::HttpMockRequest| {
                let batch: serde_json::Value = serde_json::from_slice(req.body().as_ref()).unwrap();
                captured_ref.lock().unwrap().push(batch);
                httpmock::HttpMockResponse::builder()
                    .status(200)
                    .header("content-type", "application/json")
                    .body(r#"{"ingested":1,"failed":0,"failures":[]}"#)
                    .build()
            });
        })
        .await;
    let (sink, guard) = crate::run_context_mounts::Sink::start(
        format!(
            "{}/v1/datasets/vm0-run-context-test/ingest",
            axiom.base_url()
        ),
        "test-token".into(),
    )
    .unwrap();
    config.run_context_mounts = Some(sink);

    let sandbox = sandbox_mock::MockSandbox::new("test");
    let mut ctx = minimal_context();
    ctx.debug_run = true;
    ctx.cli_agent_type = "antigravity".into();
    let mut artifact = api_artifact(
        "memory",
        "/home/user/.gemini/memory",
        "storage-id-1",
        "version-2",
        "https://storage.example/artifact.tar.gz",
    );
    artifact.archive_url = None;
    ctx.storage_manifest = Some(StorageManifest {
        storages: vec![],
        artifacts: vec![artifact],
    });
    let mut telemetry = test_telemetry(&config, &ctx);

    let result = run_in_sandbox(
        &sandbox,
        &ctx,
        &config,
        RunStart {
            sandbox_startup_path: SandboxStartupPath::Cold,
            restore_guest_state: false,
            reuse_result: SandboxReuseResult::PoolMiss,
            home_reuse_result: HomeReuseResult::NotConfigured,
            prev_storage: None,
        },
        &mut telemetry,
        RunControls::new(tokio_util::sync::CancellationToken::new(), None),
    )
    .await;
    assert!(result.is_err());

    guard.shutdown().await;
    ingest.assert_calls_async(1).await;
    let batches = captured.lock().unwrap();
    let record = &batches[0].as_array().unwrap()[0];
    assert_eq!(record["runId"], ctx.run_id.to_string());
    let mounts = record["storageMounts"].as_array().unwrap();
    assert_eq!(mounts.len(), 1);
    assert_eq!(mounts[0]["kind"], "memory");
    assert_eq!(mounts[0]["mountPath"], "/home/user/.gemini/memory");
    assert_eq!(mounts[0]["outcome"], "failed");
}

#[tokio::test]
async fn fresh_archives_inline_across_home_sandbox_and_cold_starts_and_decline_cleanly() {
    use guest_contracts::storage_files::inline_archives;

    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let mut medium = extracted_archive();
    medium.resize(96 * 1024, 0x2A);

    let cases = [
        (
            SandboxStartupPath::Home,
            HomeReuseResult::Reused,
            true,
            "fresh-home",
            "/home/user/artifact",
            0,
            true,
        ),
        (
            SandboxStartupPath::Sandbox,
            HomeReuseResult::SandboxReused,
            true,
            "fresh-sandbox",
            "/home/user/artifact",
            0,
            true,
        ),
        (
            SandboxStartupPath::Cold,
            HomeReuseResult::NotConfigured,
            false,
            "fresh-cold",
            "/home/user/artifact",
            0,
            true,
        ),
        (
            SandboxStartupPath::Home,
            HomeReuseResult::Reused,
            true,
            "fresh-home-custom",
            "/mnt/custom",
            0,
            false,
        ),
        (
            SandboxStartupPath::Home,
            HomeReuseResult::Reused,
            true,
            "fresh-home-decline",
            "/home/user/artifact",
            inline_archives::STAGING_REQUIRED_EXIT_CODE,
            true,
        ),
    ];

    for (
        startup_path,
        home_reuse_result,
        reused,
        name,
        mount,
        first_exit,
        expected_inline_attempt,
    ) in cases
    {
        let server = RawHttpTestServer::spawn(vec![RawHttpAction::Respond(http_response(
            "200 OK", &medium,
        ))])
        .await;
        let previous = reused.then(|| {
            let old = StorageManifest {
                storages: vec![],
                artifacts: vec![
                    api_artifact(
                        "kept-skill",
                        "/home/user/skills/kept",
                        "kept-id",
                        "v1",
                        "https://r2.example/kept",
                    ),
                    api_artifact(name, mount, "fresh-id", "old", "https://r2.example/old"),
                ],
            };
            StorageFingerprints::from_manifest(&old)
        });
        let mut fresh_artifact = api_artifact(name, mount, "fresh-id", "next", &server.url());
        fresh_artifact.archive_size = Some(medium.len() as u64);
        let mut artifacts = Vec::new();
        if reused {
            artifacts.push(api_artifact(
                "kept-skill",
                "/home/user/skills/kept",
                "kept-id",
                "v1",
                "https://r2.example/kept",
            ));
        }
        artifacts.push(fresh_artifact);

        let mut ctx = minimal_context();
        ctx.storage_manifest = Some(StorageManifest {
            storages: vec![],
            artifacts,
        });
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        if first_exit != 0 {
            overrides.push_storage_manifest_result(Ok(ExecResult::new(
                first_exit,
                Vec::new(),
                Vec::new(),
            )));
        }
        let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
        let mut telemetry = test_telemetry(&config, &ctx);
        let mut controls = RunControls::new(tokio_util::sync::CancellationToken::new(), None);
        controls.prepared_storage = crate::executor::sandbox_run::prepare_storage(
            &ctx,
            previous.as_ref(),
            &config,
            &controls.cancel,
            &mut telemetry,
        )
        .await
        .unwrap();
        assert!(controls.prepared_storage.is_some());

        run_in_sandbox(
            sandbox.as_ref(),
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: startup_path,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::PoolMiss,
                home_reuse_result,
                prev_storage: previous.as_ref(),
            },
            &mut telemetry,
            controls,
        )
        .await
        .unwrap();
        server.assert_finished().await;

        let declined = first_exit == inline_archives::STAGING_REQUIRED_EXIT_CODE;
        let calls = overrides.storage_manifest_calls();
        assert_eq!(calls.len(), if declined { 2 } else { 1 });

        let ops = telemetry.pending_ops_snapshot();
        if expected_inline_attempt {
            let (json, payload) = storage_files::split_input(&calls[0].manifest_json).unwrap();
            let manifest: Manifest = serde_json::from_slice(json).unwrap();
            let artifact = manifest
                .artifacts
                .iter()
                .find(|entry| entry.mount_path == mount)
                .expect("fresh artifact present");
            let source = artifact
                .archive_url
                .as_deref()
                .unwrap()
                .strip_prefix("file://")
                .unwrap();
            let sources = inline_archives::decode(payload).unwrap();
            assert_eq!(sources.get(source), Some(&medium.as_slice()));
            if declined {
                assert_eq!(overrides.write_files_calls().len(), 1);
                assert_eq!(overrides.write_files_calls()[0].files[0].path, source);
                assert_eq!(overrides.write_files_calls()[0].files[0].content, medium);
                assert!(
                    !calls[1]
                        .manifest_json
                        .starts_with(storage_files::INPUT_MAGIC)
                );
                assert_successful_action_once(&ops, "storage_cache_fresh_delivery_staged");
                assert_no_action(&ops, "storage_cache_fresh_delivery_inlined");
            } else {
                assert!(overrides.write_files_calls().is_empty());
                assert_successful_action_once(&ops, "storage_cache_fresh_delivery_inlined");
                assert_no_action(&ops, "storage_cache_fresh_delivery_staged");
            }
        } else {
            assert!(
                !calls[0]
                    .manifest_json
                    .starts_with(storage_files::INPUT_MAGIC)
            );
            assert_eq!(overrides.write_files_calls().len(), 1);
            assert_eq!(overrides.write_files_calls()[0].files[0].content, medium);
            assert_successful_action_once(&ops, "storage_cache_fresh_delivery_staged");
            assert_no_action(&ops, "storage_cache_fresh_delivery_inlined");
        }
        assert_eq!(overrides.start_agent_process_calls().len(), 1);
    }

    config.background_fill.shutdown().await;
    config.decoded_cache.shutdown().await;
    config.fresh_archive_delivery.shutdown().await;
}
