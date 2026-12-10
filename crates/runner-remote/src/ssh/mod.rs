//! Official Runner-owned SSH execution and sessions. No guest-supplied authority.

mod access;
mod authority;
pub(crate) mod cache;
mod check;
mod engine;
mod files;
pub(crate) use files::FileFailure;
mod forwarding;
mod io;
mod keys;
mod native;
mod network;
mod observation;
mod output;
mod pool;
mod sessions;
use crate::tailscale;
#[cfg(test)]
pub(crate) mod tests;

use runner_rpc_proto::{Delivery, ErrorCode, Response, ResponseWriter};
use serde::{Deserialize, Serialize};
use std::{
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    sync::{OwnedSemaphorePermit, Semaphore},
    time::Instant,
};
use tokio_util::sync::CancellationToken;

use runner_types::ids::RunId;

use crate::RemoteInitError;
use crate::guest_rpc::standard_request_deadline;
use authority::{Authority, CredentialAuth, PreparedAuth, PreparedCredential, Trust};
pub(crate) use forwarding::ForwardingTrace;
pub(crate) use forwarding::{DirectTcpIpStream, ForwardingFailure};
use io::GuestIo;
use network::{Network, PublicNetwork};
use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_provider::HttpClient;

const TERMINAL_RESERVE: Duration = Duration::from_secs(1);

/// Only allow-listed business codes cross the guest/log boundary.
#[derive(Clone, Copy, Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub(crate) enum FailureReason {
    Unavailable,
    AuthorityFailure,
    InvalidCredential,
    UnsupportedCredential,
    CredentialResourceLimit,
    UnsafeDestination,
    NetworkFailure,
    HostKeyMismatch,
    UnsupportedHostKey,
    ConfigurationChanged,
    AuthenticationFailed,
    Protocol,
    ExecRejected,
    Disconnected,
    TimedOut,
    Cancelled,
    ResourceExhausted,
    Transport,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct Params {
    ssh_connection_id: String,
    command: String,
}

struct ExecRequest {
    run: RunId,
    connection: uuid::Uuid,
    command: String,
}

pub struct SshRuntime {
    authority: Arc<Authority>,
    network: Arc<dyn Network>,
    cpu: Arc<Semaphore>,
    reports: Arc<Semaphore>,
    cache: cache::Cache,
    access_tls: Arc<rustls::ClientConfig>,
    #[cfg(test)]
    pub(crate) native_services: Mutex<Option<tailscale::TestServices>>,
}

impl SshRuntime {
    pub(crate) fn http_client(&self) -> HttpClient {
        self.authority.http.clone()
    }
    pub(crate) fn ably_message(&self, message: &ably_subscriber::Message) -> bool {
        if message.name.as_deref() != Some("ssh-authority-invalidated") {
            return false;
        }
        let Some(notification) = crate::authority_invalidation::parse(&message.data) else {
            return true;
        };
        self.cache
            .invalidate(notification.run, notification.connection);
        true
    }

    pub fn official(
        http: HttpClient,
        token: &str,
        identity: RunnerProcessIdentity,
    ) -> Result<Option<Arc<Self>>, RemoteInitError> {
        use api_contracts::generated::constants::runners::OFFICIAL_RUNNER_TOKEN_PREFIX;
        if !token.starts_with(OFFICIAL_RUNNER_TOKEN_PREFIX) {
            return Ok(None);
        }
        // The prefix only selects transport. Every API call authenticates the
        // actual fleet secret and exact current winning claim independently.
        let authority = Authority::new(http, token.to_owned(), identity)
            .map_err(|_| RemoteInitError::SshAuthority)?;
        Ok(Some(Arc::new(Self {
            authority: Arc::new(authority),
            network: Arc::new(PublicNetwork),
            cpu: Arc::new(Semaphore::new(2)),
            reports: Arc::new(Semaphore::new(4)),
            cache: cache::Cache::new(),
            access_tls: crate::tls::client_config().map_err(|_| RemoteInitError::SshAccessTls)?,
            #[cfg(test)]
            native_services: Mutex::new(None),
        })))
    }

    pub(crate) fn for_run(
        self: &Arc<Self>,
        run: RunId,
        cancel: &CancellationToken,
        native: Arc<crate::native::Run>,
    ) -> Arc<Run> {
        let registration = self.cache.register(run, native);
        Arc::new(Run {
            runtime: Arc::clone(self),
            sessions: sessions::Manager::new(Arc::clone(self), run, registration, cancel.clone()),
            diagnostics: None,
        })
    }

    async fn dispatch(
        self: Arc<Self>,
        args: crate::guest_rpc::Request,
        sessions: Arc<sessions::Manager>,
    ) {
        let crate::guest_rpc::Request {
            input,
            lease,
            run,
            started,
            deadline,
            cancelled,
            sandbox_cancelled,
            request,
        } = args;
        let mut scope = Scope {
            cancelled,
            sandbox_cancelled,
            deadline,
        };
        if matches!(
            request.method.as_str(),
            "ssh.file.upload" | "ssh.file.download"
        ) {
            files::dispatch(
                &self,
                &sessions,
                files::Dispatch {
                    input,
                    lease,
                    run,
                    scope,
                    started,
                    request,
                },
            )
            .await;
            return;
        }
        let mut writer = ResponseWriter::new(input);
        let Some(request_deadline) =
            standard_request_deadline(request.remaining_ms, started, deadline)
        else {
            send_generic(&scope, &mut writer, ErrorCode::InvalidRequest).await;
            return;
        };
        scope.deadline = request_deadline;
        let work = Scope {
            deadline: scope.deadline - TERMINAL_RESERVE,
            ..scope.clone()
        };
        if request.method.starts_with("ssh.session.") {
            sessions
                .dispatch(
                    &request.method,
                    request.params.get(),
                    &work,
                    &scope,
                    &mut writer,
                )
                .await;
            return;
        }
        let params: Params = match serde_json::from_str(request.params.get()) {
            Ok(params) => params,
            Err(_) => {
                send_generic(&scope, &mut writer, ErrorCode::InvalidRequest).await;
                return;
            }
        };
        let connection = match uuid::Uuid::parse_str(&params.ssh_connection_id) {
            Ok(id) if params.ssh_connection_id.len() == 36 && params.command.len() <= 64 * 1024 => {
                id
            }
            _ => {
                send_generic(&scope, &mut writer, ErrorCode::InvalidRequest).await;
                return;
            }
        };
        let mut output = output::Output::default();
        output.connection = observation::Attempt::new(&sessions.registration.diagnostics());
        let result = self
            .execute(
                Arc::clone(&lease),
                ExecRequest {
                    run,
                    connection,
                    command: params.command,
                },
                &work,
                &mut writer,
                &mut output,
                &sessions,
            )
            .await;
        let exit_code = match &result {
            Ok(output::RemoteExit::Status { code }) => Some(*code),
            _ => None,
        };
        let failure = result.as_ref().err().copied();
        let observation = output.connection.finish(failure);
        let outcome = output.terminal(result);
        output.connection.effects = Some(crate::diagnostics::EffectObservation::Command(
            output.effects(&outcome),
        ));
        let diagnostic = output.connection.record(
            &sessions.registration.diagnostics(),
            connection,
            crate::diagnostics::Operation::Exec,
            None,
            failure,
        );
        // A poisoned writer cannot emit a replacement terminal after partial I/O.
        let terminal_scope = Scope {
            cancelled: CancellationToken::new(),
            deadline: scope.deadline.min(Instant::now() + TERMINAL_RESERVE),
            ..scope
        };
        let delivered = terminal_scope
            .wait(output.finish(
                &mut writer,
                outcome,
                &sessions.registration.diagnostics(),
                diagnostic.as_ref(),
            ))
            .await
            .is_ok_and(|result| result.is_ok());
        tracing::info!(run_id = %run, connection_id = %connection, outcome = output.outcome(), failure_reason = ?output.failure(), elapsed_ms = started.elapsed().as_millis() as u64,
            stdout_bytes = output.stdout_bytes(), stderr_bytes = output.stderr_bytes(), stdout_truncated = output.stdout_truncated(), stderr_truncated = output.stderr_truncated(), terminal_delivered = delivered, "SSH execution finished");
        // The guest sees its terminal and EOF before any diagnostic API I/O.
        drop(writer);
        drop(lease);
        let observation = observation.and_then(|observation| {
            match Arc::clone(&self.reports).try_acquire_owned() {
                Ok(permit) => Some((observation, permit)),
                Err(_) => {
                    tracing::info!(run_id = %run, connection_id = %connection, "SSH observation report capacity exhausted");
                    None
                }
            }
        });
        self.authority
            .audit(crate::audit::Operation {
                run,
                connection,
                kind: "ssh",
                operation: "ssh.exec",
                session: None,
                access_event_id: output.connection.access_event_id,
                success: exit_code == Some(0),
                exit_code,
            })
            .await;
        if let Some((observation, _permit)) = observation {
            self.authority.observe(run, connection, observation).await;
        }
    }

    async fn execute(
        &self,
        lease: Arc<OwnedSemaphorePermit>,
        request: ExecRequest,
        scope: &Scope,
        writer: &mut ResponseWriter<GuestIo>,
        output: &mut output::Output,
        sessions: &sessions::Manager,
    ) -> Result<output::RemoteExit, FailureReason> {
        let run = request.run;
        let connection = request.connection;
        let access = sessions.registration.lookup(connection)?;
        let result = async {
            let credential = scope
                .wait(access.prepare(self.prepare(
                    Arc::clone(&lease),
                    run,
                    connection,
                    scope,
                    &mut output.connection,
                )))
                .await??;
            output.connection.generation = Some(
                credential
                    .trust
                    .lock()
                    .map_err(|_| FailureReason::Protocol)?
                    .generation,
            );
            output.connection.connecting = true;
            output.connection.created_at = Some(credential.created_at);
            output.connection.access_event_id = credential.access_event_id;
            let transport = sessions
                .pool
                .acquire(
                    self,
                    pool::Request {
                        connection,
                        credential: Arc::clone(&credential),
                        access: access.clone(),
                        operation: lease,
                    },
                    scope,
                    &mut output.connection,
                )
                .await?;
            let result = transport
                .connected()
                .execute(request.command, scope, writer, output)
                .await;
            if result.is_ok() {
                transport.reuse();
            }
            // TOFU advances trust during this attempt, before user authentication.
            output.connection.generation = Some(
                credential
                    .trust
                    .lock()
                    .map_err(|_| FailureReason::Protocol)?
                    .generation,
            );
            result
        }
        .await;
        if result
            .as_ref()
            .is_err_and(|failure| invalidates_access(*failure, access.uses_device_policy()))
        {
            access.invalidate();
        }
        result
    }

    async fn prepare(
        &self,
        lease: Arc<OwnedSemaphorePermit>,
        run: RunId,
        connection: uuid::Uuid,
        scope: &Scope,
        observation: &mut observation::Attempt,
    ) -> Result<PreparedCredential, FailureReason> {
        use crate::diagnostics::trace::{Progress, Stage};
        observation.trace.set(Stage::Authority, Progress::Running);
        let credential = scope
            .wait(self.authority.resolve(run, connection))
            .await?
            .inspect_err(|_| {
                observation.trace.set(Stage::Authority, Progress::Failed);
            })?;
        observation.trace.set(Stage::Authority, Progress::Passed);
        observation.created_at = Some(credential.created_at);
        observation.access_event_id = credential.access_event_id;
        observation.diagnostic_generation = Some(credential.generation);
        observation.trace.route(match &credential.transport {
            authority::Transport::Direct => crate::diagnostics::trace::Route::Direct,
            authority::Transport::CloudflareAccess(_) => {
                crate::diagnostics::trace::Route::CloudflareAccess
            }
            authority::Transport::Tailscale(_) => crate::diagnostics::trace::Route::Tailscale,
        });
        observation.trace.set(Stage::Credential, Progress::Running);
        let tailscale_transport =
            matches!(&credential.transport, authority::Transport::Tailscale(_));
        let generation = credential.generation;
        // Move common fields with the key worker so its secrets outlive cancelled waiters.
        let prepared = move |auth| PreparedCredential {
            created_at: credential.created_at,
            device_policy: credential.device_policy,
            access_event_id: credential.access_event_id,
            host: credential.host,
            port: credential.port,
            username: credential.username,
            trust: Mutex::new(Trust {
                generation,
                pin: credential.pin,
            }),
            auth,
            transport: credential.transport,
        };
        let result = match credential.auth {
            CredentialAuth::Tailscale => {
                if credential.port != 22 || !tailscale_transport {
                    return Err(FailureReason::AuthorityFailure);
                }
                scope.check()?;
                Ok(prepared(PreparedAuth::Tailscale))
            }
            CredentialAuth::PrivateKey {
                private_key,
                passphrase,
            } => {
                let cpu = scope
                    .wait(Arc::clone(&self.cpu).acquire_owned())
                    .await?
                    .map_err(|_| FailureReason::ResourceExhausted)?;
                let worker_scope = scope.clone();
                let worker_lease = Arc::clone(&lease);
                let worker = tokio::task::spawn_blocking(move || {
                    let _permit = cpu;
                    let _lease = worker_lease;
                    worker_scope.check()?;
                    let key = keys::decode(
                        private_key.expose(),
                        passphrase.as_ref().map(|value| value.expose()),
                    )?;
                    worker_scope.check()?;
                    Ok::<_, FailureReason>(prepared(PreparedAuth::PrivateKey(key)))
                });
                scope
                    .wait(worker)
                    .await?
                    .map_err(|_| FailureReason::InvalidCredential)?
            }
            CredentialAuth::Password(password) => {
                scope.check()?;
                Ok(prepared(PreparedAuth::Password(password)))
            }
        };
        observation.generation = Some(generation);
        observation.trace.set(
            Stage::Credential,
            if result.is_ok() {
                Progress::Passed
            } else {
                Progress::Failed
            },
        );
        result
    }

    async fn open_socket(
        &self,
        lease: Arc<io::HostLease>,
        credential: &PreparedCredential,
        access: &cache::Access,
        scope: &Scope,
        observation: &mut observation::Attempt,
    ) -> Result<io::Carrier, FailureReason> {
        use crate::diagnostics::trace::{Progress, Stage};
        if let authority::Transport::Tailscale(configuration) = &credential.transport {
            let node =
                access.native_configured(configuration.clone(), |configuration, journal| {
                    #[cfg(test)]
                    if let Some(services) = self
                        .native_services
                        .lock()
                        .unwrap_or_else(|p| p.into_inner())
                        .as_ref()
                    {
                        return services.work(configuration, journal);
                    }
                    tailscale::work(configuration, journal)
                })?;
            let native_trace =
                crate::tailscale::evidence::Trace::new(access.diagnostics().enabled());
            if access.diagnostics().enabled() {
                let mut source = node.diagnostic_source(configuration.key());
                source.connection = Some(native_trace.clone());
                observation.native = Some(source);
            }
            observation.trace.set(Stage::Tcp, Progress::Running);
            let stream = scope
                .wait(node.dial_retained(
                    &credential.host,
                    credential.port,
                    tailscale::Lease::new(lease),
                    native_trace,
                ))
                .await?
                .map_err(|failure| {
                    observation.trace.set(Stage::Tcp, Progress::Failed);
                    match failure {
                        tailscale::Failure::ResourceExhausted => FailureReason::ResourceExhausted,
                        tailscale::Failure::Cancelled => FailureReason::Cancelled,
                        _ => FailureReason::NetworkFailure,
                    }
                })?;
            observation.trace.set(Stage::Tcp, Progress::Passed);
            access.check()?;
            return Ok(io::Carrier::Native {
                stream,
                _node: node,
            });
        }
        let host = &credential.host;
        let port = credential.port;
        // System DNS can own blocking resolver work after its waiter is dropped.
        // Retain host capacity until resolution completes, independently of
        // the guest stream and its park reservation.
        let network = Arc::clone(&self.network);
        let host = host.to_owned();
        let resolver_lease = Arc::clone(&lease);
        let trace = observation.trace.clone();
        let resolver = tokio::spawn(async move {
            let _lease = resolver_lease;
            network::destination(network, &host, port, &trace).await
        });
        let address = scope
            .wait(resolver)
            .await?
            .map_err(|_| FailureReason::NetworkFailure)??;
        observation.trace.set(Stage::Tcp, Progress::Running);
        let stream = scope
            .wait(self.network.connect(address))
            .await?
            .map_err(|_| {
                observation.trace.set(Stage::Tcp, Progress::Failed);
                FailureReason::NetworkFailure
            })?;
        observation.trace.set(Stage::Tcp, Progress::Passed);
        Ok(io::Carrier::Public(stream))
    }
}

impl runner_provider::AblySideMessageHandler for SshRuntime {
    fn handle(&self, message: &ably_subscriber::Message) -> bool {
        self.ably_message(message)
    }
}

fn invalidates_access(failure: FailureReason, uses_device_policy: bool) -> bool {
    // A fresh policy denial or lookup outage does not cancel admitted work.
    if uses_device_policy
        && matches!(
            failure,
            FailureReason::Unavailable | FailureReason::AuthorityFailure
        )
    {
        return false;
    }
    matches!(
        failure,
        FailureReason::Unavailable
            | FailureReason::AuthorityFailure
            | FailureReason::InvalidCredential
            | FailureReason::UnsupportedCredential
            | FailureReason::CredentialResourceLimit
            | FailureReason::HostKeyMismatch
            | FailureReason::UnsupportedHostKey
            | FailureReason::ConfigurationChanged
            | FailureReason::AuthenticationFailed
    )
}

#[derive(Clone)]
struct Scope {
    cancelled: CancellationToken,
    sandbox_cancelled: CancellationToken,
    deadline: Instant,
}

impl Scope {
    fn check(&self) -> Result<(), FailureReason> {
        if self.cancelled.is_cancelled() || self.sandbox_cancelled.is_cancelled() {
            Err(FailureReason::Cancelled)
        } else if Instant::now() >= self.deadline {
            Err(FailureReason::TimedOut)
        } else {
            Ok(())
        }
    }
    async fn wait<T>(
        &self,
        future: impl std::future::Future<Output = T>,
    ) -> Result<T, FailureReason> {
        use futures_util::FutureExt;
        self.check()?;
        let mut future = std::pin::pin!(future);
        // Most tiny output fragments are already buffered. Avoid registering
        // timers and cancellation waiters for every immediately-ready fragment.
        // Keep the same pinned future if I/O blocks; partial writes never restart.
        if let Some(result) = future.as_mut().now_or_never() {
            return Ok(result);
        }
        tokio::select! { biased;
            () = self.cancelled.cancelled() => Err(FailureReason::Cancelled),
            () = self.sandbox_cancelled.cancelled() => Err(FailureReason::Cancelled),
            () = tokio::time::sleep_until(self.deadline) => Err(FailureReason::TimedOut),
            result = future => Ok(result),
        }
    }
}

/// SSH's run-local authority and sessions, independent of guest RPC admission.
pub(crate) struct Run {
    runtime: Arc<SshRuntime>,
    sessions: Arc<sessions::Manager>,
    diagnostics: Option<crate::diagnostics::Handle>,
}

impl Run {
    pub(crate) fn with_diagnostics(&self, handle: crate::diagnostics::Handle) -> Arc<Self> {
        Arc::new(Self {
            runtime: Arc::clone(&self.runtime),
            sessions: Arc::clone(&self.sessions),
            diagnostics: Some(handle),
        })
    }

    fn diagnostics(&self) -> crate::diagnostics::Handle {
        self.diagnostics
            .clone()
            .unwrap_or_else(|| self.sessions.registration.diagnostics())
    }
    pub(crate) fn close(&self) {
        self.sessions.registration.close();
    }

    pub(crate) fn prune(&self) {
        self.sessions.prune();
    }

    pub(crate) async fn shutdown(&self) {
        self.sessions.shutdown().await;
    }

    pub(crate) async fn dispatch(&self, request: crate::guest_rpc::Request) {
        Arc::clone(&self.runtime)
            .dispatch(request, Arc::clone(&self.sessions))
            .await;
    }
}

async fn send_generic(scope: &Scope, writer: &mut ResponseWriter<GuestIo>, code: ErrorCode) {
    let _ = scope
        .wait(writer.send(&Response::error(code, Delivery::NotDispatched)))
        .await;
}

pub fn safe_log_metadata(metadata: &tracing::Metadata<'_>) -> bool {
    ![
        "russh",
        "ssh_key",
        "ssh_cipher",
        "tungstenite",
        "tokio_tungstenite",
        "rustls",
        "tokio_rustls",
    ]
    .iter()
    .any(|prefix| {
        metadata.target() == *prefix
            || metadata
                .target()
                .strip_prefix(prefix)
                .is_some_and(|suffix| suffix.starts_with("::"))
    })
}
