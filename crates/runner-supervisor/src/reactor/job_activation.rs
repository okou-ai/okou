//! Shared activation of accepted jobs and guarded executor dispatch.

use std::collections::BTreeMap;
use std::panic::AssertUnwindSafe;
use std::sync::Arc;
use std::time::Instant;

use futures_util::FutureExt;
use tokio::task::JoinSet;
use tracing::{info, warn};

use super::RuntimeProfile as ProfileConfig;
use super::error::{ReactorError, ReactorResult};
use super::finalizing_activation::FinalizingActivationRequest;
use super::job_spawn::{JobProfile, JobResult, SpawnContext, SpawnJobRequest, spawn_job};
#[cfg(test)]
use super::{OuterJobPanicPoint, maybe_panic_outer_job};
use crate::SharedFactory;
use crate::activation::{
    JobActivationError, JobActivationGuard, JobActivationResources, JobActivationSetup,
    ReadyExecutionResource, blank_pool_selection_telemetry,
};
use crate::executor::{
    BlankPoolSelection, RunnerPreSpawnPhase, RunnerPreSpawnTiming, validate_resume_session_id,
};
use crate::home_image_cache::HomeImagePreparePolicy;
use crate::home_image_cache::snapshot::HomeCacheStateSnapshot;
use crate::idle_lifecycle::SharedIdlePool;
use crate::job_acceptance::{
    AcceptanceResources, SandboxAcceptedResource, rollback_sandbox_accepted_resource,
};
use crate::job_lifecycle::report_pre_executor_failure;
use crate::lifecycle::RunnerMode;
use crate::resource_activation::{
    ActivationResources, ReservedActivation, ReservedActivationRequest, ReuseActivationRequest,
    ReuseFromPoolReady, activate_reserved_idle, try_reuse_from_pool,
};
use crate::resource_budget::ResourceBudget;
use crate::status::StatusTracker;
use crate::telemetry::JobTelemetry;
use runner_provider::{ExecutionJob, JobCandidate};
use runner_provider::{RunControlRegistry, RunRegistration};
use runner_types::ids::RunId;

pub(super) struct LocalJob {
    pub(super) candidate: JobCandidate,
}

pub(super) struct ExecutionProfile {
    pub(super) profile_name: String,
    pub(super) rootfs_hash: String,
    pub(super) vcpu: u32,
    pub(super) memory_mb: u32,
    pub(super) home_disk_mb: u32,
    pub(super) restore_guest_state: bool,
    pub(super) factory: SharedFactory,
}

pub(super) struct PreparedLocalJob {
    pub(super) candidate: JobCandidate,
    pub(super) profile: ExecutionProfile,
}

/// Ordinary job custody, excluding the specialized finalizing successor.
pub(super) struct SandboxAcceptedJob {
    pub(super) preferred_home_source: Option<RunId>,
    pub(super) job: ExecutionJob,
    pub(super) resource: SandboxAcceptedResource,
    pub(super) cancellation: RunRegistration,
    pub(super) accepted_at: Instant,
    pub(super) blank_pool_selection: Option<BlankPoolSelection>,
}

pub(super) struct AcceptanceContext {
    pub(super) mode_rx: tokio::sync::watch::Receiver<RunnerMode>,
    pub(super) run_registry: RunControlRegistry,
    pub(super) spawn_ctx: SpawnContext,
}

impl AcceptanceContext {
    pub(super) fn resources(&self) -> AcceptanceResources<'_> {
        AcceptanceResources {
            active_runs: &self.spawn_ctx.active_runs,
            idle_pool: &self.spawn_ctx.idle_pool,
            status: &self.spawn_ctx.status,
            mode_rx: &self.mode_rx,
            run_registry: &self.run_registry,
            provider: self.spawn_ctx.provider.as_ref(),
            budget: &self.spawn_ctx.budget,
            idle_destroy_tracker: &self.spawn_ctx.idle_destroy_tracker,
            reuse_state_notify: &self.spawn_ctx.reuse_state_notify,
            blank_pool_diagnostics: &self.spawn_ctx.blank_pool_diagnostics,
        }
    }
}

pub(super) struct JobActivationContext<'a> {
    pub(super) budget: &'a Arc<ResourceBudget>,
    pub(super) idle_pool: &'a SharedIdlePool,
    pub(super) status: &'a Arc<StatusTracker>,
    pub(super) mode_rx: &'a tokio::sync::watch::Receiver<RunnerMode>,
    pub(super) run_registry: &'a RunControlRegistry,
    pub(super) spawn_ctx: &'a SpawnContext,
}

pub(super) struct JobActivationResult {
    pub(super) needs_reuse_state_refresh: bool,
    prepared: Option<Box<JobActivationGuard>>,
}

impl JobActivationResult {
    pub(super) fn completed(needs_reuse_state_refresh: bool) -> Self {
        Self {
            needs_reuse_state_refresh,
            prepared: None,
        }
    }

    pub(super) fn dispatch(
        mut self,
        ctx: &SpawnContext,
        jobs: &mut JoinSet<JobResult>,
        completed_predecessor: Option<RunId>,
    ) -> ReactorResult<Self> {
        if let Some(mut activation) = self.prepared.take() {
            let setup = activation
                .setup()
                .map_err(|error| ReactorError::Internal(error.to_string()))?;
            let home_policy = home_prepare_policy_for_job(setup, ctx);
            let mut request = finish_spawn_job_request(&mut activation)
                .map_err(|error| ReactorError::Internal(error.to_string()))?;
            // An ordinary checkout still checks the preceding generation. Supplying
            // its identity must not change the lock wait policy selected above.
            request.job_profile.required_home_source_run_id = request
                .job_profile
                .required_home_source_run_id
                .or(completed_predecessor);
            spawn_job(request, home_policy, ctx, jobs);
        }
        Ok(self)
    }
}

pub(super) fn activation_resources(ctx: &SpawnContext) -> ActivationResources<'_> {
    #[cfg(test)]
    let on_preparing_committed = {
        let observer = ctx.test_observer.clone();
        Some(Arc::new(move |run_id| {
            let observer = observer.clone();
            async move { observer.notify_reserved_preparing_committed(run_id).await }.boxed()
        })
            as Arc<
                dyn Fn(RunId) -> futures_util::future::BoxFuture<'static, ()> + Send + Sync,
            >)
    };
    #[cfg(not(test))]
    let on_preparing_committed = None;
    ActivationResources {
        idle_pool: &ctx.idle_pool,
        status: &ctx.status,
        idle_destroy_tracker: &ctx.idle_destroy_tracker,
        orphaned_active_runs: &ctx.orphaned_active_runs,
        reuse_state_notify: &ctx.reuse_state_notify,
        budget: &ctx.budget,
        home_cache: ctx.exec_config.home_cache.as_ref(),
        home_cache_snapshot: &ctx.home_cache_snapshot,
        blank_pool_diagnostics: &ctx.blank_pool_diagnostics,
        on_preparing_committed,
    }
}

fn acceptance_resources<'a>(ctx: &'a JobActivationContext<'_>) -> AcceptanceResources<'a> {
    AcceptanceResources {
        active_runs: &ctx.spawn_ctx.active_runs,
        idle_pool: ctx.idle_pool,
        status: ctx.status,
        mode_rx: ctx.mode_rx,
        run_registry: ctx.run_registry,
        provider: ctx.spawn_ctx.provider.as_ref(),
        budget: ctx.budget,
        idle_destroy_tracker: &ctx.spawn_ctx.idle_destroy_tracker,
        reuse_state_notify: ctx.spawn_ctx.reuse_state_notify.as_ref(),
        blank_pool_diagnostics: &ctx.spawn_ctx.blank_pool_diagnostics,
    }
}

pub(super) fn prepare_local_job(
    job: LocalJob,
    profiles: &BTreeMap<String, ProfileConfig>,
    factories: &BTreeMap<String, (SharedFactory, bool)>,
) -> Option<PreparedLocalJob> {
    let LocalJob { candidate } = job;
    let run_id = candidate.run_id();
    let profile_name = candidate.profile_name();
    let Some(profile) = prepare_job_profile(profile_name, profiles, factories) else {
        warn!(run_id = %run_id, profile = %profile_name, "unknown profile or missing factory, skipping");
        return None;
    };
    Some(PreparedLocalJob { candidate, profile })
}

/// Profile lookup shared by discovery and authenticated complete-input intake.
/// The intake path must not log an unknown caller-supplied profile or payload.
pub(super) fn prepare_job_profile(
    profile_name: &str,
    profiles: &BTreeMap<String, ProfileConfig>,
    factories: &BTreeMap<String, (SharedFactory, bool)>,
) -> Option<ExecutionProfile> {
    let profile = profiles.get(profile_name)?;
    let (factory, restore_guest_state) = factories.get(profile_name)?;
    Some(ExecutionProfile {
        profile_name: profile_name.to_owned(),
        rootfs_hash: profile.rootfs_hash.clone(),
        vcpu: profile.vcpu,
        memory_mb: profile.memory_mb,
        home_disk_mb: profile.home_disk_mb,
        restore_guest_state: *restore_guest_state,
        factory: Arc::clone(factory),
    })
}

pub(super) async fn prepare_accepted_job(
    acceptance: SandboxAcceptedJob,
    profile: ExecutionProfile,
    mut ctx: JobActivationContext<'_>,
) -> ReactorResult<JobActivationResult> {
    let run_id = acceptance.job.context().run_id;
    let ExecutionProfile {
        profile_name,
        rootfs_hash: job_rootfs_hash,
        vcpu: job_vcpu,
        memory_mb: job_memory,
        home_disk_mb: job_home_disk_mb,
        restore_guest_state,
        factory,
    } = profile;
    let restore_guest_state = &restore_guest_state;
    let factory = &factory;
    let device_rate_limits = ctx.spawn_ctx.device_rate_limits.clone();
    let SandboxAcceptedJob {
        preferred_home_source,
        job,
        resource,
        cancellation,
        accepted_at,
        blank_pool_selection,
    } = acceptance;
    let mut pre_spawn_timing =
        RunnerPreSpawnTiming::start_at(accepted_at, &ctx.spawn_ctx.pre_spawn_concurrency);
    if let Some(selection) = blank_pool_selection {
        pre_spawn_timing.record_blank_pool_selection(selection);
    }
    let started_at = Instant::now();
    let resume_session_error = validate_resume_session_id(job.context()).err();
    pre_spawn_timing.record_phase_elapsed(RunnerPreSpawnPhase::ResumeSessionValidation, started_at);
    if let Some(error) = resume_session_error {
        let needs_reuse_state_refresh = matches!(&resource, SandboxAcceptedResource::Reusable(_));
        complete_without_sandbox(
            job,
            cancellation,
            resource,
            ActivationFailureDiagnostics::from_timing(&pre_spawn_timing),
            crate::executor::ExecutionFailure::from_error(error),
            &mut ctx,
        )
        .await;
        return Ok(JobActivationResult::completed(needs_reuse_state_refresh));
    }
    info!(run_id = %run_id, profile = %profile_name, "accepted job, spawning executor");
    let started_at = Instant::now();
    pre_spawn_timing.record_phase_elapsed(RunnerPreSpawnPhase::DeviceRateLimits, started_at);

    // Hide the job reuse key from heartbeats before unpark or fallback
    // cleanup can yield. Otherwise a concurrent heartbeat could briefly
    // advertise stale home-cache state for an active run.
    let active_run_guard = ctx.spawn_ctx.active_runs.register(
        run_id,
        job.context().reuse_key().map(str::to_owned),
        profile_name.clone(),
    );
    let cancellation_handle = cancellation.handle();

    let (
        reuse_entry,
        active_lease,
        reuse_result,
        idle_snapshot,
        needs_reuse_state_refresh,
        activation_transfer_guard,
    ) = match resource {
        SandboxAcceptedResource::Fresh(job_lease) => {
            let ReuseFromPoolReady {
                reuse_entry,
                active_lease,
                reuse_result,
                idle_snapshot,
                needs_reuse_state_refresh: refresh,
                transfer_guard,
            } = match try_reuse_from_pool(
                run_id,
                ReuseActivationRequest {
                    profile_name: &profile_name,
                    device_rate_limits: &device_rate_limits,
                    home_disk_mb: job_home_disk_mb,
                    rootfs_hash: &job_rootfs_hash,
                    context: job.context(),
                    job_lease,
                },
                &activation_resources(ctx.spawn_ctx),
                &mut pre_spawn_timing,
                &cancellation_handle,
            )
            .await
            {
                Ok(ready) => ready,
                Err(failure) => {
                    let completion = complete_execution_failure(
                        job,
                        cancellation,
                        ActivationFailureDiagnostics::from_timing(&pre_spawn_timing),
                        crate::executor::ExecutionFailure::from_error(failure.error),
                        ctx.spawn_ctx,
                    )
                    .await;
                    drop(active_run_guard);
                    completion.flush_telemetry().await;
                    return Ok(JobActivationResult::completed(true));
                }
            };
            (
                reuse_entry,
                active_lease,
                reuse_result,
                idle_snapshot,
                refresh,
                transfer_guard,
            )
        }
        SandboxAcceptedResource::Reusable(reservation) => {
            let transfer_guard = cancellation_handle.transfer_guard().await;
            if cancellation_handle.is_cancelled() {
                drop(transfer_guard);
                drop(active_run_guard);
                complete_without_sandbox(
                    job,
                    cancellation,
                    SandboxAcceptedResource::Reusable(reservation),
                    ActivationFailureDiagnostics::from_timing(&pre_spawn_timing),
                    crate::executor::ExecutionFailure::cancelled(),
                    &mut ctx,
                )
                .await;
                return Ok(JobActivationResult::completed(true));
            }
            match activate_reserved_idle(
                reservation,
                ReservedActivationRequest {
                    run_id,
                    required_home_source_run_id: None,
                    profile_name: &profile_name,
                    device_rate_limits: &device_rate_limits,
                    home_disk_mb: job_home_disk_mb,
                    rootfs_hash: &job_rootfs_hash,
                    context: job.context(),
                },
                &activation_resources(ctx.spawn_ctx),
                &mut pre_spawn_timing,
            )
            .await
            {
                ReservedActivation::Ready {
                    reuse_entry,
                    active_lease,
                    reuse_result,
                    idle_snapshot,
                } => (
                    reuse_entry.map(|entry| *entry),
                    active_lease,
                    reuse_result,
                    Some(idle_snapshot),
                    true,
                    Some(transfer_guard),
                ),
                ReservedActivation::CannotStart {
                    budget_lease,
                    reuse_result: _,
                    error,
                } => {
                    drop(transfer_guard);
                    let failure = crate::executor::ExecutionFailure::from_error(error);
                    if let Some(budget_lease) = budget_lease {
                        complete_without_sandbox(
                            job,
                            cancellation,
                            SandboxAcceptedResource::Fresh(budget_lease),
                            ActivationFailureDiagnostics::from_timing(&pre_spawn_timing),
                            failure,
                            &mut ctx,
                        )
                        .await;
                    } else {
                        let completion = complete_execution_failure(
                            job,
                            cancellation,
                            ActivationFailureDiagnostics::from_timing(&pre_spawn_timing),
                            failure,
                            ctx.spawn_ctx,
                        )
                        .await;
                        completion.flush_telemetry().await;
                    }
                    return Ok(JobActivationResult::completed(true));
                }
            }
        }
    };

    let mut activation = JobActivationGuard::new(
        JobActivationSetup {
            required_home_source_run_id: preferred_home_source,
            job,
            rootfs_hash: job_rootfs_hash,
            cancellation,
            profile_name,
            vcpu: job_vcpu,
            memory_mb: job_memory,
            home_disk_mb: job_home_disk_mb,
            restore_guest_state: *restore_guest_state,
            device_rate_limits,
            factory: Arc::clone(factory),
            resource: ReadyExecutionResource {
                reuse_entry,
                active_lease,
                reuse_result,
                idle_snapshot,
            },
            pre_spawn_timing,
            active_run_guard,
        },
        job_activation_resources(ctx.spawn_ctx),
    );
    match AssertUnwindSafe(prepare_spawn_job_request(&mut activation, ctx.spawn_ctx))
        .catch_unwind()
        .await
    {
        Ok(Ok(())) => {}
        Ok(Err(error)) => {
            activation
                .recover(error.recovery_reason(), error.to_string())
                .await
                .map_err(|error| ReactorError::Internal(error.to_string()))?
                .finish()
                .await;
            drop(activation_transfer_guard);
            return Ok(JobActivationResult::completed(true));
        }
        Err(panic) => {
            if let Err(error) = activation.recover_setup_panic().await {
                tracing::error!(%error, "job activation panic recovery failed");
            }
            drop(activation_transfer_guard);
            std::panic::resume_unwind(panic);
        }
    };
    let result = JobActivationResult {
        needs_reuse_state_refresh,
        prepared: Some(Box::new(activation)),
    };
    // The published setup now has its own guarded result owner. Cancellation
    // must not wait for Reactor to consume that result and release this gate.
    drop(activation_transfer_guard);
    Ok(result)
}

pub(super) fn job_activation_resources(ctx: &SpawnContext) -> JobActivationResources {
    JobActivationResources {
        provider: Arc::clone(&ctx.provider),
        exec_config: Arc::clone(&ctx.exec_config),
        status: Arc::clone(&ctx.status),
        orphaned_active_runs: ctx.orphaned_active_runs.clone(),
        reuse_state_notify: Arc::clone(&ctx.reuse_state_notify),
        idle_destroy_tracker: ctx.idle_destroy_tracker.clone(),
    }
}

pub(super) async fn prepare_spawn_job_request(
    activation: &mut JobActivationGuard,
    ctx: &SpawnContext,
) -> Result<(), JobActivationError> {
    activation.record_resource_budget_occupancy(&ctx.budget)?;
    #[cfg(test)]
    let run_id = activation.setup()?.job.context().run_id;
    #[cfg(test)]
    maybe_panic_outer_job(
        ctx.outer_job_panic,
        OuterJobPanicPoint::JobActivation,
        run_id,
    );
    activation.publish_active_status().await?;
    #[cfg(test)]
    ctx.test_observer.notify_active_run_status_published(run_id);
    Ok(())
}

pub(super) fn home_prepare_policy_for_job(
    setup: &JobActivationSetup,
    ctx: &SpawnContext,
) -> HomeImagePreparePolicy {
    select_home_prepare_policy(
        &setup.job,
        setup.required_home_source_run_id,
        &setup.profile_name,
        ctx.exec_config
            .home_cache
            .is_some()
            .then_some(&ctx.home_cache_snapshot),
    )
}

fn select_home_prepare_policy(
    job: &ExecutionJob,
    required_source: Option<RunId>,
    profile: &str,
    snapshot: Option<&HomeCacheStateSnapshot>,
) -> HomeImagePreparePolicy {
    if required_source.is_some() {
        HomeImagePreparePolicy::TryCacheWaitForLocalReclamation
    } else if snapshot.is_some_and(|snapshot| {
        job.context()
            .reuse_key()
            .is_some_and(|key| snapshot.has_compatible_home_hint(key, profile))
    }) {
        HomeImagePreparePolicy::TryCacheWithLockWait
    } else if job.is_supplied() {
        // Advisory inventory can miss a Home that is about to be published
        // by this Runner. Only wait for known local terminal work here.
        HomeImagePreparePolicy::TryCacheWaitForLocalReclamation
    } else {
        HomeImagePreparePolicy::SkipCache
    }
}

pub(super) fn finish_spawn_job_request(
    activation: &mut JobActivationGuard,
) -> Result<SpawnJobRequest, JobActivationError> {
    let sandbox_id = activation.sandbox_id();
    let JobActivationSetup {
        required_home_source_run_id,
        job,
        rootfs_hash,
        cancellation,
        profile_name,
        vcpu,
        memory_mb,
        home_disk_mb,
        restore_guest_state,
        device_rate_limits,
        factory,
        resource,
        pre_spawn_timing,
        active_run_guard,
    } = activation.take_setup_after_status()?;
    let ReadyExecutionResource {
        reuse_entry,
        active_lease,
        reuse_result,
        idle_snapshot,
    } = resource;
    drop(idle_snapshot);

    Ok(SpawnJobRequest {
        job,
        sandbox_id,
        job_profile: JobProfile {
            required_home_source_run_id,
            profile_name,
            rootfs_hash,
            vcpu,
            memory_mb,
            home_disk_mb,
            budget_lease: active_lease,
            restore_guest_state,
            device_rate_limits,
            factory,
            cancellation,
        },
        reuse_entry,
        reuse_result,
        pre_spawn_timing,
        active_run_guard,
    })
}

async fn complete_without_sandbox(
    job: ExecutionJob,
    cancellation: RunRegistration,
    resource: SandboxAcceptedResource,
    diagnostics: ActivationFailureDiagnostics,
    failure: crate::executor::ExecutionFailure,
    ctx: &mut JobActivationContext<'_>,
) {
    let completion =
        complete_execution_failure(job, cancellation, diagnostics, failure, ctx.spawn_ctx).await;
    rollback_sandbox_accepted_resource(resource, &acceptance_resources(ctx)).await;
    completion.flush_telemetry().await;
}

#[derive(Clone, Copy)]
struct ActivationFailureDiagnostics {
    blank_pool_selection: Option<BlankPoolSelection>,
}

impl ActivationFailureDiagnostics {
    fn from_timing(timing: &RunnerPreSpawnTiming) -> Self {
        Self {
            blank_pool_selection: timing.blank_pool_selection(),
        }
    }
}

struct ActivationFailureCompletion {
    telemetry: Option<JobTelemetry>,
}

impl ActivationFailureCompletion {
    async fn flush_telemetry(self) {
        if let Some(telemetry) = self.telemetry {
            telemetry.flush().await;
        }
    }
}

async fn complete_execution_failure(
    job: ExecutionJob,
    cancellation: RunRegistration,
    diagnostics: ActivationFailureDiagnostics,
    failure: crate::executor::ExecutionFailure,
    ctx: &SpawnContext,
) -> ActivationFailureCompletion {
    let (context, completion_auth, active_input_source) = job.into_parts();
    let run_id = context.run_id;
    drop(active_input_source);
    let telemetry = blank_pool_selection_telemetry(
        &context,
        diagnostics.blank_pool_selection,
        &ctx.exec_config,
    );
    report_pre_executor_failure(ctx.provider.as_ref(), run_id, completion_auth, failure).await;
    cancellation.unregister().await;
    ActivationFailureCompletion { telemetry }
}

pub(super) async fn recover_unconsumed_finalizing_activation(
    request: FinalizingActivationRequest,
    blank_pool_selection: Option<BlankPoolSelection>,
    ctx: &AcceptanceContext,
) {
    let FinalizingActivationRequest {
        job,
        cancellation,
        handoff_context,
        ..
    } = request;
    warn!(run_id = %job.context().run_id, "accepted job lost its reactor owner; completing without sandbox");
    let completion = complete_execution_failure(
        job,
        cancellation,
        ActivationFailureDiagnostics {
            blank_pool_selection,
        },
        crate::executor::ExecutionFailure::cancelled(),
        &ctx.spawn_ctx,
    )
    .await;
    // Keep the finalizing predecessor proof owned through provider completion.
    drop(handoff_context);
    completion.flush_telemetry().await;
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::test_fixtures::execution_context::execution_context_for_test;
    use runner_types::types::{HOME_AFFINITY_VERSION, HeldHomeState, HomeCacheCapability};

    #[test]
    fn checkout_policy_selects_local_reclamation_for_supplied_and_source_bound_runs() {
        let run_id = RunId::new_v4();
        let source = RunId::new_v4();
        let profile = "vm0/default";
        let context = || {
            let mut context = execution_context_for_test(run_id);
            context.reuse_key = Some("thread:checkout-policy".into());
            context
        };
        let local = ExecutionJob::local_with_active_input_source(run_id, context(), None).unwrap();
        let supplied = ExecutionJob::supplied(context(), None);
        let snapshot = HomeCacheStateSnapshot::new();
        assert_eq!(
            select_home_prepare_policy(&local, None, profile, Some(&snapshot)),
            HomeImagePreparePolicy::SkipCache
        );
        assert_eq!(
            select_home_prepare_policy(&supplied, None, profile, Some(&snapshot)),
            HomeImagePreparePolicy::TryCacheWaitForLocalReclamation
        );
        snapshot.upsert_home_cache_state(
            "physical-entry".into(),
            HeldHomeState {
                reuse_key: "thread:checkout-policy".into(),
                last_completed_at: "2026-12-04T00:00:00Z".into(),
                home_caches: vec![HomeCacheCapability {
                    profile: profile.into(),
                    home_affinity_version: HOME_AFFINITY_VERSION,
                    source_run_id: source,
                }],
            },
        );
        assert_eq!(
            select_home_prepare_policy(&supplied, None, profile, Some(&snapshot)),
            HomeImagePreparePolicy::TryCacheWithLockWait
        );
        assert_eq!(
            select_home_prepare_policy(&supplied, Some(source), profile, Some(&snapshot)),
            HomeImagePreparePolicy::TryCacheWaitForLocalReclamation
        );
    }
}
