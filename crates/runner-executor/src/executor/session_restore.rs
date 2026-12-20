//! An optional cold-start read after the local handoff and Home checkout settle.

use super::JobParams;
use super::agent_run::PreparedRunInputs;
use crate::helper_exec::helper_exec_succeeded;
use crate::telemetry::JobTelemetry;
use guest_contracts::guest_binary::AGENT_PATH;
use guest_contracts::session_backup::RestoreReport;
use runner_provider::SessionBackupReader;
use runner_types::ids::RunId;
use runner_types::types::{ExecutionContext, HomeReuseResult};
use sandbox::{EXEC_OUTPUT_LIMIT_64_KIB, ExecRequest, Sandbox};
use std::time::{Duration, Instant};
use tokio_util::sync::CancellationToken;

pub(super) struct SessionRestore {
    profile: String,
    required_source: Option<RunId>,
}

impl PreparedRunInputs {
    pub(super) fn with_session_restore(
        mut self,
        context: &ExecutionContext,
        params: &JobParams,
        home: HomeReuseResult,
    ) -> Self {
        // continueSession already requires a predecessor and a matching
        // framework/connection. isFirstRun is an observation label only.
        if home == HomeReuseResult::CacheMiss
            && context.continue_session
            && context.reuse_key().is_some_and(|key| !key.is_empty())
            && context
                .feature_flags
                .as_ref()
                .is_some_and(|flags| flags.get("sessionRestore") == Some(&true))
        {
            self.session_restore = Some(SessionRestore {
                profile: params.profile_name.clone(),
                required_source: params.required_home_source_run_id,
            });
        }
        self
    }
}

pub(super) enum RestoreOutcome {
    Installed,
    Miss,
    Uncertain,
}

impl SessionRestore {
    pub(super) async fn run(
        &self,
        sandbox: &dyn Sandbox,
        reader: &SessionBackupReader,
        context: &ExecutionContext,
        cancel: &CancellationToken,
        telemetry: &mut JobTelemetry,
    ) -> RestoreOutcome {
        let started = Instant::now();
        let grant = tokio::select! {
            biased;
            () = cancel.cancelled() => None,
            result = tokio::time::timeout(Duration::from_secs(2),
                reader.read(context, &self.profile, self.required_source)) => result.ok().flatten(),
        };
        if cancel.is_cancelled() {
            telemetry.record_session_restore(started.elapsed(), "cancelled", None);
            return RestoreOutcome::Miss;
        }
        let Some(input) = grant else {
            telemetry.record_session_restore(started.elapsed(), "no_grant", None);
            return RestoreOutcome::Miss;
        };
        // Once accepted, let the ordinary preparation cancellation owner drain
        // the helper. A lost acknowledgement can mean the file was installed.
        let result = sandbox
            .exec_with_diagnostic_label(
                &ExecRequest {
                    cmd: &format!("{AGENT_PATH} restore-session"),
                    timeout: Duration::from_secs(10),
                    env: &[],
                    sudo: false,
                    expected_exit_codes: &[],
                    stdin_bytes: Some(&input),
                    output_limits: EXEC_OUTPUT_LIMIT_64_KIB,
                },
                "restore-session",
            )
            .await;
        let report = result
            .ok()
            .filter(|result| helper_exec_succeeded(result) && !result.stdout_truncated)
            .and_then(|result| serde_json::from_slice::<RestoreReport>(&result.stdout).ok());
        let Some(report) = report else {
            telemetry.record_session_restore(started.elapsed(), "uncertain", None);
            return RestoreOutcome::Uncertain;
        };
        telemetry.record_session_restore(
            started.elapsed(),
            if report.restored { "installed" } else { "miss" },
            Some(report.downloaded_bytes),
        );
        if report.restored {
            RestoreOutcome::Installed
        } else {
            RestoreOutcome::Miss
        }
    }
}
