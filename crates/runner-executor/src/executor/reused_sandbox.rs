//! Own reused preparation until optional prefetch can safely hand off to Agent execution.

use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use chrono::Utc;
use guest_contracts::agent_instructions::InstructionCheck;
use sandbox::{Sandbox, SandboxFactory};
use tokio_util::sync::CancellationToken;
use tracing::{info, warn};

use super::agent_run::{
    PreparationCancellation, PreparedGuestRuntime, PreparedRunInputs, RunControls, RunStart,
};
use super::sandbox_run::{
    DiskReplacement, FreshPreparation, HOME_DRIVE_MOUNT, NewSandboxHooks, PreparedSandboxRun,
    SANDBOX_PROXY_REGISTER_FAILED, StoragePreparation, cancel_prepared_storage,
    execute_new_sandbox_with_prepared_notifier, execute_prepared_sandbox_attempt,
    record_home_drive_mount_guest_exec, register_proxy, replace_disk_full_sandbox,
    unregister_proxy_registry,
};
use super::storage::{InstructionReusePlan, plan_instruction_reuse};
use super::{
    ExecuteOutcome, ExecutionFailure, ExecutorConfig, JobParams, NewSandboxDispatch, RunnerResult,
};
use crate::error::RunnerError;
use crate::home_image_cache::HomeImageLease;
use crate::home_mount::ensure_home_drive_mounted;
use crate::idle_pool::IdleSandboxKind;
use crate::network_log_manager::NetworkLogSession;
use crate::storage_cache::{FreshArchiveDelivery, PreparedStorage};
use crate::telemetry::JobTelemetry;
use runner_types::types::{ExecutionContext, SandboxStartupPath};

const BLANK_PREFETCH_REPLACEMENT: &str = "runner_blank_sandbox_retry_without_codex_prefetch";

pub(super) struct ReusedSandboxRun<'a> {
    pub(super) sandbox_id: sandbox::SandboxId,
    pub(super) factory: &'a dyn SandboxFactory,
    pub(super) params: &'a JobParams,
    pub(super) sandbox: Box<dyn Sandbox>,
    pub(super) source_ip: String,
    pub(super) home_image: Option<HomeImageLease>,
    pub(super) kind: IdleSandboxKind,
}

pub(super) enum ReusedStorageRestore {
    AfterStorage,
    Concurrent(Option<InstructionCheck>),
}

fn overlapping_restore(
    kind: IdleSandboxKind,
    context: &ExecutionContext,
    start: &RunStart<'_>,
    disk_recovery: bool,
    storage: &StoragePreparation,
) -> Option<ReusedStorageRestore> {
    if disk_recovery || !start.restore_guest_state {
        return None;
    }
    match kind {
        IdleSandboxKind::Blank
            if start.sandbox_startup_path == SandboxStartupPath::Blank
                && start.prev_storage.is_none()
                && StoragePreparation::has_archive_inputs(context) =>
        {
            Some(ReusedStorageRestore::Concurrent(None))
        }
        IdleSandboxKind::Exact if storage.plan().has_archive_downloads() => {
            if context.instruction_file.is_none() {
                return Some(ReusedStorageRestore::Concurrent(None));
            }
            // The host lookup selects delivery sources. Mounts, cleanup and
            // the previous fingerprints used by the check are already fixed.
            let restore =
                match plan_instruction_reuse(context, start.prev_storage, Some(storage.plan())) {
                    Ok(InstructionReusePlan::Check(check)) => {
                        ReusedStorageRestore::Concurrent(Some(check))
                    }
                    _ => ReusedStorageRestore::AfterStorage,
                };
            Some(restore)
        }
        _ => None,
    }
}

pub(super) async fn execute_reused_sandbox(
    mut run: ReusedSandboxRun<'_>,
    context: &ExecutionContext,
    config: &ExecutorConfig,
    start: RunStart<'_>,
    telemetry: &mut JobTelemetry,
    mut inputs: PreparedRunInputs,
) -> ExecuteOutcome {
    let disk_recovery = inputs.controls.disk_recovery;
    info!(run_id = %context.run_id, sandbox_id = %run.sandbox.id(), "reusing kept-alive sandbox");
    let prepare_started = Instant::now();
    let storage = StoragePreparation::new(
        context,
        start.prev_storage,
        config,
        &inputs.controls.cancel,
        telemetry,
    );
    let overlap = storage
        .as_ref()
        .ok()
        .and_then(|storage| overlapping_restore(run.kind, context, &start, disk_recovery, storage));
    let mut blank_home_ready = run.kind != IdleSandboxKind::Blank;
    let preparation = match (storage, overlap) {
        (Ok(storage), Some(restore)) => {
            let result = Box::pin(prepare_reused_with_storage(
                &run,
                context,
                config,
                restore,
                &mut inputs.controls,
                telemetry,
                async |cancel, telemetry| storage.prepare(context, config, cancel, telemetry).await,
            ))
            .await;
            if result.is_ok() {
                blank_home_ready = true;
            }
            result
        }
        (Ok(storage), None) => {
            let prepared_storage = storage
                .prepare(context, config, &inputs.controls.cancel, telemetry)
                .await;
            match prepared_storage {
                Ok(mut storage) => {
                    // Validate all storage inputs before consuming a selected Home.
                    // The same lease retains source pins and fingerprints.
                    let registration = if run.kind == IdleSandboxKind::Blank
                        && let Some(lease) =
                            run.home_image.as_mut().filter(|lease| lease.is_cache_hit())
                    {
                        match rebind_home_and_register_proxy(
                            run.sandbox.as_mut(),
                            lease,
                            config,
                            context,
                            &run.source_ip,
                            &storage.delivery,
                            telemetry,
                        )
                        .await
                        {
                            Ok(session) => {
                                blank_home_ready = true;
                                Ok(session)
                            }
                            Err(ReboundHomeError::Proxy(error)) => {
                                blank_home_ready = true;
                                Err(error)
                            }
                            Err(ReboundHomeError::Replacement(error)) => {
                                storage.delivery.cancel_and_drain(telemetry).await;
                                telemetry.record(
                                    "runner_reused_sandbox_prepare",
                                    prepare_started.elapsed(),
                                    false,
                                    Some("blank_home_rebind_failed"),
                                );
                                return ExecuteOutcome::reused_sandbox_failure(
                                    ExecutionFailure::from_error(error),
                                    run.sandbox,
                                    run.source_ip,
                                    None,
                                );
                            }
                        }
                    } else if run.kind == IdleSandboxKind::Blank {
                        // Snapshot-restored blanks keep `/home/user` unmounted
                        // in the blank pool so Home reuse skips unmount. Mount
                        // once on Blank allocation in parallel with proxy setup.
                        match mount_blank_home_and_register_proxy(
                            run.sandbox.as_ref(),
                            config,
                            context,
                            &run.source_ip,
                            &storage.delivery,
                            telemetry,
                        )
                        .await
                        {
                            Ok(session) => {
                                blank_home_ready = true;
                                Ok(session)
                            }
                            Err(BlankHomeMountError::Proxy(error)) => {
                                blank_home_ready = true;
                                Err(error)
                            }
                            Err(BlankHomeMountError::Mount(error)) => Err(error),
                        }
                    } else {
                        register_reused_proxy(config, context, &run.source_ip, telemetry).await
                    };
                    inputs.controls.prepared_storage = Some(storage);
                    registration.map(|session| (session, None, Instant::now()))
                }
                Err(error) => Err(error),
            }
        }
        (Err(error), _) => Err(error),
    };
    let (network_log_session, mut restored_runtime, prepare_completed) = match preparation {
        Ok(prepared) => prepared,
        Err(error) => {
            cancel_prepared_storage(&mut inputs.controls, telemetry).await;
            telemetry.record(
                "runner_reused_sandbox_prepare",
                prepare_started.elapsed(),
                false,
                Some(&error.to_string()),
            );
            // Drop any Blank Home lease unless `/home/user` was successfully
            // mounted or rebound so finalization never promotes an unmounted Home.
            let home_image = if blank_home_ready {
                run.home_image
            } else {
                None
            };
            let outcome = ExecuteOutcome::reused_sandbox_failure(
                ExecutionFailure::from_error(error.to_string()),
                run.sandbox,
                run.source_ip.clone(),
                home_image,
            );
            if disk_recovery
                && unregister_proxy_registry(config, &run.source_ip, context.run_id)
                    .await
                    .is_ok()
            {
                return Box::pin(replace_disk_full_sandbox(
                    run.factory,
                    context,
                    config,
                    run.params,
                    telemetry,
                    DiskReplacement {
                        dispatch: NewSandboxDispatch {
                            id: run.sandbox_id,
                            reuse_result: start.reuse_result,
                        },
                        attempt: super::sandbox_run::PreparedSandboxAttempt {
                            outcome,
                            retry_inputs: Some(Box::new(inputs)),
                        },
                        home_image: None,
                    },
                ))
                .await;
            }
            return outcome;
        }
    };
    telemetry.record_at(
        "runner_reused_sandbox_prepare",
        prepare_completed.duration_since(prepare_started),
        true,
        None,
        Utc::now() - prepare_completed.elapsed(),
    );

    if matches!(restored_runtime, Some(PreparedGuestRuntime::Ready(_, None))) {
        inputs.controls = inputs.controls.with_guest_state_prepared(true);
        restored_runtime = None;
    }
    // A blank with a replacement Home can combine its outstanding restore and
    // Instructions check. Inspect early preparation while recovery owns the VM.
    let prepared_guest_runtime = if run.kind == IdleSandboxKind::Blank && restored_runtime.is_none()
    {
        inputs
            .controls
            .prepare_blank_guest_runtime(run.sandbox.as_ref(), context, &start, telemetry)
            .await
    } else {
        restored_runtime
    };
    let prepared = PreparedSandboxRun {
        sandbox: run.sandbox,
        source_ip: run.source_ip,
        network_log_session,
        prepared_guest_runtime: None,
    };
    if let Some(PreparedGuestRuntime::SandboxUnusable(error)) = prepared_guest_runtime {
        // Drop the retired blank's lease without publishing or freezing its image.
        drop(run.home_image);
        return replace_unusable_blank(
            run.factory,
            run.params,
            prepared,
            context,
            config,
            telemetry,
            BlankReplacement {
                sandbox_id: run.sandbox_id,
                error,
                reuse_result: start.reuse_result,
                inputs,
            },
        )
        .await;
    }
    let reuse_result = start.reuse_result;
    let attempt = execute_prepared_sandbox_attempt(
        PreparedSandboxRun {
            prepared_guest_runtime,
            ..prepared
        },
        context,
        config,
        start,
        telemetry,
        inputs,
    )
    .await;
    if attempt.retry_inputs.is_some() {
        return replace_disk_full_sandbox(
            run.factory,
            context,
            config,
            run.params,
            telemetry,
            DiskReplacement {
                dispatch: NewSandboxDispatch {
                    id: run.sandbox_id,
                    reuse_result,
                },
                attempt,
                home_image: run.home_image,
            },
        )
        .await;
    }
    let mut outcome = attempt.outcome;
    outcome.home_image = run.home_image;
    outcome
}

async fn register_reused_proxy(
    config: &ExecutorConfig,
    context: &ExecutionContext,
    source_ip: &str,
    telemetry: &mut JobTelemetry,
) -> RunnerResult<NetworkLogSession> {
    let started = Instant::now();
    let registration = register_proxy(config, context, source_ip, telemetry).await;
    telemetry.record(
        "runner_reused_sandbox_proxy_register",
        started.elapsed(),
        registration.is_ok(),
        registration
            .as_ref()
            .err()
            .map(|_| SANDBOX_PROXY_REGISTER_FAILED),
    );
    registration
}

enum ReboundHomeError {
    Replacement(String),
    Proxy(RunnerError),
}

enum BlankHomeMountError {
    Mount(RunnerError),
    Proxy(RunnerError),
}

async fn mount_blank_home(
    sandbox: &dyn Sandbox,
    context: &ExecutionContext,
    telemetry: &mut JobTelemetry,
) -> RunnerResult<Instant> {
    let mount_started = Instant::now();
    let mount_result = ensure_home_drive_mounted(sandbox, context.run_id).await;
    let mount_duration = mount_started.elapsed();
    match mount_result {
        Ok(guest_duration) => {
            telemetry.record(HOME_DRIVE_MOUNT, mount_duration, true, None);
            record_home_drive_mount_guest_exec(telemetry, guest_duration, true);
            Ok(Instant::now())
        }
        Err(error) => {
            telemetry.record(
                HOME_DRIVE_MOUNT,
                mount_duration,
                false,
                Some(&error.error.to_string()),
            );
            record_home_drive_mount_guest_exec(telemetry, error.guest_duration, false);
            Err(error.error.into())
        }
    }
}

async fn mount_blank_home_and_register_proxy(
    sandbox: &dyn Sandbox,
    config: &ExecutorConfig,
    context: &ExecutionContext,
    source_ip: &str,
    archive_delivery: &FreshArchiveDelivery,
    telemetry: &mut JobTelemetry,
) -> Result<NetworkLogSession, BlankHomeMountError> {
    let (mount, registration) = {
        let mut phase = telemetry.concurrent_phase();
        let (home_telemetry, proxy_telemetry) = phase.collectors();
        // Settle both operations so a failed mount can retire a published proxy
        // entry and cancel archive fetches without abandoning the Guest RPC.
        tokio::join!(
            async {
                let result = mount_blank_home(sandbox, context, home_telemetry).await;
                if result.is_err() {
                    archive_delivery.cancellation_token().cancel();
                }
                result
            },
            register_reused_proxy(config, context, source_ip, proxy_telemetry),
        )
    };
    if let Err(error) = mount {
        if let Ok(session) = registration {
            retire_abandoned_reused_registration(config, context, source_ip, session).await;
        }
        return Err(BlankHomeMountError::Mount(error));
    }
    registration.map_err(BlankHomeMountError::Proxy)
}

async fn rebind_home_and_register_proxy(
    sandbox: &mut dyn Sandbox,
    lease: &mut HomeImageLease,
    config: &ExecutorConfig,
    context: &ExecutionContext,
    source_ip: &str,
    archive_delivery: &FreshArchiveDelivery,
    telemetry: &mut JobTelemetry,
) -> Result<NetworkLogSession, ReboundHomeError> {
    let started = Instant::now();
    let record_rebind = |telemetry: &mut JobTelemetry, success: bool| {
        telemetry.record(
            "runner_blank_home_rebind",
            started.elapsed(),
            success,
            (!success).then_some("blank_home_rebind_failed"),
        );
    };
    let drive = lease
        .home_drive_config()
        .await
        .map_err(|error| error.to_string())
        .and_then(|drive| drive.ok_or_else(|| "cached Home has no drive configuration".into()));
    let drive = match drive {
        Ok(drive) => drive,
        Err(error) => {
            record_rebind(telemetry, false);
            return Err(ReboundHomeError::Replacement(error));
        }
    };

    let (replacement, registration) = {
        let mut phase = telemetry.concurrent_phase();
        let (home_telemetry, proxy_telemetry) = phase.collectors();
        // The selected image is now owned by this run. Registration uses the
        // bound IP of the unused Blank VM while its local Home swap runs.
        // Settle both operations so a failed swap can retire a published entry.
        tokio::join!(
            async {
                let result = sandbox.replace_home_drive(&drive).await;
                let success = result.is_ok();
                record_rebind(home_telemetry, success);
                if !success {
                    // Release archive fetches while proxy publication and cleanup settle.
                    archive_delivery.cancellation_token().cancel();
                }
                result
            },
            register_reused_proxy(config, context, source_ip, proxy_telemetry),
        )
    };
    if let Err(error) = replacement {
        if let Ok(session) = registration {
            retire_abandoned_reused_registration(config, context, source_ip, session).await;
        }
        return Err(ReboundHomeError::Replacement(error.to_string()));
    }
    registration.map_err(ReboundHomeError::Proxy)
}

async fn retire_abandoned_reused_registration(
    config: &ExecutorConfig,
    context: &ExecutionContext,
    source_ip: &str,
    session: NetworkLogSession,
) {
    if let Err(error) = unregister_proxy_registry(config, source_ip, context.run_id).await {
        warn!(run_id = %context.run_id, %error,
            "failed to unregister reused Sandbox after preparation failed");
    }
    session
        .close_for_upload(context.run_id, &config.network_log_drain)
        .await;
}

/// Join source selection with activation for a Home that is already mounted.
/// Restore follows registration when the Instructions decision is ready.
/// Optional prefetch and Storage application wait for both owners.
pub(super) async fn prepare_reused_with_storage(
    run: &ReusedSandboxRun<'_>,
    context: &ExecutionContext,
    config: &ExecutorConfig,
    restore: ReusedStorageRestore,
    controls: &mut RunControls,
    telemetry: &mut JobTelemetry,
    prepare_storage: impl AsyncFnOnce(
        &CancellationToken,
        &mut JobTelemetry,
    ) -> RunnerResult<PreparedStorage>,
) -> RunnerResult<(NetworkLogSession, Option<PreparedGuestRuntime>, Instant)> {
    let activation_cancel = controls.cancel.child_token();
    let storage_failed = AtomicBool::new(false);
    let (storage, activation) = {
        let mut phase = telemetry.concurrent_phase();
        let (activation_telemetry, storage_telemetry) = phase.collectors();
        tokio::join!(
            biased;
            async {
                let storage = Box::pin(prepare_storage(&controls.cancel, storage_telemetry)).await;
                if storage.is_err() {
                    storage_failed.store(true, Ordering::Relaxed);
                    activation_cancel.cancel();
                }
                storage.map(|prepared| (prepared, Instant::now()))
            },
            async {
                // Only a Storage failure skips registration. A user cancellation
                // still follows the established pre-spawn cancellation and cleanup.
                if storage_failed.load(Ordering::Relaxed) {
                    return Err(RunnerError::Cancelled);
                }
                if run.kind == IdleSandboxKind::Blank {
                    // Snapshot-restored blanks defer `/home/user` mount until
                    // allocation. `guest-state-restore` without an instruction
                    // check does not touch `/home/user` and runs on an
                    // independent guest-control worker thread, so mount can
                    // overlap both proxy registration and state restore.
                    let (mount, proxy_restore) = {
                        let mut phase = activation_telemetry.concurrent_phase();
                        let (mount_telemetry, proxy_telemetry) = phase.collectors();
                        tokio::join!(
                            mount_blank_home(run.sandbox.as_ref(), context, mount_telemetry),
                            async {
                                let session = register_reused_proxy(
                                    config,
                                    context,
                                    &run.source_ip,
                                    proxy_telemetry,
                                )
                                .await?;
                                let registered = Instant::now();
                                let restored = match restore {
                                    ReusedStorageRestore::Concurrent(check)
                                        if !controls.guest_state_prepared =>
                                    {
                                        Some(
                                            PreparedGuestRuntime::prepare_without_codex_model_catalog_prefetch(
                                                run.sandbox.as_ref(),
                                                context,
                                                true,
                                                check,
                                                PreparationCancellation::new(
                                                    &activation_cancel,
                                                    &controls.hard_cancel,
                                                ),
                                                proxy_telemetry,
                                            )
                                            .await,
                                        )
                                    }
                                    _ => None,
                                };
                                Ok::<_, RunnerError>((session, restored, registered))
                            },
                        )
                    };
                    let mounted = match mount {
                        Ok(mounted) => mounted,
                        Err(error) => {
                            if let Ok((session, _, _)) = proxy_restore {
                                retire_abandoned_reused_registration(
                                    config,
                                    context,
                                    &run.source_ip,
                                    session,
                                )
                                .await;
                            }
                            return Err(error);
                        }
                    };
                    proxy_restore.map(|(session, restored, registered)| {
                        (session, restored, registered.max(mounted))
                    })
                } else {
                    let session = register_reused_proxy(
                        config,
                        context,
                        &run.source_ip,
                        activation_telemetry,
                    )
                    .await?;
                    let registered = Instant::now();
                    let restored = match restore {
                        ReusedStorageRestore::Concurrent(check) if !controls.guest_state_prepared => {
                            Some(
                                PreparedGuestRuntime::prepare_without_codex_model_catalog_prefetch(
                                    run.sandbox.as_ref(),
                                    context,
                                    true,
                                    check,
                                    PreparationCancellation::new(
                                        &activation_cancel,
                                        &controls.hard_cancel,
                                    ),
                                    activation_telemetry,
                                )
                                .await,
                            )
                        }
                        _ => None,
                    };
                    Ok((session, restored, registered))
                }
            },
        )
    };
    match storage {
        Ok((prepared, storage_completed)) => {
            controls.prepared_storage = Some(prepared);
            activation.map(|(session, restored, registered)| {
                (session, restored, storage_completed.max(registered))
            })
        }
        Err(error) => {
            if let Ok((session, _, _)) = activation {
                retire_abandoned_reused_registration(config, context, &run.source_ip, session)
                    .await;
            }
            Err(error)
        }
    }
}

struct BlankReplacement {
    sandbox_id: sandbox::SandboxId,
    error: RunnerError,
    reuse_result: runner_types::types::SandboxReuseResult,
    inputs: PreparedRunInputs,
}

async fn replace_unusable_blank(
    factory: &dyn SandboxFactory,
    params: &JobParams,
    prepared: PreparedSandboxRun,
    context: &ExecutionContext,
    config: &ExecutorConfig,
    telemetry: &mut JobTelemetry,
    replacement: BlankReplacement,
) -> ExecuteOutcome {
    let BlankReplacement {
        sandbox_id,
        error,
        reuse_result,
        mut inputs,
    } = replacement;
    info!(run_id = %context.run_id, %sandbox_id, %error,
        "retiring unusable blank before Agent start; skipping guest cleanup");
    cancel_prepared_storage(&mut inputs.controls, telemetry).await;
    let retirement = prepared
        .retire_after_preparation_failure(
            factory,
            context,
            config,
            telemetry,
            inputs.controls.disk_recovery,
            |cleanup_error| {
                warn!(run_id = %context.run_id, %sandbox_id, error = %cleanup_error,
                "failed to unregister proxy for unusable blank");
            },
        )
        .await;
    if !retirement.is_completed() {
        if !retirement.destroy_completed
            && inputs.controls.disk_recovery
            && let Some(source) = inputs.controls.sandbox_recovery.as_ref()
        {
            source.uncertain(context.run_id, sandbox_id);
        }
        telemetry.record(
            BLANK_PREFETCH_REPLACEMENT,
            Duration::ZERO,
            false,
            Some("cleanup_uncertain"),
        );
        warn!(run_id = %context.run_id, %sandbox_id,
            "blank Codex prefetch replacement suppressed after uncertain cleanup");
        return ExecuteOutcome::preparation_failure(error);
    }
    if inputs.controls.cancel.is_cancelled() {
        telemetry.record(
            BLANK_PREFETCH_REPLACEMENT,
            Duration::ZERO,
            false,
            Some("cancelled"),
        );
        let mut outcome = ExecuteOutcome::preparation_failure(RunnerError::Cancelled);
        outcome.mark_cancelled();
        return outcome;
    }
    if inputs.controls.disk_recovery
        && let Some(source) = inputs.controls.sandbox_recovery.as_ref()
        && let Err(error) = source.retired(context.run_id, sandbox_id).await
    {
        return ExecuteOutcome::preparation_failure(error);
    }
    // Like the fresh retry action, this records admission to the replacement
    // attempt. Fresh preparation and Agent execution retain their own outcomes.
    telemetry.record(BLANK_PREFETCH_REPLACEMENT, Duration::ZERO, true, None);
    info!(run_id = %context.run_id, %sandbox_id,
        "retrying retired blank with Codex prefetch disabled");
    let cancel = inputs.controls.cancel.clone();
    let prepared_notifier = inputs
        .controls
        .sandbox_recovery
        .as_ref()
        .and_then(|source| source.prepared.clone());
    let result = execute_new_sandbox_with_prepared_notifier(
        factory,
        context,
        NewSandboxDispatch {
            id: sandbox_id,
            reuse_result,
        },
        config,
        params,
        telemetry,
        NewSandboxHooks {
            preparation: if inputs.controls.disk_recovery {
                FreshPreparation::DiskReplacement
            } else {
                FreshPreparation::WithoutCodexPrefetchReplacement
            },
            controls: inputs.controls.with_guest_state_prepared(false),
            prepared_run_payload: inputs.run_payload,
            sandbox_prepared: prepared_notifier.as_ref(),
        },
    )
    .await;
    let mut outcome = result.unwrap_or_else(ExecuteOutcome::preparation_failure);
    if cancel.is_cancelled() {
        outcome.mark_cancelled();
    }
    outcome
}
