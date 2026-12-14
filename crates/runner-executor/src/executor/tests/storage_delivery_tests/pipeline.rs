use std::path::Path;
use std::sync::Mutex;
use std::time::Duration;

use async_trait::async_trait;
use guest_contracts::storage_files::inline_archives;
use runner_types::storage_fingerprints::StorageFingerprints;
use sandbox::{
    AgentInstructionsRequest, CopyFileOptions, CopyFileResult, ExecRequest, ExecResult,
    ExecTermination, GuestAgentProcessHandle, GuestProcessHandle, GuestStateRestoreRequest,
    ProcessExit, Sandbox, StartAgentProcessRequest, StartProcessRequest,
    StorageManifestGatedPipelineResult, StorageManifestPipelineGate,
    StorageManifestPipelineOutcome, StorageManifestRequest, StorageManifestTiming, WriteFileEntry,
};

use super::super::super::storage::{
    download_prepared_storage, download_storages_sequential,
    download_storages_with_files_until_cancelled,
};
use super::*;
use crate::error::RunnerError;
use crate::storage_cache::{
    GuestStorageBatch, GuestStorageInput, PendingGuestArchives,
    populate_cache_retaining_warm_archives,
};

struct PipelineRecordingSandbox {
    inner: MockSandbox,
    single_calls: Mutex<Vec<usize>>,
    pipeline_calls: Mutex<Vec<usize>>,
    pipeline_concurrency_flags: Mutex<Vec<Vec<bool>>>,
    gated_pipeline_calls: Mutex<Vec<(usize, Option<usize>)>>,
    gated_pipeline_concurrency_flags: Mutex<Vec<Vec<bool>>>,
}

impl PipelineRecordingSandbox {
    fn new(inner: MockSandbox) -> Self {
        Self {
            inner,
            single_calls: Mutex::new(Vec::new()),
            pipeline_calls: Mutex::new(Vec::new()),
            pipeline_concurrency_flags: Mutex::new(Vec::new()),
            gated_pipeline_calls: Mutex::new(Vec::new()),
            gated_pipeline_concurrency_flags: Mutex::new(Vec::new()),
        }
    }

    fn single_calls(&self) -> Vec<usize> {
        self.single_calls.lock().unwrap().clone()
    }

    fn pipeline_calls(&self) -> Vec<usize> {
        self.pipeline_calls.lock().unwrap().clone()
    }

    fn pipeline_concurrency_flags(&self) -> Vec<Vec<bool>> {
        self.pipeline_concurrency_flags.lock().unwrap().clone()
    }

    fn gated_pipeline_calls(&self) -> Vec<(usize, Option<usize>)> {
        self.gated_pipeline_calls.lock().unwrap().clone()
    }

    fn gated_pipeline_concurrency_flags(&self) -> Vec<Vec<bool>> {
        self.gated_pipeline_concurrency_flags
            .lock()
            .unwrap()
            .clone()
    }
}

#[async_trait]
impl Sandbox for PipelineRecordingSandbox {
    fn id(&self) -> &str {
        self.inner.id()
    }

    fn source_ip(&self) -> &str {
        self.inner.source_ip()
    }

    async fn start(&mut self) -> sandbox::Result<()> {
        self.inner.start().await
    }

    async fn stop(&mut self) -> sandbox::Result<()> {
        self.inner.stop().await
    }

    async fn kill(&mut self) -> sandbox::Result<()> {
        self.inner.kill().await
    }

    async fn exec(&self, request: &ExecRequest<'_>) -> sandbox::Result<ExecResult> {
        self.inner.exec(request).await
    }

    async fn apply_storage_manifest(
        &self,
        request: &StorageManifestRequest<'_>,
    ) -> sandbox::Result<ExecResult> {
        self.inner.apply_storage_manifest(request).await
    }

    async fn apply_storage_manifest_with_timing(
        &self,
        request: &StorageManifestRequest<'_>,
        timing: &mut StorageManifestTiming,
    ) -> sandbox::Result<ExecResult> {
        *timing = StorageManifestTiming::default();
        self.single_calls.lock().unwrap().push(1);
        let mut result = self.inner.apply_storage_manifest(request).await?;
        result.guest_duration_ms = Some(0);
        Ok(result)
    }

    async fn apply_storage_manifest_pipeline_with_timing(
        &self,
        requests: &[StorageManifestRequest<'_>],
        timings: &mut [StorageManifestTiming],
    ) -> Vec<StorageManifestPipelineOutcome> {
        self.pipeline_calls.lock().unwrap().push(requests.len());
        self.pipeline_concurrency_flags.lock().unwrap().push(
            requests
                .iter()
                .map(|req| req.allow_concurrent_with_predecessor)
                .collect(),
        );
        let mut outcomes = Vec::with_capacity(requests.len());
        for (idx, request) in requests.iter().enumerate() {
            if let Some(timing) = timings.get_mut(idx) {
                *timing = StorageManifestTiming::default();
                timing.request.guest.request_ownership_us = Some(25);
                timing.request.guest.worker_wait_us = Some(if idx == 0 { 40 } else { 4_200 });
                timing.request.guest.response_prepare_us = Some(30);
            }
            let result = self
                .inner
                .apply_storage_manifest(request)
                .await
                .map(|mut exec| {
                    exec.guest_duration_ms = Some(12);
                    exec
                });
            let keep_going = matches!(
                &result,
                Ok(exec) if exec.termination == ExecTermination::Exited { exit_code: 0 }
            );
            outcomes.push(StorageManifestPipelineOutcome {
                result,
                duration: Duration::from_millis(20),
            });
            if !keep_going {
                break;
            }
        }
        outcomes
    }

    async fn apply_storage_manifest_gated_pipeline_with_timing(
        &self,
        requests: &[StorageManifestRequest<'_>],
        gate: Option<StorageManifestPipelineGate>,
        timings: &mut [StorageManifestTiming],
    ) -> StorageManifestGatedPipelineResult {
        self.gated_pipeline_calls
            .lock()
            .unwrap()
            .push((requests.len(), gate.as_ref().map(|g| g.batch_index)));
        self.gated_pipeline_concurrency_flags.lock().unwrap().push(
            requests
                .iter()
                .map(|req| req.allow_concurrent_with_predecessor)
                .collect(),
        );
        self.inner
            .apply_storage_manifest_gated_pipeline_with_timing(requests, gate, timings)
            .await
    }

    async fn run_agent_instructions(
        &self,
        request: &AgentInstructionsRequest<'_>,
    ) -> sandbox::Result<ExecResult> {
        self.inner.run_agent_instructions(request).await
    }

    async fn restore_guest_state(
        &self,
        request: &GuestStateRestoreRequest<'_>,
    ) -> sandbox::Result<ExecResult> {
        self.inner.restore_guest_state(request).await
    }

    async fn read_file(&self, path: &str, max_bytes: u64) -> sandbox::Result<Option<Vec<u8>>> {
        self.inner.read_file(path, max_bytes).await
    }

    async fn copy_file(
        &self,
        path: &str,
        host_path: &Path,
        options: CopyFileOptions,
    ) -> sandbox::Result<CopyFileResult> {
        self.inner.copy_file(path, host_path, options).await
    }

    async fn write_file(&self, path: &str, content: &[u8]) -> sandbox::Result<()> {
        self.inner.write_file(path, content).await
    }

    async fn write_files(&self, files: &[WriteFileEntry<'_>]) -> sandbox::Result<()> {
        self.inner.write_files(files).await
    }

    async fn write_private_file(&self, path: &str, content: &[u8]) -> sandbox::Result<()> {
        self.inner.write_private_file(path, content).await
    }

    async fn start_process(
        &self,
        request: &StartProcessRequest<'_>,
    ) -> sandbox::Result<GuestProcessHandle> {
        self.inner.start_process(request).await
    }

    async fn start_agent_process(
        &self,
        request: &StartAgentProcessRequest<'_>,
    ) -> sandbox::Result<GuestAgentProcessHandle> {
        self.inner.start_agent_process(request).await
    }

    async fn wait_process(
        &self,
        handle: GuestProcessHandle,
        timeout: Duration,
    ) -> sandbox::Result<ProcessExit> {
        self.inner.wait_process(handle, timeout).await
    }
}

#[tokio::test]
async fn ordinary_multi_batch_pipelines_while_single_cancel_and_fallback_stay_sequential() {
    // 1. Multi-batch decoded without cancel -> uses pipeline and preserves paired telemetry.
    {
        let fixture = DeliveryFixture::new(3, 3, 604).await;
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("pipe-ordinary-multi"));
        let (mut manifest, files) = fixture.prepare(&sandbox.inner).await;
        pad_versions_for_split(&mut manifest);
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);

        download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
            .await
            .unwrap();

        assert_eq!(sandbox.pipeline_calls(), vec![3]);
        assert!(sandbox.single_calls().is_empty());
        let batches = telemetry.pending_storage_batch_payloads();
        assert_eq!(batches.len(), 3);
        for batch in &batches {
            assert_eq!(batch["storage_batch_timing"], "paired");
            assert_eq!(batch["storage_batch_guest_duration_ms"], 12);
            assert_eq!(batch["storage_batch_outer_residual_ms"], 8);
        }
        assert_eq!(batches[0]["storage_batch_guest_worker_wait_us"], 40);
        assert_eq!(batches[1]["storage_batch_guest_worker_wait_us"], 4_200);
        assert_eq!(batches[2]["storage_batch_guest_worker_wait_us"], 4_200);
        fixture.shutdown().await;
    }

    // 2. Single-batch decoded -> bypasses pipeline completely.
    {
        let fixture = DeliveryFixture::new(1, 1, 604).await;
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("pipe-ordinary-single"));
        let (manifest, files) = fixture.prepare(&sandbox.inner).await;
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);

        download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
            .await
            .unwrap();

        assert!(sandbox.pipeline_calls().is_empty());
        assert_eq!(sandbox.single_calls(), vec![1]);
        fixture.shutdown().await;
    }

    // 3. Multi-batch with cancel token -> stays sequential (no prefetch across cancel checks).
    {
        let fixture = DeliveryFixture::new(3, 3, 604).await;
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("pipe-ordinary-cancel"));
        let (mut manifest, files) = fixture.prepare(&sandbox.inner).await;
        pad_versions_for_split(&mut manifest);
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let cancel = tokio_util::sync::CancellationToken::new();

        download_storages_with_files_until_cancelled(
            &sandbox,
            &context,
            manifest,
            &files,
            &mut telemetry,
            &cancel,
            crate::storage_cache::PendingGuestArchives::default(),
        )
        .await
        .unwrap();

        assert!(sandbox.pipeline_calls().is_empty());
        assert_eq!(sandbox.single_calls(), vec![1, 1, 1]);
        fixture.shutdown().await;
    }

    // 4. Oversized fallback JSON (> MAX_EXEC_STDIN_BYTES) + decoded -> stays sequential.
    {
        let fixture = DeliveryFixture::new(2, 1, 604).await;
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("pipe-ordinary-fallback"));
        let (mut manifest, files) = fixture.prepare(&sandbox.inner).await;
        // Pad the ordinary mount past MAX_EXEC_STDIN_BYTES so batch 0 uses fallback JSON.
        let ordinary_entry = manifest
            .storages
            .iter_mut()
            .find(|entry| !files.iter().any(|(mount, _)| mount == &entry.mount_path))
            .unwrap();
        ordinary_entry.vas_version_id =
            Some("v".repeat(guest_control_proto::MAX_EXEC_STDIN_BYTES + 128));
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);

        download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
            .await
            .unwrap();

        assert!(sandbox.pipeline_calls().is_empty());
        assert_eq!(sandbox.single_calls(), vec![1]);
        assert!(!sandbox.inner.exec_calls().is_empty());
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn partitioned_archive_head_and_decoded_pipelines_and_respects_cleanup_decline() {
    for (has_cleanup, archive_readiness, head_exit) in [
        (false, false, 0),
        (false, true, 0),
        (true, false, 0),
        (true, false, inline_archives::STAGING_REQUIRED_EXIT_CODE),
    ] {
        // 1 warm archive + 2 decoded mounts whose manifests split into 2 decoded batches
        // (total 3 batches: 1 inline archive head + 2 decoded batches).
        let mut fixture = DeliveryFixture::new(3, 2, 604).await;
        for (index, entry) in fixture.manifest.storages.iter_mut().enumerate() {
            entry.mount_path = format!("/home/user/part-{index}");
        }
        let warm_entry = &fixture.manifest.storages[2];
        let warm_dir = fixture
            .config
            .home
            .storage_cache_dir(&warm_entry.vas_storage_name, &warm_entry.vas_version_id);
        std::fs::create_dir_all(&warm_dir).unwrap();
        std::fs::write(warm_dir.join("archive.tar.gz"), vec![0x33u8; 64 * 1024]).unwrap();

        let previous = has_cleanup.then(StorageFingerprints::default);
        let mut plan = build_storage_plan(&fixture.manifest, previous.as_ref()).unwrap();
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.push_storage_manifest_result(Ok(ExecResult::new(
            head_exit,
            Vec::new(),
            Vec::new(),
        )));
        let sandbox =
            PipelineRecordingSandbox::new(MockSandbox::with_overrides("part-pipe", overrides));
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

        let files = plan.take_decoded();
        assert_eq!(files.len(), 2);
        let mut manifest = plan.into_guest_manifest();
        for entry in &mut manifest.storages {
            if files.iter().any(|(mount, _)| mount == &entry.mount_path) {
                entry.vas_version_id = Some("v".repeat(35_000));
            }
        }
        if archive_readiness {
            manifest.archive_readiness =
                Some(guest_contracts::storage_manifest::ArchiveReadiness {
                    id: uuid::Uuid::new_v4(),
                    sources: vec!["file:///tmp/vm0-storage-cache/pending.tar.gz".into()],
                    wait_timeout_ms: Some(5_000),
                    check_only: false,
                });
        }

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

        let ops = telemetry.pending_ops_snapshot();
        let count_op = |target: &str| {
            ops.iter()
                .filter(|(action, success, _)| action == target && *success)
                .count()
        };
        if !has_cleanup && !archive_readiness {
            // Blank startup: pipelines [archive_head, decoded_0, decoded_1] as one 3-batch pipeline.
            assert_eq!(sandbox.pipeline_calls(), vec![3]);
            assert!(sandbox.single_calls().is_empty());
            assert_eq!(count_op("storage_cache_warm_archives_inlined"), 1);
        } else if head_exit == 0 {
            // Reused Home or readiness-gated head runs sequentially, then 2 decoded batches pipeline.
            assert_eq!(sandbox.single_calls(), vec![1]);
            assert_eq!(sandbox.pipeline_calls(), vec![2]);
            assert_eq!(count_op("storage_cache_warm_archives_inlined"), 1);
        } else {
            // Reused Home with decline on head: head declined sequentially before staging,
            // then replayed [ordinary_json, decoded_0, decoded_1] pipelines as 3 batches.
            assert_eq!(sandbox.single_calls(), vec![1]);
            assert_eq!(sandbox.pipeline_calls(), vec![3]);
            assert_eq!(count_op("runner_storage_mixed_inline_declined"), 1);
            assert_eq!(count_op("storage_cache_warm_archives_inlined"), 0);
        }
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn large_ordered_pair_pipelines_the_decoded_tail_after_ready_archives() {
    const MIB: usize = 1024 * 1024;
    let build_decoded_archive = |decoded_files: usize| {
        let encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::none());
        let mut tar = tar::Builder::new(encoder);
        let content = vec![0x5a; 128 * 1024];
        for index in 0..decoded_files {
            let mut header = tar::Header::new_ustar();
            header.set_size(content.len() as u64);
            header.set_mode(0o644);
            header.set_mtime(1234);
            header.set_cksum();
            tar.append_data(&mut header, format!("file-{index}"), content.as_slice())
                .unwrap();
        }
        tar.into_inner().unwrap().finish().unwrap()
    };
    let archive_16 = build_decoded_archive(16);
    let archive_1 = build_decoded_archive(1);

    for (archive_bytes, decoded_mounts, decoded_files, cleanup, with_cancel, exit_code, pipeline) in [
        (3 * MIB, 1, 16, false, false, 0, true),
        (3 * MIB, 1, 16, false, false, 1, true),
        (512 * 1024, 2, 16, false, false, 0, true),
        (MIB, 1, 16, false, false, 0, false),
        (4 * MIB, 1, 1, false, false, 0, false),
        (3 * MIB, 1, 16, true, false, 0, false),
        (3 * MIB, 1, 16, false, true, 0, false),
    ] {
        let archive = if decoded_files == 16 {
            archive_16.clone()
        } else {
            archive_1.clone()
        };
        let mut fixture =
            DeliveryFixture::with_archive(decoded_mounts + 1, decoded_mounts, 604, archive).await;
        for (index, entry) in fixture
            .manifest
            .storages
            .iter_mut()
            .take(decoded_mounts)
            .enumerate()
        {
            entry.mount_path = format!("/home/user/decoded-pair-{index}");
        }
        let archive_entry = &mut fixture.manifest.storages[decoded_mounts];
        archive_entry.mount_path = "/home/user/archive-pair".into();
        let archive_dir = fixture.config.home.storage_cache_dir(
            &archive_entry.vas_storage_name,
            &archive_entry.vas_version_id,
        );
        std::fs::write(
            archive_dir.join("archive.tar.gz"),
            vec![0x33; archive_bytes],
        )
        .unwrap();

        let previous = cleanup.then(StorageFingerprints::default);
        let mut plan = build_storage_plan(&fixture.manifest, previous.as_ref()).unwrap();
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.push_storage_manifest_result(Ok(ExecResult::new(exit_code, vec![], vec![])));
        let sandbox =
            PipelineRecordingSandbox::new(MockSandbox::with_overrides("large-ordered", overrides));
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
        assert_eq!(files.len(), decoded_mounts);
        assert_eq!(pending.source_count(), 1);
        let mut manifest = plan.into_guest_manifest();
        // Force partitioning while both individual manifests still fit.
        manifest.storages[0].vas_version_id = Some("v".repeat(60_000));
        manifest.storages[decoded_mounts].vas_version_id = Some("v".repeat(6_000));
        let result = if with_cancel {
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
        };
        assert_eq!(result.is_ok(), exit_code == 0);
        let calls = sandbox.inner.storage_manifest_calls();
        let (_, first) = storage_files::split_input(&calls[0].manifest_json).unwrap();
        if pipeline {
            assert!(sandbox.single_calls().is_empty());
            assert_eq!(sandbox.pipeline_calls(), vec![2]);
            assert!(inline_archives::is_archive_payload(first));
            if exit_code == 0 {
                assert_eq!(calls.len(), 2);
                let (_, second) = storage_files::split_input(&calls[1].manifest_json).unwrap();
                let decoded = storage_files::decode(second).unwrap();
                assert_eq!(decoded.len(), decoded_mounts);
                for (index, group) in decoded.iter().enumerate() {
                    assert_eq!(group.mount_path, format!("/home/user/decoded-pair-{index}"));
                    assert_eq!(group.files.len(), decoded_files);
                }
            } else {
                assert_eq!(calls.len(), 1);
            }
        } else {
            assert_eq!(sandbox.single_calls(), vec![1]);
            assert!(sandbox.pipeline_calls().is_empty());
            assert_eq!(calls.len(), 1);
            assert!(
                inline_archives::split_ordered_payload(first)
                    .unwrap()
                    .is_some()
            );
        }
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn multi_batch_warm_archives_pipelines_full_blank_and_tail_after_cleanup_head() {
    for has_cleanup in [false, true] {
        // 3 warm archives x 8 MiB = 24 MiB (<= 30 MiB retention cap; 8 + 8 > 15 MiB so
        // each archive forms its own <= 15 MiB batch) + 1 decoded mount folded into the
        // 3rd archive batch -> 3 batches total.
        let mut fixture = DeliveryFixture::new(4, 1, 604).await;
        for (index, entry) in fixture.manifest.storages.iter_mut().enumerate() {
            entry.mount_path = format!("/home/user/multi-pipe-{index}");
        }
        let archive_len = 8 * 1024 * 1024;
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
        let previous = has_cleanup.then(StorageFingerprints::default);
        let mut plan = build_storage_plan(&fixture.manifest, previous.as_ref()).unwrap();
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("multi-archive-pipe"));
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
        assert_eq!(pending.source_count(), 3);

        let files = plan.take_decoded();
        assert_eq!(files.len(), 1);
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

        let ops = telemetry.pending_ops_snapshot();
        let count_op = |target: &str| {
            ops.iter()
                .filter(|(action, success, _)| action == target && *success)
                .count()
        };
        assert_eq!(count_op("runner_storage_manifest_ordered_pair"), 1);
        assert_eq!(count_op("storage_cache_warm_archives_inlined"), 1);
        if has_cleanup {
            assert_eq!(sandbox.single_calls(), vec![1]);
            assert_eq!(sandbox.pipeline_calls(), vec![2]);
        } else {
            assert!(sandbox.single_calls().is_empty());
            assert_eq!(sandbox.pipeline_calls(), vec![3]);
        }
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn prepared_storage_pipelines_early_split_late_handoff_and_respects_cleanup_and_gate() {
    #[derive(Clone, Copy)]
    enum GateMode {
        Admit,
        Decline,
        Drop,
    }

    // 1. Early-handoff split (!has_cleanup) with warm inline archive + 2-batch decoded_tail ->
    //    single gated pipeline call at batch_index = 1 with unified telemetry.
    for gate_mode in [GateMode::Admit, GateMode::Decline, GateMode::Drop] {
        let mut fixture = DeliveryFixture::new(3, 2, 604).await;
        for (index, entry) in fixture.manifest.storages.iter_mut().enumerate() {
            entry.mount_path = format!("/home/user/early-split-{index}");
        }
        let warm_entry = &fixture.manifest.storages[2];
        let warm_dir = fixture
            .config
            .home
            .storage_cache_dir(&warm_entry.vas_storage_name, &warm_entry.vas_version_id);
        std::fs::create_dir_all(&warm_dir).unwrap();
        std::fs::write(warm_dir.join("archive.tar.gz"), vec![0x44u8; 64 * 1024]).unwrap();

        let mut plan = build_storage_plan(&fixture.manifest, None).unwrap();
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("early-split-pipe"));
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

        let files = plan.take_decoded();
        let mut manifest = plan.into_guest_manifest();
        let selected: std::collections::HashSet<&str> =
            files.iter().map(|(mount, _)| mount.as_str()).collect();
        let (mut decoded_storages, ordinary_storages): (Vec<_>, Vec<_>) = manifest
            .storages
            .into_iter()
            .partition(|entry| selected.contains(entry.mount_path.as_str()));
        for entry in &mut decoded_storages {
            entry.vas_version_id = Some("v".repeat(35_000));
        }
        manifest.storages = ordinary_storages;
        manifest.archive_readiness = Some(guest_contracts::storage_manifest::ArchiveReadiness {
            id: uuid::Uuid::new_v4(),
            sources: vec!["file:///tmp/vm0-storage-cache/pending.tar.gz".into()],
            wait_timeout_ms: Some(5_000),
            check_only: false,
        });

        let input = GuestStorageInput {
            initial: GuestStorageBatch {
                manifest,
                files: Vec::new(),
            },
            decoded_tail: Some(GuestStorageBatch {
                manifest: Manifest {
                    storages: decoded_storages,
                    artifacts: Vec::new(),
                    cleanup_paths: Vec::new(),
                    archive_readiness: None,
                },
                files,
            }),
            pending_archives: pending,
        };
        let cancel = tokio_util::sync::CancellationToken::new();
        let (pop_tx, pop_rx) = tokio::sync::oneshot::channel();
        match gate_mode {
            GateMode::Admit => pop_tx.send(true).unwrap(),
            GateMode::Decline => pop_tx.send(false).unwrap(),
            GateMode::Drop => drop(pop_tx),
        }

        let result =
            download_prepared_storage(&sandbox, &context, input, &mut telemetry, &cancel, pop_rx)
                .await;

        assert_eq!(sandbox.gated_pipeline_calls(), vec![(3, Some(1))]);
        assert!(sandbox.single_calls().is_empty());
        assert!(sandbox.pipeline_calls().is_empty());
        let ops = telemetry.pending_ops_snapshot();
        let count_op = |target: &str| {
            ops.iter()
                .filter(|(action, success, _)| action == target && *success)
                .count()
        };
        assert_eq!(count_op("storage_cache_warm_archives_inlined"), 1);
        let batches = telemetry.pending_storage_batch_payloads();
        match gate_mode {
            GateMode::Admit => {
                result.unwrap();
                assert_eq!(batches.len(), 3);
                assert_eq!(sandbox.inner.storage_manifest_calls().len(), 3);
            }
            GateMode::Decline => {
                assert!(matches!(result, Err(RunnerError::Cancelled)));
                assert_eq!(batches.len(), 1);
                assert_eq!(sandbox.inner.storage_manifest_calls().len(), 1);
            }
            GateMode::Drop => {
                assert!(matches!(
                    result,
                    Err(RunnerError::Internal(message))
                        if message.contains("storage population completion was lost")
                ));
                assert_eq!(batches.len(), 1);
                assert_eq!(sandbox.inner.storage_manifest_calls().len(), 1);
            }
        }
        fixture.shutdown().await;
    }

    // 2a. Late handoff with has_cleanup + warm inline archive declining -> declines sequentially,
    //     stages archives, then pipelines the replayed [ordinary_json, decoded_0, decoded_1].
    {
        let mut fixture = DeliveryFixture::new(3, 2, 604).await;
        for (index, entry) in fixture.manifest.storages.iter_mut().enumerate() {
            entry.mount_path = format!("/home/user/late-cleanup-{index}");
        }
        let warm_entry = &fixture.manifest.storages[2];
        let warm_dir = fixture
            .config
            .home
            .storage_cache_dir(&warm_entry.vas_storage_name, &warm_entry.vas_version_id);
        std::fs::create_dir_all(&warm_dir).unwrap();
        std::fs::write(warm_dir.join("archive.tar.gz"), vec![0x55u8; 64 * 1024]).unwrap();

        let previous = StorageFingerprints::default();
        let mut plan = build_storage_plan(&fixture.manifest, Some(&previous)).unwrap();
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.push_storage_manifest_result(Ok(ExecResult::new(
            inline_archives::STAGING_REQUIRED_EXIT_CODE,
            Vec::new(),
            Vec::new(),
        )));
        let sandbox =
            PipelineRecordingSandbox::new(MockSandbox::with_overrides("late-cleanup", overrides));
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
        let mut manifest = plan.into_guest_manifest();
        for entry in &mut manifest.storages {
            if files.iter().any(|(mount, _)| mount == &entry.mount_path) {
                entry.vas_version_id = Some("v".repeat(35_000));
            }
        }
        let input = GuestStorageInput {
            initial: GuestStorageBatch { manifest, files },
            decoded_tail: None,
            pending_archives: pending,
        };
        let cancel = tokio_util::sync::CancellationToken::new();
        let (_pop_tx, pop_rx) = tokio::sync::oneshot::channel();

        download_prepared_storage(&sandbox, &context, input, &mut telemetry, &cancel, pop_rx)
            .await
            .unwrap();

        assert!(sandbox.gated_pipeline_calls().is_empty());
        assert_eq!(sandbox.single_calls(), vec![1]);
        assert_eq!(sandbox.pipeline_calls(), vec![3]);
        let ops = telemetry.pending_ops_snapshot();
        assert!(
            ops.iter()
                .any(|(action, ok, _)| action == "runner_storage_mixed_inline_declined" && *ok)
        );
        fixture.shutdown().await;
    }

    // 2b. Early-handoff split with has_cleanup and already-staged warm archives
    //     (pending_archives empty, as start_if_useful produces when cleanup_paths is non-empty)
    //     still gates and pipelines [initial_json, decoded_tail...].
    {
        let mut fixture = DeliveryFixture::new(3, 2, 604).await;
        for (index, entry) in fixture.manifest.storages.iter_mut().enumerate() {
            entry.mount_path = format!("/home/user/early-cleanup-{index}");
        }
        let previous = StorageFingerprints::default();
        let mut plan = build_storage_plan(&fixture.manifest, Some(&previous)).unwrap();
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("early-cleanup-staged"));
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let deferred = populate_cache_with_fresh_delivery(
            &mut plan,
            &sandbox,
            &fixture.config.home,
            &mut telemetry,
            None,
            Some(&fixture.config.decoded_cache),
        )
        .await
        .unwrap();
        drop(deferred);

        let files = plan.take_decoded();
        let mut manifest = plan.into_guest_manifest();
        assert!(!manifest.cleanup_paths.is_empty());
        let selected: std::collections::HashSet<&str> =
            files.iter().map(|(mount, _)| mount.as_str()).collect();
        let (mut decoded_storages, ordinary_storages): (Vec<_>, Vec<_>) = manifest
            .storages
            .into_iter()
            .partition(|entry| selected.contains(entry.mount_path.as_str()));
        for entry in &mut decoded_storages {
            entry.vas_version_id = Some("v".repeat(35_000));
        }
        manifest.storages = ordinary_storages;
        manifest.archive_readiness = Some(guest_contracts::storage_manifest::ArchiveReadiness {
            id: uuid::Uuid::new_v4(),
            sources: vec!["file:///tmp/vm0-storage-cache/pending.tar.gz".into()],
            wait_timeout_ms: Some(5_000),
            check_only: false,
        });

        let input = GuestStorageInput {
            initial: GuestStorageBatch {
                manifest,
                files: Vec::new(),
            },
            decoded_tail: Some(GuestStorageBatch {
                manifest: Manifest {
                    storages: decoded_storages,
                    artifacts: Vec::new(),
                    cleanup_paths: Vec::new(),
                    archive_readiness: None,
                },
                files,
            }),
            pending_archives: PendingGuestArchives::default(),
        };
        let cancel = tokio_util::sync::CancellationToken::new();
        let (pop_tx, pop_rx) = tokio::sync::oneshot::channel();
        pop_tx.send(true).unwrap();

        download_prepared_storage(&sandbox, &context, input, &mut telemetry, &cancel, pop_rx)
            .await
            .unwrap();

        assert_eq!(sandbox.gated_pipeline_calls(), vec![(3, Some(1))]);
        assert!(sandbox.single_calls().is_empty());
        assert!(sandbox.pipeline_calls().is_empty());
        fixture.shutdown().await;
    }

    // 3. Late handoff (archive_readiness = None, decoded_tail = None) uses ungated pipeline
    //    and still honors pre-cancelled token before touching Guest.
    for pre_cancelled in [false, true] {
        let fixture = DeliveryFixture::new(3, 3, 604).await;
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("late-handoff-pipe"));
        let (mut manifest, files) = fixture.prepare(&sandbox.inner).await;
        pad_versions_for_split(&mut manifest);
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let input = GuestStorageInput {
            initial: GuestStorageBatch { manifest, files },
            decoded_tail: None,
            pending_archives: PendingGuestArchives::default(),
        };
        let cancel = tokio_util::sync::CancellationToken::new();
        if pre_cancelled {
            cancel.cancel();
        }
        let (_pop_tx, pop_rx) = tokio::sync::oneshot::channel();
        let result =
            download_prepared_storage(&sandbox, &context, input, &mut telemetry, &cancel, pop_rx)
                .await;
        if pre_cancelled {
            assert!(matches!(result, Err(RunnerError::Cancelled)));
            assert!(sandbox.pipeline_calls().is_empty());
            assert!(sandbox.single_calls().is_empty());
        } else {
            result.unwrap();
            assert_eq!(sandbox.pipeline_calls(), vec![3]);
            assert!(sandbox.single_calls().is_empty());
            assert!(sandbox.gated_pipeline_calls().is_empty());
        }
        fixture.shutdown().await;
    }

    // 4. Early-handoff non-split partitioned (archive_readiness = Some, decoded_tail = None) ->
    //    gates batch[1..] on wait_population via gated pipeline, both with and without
    //    retained warm archives.
    for (with_warm_archives, admit_gate) in [(false, true), (true, true), (true, false)] {
        let mut fixture = DeliveryFixture::new(3, 2, 604).await;
        for (index, entry) in fixture.manifest.storages.iter_mut().enumerate() {
            entry.mount_path = format!("/home/user/early-partitioned-{index}");
        }
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("early-partitioned-pipe"));
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let (mut manifest, files, pending_archives) = if with_warm_archives {
            let warm_entry = &fixture.manifest.storages[2];
            let warm_dir = fixture
                .config
                .home
                .storage_cache_dir(&warm_entry.vas_storage_name, &warm_entry.vas_version_id);
            std::fs::create_dir_all(&warm_dir).unwrap();
            std::fs::write(warm_dir.join("archive.tar.gz"), vec![0x66u8; 64 * 1024]).unwrap();
            let mut plan = build_storage_plan(&fixture.manifest, None).unwrap();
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
            (plan.into_guest_manifest(), files, pending)
        } else {
            let (manifest, files) = fixture.prepare(&sandbox.inner).await;
            (manifest, files, PendingGuestArchives::default())
        };
        for entry in &mut manifest.storages {
            if files.iter().any(|(mount, _)| mount == &entry.mount_path) {
                entry.vas_version_id = Some("v".repeat(35_000));
            }
        }
        manifest.archive_readiness = Some(guest_contracts::storage_manifest::ArchiveReadiness {
            id: uuid::Uuid::new_v4(),
            sources: vec!["file:///tmp/vm0-storage-cache/pending.tar.gz".into()],
            wait_timeout_ms: Some(5_000),
            check_only: false,
        });
        let input = GuestStorageInput {
            initial: GuestStorageBatch { manifest, files },
            decoded_tail: None,
            pending_archives,
        };
        let cancel = tokio_util::sync::CancellationToken::new();
        let (pop_tx, pop_rx) = tokio::sync::oneshot::channel();
        pop_tx.send(admit_gate).unwrap();

        let result =
            download_prepared_storage(&sandbox, &context, input, &mut telemetry, &cancel, pop_rx)
                .await;

        assert_eq!(sandbox.gated_pipeline_calls(), vec![(3, Some(1))]);
        assert!(sandbox.single_calls().is_empty());
        assert!(sandbox.pipeline_calls().is_empty());
        if admit_gate {
            result.unwrap();
            assert_eq!(sandbox.inner.storage_manifest_calls().len(), 3);
        } else {
            assert!(matches!(result, Err(RunnerError::Cancelled)));
            assert_eq!(sandbox.inner.storage_manifest_calls().len(), 1);
        }
        fixture.shutdown().await;
    }

    // 5. Early-handoff split with retained warm archives exceeding the 15 MiB single-frame
    //    inline cap (2 x 8 MiB = 16 MiB <= 30 MiB retention cap) stages once and still
    //    pipelines [initial_json, decoded_tail...] under the readiness gate.
    {
        let mut fixture = DeliveryFixture::new(4, 2, 604).await;
        for (index, entry) in fixture.manifest.storages.iter_mut().enumerate() {
            entry.mount_path = format!("/home/user/early-oversized-{index}");
        }
        let archive_len = 8 * 1024 * 1024;
        for (offset, warm_entry) in fixture.manifest.storages[2..].iter().enumerate() {
            let warm_dir = fixture
                .config
                .home
                .storage_cache_dir(&warm_entry.vas_storage_name, &warm_entry.vas_version_id);
            std::fs::create_dir_all(&warm_dir).unwrap();
            std::fs::write(
                warm_dir.join("archive.tar.gz"),
                vec![(0x70 + offset) as u8; archive_len],
            )
            .unwrap();
        }

        let mut plan = build_storage_plan(&fixture.manifest, None).unwrap();
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("early-oversized-pipe"));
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

        let files = plan.take_decoded();
        let mut manifest = plan.into_guest_manifest();
        let selected: std::collections::HashSet<&str> =
            files.iter().map(|(mount, _)| mount.as_str()).collect();
        let (mut decoded_storages, ordinary_storages): (Vec<_>, Vec<_>) = manifest
            .storages
            .into_iter()
            .partition(|entry| selected.contains(entry.mount_path.as_str()));
        for entry in &mut decoded_storages {
            entry.vas_version_id = Some("v".repeat(35_000));
        }
        manifest.storages = ordinary_storages;
        manifest.archive_readiness = Some(guest_contracts::storage_manifest::ArchiveReadiness {
            id: uuid::Uuid::new_v4(),
            sources: vec!["file:///tmp/vm0-storage-cache/pending.tar.gz".into()],
            wait_timeout_ms: Some(5_000),
            check_only: false,
        });

        let input = GuestStorageInput {
            initial: GuestStorageBatch {
                manifest,
                files: Vec::new(),
            },
            decoded_tail: Some(GuestStorageBatch {
                manifest: Manifest {
                    storages: decoded_storages,
                    artifacts: Vec::new(),
                    cleanup_paths: Vec::new(),
                    archive_readiness: None,
                },
                files,
            }),
            pending_archives: pending,
        };
        let cancel = tokio_util::sync::CancellationToken::new();
        let (pop_tx, pop_rx) = tokio::sync::oneshot::channel();
        pop_tx.send(true).unwrap();

        download_prepared_storage(&sandbox, &context, input, &mut telemetry, &cancel, pop_rx)
            .await
            .unwrap();

        assert_eq!(sandbox.gated_pipeline_calls(), vec![(3, Some(1))]);
        assert!(sandbox.single_calls().is_empty());
        assert!(sandbox.pipeline_calls().is_empty());
        assert_eq!(sandbox.inner.write_files_calls().len(), 2);
        let ops = telemetry.pending_ops_snapshot();
        assert!(
            !ops.iter()
                .any(|(action, _, _)| action == "storage_cache_warm_archives_inlined")
        );
        fixture.shutdown().await;
    }
}

#[tokio::test]
async fn executor_concurrency_opt_in_gates_on_cleanup_readiness_and_batch_position() {
    // 1. Ordinary (no cleanup, no readiness) + 2 decoded batches -> [false, true, false].
    {
        let fixture = DeliveryFixture::new(3, 2, 604).await;
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("conc-opt-in-clean"));
        let (mut manifest, files) = fixture.prepare(&sandbox.inner).await;
        for entry in &mut manifest.storages {
            if files.iter().any(|(mount, _)| mount == &entry.mount_path) {
                entry.vas_version_id = Some("v".repeat(35_000));
            }
        }
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
            .await
            .unwrap();
        assert_eq!(sandbox.pipeline_calls(), vec![3]);
        assert_eq!(
            sandbox.pipeline_concurrency_flags(),
            vec![vec![false, true, false]]
        );
        fixture.shutdown().await;
    }

    // 2. Ordinary WITH cleanup_paths + 2 decoded batches -> [false, false, false].
    {
        let fixture = DeliveryFixture::new(3, 2, 604).await;
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("conc-opt-in-cleanup"));
        let (mut manifest, files) = fixture.prepare(&sandbox.inner).await;
        for entry in &mut manifest.storages {
            if files.iter().any(|(mount, _)| mount == &entry.mount_path) {
                entry.vas_version_id = Some("v".repeat(35_000));
            }
        }
        manifest.cleanup_paths.push(
            fixture
                .root
                .path()
                .join("guest/stale")
                .to_str()
                .unwrap()
                .into(),
        );
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
            .await
            .unwrap();
        assert_eq!(sandbox.pipeline_calls(), vec![3]);
        assert_eq!(
            sandbox.pipeline_concurrency_flags(),
            vec![vec![false, false, false]]
        );
        fixture.shutdown().await;
    }

    // 3. Ordinary WITH archive_readiness + 2 decoded batches -> [false, false, false].
    {
        let fixture = DeliveryFixture::new(3, 2, 604).await;
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("conc-opt-in-readiness"));
        let (mut manifest, files) = fixture.prepare(&sandbox.inner).await;
        for entry in &mut manifest.storages {
            if files.iter().any(|(mount, _)| mount == &entry.mount_path) {
                entry.vas_version_id = Some("v".repeat(35_000));
            }
        }
        manifest.archive_readiness = Some(guest_contracts::storage_manifest::ArchiveReadiness {
            id: uuid::Uuid::new_v4(),
            sources: vec!["file:///tmp/vm0-storage-cache/pending.tar.gz".into()],
            wait_timeout_ms: Some(5_000),
            check_only: false,
        });
        let input = GuestStorageInput {
            initial: GuestStorageBatch { manifest, files },
            decoded_tail: None,
            pending_archives: PendingGuestArchives::default(),
        };
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        let cancel = tokio_util::sync::CancellationToken::new();
        let (pop_tx, pop_rx) = tokio::sync::oneshot::channel();
        pop_tx.send(true).unwrap();
        download_prepared_storage(&sandbox, &context, input, &mut telemetry, &cancel, pop_rx)
            .await
            .unwrap();
        assert_eq!(sandbox.gated_pipeline_calls(), vec![(3, Some(1))]);
        assert_eq!(
            sandbox.gated_pipeline_concurrency_flags(),
            vec![vec![false, false, false]]
        );
        fixture.shutdown().await;
    }

    // 4. Decoded-only batches (no ordinary predecessor) -> [false, false].
    {
        let fixture = DeliveryFixture::new(2, 2, 604).await;
        let sandbox = PipelineRecordingSandbox::new(MockSandbox::new("conc-opt-in-decoded-only"));
        let (mut manifest, files) = fixture.prepare(&sandbox.inner).await;
        pad_versions_for_split(&mut manifest);
        let context = minimal_context();
        let mut telemetry = test_telemetry(&fixture.config, &context);
        download_storages_with_files(&sandbox, &context, manifest, &files, &mut telemetry)
            .await
            .unwrap();
        assert_eq!(sandbox.pipeline_calls(), vec![2]);
        assert_eq!(
            sandbox.pipeline_concurrency_flags(),
            vec![vec![false, false]]
        );
        fixture.shutdown().await;
    }
}
