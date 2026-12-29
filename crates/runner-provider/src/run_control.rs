//! Run controls shared by acceptance, the provider and execution.
//!
//! Each accepted Run has one registration. It owns the cancellation handle
//! and, for interactive API Runs, the wake channel for its input reader.
//! [`RunRegistration::unregister`] closes that channel, retires the handle and
//! joins reconciliation outside the registry lock. Retirement is independent
//! of stop intent so cooperative recovery can still observe a hard escalation.
//!
//! ## Cancellation protocol
//!
//! A registration is unique by run ID. A duplicate registration is rejected
//! so that provider and local cancellation continue to target the active
//! handle. [`RunControlRegistry::begin_hard_stop`] marks the hard-stop
//! barrier and returns a snapshot of registrations that existed at that
//! point. The caller dispatches hard cancellation to that snapshot. A
//! registration created after the barrier is inserted and then returned with
//! hard cancellation already requested.
//!
//! Each handle exposes an aggregate cancellation token and two independent
//! class-specific tokens through [`RunCancellationSignals`]. Either a
//! cooperative-user request or a hard request cancels the aggregate token;
//! only the matching class-specific token is cancelled. Request methods return
//! whether their cancellation class changed from not requested to requested.
//! The signals are monotonic, so a hard cancellation remains observable after
//! a cooperative request and a cooperative request does not imply hard
//! cancellation.
//!
//! ## Ownership transfer protocol
//!
//! The handle's transfer gate serializes cancellation requests with ownership
//! transitions for a sandbox. A caller transferring or publishing ownership
//! should acquire [`RunCancellationHandle::transfer_guard`], inspect the
//! applicable cancellation signal while holding it, perform the ownership
//! transition, and release the guard only after the transition is complete.
//! The gate is not itself a cancellation signal.
//!
//! A caller must not await the transfer gate while holding another shared lock
//! whose release is needed by cancellation or finalization. It should use
//! [`RunCancellationHandle::try_transfer_guard`] while holding that lock and,
//! when the attempt fails, release the other lock before awaiting the gate.
//! The idle-pool publication path in
//! [`sandbox_finalization`](https://github.com/okou-ai/okou/blob/main/crates/runner/src/cmd/start/sandbox_finalization.rs#L809-L829)
//! follows this ordering. The broader lifecycle is exercised by
//! [`signals`](https://github.com/okou-ai/okou/blob/main/crates/runner-supervisor/src/reactor/signals.rs),
//! [`provider cancellation`](https://github.com/okou-ai/okou/blob/main/crates/runner-provider/src/provider/api_cancellation_reconciliation.rs),
//! [`job activation`](https://github.com/okou-ai/okou/blob/main/crates/runner-supervisor/src/reactor/job_activation.rs),
//! [`sandbox finalization`](https://github.com/okou-ai/okou/blob/main/crates/runner/src/cmd/start/sandbox_finalization.rs#L697-L732),
//! and the focused
//! [`registration tests`](https://github.com/okou-ai/okou/blob/main/crates/runner-provider/src/run_control/tests/mod.rs).
//! The job-discovery-specific ownership lifecycle is described in
//! [issue #30953](https://github.com/vm0-ai/vm0/issues/30953).

use std::collections::HashMap;
use std::future::Future;
use std::sync::Arc;

use tokio::sync::{Mutex, OwnedMutexGuard, watch};
use tokio_util::sync::CancellationToken;
use tokio_util::task::TaskTracker;

use runner_types::ids::RunId;

#[derive(Clone, Debug, Default)]
/// One control destination per registered Run.
pub struct RunControlRegistry {
    inner: Arc<Mutex<RunControlRegistryState>>,
}

#[derive(Debug, Default)]
struct RunControlRegistryState {
    registrations: HashMap<RunId, RegisteredRun>,
    hard_stopping: bool,
}

#[derive(Debug)]
struct RegisteredRun {
    cancellation: RunCancellationHandle,
    input: Option<watch::Sender<()>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
/// Registration failed because the run ID already has an active entry.
pub struct DuplicateRunRegistration;

#[derive(Debug)]
#[must_use = "the registration must remain owned until its run is cleaned up"]
/// Lifecycle owner for one entry in a [`RunControlRegistry`].
///
/// Keep this value alive from registration through acceptance, activation,
/// execution, and the final cleanup path so provider or lifecycle cancellation
/// can continue to find the run. Registration teardown is explicit: dropping
/// this value does not unregister it, so callers must invoke
/// [`Self::unregister`]. The boolean result distinguishes removal of the
/// current entry from a stale registration that has already been replaced or
/// removed.
pub struct RunRegistration {
    registry: RunControlRegistry,
    run_id: RunId,
    handle: RunCancellationHandle,
}

#[derive(Clone, Debug)]
/// Cloneable cancellation state for one run.
///
/// Clones share the aggregate token, the cooperative-user token, the hard
/// token, and the transfer gate. Use the class-specific signals when behavior
/// differs between cooperative recovery and destructive hard cancellation.
/// Cancellation requests and sandbox ownership transitions are serialized by
/// the transfer gate.
pub struct RunCancellationHandle {
    inner: Arc<RunCancellationInner>,
}

/// Monotonic stop intent: hard supersedes cooperative recovery.
#[derive(Clone, Copy, Debug, Eq, Ord, PartialEq, PartialOrd)]
pub enum RunCancellationMode {
    Cooperative,
    Hard,
}

#[derive(Clone, Debug)]
/// Cancellation tokens consumed by execution and recovery paths.
///
/// [`Self::any`] is cancelled by either cancellation class. [`Self::cooperative_user`]
/// is cancelled only by a cooperative-user request, and [`Self::hard`] is
/// cancelled only by a hard request. The class-specific tokens are independent
/// monotonic signals rather than interchangeable aliases.
pub struct RunCancellationSignals {
    any: CancellationToken,
    cooperative_user: CancellationToken,
    hard: CancellationToken,
}

#[derive(Debug)]
struct RunCancellationInner {
    token: CancellationToken,
    cooperative_user_token: CancellationToken,
    hard_token: CancellationToken,
    transfer_gate: Arc<Mutex<()>>,
    stop_intent: watch::Sender<Option<RunCancellationMode>>,
    retired: CancellationToken,
    reconciliation: std::sync::Mutex<Option<TaskTracker>>,
}

impl RunControlRegistry {
    /// Create an empty registry with no hard-stop barrier set.
    pub fn new() -> Self {
        Self::default()
    }

    /// Register one run and return the registration that owns its entry.
    ///
    /// Registration is unique by `run_id`; a duplicate returns
    /// [`DuplicateRunRegistration`] and leaves the existing
    /// handle untouched. If [`Self::begin_hard_stop`] has already run, the new
    /// entry is inserted and then hard-cancelled before this method returns.
    pub async fn register(
        &self,
        run_id: RunId,
    ) -> Result<RunRegistration, DuplicateRunRegistration> {
        let handle = RunCancellationHandle::new();
        let hard_stopping = {
            let mut state = self.inner.lock().await;
            if state.registrations.contains_key(&run_id) {
                return Err(DuplicateRunRegistration);
            }
            state.registrations.insert(
                run_id,
                RegisteredRun {
                    cancellation: handle.clone(),
                    input: None,
                },
            );
            state.hard_stopping
        };
        if hard_stopping {
            handle.request_hard_cancellation().await;
        }
        Ok(RunRegistration {
            registry: self.clone(),
            run_id,
            handle,
        })
    }

    /// Clone the current handle for `run_id`, if it is registered.
    ///
    /// The returned handle does not own registry membership. The corresponding
    /// [`RunRegistration`] must remain owned until the run's
    /// cleanup path calls [`RunRegistration::unregister`].
    pub async fn handle(&self, run_id: RunId) -> Option<RunCancellationHandle> {
        let state = self.inner.lock().await;
        Some(state.registrations.get(&run_id)?.cancellation.clone())
    }

    /// Bind the API input reader to the same registration as the stop observer.
    pub(crate) async fn bind_supplied(
        &self,
        run_id: RunId,
        input: Option<watch::Sender<()>>,
    ) -> Option<RunCancellationHandle> {
        let mut state = self.inner.lock().await;
        let run = state.registrations.get_mut(&run_id)?;
        run.input = input;
        Some(run.cancellation.clone())
    }

    /// Record intent without waiting for any Run to finish a transfer.
    pub async fn stop(&self, ids: &[RunId], mode: RunCancellationMode) {
        let state = self.inner.lock().await;
        for id in ids {
            if let Some(run) = state.registrations.get(id) {
                run.cancellation.observe_stop_intent(mode);
            }
        }
    }

    /// The API owns the queue. A single pending wake covers all input
    /// requests received before the reader resumes.
    pub async fn wake_inputs(&self, ids: &[RunId]) {
        let state = self.inner.lock().await;
        for id in ids {
            if let Some(wake) = state
                .registrations
                .get(id)
                .and_then(|run| run.input.as_ref())
            {
                wake.send_replace(());
            }
        }
    }

    /// Clone handles for the registered run IDs in `run_ids`.
    ///
    /// Missing IDs are omitted. The returned map is a snapshot of handles and
    /// does not change registry membership.
    pub async fn handles_for(&self, run_ids: &[RunId]) -> HashMap<RunId, RunCancellationHandle> {
        let state = self.inner.lock().await;
        run_ids
            .iter()
            .filter_map(|run_id| {
                state
                    .registrations
                    .get(run_id)
                    .map(|run| (*run_id, run.cancellation.clone()))
            })
            .collect()
    }

    #[cfg(test)]
    /// Test whether a run ID currently has a registry entry.
    pub async fn contains(&self, run_id: RunId) -> bool {
        self.inner.lock().await.registrations.contains_key(&run_id)
    }

    /// Return the run IDs in `run_ids` that are not currently registered.
    pub async fn missing_run_ids(&self, run_ids: &[RunId]) -> Vec<RunId> {
        let state = self.inner.lock().await;
        run_ids
            .iter()
            .copied()
            .filter(|run_id| !state.registrations.contains_key(run_id))
            .collect()
    }

    /// Enter the hard-stop barrier and snapshot the registrations before it.
    ///
    /// This method marks the registry as hard-stopping and returns cloned
    /// handles for entries that existed under the registry lock. It does not
    /// cancel those handles itself; the caller dispatches hard cancellation to
    /// the returned snapshot. A concurrent registration is ordered either
    /// before this barrier and appears in the snapshot, or after it and is
    /// returned by [`Self::register`] already hard-cancelled.
    pub async fn begin_hard_stop(&self) -> Vec<(RunId, RunCancellationHandle)> {
        let mut state = self.inner.lock().await;
        state.hard_stopping = true;
        state
            .registrations
            .iter()
            .map(|(run_id, run)| (*run_id, run.cancellation.clone()))
            .collect()
    }
}

impl RunRegistration {
    /// Clone the handle associated with this registration.
    pub fn handle(&self) -> RunCancellationHandle {
        self.handle.clone()
    }

    /// Clone the aggregate token, which observes either cancellation class.
    pub fn token(&self) -> CancellationToken {
        self.handle.token()
    }

    #[cfg(test)]
    /// Test whether either cancellation class has been requested.
    pub fn is_cancelled(&self) -> bool {
        self.handle.is_cancelled()
    }

    /// Request hard cancellation for this registration's run.
    ///
    /// Returns `true` only when hard cancellation was not already requested.
    /// The request also cancels the aggregate token and is serialized with
    /// ownership transitions by the transfer gate.
    pub async fn request_hard_cancellation(&self) -> bool {
        self.handle.request_hard_cancellation().await
    }

    /// Remove this registration when it is still the current entry.
    ///
    /// Returns `true` when this call removed the mapping for the registration's
    /// run ID. Returns `false` for a stale registration or an entry already
    /// removed by an earlier call. A stale registration cannot remove a
    /// replacement registration for the same run ID.
    /// Retirement cancels attached reconciliation work and gate waits; joining
    /// that work does not retain the registry lock or acquire the transfer gate.
    pub async fn unregister(&self) -> bool {
        let is_current = {
            let mut state = self.registry.inner.lock().await;
            let is_current = state
                .registrations
                .get(&self.run_id)
                .is_some_and(|run| run.cancellation.same_registration(&self.handle));
            // Serialize retirement with observer attachment before publishing a
            // vacant Run ID. Never join work while holding the registry lock.
            self.handle.retire();
            if is_current {
                state.registrations.remove(&self.run_id);
            }
            is_current
        };
        self.handle.wait_for_reconciliation().await;
        is_current
    }
}

impl RunCancellationHandle {
    /// Create an uncancelled handle with a fresh transfer gate.
    pub fn new() -> Self {
        Self {
            inner: Arc::new(RunCancellationInner {
                token: CancellationToken::new(),
                cooperative_user_token: CancellationToken::new(),
                hard_token: CancellationToken::new(),
                transfer_gate: Arc::new(Mutex::new(())),
                stop_intent: watch::Sender::new(None),
                retired: CancellationToken::new(),
                reconciliation: std::sync::Mutex::new(None),
            }),
        }
    }

    /// Clone the aggregate token, cancelled by either cancellation class.
    pub fn token(&self) -> CancellationToken {
        self.inner.token.clone()
    }

    /// Return whether cooperative or hard cancellation has been requested.
    pub fn is_cancelled(&self) -> bool {
        self.inner.token.is_cancelled()
    }

    /// Return whether hard cancellation has been requested.
    pub fn is_hard_cancelled(&self) -> bool {
        self.inner.hard_token.is_cancelled()
    }

    /// Snapshot the aggregate, cooperative-user, and hard cancellation tokens.
    pub fn signals(&self) -> RunCancellationSignals {
        RunCancellationSignals {
            any: self.inner.token.clone(),
            cooperative_user: self.inner.cooperative_user_token.clone(),
            hard: self.inner.hard_token.clone(),
        }
    }

    /// Request cooperative-user cancellation.
    ///
    /// The cooperative-user and aggregate tokens are cancelled while holding
    /// the transfer gate. Returns `true` only for the first request of this
    /// cancellation class; a hard request is tracked independently.
    pub async fn request_cooperative_user_cancellation(&self) -> bool {
        let _transfer_guard = self.transfer_guard().await;
        self.apply_cancellation(RunCancellationMode::Cooperative)
    }

    /// Request hard cancellation.
    ///
    /// The hard and aggregate tokens are cancelled while holding the transfer
    /// gate. Returns `true` only for the first request of the hard cancellation
    /// class; a cooperative-user request is tracked independently.
    pub async fn request_hard_cancellation(&self) -> bool {
        let _transfer_guard = self.transfer_guard().await;
        self.apply_cancellation(RunCancellationMode::Hard)
    }

    /// Record a push or reconciliation result without waiting for a transfer.
    /// Registration precedes binding, so keep the intent even before subscription.
    pub fn observe_stop_intent(&self, mode: RunCancellationMode) -> bool {
        self.inner.stop_intent.send_if_modified(|pending| {
            if pending.is_some_and(|previous| previous >= mode) {
                return false;
            }
            *pending = Some(mode);
            true
        })
    }

    pub(crate) fn stop_intent(&self) -> watch::Receiver<Option<RunCancellationMode>> {
        let mut pending = self.inner.stop_intent.subscribe();
        pending.mark_changed();
        pending
    }

    /// Deliver an asynchronous API observation only while its captured
    /// registration remains live.
    pub async fn request_reconciled_cancellation(&self, mode: RunCancellationMode) -> bool {
        let Some(_transfer_guard) = self.live_transfer_guard().await else {
            return false;
        };
        self.apply_cancellation(mode)
    }

    fn apply_cancellation(&self, mode: RunCancellationMode) -> bool {
        let signal = match mode {
            RunCancellationMode::Cooperative => &self.inner.cooperative_user_token,
            RunCancellationMode::Hard => &self.inner.hard_token,
        };
        let was_requested = signal.is_cancelled();
        signal.cancel();
        self.inner.token.cancel();
        !was_requested
    }

    /// Lifetime is independent of stop intent: cooperative recovery can still
    /// receive a later hard escalation until explicit registration teardown.
    pub fn retirement(&self) -> CancellationToken {
        self.inner.retired.clone()
    }

    /// Attach at most one observer to this exact, still-live registration.
    /// The provider tracker and registration tracker both own its completion.
    pub fn start_reconciliation(
        &self,
        provider_tasks: &TaskTracker,
        observer: impl Future<Output = ()> + Send + 'static,
    ) -> bool {
        let mut slot = self
            .inner
            .reconciliation
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        if self.inner.retired.is_cancelled() || slot.is_some() {
            return false;
        }
        let tasks = TaskTracker::new();
        tasks.spawn(provider_tasks.track_future(observer));
        tasks.close();
        *slot = Some(tasks);
        true
    }

    fn retire(&self) {
        let _slot = self
            .inner
            .reconciliation
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        self.inner.retired.cancel();
    }

    async fn wait_for_reconciliation(&self) {
        let tasks = self
            .inner
            .reconciliation
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        if let Some(tasks) = tasks {
            tasks.wait().await;
        }
    }

    async fn live_transfer_guard(&self) -> Option<OwnedMutexGuard<()>> {
        let guard = tokio::select! {
            biased;
            () = self.inner.retired.cancelled() => return None,
            guard = self.transfer_guard() => guard,
        };
        // Retirement can win while the gate becomes ready. No asynchronous
        // work or recursive gate acquisition occurs between this check and
        // the monotonic signal update in reconciled delivery.
        (!self.inner.retired.is_cancelled()).then_some(guard)
    }

    /// Wait for and hold the transfer gate across an ownership transition.
    ///
    /// The caller must inspect the relevant cancellation signal while holding
    /// the returned guard, perform the transfer or cleanup decision, and drop
    /// the guard after that decision. Do not await this method while holding a
    /// different shared lock that cancellation or finalization needs.
    pub async fn transfer_guard(&self) -> OwnedMutexGuard<()> {
        self.inner.transfer_gate.clone().lock_owned().await
    }

    /// Try to hold the transfer gate without waiting.
    ///
    /// Use this when another shared lock is currently held. If this returns
    /// `None`, release that lock before awaiting [`Self::transfer_guard`] so a
    /// cancellation or finalization path cannot be blocked by lock ordering.
    pub fn try_transfer_guard(&self) -> Option<OwnedMutexGuard<()>> {
        self.inner.transfer_gate.clone().try_lock_owned().ok()
    }

    /// Compare registration identity, even when a run ID has been reused.
    pub fn same_registration(&self, other: &Self) -> bool {
        Arc::ptr_eq(&self.inner, &other.inner)
    }
}

impl Default for RunCancellationHandle {
    fn default() -> Self {
        Self::new()
    }
}

impl RunCancellationSignals {
    /// Clone the aggregate token, cancelled by either cancellation class.
    pub fn any(&self) -> CancellationToken {
        self.any.clone()
    }

    /// Clone the token cancelled by a cooperative-user request.
    pub fn cooperative_user(&self) -> CancellationToken {
        self.cooperative_user.clone()
    }

    /// Clone the token cancelled by a hard request.
    pub fn hard(&self) -> CancellationToken {
        self.hard.clone()
    }

    /// Use the same token for hard and aggregate cancellation on hard-stop-only jobs.
    pub fn from_hard_token(cancel: CancellationToken) -> Self {
        Self {
            any: cancel.clone(),
            cooperative_user: CancellationToken::new(),
            hard: cancel,
        }
    }
}

#[cfg(test)]
mod tests;
