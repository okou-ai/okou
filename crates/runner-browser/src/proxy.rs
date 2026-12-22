use std::future::Future;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use async_trait::async_trait;
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::{Notify, Semaphore};
use tokio::time::Instant;
use tokio_tungstenite::WebSocketStream;
use tokio_util::sync::CancellationToken;
use tokio_util::task::TaskTracker;

use crate::extension::ExtensionClient;
use crate::scope::WindowScope;
use crate::wire::ControlWire;
use crate::{
    BrowserPolicy, ExtensionFailureReason, ExtensionStartupDiagnostic, ExtensionStartupStage,
    ProxyExit, ProxyExitReason, ProxyLimits, ProxyStartupError, TimedProxyExit, peer, upgrade,
};

/// The provider connection supplied by the Runner.
pub trait UpstreamIo: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> UpstreamIo for T {}

/// The Runner resolves and authorizes the provider URL before creating the socket.
#[async_trait]
pub trait UpstreamConnector: Send + Sync {
    async fn connect(
        &self,
        cdp_url: &str,
        cancel: CancellationToken,
    ) -> Result<WebSocketStream<Box<dyn UpstreamIo>>, ProxyStartupError>;
}

/// Settings associated with a single provider window.
pub struct ProxyConfig {
    pub primary_window_id: i64,
    pub extension_runtime_id: String,
    pub limits: ProxyLimits,
    pub policy: Arc<dyn BrowserPolicy>,
}

/// Owns the upstream socket and all admitted downstream connections.
pub struct WindowProxy {
    lifecycle: Arc<Lifecycle>,
    control: ControlWire,
    scope: Arc<WindowScope>,
    limits: ProxyLimits,
    slots: Arc<Semaphore>,
    reject_slot: Arc<Semaphore>,
}

impl WindowProxy {
    pub async fn start(
        cdp_url: &str,
        config: ProxyConfig,
        connector: &dyn UpstreamConnector,
        cancel: CancellationToken,
    ) -> Result<Self, ProxyStartupError> {
        if cancel.is_cancelled() {
            return Err(ProxyStartupError::Cancelled);
        }
        if !config.limits.valid() {
            return Err(ProxyStartupError::InvalidLimits);
        }
        let lifecycle = Arc::new(Lifecycle::default());
        let mut startup = StartupGuard(Some(Arc::clone(&lifecycle)));
        let owner = Arc::clone(&lifecycle);
        let cancelled = cancel.clone();
        lifecycle.spawn(async move {
            cancelled.cancelled().await;
            owner.stop(ProxyExitReason::OwnerCancelled.into());
        });
        let startup_cancel = lifecycle.cancel.clone();
        let prepare = Self::initialize(cdp_url, config, connector, &lifecycle);
        let result = tokio::select! {
            biased;
            // Retain the startup classification if initialization has already failed.
            result = prepare => result,
            () = startup_cancel.cancelled() => Err(startup_error_for_lifecycle(&lifecycle, &cancel)),
        };
        match result {
            Ok(proxy) if !cancel.is_cancelled() && !proxy.is_closed() => {
                startup.0 = None;
                Ok(proxy)
            }
            Ok(proxy) => {
                let error = startup_error_for_lifecycle(&lifecycle, &cancel);
                let reason = if cancel.is_cancelled() {
                    ProxyExitReason::OwnerCancelled
                } else {
                    ProxyExitReason::StartupFailed
                };
                proxy.close(reason.into()).await;
                Err(error)
            }
            Err(error) => {
                let error = if cancel.is_cancelled() || lifecycle.lock().exit.is_some() {
                    startup_error_for_lifecycle(&lifecycle, &cancel)
                } else {
                    error
                };
                let reason = if cancel.is_cancelled() {
                    ProxyExitReason::OwnerCancelled
                } else {
                    ProxyExitReason::StartupFailed
                };
                lifecycle.stop(reason.into());
                lifecycle.tasks.wait().await;
                Err(error)
            }
        }
    }

    async fn initialize(
        cdp_url: &str,
        config: ProxyConfig,
        connector: &dyn UpstreamConnector,
        lifecycle: &Arc<Lifecycle>,
    ) -> Result<Self, ProxyStartupError> {
        let limits = config.limits;
        let socket = tokio::time::timeout(
            limits.control_request_timeout,
            connector.connect(cdp_url, lifecycle.cancel.clone()),
        )
        .await
        .map_err(|_| ProxyStartupError::UpstreamUnavailable)??;
        let control = ControlWire::spawn(socket, lifecycle, limits);
        let scope = WindowScope::new(
            control.clone(),
            Arc::clone(lifecycle),
            config.primary_window_id,
            config.policy,
        );
        let scope_observer = Arc::downgrade(&scope);
        let native = ExtensionClient::connect(
            control.clone(),
            Arc::clone(lifecycle),
            config.extension_runtime_id,
            Arc::new(move |event| {
                if let Some(scope) = scope_observer.upgrade() {
                    scope.native_event(event);
                }
            }),
        )
        .await?;
        native.set_stage(ExtensionStartupStage::WindowScope);
        scope
            .start(native)
            .await
            .map_err(|_| ProxyStartupError::WindowUnavailable)?;
        lifecycle.expect_reconnect(limits.unclaimed_timeout);
        let timer = Arc::clone(lifecycle);
        lifecycle.spawn(async move { timer.expire().await });
        Ok(Self {
            lifecycle: Arc::clone(lifecycle),
            control,
            scope,
            limits,
            slots: Arc::new(Semaphore::new(limits.max_concurrent_peers)),
            reject_slot: Arc::new(Semaphore::new(1)),
        })
    }

    /// Accept a transport authorized by the Runner. The stream, including its
    /// park reservation, is owned until the tracked connection task returns.
    pub fn serve_stream<S>(&self, stream: S, stream_cancel: CancellationToken)
    where
        S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
    {
        let Ok(slot) = Arc::clone(&self.slots).try_acquire_owned() else {
            if let Ok(reject) = Arc::clone(&self.reject_slot).try_acquire_owned() {
                let limit = self.limits.upgrade_timeout;
                self.lifecycle.spawn(async move {
                    let _reject = reject;
                    tokio::select! {
                        () = stream_cancel.cancelled() => {}
                        () = upgrade::unavailable(stream, limit) => {}
                    }
                });
            }
            return;
        };
        let scope = Arc::clone(&self.scope);
        let control = self.control.clone();
        let lifecycle = Arc::clone(&self.lifecycle);
        let limits = self.limits;
        self.lifecycle.spawn(async move {
            let slot = Arc::new(slot);
            let serve = async {
                if let Some((socket, connection)) =
                    upgrade::accept(stream, &control, Arc::clone(&slot), limits).await
                    && let Some(_claimed) = lifecycle.activate()
                {
                    peer::serve(socket, connection, scope, &lifecycle, limits, slot).await;
                }
            };
            tokio::select! {
                biased;
                () = stream_cancel.cancelled() => {}
                () = serve => {}
            }
        });
    }

    /// Give the next client time to reconnect before the proxy shuts down.
    pub fn expect_reconnect(&self, window: Duration) -> bool {
        self.lifecycle.expect_reconnect(window)
    }

    /// Reconcile discovered targets and live sessions with the current policy.
    pub fn notify_policy_changed(&self) {
        self.scope.updated();
    }

    pub fn is_closed(&self) -> bool {
        self.lifecycle.cancel.is_cancelled()
    }

    /// Wait for the first terminal cause and complete transport teardown.
    pub async fn wait_closed(&self) -> TimedProxyExit {
        self.lifecycle.tasks.wait().await;
        self.lifecycle
            .lock()
            .exit
            .clone()
            .unwrap_or_else(|| ProxyExit::from(ProxyExitReason::Closed).into())
    }

    /// Stop admission and join every task before returning the latched exit.
    pub async fn close(&self, exit: ProxyExit) -> TimedProxyExit {
        self.lifecycle.stop(exit);
        self.wait_closed().await
    }
}

impl Drop for WindowProxy {
    fn drop(&mut self) {
        self.lifecycle.stop(ProxyExitReason::Closed.into());
    }
}

struct StartupGuard(Option<Arc<Lifecycle>>);

fn startup_error_for_lifecycle(
    lifecycle: &Lifecycle,
    owner_cancel: &CancellationToken,
) -> ProxyStartupError {
    if owner_cancel.is_cancelled() {
        return ProxyStartupError::Cancelled;
    }
    let state = lifecycle.lock();
    if let Some(diagnostic) = state.extension_abort {
        return ProxyStartupError::ExtensionUnavailable(diagnostic);
    }
    let reason = match state.exit.as_ref().map(|exit| exit.reason) {
        Some(ProxyExitReason::OwnerCancelled) => return ProxyStartupError::Cancelled,
        Some(ProxyExitReason::UpstreamSocketClosed) => ExtensionFailureReason::CdpConnectionClosed,
        Some(ProxyExitReason::UpstreamSocketError | ProxyExitReason::ControlTransportRetired) => {
            ExtensionFailureReason::CdpTransportError
        }
        _ => return ProxyStartupError::WindowUnavailable,
    };
    // A reply and a close frame may both arrive before the startup task runs.
    let reason = match state.browser_attach {
        None => reason,
        Some(Ok(())) => return ProxyStartupError::UpstreamUnavailable,
        Some(Err(failure)) => failure,
    };
    ProxyStartupError::ExtensionUnavailable(ExtensionStartupDiagnostic {
        stage: ExtensionStartupStage::AttachBrowser,
        reason,
    })
}

impl Drop for StartupGuard {
    fn drop(&mut self) {
        if let Some(lifecycle) = self.0.as_ref() {
            lifecycle.stop(ProxyExitReason::StartupFailed.into());
        }
    }
}

#[derive(Default)]
struct State {
    exit: Option<TimedProxyExit>,
    extension_abort: Option<ExtensionStartupDiagnostic>,
    browser_attach: Option<Result<(), ExtensionFailureReason>>,
    active: usize,
    deadline: Option<Instant>,
}

#[derive(Default)]
pub(crate) struct Lifecycle {
    state: Mutex<State>,
    timer: Notify,
    tasks: TaskTracker,
    pub(crate) cancel: CancellationToken,
}

impl Lifecycle {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    pub(crate) fn spawn(&self, future: impl Future<Output = ()> + Send + 'static) {
        // Joining a closed tracker only means something when all spawns share
        // this fence. Never hold the mutex while polling a task or doing I/O.
        let state = self.lock();
        if state.exit.is_none() {
            let cancel = self.cancel.clone();
            self.tasks.spawn(async move {
                tokio::select! {
                    biased;
                    () = cancel.cancelled() => {}
                    () = future => {}
                }
            });
        }
    }

    pub(crate) fn stop(&self, exit: ProxyExit) {
        self.stop_locked(&mut self.lock(), exit);
    }

    pub(crate) fn record_browser_attach(&self, result: Result<(), ExtensionFailureReason>) {
        self.lock().browser_attach = Some(result);
    }

    pub(crate) fn abort_extension(&self, diagnostic: ExtensionStartupDiagnostic) {
        let mut state = self.lock();
        if state.exit.is_none() {
            state.extension_abort = Some(diagnostic);
            self.stop_locked(&mut state, ProxyExitReason::NativeClientAborted.into());
        }
    }

    fn stop_locked(&self, state: &mut State, exit: ProxyExit) {
        if state.exit.is_none() {
            state.exit = Some(exit.into());
            self.cancel.cancel();
            self.tasks.close();
        }
    }

    fn expect_reconnect(&self, window: Duration) -> bool {
        let mut state = self.lock();
        if state.exit.is_some() {
            return false;
        }
        let Some(deadline) = Instant::now().checked_add(window) else {
            return false;
        };
        state.deadline = Some(deadline);
        self.timer.notify_one();
        true
    }

    async fn expire(&self) {
        loop {
            let deadline = self.lock().deadline;
            if let Some(deadline) = deadline {
                tokio::select! {
                    () = self.timer.notified() => {}
                    () = tokio::time::sleep_until(deadline) => {
                        let mut state = self.lock();
                        if state.deadline == Some(deadline) {
                            state.deadline = None;
                            if state.active == 0 {
                                self.stop_locked(&mut state, ProxyExitReason::UnclaimedListenerTimeout.into());
                                return;
                            }
                        }
                    }
                }
            } else {
                self.timer.notified().await;
            }
        }
    }

    fn activate(self: &Arc<Self>) -> Option<ActivePeer> {
        let mut state = self.lock();
        if state.exit.is_some() {
            return None;
        }
        state.active += 1;
        state.deadline = None;
        self.timer.notify_one();
        Some(ActivePeer(Arc::clone(self)))
    }
}

struct ActivePeer(Arc<Lifecycle>);

impl Drop for ActivePeer {
    fn drop(&mut self) {
        let mut state = self.0.lock();
        state.active -= 1;
        if state.active == 0 && state.deadline.is_none() {
            self.0
                .stop_locked(&mut state, ProxyExitReason::LastClientDisconnected.into());
        }
    }
}
