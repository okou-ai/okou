//! Sandbox-owned dedicated guest listener. There is no production method handler.

use std::future::Future;
use std::io;
use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex, MutexGuard, OnceLock};

use async_trait::async_trait;
use sandbox::{AcceptedGuestRpc, GuestRpcAcceptor, LazyGuestRpcEndpoint};
use tokio::net::UnixListener;
use tokio_util::sync::CancellationToken;

use crate::guest_endpoint_operations::{EndpointOperations, GuestEndpointContext, ReservedStream};
use crate::runtime_dirs::set_private_runtime_socket_mode;
use crate::sandbox::SandboxState;

struct Shared {
    listener: Mutex<Option<Arc<UnixListener>>>,
    active: EndpointOperations,
    path: PathBuf,
    closed: CancellationToken,
    context: GuestEndpointContext,
}

impl Shared {
    fn close(&self) {
        let mut listener = self
            .listener
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if listener.take().is_none() {
            return;
        }
        self.closed.cancel();
        self.active.cancel();
        if let Err(error) = std::fs::remove_file(&self.path)
            && error.kind() != io::ErrorKind::NotFound
        {
            tracing::warn!(sandbox_id = %self.context.sandbox_id, error = %error, "remove guest RPC listener failed");
        }
    }

    fn ensure_running(&self) -> io::Result<()> {
        if self.closed.is_cancelled()
            || self.context.state.load(Ordering::Acquire) != SandboxState::Running as u8
        {
            return Err(unavailable());
        }
        Ok(())
    }
}

/// Sole close/unlink owner; capabilities cannot extend a listener epoch.
pub(crate) struct GuestRpcEndpoint {
    shared: Arc<Shared>,
    cleanup: tokio::task::JoinHandle<()>,
}

impl GuestRpcEndpoint {
    pub(crate) fn bind(
        path: PathBuf,
        context: GuestEndpointContext,
        runtime_cancel: CancellationToken,
    ) -> io::Result<Self> {
        Self::bind_inner(path, context, runtime_cancel.cancelled_owned())
    }

    fn bind_for_assignment(
        path: PathBuf,
        context: GuestEndpointContext,
        runtime_cancel: CancellationToken,
        assignment_cancel: CancellationToken,
    ) -> io::Result<Self> {
        Self::bind_inner(path, context, async move {
            tokio::select! {
                () = runtime_cancel.cancelled() => {},
                () = assignment_cancel.cancelled() => {},
            }
        })
    }

    fn bind_inner(
        path: PathBuf,
        context: GuestEndpointContext,
        cancelled: impl Future<Output = ()> + Send + 'static,
    ) -> io::Result<Self> {
        // The parent is the already-validated 0700 sandbox vsock directory.
        // Do not remove an existing entry: it belongs to another bind owner.
        let listener = UnixListener::bind(&path)?;
        let shared = Arc::new(Shared {
            listener: Mutex::new(Some(Arc::new(listener))),
            active: EndpointOperations::default(),
            path,
            closed: CancellationToken::new(),
            context,
        });
        if let Err(error) = set_private_runtime_socket_mode(&shared.path) {
            shared.close();
            return Err(error);
        }
        let cleanup_shared = Arc::clone(&shared);
        let cleanup = tokio::spawn(async move {
            cancelled.await;
            cleanup_shared.close();
        });
        Ok(Self { shared, cleanup })
    }

    fn is_closed(&self) -> bool {
        self.shared.closed.is_cancelled()
    }

    pub(crate) fn acceptor(&self, run_id: &str) -> Arc<dyn GuestRpcAcceptor> {
        Arc::new(Acceptor {
            shared: Arc::clone(&self.shared),
            run_id: run_id.to_owned(),
        })
    }
}

impl Drop for GuestRpcEndpoint {
    fn drop(&mut self) {
        self.shared.close();
        self.cleanup.abort();
    }
}

/// Owns the active browser listener across handle clones. Sandboxes that never
/// expose a browser capability do not allocate or lock the shared slot.
#[derive(Default)]
pub(crate) struct LazyBrowserCdpSlot {
    inner: OnceLock<Arc<Mutex<BrowserCdpSlotState>>>,
}

#[derive(Default)]
struct BrowserCdpSlotState {
    epoch: u64,
    bound: Option<BoundBrowserCdp>,
}

struct BoundBrowserCdp {
    run_id: String,
    endpoint: GuestRpcEndpoint,
}

impl LazyBrowserCdpSlot {
    pub(crate) fn handle(
        &self,
        run_id: &str,
        path: PathBuf,
        context: GuestEndpointContext,
        runtime_cancel: CancellationToken,
    ) -> Arc<dyn LazyGuestRpcEndpoint> {
        let inner = self.inner.get_or_init(Arc::default);
        let epoch = lock_browser_cdp_slot(inner).epoch;
        Arc::new(FirecrackerBrowserCdpEndpoint {
            inner: Arc::clone(inner),
            epoch,
            run_id: run_id.to_owned(),
            path,
            context,
            runtime_cancel,
        })
    }

    pub(crate) fn clear(&mut self) {
        if let Some(inner) = self.inner.get() {
            let mut slot = lock_browser_cdp_slot(inner);
            slot.epoch += 1;
            // Finish the unlink while holding the slot lock so a new bind
            // cannot race the previous listener's close.
            drop(slot.bound.take());
        }
    }
}

fn lock_browser_cdp_slot(slot: &Mutex<BrowserCdpSlotState>) -> MutexGuard<'_, BrowserCdpSlotState> {
    slot.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

struct FirecrackerBrowserCdpEndpoint {
    inner: Arc<Mutex<BrowserCdpSlotState>>,
    epoch: u64,
    run_id: String,
    path: PathBuf,
    context: GuestEndpointContext,
    runtime_cancel: CancellationToken,
}

impl LazyGuestRpcEndpoint for FirecrackerBrowserCdpEndpoint {
    fn arm(&self) -> io::Result<Arc<dyn GuestRpcAcceptor>> {
        let mut slot = lock_browser_cdp_slot(&self.inner);
        if slot.epoch != self.epoch
            || self.runtime_cancel.is_cancelled()
            || self.context.state.load(Ordering::Acquire) != SandboxState::Running as u8
        {
            return Err(unavailable());
        }
        let assignment_cancel = self
            .context
            .coordinator
            .guest_assignment_cancellation(&self.run_id)?;
        if let Some(bound) = &slot.bound
            && bound.run_id == self.run_id
            && !bound.endpoint.is_closed()
        {
            return Ok(bound.endpoint.acceptor(&self.run_id));
        }

        drop(slot.bound.take());
        let endpoint = GuestRpcEndpoint::bind_for_assignment(
            self.path.clone(),
            self.context.clone(),
            self.runtime_cancel.clone(),
            assignment_cancel,
        )?;
        let acceptor = endpoint.acceptor(&self.run_id);
        slot.bound = Some(BoundBrowserCdp {
            run_id: self.run_id.clone(),
            endpoint,
        });
        Ok(acceptor)
    }

    fn disarm(&self) {
        let mut slot = lock_browser_cdp_slot(&self.inner);
        if slot.epoch == self.epoch
            && slot
                .bound
                .as_ref()
                .is_some_and(|bound| bound.run_id == self.run_id)
        {
            drop(slot.bound.take());
        }
    }
}

struct Acceptor {
    shared: Arc<Shared>,
    run_id: String,
}

#[async_trait]
impl GuestRpcAcceptor for Acceptor {
    async fn accept(&self) -> io::Result<AcceptedGuestRpc> {
        self.shared.ensure_running()?;
        let assignment_cancel = self
            .shared
            .context
            .coordinator
            .guest_assignment_cancellation(&self.run_id)?;
        let listener = self
            .shared
            .listener
            .lock()
            .map_err(|_| unavailable())?
            .as_ref()
            .cloned()
            .ok_or_else(unavailable)?;
        let (stream, _) = tokio::select! {
            biased;
            () = self.shared.closed.cancelled() => return Err(unavailable()),
            () = assignment_cancel.cancelled() => return Err(unavailable()),
            result = listener.accept() => result?,
        };
        let guest = tokio::select! {
            biased;
            () = self.shared.closed.cancelled() => return Err(unavailable()),
            () = assignment_cancel.cancelled() => return Err(unavailable()),
            guest = self.shared.context.guest.lock() => guest.as_ref().cloned().ok_or_else(unavailable)?,
        };
        self.shared.ensure_running()?;
        let (reservation, cancelled) = self
            .shared
            .context
            .coordinator
            .reserve_guest_operation(&self.run_id, &guest)?;
        let operation = Arc::new(cancelled);
        self.shared.active.track(&operation, &self.shared.closed);
        if operation.is_cancelled() || self.shared.ensure_running().is_err() {
            return Err(unavailable());
        }
        Ok(AcceptedGuestRpc {
            sandbox_id: self.shared.context.sandbox_id.clone(),
            stream: Box::new(ReservedStream::new(
                stream,
                reservation,
                Arc::clone(&operation),
            )),
            cancelled: operation.as_ref().clone(),
        })
    }
}

fn unavailable() -> io::Error {
    io::Error::new(
        io::ErrorKind::NotConnected,
        "guest RPC sandbox transport unavailable",
    )
}

#[cfg(test)]
mod tests;
