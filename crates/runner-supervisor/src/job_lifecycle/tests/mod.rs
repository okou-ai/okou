use super::*;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

use async_trait::async_trait;
use guest_contracts::diagnostics::{
    AgentFramework, FailureClass, FailureDiagnostic, FailureReason, PromptMetadata,
};
use runner_executor::executor;
use sandbox::SandboxId;

use runner_lifecycle::active_runs::ActiveRuns;
use runner_lifecycle::resource_budget::{BudgetLease, ResourceBudget};
use runner_lifecycle::status::StatusTracker;
use runner_provider::{ExecutionJob, JobCandidate, JobProvider};
use runner_types::ids::RunId;
use runner_types::types::HeartbeatState;

use crate::idle_lifecycle::SharedIdlePool;
use crate::orphan_reap::OrphanedActiveRuns;
use crate::ownership::OwnershipTransitions;
use crate::tests::status_active_run_records;

#[test]
fn completion_reason_uses_diagnostic_for_generic_failure() {
    for (framework, class, reason, expected) in [
        (
            AgentFramework::ClaudeCode,
            FailureClass::CliNonzero,
            FailureReason::UsageLimit,
            RequestFailureReason::UsageLimit,
        ),
        (
            AgentFramework::Codex,
            FailureClass::CliNonzero,
            FailureReason::UnsupportedModel,
            RequestFailureReason::UnsupportedModel,
        ),
        (
            AgentFramework::Codex,
            FailureClass::CliExecutionError,
            FailureReason::HeartbeatFailed,
            RequestFailureReason::HeartbeatFailed,
        ),
        (
            AgentFramework::ClaudeCode,
            FailureClass::CliExecutionError,
            FailureReason::ToolTimeout,
            RequestFailureReason::ToolTimeout,
        ),
    ] {
        let diagnostic = FailureDiagnostic::new(
            class,
            framework,
            PromptMetadata::from_prompt("plain prompt"),
        )
        .with_failure_reason(reason);
        let failure = executor::ExecutionFailure::new(1, reason.as_str(), Some(diagnostic));

        assert_eq!(
            completion_failure_reason(1, false, Some(&failure)),
            Some(expected)
        );
    }
}

#[test]
fn completion_reason_preserves_finalization_failure_and_specific_causes() {
    let diagnostic = FailureDiagnostic::new(
        FailureClass::FinalizationFailed,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(0);
    let failure = executor::ExecutionFailure::new(
        1,
        "artifact manifest upload failed",
        Some(diagnostic.clone()),
    );
    assert_eq!(
        completion_failure_reason(1, false, Some(&failure)),
        Some(RequestFailureReason::FinalizationFailed)
    );

    let failure = failure.with_resource_diagnostics(Some(
        executor::ResourceFailureDiagnostics::from_failure_kind(
            executor::ResourceFailureKind::GuestMemoryOomKilled,
        ),
    ));
    assert_eq!(
        completion_failure_reason(1, false, Some(&failure)),
        Some(RequestFailureReason::GuestMemoryOomKilled)
    );

    let failure = executor::ExecutionFailure::new(
        1,
        "session history exceeded its size limit",
        Some(diagnostic.with_failure_reason(FailureReason::SessionHistoryLimit)),
    );
    assert_eq!(
        completion_failure_reason(1, false, Some(&failure)),
        Some(RequestFailureReason::SessionHistoryLimit)
    );
}

#[test]
fn completion_reason_reports_proven_rootfs_exhaustion() {
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_failure_reason(FailureReason::UsageLimit);
    for diagnostic in [None, Some(diagnostic)] {
        let failure = executor::ExecutionFailure::new(1, "Agent exited with code 1", diagnostic)
            .with_resource_diagnostics(Some(
                executor::ResourceFailureDiagnostics::from_failure_kind(
                    executor::ResourceFailureKind::GuestRootFilesystemFull,
                ),
            ));
        assert_eq!(
            completion_failure_reason(1, false, Some(&failure)),
            Some(RequestFailureReason::GuestRootFilesystemFull)
        );
        assert_eq!(completion_failure_reason(0, false, Some(&failure)), None);
        assert_eq!(completion_failure_reason(1, true, Some(&failure)), None);
    }
}

#[test]
fn completion_reason_does_not_infer_rootfs_exhaustion_from_error_text() {
    let failure = executor::ExecutionFailure::new(1, "No space left on device", None);
    assert_eq!(
        completion_failure_reason(1, false, Some(&failure)),
        Some(RequestFailureReason::Unknown)
    );
    let failure = executor::ExecutionFailure::new(1, "Agent process killed", None)
        .with_resource_diagnostics(Some(
            executor::ResourceFailureDiagnostics::from_failure_kind(
                executor::ResourceFailureKind::HostMemoryOomKilled,
            ),
        ));
    assert_eq!(
        completion_failure_reason(1, false, Some(&failure)),
        Some(RequestFailureReason::Unknown)
    );
}

#[test]
fn completion_reason_reports_proven_guest_oom_and_preserves_known_causes() {
    for (diagnostic, expected) in [
        (None, RequestFailureReason::GuestMemoryOomKilled),
        (
            Some(
                FailureDiagnostic::new(
                    FailureClass::CliNonzero,
                    AgentFramework::Pi,
                    PromptMetadata::from_prompt("plain prompt"),
                )
                .with_failure_reason(FailureReason::ProviderOverloaded),
            ),
            RequestFailureReason::ProviderOverloaded,
        ),
    ] {
        let failure = executor::ExecutionFailure::new(137, "Agent process killed", diagnostic)
            .with_resource_diagnostics(Some(
                executor::ResourceFailureDiagnostics::from_failure_kind(
                    executor::ResourceFailureKind::GuestMemoryOomKilled,
                ),
            ));
        assert_eq!(
            completion_failure_reason(137, false, Some(&failure)),
            Some(expected)
        );
        assert_eq!(completion_failure_reason(0, false, Some(&failure)), None);
        assert_eq!(completion_failure_reason(137, true, Some(&failure)), None);
    }
}

#[test]
fn completion_reason_reports_terminal_sandbox_dns_failure() {
    let failure = executor::ExecutionFailure {
        kind: executor::ExecutionFailureKind::SandboxDnsReadinessFailed,
        ..executor::ExecutionFailure::from_error("sandbox preparation failed")
    };
    assert_eq!(
        completion_failure_reason(1, false, Some(&failure)),
        Some(RequestFailureReason::SandboxDnsReadinessFailed)
    );
    assert_eq!(completion_failure_reason(0, false, Some(&failure)), None);
    assert_eq!(completion_failure_reason(1, true, Some(&failure)), None);
}

#[test]
fn completion_reason_uses_runner_kind_for_timeout_and_overrides_diagnostic() {
    let failure = executor::ExecutionFailure::runner_job_timeout(
        124,
        "execution timed out",
        None,
        Duration::from_secs(7200),
        Duration::from_secs(7200),
        None,
    );

    assert_eq!(
        completion_failure_reason(124, false, Some(&failure)),
        Some(RequestFailureReason::ExecutionTimeout)
    );

    let conflicting_diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_failure_reason(FailureReason::UsageLimit);
    let failure_with_conflicting_diagnostic = executor::ExecutionFailure::runner_job_timeout(
        124,
        "execution timed out",
        Some(conflicting_diagnostic),
        Duration::from_secs(7200),
        Duration::from_secs(7200),
        None,
    )
    .with_resource_diagnostics(Some(
        executor::ResourceFailureDiagnostics::from_failure_kind(
            executor::ResourceFailureKind::GuestRootFilesystemFull,
        ),
    ));

    assert_eq!(
        completion_failure_reason(124, false, Some(&failure_with_conflicting_diagnostic)),
        Some(RequestFailureReason::ExecutionTimeout)
    );
}

#[test]
fn completion_reason_omits_success_and_cancellation() {
    let failure = executor::ExecutionFailure::runner_job_timeout(
        124,
        "execution timed out",
        None,
        Duration::from_secs(7200),
        Duration::from_secs(7200),
        None,
    );

    assert_eq!(completion_failure_reason(0, false, None), None);
    assert_eq!(completion_failure_reason(124, true, Some(&failure)), None);
}

fn test_budget_lease() -> (Arc<ResourceBudget>, BudgetLease) {
    let budget = Arc::new(ResourceBudget::new(8, 32768, 1.0, 0));
    let lease = ResourceBudget::try_reserve_lease(&budget, 2, 4096).unwrap();
    (budget, lease)
}
async fn status_active_run_count(path: &std::path::Path) -> usize {
    let raw = tokio::fs::read_to_string(path).await.unwrap();
    let status: serde_json::Value = serde_json::from_str(&raw).unwrap();
    status["active_runs"].as_array().unwrap().len()
}
#[derive(Default)]
struct CompletionAuthProvider {
    auth_matches: AtomicBool,
    request: std::sync::Mutex<Option<CompleteRequest>>,
    heartbeats: std::sync::Mutex<Vec<(RunId, tokio::time::Instant)>>,
}

#[async_trait]
impl JobProvider for CompletionAuthProvider {
    fn local_source(
        self: std::sync::Arc<Self>,
    ) -> Option<std::sync::Arc<dyn runner_provider::LocalJobSource>> {
        Some(self)
    }

    async fn heartbeat_deferred_run(&self, run_id: RunId, _: &CompletionAuth) {
        self.heartbeats
            .lock()
            .unwrap()
            .push((run_id, tokio::time::Instant::now()));
        tokio::time::sleep(Duration::from_secs(10)).await;
    }

    async fn complete(&self, request: CompleteRequest, completion_auth: CompletionAuth) {
        self.auth_matches.store(
            completion_auth
                .into_sandbox_token(request.run_id)
                .is_ok_and(|token| token == "completion-token"),
            Ordering::SeqCst,
        );
        *self.request.lock().unwrap() = Some(request);
    }

    async fn heartbeat(&self, _state: &HeartbeatState) -> runner_provider::ProviderResult<()> {
        Ok(())
    }

    async fn shutdown(&self) {}
}

#[async_trait::async_trait]
impl runner_provider::LocalJobSource for CompletionAuthProvider {
    async fn discover(&self) -> Option<JobCandidate> {
        None
    }
    async fn claim(&self, _candidate: JobCandidate) -> Option<ExecutionJob> {
        None
    }
}

struct SequencingProvider {
    timing: CompletionReportTiming,
    events: Arc<std::sync::Mutex<Vec<&'static str>>>,
    reports: Arc<AtomicUsize>,
    report_started: Arc<tokio::sync::Notify>,
    finalized: Arc<tokio::sync::Notify>,
    report_release: Option<Arc<tokio::sync::Notify>>,
}

#[async_trait]
impl JobProvider for SequencingProvider {
    fn local_source(
        self: std::sync::Arc<Self>,
    ) -> Option<std::sync::Arc<dyn runner_provider::LocalJobSource>> {
        Some(self)
    }

    async fn complete(&self, _request: CompleteRequest, _auth: CompletionAuth) {
        self.reports.fetch_add(1, Ordering::SeqCst);
        self.events.lock().unwrap().push("report_started");
        self.report_started.notify_one();
        if matches!(
            self.timing,
            CompletionReportTiming::ConcurrentWithFinalization
        ) {
            self.finalized.notified().await;
        }
        if let Some(release) = &self.report_release {
            release.notified().await;
        }
        self.events.lock().unwrap().push("report_finished");
    }
    fn completion_report_timing(&self) -> CompletionReportTiming {
        self.timing
    }
    async fn heartbeat(&self, _state: &HeartbeatState) -> runner_provider::ProviderResult<()> {
        Ok(())
    }
    async fn shutdown(&self) {}
}

#[async_trait::async_trait]
impl runner_provider::LocalJobSource for SequencingProvider {
    async fn discover(&self) -> Option<JobCandidate> {
        None
    }
    async fn claim(&self, _candidate: JobCandidate) -> Option<ExecutionJob> {
        None
    }
}

enum HomeStatus {
    Healthy,
    HealthyFailure,
    Deferred,
    MissingOutputs,
    UnavailableReport,
    Full,
}

impl HomeStatus {
    fn prepare(&self, payload: &mut CompletionPayload) {
        payload.failure_reason = match self {
            Self::UnavailableReport | Self::HealthyFailure => {
                Some(RequestFailureReason::FinalizationFailed)
            }
            Self::Full => Some(RequestFailureReason::GuestHomeFilesystemFull),
            _ => None,
        };
        payload.exit_code = i32::from(payload.failure_reason.is_some());
        payload.deferred_completion = match self {
            Self::Deferred => Some(
                serde_json::from_value(serde_json::json!({
                    "guest":{"exitCode":0, "outputs":{"completion":{}}}
                }))
                .unwrap(),
            ),
            Self::MissingOutputs => Some(
                serde_json::from_value(serde_json::json!({
                    "guest":{"exitCode":1, "failureReason":"finalization_failed", "outputs":{"lastEventSequence":9}}
                }))
                .unwrap(),
            ),
            Self::UnavailableReport => Some(DeferredCompletion::Runner),
            _ => None,
        };
    }
}

async fn assert_completion_order(timing: CompletionReportTiming, home: HomeStatus) {
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    let (budget, lease) = test_budget_lease();
    let dir = tempfile::tempdir().unwrap();
    let status_path = dir.path().join("status.json");
    let status = StatusTracker::new(status_path.clone(), 4, None, None);
    status.add_run(run_id, sandbox_id).await.unwrap();
    let events = Arc::new(std::sync::Mutex::new(Vec::new()));
    let reports = Arc::new(AtomicUsize::new(0));
    let provider = SequencingProvider {
        timing,
        events: Arc::clone(&events),
        reports: Arc::clone(&reports),
        report_started: Arc::new(tokio::sync::Notify::new()),
        finalized: Arc::new(tokio::sync::Notify::new()),
        report_release: None,
    };
    let expected = match home {
        HomeStatus::Healthy | HomeStatus::HealthyFailure => timing,
        HomeStatus::Deferred
        | HomeStatus::MissingOutputs
        | HomeStatus::UnavailableReport
        | HomeStatus::Full => CompletionReportTiming::AfterFinalization,
    };
    let finalize = || {
        events.lock().unwrap().push("finalize_constructed");
        async {
            events.lock().unwrap().push("finalize_started");
            if matches!(expected, CompletionReportTiming::ConcurrentWithFinalization) {
                provider.report_started.notified().await;
            }
            events.lock().unwrap().push("finalize_finished");
            provider.finalized.notify_one();
            FinalizationReady::new(BudgetOwnership::active(ActiveBudgetLease::new(lease)))
        }
    };
    let mut payload = CompletionPayload::new(
        run_id,
        0,
        None,
        None,
        sandbox_id,
        CompletionAuth::sandbox_token(run_id, "completion-token".to_owned()),
    );
    home.prepare(&mut payload);
    let completion = payload.report_with_finalization(&provider, finalize);
    assert!(events.lock().unwrap().is_empty());
    assert_eq!(budget.allocated().2, 1);
    assert_eq!(status_active_run_count(&status_path).await, 1);
    let (_report, ready) = tokio::time::timeout(Duration::from_secs(2), completion)
        .await
        .expect("report/finalization ordering must not deadlock");
    assert_eq!(reports.load(Ordering::SeqCst), 1);
    assert_eq!(status_active_run_count(&status_path).await, 1);
    assert_eq!(
        budget.allocated().2,
        1,
        "report must precede active budget release"
    );
    let recorded = events.lock().unwrap().clone();
    assert_eq!(recorded[0], "finalize_constructed");
    match expected {
        CompletionReportTiming::ConcurrentWithFinalization => {
            assert_eq!(recorded.len(), 5);
            let position = |event| {
                recorded
                    .iter()
                    .position(|recorded| *recorded == event)
                    .unwrap()
            };
            assert!(position("report_started") < position("finalize_finished"));
            assert!(position("finalize_started") < position("report_finished"));
            assert!(position("finalize_finished") < position("report_finished"));
        }
        CompletionReportTiming::AfterFinalization => {
            assert_eq!(
                recorded,
                [
                    "finalize_constructed",
                    "finalize_started",
                    "finalize_finished",
                    "report_started",
                    "report_finished"
                ]
            );
        }
    }
    let cleanup = RunCleanupState::new();
    ready
        .settle(
            RunSandbox::new(run_id, sandbox_id),
            &OwnershipTransitions::new(&status),
            &cleanup,
        )
        .await;
    assert_eq!(status_active_run_count(&status_path).await, 0);
    assert_eq!(budget.allocated().2, 0);
}

#[tokio::test]
async fn completion_reports_concurrently_with_finalization_before_settlement() {
    assert_completion_order(
        CompletionReportTiming::ConcurrentWithFinalization,
        HomeStatus::Healthy,
    )
    .await;
}

#[tokio::test]
async fn completion_reports_after_finalization_before_settlement() {
    assert_completion_order(
        CompletionReportTiming::AfterFinalization,
        HomeStatus::Healthy,
    )
    .await;
}

#[tokio::test]
async fn home_recovery_finishes_before_api_completion_even_when_output_preparation_failed() {
    let api = CompletionReportTiming::ConcurrentWithFinalization;
    assert_completion_order(api, HomeStatus::HealthyFailure).await;
    assert_completion_order(api, HomeStatus::Deferred).await;
    assert_completion_order(api, HomeStatus::MissingOutputs).await;
    assert_completion_order(api, HomeStatus::UnavailableReport).await;
    assert_completion_order(api, HomeStatus::Full).await;
}

#[tokio::test(start_paused = true)]
async fn slow_home_publication_refreshes_only_the_deferred_run_without_delaying_completion() {
    use tokio::time::{Instant, sleep};
    for (home, seconds) in [
        (HomeStatus::Healthy, 130),
        (HomeStatus::Deferred, 1),
        (HomeStatus::Deferred, 130),
        (HomeStatus::UnavailableReport, 130),
        (HomeStatus::Full, 600),
    ] {
        let provider = CompletionAuthProvider::default();
        let run_id = RunId::new_v4();
        let full = matches!(home, HomeStatus::Full);
        let mut payload = CompletionPayload::new(
            run_id,
            0,
            None,
            None,
            SandboxId::new_v4(),
            CompletionAuth::sandbox_token(run_id, "completion-token".to_owned()),
        );
        home.prepare(&mut payload);
        let started = Instant::now();
        let (_, ready) = payload
            .report_with_finalization(&provider, || async {
                sleep(Duration::from_secs(seconds)).await;
                assert!(provider.request.lock().unwrap().is_none());
                Instant::now()
            })
            .await;
        // At 130s a request is in flight. Neither that request nor a future
        // timer tick should delay reporting or survive finalization.
        assert_eq!(Instant::now(), ready);
        assert!(provider.auth_matches.load(Ordering::SeqCst));
        if matches!(home, HomeStatus::UnavailableReport) {
            let sent = provider.request.into_inner().unwrap().unwrap();
            assert_eq!(sent.exit_code, 1);
            assert_eq!(
                sent.failure_reason,
                Some(RequestFailureReason::FinalizationFailed)
            );
            assert!(sent.guest.is_none());
        }
        let beats = provider.heartbeats.into_inner().unwrap();
        if matches!(home, HomeStatus::Healthy) || seconds == 1 {
            assert!(beats.is_empty());
            continue;
        }
        assert!(beats.iter().all(|(id, _)| *id == run_id));
        let first = beats
            .first()
            .expect("a slow Home publication needs Run heartbeats");
        assert!(first.1 - started < Duration::from_secs(20));
        assert!(
            beats
                .windows(2)
                .all(|pair| pair[1].1 - pair[0].1 < Duration::from_secs(60))
        );
        let last = beats.last().unwrap().1;
        if full {
            assert!(last - started < Duration::from_secs(300));
            assert!(last - started > Duration::from_secs(240));
        } else {
            assert!(ready - last < Duration::from_secs(10));
        }
    }
}

#[tokio::test]
async fn completed_claimed_run_settles_after_reporting_and_records_release() {
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    let (budget, lease) = test_budget_lease();
    let dir = tempfile::tempdir().unwrap();
    let status_path = dir.path().join("status.json");
    let status = StatusTracker::new(status_path.clone(), 4, None, None);
    status.add_run(run_id, sandbox_id).await.unwrap();
    let active_runs = ActiveRuns::new(Arc::new(tokio::sync::Notify::new()));
    let active_run_guard =
        active_runs.register(run_id, Some("reuse-key".to_owned()), "test".to_owned());
    let reports = Arc::new(AtomicUsize::new(0));
    let provider = SequencingProvider {
        timing: CompletionReportTiming::AfterFinalization,
        events: Arc::new(std::sync::Mutex::new(Vec::new())),
        reports: Arc::clone(&reports),
        report_started: Arc::new(tokio::sync::Notify::new()),
        finalized: Arc::new(tokio::sync::Notify::new()),
        report_release: Some(Arc::new(tokio::sync::Notify::new())),
    };
    let telemetry = JobTelemetry::new(run_id, None);
    let finalized = move || async move {
        FinalizedJob {
            finalization_ready: FinalizationReady::new(BudgetOwnership::active(
                ActiveBudgetLease::new(lease),
            )),
            telemetry,
        }
    };
    let cleanup = RunCleanupState::new();
    let completion = CompletionPayload::new(
        run_id,
        0,
        None,
        None,
        sandbox_id,
        CompletionAuth::sandbox_token(run_id, "completion-token".to_owned()),
    )
    .complete_execution_run(&provider, finalized, &status, active_run_guard, &cleanup);
    tokio::pin!(completion);
    tokio::time::timeout(Duration::from_secs(2), async {
        tokio::select! {
            _ = completion.as_mut() => panic!("completion must await provider reporting"),
            _ = provider.report_started.notified() => {}
        }
    })
    .await
    .expect("finalization must reach provider reporting");
    assert_eq!(budget.allocated().2, 1);
    assert_eq!(status_active_run_count(&status_path).await, 1);
    assert!(active_runs.contains(run_id));
    assert_eq!(
        cleanup.disposition(),
        RunCleanupDisposition::ActiveOrUnknown
    );
    provider.report_release.as_ref().unwrap().notify_one();
    let result = completion.await;
    assert_eq!(reports.load(Ordering::SeqCst), 1);
    assert_eq!(status_active_run_count(&status_path).await, 0);
    assert_eq!(budget.allocated().2, 0);
    assert!(!active_runs.contains(run_id));
    assert_eq!(cleanup.disposition(), RunCleanupDisposition::StatusRemoved);
    let ops = result.pending_ops_snapshot();
    assert!(
        ops.iter()
            .any(|op| op.0 == "runner_host_completion_fallback")
    );
    assert!(
        ops.iter()
            .any(|op| op.0 == "runner_active_reuse_key_released")
    );
}

async fn assert_dropped_completion_keeps_recovery_status(poll_finalization: bool) {
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    let (budget, lease) = test_budget_lease();
    let dir = tempfile::tempdir().unwrap();
    let status_path = dir.path().join("status.json");
    let status = StatusTracker::new(status_path.clone(), 4, None, None);
    status.add_run(run_id, sandbox_id).await.unwrap();
    let active_runs = ActiveRuns::new(Arc::new(tokio::sync::Notify::new()));
    let active_run_guard =
        active_runs.register(run_id, Some("reuse-key".to_owned()), "test".to_owned());
    let reports = Arc::new(AtomicUsize::new(0));
    let provider = SequencingProvider {
        timing: CompletionReportTiming::AfterFinalization,
        events: Arc::new(std::sync::Mutex::new(Vec::new())),
        reports: Arc::clone(&reports),
        report_started: Arc::new(tokio::sync::Notify::new()),
        finalized: Arc::new(tokio::sync::Notify::new()),
        report_release: None,
    };
    let telemetry = JobTelemetry::new(run_id, None);
    let constructions = Arc::new(AtomicUsize::new(0));
    let construction_count = Arc::clone(&constructions);
    let entered = Arc::new(tokio::sync::Notify::new());
    let finalizer_entered = Arc::clone(&entered);
    let make_finalization = move || {
        construction_count.fetch_add(1, Ordering::SeqCst);
        async move {
            let ready =
                FinalizationReady::new(BudgetOwnership::active(ActiveBudgetLease::new(lease)));
            finalizer_entered.notify_one();
            std::future::pending::<()>().await;
            FinalizedJob {
                finalization_ready: ready,
                telemetry,
            }
        }
    };
    let cleanup = RunCleanupState::new();
    {
        let completion = CompletionPayload::new(
            run_id,
            0,
            None,
            None,
            sandbox_id,
            CompletionAuth::sandbox_token(run_id, "completion-token".to_owned()),
        )
        .complete_execution_run(
            &provider,
            make_finalization,
            &status,
            active_run_guard,
            &cleanup,
        );
        tokio::pin!(completion);
        assert_eq!(constructions.load(Ordering::SeqCst), 0);
        if poll_finalization {
            tokio::time::timeout(Duration::from_secs(2), async {
                tokio::select! {
                    _ = completion.as_mut() => panic!("finalization must remain pending"),
                    _ = entered.notified() => {}
                }
            })
            .await
            .expect("finalization must start when completion is polled");
        }
        assert_eq!(budget.allocated().2, 1);
        assert_eq!(status_active_run_count(&status_path).await, 1);
        assert!(active_runs.contains(run_id));
    }
    assert_eq!(
        constructions.load(Ordering::SeqCst),
        usize::from(poll_finalization)
    );
    assert_eq!(reports.load(Ordering::SeqCst), 0);
    assert_eq!(budget.allocated().2, 0);
    assert!(!active_runs.contains(run_id));
    assert_eq!(status_active_run_count(&status_path).await, 1);
    assert_eq!(
        cleanup.disposition(),
        RunCleanupDisposition::ActiveOrUnknown
    );
}

#[tokio::test]
async fn unpolled_completion_drops_inputs_without_finalizing_or_clearing_recovery_status() {
    assert_dropped_completion_keeps_recovery_status(false).await;
}

#[tokio::test]
async fn pending_completion_drops_finalizer_without_clearing_recovery_status() {
    assert_dropped_completion_keeps_recovery_status(true).await;
}

#[tokio::test]
async fn panic_recovery_keeps_unknown_active_run_and_orphan_evidence() {
    let dir = tempfile::tempdir().unwrap();
    let status_path = dir.path().join("status.json");
    let status = StatusTracker::new(status_path.clone(), 4, None, None);
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    status.add_run(run_id, sandbox_id).await.unwrap();
    let idle_pool: SharedIdlePool = Arc::new(tokio::sync::Mutex::new(
        runner_lifecycle::idle_pool::IdlePool::new(runner_lifecycle::idle_pool::IdlePoolConfig {
            max_idle: 2,
        }),
    ));
    let orphans = OrphanedActiveRuns::new();
    recover_panicked_run(
        RunSandbox::new(run_id, sandbox_id),
        &status,
        &idle_pool,
        &RunCleanupState::new(),
        &orphans,
    )
    .await;
    assert_eq!(status_active_run_count(&status_path).await, 1);
    assert_eq!(orphans.len(), 1);
}

#[tokio::test]
async fn finalization_ready_settles_active_status_and_budget() {
    let (budget, lease) = test_budget_lease();
    let dir = tempfile::tempdir().unwrap();
    let status_path = dir.path().join("status.json");
    let status = StatusTracker::new(status_path.clone(), 4, None, None);
    let ownership = OwnershipTransitions::new(&status);
    let cleanup_state = RunCleanupState::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    status.add_run(run_id, sandbox_id).await.unwrap();

    FinalizationReady::new(BudgetOwnership::active(ActiveBudgetLease::new(lease)))
        .settle(
            RunSandbox::new(run_id, sandbox_id),
            &ownership,
            &cleanup_state,
        )
        .await;

    assert_eq!(
        status_active_run_count(&status_path).await,
        0,
        "active status removal should complete before active budget release returns",
    );
    assert_eq!(
        cleanup_state.disposition(),
        RunCleanupDisposition::StatusRemoved,
    );
    assert_eq!(budget.allocated().2, 0);
}

#[tokio::test]
async fn completion_payload_forwards_completion_auth() {
    let provider = CompletionAuthProvider::default();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();

    let _ = CompletionPayload::new(
        run_id,
        1,
        Some(RequestFailureReason::InputTooLarge),
        Some("Codex input exceeded the app-server limit".to_string()),
        sandbox_id,
        CompletionAuth::sandbox_token(run_id, "completion-token".to_string()),
    )
    .report(&provider)
    .await;

    assert!(
        provider.auth_matches.load(Ordering::SeqCst),
        "completion payload auth must be forwarded to provider.complete"
    );
    assert_eq!(
        provider
            .request
            .into_inner()
            .unwrap()
            .unwrap()
            .failure_reason,
        Some(RequestFailureReason::InputTooLarge)
    );
}

#[tokio::test]
async fn deferred_agent_oom_fills_only_the_matching_unknown_guest_failure() {
    use serde_json::json;

    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    let oom = Some(RequestFailureReason::GuestMemoryOomKilled);
    let unknown = Some(RequestFailureReason::Unknown);
    let known = Some(RequestFailureReason::HeartbeatFailed);
    for (host_reason, guest_exit, guest_reason, expected) in [
        (oom, 137, unknown, oom),
        (oom, 137, known, known),
        (oom, 137, None, None), // Guest cancellation omits the reason.
        (oom, 0, None, None),
        (oom, 1, unknown, unknown),
        (unknown, 137, unknown, unknown),
    ] {
        let provider = CompletionAuthProvider::default();
        let mut payload = CompletionPayload::new(
            run_id,
            137,
            host_reason,
            None,
            sandbox_id,
            CompletionAuth::sandbox_token(run_id, "completion-token".to_string()),
        );
        payload.deferred_completion = Some(
            serde_json::from_value(json!({
                "guest": {
                    "exitCode": guest_exit,
                    "failureReason": guest_reason,
                    "outputs": {"completion": {}, "lastEventSequence": 9}
                }
            }))
            .unwrap(),
        );

        let _ = payload.report(&provider).await;
        let request = provider.request.into_inner().unwrap().unwrap();
        assert_eq!(request.exit_code, guest_exit);
        assert_eq!(request.failure_reason, expected);
        let outputs = request.guest.unwrap();
        assert_eq!(outputs.last_event_sequence, Some(9));
        assert!(outputs.completion.is_some());
    }
}

#[tokio::test]
async fn deferred_completion_preserves_the_guest_result_when_host_diagnostics_disagree() {
    use serde_json::json;
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    // The diagnostic file could not be written, or post-job cleanup failed.
    for (terminal, writeback) in [
        (
            json!({"exitCode": 42, "failureReason": "provider_rate_limited"}),
            true,
        ),
        (
            json!({"exitCode": 42, "failureReason": "provider_rate_limited"}),
            false,
        ),
        (
            json!({"exitCode": 1, "failureReason": "finalization_failed"}),
            false,
        ),
        (json!({"exitCode": 1}), true),
        (json!({"exitCode": 1}), false),
        (json!({"exitCode": 0}), true),
    ] {
        let provider = CompletionAuthProvider::default();
        let mut payload = CompletionPayload::new(
            run_id,
            1,
            Some(RequestFailureReason::Unknown),
            Some("local cleanup failed".into()),
            sandbox_id,
            CompletionAuth::sandbox_token(run_id, "completion-token".to_string()),
        );
        let mut result = terminal.clone();
        result["outputs"] =
            json!({"completion":writeback.then(|| json!({})), "lastEventSequence":9});
        payload.deferred_completion =
            Some(serde_json::from_value(json!({"guest":result})).unwrap());
        let _ = payload.report(&provider).await;
        let request = provider.request.into_inner().unwrap().unwrap();
        let mut expected = terminal;
        expected["runId"] = json!(run_id);
        expected["sandboxId"] = json!(sandbox_id);
        if writeback {
            expected["completion"] = json!({});
        }
        expected["lastEventSequence"] = json!(9);
        assert_eq!(serde_json::to_value(request).unwrap(), expected);
    }
}

#[tokio::test]
async fn finalization_ready_idle_owned_does_not_release_idle_park_budget() {
    let (budget, lease) = test_budget_lease();
    let idle_park_lease = ActiveBudgetLease::new(lease).into_idle_park_lease();
    let dir = tempfile::tempdir().unwrap();
    let status_path = dir.path().join("status.json");
    let status = StatusTracker::new(status_path.clone(), 4, None, None);
    let ownership = OwnershipTransitions::new(&status);
    let cleanup_state = RunCleanupState::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    status.add_run(run_id, sandbox_id).await.unwrap();

    FinalizationReady::new(BudgetOwnership::idle_owned())
        .settle(
            RunSandbox::new(run_id, sandbox_id),
            &ownership,
            &cleanup_state,
        )
        .await;

    assert_eq!(
        budget.allocated().2,
        1,
        "idle-owned completion must not release the park candidate budget",
    );
    assert_eq!(
        cleanup_state.disposition(),
        RunCleanupDisposition::StatusRemoved,
    );
    drop(idle_park_lease);
    assert_eq!(budget.allocated().2, 0);
}

#[tokio::test]
async fn finalization_ready_does_not_remove_reinserted_active_run() {
    let (budget, lease) = test_budget_lease();
    let dir = tempfile::tempdir().unwrap();
    let status_path = dir.path().join("status.json");
    let status = StatusTracker::new(status_path.clone(), 4, None, None);
    let ownership = OwnershipTransitions::new(&status);
    let cleanup_state = RunCleanupState::new();
    let run_id = RunId::new_v4();
    let completed_sandbox_id = SandboxId::new_v4();
    let current_sandbox_id = SandboxId::new_v4();
    status.add_run(run_id, completed_sandbox_id).await.unwrap();
    status.add_run(run_id, current_sandbox_id).await.unwrap();

    FinalizationReady::new(BudgetOwnership::active(ActiveBudgetLease::new(lease)))
        .settle(
            RunSandbox::new(run_id, completed_sandbox_id),
            &ownership,
            &cleanup_state,
        )
        .await;

    assert_eq!(
        status_active_run_records(&status_path).await,
        vec![(run_id.to_string(), current_sandbox_id.to_string())],
    );
    assert_eq!(
        cleanup_state.disposition(),
        RunCleanupDisposition::StatusRemoved,
    );
    assert_eq!(budget.allocated().2, 0);
}

#[tokio::test]
async fn rejected_park_budget_is_recovered_as_active_and_released_after_settlement() {
    let (budget, lease) = test_budget_lease();
    let dir = tempfile::tempdir().unwrap();
    let status_path = dir.path().join("status.json");
    let status = StatusTracker::new(status_path.clone(), 4, None, None);
    let ownership = OwnershipTransitions::new(&status);
    let cleanup_state = RunCleanupState::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    status.add_run(run_id, sandbox_id).await.unwrap();

    FinalizationReady::new(BudgetOwnership::active(
        ActiveBudgetLease::from_idle_park_lease(lease),
    ))
    .settle(
        RunSandbox::new(run_id, sandbox_id),
        &ownership,
        &cleanup_state,
    )
    .await;

    assert_eq!(budget.allocated().2, 0);
}

#[test]
fn active_budget_drop_releases_budget_as_raii_fallback() {
    let (budget, lease) = test_budget_lease();
    drop(ActiveBudgetLease::new(lease));
    assert_eq!(budget.allocated().2, 0);
}

#[test]
fn run_cleanup_state_does_not_downgrade_precise_ownership() {
    let state = RunCleanupState::new();

    state.mark_idle_pool_owned();
    state.mark_destroy_completed();
    assert_eq!(state.disposition(), RunCleanupDisposition::IdlePoolOwned);

    state.mark_status_removed();
    state.mark_idle_pool_owned();
    assert_eq!(state.disposition(), RunCleanupDisposition::StatusRemoved);
}

#[test]
fn run_cleanup_state_tracks_direct_handoff_ownership() {
    let state = RunCleanupState::new();

    state.mark_handoff_owned();
    assert_eq!(state.disposition(), RunCleanupDisposition::HandoffOwned);

    state.mark_destroy_completed();
    assert_eq!(state.disposition(), RunCleanupDisposition::HandoffOwned);
}
