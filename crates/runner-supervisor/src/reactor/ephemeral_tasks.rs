//! Reactor-owned admission and capacity for non-Run sandbox work.

use std::collections::{BTreeMap, HashMap};
use std::sync::Arc;

use runner_lifecycle::home_image_cache::HOME_IMAGE_SPACE_RESERVE;
use runner_lifecycle::lifecycle::RunnerMode;
use runner_lifecycle::resource_budget::ResourceBudget;
use runner_network::proxy::{MitmEphemeralControl, MitmProxy, MitmRecovery};
use runner_types::profile_name::DEFAULT_PROFILE;
use sandbox::{HomeDriveConfig, ResourceLimits, SandboxConfig, SandboxId};
use tokio::sync::{Semaphore, oneshot};
use tokio::task::{Id, JoinError, JoinSet};
use tokio_util::sync::CancellationToken;

use super::{CapacityPolicy, RunnerInfo};
use crate::SharedFactory;
use crate::ephemeral_task::{self, RetainedSandbox, TaskOutcome, Teardown};
use crate::ingress::ephemeral_tasks::EphemeralSubmission;
use crate::orphan_reap::{EphemeralLease, OrphanedEphemeralSandboxes};

struct InFlight {
    lease: EphemeralLease,
    clients: Option<(CancellationToken, oneshot::Sender<TaskOutcome>)>,
}

struct Completion {
    teardown: Teardown,
    outcome: TaskOutcome,
}

pub(super) struct EphemeralTasks {
    slots: Arc<Semaphore>,
    headroom: (u32, u32),
    tasks: JoinSet<Completion>,
    in_flight: HashMap<Id, InFlight>,
    pub(super) orphans: OrphanedEphemeralSandboxes,
}

impl EphemeralTasks {
    pub(super) fn new(runner: &RunnerInfo, capacity: &CapacityPolicy) -> Self {
        let headroom = runner.profiles.values().fold(
            (capacity.min_vcpu, capacity.min_memory_mb),
            |(vcpu, memory_mb), profile| (vcpu.max(profile.vcpu), memory_mb.max(profile.memory_mb)),
        );
        Self {
            slots: Arc::new(Semaphore::new(usize::from(
                capacity.max_concurrent_ephemeral,
            ))),
            headroom,
            tasks: JoinSet::new(),
            in_flight: HashMap::new(),
            orphans: OrphanedEphemeralSandboxes::default(),
        }
    }

    pub(super) fn is_empty(&self) -> bool {
        self.tasks.is_empty()
    }

    pub(super) fn proxy_can_restart(&self) -> bool {
        self.is_empty() && !self.orphans.may_have_live_vms()
    }

    pub(super) fn admit(
        &mut self,
        submission: EphemeralSubmission,
        mode: RunnerMode,
        control: Option<MitmEphemeralControl>,
        runner: &RunnerInfo,
        capacity: &CapacityPolicy,
        factories: &BTreeMap<String, (SharedFactory, bool)>,
    ) {
        let EphemeralSubmission {
            request,
            cancel,
            reply,
        } = submission;
        if cancel.is_cancelled() {
            return;
        }
        let (RunnerMode::Running, Some(control), Some(profile), Some((factory, restore))) = (
            mode,
            control,
            runner.profiles.get(DEFAULT_PROFILE),
            factories.get(DEFAULT_PROFILE),
        ) else {
            let _ = reply.send(TaskOutcome::Unavailable);
            return;
        };
        let Ok(slot) = self.slots.clone().try_acquire_owned() else {
            let _ = reply.send(TaskOutcome::Busy);
            return;
        };
        let Some(budget) = ResourceBudget::try_reserve_lease_with_headroom(
            &capacity.budget,
            profile.vcpu,
            profile.memory_mb,
            self.headroom.0,
            self.headroom.1,
        ) else {
            let _ = reply.send(TaskOutcome::Busy);
            return;
        };

        let lease = EphemeralLease {
            sandbox_id: SandboxId::new_v4(),
            task_id: request.task_id(),
            _budget: budget,
            _slot: slot,
        };
        let config = SandboxConfig {
            id: lease.sandbox_id,
            resources: ResourceLimits {
                cpu_count: profile.vcpu,
                memory_mb: profile.memory_mb,
            },
            device_rate_limits: capacity.device_rate_limits.clone(),
            home_drive: Some(HomeDriveConfig {
                size_mb: profile.home_disk_mb,
                seed_image: None,
                space_reserve: HOME_IMAGE_SPACE_RESERVE,
            }),
        };
        let factory = factory.clone();
        let restore = *restore;
        let task_cancel = cancel.clone();
        let task = self.tasks.spawn(async move {
            let (outcome, teardown) = ephemeral_task::run(
                factory.as_ref().as_ref(),
                config,
                restore,
                request,
                control,
                task_cancel,
            )
            .await;
            Completion { outcome, teardown }
        });
        // Reactor custody survives a task panic without shared locks. It is
        // moved into orphan custody if the physical owner is still uncertain.
        self.in_flight.insert(
            task.id(),
            InFlight {
                lease,
                clients: Some((cancel, reply)),
            },
        );
    }

    pub(super) fn control_for_admission(
        mitm: &MitmProxy,
        recovery: &MitmRecovery,
        crash_pending: bool,
    ) -> Option<MitmEphemeralControl> {
        if recovery.is_recovering() || crash_pending {
            return None;
        }
        mitm.ephemeral_control()
    }

    pub(super) fn cancel_active(&self) {
        for active in self.in_flight.values() {
            if let Some((cancel, _)) = &active.clients {
                cancel.cancel();
            }
        }
    }

    pub(super) async fn join_one(&mut self) {
        if let Some(result) = self.tasks.join_next_with_id().await {
            self.finish(result);
        }
    }

    fn finish(&mut self, result: Result<(Id, Completion), JoinError>) {
        let (id, completion) = match result {
            Ok(result) => result,
            Err(error) => (
                error.id(),
                Completion {
                    outcome: TaskOutcome::Failed,
                    teardown: Teardown::Uncertain(None),
                },
            ),
        };
        let Some(InFlight { lease, clients }) = self.in_flight.remove(&id) else {
            return;
        };
        match completion.teardown {
            Teardown::Settled => drop(lease),
            Teardown::Uncertain(sandbox) => self.orphans.insert(lease, sandbox),
        }
        if let Some((_, reply)) = clients {
            let _ = reply.send(completion.outcome);
        }
    }

    pub(super) fn reconcile_ready(&mut self, factories: &BTreeMap<String, (SharedFactory, bool)>) {
        let Some((factory, _)) = factories.get(DEFAULT_PROFILE) else {
            return;
        };
        for (lease, sandbox) in self.orphans.take_ready() {
            self.spawn_orphan_cleanup(lease, sandbox, factory.clone());
        }
    }

    fn spawn_orphan_cleanup(
        &mut self,
        lease: EphemeralLease,
        sandbox: RetainedSandbox,
        factory: SharedFactory,
    ) {
        let task = self.tasks.spawn(async move {
            let teardown = sandbox.reconcile(factory.as_ref().as_ref()).await;
            Completion {
                teardown,
                outcome: TaskOutcome::Failed,
            }
        });
        self.in_flight.insert(
            task.id(),
            InFlight {
                lease,
                clients: None,
            },
        );
    }

    pub(super) async fn drain(&mut self) {
        while let Some(result) = self.tasks.join_next_with_id().await {
            self.finish(result);
        }
    }

    pub(super) async fn destroy_shutdown_orphans(
        &mut self,
        factories: &BTreeMap<String, (SharedFactory, bool)>,
    ) {
        let Some((factory, _)) = factories.get(DEFAULT_PROFILE) else {
            return;
        };
        for (_lease, sandbox) in self.orphans.take_all() {
            sandbox.destroy_at_shutdown(factory.as_ref().as_ref()).await;
        }
    }
}
