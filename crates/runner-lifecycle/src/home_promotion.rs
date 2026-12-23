//! Terminal preparation of a generation-owned raw home image.

use std::panic::AssertUnwindSafe;
use std::time::Duration;

use api_contracts::generated::constants::runners::paths::CANONICAL_GUEST_HOME_DIR;
use futures_util::FutureExt;
use guest_contracts::guest_binary::AGENT_PATH;
use guest_contracts::home_cache_history::{
    SessionRecoveryReport, TerminalHomeCachePreparationReport, TerminalHomeCachePreparationRequest,
    session_recovery_exit as exit,
};
use runner_host::home_observation::HomeObservationOutcome;
use sandbox::{EXEC_OUTPUT_LIMIT_64_KIB, ExecRequest, ExecTermination, Sandbox};
use tokio::time::{Instant, timeout_at};
use tracing::{Level, warn};

use crate::error::LifecycleError;
use crate::helper_exec::{format_helper_exec_failure, helper_exec_succeeded};
use crate::home_image_cache::timing::{HomePhase, HomePhaseTimer};
use crate::home_image_cache::{
    HomeCacheTerminalStatus, HomeImagePromotionContext, HomeImagePromotionOutcome,
    HomeReclamationGuard,
};
use crate::home_mount::{ensure_home_drive_mounted, freeze_home_drive};

const TERMINAL_CACHE_PREPARATION_TIMEOUT: Duration = Duration::from_secs(10);
// Staging, replacing the drive and installing share one budget. An
// unfinished switch dirties the VM and the terminal owner destroys it.
const SESSION_MIGRATION_TIMEOUT: Duration = Duration::from_secs(10);

enum HomePromotionAction {
    Promoted,
    PreservedExisting,
    AbandonUnpublished,
}

/// A frozen home whose sandbox must be successfully terminated before publication.
///
/// Callers must never thaw, resume, hand off or return this sandbox to an idle pool.
#[must_use = "terminate the sandbox, then publish or abandon the prepared home"]
pub struct PreparedHomeImagePromotion {
    // Retire lock custody before announcing that reclamation stopped.
    promotion: HomeImagePromotionContext,
    _reclamation: Option<HomeReclamationGuard>,
    reason: &'static str,
}

/// Diagnostic observer only; dropping it does not cancel or release termination.
pub struct HomeTerminationTiming(HomePhaseTimer);

impl HomeTerminationTiming {
    pub fn finish(self, stopped: bool) {
        self.0.finish(if stopped {
            HomeObservationOutcome::Completed
        } else {
            HomeObservationOutcome::Failed
        });
    }
}

/// Prepares the home image during terminal teardown of an active sandbox.
///
/// You must own the sandbox lifecycle exclusively and finish all reads of
/// private runtime files before calling this function.
///
/// If `promotion` is `None`, this returns `None` without touching the sandbox.
/// With a context, cleanup may remove the current and retained runtime
/// directories before a capacity check or freeze fails. Returning `None`
/// does not roll back cleanup or make the sandbox safe to reuse.
///
/// Terminate the sandbox even on `None`. If you receive a
/// [`PreparedHomeImagePromotion`], [publish](PreparedHomeImagePromotion::publish)
/// the frozen home only after successful termination or
/// [abandon](PreparedHomeImagePromotion::abandon) it. Always destroy the sandbox.
pub async fn prepare_home_image_from_active_sandbox(
    sandbox: &mut dyn Sandbox,
    promotion: Option<HomeImagePromotionContext>,
    reason: &'static str,
) -> Option<PreparedHomeImagePromotion> {
    let promotion = promotion?;
    let reclamation = promotion.begin_reclamation();
    prepare_terminal_home(sandbox, promotion, reclamation, reason).await
}

async fn prepare_terminal_home(
    sandbox: &mut dyn Sandbox,
    promotion: HomeImagePromotionContext,
    reclamation: Option<HomeReclamationGuard>,
    reason: &'static str,
) -> Option<PreparedHomeImagePromotion> {
    // Drop the promotion before its marker if preparation is cancelled.
    let _reclamation = reclamation;
    let mut promotion = promotion;
    // Existing terminal callers have finished finalization/identity/log readers
    // and own the sandbox exclusively. The helper cleans all
    // managed private namespaces before any terminal recovery or freeze.
    let result = AssertUnwindSafe(async {
        // A privileged workload could have replaced the visible mount since
        // startup. Cleanup must cover the actual home filesystem, never
        // a same-device subtree whose hidden private namespaces would survive.
        let timing = promotion.start_timing(HomePhase::TerminalMount);
        let mounted = ensure_home_drive_mounted(sandbox, promotion.run_id()).await;
        timing.finish(if mounted.is_ok() {
            HomeObservationOutcome::Completed
        } else {
            HomeObservationOutcome::Failed
        });
        mounted.map_err(|failure| failure.error)?;
        if !prepare_terminal_cache_runtime(sandbox, &mut promotion).await? {
            return Ok(false);
        }
        let timing = promotion.start_timing(HomePhase::TerminalFreeze);
        let frozen = freeze_home_drive(sandbox, promotion.run_id()).await;
        timing.finish(if frozen.is_ok() {
            HomeObservationOutcome::Completed
        } else {
            HomeObservationOutcome::Failed
        });
        frozen?;
        Ok(true)
    })
    .catch_unwind()
    .await;
    match result {
        Ok(Ok(true)) => Some(PreparedHomeImagePromotion {
            promotion,
            _reclamation,
            reason,
        }),
        Ok(Ok(false)) => {
            abandon_unpublished_home_promotion(Some(promotion), reason).await;
            None
        }
        Ok(Err(error)) => {
            log_guest_operation_failure(&promotion, reason, &error);
            abandon_unpublished_home_promotion(Some(promotion), reason).await;
            None
        }
        Err(_) => {
            warn!(run_id = %promotion.run_id(), reason, "home image preparation panicked");
            promotion
                .observe_publication(HomeObservationOutcome::Failed, "guest_preparation_panicked");
            abandon_unpublished_home_promotion(Some(promotion), reason).await;
            None
        }
    }
}

fn log_guest_operation_failure(
    promotion: &HomeImagePromotionContext,
    reason: &'static str,
    error: &LifecycleError,
) {
    let skipped_after_cancellation = promotion.terminal_status()
        == HomeCacheTerminalStatus::Cancelled
        && matches!(
            error,
            LifecycleError::Sandbox(sandbox::SandboxError::Operation {
                reason: sandbox::SandboxOperationReason::GuestConnectionUnavailable,
                ..
            })
        );
    macro_rules! emit {
        ($level:expr) => {
            tracing::event!($level, run_id = %promotion.run_id(), sandbox_id = %promotion.sandbox_id(),
                profile_name = promotion.profile_name(), reason, skipped_after_cancellation, error = %error,
                "home image publication rejected because guest preparation failed");
        };
    }
    if skipped_after_cancellation {
        promotion.observe_publication(
            HomeObservationOutcome::Skipped,
            "cancelled_guest_unavailable",
        );
        emit!(Level::INFO);
    } else {
        promotion.observe_publication(HomeObservationOutcome::Failed, "guest_preparation_failed");
        emit!(Level::WARN);
    }
}

pub(crate) async fn prepare_terminal_cache_runtime(
    sandbox: &mut dyn Sandbox,
    promotion: &mut HomeImagePromotionContext,
) -> crate::error::LifecycleResult<bool> {
    let timing = promotion.start_timing(HomePhase::TerminalPreparation);
    let current_runtime_dir = guest_contracts::runtime_paths::run_dir_for_home(
        CANONICAL_GUEST_HOME_DIR,
        &promotion.run_id().to_string(),
    )
    .map_err(|error| LifecycleError::Internal(format!("resolve terminal runtime scope: {error}")))?
    .to_string_lossy()
    .into_owned();
    let request = TerminalHomeCachePreparationRequest {
        current_runtime_dir,
        retained_runtime_dir: None,
    };
    let request_bytes = serde_json::to_vec(&request).map_err(|error| {
        LifecycleError::Internal(format!("serialize terminal cleanup: {error}"))
    })?;
    let command = format!("{AGENT_PATH} prepare-for-cache");
    let mut result = sandbox
        .exec_with_diagnostic_label(
            &ExecRequest {
                cmd: &command,
                timeout: TERMINAL_CACHE_PREPARATION_TIMEOUT,
                env: &[],
                sudo: true,
                expected_exit_codes: &[],
                stdin_bytes: Some(&request_bytes),
                output_limits: EXEC_OUTPUT_LIMIT_64_KIB,
            },
            "terminal-cache-preparation",
        )
        .await?;
    if !helper_exec_succeeded(&result)
        || result.stdout_truncated
        || result.stdout.len()
            > guest_contracts::home_cache_history::HOME_CACHE_HISTORY_HELPER_MAX_BYTES
    {
        // The private report can contain native Session identifiers.
        result.stdout.clear();
        return Err(LifecycleError::Internal(format_helper_exec_failure(
            "terminal home cache preparation",
            &result,
        )));
    }
    let report: TerminalHomeCachePreparationReport = serde_json::from_slice(&result.stdout)
        .map_err(|_| LifecycleError::Internal("invalid terminal home cleanup report".into()))?;
    promotion.record_session_source(report.session_source);
    let home = report.cleanup.home;
    let rejection = home.home_rejection_reason();
    if report.cleanup.home_cleanup_attempted || rejection.is_some() {
        tracing::info!(run_id = %promotion.run_id(), sandbox_id = %promotion.sandbox_id(),
            home_cleanup_attempted = report.cleanup.home_cleanup_attempted,
            result = rejection.unwrap_or("recovered"), home_available_bytes = home.available_bytes,
            home_available_inodes = home.available_inodes, "home package cache cleanup");
    }
    if rejection.is_some() {
        let deadline = Instant::now() + SESSION_MIGRATION_TIMEOUT;
        let migration = timeout_at(deadline, recover_session(sandbox, promotion, deadline))
            .await
            .unwrap_or(Err("session_migration_timeout"));
        if let Err(reason) = migration {
            tracing::info!(run_id = %promotion.run_id(), sandbox_id = %promotion.sandbox_id(),
                reason, "home Session migration failed");
            promotion.observe_publication(HomeObservationOutcome::Skipped, reason);
            timing.finish(HomeObservationOutcome::Skipped);
            return Ok(false);
        }
        tracing::info!(run_id = %promotion.run_id(), sandbox_id = %promotion.sandbox_id(),
            "home Session migration completed");
    }
    timing.finish(HomeObservationOutcome::Completed);
    Ok(true)
}

#[derive(Clone, Copy)]
enum SessionHelper {
    Stage,
    Install,
}

// Session contents stay inside the Guest. The outer deadline also bounds
// the drive replacement and both helper transports together.
async fn session_helper(
    sandbox: &dyn Sandbox,
    run_id: &str,
    helper: SessionHelper,
    deadline: Instant,
) -> Result<SessionRecoveryReport, &'static str> {
    use SessionHelper::{Install, Stage};
    let (action, failed) = match helper {
        Stage => ("stage-home-session", "session_stage_failed"),
        Install => ("install-home-session", "session_install_failed"),
    };
    let command = format!("{AGENT_PATH} {action}");
    let result = sandbox
        .exec_with_diagnostic_label(
            &ExecRequest {
                cmd: &command,
                timeout: deadline
                    .checked_duration_since(Instant::now())
                    .ok_or("session_migration_timeout")?,
                env: &[],
                sudo: true,
                expected_exit_codes: &[],
                stdin_bytes: Some(run_id.as_bytes()),
                output_limits: EXEC_OUTPUT_LIMIT_64_KIB,
            },
            action,
        )
        .await
        .map_err(|_| failed)?;
    let ExecTermination::Exited { exit_code } = result.termination else {
        return Err(failed);
    };
    if exit_code == 0 && !result.stdout_truncated {
        return serde_json::from_slice(&result.stdout).map_err(|_| failed);
    }
    // Never echo Guest output or let it override a failed process status.
    Err(match (helper, exit_code) {
        (Stage, exit::CONTAINMENT_FAILED) => "session_stage_containment_failed",
        (Stage, exit::SCRATCH_FAILED) => "session_stage_scratch_failed",
        (Stage, exit::SOURCE_MISSING) => "session_stage_source_missing",
        (Stage, exit::SOURCE_REJECTED) => "session_stage_source_rejected",
        (Stage, exit::FILE_MISSING) => "session_stage_file_missing",
        (Stage, exit::STORAGE_FULL) => "session_stage_storage_full",
        (Stage, exit::DATABASE_REJECTED) => "session_stage_database_rejected",
        (Stage, exit::SESSION_REJECTED) => "session_stage_validation_failed",
        (Stage, exit::COPY_FAILED) => "session_stage_copy_failed",
        (Stage, exit::SNAPSHOT_FAILED) => "session_stage_snapshot_failed",
        (Install, exit::CONTAINMENT_FAILED) => "session_install_containment_failed",
        (Install, exit::FILE_MISSING) => "session_install_file_missing",
        (Install, exit::STORAGE_FULL) => "session_install_storage_full",
        (Install, exit::DATABASE_REJECTED) => "session_install_database_rejected",
        (Install, exit::SESSION_REJECTED) => "session_install_validation_failed",
        (Install, exit::COPY_FAILED) => "session_install_copy_failed",
        (Install, exit::SNAPSHOT_FAILED) => "session_install_snapshot_failed",
        (Install, exit::PLACEMENT_FAILED) => "session_install_placement_failed",
        (Install, exit::CAPACITY_FAILED) => "session_install_capacity_failed",
        _ => failed,
    })
}

async fn recover_session(
    sandbox: &mut dyn Sandbox,
    promotion: &mut HomeImagePromotionContext,
    deadline: Instant,
) -> Result<(), &'static str> {
    let run_id = promotion.run_id().to_string();
    if session_helper(sandbox, &run_id, SessionHelper::Stage, deadline).await?
        != SessionRecoveryReport::Staged
    {
        return Err("session_stage_failed");
    }
    sandbox
        .replace_home_drive(&promotion.fresh_home_drive())
        .await
        .map_err(|_| "session_drive_replacement_failed")?;
    let SessionRecoveryReport::Installed(capacity) =
        session_helper(sandbox, &run_id, SessionHelper::Install, deadline).await?
    else {
        return Err("session_install_failed");
    };
    if capacity.home_rejection_reason().is_some() {
        return Err("session_replacement_below_reserve");
    }
    promotion.clear_storage_after_replacement();
    Ok(())
}

impl PreparedHomeImagePromotion {
    pub fn start_termination_timing(&self) -> HomeTerminationTiming {
        HomeTerminationTiming(self.promotion.start_timing(HomePhase::SandboxStop))
    }

    /// The caller has completed required preparation and freeze, retaining the
    /// context on every error. This does not prove backing exit or publication.
    pub(crate) fn required(promotion: HomeImagePromotionContext, reason: &'static str) -> Self {
        Self {
            promotion,
            _reclamation: None,
            reason,
        }
    }

    pub(crate) fn begin_reclamation(&self) -> Option<HomeReclamationGuard> {
        self.promotion.begin_reclamation()
    }

    /// Required saving never abandons the original context on publication error.
    pub(crate) async fn publish_required(&self) -> crate::error::LifecycleResult<bool> {
        match self.promotion.promote().await? {
            HomeImagePromotionOutcome::Promoted => Ok(true),
            HomeImagePromotionOutcome::PreservedExisting => Ok(false),
            HomeImagePromotionOutcome::SkippedUnpublished => Err(LifecycleError::Internal(
                "required home publication did not complete".into(),
            )),
        }
    }

    pub async fn publish(mut self) -> bool {
        match AssertUnwindSafe(self.publish_inner()).catch_unwind().await {
            Ok(HomePromotionAction::Promoted) => true,
            Ok(HomePromotionAction::PreservedExisting) => false,
            Ok(HomePromotionAction::AbandonUnpublished) => {
                let reason = self.reason;
                abandon_unpublished_home_promotion(Some(self.promotion), reason).await;
                false
            }
            Err(_) => {
                self.promotion
                    .observe_publication(HomeObservationOutcome::Failed, "publication_panicked");
                abandon_unpublished_home_promotion(Some(self.promotion), self.reason).await;
                false
            }
        }
    }

    pub async fn abandon(self, reason: &'static str) {
        self.promotion
            .observe_publication(HomeObservationOutcome::Skipped, reason);
        abandon_unpublished_home_promotion(Some(self.promotion), reason).await;
    }

    async fn publish_inner(&mut self) -> HomePromotionAction {
        match self.promotion.promote().await {
            Ok(HomeImagePromotionOutcome::Promoted) => HomePromotionAction::Promoted,
            Ok(HomeImagePromotionOutcome::PreservedExisting) => {
                HomePromotionAction::PreservedExisting
            }
            Ok(HomeImagePromotionOutcome::SkippedUnpublished) => {
                HomePromotionAction::AbandonUnpublished
            }
            Err(error) => {
                warn!(run_id = %self.promotion.run_id(), reason = self.reason, error = %error, "home image publication failed");
                HomePromotionAction::AbandonUnpublished
            }
        }
    }
}

/// Prepares the home image during terminal teardown of a parked sandbox.
///
/// You must own the sandbox lifecycle exclusively and finish all reads of
/// private runtime files before calling this function.
///
/// If `promotion` is `None`, this returns `None` without touching the sandbox.
/// With a context, this can return `None` even after terminal unpark succeeds
/// and cleanup removes the current and retained runtime directories. Failure
/// does not roll back these operations or permit another run.
///
/// Terminate the sandbox even on `None`. If you receive a
/// [`PreparedHomeImagePromotion`], [publish](PreparedHomeImagePromotion::publish)
/// the frozen home only after successful termination or
/// [abandon](PreparedHomeImagePromotion::abandon) it. Always destroy the sandbox.
pub async fn prepare_home_image_from_parked_sandbox(
    sandbox: &mut dyn Sandbox,
    promotion: Option<HomeImagePromotionContext>,
    reason: &'static str,
) -> Option<PreparedHomeImagePromotion> {
    let context = promotion?;
    let reclamation = context.begin_reclamation();
    let promotion = context;
    let timing = promotion.start_timing(HomePhase::TerminalUnpark);
    let result = AssertUnwindSafe(sandbox.unpark_for_terminal_operations())
        .catch_unwind()
        .await;
    timing.finish(match &result {
        Ok(Ok(())) => HomeObservationOutcome::Completed,
        Ok(Err(_)) => HomeObservationOutcome::Failed,
        Err(_) => HomeObservationOutcome::Incomplete,
    });
    match result {
        Ok(Ok(())) => prepare_terminal_home(sandbox, promotion, reclamation, reason).await,
        Ok(Err(_)) | Err(_) => {
            promotion.observe_publication(
                HomeObservationOutcome::Failed,
                "unpark_for_publication_failed",
            );
            abandon_unpublished_home_promotion(Some(promotion), reason).await;
            None
        }
    }
}

pub async fn abandon_unpublished_home_promotion(
    promotion: Option<HomeImagePromotionContext>,
    reason: &'static str,
) -> bool {
    let Some(promotion) = promotion else {
        return false;
    };
    match promotion.abandon_unpublished(reason).await {
        Ok(abandoned) => abandoned,
        Err(error) => {
            warn!(error = %error, reason, "home image context abandonment failed");
            false
        }
    }
}

#[cfg(any(test, feature = "test-support"))]
pub mod test_support;
#[cfg(test)]
mod tests;
