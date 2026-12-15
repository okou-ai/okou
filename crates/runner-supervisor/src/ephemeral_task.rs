//! Lifecycle of a disposable Guest, independent of Run and idle-pool state.

use std::net::Ipv4Addr;
use std::panic::AssertUnwindSafe;
use std::time::{Duration, SystemTime};

use api_contracts::generated::types::runners::ephemeral_tasks::{
    Response, ResponseEgress, ResponseEgressRequest, ResponseEgressRequestResetCreditDetails,
    ResponseEgressRequestSubscriptionUsageBody, ResponseEgressRequestSubscriptionUsageBodyCredits,
    ResponseEgressRequestSubscriptionUsageBodyPrimaryWindow,
    ResponseEgressRequestSubscriptionUsageBodySecondaryWindow, ResponseFile, ResponseStatus,
};
use futures_util::FutureExt;
use guest_contracts::ephemeral_exec::{EPHEMERAL_EXEC_COMMAND, EphemeralExecResponse};
use guest_contracts::guest_binary::AGENT_PATH;
use runner_network::proxy::{EphemeralEgressSummary, MitmEphemeralControl};
use sandbox::{
    EXEC_OUTPUT_LIMIT_7_MIB, ExecOutputLimits, ExecRequest, ExecTermination,
    GuestStateRestoreRequest, GuestStateRestoreTimezone, Sandbox, SandboxConfig,
    SandboxCreateCustody, SandboxFactory,
};
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;
use tracing::warn;
use uuid::Uuid;

mod request;
pub(crate) use request::{PreflightError, PreparedRequest};

const REGISTRATION_GRACE_MS: u32 = 15_000;
const CONTROL_TIMEOUT: Duration = Duration::from_secs(5);
const KILL_TIMEOUT: Duration = Duration::from_secs(5);
const EXEC_GRACE: Duration = Duration::from_secs(5);
const GUEST_STATE_TIMEOUT: Duration = Duration::from_secs(10);

pub(crate) enum TaskOutcome {
    Completed(Response),
    Busy,
    Unavailable,
    Failed,
}

pub(crate) enum Teardown {
    Settled,
    Uncertain(Option<RetainedSandbox>),
}

/// A sandbox whose IP or process cannot yet be released. Keep the provider
/// object so uncertain teardown cannot return its IP to the namespace pool.
pub(crate) struct RetainedSandbox {
    sandbox: Box<dyn Sandbox>,
    registration: Option<Registration>,
    stopped: bool,
}

struct Registration {
    control: MitmEphemeralControl,
    task_id: Uuid,
    client_ip: Ipv4Addr,
    receipt: RegistrationReceipt,
}

#[derive(PartialEq, Eq)]
enum RegistrationReceipt {
    Unknown,
    Registered,
    AwaitingReplacement,
}

impl RetainedSandbox {
    pub(crate) fn is_stopped(&self) -> bool {
        self.stopped
    }

    pub(crate) fn confirm_absent(&mut self) {
        self.stopped = true;
    }

    pub(crate) fn can_reconcile(&self) -> bool {
        self.stopped
            && self.registration.as_ref().is_none_or(|registration| {
                registration.receipt != RegistrationReceipt::AwaitingReplacement
                    || registration.control.has_replacement()
            })
    }

    pub(crate) async fn reconcile(mut self, factory: &dyn SandboxFactory) -> Teardown {
        if self.remove_registration().await.is_err() {
            return Teardown::Uncertain(Some(self));
        }
        self.destroy(factory).await
    }

    /// At final shutdown all users of the pool have drained, so an unresolved
    /// registration no longer risks reuse. A VM with unconfirmed exit goes
    /// through the provider's Drop cleanup, which retains its physical leases.
    pub(crate) async fn destroy_at_shutdown(mut self, factory: &dyn SandboxFactory) {
        if self.stopped {
            let _ = self.remove_registration().await;
            self.destroy(factory).await;
        }
    }

    async fn remove_registration(&mut self) -> Result<Option<EphemeralEgressSummary>, ()> {
        let Some(registration) = self.registration.as_mut() else {
            return Ok(None);
        };
        if registration.control.has_replacement() {
            self.registration = None;
            return Ok(None);
        }
        if registration.receipt == RegistrationReceipt::AwaitingReplacement {
            return Err(());
        }
        let summary = registration
            .control
            .unregister(
                registration.task_id,
                registration.client_ip,
                Instant::now() + CONTROL_TIMEOUT,
            )
            .await
            .map_err(|_| ())?;
        if registration.receipt == RegistrationReceipt::Unknown && summary.is_none() {
            // An absent entry cannot disprove an in-flight register whose
            // receipt was lost. Only replacement can settle this ambiguity.
            registration.receipt = RegistrationReceipt::AwaitingReplacement;
            return Err(());
        }
        self.registration = None;
        Ok(summary)
    }

    async fn destroy(self, factory: &dyn SandboxFactory) -> Teardown {
        if AssertUnwindSafe(factory.destroy(self.sandbox))
            .catch_unwind()
            .await
            .is_ok()
        {
            Teardown::Settled
        } else {
            Teardown::Uncertain(None)
        }
    }

    async fn execute(
        &mut self,
        request: PreparedRequest,
        control: MitmEphemeralControl,
        restore_guest_state: bool,
        cancel: &CancellationToken,
    ) -> Result<EphemeralExecResponse, Failure> {
        check_cancel(cancel)?;
        self.sandbox.start().await.map_err(|_| Failure::Start)?;
        check_cancel(cancel)?;
        if restore_guest_state {
            restore_state(self.sandbox.as_ref()).await?;
        }
        check_cancel(cancel)?;

        let PreparedRequest {
            task_id,
            timeout_ms,
            guest_stdin,
            rules,
        } = request;
        let client_ip = self
            .sandbox
            .source_ip()
            .parse()
            .map_err(|_| Failure::Register)?;
        self.registration = Some(Registration {
            control,
            task_id,
            client_ip,
            receipt: RegistrationReceipt::Unknown,
        });
        let registration = self.registration.as_mut().ok_or(Failure::Register)?;
        let registered = registration
            .control
            .register(
                task_id,
                client_ip,
                timeout_ms + REGISTRATION_GRACE_MS,
                &rules,
                Instant::now() + CONTROL_TIMEOUT,
            )
            .await;
        drop(rules);
        if let Err(error) = registered {
            if MitmEphemeralControl::registration_was_rejected(&error) {
                self.registration = None;
            }
            return Err(Failure::Register);
        }
        registration.receipt = RegistrationReceipt::Registered;
        check_cancel(cancel)?;

        let cmd = format!("{AGENT_PATH} {EPHEMERAL_EXEC_COMMAND}");
        let exec = ExecRequest {
            cmd: &cmd,
            timeout: Duration::from_millis(u64::from(timeout_ms)) + EXEC_GRACE,
            env: &[],
            sudo: false,
            expected_exit_codes: &[],
            stdin_bytes: Some(&guest_stdin),
            output_limits: ExecOutputLimits::separate(
                EXEC_OUTPUT_LIMIT_7_MIB.stdout_limit_bytes,
                64 * 1024,
            ),
        };
        let result = self
            .sandbox
            .exec_with_diagnostic_label(&exec, "ephemeral_exec")
            .await
            .map_err(|_| Failure::Execute)?;
        if result.termination != (ExecTermination::Exited { exit_code: 0 })
            || result.stdout_truncated
        {
            return Err(Failure::Execute);
        }
        serde_json::from_slice(&result.stdout).map_err(|_| Failure::Execute)
    }

    async fn kill(&mut self) -> bool {
        self.stopped = matches!(
            AssertUnwindSafe(async {
                tokio::time::timeout(KILL_TIMEOUT, self.sandbox.kill()).await
            })
            .catch_unwind()
            .await,
            Ok(Ok(Ok(())))
        );
        self.stopped
    }
}

#[derive(Debug)]
enum Failure {
    Cancelled,
    Start,
    Restore,
    Register,
    Execute,
}

fn check_cancel(cancel: &CancellationToken) -> Result<(), Failure> {
    if cancel.is_cancelled() {
        Err(Failure::Cancelled)
    } else {
        Ok(())
    }
}

async fn restore_state(sandbox: &dyn Sandbox) -> Result<(), Failure> {
    let timestamp = SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .map_err(|_| Failure::Restore)?;
    let mut entropy = [0; 256];
    getrandom::fill(&mut entropy).map_err(|_| Failure::Restore)?;
    let result = sandbox
        .restore_guest_state(&GuestStateRestoreRequest {
            unix_seconds: timestamp.as_secs(),
            unix_nanoseconds: timestamp.subsec_nanos(),
            entropy: &entropy,
            timezone: GuestStateRestoreTimezone::None,
            instruction_check: None,
            timeout: GUEST_STATE_TIMEOUT,
        })
        .await
        .map_err(|_| Failure::Restore)?;
    if result.termination != (ExecTermination::Exited { exit_code: 0 }) {
        return Err(Failure::Restore);
    }
    Ok(())
}

pub(crate) async fn run(
    factory: &dyn SandboxFactory,
    config: SandboxConfig,
    create_custody: SandboxCreateCustody,
    restore_guest_state: bool,
    request: PreparedRequest,
    control: MitmEphemeralControl,
    cancel: CancellationToken,
) -> (TaskOutcome, Teardown) {
    let task_id = request.task_id;
    let sandbox_id = config.id;
    let created = AssertUnwindSafe(async {
        tokio::select! {
            biased;
            // No VM has started. The provider retains the capacity owner through
            // any accepted allocation or rollback that outlives its waiter.
            () = cancel.cancelled() => None,
            result = factory.create_with_custody(config, create_custody) => Some(result),
        }
    })
    .catch_unwind()
    .await;
    let mut sandbox = match created {
        Ok(Some(Ok(sandbox))) => RetainedSandbox {
            sandbox,
            registration: None,
            stopped: false,
        },
        Ok(Some(Err(_))) => {
            warn!(%task_id, %sandbox_id, "ephemeral sandbox creation failed");
            return (TaskOutcome::Failed, Teardown::Settled);
        }
        Ok(None) => return (TaskOutcome::Failed, Teardown::Settled),
        Err(_) => return (TaskOutcome::Failed, Teardown::Uncertain(None)),
    };
    let outcome = AssertUnwindSafe(async {
        tokio::select! {
            biased;
            () = cancel.cancelled() => Err(Failure::Cancelled),
            result = sandbox.execute(request, control, restore_guest_state, &cancel) => result,
        }
    })
    .catch_unwind()
    .await;
    // The execution waiter is gone, but the sandbox (even a partial boot)
    // and any uncertain registration still belong to this task.
    if !sandbox.kill().await {
        return (TaskOutcome::Failed, Teardown::Uncertain(Some(sandbox)));
    }
    let (summary, teardown) = match sandbox.remove_registration().await {
        Ok(summary) => (summary, sandbox.destroy(factory).await),
        Err(()) => (None, Teardown::Uncertain(Some(sandbox))),
    };
    let outcome = match outcome {
        Ok(Ok(guest))
            if !cancel.is_cancelled() && !matches!(teardown, Teardown::Uncertain(None)) =>
        {
            TaskOutcome::Completed(task_response(guest, task_id, summary))
        }
        Ok(Err(failure)) => {
            if !matches!(failure, Failure::Cancelled) {
                warn!(%task_id, %sandbox_id, ?failure, "ephemeral task failed");
            }
            TaskOutcome::Failed
        }
        _ => TaskOutcome::Failed,
    };
    (outcome, teardown)
}

fn task_response(
    output: EphemeralExecResponse,
    task_id: Uuid,
    summary: Option<EphemeralEgressSummary>,
) -> Response {
    Response {
        task_id: task_id.to_string(),
        status: if output.timed_out {
            ResponseStatus::TimedOut
        } else {
            ResponseStatus::Completed
        },
        exit_code: output.exit_code.map(i64::from),
        stdout: output.stdout,
        stderr: output.stderr,
        stdout_truncated: output.stdout_truncated,
        stderr_truncated: output.stderr_truncated,
        files: output
            .files
            .into_iter()
            .map(|file| ResponseFile {
                path: file.path,
                content_base64: file.content_base64,
                truncated: file.truncated,
            })
            .collect(),
        egress: summary.map(|summary| ResponseEgress {
            requests: summary
                .requests
                .into_iter()
                .map(|request| ResponseEgressRequest {
                    host: request.host,
                    method: request.method,
                    path: request.path,
                    status: request.status.map(u64::from),
                    retry_after_seconds: request.retry_after_seconds,
                    subscription_usage_body: request.subscription_usage_body.map(|body| {
                        ResponseEgressRequestSubscriptionUsageBody {
                            plan_type: body.plan_type,
                            primary_window: body.primary_window.map(|window| {
                                ResponseEgressRequestSubscriptionUsageBodyPrimaryWindow {
                                    used_percent: window.used_percent,
                                    limit_window_seconds: window.limit_window_seconds,
                                    reset_at_epoch_seconds: window.reset_at_epoch_seconds,
                                    reset_after_seconds: window.reset_after_seconds,
                                }
                            }),
                            secondary_window: body.secondary_window.map(|window| {
                                ResponseEgressRequestSubscriptionUsageBodySecondaryWindow {
                                    used_percent: window.used_percent,
                                    limit_window_seconds: window.limit_window_seconds,
                                    reset_at_epoch_seconds: window.reset_at_epoch_seconds,
                                    reset_after_seconds: window.reset_after_seconds,
                                }
                            }),
                            credits: body.credits.map(|credits| {
                                ResponseEgressRequestSubscriptionUsageBodyCredits {
                                    unlimited: credits.unlimited,
                                    balance: credits.balance,
                                }
                            }),
                            reset_credits_available_count: body.reset_credits_available_count,
                        }
                    }),
                    reset_credit_details: request.reset_credit_details.map(|details| {
                        ResponseEgressRequestResetCreditDetails {
                            next_expires_at: details.next_expires_at,
                        }
                    }),
                })
                .collect(),
            requests_truncated: summary.requests_truncated,
            denied_count: u64::from(summary.denied_count),
        }),
    }
}
