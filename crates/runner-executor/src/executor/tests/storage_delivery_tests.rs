use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::sync::Arc;

use api_contracts::generated::types::runners::storage::ArtifactEntryMissingRootPolicy;
use guest_contracts::storage_files;
use guest_contracts::storage_manifest::{ArtifactEntry, Manifest, StorageEntry};
use sandbox::ExecResult;
use sandbox_mock::{MockLifecycleGate, MockSandbox, MockSandboxOverrides};
use tracing::instrument::WithSubscriber;
use tracing_subscriber::layer::SubscriberExt;

use super::super::storage::download_storages_with_files;
use super::super::{ExecutorConfig, RunnerResult};
use super::support::{
    CapturedEvents, RUN_IN_SANDBOX_TEST_TIMEOUT, api_artifact, api_storage,
    create_overridden_sandbox, minimal_context, spawn_run_in_sandbox_test, test_executor_config,
    test_telemetry,
};
use crate::storage_cache::decoded::CachedFiles;
use crate::storage_cache::{populate_cache_with_fresh_delivery, prepare_fresh_archive_delivery};
use crate::storage_plan::build_storage_plan;
use guest_contracts::runtime_paths::STORAGE_MANIFEST_PATH;
use runner_types::storage_manifest::StorageManifest;

mod memory;
mod pipeline;

struct DeliveryFixture {
    root: tempfile::TempDir,
    config: ExecutorConfig,
    manifest: StorageManifest,
}

fn archive_bytes() -> Vec<u8> {
    archive_with_content("file", b"content")
}

fn archive_with_content(path: &str, content: &[u8]) -> Vec<u8> {
    let encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::none());
    let mut archive = tar::Builder::new(encoder);
    let mut header = tar::Header::new_ustar();
    header.set_size(content.len() as u64);
    header.set_mode(0o755);
    header.set_mtime(1234);
    header.set_cksum();
    archive.append_data(&mut header, path, content).unwrap();
    archive.into_inner().unwrap().finish().unwrap()
}

impl DeliveryFixture {
    async fn new(count: usize, ready: usize, url_bytes: usize) -> Self {
        Self::with_archive(count, ready, url_bytes, archive_bytes()).await
    }

    async fn with_archive(count: usize, ready: usize, url_bytes: usize, archive: Vec<u8>) -> Self {
        let root = tempfile::tempdir().unwrap();
        let config = test_executor_config(root.path()).await;
        let mut storages = Vec::new();
        for index in 0..count {
            let name = format!("storage-{index:03}-{}", "n".repeat(40));
            let version = "v".repeat(64);
            let mount = root.path().join("guest").join(format!("mount-{index:03}"));
            let prefix = format!("http://127.0.0.1:9/archive-{index:03}?signature=");
            let url = format!("{prefix}{}", "x".repeat(url_bytes - prefix.len()));
            let archive_dir = config.home.storage_cache_dir(&name, &version);
            std::fs::create_dir_all(&archive_dir).unwrap();
            if index >= ready {
                std::fs::write(archive_dir.join("archive.tar.gz"), &archive).unwrap();
            }
            drop(
                runner_host::lock::open_lock_file(&config.home.storage_lock(&name, &version))
                    .unwrap(),
            );
            storages.push(api_storage(&name, mount.to_str().unwrap(), &version, &url));
        }
        if ready != 0 {
            let entries = storages
                .iter()
                .take(ready)
                .map(|entry| (entry.name.as_str(), entry.vas_version_id.as_str()));
            config
                .decoded_cache
                .seed_decoded_archive_fixture(&archive, entries)
                .unwrap();
        }
        Self {
            root,
            config,
            manifest: StorageManifest {
                storages,
                artifacts: Vec::new(),
            },
        }
    }

    async fn artifacts(count: usize, ready: usize, url_bytes: usize) -> Self {
        let root = tempfile::tempdir().unwrap();
        let config = test_executor_config(root.path()).await;
        let archive = archive_bytes();
        let mut artifacts = Vec::new();
        for index in 0..count {
            let name = format!("artifact-{index:03}-{}", "n".repeat(40));
            let version = "v".repeat(64);
            let mount = root
                .path()
                .join("guest")
                .join(format!("artifact-{index:03}"));
            let prefix = format!("http://127.0.0.1:9/artifact-{index:03}?signature=");
            let url = format!("{prefix}{}", "x".repeat(url_bytes - prefix.len()));
            let archive_dir = config.home.storage_cache_dir(&name, &version);
            std::fs::create_dir_all(&archive_dir).unwrap();
            std::fs::write(archive_dir.join("archive.tar.gz"), &archive).unwrap();
            drop(
                runner_host::lock::open_lock_file(&config.home.storage_lock(&name, &version))
                    .unwrap(),
            );
            if index < ready {
                config
                    .decoded_cache
                    .warm_from_archive(&name, &version)
                    .await
                    .unwrap();
                std::fs::remove_file(archive_dir.join("archive.tar.gz")).unwrap();
            }
            let mut artifact = api_artifact(
                &name,
                mount.to_str().unwrap(),
                &format!("artifact-id-{index:03}"),
                &version,
                &url,
            );
            artifact.missing_root_policy =
                Some(ArtifactEntryMissingRootPolicy::PreserveParentVersion);
            artifacts.push(artifact);
        }
        Self {
            root,
            config,
            manifest: StorageManifest {
                storages: Vec::new(),
                artifacts,
            },
        }
    }

    async fn prepare(&self, sandbox: &MockSandbox) -> (Manifest, Vec<(String, Arc<CachedFiles>)>) {
        let context = minimal_context();
        let mut plan = build_storage_plan(&self.manifest, None).unwrap();
        let mut telemetry = test_telemetry(&self.config, &context);
        let cancel = tokio_util::sync::CancellationToken::new();
        let mut fresh = prepare_fresh_archive_delivery(
            &mut plan,
            &self.config.home,
            &self.config.fresh_archive_delivery,
            &cancel,
            &mut telemetry,
            Some(&self.config.decoded_cache),
        )
        .await
        .unwrap();
        let deferred = populate_cache_with_fresh_delivery(
            &mut plan,
            sandbox,
            &self.config.home,
            &mut telemetry,
            Some(&mut fresh),
            Some(&self.config.decoded_cache),
        )
        .await
        .unwrap();
        drop(deferred);
        let files = plan.take_decoded();
        (plan.into_guest_manifest(), files)
    }

    async fn shutdown(&self) {
        self.config.background_fill.shutdown().await;
        self.config.decoded_cache.shutdown().await;
    }
}

#[tokio::test]
async fn local_info_preserves_original_r2_key_for_cached_writeback_sources() {
    for ready in [0, 1] {
        let mut fixture = DeliveryFixture::artifacts(1, ready, 100).await;
        fixture.manifest.artifacts[0].archive_url = Some(
            "https://example-bucket.0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com/version/a%20b+%252F/archive.tar.gz?X-Amz-Signature=signature-secret#fragment-secret".into(),
        );
        let original = fixture.manifest.clone();
        let sandbox = MockSandbox::new("local-r2-source-log");
        let (manifest, files) = fixture.prepare(&sandbox).await;
        assert_eq!(files.len(), ready);
        if ready == 0 {
            assert!(
                manifest.artifacts[0]
                    .archive_url
                    .as_deref()
                    .unwrap()
                    .starts_with("file://")
            );
        }
        let mut context = minimal_context();
        context.storage_manifest = Some(original.clone());
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let captured = CapturedEvents::default();
        let subscriber = tracing_subscriber::registry().with(captured.clone());

        download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
            .with_subscriber(subscriber)
            .await
            .unwrap();

        let events = captured.entries();
        let downloads = events
            .iter()
            .filter(|event| {
                event.fields.get("message").map(String::as_str) == Some("downloading storages")
            })
            .collect::<Vec<_>>();
        assert_eq!(downloads.len(), 1);
        assert_eq!(downloads[0].level, tracing::Level::INFO);
        let sources: serde_json::Value =
            serde_json::from_str(&downloads[0].fields["r2_storage_sources"]).unwrap();
        assert_eq!(
            sources,
            serde_json::json!([{
                "name": original.artifacts[0].vas_storage_name,
                "version_id": original.artifacts[0].vas_version_id,
                "mount_path": original.artifacts[0].mount_path,
                "r2_key": "version/a b+%2F/archive.tar.gz",
            }])
        );
        for event in &events {
            if event.level != tracing::Level::INFO {
                assert!(!event.fields.contains_key("r2_storage_sources"));
                assert!(!event.fields.contains_key("r2_key"));
            }
        }
        let logs = format!("{events:?}");
        for forbidden in ["X-Amz", "signature-secret", "fragment-secret", "r2_bucket"] {
            assert!(!logs.contains(forbidden), "{forbidden} leaked into logs");
        }
        assert_eq!(sandbox.storage_manifest_calls().len(), 1);
        for call in sandbox.storage_manifest_calls() {
            let wire = String::from_utf8_lossy(&call.manifest_json);
            // The pre-existing decoded-input contract may retain archiveUrl.
            // Only the new diagnostics must stay out of the Guest wire format.
            for forbidden in ["r2_key", "r2_storage_sources"] {
                assert!(
                    !wire.contains(forbidden),
                    "{forbidden} leaked into Guest input"
                );
            }
        }
        assert_eq!(
            context.storage_manifest.as_ref().unwrap().artifacts[0].archive_url,
            original.artifacts[0].archive_url
        );
        fixture.shutdown().await;
    }
}

fn assert_binary_calls(sandbox: &MockSandbox, expected: usize) {
    let mut delivered = 0;
    for call in sandbox.storage_manifest_calls() {
        if !call.manifest_json.starts_with(storage_files::INPUT_MAGIC) {
            continue;
        }
        assert!(call.manifest_json.len() <= storage_files::MAX_INPUT_BYTES);
        let (json, payload) = storage_files::split_input(&call.manifest_json).unwrap();
        assert!(json.len() <= storage_files::MAX_MANIFEST_BYTES);
        let manifest: Manifest = serde_json::from_slice(json).unwrap();
        let groups = storage_files::decode(payload).unwrap();
        storage_files::validate_bindings(
            &manifest,
            groups.iter().map(|group| group.mount_path.as_str()),
        )
        .unwrap();
        delivered += groups.len();
    }
    assert_eq!(delivered, expected);
}

async fn apply_with_telemetry(
    fixture: &DeliveryFixture,
    sandbox: &MockSandbox,
    manifest: Manifest,
    files: &[(String, Arc<CachedFiles>)],
) -> RunnerResult<()> {
    let context = minimal_context();
    let mut telemetry = test_telemetry(&fixture.config, &context);
    download_storages_with_files(sandbox, &context, manifest, files, &mut telemetry).await
}

fn pad_versions_for_split(manifest: &mut Manifest) {
    // Keep one entry per batch even after the unused archive URLs are shortened.
    let padding = "v".repeat(35_000);
    for storage in &mut manifest.storages {
        storage.vas_version_id.as_mut().unwrap().push_str(&padding);
    }
}

#[tokio::test]
async fn guest_apply_telemetry_attributes_one_and_three_batches() {
    for (count, expected_count, expected_size, expected_positions) in [
        (1, "one", "at_most_4_kib", vec!["dedicated_only"]),
        (
            3,
            "three",
            "32_to_64_kib",
            vec!["dedicated_first", "dedicated_middle", "dedicated_last"],
        ),
    ] {
        let fixture = DeliveryFixture::new(count, count, 604).await;
        let sandbox = MockSandbox::new("storage-batch-attribution");
        let (mut manifest, files) = fixture.prepare(&sandbox).await;
        if count > 1 {
            pad_versions_for_split(&mut manifest);
        }
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
            .await
            .unwrap();

        let observations = telemetry.pending_ops_with_outcome_snapshot();
        assert!(observations.iter().any(|(action, success, _, _)| {
            action == "runner_storage_manifest_batch_prepare" && *success
        }));
        assert!(observations.iter().any(|(action, success, outcome, _)| {
            action == "runner_storage_manifest_batch_count"
                && *success
                && outcome.as_deref() == Some(expected_count)
        }));
        let batches = observations
            .iter()
            .filter(|(action, _, _, _)| action == "runner_storage_manifest_batch_apply")
            .collect::<Vec<_>>();
        assert_eq!(batches.len(), count);
        assert_eq!(sandbox.storage_manifest_calls().len(), count);
        for (batch, expected_position) in batches.iter().zip(expected_positions) {
            assert!(batch.1);
            assert_eq!(batch.2.as_deref(), Some(expected_position));
            assert_eq!(batch.3.as_deref(), Some(expected_size));
        }
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn runner_pairs_only_ready_inline_archives_and_decoded_files_that_fit() {
    use super::super::storage::{
        download_storages_sequential, download_storages_with_files_until_cancelled,
    };
    use crate::storage_cache::populate_cache_retaining_warm_archives;
    use storage_files::inline_archives;

    let warm_archive_len = 1024 * 1024;
    for (archive_len, gated, readiness, remote, ordered) in [
        (warm_archive_len, false, false, false, true),
        (
            storage_files::MAX_PAYLOAD_BYTES - 32 * 1024,
            false,
            false,
            false,
            false,
        ),
        (warm_archive_len, true, false, false, true),
        (warm_archive_len, true, true, false, false),
        (warm_archive_len, false, false, true, false),
    ] {
        let mut fixture = DeliveryFixture::new(3, 1, 604).await;
        // Keep both individual archives eligible for the Host cache.
        let archive = vec![0; archive_len / 2];
        for ordinary in &fixture.manifest.storages[1..] {
            let path = fixture
                .config
                .home
                .storage_cache_dir(&ordinary.vas_storage_name, &ordinary.vas_version_id)
                .join("archive.tar.gz");
            std::fs::write(path, &archive).unwrap();
        }
        for (index, storage) in fixture.manifest.storages.iter_mut().enumerate() {
            storage.mount_path = format!("/home/user/ordered-{index}");
        }
        let sandbox = MockSandbox::new("ordered-storage");
        let mut plan = build_storage_plan(&fixture.manifest, None).unwrap();
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let (deferred, pending) = populate_cache_retaining_warm_archives(
            &mut plan,
            &sandbox,
            &fixture.config.home,
            &mut telemetry,
            None,
            &fixture.config.decoded_cache,
        )
        .await
        .unwrap();
        drop(deferred);
        assert!(
            !pending.is_empty(),
            "expected an inlineable warm batch of {archive_len} bytes"
        );
        let files = plan.take_decoded();
        assert_eq!(files.len(), 1);
        let mut manifest = plan.into_guest_manifest();
        // Force a split while keeping both manifests individually valid.
        for (entry, size) in manifest.storages.iter_mut().zip([60_000, 6000]) {
            entry
                .vas_version_id
                .as_mut()
                .unwrap()
                .push_str(&"v".repeat(size));
        }
        if readiness {
            manifest.archive_readiness =
                Some(guest_contracts::storage_manifest::ArchiveReadiness {
                    id: uuid::Uuid::new_v4(),
                    sources: vec![manifest.storages[1].archive_url.clone().unwrap()],
                    wait_timeout_ms: Some(5_000),
                    check_only: false,
                });
        }
        if remote {
            let mut entry = manifest.storages[1].clone();
            entry.mount_path = "/home/user/ordered-remote".into();
            entry.archive_url = Some("https://r2.example/remote.tar.gz".into());
            manifest.storages.push(entry);
        }
        if gated {
            download_storages_with_files_until_cancelled(
                &sandbox,
                &context,
                manifest,
                &files,
                &mut telemetry,
                &tokio_util::sync::CancellationToken::new(),
                pending,
            )
            .await
            .unwrap();
        } else {
            download_storages_sequential(
                &sandbox,
                &context,
                manifest,
                &files,
                &mut telemetry,
                pending,
            )
            .await
            .unwrap();
        }
        let calls = sandbox.storage_manifest_calls();
        assert_eq!(calls.len(), if ordered { 1 } else { 2 });
        let (json, payload) = storage_files::split_input(&calls[0].manifest_json).unwrap();
        let applied: Manifest = serde_json::from_slice(json).unwrap();
        assert_eq!(applied.storages[0].mount_path, "/home/user/ordered-1");
        let pair = inline_archives::split_ordered_payload(payload).unwrap();
        assert_eq!(pair.is_some(), ordered);
        let (archives, second) = match pair {
            Some(pair) => (pair.archives, pair.decoded_files),
            None => (
                payload,
                storage_files::split_input(&calls[1].manifest_json)
                    .unwrap()
                    .1,
            ),
        };
        assert_eq!(inline_archives::decode(archives).unwrap().len(), 2);
        assert_eq!(
            storage_files::decode(second).unwrap()[0].mount_path,
            "/home/user/ordered-0"
        );
        assert_eq!(
            telemetry
                .pending_ops_snapshot()
                .iter()
                .any(|(action, _, _)| action == "runner_storage_manifest_ordered_pair"),
            ordered
        );
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn home_mixed_inline_delivery_stages_only_after_a_path_decline() {
    use super::super::storage::download_storages_sequential;
    use crate::storage_cache::populate_cache_retaining_warm_archives;
    use guest_contracts::storage_files::inline_archives;
    use runner_types::storage_fingerprints::StorageFingerprints;

    for exit_code in [0, inline_archives::STAGING_REQUIRED_EXIT_CODE, 1] {
        let mut fixture = DeliveryFixture::new(2, 1, 604).await;
        fixture.manifest.storages[0].mount_path = "/home/user/mixed-decoded".into();
        let source = fixture.manifest.storages.pop().unwrap();
        fixture.manifest.artifacts.push(api_artifact(
            &source.vas_storage_name,
            "/home/user/mixed-artifact",
            "artifact-id",
            &source.vas_version_id,
            &source.archive_url,
        ));
        let archive = vec![42; 1024 * 1024];
        let archive_dir = fixture
            .config
            .home
            .storage_cache_dir(&source.vas_storage_name, &source.vas_version_id);
        std::fs::write(archive_dir.join("archive.tar.gz"), &archive).unwrap();
        let mut plan =
            build_storage_plan(&fixture.manifest, Some(&StorageFingerprints::default())).unwrap();
        assert!(plan.can_retain_home_archives());
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.push_storage_manifest_result(Ok(ExecResult::new(
            exit_code,
            Vec::new(),
            Vec::new(),
        )));
        let sandbox = MockSandbox::with_overrides("home-mixed-inline", overrides);
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let (deferred, pending) = populate_cache_retaining_warm_archives(
            &mut plan,
            &sandbox,
            &fixture.config.home,
            &mut telemetry,
            None,
            &fixture.config.decoded_cache,
        )
        .await
        .unwrap();
        drop(deferred);
        assert!(!pending.is_empty());
        let files = plan.take_decoded();
        let result = download_storages_sequential(
            &sandbox,
            &context,
            plan.into_guest_manifest(),
            &files,
            &mut telemetry,
            pending,
        )
        .await;
        let declined = exit_code == inline_archives::STAGING_REQUIRED_EXIT_CODE;
        assert_eq!(result.is_ok(), exit_code == 0 || declined);
        let calls = sandbox.storage_manifest_calls();
        assert_eq!(calls.len(), if declined { 2 } else { 1 });
        let (manifest, payload) = storage_files::split_input(&calls[0].manifest_json).unwrap();
        let mixed = inline_archives::split_mixed_payload(payload)
            .unwrap()
            .unwrap();
        let sources = inline_archives::decode(mixed.archives).unwrap();
        assert_eq!(sources.values().copied().collect::<Vec<_>>(), [&archive]);
        assert_eq!(
            storage_files::decode(mixed.decoded_files).unwrap()[0].mount_path,
            "/home/user/mixed-decoded"
        );
        if declined {
            let (staged_manifest, decoded) =
                storage_files::split_input(&calls[1].manifest_json).unwrap();
            assert_eq!(staged_manifest, manifest);
            assert_eq!(decoded, mixed.decoded_files);
            assert_eq!(sandbox.write_files_calls().len(), 1);
        } else {
            assert!(sandbox.write_files_calls().is_empty());
        }
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn home_ordered_pair_with_reused_artifacts_and_removed_mount_inlines_and_falls_back_on_decline()
 {
    use super::super::storage::download_storages_sequential;
    use crate::storage_cache::populate_cache_retaining_warm_archives;
    use guest_contracts::storage_files::inline_archives;
    use runner_types::storage_fingerprints::{StorageFingerprint, StorageFingerprints};

    for exit_code in [0, inline_archives::STAGING_REQUIRED_EXIT_CODE, 1] {
        let mut fixture = DeliveryFixture::new(3, 1, 604).await;
        for (index, entry) in fixture.manifest.storages.iter_mut().enumerate() {
            entry.mount_path = format!("/home/user/home-ordered-{index}");
        }
        // Multiple unchanged ReuseOrRepair artifacts carrying remote repair URLs
        // plus a removed mount must still allow ORDERED_TAG pairing.
        let mut previous = StorageFingerprints::default();
        previous.storages.insert(
            "/home/user/removed-old-skill".into(),
            StorageFingerprint::new("removed-old", "v0"),
        );
        for index in 0..8 {
            let mount = format!("/home/user/skills/kept-{index}");
            let name = format!("kept-{index}");
            fixture.manifest.artifacts.push(api_artifact(
                &name,
                &mount,
                &format!("kept-id-{index}"),
                "v1",
                "https://r2.example/repair-only.tar.gz",
            ));
            previous
                .artifacts
                .insert(mount, StorageFingerprint::new(&name, "v1"));
        }
        let warm_archive = vec![7u8; 32 * 1024];
        for ordinary in &fixture.manifest.storages[1..] {
            let dir = fixture
                .config
                .home
                .storage_cache_dir(&ordinary.vas_storage_name, &ordinary.vas_version_id);
            std::fs::create_dir_all(&dir).unwrap();
            std::fs::write(dir.join("archive.tar.gz"), &warm_archive).unwrap();
        }

        let mut plan = build_storage_plan(&fixture.manifest, Some(&previous)).unwrap();
        assert!(plan.can_retain_home_archives());
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.push_storage_manifest_result(Ok(ExecResult::new(
            exit_code,
            Vec::new(),
            Vec::new(),
        )));
        let sandbox = MockSandbox::with_overrides("home-ordered-inline", overrides);
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let (deferred, pending) = populate_cache_retaining_warm_archives(
            &mut plan,
            &sandbox,
            &fixture.config.home,
            &mut telemetry,
            None,
            &fixture.config.decoded_cache,
        )
        .await
        .unwrap();
        drop(deferred);
        assert_eq!(pending.source_count(), 2);
        assert!(sandbox.write_files_calls().is_empty());

        let files = plan.take_decoded();
        assert_eq!(files.len(), 1);
        let mut manifest = plan.into_guest_manifest();
        manifest.storages[0]
            .vas_version_id
            .as_mut()
            .unwrap()
            .push_str(&"d".repeat(60_000));
        manifest.storages[1]
            .vas_version_id
            .as_mut()
            .unwrap()
            .push_str(&"w".repeat(6_000));

        let result = download_storages_sequential(
            &sandbox,
            &context,
            manifest,
            &files,
            &mut telemetry,
            pending,
        )
        .await;
        let declined = exit_code == inline_archives::STAGING_REQUIRED_EXIT_CODE;
        assert_eq!(result.is_ok(), exit_code == 0 || declined);
        let calls = sandbox.storage_manifest_calls();
        assert_eq!(calls.len(), if declined { 3 } else { 1 });

        let (json, payload) = storage_files::split_input(&calls[0].manifest_json).unwrap();
        let ordered = inline_archives::split_ordered_payload(payload)
            .unwrap()
            .expect("expected ORDERED_TAG on first call");
        let applied: Manifest = serde_json::from_slice(json).unwrap();
        assert!(
            applied
                .cleanup_paths
                .contains(&"/home/user/removed-old-skill".to_string())
        );
        assert_eq!(inline_archives::decode(ordered.archives).unwrap().len(), 2);

        if declined {
            assert_eq!(sandbox.write_files_calls().len(), 1);
            assert_eq!(sandbox.write_files_calls()[0].files.len(), 2);
            // Replay sent ordinary Json + decoded Files.
            assert!(
                !calls[1]
                    .manifest_json
                    .starts_with(storage_files::INPUT_MAGIC)
            );
            assert!(
                calls[2]
                    .manifest_json
                    .starts_with(storage_files::INPUT_MAGIC)
            );
        } else {
            assert!(sandbox.write_files_calls().is_empty());
        }
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn archive_only_home_inline_declines_and_stages_before_replay() {
    use super::super::storage::download_storages_sequential;
    use crate::storage_cache::populate_cache_retaining_warm_archives;
    use guest_contracts::storage_files::inline_archives;
    use runner_types::storage_fingerprints::StorageFingerprints;

    let mut fixture = DeliveryFixture::new(1, 0, 604).await;
    fixture.manifest.storages[0].mount_path = "/home/user/warm-only".into();
    let archive = vec![11u8; 8 * 1024];
    let dir = fixture.config.home.storage_cache_dir(
        &fixture.manifest.storages[0].vas_storage_name,
        &fixture.manifest.storages[0].vas_version_id,
    );
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("archive.tar.gz"), &archive).unwrap();

    let mut plan =
        build_storage_plan(&fixture.manifest, Some(&StorageFingerprints::default())).unwrap();
    assert!(plan.can_retain_home_archives());
    let overrides = Arc::new(MockSandboxOverrides::new());
    overrides.push_storage_manifest_result(Ok(ExecResult::new(
        inline_archives::STAGING_REQUIRED_EXIT_CODE,
        Vec::new(),
        Vec::new(),
    )));
    let sandbox = MockSandbox::with_overrides("home-archive-only-decline", overrides);
    let context = minimal_context();
    let mut telemetry = test_telemetry(&fixture.config, &context);
    let (deferred, pending) = populate_cache_retaining_warm_archives(
        &mut plan,
        &sandbox,
        &fixture.config.home,
        &mut telemetry,
        None,
        &fixture.config.decoded_cache,
    )
    .await
    .unwrap();
    drop(deferred);
    assert_eq!(pending.source_count(), 1);
    assert!(sandbox.write_files_calls().is_empty());

    download_storages_sequential(
        &sandbox,
        &context,
        plan.into_guest_manifest(),
        &[],
        &mut telemetry,
        pending,
    )
    .await
    .unwrap();

    let calls = sandbox.storage_manifest_calls();
    assert_eq!(calls.len(), 2);
    let (_, payload) = storage_files::split_input(&calls[0].manifest_json).unwrap();
    assert!(inline_archives::is_archive_payload(payload));
    assert_eq!(sandbox.write_files_calls().len(), 1);
    assert!(
        !calls[1]
            .manifest_json
            .starts_with(storage_files::INPUT_MAGIC)
    );
    fixture.shutdown().await;
}

#[tokio::test]
async fn single_mixed_manifest_over_15_mib_splits_into_inline_archive_and_files() {
    use super::super::storage::download_storages_sequential;
    use crate::storage_cache::populate_cache_retaining_warm_archives;
    use guest_contracts::storage_files::inline_archives;
    use runner_types::storage_fingerprints::StorageFingerprints;

    // 2 decoded storages (~3.84 MiB each = ~7.68 MiB) + 1 warm archive (8 MiB)
    // in a <= 64 KiB manifest exceeds 15 MiB combined for MIXED_TAG, so it splits
    // cleanly into [ARCHIVE_TAG, Files] with zero staging writes.
    let mut fixture = DeliveryFixture::new(3, 0, 604).await;
    fixture.manifest.storages[0].mount_path = "/home/user/large-decoded-0".into();
    fixture.manifest.storages[1].mount_path = "/home/user/large-decoded-1".into();
    fixture.manifest.storages[2].mount_path = "/home/user/large-warm".into();
    let chunk = vec![0x5Au8; 240 * 1024];
    let encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::none());
    let mut builder = tar::Builder::new(encoder);
    for file_idx in 0..16 {
        let mut header = tar::Header::new_gnu();
        header.set_mode(0o644);
        header.set_size(chunk.len() as u64);
        header.set_mtime(1);
        header.set_cksum();
        builder
            .append_data(
                &mut header,
                format!("chunk-{file_idx:02}.bin"),
                chunk.as_slice(),
            )
            .unwrap();
    }
    let decoded_archive = builder.into_inner().unwrap().finish().unwrap();
    fixture
        .config
        .decoded_cache
        .seed_decoded_archive_fixture(
            &decoded_archive,
            fixture.manifest.storages[..2].iter().map(|entry| {
                (
                    entry.vas_storage_name.as_str(),
                    entry.vas_version_id.as_str(),
                )
            }),
        )
        .unwrap();
    for entry in &fixture.manifest.storages[..2] {
        let decoded_dir = fixture
            .config
            .home
            .storage_cache_dir(&entry.vas_storage_name, &entry.vas_version_id);
        let _ = std::fs::remove_file(decoded_dir.join("archive.tar.gz"));
    }

    let warm_archive = vec![9u8; 8 * 1024 * 1024];
    let dir = fixture.config.home.storage_cache_dir(
        &fixture.manifest.storages[2].vas_storage_name,
        &fixture.manifest.storages[2].vas_version_id,
    );
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("archive.tar.gz"), &warm_archive).unwrap();

    let mut plan =
        build_storage_plan(&fixture.manifest, Some(&StorageFingerprints::default())).unwrap();
    assert!(plan.can_retain_home_archives());
    let sandbox = MockSandbox::new("mixed-over-15-mib-split");
    let context = minimal_context();
    let mut telemetry = test_telemetry(&fixture.config, &context);
    let (deferred, pending) = populate_cache_retaining_warm_archives(
        &mut plan,
        &sandbox,
        &fixture.config.home,
        &mut telemetry,
        None,
        &fixture.config.decoded_cache,
    )
    .await
    .unwrap();
    drop(deferred);
    let files = plan.take_decoded();
    assert_eq!(files.len(), 2);

    download_storages_sequential(
        &sandbox,
        &context,
        plan.into_guest_manifest(),
        &files,
        &mut telemetry,
        pending,
    )
    .await
    .unwrap();

    assert!(sandbox.write_files_calls().is_empty());
    let calls = sandbox.storage_manifest_calls();
    assert_eq!(calls.len(), 2);
    let (json0, payload0) = storage_files::split_input(&calls[0].manifest_json).unwrap();
    assert!(inline_archives::is_archive_payload(payload0));
    let m0: Manifest = serde_json::from_slice(json0).unwrap();
    assert_eq!(m0.cleanup_paths.len(), 3);
    assert_eq!(inline_archives::decode(payload0).unwrap().len(), 1);

    let (_, payload1) = storage_files::split_input(&calls[1].manifest_json).unwrap();
    let decoded_groups = storage_files::decode(payload1).unwrap();
    assert_eq!(decoded_groups.len(), 2);
    assert_eq!(decoded_groups[0].mount_path, "/home/user/large-decoded-0");
    assert_eq!(decoded_groups[1].mount_path, "/home/user/large-decoded-1");
    fixture.shutdown().await;
}

#[tokio::test]
async fn multi_batch_warm_archives_over_15_mib_inline_and_decline_cleanly() {
    use super::super::storage::download_storages_sequential;
    use crate::storage_cache::populate_cache_retaining_warm_archives;
    use guest_contracts::storage_files::inline_archives;
    use runner_types::storage_fingerprints::StorageFingerprints;

    // 4 warm archives x 5.5 MiB = 22 MiB + 1 decoded mount (~604 B) across:
    // - Blank (no cleanup), exit [0, 0] -> [ARCHIVE_TAG, ORDERED_TAG], 0 stage writes
    // - Reused Home (cleanup), exit [0, 0] -> [ARCHIVE_TAG (with all cleanupPaths), ORDERED_TAG], 0 stage writes
    // - Reused Home (cleanup), exit [4] on batch 0 -> stages 22 MiB in 2 <=15 MiB chunks, replays [Json, Files]
    // - Reused Home (cleanup), exit [1] on batch 0 -> errors without staging or sending batch 1
    // - Reused Home (cleanup), exit [0, 1] (batch 1 fails) -> errors without staging/replay or recording inlined success
    for (reused, batch0_exit, batch1_exit) in [
        (false, 0, 0),
        (true, 0, 0),
        (true, inline_archives::STAGING_REQUIRED_EXIT_CODE, 0),
        (true, 1, 0),
        (true, 0, 1),
    ] {
        let mut fixture = DeliveryFixture::new(5, 1, 604).await;
        for (index, entry) in fixture.manifest.storages.iter_mut().enumerate() {
            entry.mount_path = format!("/home/user/multi-{index}");
        }
        let archive_len = 5_500 * 1024;
        for (offset, ordinary) in fixture.manifest.storages[1..].iter().enumerate() {
            let dir = fixture
                .config
                .home
                .storage_cache_dir(&ordinary.vas_storage_name, &ordinary.vas_version_id);
            std::fs::create_dir_all(&dir).unwrap();
            std::fs::write(
                dir.join("archive.tar.gz"),
                vec![(offset + 1) as u8; archive_len],
            )
            .unwrap();
        }
        let previous = reused.then(StorageFingerprints::default);
        let mut plan = build_storage_plan(&fixture.manifest, previous.as_ref()).unwrap();
        if reused {
            assert!(plan.can_retain_home_archives());
        }
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.push_storage_manifest_result(Ok(ExecResult::new(
            batch0_exit,
            Vec::new(),
            Vec::new(),
        )));
        if batch0_exit == 0 && batch1_exit != 0 {
            overrides.push_storage_manifest_result(Ok(ExecResult::new(
                batch1_exit,
                Vec::new(),
                Vec::new(),
            )));
        }
        let sandbox = MockSandbox::with_overrides("multi-batch-inline", overrides);
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let (deferred, pending) = populate_cache_retaining_warm_archives(
            &mut plan,
            &sandbox,
            &fixture.config.home,
            &mut telemetry,
            None,
            &fixture.config.decoded_cache,
        )
        .await
        .unwrap();
        drop(deferred);
        assert_eq!(pending.source_count(), 4);
        assert!(sandbox.write_files_calls().is_empty());

        let files = plan.take_decoded();
        assert_eq!(files.len(), 1);
        let result = download_storages_sequential(
            &sandbox,
            &context,
            plan.into_guest_manifest(),
            &files,
            &mut telemetry,
            pending,
        )
        .await;
        let declined = reused && batch0_exit == inline_archives::STAGING_REQUIRED_EXIT_CODE;
        let succeeded = batch0_exit == 0 && batch1_exit == 0;
        assert_eq!(result.is_ok(), succeeded || declined);
        let calls = sandbox.storage_manifest_calls();
        let ops = telemetry.pending_ops_snapshot();

        if succeeded {
            assert!(sandbox.write_files_calls().is_empty());
            assert_eq!(calls.len(), 2);
            let (json0, payload0) = storage_files::split_input(&calls[0].manifest_json).unwrap();
            assert!(inline_archives::is_archive_payload(payload0));
            let m0: Manifest = serde_json::from_slice(json0).unwrap();
            if reused {
                assert_eq!(m0.cleanup_paths.len(), 5);
            } else {
                assert!(m0.cleanup_paths.is_empty());
            }
            let sources0 = inline_archives::decode(payload0).unwrap();
            assert_eq!(sources0.len(), 2);

            let (json1, payload1) = storage_files::split_input(&calls[1].manifest_json).unwrap();
            let m1: Manifest = serde_json::from_slice(json1).unwrap();
            assert!(m1.cleanup_paths.is_empty());
            let ordered = inline_archives::split_ordered_payload(payload1)
                .unwrap()
                .expect("last archive batch folds with decoded batch into ORDERED_TAG");
            let sources1 = inline_archives::decode(ordered.archives).unwrap();
            assert_eq!(sources1.len(), 2);
            assert_eq!(
                storage_files::decode(ordered.decoded_files).unwrap()[0].mount_path,
                "/home/user/multi-0"
            );
            assert!(
                ops.iter()
                    .any(|(action, _, _)| action == "runner_storage_manifest_ordered_pair")
            );
            assert!(
                ops.iter()
                    .any(|(action, _, _)| action == "storage_cache_warm_archives_inlined")
            );
        } else if declined {
            let staged = sandbox.write_files_calls();
            assert_eq!(staged.len(), 2);
            assert_eq!(staged.iter().map(|w| w.files.len()).sum::<usize>(), 4);
            // Attempt 0 (declined ARCHIVE_TAG) + replay [Json, Files] = 3 calls.
            assert_eq!(calls.len(), 3);
            assert!(
                !calls[1]
                    .manifest_json
                    .starts_with(storage_files::INPUT_MAGIC)
            );
            assert!(
                calls[2]
                    .manifest_json
                    .starts_with(storage_files::INPUT_MAGIC)
            );
            assert!(
                !ops.iter()
                    .any(|(action, _, _)| action == "storage_cache_warm_archives_inlined")
            );
        } else if batch0_exit == 0 {
            assert!(sandbox.write_files_calls().is_empty());
            assert_eq!(calls.len(), 2);
            assert!(
                !ops.iter()
                    .any(|(action, _, _)| action == "storage_cache_warm_archives_inlined")
            );
            assert_eq!(
                ops.iter()
                    .filter(|(action, _, _)| action == "runner_storage_manifest_batch_count")
                    .count(),
                1
            );
        } else {
            assert!(sandbox.write_files_calls().is_empty());
            assert_eq!(calls.len(), 1);
            assert!(
                !ops.iter()
                    .any(|(action, _, _)| action == "storage_cache_warm_archives_inlined")
            );
        }
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn guest_apply_telemetry_caps_large_batch_runs_and_retains_the_last_batch() {
    let fixture = DeliveryFixture::new(18, 18, 604).await;
    let sandbox = MockSandbox::new("storage-batch-attribution-cap");
    let (mut manifest, files) = fixture.prepare(&sandbox).await;
    pad_versions_for_split(&mut manifest);
    let context = minimal_context();
    let mut telemetry = test_telemetry(&fixture.config, &context);
    download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
        .await
        .unwrap();

    assert_eq!(sandbox.storage_manifest_calls().len(), 18);
    let observations = telemetry.pending_ops_with_outcome_snapshot();
    assert!(observations.iter().any(|(action, success, outcome, _)| {
        action == "runner_storage_manifest_batch_count"
            && *success
            && outcome.as_deref() == Some("seventeen_plus")
    }));
    let batches = observations
        .iter()
        .filter(|(action, _, _, _)| action == "runner_storage_manifest_batch_apply")
        .collect::<Vec<_>>();
    assert_eq!(batches.len(), 17);
    assert_eq!(batches[0].2.as_deref(), Some("dedicated_first"));
    assert_eq!(batches.last().unwrap().2.as_deref(), Some("dedicated_last"));
    assert!(batches.iter().all(|batch| batch.1));
    fixture.shutdown().await;
}

#[tokio::test]
async fn guest_apply_telemetry_pairs_guest_server_duration_per_batch() {
    let fixture = DeliveryFixture::new(3, 3, 604).await;
    let overrides = Arc::new(MockSandboxOverrides::new());
    for guest_duration_ms in [Some(0), None, Some(u32::MAX)] {
        let mut result = ExecResult::new(0, Vec::new(), Vec::new());
        result.guest_duration_ms = guest_duration_ms;
        overrides.push_storage_manifest_result(Ok(result));
    }
    let sandbox = MockSandbox::with_overrides("storage-batch-guest-timing", overrides);
    let (mut manifest, files) = fixture.prepare(&sandbox).await;
    pad_versions_for_split(&mut manifest);
    let context = minimal_context();
    let mut telemetry = test_telemetry(&fixture.config, &context);

    download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
        .await
        .unwrap();

    let batches = telemetry.pending_storage_batch_payloads();
    assert_eq!(batches.len(), 3);
    for batch in &batches {
        assert_eq!(batch["storage_batch_host_timing"], "unavailable");
        assert_eq!(batch["storage_batch_guest_timing"], "unavailable");
        assert_eq!(batch["storage_batch_resources"], "unavailable");
        assert_ne!(batch["storage_batch_payload_size_bucket"], "none");
        assert!(batch.get("storage_batch_admission_ms").is_none());
        assert!(batch.get("storage_batch_response_wait_ms").is_none());
    }
    assert_eq!(batches[0]["storage_batch_guest_duration_ms"], 0);
    assert_eq!(batches[0]["storage_batch_timing"], "paired");
    assert_eq!(
        batches[0]["storage_batch_outer_residual_ms"],
        batches[0]["duration_ms"]
    );
    assert_eq!(batches[1]["storage_batch_timing"], "unavailable");
    assert!(batches[1].get("storage_batch_guest_duration_ms").is_none());
    assert!(batches[1].get("storage_batch_outer_residual_ms").is_none());
    assert_eq!(batches[2]["storage_batch_guest_duration_ms"], u32::MAX);
    assert_eq!(batches[2]["storage_batch_timing"], "inconsistent");
    assert!(batches[2].get("storage_batch_outer_residual_ms").is_none());
    fixture.shutdown().await;
}

#[tokio::test]
async fn high_fanout_storage_plans_deliver_ready_files_without_refilling_archives() {
    for (count, ready) in [(7, 5), (64, 31), (122, 46), (143, 52)] {
        let fixture = DeliveryFixture::new(count, ready, 604).await;
        let sandbox = MockSandbox::new("decoded-fanout");
        let (manifest, files) = fixture.prepare(&sandbox).await;
        assert_eq!(files.len(), ready);
        assert_eq!(
            manifest
                .storages
                .iter()
                .filter(|entry| entry.archive_url.as_deref().unwrap().starts_with("file://"))
                .count(),
            count - ready
        );
        for entry in fixture.manifest.storages.iter().take(ready) {
            assert!(
                !fixture
                    .config
                    .home
                    .storage_cache_dir(&entry.name, &entry.vas_version_id)
                    .join("archive.tar.gz")
                    .exists()
            );
        }
        apply_with_telemetry(&fixture, &sandbox, manifest, &files)
            .await
            .unwrap();
        assert_binary_calls(&sandbox, ready);
        if count == 7 {
            assert_eq!(sandbox.storage_manifest_calls().len(), 1);
        }
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn fresh_artifact_hit_retains_identity_and_delivers_decoded_files() {
    let fixture = DeliveryFixture::artifacts(1, 1, 604).await;
    let sandbox = MockSandbox::new("decoded-artifact");
    let (manifest, files) = fixture.prepare(&sandbox).await;
    assert_eq!(files.len(), 1);
    assert_eq!(manifest.artifacts.len(), 1);
    let artifact = &manifest.artifacts[0];
    let source = &fixture.manifest.artifacts[0];
    assert!(!artifact.cached);
    assert!(!artifact.empty);
    assert_eq!(
        artifact.vas_storage_name.as_deref(),
        Some(source.vas_storage_name.as_str())
    );
    assert_eq!(
        artifact.vas_storage_id.as_deref(),
        Some(source.vas_storage_id.as_str())
    );
    assert_eq!(
        artifact.vas_version_id.as_deref(),
        Some(source.vas_version_id.as_str())
    );
    assert!(
        artifact
            .archive_url
            .as_deref()
            .unwrap()
            .starts_with("http://")
    );
    assert_eq!(
        artifact.missing_root_policy.as_deref(),
        Some("preserveParentVersion")
    );
    apply_with_telemetry(&fixture, &sandbox, manifest, &files)
        .await
        .unwrap();
    assert_binary_calls(&sandbox, 1);
    fixture.shutdown().await;
}

#[tokio::test]
async fn oversized_artifact_manifest_compacts_urls_and_preserves_identity() {
    let fixture = DeliveryFixture::artifacts(3, 3, 35_000).await;
    let sandbox = MockSandbox::new("decoded-large-artifacts");
    let (manifest, files) = fixture.prepare(&sandbox).await;
    assert_eq!(files.len(), 3);
    let mut expected = manifest.artifacts.clone();
    for (idx, artifact) in expected.iter_mut().enumerate() {
        artifact.archive_url = Some(
            if idx == 0 {
                storage_files::PACKED_BATCH_START_URL
            } else {
                storage_files::PACKED_BATCH_FILE_URL
            }
            .into(),
        );
    }
    apply_with_telemetry(&fixture, &sandbox, manifest, &files)
        .await
        .unwrap();
    let calls = sandbox.storage_manifest_calls();
    assert_eq!(calls.len(), 1);
    let (json, _) = storage_files::split_input(&calls[0].manifest_json).unwrap();
    let batch: Manifest = serde_json::from_slice(json).unwrap();
    assert!(batch.storages.is_empty());
    assert_eq!(batch.artifacts, expected);
    assert_binary_calls(&sandbox, 3);
    fixture.shutdown().await;
}

#[tokio::test]
async fn mixed_decoded_batches_pack_to_the_exact_canonical_manifest_limit() {
    let fixture = DeliveryFixture::artifacts(1, 1, 604).await;
    let sandbox = MockSandbox::new("decoded-mixed-boundary");
    let (mut manifest, mut files) = fixture.prepare(&sandbox).await;
    let storage_mount = fixture.root.path().join("guest/storage-boundary");
    let mut storage = StorageEntry {
        template_guidance: None,
        mount_path: storage_mount.to_str().unwrap().into(),
        archive_url: Some("https://archive.invalid/storage?signature=".into()),
        cached: false,
        vas_storage_name: Some("boundary-storage".into()),
        vas_version_id: Some("v1".into()),
    };
    let compact_manifest = |mut storage: StorageEntry| {
        storage.archive_url = Some(storage_files::PACKED_BATCH_START_URL.into());
        let mut artifacts = manifest.artifacts.clone();
        artifacts[0].archive_url = Some(storage_files::PACKED_BATCH_FILE_URL.into());
        Manifest {
            archive_readiness: None,
            storages: vec![storage],
            artifacts,
            cleanup_paths: Vec::new(),
        }
    };
    let base_len = serde_json::to_vec(&compact_manifest(storage.clone()))
        .unwrap()
        .len();
    storage
        .vas_version_id
        .as_mut()
        .unwrap()
        .push_str(&"x".repeat(storage_files::MAX_MANIFEST_BYTES - base_len));
    assert_eq!(
        serde_json::to_vec(&compact_manifest(storage.clone()))
            .unwrap()
            .len(),
        storage_files::MAX_MANIFEST_BYTES
    );
    manifest.storages.push(storage);
    files.push((
        storage_mount.to_str().unwrap().into(),
        Arc::clone(&files[0].1),
    ));
    manifest.storages.push(StorageEntry {
        template_guidance: None,
        mount_path: fixture
            .root
            .path()
            .join("guest/ordinary")
            .to_str()
            .unwrap()
            .into(),
        archive_url: Some(format!("https://archive.invalid/{}", "o".repeat(70_000))),
        cached: false,
        vas_storage_name: Some("ordinary".into()),
        vas_version_id: Some("v1".into()),
    });

    apply_with_telemetry(&fixture, &sandbox, manifest, &files)
        .await
        .unwrap();
    let binary_calls = sandbox
        .storage_manifest_calls()
        .into_iter()
        .filter(|call| call.manifest_json.starts_with(storage_files::INPUT_MAGIC))
        .collect::<Vec<_>>();
    assert_eq!(binary_calls.len(), 1);
    let (json, _) = storage_files::split_input(&binary_calls[0].manifest_json).unwrap();
    assert_eq!(json.len(), storage_files::MAX_MANIFEST_BYTES);
    let batch: Manifest = serde_json::from_slice(json).unwrap();
    assert_eq!(batch.storages.len(), 1);
    assert_eq!(batch.artifacts.len(), 1);
    assert_binary_calls(&sandbox, 2);
    fixture.shutdown().await;
}

#[tokio::test]
async fn decoded_selection_keeps_the_aggregate_mount_budget_across_batches() {
    let mut fixture = DeliveryFixture::new(2, 2, 604).await;
    let first = fixture.manifest.storages[0].clone();
    let last = fixture.manifest.storages[1].clone();
    fixture.manifest.storages = (0..storage_files::MAX_MOUNTS)
        .map(|index| {
            let mut entry = first.clone();
            entry.mount_path = fixture
                .root
                .path()
                .join(format!("mount-{index:04}"))
                .to_str()
                .unwrap()
                .into();
            entry
        })
        .chain(std::iter::once(last.clone()))
        .collect();
    // The remaining mount must use its real archive when the logical plan has
    // exhausted the aggregate budget, even though it could fit another batch.
    let dir = fixture
        .config
        .home
        .storage_cache_dir(&last.name, &last.vas_version_id);
    std::fs::write(dir.join("archive.tar.gz"), archive_bytes()).unwrap();
    let sandbox = MockSandbox::new("decoded-mount-budget");
    let (manifest, files) = fixture.prepare(&sandbox).await;
    assert_eq!(files.len(), storage_files::MAX_MOUNTS);
    assert!(
        manifest
            .storages
            .last()
            .unwrap()
            .archive_url
            .as_ref()
            .unwrap()
            .starts_with("file://")
    );
    apply_with_telemetry(&fixture, &sandbox, manifest, &files)
        .await
        .unwrap();
    assert_binary_calls(&sandbox, storage_files::MAX_MOUNTS);
    fixture.shutdown().await;
}

#[tokio::test]
async fn decoded_selection_keeps_payload_framing_inside_the_aggregate_budget() {
    let archive = archive_with_content("file", &vec![b'a'; storage_files::MAX_FILE_BYTES]);
    let mut fixture = DeliveryFixture::with_archive(2, 2, 604, archive.clone()).await;
    let first = fixture.manifest.storages[0].clone();
    let last = fixture.manifest.storages[1].clone();
    let selected = storage_files::MAX_PAYLOAD_BYTES / storage_files::MAX_FILE_BYTES - 1;
    fixture.manifest.storages = (0..selected)
        .map(|index| {
            let mut entry = first.clone();
            entry.mount_path = fixture
                .root
                .path()
                .join(format!("payload-{index:04}"))
                .to_str()
                .unwrap()
                .into();
            entry
        })
        .chain(std::iter::once(last.clone()))
        .collect();
    let dir = fixture
        .config
        .home
        .storage_cache_dir(&last.name, &last.vas_version_id);
    std::fs::write(dir.join("archive.tar.gz"), archive).unwrap();
    let sandbox = MockSandbox::new("decoded-payload-budget");
    let (manifest, files) = fixture.prepare(&sandbox).await;
    assert_eq!(files.len(), selected);
    assert!(
        manifest
            .storages
            .last()
            .unwrap()
            .archive_url
            .as_ref()
            .unwrap()
            .starts_with("file://")
    );
    apply_with_telemetry(&fixture, &sandbox, manifest, &files)
        .await
        .unwrap();
    assert_binary_calls(&sandbox, selected);
    fixture.shutdown().await;
}

#[tokio::test]
async fn split_decoded_batches_clean_once_and_preserve_real_files_and_metadata() {
    let fixture = DeliveryFixture::new(3, 3, 35_000).await;
    let sandbox = MockSandbox::new("decoded-cleanup");
    let (mut manifest, files) = fixture.prepare(&sandbox).await;
    let guest_root = fixture.root.path().join("guest");
    let preserved = guest_root.join("preserved");
    std::fs::create_dir_all(&preserved).unwrap();
    std::fs::write(preserved.join("keep"), b"keep").unwrap();
    std::fs::write(guest_root.join("stale"), b"stale").unwrap();
    manifest
        .cleanup_paths
        .push(guest_root.to_str().unwrap().into());
    manifest.storages.push(StorageEntry {
        template_guidance: None,
        mount_path: preserved.to_str().unwrap().into(),
        archive_url: None,
        cached: true,
        vas_storage_name: Some("preserved".into()),
        vas_version_id: Some("v1".into()),
    });
    apply_with_telemetry(&fixture, &sandbox, manifest, &files)
        .await
        .unwrap();
    let calls = sandbox.storage_manifest_calls();
    assert_eq!(calls.len(), 2);
    assert!(
        !calls[0]
            .manifest_json
            .starts_with(storage_files::INPUT_MAGIC)
    );
    for call in calls {
        if call.manifest_json.starts_with(storage_files::INPUT_MAGIC) {
            let (json, _) = storage_files::split_input(&call.manifest_json).unwrap();
            let batch: Manifest = serde_json::from_slice(json).unwrap();
            assert!(batch.cleanup_paths.is_empty());
            assert!(guest_storage_apply::run_storage_files_bytes(
                &call.manifest_json
            ));
        } else {
            assert!(guest_storage_apply::run_manifest_bytes(&call.manifest_json));
        }
    }
    assert!(!guest_root.join("stale").exists());
    assert_eq!(std::fs::read(preserved.join("keep")).unwrap(), b"keep");
    for (mount, _) in &files {
        let path = std::path::Path::new(mount).join("file");
        assert_eq!(std::fs::read(&path).unwrap(), b"content");
        let metadata = std::fs::metadata(path).unwrap();
        assert_eq!(metadata.permissions().mode() & 0o777, 0o755);
        assert_eq!(metadata.mtime(), 1234);
    }
    assert_binary_calls(&sandbox, 3);
    fixture.shutdown().await;
}

#[tokio::test]
async fn packed_decoded_batches_create_directories_for_later_mounts_after_artifact_repair() {
    let mut fixture = DeliveryFixture::with_archive(
        2,
        2,
        35_000,
        archive_with_content("nested/index.txt", b"content"),
    )
    .await;
    let workspace = fixture.root.path().join("workspace");
    let alias = fixture.root.path().join("workspace-alias");
    std::fs::create_dir(&workspace).unwrap();
    std::os::unix::fs::symlink(&workspace, &alias).unwrap();
    let bundle = workspace.join("bundle");
    let first_mount = bundle.join("generated");
    let second_mount = bundle.join("published/documents");
    fixture.manifest.storages[0].mount_path = first_mount.to_str().unwrap().into();
    fixture.manifest.storages[1].mount_path = second_mount.to_str().unwrap().into();

    let archive_path = fixture.root.path().join("bundle.tar.gz");
    let gzip = flate2::write::GzEncoder::new(
        std::fs::File::create(&archive_path).unwrap(),
        flate2::Compression::none(),
    );
    let mut archive = tar::Builder::new(gzip);
    let mut header = tar::Header::new_gnu();
    header.set_entry_type(tar::EntryType::Symlink);
    header.set_size(0);
    header.set_mode(0o755);
    archive
        .append_link(&mut header, "published", "generated/nested")
        .unwrap();
    archive.into_inner().unwrap().finish().unwrap();

    let sandbox = MockSandbox::new("packed-aliased-mounts");
    let (mut manifest, files) = fixture.prepare(&sandbox).await;
    manifest
        .cleanup_paths
        .extend(files.iter().map(|(mount, _)| mount.clone()));
    manifest.artifacts.push(ArtifactEntry {
        mount_path: alias.join("bundle").to_str().unwrap().into(),
        archive_url: Some(format!("file://{}", archive_path.display())),
        empty: false,
        cached: true,
        vas_storage_name: Some("bundle-to-repair".into()),
        vas_storage_id: Some("id".into()),
        vas_version_id: Some("v1".into()),
        missing_root_policy: None,
    });
    apply_with_telemetry(&fixture, &sandbox, manifest, &files)
        .await
        .unwrap();
    let calls = sandbox.storage_manifest_calls();
    let [ordinary, packed] = calls.as_slice() else {
        panic!("expected an ordinary repair and one packed decoded input");
    };
    assert!(guest_storage_apply::run_manifest_bytes(
        &ordinary.manifest_json
    ));
    assert!(bundle.join("published").is_symlink());
    assert!(!second_mount.exists());
    assert!(guest_storage_apply::run_storage_files_bytes(
        &packed.manifest_json
    ));
    for mount in [first_mount, second_mount] {
        assert_eq!(
            std::fs::read(mount.join("nested/index.txt")).unwrap(),
            b"content"
        );
    }
    fixture.shutdown().await;
}

#[tokio::test]
async fn split_decoded_delivery_stops_after_the_first_failed_helper() {
    for failed_batch in 0..3 {
        let fixture = DeliveryFixture::new(3, 3, 604).await;
        let sandbox = MockSandbox::new("decoded-failure");
        let (mut manifest, files) = fixture.prepare(&sandbox).await;
        pad_versions_for_split(&mut manifest);
        for _ in 0..failed_batch {
            sandbox.push_exec_result(Ok(ExecResult::new(0, Vec::new(), Vec::new())));
        }
        sandbox.push_exec_result(Ok(ExecResult::new(
            1,
            Vec::new(),
            b"materialization failed".to_vec(),
        )));
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let error =
            download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
                .await
                .unwrap_err();
        assert!(error.to_string().contains("storage download failed"));
        assert_eq!(sandbox.storage_manifest_calls().len(), failed_batch + 1);
        let batches = telemetry
            .pending_ops_with_outcome_snapshot()
            .into_iter()
            .filter(|(action, _, _, _)| action == "runner_storage_manifest_batch_apply")
            .collect::<Vec<_>>();
        assert_eq!(batches.len(), failed_batch + 1);
        assert!(!batches.last().unwrap().1);
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn split_delivery_rejects_cross_batch_ownership_conflicts_before_guest_work() {
    let fixture = DeliveryFixture::new(2, 2, 35_000).await;
    for conflict in ["ordinary", "reused", "artifact", "duplicate"] {
        let sandbox = MockSandbox::new("decoded-conflict");
        let (mut manifest, files) = fixture.prepare(&sandbox).await;
        let mount = format!("{}/child", files[0].0);
        match conflict {
            "artifact" => {
                manifest
                    .artifacts
                    .push(guest_contracts::storage_manifest::ArtifactEntry {
                        mount_path: mount,
                        archive_url: None,
                        empty: true,
                        cached: false,
                        vas_storage_name: None,
                        vas_storage_id: None,
                        vas_version_id: None,
                        missing_root_policy: None,
                    })
            }
            "duplicate" => manifest.storages.push(manifest.storages[0].clone()),
            _ => manifest.storages.push(StorageEntry {
                template_guidance: None,
                mount_path: mount,
                archive_url: (conflict != "reused")
                    .then(|| "https://archive.invalid/source".into()),
                cached: conflict == "reused",
                vas_storage_name: None,
                vas_version_id: None,
            }),
        }
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let error =
            download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
                .await
                .unwrap_err();
        assert!(error.to_string().contains("storage files bindings"));
        assert!(sandbox.storage_manifest_calls().is_empty());
        assert!(sandbox.write_file_calls().is_empty());
        let observations = telemetry.pending_ops_with_outcome_snapshot();
        assert!(observations.iter().any(|(action, success, _, _)| {
            action == "runner_storage_manifest_batch_prepare" && !success
        }));
        assert!(
            observations
                .iter()
                .all(|(action, _, _, _)| action != "runner_storage_manifest_batch_apply")
        );
    }
    fixture.shutdown().await;
}

#[tokio::test]
async fn oversized_ordinary_manifest_keeps_file_transport_before_decoded_batches() {
    let fixture = DeliveryFixture::new(1, 1, 604).await;
    let sandbox = MockSandbox::new("decoded-large-ordinary");
    let (mut manifest, files) = fixture.prepare(&sandbox).await;
    manifest.storages.push(StorageEntry {
        template_guidance: None,
        mount_path: fixture
            .root
            .path()
            .join("ordinary")
            .to_str()
            .unwrap()
            .into(),
        archive_url: Some(format!("https://archive.invalid/{}", "x".repeat(70_000))),
        cached: false,
        vas_storage_name: None,
        vas_version_id: None,
    });
    let context = minimal_context();
    let mut telemetry = test_telemetry(&fixture.config, &context);
    download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
        .await
        .unwrap();
    let observations = telemetry.pending_ops_with_outcome_snapshot();
    assert!(observations.iter().any(|(action, success, outcome, _)| {
        action == "runner_storage_manifest_batch_count"
            && *success
            && outcome.as_deref() == Some("two")
    }));
    let batches = observations
        .iter()
        .filter(|(action, _, _, _)| action == "runner_storage_manifest_batch_apply")
        .collect::<Vec<_>>();
    assert_eq!(batches.len(), 2);
    assert_eq!(batches[0].2.as_deref(), Some("fallback_first"));
    assert_eq!(batches[0].3.as_deref(), Some("over_64_kib"));
    assert_eq!(batches[1].2.as_deref(), Some("dedicated_last"));
    assert_eq!(batches[1].3.as_deref(), Some("at_most_4_kib"));
    let writes = sandbox.write_file_calls();
    assert_eq!(writes.len(), 1);
    assert_eq!(writes[0].path, STORAGE_MANIFEST_PATH);
    let ordinary: Manifest = serde_json::from_slice(&writes[0].content).unwrap();
    assert_eq!(ordinary.storages.len(), 1);
    assert!(ordinary.storages[0].mount_path.ends_with("ordinary"));
    assert_eq!(sandbox.exec_calls().len(), 2);
    assert_binary_calls(&sandbox, 1);
    fixture.shutdown().await;
}

#[tokio::test]
async fn decoded_entry_admission_obeys_exact_canonical_json_boundary() {
    for extra in [0, 1] {
        let mut fixture = DeliveryFixture::new(2, 2, 604).await;
        let entry = &mut fixture.manifest.storages[0];
        entry.mount_path = fixture
            .root
            .path()
            .join("guest/escaped-\"-\\-文件")
            .to_str()
            .unwrap()
            .into();
        let single = StorageManifest {
            storages: vec![entry.clone()],
            artifacts: Vec::new(),
        };
        let single_wire = build_storage_plan(&single, None)
            .unwrap()
            .into_guest_manifest();
        let original_bytes = serde_json::to_vec(&single_wire).unwrap().len();
        entry
            .archive_url
            .push_str(&"x".repeat(storage_files::MAX_MANIFEST_BYTES + extra - original_bytes));
        // The oversized entry retains its legitimate archive fallback.
        let archive_dir = fixture
            .config
            .home
            .storage_cache_dir(&entry.name, &entry.vas_version_id);
        std::fs::write(archive_dir.join("archive.tar.gz"), archive_bytes()).unwrap();
        let sandbox = MockSandbox::new("decoded-boundary");
        let (manifest, files) = fixture.prepare(&sandbox).await;
        assert_eq!(files.len(), 2 - extra);
        apply_with_telemetry(&fixture, &sandbox, manifest, &files)
            .await
            .unwrap();
        assert_binary_calls(&sandbox, 2 - extra);
        if extra == 0 {
            let calls = sandbox.storage_manifest_calls();
            assert_eq!(calls.len(), 1);
        }
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn high_fanout_archive_hits_warm_decoded_files_only_after_agent_spawn() {
    let DeliveryFixture {
        root,
        config,
        manifest,
    } = DeliveryFixture::new(64, 63, 604).await;
    let last = manifest.storages.last().unwrap().clone();
    let cache = config.decoded_cache.clone();
    let background = config.background_fill.clone();
    let overrides = Arc::new(MockSandboxOverrides::new());
    let gate = MockLifecycleGate::new();
    overrides.set_start_process_lifecycle_gate(gate.clone());
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let mut context = minimal_context();
    context.storage_manifest = Some(manifest);
    let run = spawn_run_in_sandbox_test(
        sandbox,
        context,
        config,
        tokio_util::sync::CancellationToken::new(),
    );
    gate.wait_entered(1, RUN_IN_SANDBOX_TEST_TIMEOUT)
        .await
        .unwrap();
    let before_spawn = cache
        .get_ready(&last.name, &last.vas_version_id)
        .await
        .unwrap();
    gate.release_one();
    let outcome = tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, run)
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, background.wait_idle_for_test())
        .await
        .unwrap();
    let after_spawn = cache
        .get_ready(&last.name, &last.vas_version_id)
        .await
        .unwrap();
    background.shutdown().await;
    cache.shutdown().await;
    assert!(outcome.failure.is_none());
    assert!(before_spawn.is_none());
    assert_eq!(after_spawn.unwrap().files[0].content, b"content");
    assert_eq!(overrides.start_agent_process_calls().len(), 1);
    drop(root);
}

#[tokio::test]
async fn decoded_batch_failure_prevents_agent_spawn() {
    let fixture = DeliveryFixture::new(4, 3, 35_000).await;
    let overrides = Arc::new(MockSandboxOverrides::new());
    overrides.push_storage_manifest_result(Ok(ExecResult::new(0, Vec::new(), Vec::new())));
    let mut failed = ExecResult::new(1, Vec::new(), b"second batch failed".to_vec());
    failed.guest_duration_ms = Some(0);
    overrides.push_storage_manifest_result(Ok(failed));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let mut context = minimal_context();
    context.storage_manifest = Some(fixture.manifest.clone());
    let mut telemetry = test_telemetry(&fixture.config, &context);
    let result = crate::executor::agent_run::run_in_sandbox(
        sandbox.as_ref(),
        &context,
        &fixture.config,
        crate::executor::agent_run::RunStart {
            sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
            restore_guest_state: false,
            reuse_result: runner_types::types::SandboxReuseResult::PoolMiss,
            home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
            prev_storage: None,
        },
        &mut telemetry,
        crate::executor::agent_run::RunControls::new(
            tokio_util::sync::CancellationToken::new(),
            None,
        ),
    )
    .await;
    let Err(error) = result else {
        panic!("failed decoded batch must fail the run before agent spawn");
    };
    assert!(error.to_string().contains("storage download failed"));
    assert_eq!(overrides.storage_manifest_calls().len(), 2);
    assert!(overrides.start_agent_process_calls().is_empty());
    let batches = telemetry.pending_storage_batch_payloads();
    assert_eq!(batches.len(), 2);
    assert_eq!(batches[1]["success"], false);
    assert_eq!(batches[1]["storage_batch_guest_duration_ms"], 0);
    assert_eq!(batches[1]["storage_batch_timing"], "paired");
    fixture.shutdown().await;
}

#[tokio::test]
async fn cancelling_during_a_decoded_batch_prevents_later_batches_and_spawn() {
    let DeliveryFixture {
        root,
        config,
        mut manifest,
    } = DeliveryFixture::new(36, 36, 604).await;
    // Independent long mount paths still need three batches after URL compaction.
    let suffix = format!("/{}", "d".repeat(200)).repeat(19);
    for (index, storage) in manifest.storages.iter_mut().enumerate() {
        storage.mount_path = format!("/mnt/storage-{index}{suffix}");
    }
    let cache = config.decoded_cache.clone();
    let background = config.background_fill.clone();
    let overrides = Arc::new(MockSandboxOverrides::new());
    let gate = MockLifecycleGate::new();
    overrides.set_storage_manifest_lifecycle_gate(gate.clone());
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let mut context = minimal_context();
    context.storage_manifest = Some(manifest);
    let cancel = tokio_util::sync::CancellationToken::new();
    let run = spawn_run_in_sandbox_test(sandbox, context, config, cancel.clone());
    gate.wait_entered(1, RUN_IN_SANDBOX_TEST_TIMEOUT)
        .await
        .unwrap();
    gate.release_one();
    gate.wait_entered(2, RUN_IN_SANDBOX_TEST_TIMEOUT)
        .await
        .unwrap();
    cancel.cancel();
    let result = tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, run)
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert_eq!(result.failure.unwrap().error, "cancelled by user");
    assert_eq!(overrides.storage_manifest_calls().len(), 2);
    assert!(overrides.start_agent_process_calls().is_empty());
    background.shutdown().await;
    cache.shutdown().await;
    drop(root);
}

#[tokio::test]
async fn fresh_single_mixed_and_ordered_pair_inline_decline_and_cancel_cleanly() {
    use std::sync::atomic::AtomicBool;
    use std::time::Duration;

    use super::super::storage::download_storages_with_files_until_cancelled;
    use crate::error::RunnerError;
    use crate::storage_cache::{
        GuestApplication, PreparedStorage, populate_cache_for_guest, prepare_fresh_archive_delivery,
    };
    use guest_contracts::storage_files::inline_archives;
    use httpmock::Method::GET;
    use httpmock::MockServer;
    use runner_types::storage_fingerprints::StorageFingerprints;

    let fresh_archive = vec![0x5Au8; 96 * 1024];
    let fresh_storage_archive = vec![0x3Cu8; 80 * 1024];

    for (partitioned, exit_code, cancel_mode) in [
        (false, 0, "none"),
        (false, inline_archives::STAGING_REQUIRED_EXIT_CODE, "none"),
        (false, 0, "before_apply"),
        (
            false,
            inline_archives::STAGING_REQUIRED_EXIT_CODE,
            "during_decline",
        ),
        (true, 0, "none"),
        (true, inline_archives::STAGING_REQUIRED_EXIT_CODE, "none"),
        (
            true,
            inline_archives::STAGING_REQUIRED_EXIT_CODE,
            "during_decline",
        ),
    ] {
        let mut fixture = DeliveryFixture::new(2, 1, 604).await;
        fixture.manifest.storages[0].mount_path = "/home/user/fresh-mixed-decoded".into();
        let source = fixture.manifest.storages.pop().unwrap();
        let server = MockServer::start_async().await;
        let get_artifact = server
            .mock_async(|when, then| {
                when.method(GET).path("/fresh-artifact.tar.gz");
                then.status(200).body(fresh_archive.clone());
            })
            .await;
        let get_storage = server
            .mock_async(|when, then| {
                when.method(GET).path("/fresh-storage.tar.gz");
                then.status(200).body(fresh_storage_archive.clone());
            })
            .await;
        let mut fresh_storage = api_storage(
            &format!("{}-fresh-storage", source.vas_storage_name),
            "/home/user/fresh-mixed-storage",
            &source.vas_version_id,
            &server.url("/fresh-storage.tar.gz"),
        );
        fresh_storage.archive_size = Some(fresh_storage_archive.len() as u64);
        fixture.manifest.storages.push(fresh_storage);

        let fresh_name = format!("{}-fresh", source.vas_storage_name);
        let mut artifact = api_artifact(
            &fresh_name,
            "/home/user/fresh-mixed-artifact",
            "fresh-artifact-id",
            &source.vas_version_id,
            &server.url("/fresh-artifact.tar.gz"),
        );
        artifact.archive_size = Some(fresh_archive.len() as u64);
        fixture.manifest.artifacts.push(artifact);

        let mut plan =
            build_storage_plan(&fixture.manifest, Some(&StorageFingerprints::default())).unwrap();
        assert!(plan.can_retain_home_archives());
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let delivery = prepare_fresh_archive_delivery(
            &mut plan,
            &fixture.config.home,
            &fixture.config.fresh_archive_delivery,
            &tokio_util::sync::CancellationToken::new(),
            &mut telemetry,
            Some(&fixture.config.decoded_cache),
        )
        .await
        .unwrap();
        let mut prepared = PreparedStorage { plan, delivery };
        let overrides = Arc::new(MockSandboxOverrides::new());
        if cancel_mode != "before_apply" {
            overrides.push_storage_manifest_result(Ok(ExecResult::new(
                exit_code,
                Vec::new(),
                Vec::new(),
            )));
        }
        let gate = (cancel_mode == "during_decline").then(MockLifecycleGate::new);
        if let Some(gate) = &gate {
            overrides.set_storage_manifest_lifecycle_gate(gate.clone());
        }
        let sandbox = MockSandbox::with_overrides("fresh-mixed-inline", overrides);
        let (send, receive) = tokio::sync::oneshot::channel();
        let application = GuestApplication::new(
            send,
            fixture.root.path().join("runtime"),
            "fresh-mixed-inline".into(),
            Duration::from_secs(5),
            Arc::new(AtomicBool::new(false)),
        )
        .unwrap()
        .with_fresh_archive_inlining();
        let deferred = populate_cache_for_guest(
            &mut prepared,
            &sandbox,
            &fixture.config.home,
            &mut telemetry,
            &fixture.config.decoded_cache,
            application,
        )
        .await
        .unwrap();
        drop(deferred);
        get_artifact.assert_calls_async(1).await;
        get_storage.assert_calls_async(1).await;

        let mut input = receive.await.unwrap();
        assert_eq!(input.pending_archives.fresh_source_count(), 2);
        assert!(sandbox.write_files_calls().is_empty());
        if partitioned {
            input.initial.manifest.storages[0]
                .vas_version_id
                .as_mut()
                .unwrap()
                .push_str(&"d".repeat(60_000));
            input.initial.manifest.artifacts[0]
                .vas_version_id
                .as_mut()
                .unwrap()
                .push_str(&"f".repeat(6_000));
        }

        let cancel = tokio_util::sync::CancellationToken::new();
        if cancel_mode == "before_apply" {
            cancel.cancel();
        }
        let result = if let Some(gate) = gate {
            let (result, ()) = tokio::join!(
                download_storages_with_files_until_cancelled(
                    &sandbox,
                    &context,
                    input.initial.manifest,
                    &input.initial.files,
                    &mut telemetry,
                    &cancel,
                    input.pending_archives,
                ),
                async {
                    gate.wait_entered(1, Duration::from_secs(5)).await.unwrap();
                    cancel.cancel();
                    gate.release_one();
                }
            );
            result
        } else {
            download_storages_with_files_until_cancelled(
                &sandbox,
                &context,
                input.initial.manifest,
                &input.initial.files,
                &mut telemetry,
                &cancel,
                input.pending_archives,
            )
            .await
        };

        let ops = telemetry.pending_ops_snapshot();
        let count_op = |target: &str| {
            ops.iter()
                .filter(|(action, success, _)| action == target && *success)
                .count()
        };
        let calls = sandbox.storage_manifest_calls();
        let declined = exit_code == inline_archives::STAGING_REQUIRED_EXIT_CODE;
        match cancel_mode {
            "before_apply" => {
                assert!(matches!(result, Err(RunnerError::Cancelled)));
                assert!(calls.is_empty());
                assert!(sandbox.write_files_calls().is_empty());
                assert_eq!(count_op("storage_cache_fresh_delivery_inlined"), 0);
                assert_eq!(count_op("storage_cache_fresh_delivery_staged"), 0);
            }
            "during_decline" => {
                assert!(matches!(result, Err(RunnerError::Cancelled)));
                assert_eq!(calls.len(), 1);
                assert!(sandbox.write_files_calls().is_empty());
                assert_eq!(count_op("runner_storage_mixed_inline_declined"), 1);
                assert_eq!(count_op("storage_cache_fresh_delivery_inlined"), 0);
                assert_eq!(count_op("storage_cache_fresh_delivery_staged"), 0);
            }
            _ => {
                result.unwrap();
                let (_, payload0) = storage_files::split_input(&calls[0].manifest_json).unwrap();
                let (archives, decoded_files) = if partitioned {
                    let ordered = inline_archives::split_ordered_payload(payload0)
                        .unwrap()
                        .expect("partitioned fresh + decoded uses ORDERED_TAG");
                    (ordered.archives, ordered.decoded_files)
                } else {
                    let mixed = inline_archives::split_mixed_payload(payload0)
                        .unwrap()
                        .expect("single fresh + decoded uses MIXED_TAG");
                    (mixed.archives, mixed.decoded_files)
                };
                let mut decoded_sources = inline_archives::decode(archives)
                    .unwrap()
                    .into_values()
                    .collect::<Vec<_>>();
                decoded_sources.sort_by_key(|bytes| bytes.len());
                assert_eq!(
                    decoded_sources,
                    [fresh_storage_archive.as_slice(), fresh_archive.as_slice()]
                );
                assert_eq!(
                    storage_files::decode(decoded_files).unwrap()[0].mount_path,
                    "/home/user/fresh-mixed-decoded"
                );
                if declined {
                    assert_eq!(calls.len(), if partitioned { 3 } else { 2 });
                    assert_eq!(sandbox.write_files_calls().len(), 1);
                    assert_eq!(sandbox.write_files_calls()[0].files.len(), 2);
                    assert_eq!(count_op("runner_storage_mixed_inline_declined"), 1);
                    assert_eq!(count_op("storage_cache_fresh_delivery_staged"), 2);
                    assert_eq!(count_op("storage_cache_fresh_delivery_inlined"), 0);
                } else {
                    assert_eq!(calls.len(), 1);
                    assert!(sandbox.write_files_calls().is_empty());
                    assert_eq!(count_op("storage_cache_fresh_delivery_inlined"), 2);
                    assert_eq!(count_op("storage_cache_fresh_delivery_staged"), 0);
                    assert_eq!(
                        count_op("runner_storage_manifest_ordered_pair"),
                        usize::from(partitioned)
                    );
                }
            }
        }
        fixture.shutdown().await;
        fixture.config.fresh_archive_delivery.shutdown().await;
    }
}

#[tokio::test]
async fn combined_warm_and_fresh_inline_delivery_records_both_telemetry_metrics() {
    use std::sync::atomic::AtomicBool;
    use std::time::Duration;

    use super::super::storage::download_storages_with_files_until_cancelled;
    use crate::storage_cache::{
        GuestApplication, PreparedStorage, populate_cache_for_guest, prepare_fresh_archive_delivery,
    };
    use guest_contracts::storage_files::inline_archives;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    let warm_archive = vec![0x22u8; 64 * 1024];
    let fresh_archive = vec![0x44u8; 4 * 1024];

    for exit_code in [0, inline_archives::STAGING_REQUIRED_EXIT_CODE] {
        let mut fixture = DeliveryFixture::new(1, 0, 604).await;
        fixture.manifest.storages[0].mount_path = "/home/user/combined-warm".into();
        fixture.manifest.storages[0].archive_size = Some(warm_archive.len() as u64);
        let warm_dir = fixture.config.home.storage_cache_dir(
            &fixture.manifest.storages[0].vas_storage_name,
            &fixture.manifest.storages[0].vas_version_id,
        );
        std::fs::write(warm_dir.join("archive.tar.gz"), &warm_archive).unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let body = fresh_archive.clone();
        let (closed_tx, closed_rx) = tokio::sync::oneshot::channel();
        let server_task = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            let mut req = Vec::new();
            let mut chunk = [0u8; 512];
            while !req.windows(4).any(|w| w == b"\r\n\r\n") {
                let n = stream.read(&mut chunk).await.unwrap();
                if n == 0 {
                    break;
                }
                req.extend_from_slice(&chunk[..n]);
            }
            let header = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                body.len()
            );
            stream.write_all(header.as_bytes()).await.unwrap();
            stream.write_all(&body).await.unwrap();
            stream.flush().await.unwrap();
            // Wait until the Runner client finishes reading the body and drops the socket.
            let mut eof = [0u8; 1];
            let _ = stream.read(&mut eof).await;
            let _ = closed_tx.send(());
        });

        let mut fresh_storage = api_storage(
            "combined-fresh",
            "/home/user/combined-fresh",
            "v1",
            &format!("http://{addr}/fresh.tar.gz"),
        );
        fresh_storage.archive_size = Some(fresh_archive.len() as u64);
        fixture.manifest.storages.push(fresh_storage);

        let mut plan = build_storage_plan(&fixture.manifest, None).unwrap();
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let delivery = prepare_fresh_archive_delivery(
            &mut plan,
            &fixture.config.home,
            &fixture.config.fresh_archive_delivery,
            &tokio_util::sync::CancellationToken::new(),
            &mut telemetry,
            Some(&fixture.config.decoded_cache),
        )
        .await
        .unwrap();
        tokio::time::timeout(Duration::from_secs(5), closed_rx)
            .await
            .unwrap()
            .unwrap();
        server_task.await.unwrap();
        tokio::time::timeout(
            Duration::from_secs(5),
            fixture
                .config
                .fresh_archive_delivery
                .wait_http_idle_for_test(),
        )
        .await
        .expect("HTTP fetch must release permit before apply_wait");

        let mut prepared = PreparedStorage { plan, delivery };
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.push_storage_manifest_result(Ok(ExecResult::new(
            exit_code,
            Vec::new(),
            Vec::new(),
        )));
        let sandbox = MockSandbox::with_overrides("combined-warm-fresh-inline", overrides);
        let (send, receive) = tokio::sync::oneshot::channel();
        let application = GuestApplication::new(
            send,
            fixture.root.path().join("runtime"),
            "combined-warm-fresh-inline".into(),
            Duration::from_secs(5),
            Arc::new(AtomicBool::new(false)),
        )
        .unwrap()
        .with_blank_startup();
        let deferred = populate_cache_for_guest(
            &mut prepared,
            &sandbox,
            &fixture.config.home,
            &mut telemetry,
            &fixture.config.decoded_cache,
            application,
        )
        .await
        .unwrap();
        drop(deferred);

        let mut input = receive.await.unwrap();
        assert!(input.initial.manifest.archive_readiness.is_none());
        assert_eq!(input.pending_archives.source_count(), 2);
        assert_eq!(input.pending_archives.fresh_source_count(), 1);
        assert!(sandbox.write_files_calls().is_empty());
        if exit_code == inline_archives::STAGING_REQUIRED_EXIT_CODE {
            input.initial.manifest.cleanup_paths.extend([
                "/home/user/combined-warm".into(),
                "/home/user/combined-fresh".into(),
            ]);
        }

        download_storages_with_files_until_cancelled(
            &sandbox,
            &context,
            input.initial.manifest,
            &input.initial.files,
            &mut telemetry,
            &tokio_util::sync::CancellationToken::new(),
            input.pending_archives,
        )
        .await
        .unwrap();

        let ops = telemetry.pending_ops_snapshot();
        let count_op = |target: &str| {
            ops.iter()
                .filter(|(action, success, _)| action == target && *success)
                .count()
        };
        let calls = sandbox.storage_manifest_calls();
        let (_, payload0) = storage_files::split_input(&calls[0].manifest_json).unwrap();
        assert!(inline_archives::is_archive_payload(payload0));
        let mut decoded_sources = inline_archives::decode(payload0)
            .unwrap()
            .into_values()
            .collect::<Vec<_>>();
        decoded_sources.sort_by_key(|bytes| bytes.len());
        assert_eq!(
            decoded_sources,
            [fresh_archive.as_slice(), warm_archive.as_slice()]
        );

        if exit_code == inline_archives::STAGING_REQUIRED_EXIT_CODE {
            assert_eq!(calls.len(), 2);
            assert_eq!(sandbox.write_files_calls().len(), 1);
            assert_eq!(sandbox.write_files_calls()[0].files.len(), 2);
            assert_eq!(count_op("runner_storage_mixed_inline_declined"), 1);
            assert_eq!(count_op("storage_cache_fresh_delivery_staged"), 1);
            assert_eq!(count_op("storage_cache_fresh_delivery_inlined"), 0);
            assert_eq!(count_op("storage_cache_warm_archives_inlined"), 0);
        } else {
            assert_eq!(calls.len(), 1);
            assert!(sandbox.write_files_calls().is_empty());
            assert_eq!(count_op("storage_cache_fresh_delivery_inlined"), 1);
            assert_eq!(count_op("storage_cache_warm_archives_inlined"), 1);
            assert_eq!(count_op("storage_cache_fresh_delivery_staged"), 0);
        }

        fixture.shutdown().await;
        fixture.config.fresh_archive_delivery.shutdown().await;
    }
}
