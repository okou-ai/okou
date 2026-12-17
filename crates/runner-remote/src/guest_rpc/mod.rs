//! One assignment-bound guest RPC owner; each consumer retains its business authority.

#[cfg(test)]
mod tests;

use std::{
    sync::{Arc, OnceLock},
    time::Duration,
};

use base64::Engine;
use runner_rpc_proto::{Delivery, ErrorCode, Response, ResponseWriter};
use sandbox::{AcceptedGuestRpc, GuestRpcAcceptor, GuestRpcStream, LazyGuestRpcEndpoint, Sandbox};
use tokio::{
    sync::{OwnedSemaphorePermit, Semaphore},
    task::{JoinHandle, JoinSet},
    time::Instant,
};
use tokio_util::sync::CancellationToken;

use runner_types::{
    ids::RunId,
    types::{DeferredCompletion, ExecutionContext},
};
use subtle::ConstantTimeEq;

use crate::{browser, run_usage};

const RUN_REQUEST_CAPACITY: usize = 8;
const REQUEST_TIMEOUT: Duration = Duration::from_secs(60);

/// Calculate the total deadline for ordinary RPCs with an explicit client budget.
/// Each caller applies its own work and terminal response timing.
pub(crate) fn standard_request_deadline(
    remaining_ms: Option<u64>,
    started: Instant,
    transport_deadline: Instant,
) -> Option<Instant> {
    let remaining_ms = remaining_ms.filter(|&ms| ms > 1_000)?;
    Some(transport_deadline.min(started + Duration::from_millis(remaining_ms.min(60_000))))
}

/// Read claims from a token already supplied by the authenticated API publication.
/// This decodes metadata and does not verify a token presented by a guest.
pub(crate) fn decode_published_token_claims<T: serde::de::DeserializeOwned>(
    token: &str,
) -> Option<T> {
    let mut parts = token.strip_prefix("vm0_sandbox_")?.split('.');
    parts.next()?;
    let payload = parts.next().filter(|part| part.len() <= 65536)?;
    parts.next()?;
    if parts.next().is_some() {
        return None;
    }
    let bytes = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(payload)
        .ok()?;
    serde_json::from_slice(&bytes).ok()
}

/// Required host cleanup failed. No SDK/provider error or panic payload crosses this boundary.
#[derive(Clone, Copy, Debug, Eq, PartialEq, thiserror::Error)]
pub enum CleanupError {
    #[error("guest RPC owner failed during required cleanup")]
    Owner,
}

#[derive(Clone)]
pub struct Runtime {
    browser: Option<Arc<browser::BrowserRuntime>>,
    pub usage: Option<run_usage::Runtime>,
    pub debug_events: Option<crate::debug_events::Sink>,
    connectors: Option<runner_provider::ConnectorRuntimeSyncHandle>,
}

impl runner_provider::AblySideMessageHandler for Runtime {
    fn handle(&self, message: &ably_subscriber::Message) -> bool {
        self.browser
            .as_ref()
            .is_some_and(|runtime| runtime.handle(message))
    }
}

/// The stream and permit move together into a consumer. Host work may retain
/// the permit independently after releasing guest I/O and its park reservation.
pub(crate) struct Request {
    pub(crate) input: Box<dyn GuestRpcStream>,
    pub(crate) lease: Arc<OwnedSemaphorePermit>,
    pub(crate) run: RunId,
    pub(crate) started: Instant,
    pub(crate) deadline: Instant,
    pub(crate) cancelled: CancellationToken,
    pub(crate) sandbox_cancelled: CancellationToken,
    pub(crate) request: runner_rpc_proto::Request,
}

#[derive(Clone, Default)]
struct Consumers {
    completion: Option<Arc<CompletionSlot>>,
    browser: Option<Arc<browser::Run>>,
    usage: Option<Arc<run_usage::Run>>,
    debug_events: Option<crate::debug_events::RunSink>,
    connectors: Option<runner_provider::ConnectorRuntimeSyncHandle>,
}

#[derive(Default)]
struct RunServices {
    completion: Option<Arc<CompletionSlot>>,
    usage: Option<Arc<run_usage::Run>>,
    debug_events: Option<crate::debug_events::RunSink>,
    browser_endpoint: Option<Arc<dyn LazyGuestRpcEndpoint>>,
}

/// One assignment, one completion handoff. A workload with access to the RPC
/// socket alone must not be able to replace the agent's completion.
struct CompletionSlot {
    token: zeroize::Zeroizing<String>,
    result: OnceLock<DeferredCompletion>,
    shutdown: CancellationToken,
}

impl CompletionSlot {
    fn for_context(
        context: &ExecutionContext,
        hard_cancel: &CancellationToken,
    ) -> Option<Arc<Self>> {
        context.reuse_key()?;
        if context.sandbox_token.is_empty() {
            return None;
        }
        Some(Arc::new(Self {
            token: zeroize::Zeroizing::new(context.sandbox_token.clone()),
            result: OnceLock::new(),
            shutdown: hard_cancel.child_token(),
        }))
    }

    fn accept(&self, params: &str) -> bool {
        #[derive(serde::Deserialize)]
        #[serde(deny_unknown_fields)]
        struct Params<'a> {
            token: &'a str,
            result: DeferredCompletion,
        }
        let Ok(params) = serde_json::from_str::<Params>(params) else {
            return false;
        };
        // Only the Guest's explicit cancellation report can omit writeback.
        if let DeferredCompletion::Guest {
            exit_code,
            failure_reason,
            outputs,
        } = &params.result
            && outputs.completion.is_none()
            && (*exit_code != 1 || failure_reason.is_some())
        {
            return false;
        }
        bool::from(self.token.as_bytes().ct_eq(params.token.as_bytes()))
            && self.result.set(params.result).is_ok()
    }
}

impl Runtime {
    pub fn new(usage: Option<run_usage::Runtime>) -> Self {
        Self {
            browser: None,
            usage,
            connectors: None,
            debug_events: None,
        }
    }

    pub fn with_browser(mut self, browser: Arc<browser::BrowserRuntime>) -> Self {
        self.browser = Some(browser);
        self
    }

    pub fn with_connector_runtime_sync(
        mut self,
        sync: runner_provider::ConnectorRuntimeSyncHandle,
    ) -> Self {
        self.connectors = Some(sync);
        self
    }

    pub fn install(
        &self,
        sandbox: &dyn Sandbox,
        context: &ExecutionContext,
        cancel: &CancellationToken,
        hard_cancel: &CancellationToken,
    ) -> Option<Run> {
        let run_id = context.run_id.to_string();
        let acceptor = sandbox.guest_rpc(&run_id)?;
        let browser_endpoint = self
            .browser
            .as_ref()
            .and_then(|_| sandbox.browser_cdp(&run_id));
        let usage = self
            .usage
            .as_ref()
            .map(|runtime| runtime.for_context(context));
        let debug_events = if context.debug_run {
            self.debug_events
                .as_ref()
                .and_then(|sink| sink.for_run(context.run_id, &context.sandbox_token))
        } else {
            None
        };
        Some(self.start_assigned(
            acceptor,
            sandbox.id().to_owned(),
            context.run_id,
            cancel,
            RunServices {
                completion: CompletionSlot::for_context(context, hard_cancel),
                usage,
                debug_events,
                browser_endpoint,
            },
        ))
    }

    #[cfg(test)]
    pub(crate) fn start(
        &self,
        acceptor: Arc<dyn GuestRpcAcceptor>,
        sandbox: String,
        run: RunId,
        cancel: &CancellationToken,
    ) -> Run {
        self.start_with_usage(acceptor, sandbox, run, cancel, None)
    }

    #[cfg(test)]
    fn start_with_usage(
        &self,
        acceptor: Arc<dyn GuestRpcAcceptor>,
        sandbox: String,
        run: RunId,
        cancel: &CancellationToken,
        usage: Option<Arc<run_usage::Run>>,
    ) -> Run {
        self.start_assigned(
            acceptor,
            sandbox,
            run,
            cancel,
            RunServices {
                usage,
                ..RunServices::default()
            },
        )
    }

    fn start_assigned(
        &self,
        acceptor: Arc<dyn GuestRpcAcceptor>,
        sandbox: String,
        run: RunId,
        cancel: &CancellationToken,
        services: RunServices,
    ) -> Run {
        let RunServices {
            completion,
            usage,
            debug_events,
            browser_endpoint,
        } = services;
        let cancel = cancel.child_token();
        let browser = self
            .browser
            .as_ref()
            .zip(browser_endpoint)
            .map(|(runtime, endpoint)| runtime.for_run(run, sandbox.clone(), &cancel, endpoint));
        let task = tokio::spawn(serve(
            acceptor,
            sandbox,
            run,
            cancel.clone(),
            Consumers {
                completion: completion.clone(),
                browser: browser.clone(),
                usage,
                debug_events,
                connectors: self.connectors.clone(),
            },
        ));
        Run {
            completion,
            cancel,
            task: Some(task),
            browser,
        }
    }
}

async fn serve(
    acceptor: Arc<dyn GuestRpcAcceptor>,
    sandbox: String,
    run: RunId,
    mut cancel: CancellationToken,
    mut consumers: Consumers,
) {
    let browser = consumers.browser.clone();
    let permits = Arc::new(Semaphore::new(RUN_REQUEST_CAPACITY));
    let mut tasks = JoinSet::new();
    loop {
        let accepted = tokio::select! {
            biased;
            () = cancel.cancelled() => {
                // A cooperative stop asks the Guest to finish writeback. All
                // ordinary requests are cancelled, but the assigned agent can
                // still hand off its result until hard stop or Run teardown.
                let Some(slot) = &consumers.completion else { break };
                if slot.shutdown.is_cancelled() {
                    break;
                }
                if let Some(browser) = &browser {
                    browser.close();
                }
                cancel = slot.shutdown.clone();
                consumers = Consumers {
                    completion: consumers.completion,
                    ..Consumers::default()
                };
                continue;
            }
            result = tasks.join_next(), if !tasks.is_empty() => {
                if result.is_some_and(|result| result.is_err()) {
                    tracing::warn!(run_id = %run, "Guest RPC request task failed");
                }
                continue;
            }
            result = acceptor.accept() => match result {
                Ok(accepted) => accepted,
                Err(_) => break,
            },
        };
        if accepted.sandbox_id != sandbox {
            continue;
        }
        let Ok(permit) = Arc::clone(&permits).try_acquire_owned() else {
            tracing::info!(run_id = %run, sandbox_id = %sandbox, outcome = "resource_exhausted", "Guest RPC admission rejected");
            reject(accepted, &cancel).await;
            continue;
        };
        let scope = Scope {
            cancelled: cancel.child_token(),
            sandbox_cancelled: accepted.cancelled,
            deadline: Instant::now() + REQUEST_TIMEOUT,
        };
        tasks.spawn(dispatch(
            accepted.stream,
            Arc::new(permit),
            run,
            scope,
            consumers.clone(),
        ));
    }
    cancel.cancel();
    if let Some(browser) = &browser {
        browser.close();
    }
    while tasks.join_next().await.is_some() {}
    if let Some(browser) = &browser {
        browser.shutdown().await;
    }
}

async fn dispatch(
    mut input: Box<dyn GuestRpcStream>,
    lease: Arc<OwnedSemaphorePermit>,
    run: RunId,
    scope: Scope,
    consumers: Consumers,
) {
    let Consumers {
        completion,
        browser,
        usage,
        debug_events,
        connectors,
    } = consumers;
    let _cancel_on_drop = scope.cancelled.clone().drop_guard();
    let started = Instant::now();
    let request = match scope.wait(runner_rpc_proto::read_request(&mut input)).await {
        Some(Ok(request)) => request,
        _ => {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        }
    };
    if request.method == "run.deferCompletion" {
        if completion.is_some_and(|slot| slot.accept(request.params.get())) {
            let Ok(data) = serde_json::value::to_raw_value(&true) else {
                return;
            };
            let mut writer = ResponseWriter::new(input);
            let _ = scope.wait(writer.send(&Response::Result { data })).await;
        } else {
            scope.error(input, ErrorCode::Unavailable).await;
        }
    } else if request.method == runner_rpc_proto::debug_events::METHOD {
        if let Some(sink) = debug_events {
            sink.receive(input, &request.params, started, scope).await;
        } else {
            scope.error(input, ErrorCode::Unavailable).await;
        }
    } else if matches!(
        request.method.as_str(),
        "browser.use" | "browser.create" | "browser.restart" | "browser.diagnose"
    ) {
        if let Some(browser) = browser {
            browser
                .dispatch(Request {
                    input,
                    lease,
                    run,
                    started,
                    deadline: scope.deadline,
                    cancelled: scope.cancelled.clone(),
                    sandbox_cancelled: scope.sandbox_cancelled.clone(),
                    request,
                })
                .await;
        } else {
            scope.error(input, ErrorCode::Unavailable).await;
        }
    } else if request.method == "connector.account.sync" {
        if let Some(sync) = connectors {
            crate::connector_accounts::dispatch(
                sync,
                Request {
                    input,
                    lease,
                    run,
                    started,
                    deadline: scope.deadline,
                    cancelled: scope.cancelled,
                    sandbox_cancelled: scope.sandbox_cancelled,
                    request,
                },
            )
            .await;
        } else {
            scope.error(input, ErrorCode::Unavailable).await;
        }
    } else if matches!(request.method.as_str(), "run.usage" | "run.diagnostics") {
        if let Some(usage) = usage {
            usage
                .dispatch(Request {
                    input,
                    lease,
                    run,
                    started,
                    deadline: scope.deadline,
                    cancelled: scope.cancelled,
                    sandbox_cancelled: scope.sandbox_cancelled,
                    request,
                })
                .await;
        } else {
            scope.error(input, ErrorCode::Unavailable).await;
        }
    } else {
        scope.error(input, ErrorCode::UnknownMethod).await;
    }
}

pub(crate) struct Scope {
    pub(crate) cancelled: CancellationToken,
    pub(crate) sandbox_cancelled: CancellationToken,
    pub(crate) deadline: Instant,
}

impl Scope {
    pub(crate) async fn wait<T>(&self, future: impl std::future::Future<Output = T>) -> Option<T> {
        tokio::select! {
            biased;
            () = self.cancelled.cancelled() => None,
            () = self.sandbox_cancelled.cancelled() => None,
            () = tokio::time::sleep_until(self.deadline) => None,
            result = future => Some(result),
        }
    }

    pub(crate) async fn error(&self, input: Box<dyn GuestRpcStream>, code: ErrorCode) {
        let mut writer = ResponseWriter::new(input);
        let _ = self
            .wait(writer.send(&Response::error(code, Delivery::NotDispatched)))
            .await;
    }
}

async fn reject(accepted: AcceptedGuestRpc, cancel: &CancellationToken) {
    Scope {
        cancelled: cancel.clone(),
        sandbox_cancelled: accepted.cancelled,
        deadline: Instant::now() + Duration::from_millis(100),
    }
    .error(accepted.stream, ErrorCode::ResourceExhausted)
    .await;
}

pub struct Run {
    completion: Option<Arc<CompletionSlot>>,
    cancel: CancellationToken,
    task: Option<JoinHandle<()>>,
    browser: Option<Arc<browser::Run>>,
}

impl Run {
    /// The Guest waits for the acknowledgment before exiting. Only accept
    /// a handoff from this attempt, never from an earlier VM assignment.
    pub fn deferred_completion(&self) -> Option<DeferredCompletion> {
        self.completion.as_ref()?.result.get().cloned()
    }

    fn close(&self) {
        if let Some(slot) = &self.completion {
            slot.shutdown.cancel();
        }
        self.cancel.cancel();
        if let Some(browser) = &self.browser {
            browser.close();
        }
    }

    pub async fn shutdown(mut self) -> Result<(), CleanupError> {
        self.close();
        if let Some(task) = self.task.take() {
            task.await.map_err(|_| CleanupError::Owner)?;
        }
        Ok(())
    }
}

impl Drop for Run {
    fn drop(&mut self) {
        self.close();
    }
}
