//! Assignment-bound custody for the Runner-owned Browser CDP proxy.

mod authority;
mod rpc;
mod upstream;

#[cfg(test)]
mod tests;

use std::{
    collections::{HashMap, HashSet},
    sync::{Arc, Mutex, MutexGuard, Weak},
    time::{Duration, Instant},
};

use runner_browser::{
    AllowAllPolicy, ProxyConfig, ProxyExitReason, ProxyLimits, ProxyStartupError, TimedProxyExit,
    UpstreamConnector, WindowProxy,
};
use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_provider::{BrowserControl, BrowserInvalidation, HttpClient};
use runner_types::ids::RunId;
use sandbox::{GuestRpcAcceptor, LazyGuestRpcEndpoint};
use serde::Serialize;
use subtle::ConstantTimeEq;
use tokio::task::JoinHandle;
use tokio_util::{sync::CancellationToken, task::TaskTracker};
use uuid::Uuid;

use self::{
    authority::{Authority, Binding, BusinessError, Connection, Open, SanitizedBrowser},
    rpc::Budget,
};
use crate::{RemoteInitError, authority_invalidation};

const RECONNECT_WINDOW: Duration = Duration::from_secs(30);
const MAX_UNBOUND_INVALIDATIONS: usize = 32;

pub struct BrowserRuntime {
    authority: Authority,
    upstream: Arc<dyn UpstreamConnector>,
    runs: Mutex<HashMap<RunId, Weak<Run>>>,
}

impl BrowserRuntime {
    pub fn official(
        http: HttpClient,
        token: &str,
        identity: RunnerProcessIdentity,
    ) -> Result<Option<Arc<Self>>, RemoteInitError> {
        use api_contracts::generated::constants::runners::OFFICIAL_RUNNER_TOKEN_PREFIX;
        if !token.starts_with(OFFICIAL_RUNNER_TOKEN_PREFIX) {
            return Ok(None);
        }
        Ok(Some(Arc::new(Self {
            authority: Authority::new(http, token, identity)?,
            upstream: Arc::new(upstream::ProductionUpstream {
                network: Arc::new(crate::destination::PublicNetwork),
                tls: crate::tls::client_config().map_err(|_| RemoteInitError::BrowserTls)?,
            }),
            runs: Mutex::default(),
        })))
    }

    pub(crate) fn for_run(
        self: &Arc<Self>,
        id: RunId,
        sandbox_id: String,
        cancel: &CancellationToken,
        endpoint: Arc<dyn LazyGuestRpcEndpoint>,
    ) -> Arc<Run> {
        let owner = Arc::new(Run {
            runtime: Arc::clone(self),
            id,
            sandbox_id,
            cancel: cancel.child_token(),
            endpoint,
            ops: tokio::sync::Mutex::default(),
            state: Mutex::default(),
            watchers: TaskTracker::new(),
        });
        let previous = self
            .runs
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .insert(id, Arc::downgrade(&owner))
            .and_then(|entry| entry.upgrade());
        if let Some(previous) = previous {
            previous.close();
        }
        owner
    }
}

// The legacy publisher has no retry response. Keep its fail-closed policy.
enum FenceOverflow {
    CancelAdmission,
    Retry,
}

impl BrowserRuntime {
    fn invalidate_run(
        &self,
        id: RunId,
        scope: BrowserInvalidation,
        overflow: FenceOverflow,
    ) -> bool {
        let owner = self
            .runs
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .get(&id)
            .and_then(Weak::upgrade);
        owner.is_none_or(|owner| owner.invalidate(scope, overflow))
    }
}

impl BrowserControl for BrowserRuntime {
    fn invalidate(&self, id: RunId, scope: BrowserInvalidation) -> bool {
        self.invalidate_run(id, scope, FenceOverflow::Retry)
    }
}

impl runner_provider::AblySideMessageHandler for BrowserRuntime {
    fn handle(&self, message: &ably_subscriber::Message) -> bool {
        if message.name.as_deref() != Some("browser-authority-invalidated") {
            return false;
        }
        if let Some((id, instance)) =
            authority_invalidation::parse_scope(&message.data, "instanceId")
        {
            let scope = instance.map_or(BrowserInvalidation::Run, BrowserInvalidation::Instance);
            self.invalidate_run(id, scope, FenceOverflow::CancelAdmission);
        }
        true
    }
}

pub(crate) struct Run {
    runtime: Arc<BrowserRuntime>,
    id: RunId,
    sandbox_id: String,
    cancel: CancellationToken,
    endpoint: Arc<dyn LazyGuestRpcEndpoint>,
    ops: tokio::sync::Mutex<()>,
    state: Mutex<State>,
    watchers: TaskTracker,
}

#[derive(Default)]
struct State {
    pending: Option<Pending>,
    active: Option<Active>,
    listener: Option<Listener>,
    generation: u64,
    last_exit: Option<(u64, LastExit)>,
}

struct Listener {
    cancel: CancellationToken,
    task: JoinHandle<()>,
}

struct Pending {
    cancel: CancellationToken,
    identity: Option<(Uuid, i64)>,
    invalidated: HashSet<BrowserInvalidation>,
}

struct Active {
    generation: u64,
    binding: Binding,
    proxy: Arc<WindowProxy>,
    cancel: CancellationToken,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct LastExit {
    instance_id: Uuid,
    #[serde(flatten)]
    exit: TimedProxyExit,
}

enum Failure {
    TimedOut,
    Cancelled,
    Business(BusinessError),
}

fn invalidated() -> Failure {
    Failure::Business(BusinessError::new(
        409,
        "BROWSER_AUTHORITY_INVALIDATED",
        "Managed Browser authority changed",
    ))
}

fn unavailable() -> Failure {
    Failure::Business(BusinessError::new(
        502,
        "BROWSER_PROXY_UNAVAILABLE",
        "Managed Browser proxy could not start",
    ))
}

impl Run {
    fn state(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|p| p.into_inner())
    }

    fn invalidate(&self, scope: BrowserInvalidation, overflow: FenceOverflow) -> bool {
        let mut state = self.state();
        if let Some(active) = &state.active
            && scope.matches(active.binding.instance_id, active.binding.primary_window_id)
        {
            active.cancel.cancel();
        }
        let Some(pending) = &mut state.pending else {
            return true;
        };
        if scope == BrowserInvalidation::Run {
            pending.cancel.cancel();
        } else if let Some((instance, window)) = pending.identity {
            if scope.matches(instance, window) {
                pending.cancel.cancel();
            }
        } else if !pending.cancel.is_cancelled() && !pending.invalidated.contains(&scope) {
            // The authority lookup has not returned an identity yet.
            if pending.invalidated.len() < MAX_UNBOUND_INVALIDATIONS {
                pending.invalidated.insert(scope);
            } else {
                match overflow {
                    FenceOverflow::CancelAdmission => pending.cancel.cancel(),
                    FenceOverflow::Retry => return false,
                }
            }
        }
        true
    }

    async fn open(
        self: &Arc<Self>,
        open: Open,
        budget: &Budget<'_>,
    ) -> Result<SanitizedBrowser, Failure> {
        let _op = budget.wait(self.ops.lock()).await?;
        if self.cancel.is_cancelled() {
            return Err(Failure::Cancelled);
        }
        let admission = Admission::begin(self);
        let connection = admission
            .wait(
                budget,
                self.runtime.authority.open(self.id, open, budget.work),
            )
            .await?;
        let Connection { browser, binding } = match connection {
            Ok(connection) => connection,
            Err(error) => {
                // The API uses 404 for an assignment that no longer belongs to
                // this Runner. Retire any prior connection when admission denies it.
                if matches!(&error, Failure::Business(error) if error.denies_authority()) {
                    self.stop_accepting().await;
                    self.retire(ProxyExitReason::OwnerCancelled).await;
                }
                return Err(error);
            }
        };
        admission.bind(binding.instance_id, binding.primary_window_id)?;
        {
            let mut state = self.state();
            admission.check(budget)?;
            if let Some(active) = &state.active
                && active.matches(&binding)
                && active.proxy.expect_reconnect(RECONNECT_WINDOW)
            {
                self.ensure_accepting(&mut state)?;
                return Ok(browser);
            }
        }
        self.retire(ProxyExitReason::Closed).await;
        let started = self.start_proxy(binding, &admission, budget).await;
        if started.is_err() {
            self.stop_accepting().await;
        }
        started.map(|()| browser)
    }

    async fn start_proxy(
        self: &Arc<Self>,
        binding: Binding,
        admission: &Admission<'_>,
        budget: &Budget<'_>,
    ) -> Result<(), Failure> {
        admission.check(budget)?;
        let cancel = self.cancel.child_token();
        let config = ProxyConfig {
            primary_window_id: binding.primary_window_id,
            extension_runtime_id: binding.runtime_id.to_string(),
            limits: ProxyLimits::default(),
            policy: Arc::new(AllowAllPolicy),
        };
        let proxy = {
            let started_at = Instant::now();
            let start = WindowProxy::start(
                &binding.cdp_url,
                config,
                self.runtime.upstream.as_ref(),
                cancel.clone(),
            );
            tokio::pin!(start);
            match admission.wait(budget, &mut start).await {
                Ok(Ok(proxy)) => Arc::new(proxy),
                Ok(Err(error)) => {
                    admission.check(budget)?;
                    let elapsed_ms =
                        u64::try_from(started_at.elapsed().as_millis()).unwrap_or(u64::MAX);
                    match error {
                        ProxyStartupError::ExtensionUnavailable(diagnostic) => {
                            tracing::warn!(
                                run_id = %self.id,
                                instance_id = %binding.instance_id,
                                reason = "ExtensionUnavailable",
                                stage = diagnostic.stage.as_str(),
                                detail = diagnostic.reason.as_str(),
                                cdp_code = diagnostic.reason.cdp_code(),
                                elapsed_ms,
                                "Browser proxy startup failed",
                            );
                        }
                        other => {
                            tracing::warn!(
                                run_id = %self.id,
                                instance_id = %binding.instance_id,
                                reason = ?other,
                                elapsed_ms,
                                "Browser proxy startup failed",
                            );
                        }
                    }
                    return Err(unavailable());
                }
                Err(error) => {
                    // Give startup its own cancellation signal and retain its join.
                    // The request's drop guard must never own a published proxy.
                    cancel.cancel();
                    if let Ok(proxy) = start.await {
                        proxy.close(ProxyExitReason::OwnerCancelled.into()).await;
                    }
                    return Err(error);
                }
            }
        };
        let result = {
            let mut state = self.state();
            admission.check(budget).and_then(|()| {
                if proxy.is_closed() {
                    tracing::warn!(
                        run_id = %self.id,
                        instance_id = %binding.instance_id,
                        "Browser proxy closed before admission",
                    );
                    return Err(unavailable());
                }
                self.ensure_accepting(&mut state)?;
                state.generation += 1;
                let generation = state.generation;
                self.watch(&proxy, generation, binding.instance_id);
                state.active = Some(Active {
                    generation,
                    binding,
                    proxy: Arc::clone(&proxy),
                    cancel,
                });
                Ok(())
            })
        };
        if let Err(error) = result {
            proxy.close(ProxyExitReason::Closed.into()).await;
            return Err(error);
        }
        Ok(())
    }

    fn ensure_accepting(self: &Arc<Self>, state: &mut State) -> Result<(), Failure> {
        if state
            .listener
            .as_ref()
            .is_some_and(|listener| !listener.cancel.is_cancelled() && !listener.task.is_finished())
        {
            return Ok(());
        }
        self.disarm(state);
        state.listener = None;
        let acceptor = self.endpoint.arm().map_err(|_| {
            tracing::warn!(run_id = %self.id, "Browser CDP listener arm failed");
            unavailable()
        })?;
        let cancel = CancellationToken::new();
        let task = tokio::spawn(Self::accept(Arc::downgrade(self), acceptor, cancel.clone()));
        state.listener = Some(Listener { cancel, task });
        Ok(())
    }

    async fn accept(
        owner: Weak<Self>,
        acceptor: Arc<dyn GuestRpcAcceptor>,
        cancel: CancellationToken,
    ) {
        loop {
            let accepted = tokio::select! {
                biased;
                () = cancel.cancelled() => return,
                result = acceptor.accept() => match result {
                    Ok(stream) => stream,
                    Err(_) => return,
                },
            };
            let Some(owner) = owner.upgrade() else { return };
            if accepted.sandbox_id != owner.sandbox_id {
                continue;
            }
            let proxy = {
                let state = owner.state();
                // disarm() cancels this token under the same state lock, so a
                // retiring listener cannot dispatch a stale stream to a newer proxy.
                if cancel.is_cancelled() {
                    return;
                }
                state
                    .active
                    .as_ref()
                    .filter(|active| !active.cancel.is_cancelled())
                    .map(|active| Arc::clone(&active.proxy))
            };
            if let Some(proxy) = proxy {
                proxy.serve_stream(accepted.stream, accepted.cancelled);
            }
        }
    }

    fn watch(self: &Arc<Self>, proxy: &Arc<WindowProxy>, generation: u64, instance_id: Uuid) {
        let proxy = Arc::clone(proxy);
        let run = Arc::downgrade(self);
        self.watchers.spawn(async move {
            let exit = proxy.wait_closed().await;
            let listener = run.upgrade().and_then(|run| {
                let mut state = run.state();
                state.record(generation, instance_id, exit);
                if state
                    .active
                    .as_ref()
                    .is_some_and(|active| active.generation == generation)
                {
                    state.active = None;
                    run.disarm(&state);
                    state.listener.take()
                } else {
                    None
                }
            });
            if let Some(listener) = listener {
                let _ = listener.task.await;
            }
        });
    }

    async fn retire(&self, reason: ProxyExitReason) {
        let active = self.state().active.take();
        if let Some(active) = active {
            let exit = active.proxy.close(reason.into()).await;
            active.cancel.cancel();
            self.state()
                .record(active.generation, active.binding.instance_id, exit);
        }
    }

    async fn restart(&self, instance: Uuid, budget: &Budget<'_>) -> Result<(), Failure> {
        let _op = budget.wait(self.ops.lock()).await?;
        if self.cancel.is_cancelled() {
            return Err(Failure::Cancelled);
        }
        self.stop_accepting().await;
        self.retire(ProxyExitReason::Closed).await;
        budget
            .wait(
                self.runtime
                    .authority
                    .restart(self.id, instance, budget.work),
            )
            .await?
    }

    fn disarm(&self, state: &State) {
        if let Some(listener) = &state.listener
            && !listener.cancel.is_cancelled()
        {
            self.endpoint.disarm();
            listener.cancel.cancel();
        }
    }

    async fn stop_accepting(&self) {
        let task = {
            let mut state = self.state();
            self.disarm(&state);
            state.listener.take()
        };
        if let Some(listener) = task {
            let _ = listener.task.await;
        }
    }

    pub(crate) fn close(&self) {
        let state = self.state();
        self.cancel.cancel();
        self.disarm(&state);
    }

    pub(crate) async fn shutdown(&self) {
        self.close();
        self.stop_accepting().await;
        self.retire(ProxyExitReason::OwnerCancelled).await;
        self.watchers.close();
        self.watchers.wait().await;
    }
}

impl Drop for Run {
    fn drop(&mut self) {
        self.close();
        let mut runs = self.runtime.runs.lock().unwrap_or_else(|p| p.into_inner());
        if runs
            .get(&self.id)
            .is_some_and(|run| std::ptr::eq(run.as_ptr(), self))
        {
            runs.remove(&self.id);
        }
    }
}

impl State {
    fn record(&mut self, generation: u64, instance_id: Uuid, exit: TimedProxyExit) {
        if self
            .last_exit
            .as_ref()
            .is_none_or(|(recorded, _)| generation > *recorded)
        {
            self.last_exit = Some((generation, LastExit { instance_id, exit }));
        }
    }
}

impl Active {
    fn matches(&self, candidate: &Binding) -> bool {
        !self.cancel.is_cancelled()
            && self.binding.instance_id == candidate.instance_id
            && self.binding.primary_window_id == candidate.primary_window_id
            && bool::from(
                self.binding
                    .cdp_url
                    .as_bytes()
                    .ct_eq(candidate.cdp_url.as_bytes())
                    & self
                        .binding
                        .runtime_id
                        .as_bytes()
                        .ct_eq(candidate.runtime_id.as_bytes()),
            )
    }
}

/// Holds the single in-flight admission while the operation lock is held.
struct Admission<'a> {
    owner: &'a Run,
    cancel: CancellationToken,
}

impl<'a> Admission<'a> {
    fn begin(owner: &'a Run) -> Self {
        let cancel = CancellationToken::new();
        owner.state().pending = Some(Pending {
            cancel: cancel.clone(),
            identity: None,
            invalidated: HashSet::new(),
        });
        Self { owner, cancel }
    }

    fn bind(&self, instance: Uuid, window: i64) -> Result<(), Failure> {
        let mut state = self.owner.state();
        let pending = state.pending.as_mut().ok_or(Failure::Cancelled)?;
        if self.cancel.is_cancelled()
            || pending
                .invalidated
                .iter()
                .any(|scope| scope.matches(instance, window))
        {
            return Err(invalidated());
        }
        pending.identity = Some((instance, window));
        Ok(())
    }

    fn check(&self, budget: &Budget<'_>) -> Result<(), Failure> {
        if self.owner.cancel.is_cancelled() {
            return Err(Failure::Cancelled);
        }
        if self.cancel.is_cancelled() {
            return Err(invalidated());
        }
        budget.check()
    }

    async fn wait<T>(
        &self,
        budget: &Budget<'_>,
        future: impl Future<Output = T>,
    ) -> Result<T, Failure> {
        tokio::select! {
            biased;
            () = self.owner.cancel.cancelled() => Err(Failure::Cancelled),
            () = self.cancel.cancelled() => Err(invalidated()),
            result = budget.wait(future) => result,
        }
    }
}

impl Drop for Admission<'_> {
    fn drop(&mut self) {
        self.owner.state().pending = None;
    }
}
