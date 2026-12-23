use super::test_support::{HomePromotionFixture, add_healthy_cache_preparation_matcher};
use super::*;
use sandbox::{ExecResult, Sandbox};
use sandbox_mock::{ExecMatcher, MockSandbox, MockSandboxOverrides};
use std::sync::Arc;

fn terminal_report() -> TerminalHomeCachePreparationReport {
    TerminalHomeCachePreparationReport {
        cleanup: crate::idle_reuse_preparation::healthy_reuse_preparation_report(),
        session_source: None,
    }
}

#[tokio::test]
async fn full_home_without_a_valid_copy_is_not_replaced_frozen_or_published() {
    for (bytes, inodes) in [(0, 2048), (256 * 1024 * 1024, 0), (0, 0)] {
        let fixture = HomePromotionFixture::new("thread:full-home").await;
        let mut report = terminal_report();
        report.cleanup.home.available_bytes = bytes;
        report.cleanup.home.available_inodes = inodes;
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.add_exec_result_matcher(
            "prepare-for-cache",
            ExecResult::new(0, serde_json::to_vec(&report).unwrap(), Vec::new()),
        );
        overrides.add_exec_result_matcher(
            "stage-home-session",
            ExecResult::new(1, Vec::new(), Vec::new()),
        );
        let mut sandbox =
            MockSandbox::with_overrides(fixture.sandbox_id.to_string(), overrides.clone());
        assert!(
            prepare_home_image_from_active_sandbox(&mut sandbox, Some(fixture.promotion), "test")
                .await
                .is_none()
        );
        assert_eq!(overrides.exec_calls().len(), 2);
        assert!(overrides.home_drive_replacements().is_empty());
        assert!(fixture.cache.held_home_states().await.is_empty());
    }
}

#[tokio::test]
async fn migration_reports_only_phase_specific_exits_and_never_publishes_failed_copies() {
    use crate::home_image_cache::HomeImageCache;
    use runner_host::home_observation::HomeObservationKind;
    use runner_host::paths::RunnerPaths;
    use runner_storage::operation_test_support::RecordedHomeObservations;

    let healthy = terminal_report().cleanup.home;
    let staged = serde_json::to_vec(&SessionRecoveryReport::Staged).unwrap();
    let installed = serde_json::to_vec(&SessionRecoveryReport::Installed(healthy)).unwrap();
    for (stage, install, reason) in [
        (exit::SOURCE_MISSING, None, "session_stage_source_missing"),
        (
            exit::DATABASE_REJECTED,
            None,
            "session_stage_database_rejected",
        ),
        (exit::STORAGE_FULL, None, "session_stage_storage_full"),
        (exit::COPY_FAILED, None, "session_stage_copy_failed"),
        (exit::PLACEMENT_FAILED, None, "session_stage_failed"),
        (0, Some(exit::STORAGE_FULL), "session_install_storage_full"),
        (
            0,
            Some(exit::SNAPSHOT_FAILED),
            "session_install_snapshot_failed",
        ),
        (0, Some(1), "session_install_failed"),
    ] {
        let recorded = RecordedHomeObservations::default();
        let dir = Arc::new(tempfile::tempdir().unwrap());
        let cache = HomeImageCache::new(RunnerPaths::new(dir.path().to_owned()))
            .with_telemetry(recorded.handle());
        let fixture = HomePromotionFixture::new_with_cache(dir, cache, "thread:full").await;
        let mut report = terminal_report();
        report.cleanup.home.available_bytes = 0;
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.add_exec_result_matcher(
            "prepare-for-cache",
            ExecResult::new(0, serde_json::to_vec(&report).unwrap(), vec![]),
        );
        // A plausible success report must never mask a nonzero exit.
        overrides.add_exec_result_matcher(
            "stage-home-session",
            ExecResult::new(stage, staged.clone(), b"private details".to_vec()),
        );
        if let Some(code) = install {
            overrides.add_exec_result_matcher(
                "install-home-session",
                ExecResult::new(code, installed.clone(), b"private details".to_vec()),
            );
        }
        let mut sandbox =
            MockSandbox::with_overrides(fixture.sandbox_id.to_string(), overrides.clone());
        assert!(
            prepare_home_image_from_active_sandbox(&mut sandbox, Some(fixture.promotion), "test")
                .await
                .is_none()
        );
        assert_eq!(
            overrides.home_drive_replacements().len(),
            usize::from(install.is_some())
        );
        assert!(fixture.cache.held_home_states().await.is_empty());
        let events = recorded.events();
        let publication = events
            .iter()
            .find(|e| e.kind == HomeObservationKind::Publication)
            .unwrap();
        assert_eq!(publication.outcome, HomeObservationOutcome::Skipped);
        assert_eq!(publication.reason.as_deref(), Some(reason));
    }
}

#[tokio::test(start_paused = true)]
async fn session_staging_and_installation_share_one_deadline_and_never_freeze_partial_data() {
    let fixture = HomePromotionFixture::new("thread:session-timeout").await;
    let mut report = terminal_report();
    report.cleanup.home.available_bytes = 0;
    let overrides = Arc::new(MockSandboxOverrides::new());
    overrides.add_exec_result_matcher(
        "prepare-for-cache",
        ExecResult::new(0, serde_json::to_vec(&report).unwrap(), vec![]),
    );
    overrides.add_exec_result_matcher(
        "stage-home-session",
        ExecResult::new(
            0,
            serde_json::to_vec(&SessionRecoveryReport::Staged).unwrap(),
            vec![],
        ),
    );
    let gate = sandbox_mock::MockLifecycleGate::new();
    overrides.set_exec_lifecycle_gate(gate.clone());
    gate.release_one(); // Private file cleanup is outside the migration budget.
    let mut sandbox =
        MockSandbox::with_overrides(fixture.sandbox_id.to_string(), overrides.clone());
    let mut prepare = Box::pin(prepare_home_image_from_active_sandbox(
        &mut sandbox,
        Some(fixture.promotion),
        "test",
    ));
    let started = tokio::time::Instant::now();
    assert!(futures_util::poll!(&mut prepare).is_pending());
    assert_eq!(gate.entered_count(), 2);
    tokio::time::advance(Duration::from_secs(6)).await;
    gate.release_one();
    assert!(futures_util::poll!(&mut prepare).is_pending());
    assert_eq!(gate.entered_count(), 3);
    assert_eq!(overrides.home_drive_replacements().len(), 1);
    assert_eq!(overrides.exec_calls()[2].timeout, Duration::from_secs(4));
    assert!(prepare.await.is_none());
    assert_eq!(started.elapsed(), Duration::from_secs(10));
    assert_eq!(gate.entered_count(), 3, "must not freeze after timeout");
    assert!(fixture.cache.held_home_states().await.is_empty());
}

#[tokio::test]
async fn failed_drive_change_or_insufficient_replacement_never_freezes() {
    for reject_mount in [true, false] {
        let fixture = HomePromotionFixture::new("thread:invalid-replacement").await;
        let mut report = terminal_report();
        report.cleanup.home.available_inodes = 0;
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.add_exec_result_matcher(
            "prepare-for-cache",
            ExecResult::new(0, serde_json::to_vec(&report).unwrap(), vec![]),
        );
        overrides.add_exec_result_matcher(
            "stage-home-session",
            ExecResult::new(
                0,
                serde_json::to_vec(&SessionRecoveryReport::Staged).unwrap(),
                vec![],
            ),
        );
        if reject_mount {
            overrides.push_home_drive_mount_result(Ok(ExecResult::new(0, vec![], vec![])));
            overrides.push_home_drive_mount_result(Ok(ExecResult::new(1, vec![], vec![])));
        } else {
            overrides.add_exec_result_matcher(
                "install-home-session",
                ExecResult::new(
                    0,
                    serde_json::to_vec(&SessionRecoveryReport::Installed(report.cleanup.home))
                        .unwrap(),
                    vec![],
                ),
            );
        }
        let mut sandbox =
            MockSandbox::with_overrides(fixture.sandbox_id.to_string(), overrides.clone());
        let prepared =
            prepare_home_image_from_active_sandbox(&mut sandbox, Some(fixture.promotion), "test")
                .await;
        assert!(prepared.is_none());
        assert_eq!(overrides.home_drive_replacements().len(), 1);
        assert_eq!(
            overrides.exec_calls().len(),
            if reject_mount { 2 } else { 3 }
        );
        assert!(fixture.cache.held_home_states().await.is_empty());
    }
}

#[tokio::test]
async fn changed_terminal_home_mount_rejects_before_cleanup_freeze_or_publication() {
    let fixture = HomePromotionFixture::new("thread:terminal-mount-rejected").await;
    let cache = fixture.cache.clone();
    let overrides = Arc::new(MockSandboxOverrides::new());
    add_healthy_cache_preparation_matcher(&overrides);
    overrides.push_home_drive_mount_result(Ok(ExecResult::new(
        64,
        Vec::new(),
        b"same-device subtree is not the home mount".to_vec(),
    )));
    let mut sandbox =
        MockSandbox::with_overrides(fixture.sandbox_id.to_string(), overrides.clone());
    assert!(
        prepare_home_image_from_active_sandbox(&mut sandbox, Some(fixture.promotion), "test")
            .await
            .is_none()
    );
    assert_eq!(overrides.home_drive_mount_calls(), 1);
    assert!(
        overrides.exec_calls().is_empty(),
        "cleanup and freeze must not run"
    );
    assert!(cache.held_home_states().await.is_empty());
}

#[tokio::test]
async fn parked_home_is_cleaned_then_frozen_but_not_published_before_termination() {
    let fixture = HomePromotionFixture::new("thread:parked-home").await;
    let overrides = Arc::new(MockSandboxOverrides::new());
    add_healthy_cache_preparation_matcher(&overrides);
    let mut sandbox =
        MockSandbox::with_overrides(fixture.sandbox_id.to_string(), overrides.clone());
    let prepared =
        prepare_home_image_from_parked_sandbox(&mut sandbox, Some(fixture.promotion), "test")
            .await
            .unwrap();
    assert_eq!(overrides.terminal_unpark_call_count(), 1);
    assert_eq!(overrides.home_drive_mount_calls(), 1);
    let calls = overrides.exec_calls();
    assert_eq!(calls.len(), 2);
    assert!(calls[0].cmd.ends_with("prepare-for-cache"));
    assert!(calls[0].sudo && calls[0].env_keys.is_empty());
    let request: TerminalHomeCachePreparationRequest =
        serde_json::from_slice(calls[0].stdin_bytes.as_ref().unwrap()).unwrap();
    assert!(
        request
            .current_runtime_dir
            .starts_with("/home/user/.vm0/guest-agent/runs/")
    );
    assert!(calls[1].cmd.contains("/home/user"));
    assert!(calls[1].cmd.contains("--freeze"));
    assert!(!calls[1].cmd.contains("--unfreeze"));
    assert!(fixture.cache.held_home_states().await.is_empty());
    sandbox.stop().await.unwrap();
    assert!(prepared.publish().await);
    assert_eq!(fixture.cache.held_home_states().await.len(), 1);
}

#[tokio::test]
async fn unsupported_malformed_truncated_or_cancelled_cleanup_never_freezes_or_publishes() {
    for result in [
        ExecResult::new(2, Vec::new(), Vec::new()),
        ExecResult::new(0, b"invalid".to_vec(), Vec::new()),
        {
            let mut r = ExecResult::new(
                0,
                serde_json::to_vec(&terminal_report()).unwrap(),
                Vec::new(),
            );
            r.stdout_truncated = true;
            r
        },
        {
            let mut r = ExecResult::new(
                0,
                serde_json::to_vec(&terminal_report()).unwrap(),
                Vec::new(),
            );
            r.termination = sandbox::ExecTermination::Cancelled;
            r
        },
    ] {
        let fixture = HomePromotionFixture::new("thread:invalid-terminal").await;
        let cache = fixture.cache.clone();
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.add_exec_result_matcher("prepare-for-cache", result);
        let mut sandbox =
            MockSandbox::with_overrides(fixture.sandbox_id.to_string(), overrides.clone());
        assert!(
            prepare_home_image_from_active_sandbox(&mut sandbox, Some(fixture.promotion), "test")
                .await
                .is_none()
        );
        assert_eq!(overrides.exec_calls().len(), 1);
        assert!(cache.held_home_states().await.is_empty());
    }
}

#[tokio::test]
async fn terminal_cleanup_admits_publication_independently_of_idle_capacity() {
    let fixture = HomePromotionFixture::new("thread:home-no-history").await;
    let mut report = terminal_report();
    report.cleanup.after.available_bytes = 0;
    report.cleanup.after.available_inodes = 0;
    let overrides = Arc::new(MockSandboxOverrides::new());
    overrides.add_exec_result_matcher(
        "prepare-for-cache",
        ExecResult::new(0, serde_json::to_vec(&report).unwrap(), Vec::new()),
    );
    let mut sandbox = MockSandbox::with_overrides(fixture.sandbox_id.to_string(), overrides);
    let prepared =
        prepare_home_image_from_active_sandbox(&mut sandbox, Some(fixture.promotion), "test")
            .await
            .unwrap();
    sandbox.stop().await.unwrap();
    assert!(prepared.publish().await);
}

#[tokio::test]
async fn failed_unpark_or_freeze_never_returns_a_publishable_image() {
    for unpark_failure in [true, false] {
        let fixture = HomePromotionFixture::new("thread:terminal-failure").await;
        let overrides = Arc::new(MockSandboxOverrides::new());
        add_healthy_cache_preparation_matcher(&overrides);
        if unpark_failure {
            overrides.push_unpark_result(Err(sandbox::SandboxError::IdleTransition {
                transition: sandbox::SandboxIdleTransition::Unpark,
                message: "failed unpark".into(),
            }));
        } else {
            overrides.add_exec_matcher(ExecMatcher {
                pattern: "--freeze".into(),
                exit_code: 64,
                stdout: Vec::new(),
                stderr: b"freeze failed".to_vec(),
            });
        }
        let mut sandbox =
            MockSandbox::with_overrides(fixture.sandbox_id.to_string(), overrides.clone());
        let cache = fixture.cache.clone();
        assert!(
            prepare_home_image_from_parked_sandbox(&mut sandbox, Some(fixture.promotion), "test")
                .await
                .is_none()
        );
        assert_eq!(
            overrides.exec_calls().len(),
            if unpark_failure { 0 } else { 2 }
        );
        assert!(cache.held_home_states().await.is_empty());
    }
}

#[tokio::test]
async fn preparation_panic_and_abandoned_frozen_home_do_not_publish() {
    let fixture = HomePromotionFixture::new("thread:terminal-panic").await;
    let cache = fixture.cache.clone();
    let overrides = Arc::new(MockSandboxOverrides::new());
    overrides.add_exec_panic_matcher("prepare-for-cache", "synthetic helper panic");
    let mut sandbox = MockSandbox::with_overrides(fixture.sandbox_id.to_string(), overrides);
    assert!(
        prepare_home_image_from_active_sandbox(&mut sandbox, Some(fixture.promotion), "test")
            .await
            .is_none()
    );
    assert!(cache.held_home_states().await.is_empty());
    let fixture = HomePromotionFixture::new("thread:abandoned-frozen").await;
    let cache = fixture.cache.clone();
    let mut sandbox = super::test_support::mock_sandbox_ready_for_cache_preparation(
        fixture.sandbox_id.to_string(),
    );
    let prepared =
        prepare_home_image_from_active_sandbox(&mut sandbox, Some(fixture.promotion), "test")
            .await
            .unwrap();
    prepared.abandon("termination-unconfirmed").await;
    assert!(cache.held_home_states().await.is_empty());
}

#[tokio::test(start_paused = true)]
async fn active_sandbox_preparation_keeps_reclamation_active_until_publication_releases() {
    use crate::home_image_cache::{HomeCacheCheckoutResult, HomeImagePreparePolicy};

    let fixture = HomePromotionFixture::new("thread:active-reclamation-wait").await;
    let producer = fixture.promotion.run_id();
    let cache = fixture.cache.clone();
    let reuse_key = fixture.reuse_key.clone();
    let mut sandbox = super::test_support::mock_sandbox_ready_for_cache_preparation(
        fixture.sandbox_id.to_string(),
    );
    let prepared =
        prepare_home_image_from_active_sandbox(&mut sandbox, Some(fixture.promotion), "test")
            .await
            .unwrap();

    let request = HomePromotionFixture::checkout_request(&reuse_key);
    let mut checkout = Box::pin(cache.prepare_with_policy(
        request.clone(),
        HomeImagePreparePolicy::TryCacheWaitForLocalReclamation,
        Some(producer),
    ));
    cache
        .wait_for_reclamation_checkout(&request, checkout.as_mut(), 1)
        .await;
    tokio::time::advance(Duration::from_millis(80)).await;
    assert!(futures_util::poll!(checkout.as_mut()).is_pending());

    let published_at = tokio::time::Instant::now();
    let (published, lease) = tokio::join!(prepared.publish(), checkout);
    assert!(published);
    assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
    assert_eq!(
        lease.source_identity().unwrap().image_generation,
        producer.to_string()
    );
    assert_eq!(published_at.elapsed(), Duration::ZERO);
}
