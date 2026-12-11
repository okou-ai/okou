//! Startup owns its services until ready publication or completed rollback.
//! The running reactor receives the same concrete handles after this boundary.

use std::collections::BTreeMap;
use std::sync::Arc;
use std::time::Duration;

use tokio::sync::{Semaphore, mpsc};
use tracing::warn;

use super::acceptance_tasks::MAX_IN_FLIGHT_ACCEPTANCES;
use super::error::{ReactorError as RunnerError, ReactorResult as RunnerResult};
use super::factory_lifecycle::{shutdown_factory_instances, start_factories};
use super::home_cache_observation::{
    HomeCacheObservation, InitialHomeCacheObservation, InitialHomeCacheTask,
};
use super::signals::{SignalController, handle_stopping_signal};
use super::{
    ProviderState, ProxyState, RunPaths, RunnerInfo, RunnerSharedState, SandboxRuntimeConfig,
    ShutdownHandles, SignalSource, SignalState, abort_signal_handler_task,
};
use crate::SharedFactory;
use crate::executor::ExecutorConfig;
use crate::heartbeat::{HeartbeatContext, HeartbeatController, HeartbeatProfile};
use crate::idle_prune_control::PruneIdleListener;
use crate::ingress::dispatch::{self, DispatchIntake, DispatchWork, PreferredHomeProbe};
use crate::ingress::ephemeral_tasks::{self, EphemeralSubmission, EphemeralTaskIntake};
use crate::ingress::{IngressConfig, IngressRuntime};
use crate::lifecycle::RunnerMode;
use runner_lifecycle::home_image_cache::snapshot::HomeCacheStateSnapshot;
use runner_storage::SandboxOpReporter;

const INITIAL_HOME_CACHE_READINESS_TIMEOUT: Duration = Duration::from_secs(60);

/// Existing boot resources move together into startup and back to the reactor.
pub(super) struct StartupResources {
    // Drop dependent services before runtime even on an abandoned startup.
    // Their existing wrappers initiate cleanup; Drop is not a completed join.
    pub ingress: Option<IngressRuntime>,
    pub shutdown: ShutdownHandles,
    pub proxy: ProxyState,
    pub sandbox_runtime: SandboxRuntimeConfig,
}

pub(super) struct StartupContext<'a> {
    pub runner: &'a RunnerInfo,
    pub paths: &'a RunPaths,
    pub shared: &'a RunnerSharedState,
    pub provider: &'a ProviderState,
    pub exec_config: &'a ExecutorConfig,
    pub device_rate_limits: &'a Option<sandbox::DeviceRateLimits>,
}

pub(super) struct StartupInventory<'a> {
    pub heartbeat: HeartbeatContext,
    pub snapshot: &'a HomeCacheStateSnapshot,
    pub profiles: &'a BTreeMap<String, HeartbeatProfile>,
    pub reporter: Option<&'a SandboxOpReporter>,
    #[cfg(test)]
    pub test_hooks: &'a super::RunTestHooks,
}

/// Constructed only after all required startup work and ready status succeed.
pub(super) struct StartedRunner {
    pub resources: StartupResources,
    pub signal: SignalController,
    pub factories: BTreeMap<String, (SharedFactory, bool)>,
    pub prune_listener: PruneIdleListener,
    pub prune_admission: Arc<Semaphore>,
    pub startup_mode: RunnerMode,
    pub home_cache_observation: HomeCacheObservation,
    pub heartbeat: HeartbeatController,
    pub acceptance_slots: Arc<Semaphore>,
    pub dispatch_rx: mpsc::Receiver<DispatchWork>,
    pub ephemeral_rx: mpsc::Receiver<EphemeralSubmission>,
}

struct StartupOwner {
    // Keep factory/signal custody ahead of their backing resources
    // in the default field drop order, without adding another cleanup task.
    factories: BTreeMap<String, (SharedFactory, bool)>,
    initial_inventory: Option<InitialHomeCacheTask>,
    home_cache_observation: Option<HomeCacheObservation>,
    heartbeat: Option<HeartbeatController>,
    signal: SignalController,
    dispatch_rx: mpsc::Receiver<DispatchWork>,
    ephemeral_rx: mpsc::Receiver<EphemeralSubmission>,
    resources: StartupResources,
}

impl StartupOwner {
    /// Consume startup custody only after its dependent work has been joined.
    async fn rollback(mut self, ctx: &StartupContext<'_>, context: &'static str) {
        dispatch::reject_queued(self.dispatch_rx).await;
        ephemeral_tasks::reject_queued(self.ephemeral_rx).await;
        if let Some(task) = self.initial_inventory.take() {
            task.abort();
            match task.await {
                Ok((observation, _)) => self.home_cache_observation = Some(observation),
                Err(error) if error.is_cancelled() => {}
                Err(error) => warn!(%error, "failed to join initial home-cache inventory"),
            }
        }
        if let Some(mut observation) = self.home_cache_observation.take() {
            observation.stop_watching();
            if let Err(error) = observation.drain().await {
                warn!(%error, "failed to drain startup home-cache refresh");
            }
        }
        if let Some(mut heartbeat) = self.heartbeat.take() {
            if let Err(error) = heartbeat.drain().await {
                warn!(%error, "failed to drain startup heartbeat");
            }
            // A cancelled request may already have reached the API. Fence it
            // with a later sequence before shutting down its provider.
            heartbeat.into_terminal_heartbeat().send().await;
        }
        if !self.factories.is_empty()
            && let Err(error) = shutdown_factory_instances(&mut self.factories, None).await
        {
            if context == "startup_status_persistence_failure" {
                warn!(
                    %error,
                    "failed to shut down factories after startup status persistence failure"
                );
            } else {
                warn!(%error, context, "failed to shut down factories after startup failure");
            }
        }
        if let Some(cache) = ctx.exec_config.home_cache.as_ref() {
            cache.drain_pressure_reclamation().await;
        }
        let StartupResources {
            ingress,
            sandbox_runtime: SandboxRuntimeConfig { mut runtime },
            proxy:
                ProxyState {
                    mut mitm,
                    mitm_crash_rx: _mitm_crash_rx,
                },
            shutdown:
                ShutdownHandles {
                    kmsg_handle,
                    dns_handle,
                },
        } = self.resources;
        if let Some(ingress) = ingress {
            ingress.shutdown().await;
        }
        ctx.provider.provider.shutdown().await;
        if let Err(error) = dns_handle.stop().await {
            warn!(%error, "failed to clean up network-log helper after startup failure");
        }
        runtime.shutdown().await;
        if let Err(e) = mitm.kill_now().await {
            warn!(error = %e, context, "failed to kill proxy after startup failed");
        }
        if let Err(error) = kmsg_handle.stop().await {
            warn!(%error, "failed to clean up network-log helper after startup failure");
        }
        if let Err(error) = ctx.shared.status.set_mode(RunnerMode::Stopped).await {
            warn!(%error, context, "failed to persist stopped status after startup failure");
        }
        if let Some(task) = self.signal.handler_task.take() {
            abort_signal_handler_task(task, context).await;
        }
    }
}

/// None means readiness was cancelled, after rollback.
pub(super) async fn start(
    resources: StartupResources,
    ingress: Option<IngressConfig>,
    ctx: StartupContext<'_>,
    signals: SignalState,
    inventory: StartupInventory<'_>,
) -> RunnerResult<Option<StartedRunner>> {
    let signal = match signals.signal_source {
        SignalSource::Real(signals) => SignalController::spawn(
            ctx.provider.cancel.clone(),
            ctx.provider.cancel_tokens.clone(),
            signals,
            ctx.shared.parking_gate.clone(),
        ),
        #[cfg(test)]
        SignalSource::Override(controller) => controller,
    };
    let acceptance_slots = Arc::new(Semaphore::new(MAX_IN_FLIGHT_ACCEPTANCES));
    let dispatch_home_cache = ingress.as_ref().and(ctx.exec_config.home_cache.as_ref());
    let preferred_home_probe = dispatch_home_cache.map(|cache| {
        PreferredHomeProbe::new(
            cache.clone(),
            inventory.snapshot.clone(),
            ctx.runner
                .profiles
                .iter()
                .map(|(name, profile)| (name.clone(), profile.home_disk_mb))
                .collect(),
            ctx.shared.active_runs.clone(),
            Arc::clone(&ctx.shared.idle_pool),
            ctx.device_rate_limits.clone(),
            signal.mode_rx.clone(),
        )
    });
    let (dispatch_intake, dispatch_rx) =
        DispatchIntake::new(Arc::clone(&acceptance_slots), preferred_home_probe);
    let (ephemeral_intake, ephemeral_rx) = EphemeralTaskIntake::new();
    let mut startup = StartupOwner {
        resources,
        signal,
        dispatch_rx,
        ephemeral_rx,
        factories: BTreeMap::new(),
        initial_inventory: None,
        home_cache_observation: None,
        heartbeat: None,
    };

    // Both early failures own the same startup resources.
    let prune_listener = match ctx
        .shared
        .status
        .write_initial()
        .await
        .map_err(|error| {
            (
                RunnerError::Internal(format!("persist initial runner status: {error}")),
                "initial_status_persistence_failure",
            )
        })
        .and_then(|()| {
            PruneIdleListener::bind(&ctx.paths.home, &ctx.paths.base_dir, ctx.runner.identity)
                .map_err(|error| (RunnerError::from(error), "prune_control_startup_failure"))
        }) {
        Ok(listener) => listener,
        Err((error, context)) => {
            startup.rollback(&ctx, context).await;
            return Err(error);
        }
    };
    let prune_admission = Arc::new(Semaphore::new(1));

    if let Some(config) = ingress {
        match IngressRuntime::start(
            config.directory,
            ctx.runner.identity,
            config.hostname,
            &config.token,
            ctx.runner.release,
        )
        .await
        {
            Ok(ingress) => {
                ingress.enable_memory_warm(ctx.exec_config);
                ingress.enable_run_wss(
                    ctx.shared.active_runs.clone(),
                    ctx.provider.cancel_tokens.clone(),
                );
                startup.resources.ingress = Some(ingress);
            }
            Err(error) => {
                startup.rollback(&ctx, "ingress_startup_failure").await;
                return Err(RunnerError::Internal(format!(
                    "start Runner ingress: {error}"
                )));
            }
        }
    }

    startup.initial_inventory = Some(HomeCacheObservation::begin_initialization(
        ctx.exec_config.home_cache.as_ref(),
        inventory.snapshot,
        inventory.profiles,
        ctx.runner.identity,
        inventory.reporter,
        #[cfg(test)]
        inventory.test_hooks,
    ));

    let readiness: RunnerResult<()> = async {
        ctx.provider.provider.prepare_startup_readiness().await?;
        tokio::select! {
            biased;
            () = ctx.provider.cancel.cancelled() => Err(RunnerError::Internal("catalog initialization cancelled".into())),
            result = startup.resources.proxy.mitm.prepare_catalog() => result.map_err(Into::into),
        }
    }
    .await;
    if let Err(error) = readiness {
        let startup_readiness_cancelled = ctx.provider.cancel.is_cancelled();
        let cleanup_reason = if startup_readiness_cancelled {
            "provider_startup_readiness_cancelled"
        } else {
            "provider_startup_readiness_failure"
        };
        startup.rollback(&ctx, cleanup_reason).await;
        if startup_readiness_cancelled {
            return Ok(None);
        }
        return Err(error);
    }

    startup.factories = match start_factories(
        &ctx.runner.profiles,
        startup.resources.sandbox_runtime.runtime.as_mut(),
        ctx.exec_config.home_cache.as_ref(),
    )
    .await
    {
        Ok(factories) => factories,
        Err(error) => {
            startup.rollback(&ctx, "factory_startup_failure").await;
            return Err(error);
        }
    };
    // Initial inventory publishes a Running heartbeat, so public reachability
    // must be established before that report as well as ready status below.
    if let Some(ingress) = &startup.resources.ingress {
        let health = async {
            #[cfg(test)]
            if let Some(client) = &inventory.test_hooks.ingress_client {
                return ingress.check_public_health_with_client(client).await;
            }
            ingress.check_public_health().await
        };
        let readiness = tokio::select! {
            biased;
            () = ctx.provider.cancel.cancelled() => Err(std::io::Error::other("Runner ingress readiness cancelled")),
            result = health => result,
        };
        if let Err(error) = readiness {
            let cancelled = ctx.provider.cancel.is_cancelled();
            startup.rollback(&ctx, "ingress_readiness_failure").await;
            return if cancelled {
                Ok(None)
            } else {
                Err(RunnerError::Internal(format!(
                    "verify public Runner ingress: {error}"
                )))
            };
        }
    }
    let readiness = {
        let cache_readiness =
            finish_initial_inventory(&mut startup, &inventory, dispatch_intake, ephemeral_intake);
        let cache_readiness =
            tokio::time::timeout(INITIAL_HOME_CACHE_READINESS_TIMEOUT, cache_readiness);
        tokio::pin!(cache_readiness);
        tokio::select! {
            biased;
            () = ctx.provider.cancel.cancelled() => Err(RunnerError::Internal("initial home-cache readiness cancelled".into())),
            result = &mut cache_readiness => result.unwrap_or_else(|_| Err(RunnerError::Internal("initial home-cache readiness timed out after 60s".into()))),
        }
    };
    if let Err(error) = readiness {
        let cancelled = ctx.provider.cancel.is_cancelled();
        startup
            .rollback(&ctx, "initial_home_cache_readiness_failure")
            .await;
        return if cancelled { Ok(None) } else { Err(error) };
    }
    let startup_mode = startup.signal.lifecycle.mark_startup_ready();
    if let Err(error) = ctx.shared.status.set_mode(startup_mode).await {
        handle_stopping_signal(
            "startup status persistence failure",
            &ctx.provider.cancel,
            &ctx.provider.cancel_tokens,
            &startup.signal.lifecycle,
        )
        .await;
        startup
            .rollback(&ctx, "startup_status_persistence_failure")
            .await;
        return Err(RunnerError::Internal(format!(
            "persist ready runner status: {error}"
        )));
    }

    match startup {
        StartupOwner {
            resources,
            signal,
            factories,
            initial_inventory: None,
            home_cache_observation: Some(home_cache_observation),
            heartbeat: Some(heartbeat),
            dispatch_rx,
            ephemeral_rx,
        } => Ok(Some(StartedRunner {
            resources,
            signal,
            factories,
            prune_listener,
            prune_admission,
            startup_mode,
            home_cache_observation,
            heartbeat,
            acceptance_slots,
            dispatch_rx,
            ephemeral_rx,
        })),
        startup => {
            startup
                .rollback(&ctx, "missing_startup_inventory_owner")
                .await;
            Err(RunnerError::Internal(
                "startup inventory ownership missing after readiness".into(),
            ))
        }
    }
}

async fn finish_initial_inventory(
    startup: &mut StartupOwner,
    inventory: &StartupInventory<'_>,
    dispatch_intake: DispatchIntake,
    ephemeral_intake: EphemeralTaskIntake,
) -> RunnerResult<()> {
    let initialized = startup
        .initial_inventory
        .as_mut()
        .ok_or_else(|| RunnerError::Internal("initial home-cache inventory task missing".into()))?
        .await;
    // Retire even a failed completed handle before rollback can join it again.
    startup.initial_inventory = None;
    let (initialized, initial) = initialized.map_err(|error| {
        RunnerError::Internal(format!("initial home-cache inventory task failed: {error}"))
    })?;
    startup.home_cache_observation = Some(initialized);
    if !inventory.snapshot.home_cache_loaded() {
        return Err(RunnerError::Internal(
            "initial home-cache inventory scan incomplete".into(),
        ));
    }
    let mode = match startup.signal.lifecycle.current_mode() {
        RunnerMode::Starting => RunnerMode::Running,
        mode => mode,
    };
    let change = match initial {
        InitialHomeCacheObservation::Change(change) => Some(change),
        InitialHomeCacheObservation::LoadedSnapshot | InitialHomeCacheObservation::Empty => None,
    };
    // The API can route offers before acknowledging the initial Running
    // heartbeat. Queue them here, then let the reactor take custody after startup.
    if let Some(ingress) = &startup.resources.ingress {
        #[cfg(test)]
        let dispatch_intake = {
            let mut intake = dispatch_intake;
            intake.work_queued = inventory.test_hooks.dispatch_work_queued.clone();
            intake
        };
        ingress.enable_dispatch(dispatch_intake);
        ingress.enable_ephemeral_tasks(ephemeral_intake);
    }
    let controller = startup
        .heartbeat
        .insert(HeartbeatController::new(inventory.heartbeat.clone()));
    controller.report_initial_home_cache(mode, change).await?;
    Ok(())
}
