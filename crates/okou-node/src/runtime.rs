mod recovery;

use std::future::Future;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

use semver::Version;
use tokio::sync::watch;
use tokio_util::sync::CancellationToken;

use crate::api::{
    ApiClient, ApiError, HostPermissions, HostRegisterBody, HostRuntimeBody, TokenManager,
};
use crate::config::{NODE_VERSION, os_version_string};
use crate::directories::DirectoryBrowser;
use crate::instance::{Identity, Instance, RunningNode};
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind};
use crate::node::host_runtime::{self, Endpoint, Host, Registration, Relays};
use crate::node::iroh::NODE_TUNNEL_V3_CAPABILITY;
use crate::node::iroh::host::IrohHost;
use crate::node::iroh::identity::IrohTransportRegistration as Transport;
use crate::node::ticket::TicketKeys;
use crate::node::v3_presence;
use crate::update::RecoveryUpdate;
use recovery::{Failure, FailureKind, RecoveryState};

const SHUTDOWN_DRAIN: Duration = Duration::from_secs(1);
/// Lets cancelled exec streams finish SIGTERM → SIGKILL before the process exits.
const EXEC_TERMINATION_GRACE: Duration = Duration::from_millis(2500);

pub struct NodeRuntimeOptions {
    pub config_path: PathBuf,
    pub api_url: String,
    pub token_manager: Arc<TokenManager>,
    pub installation_id: String,
    pub host_name: String,
    pub home_dir: PathBuf,
}

#[derive(Clone)]
struct RecoveryHooks {
    state: Arc<Mutex<RecoveryState>>,
}

impl RecoveryHooks {
    fn new() -> Self {
        Self {
            state: Arc::new(Mutex::new(RecoveryState::new(tokio::time::Instant::now()))),
        }
    }

    fn mark_stable(&self) {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .mark_stable();
    }

    fn mark_unhealthy(&self, now: tokio::time::Instant) {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .mark_unhealthy(now);
    }
}

pub async fn run_node_service(
    options: NodeRuntimeOptions,
    shutdown: CancellationToken,
    service: Option<PathBuf>,
) -> Result<(), String> {
    let instance = if service.is_some() {
        Instance::Service
    } else {
        Instance::Foreground
    };
    let identity = Identity::new(
        &options.api_url,
        &options.installation_id,
        &options
            .token_manager
            .bearer_token()
            .await
            .map_err(|err| err.to_string())?,
        options.host_name.clone(),
    );
    let running = Arc::new(
        RunningNode::acquire(&options.config_path, instance, &identity)
            .map_err(|err| format!("Cannot start node: {err}"))?,
    );
    let api = ApiClient::with_token_manager(&options.api_url, options.token_manager.clone())
        .map_err(|err| err.to_string())?;
    let directories = Arc::new(DirectoryBrowser::new(options.home_dir.clone()));
    let ticket_keys = TicketKeys::from_api(&options.api_url);

    let mut capabilities = supported_capabilities();
    #[cfg(bundled_agent_tools)]
    let installed = match tokio::task::spawn_blocking(crate::node::agent_tools::install).await {
        Ok(Ok(())) => true,
        failure => {
            tracing::warn!(
                ?failure,
                "Could not install agent tools, disabling local agents"
            );
            false
        }
    };
    #[cfg(not(bundled_agent_tools))]
    let installed = true;
    if let Some(exe) = &service
        && crate::update::supports_remote_update(&options.home_dir, &options.config_path, exe)
    {
        capabilities.push("node.update.v1".into());
    }
    let (native_screen, _) = watch::channel(false);
    #[cfg(target_os = "linux")]
    if crate::node::screen::greeter_socket().is_some() || crate::doctor::linux::session().is_some()
    {
        native_screen.send_replace(true);
        capabilities.push("node.screen.v2".to_string());
    }
    let os_version = os_version_string();
    let permissions = HostPermissions {
        accessibility: false,
        screen_recording: false,
    };
    let (local, latest) = watch::channel((capabilities, permissions, false));
    #[cfg(any(target_os = "linux", target_os = "macos"))]
    let diagnostics = Arc::new(crate::doctor::Diagnostics {
        desktop: false,
        #[cfg(target_os = "macos")]
        native_screen: native_screen.clone(),
        #[cfg(target_os = "macos")]
        screen_check: std::sync::OnceLock::new(),
    });
    #[cfg(target_os = "macos")]
    let _monitor = {
        if let Err(error) = crate::doctor::mac::register_host().await {
            tracing::warn!(%error, "Cannot register Okou Node.app with Launch Services");
        }
        match crate::doctor::mac::watch_screen().await {
            Ok(observer) => {
                let (checks, requests) = tokio::sync::mpsc::channel(1);
                let monitor = tokio_util::task::AbortOnDropHandle::new(tokio::spawn(
                    monitor_screen(native_screen.clone(), local.clone(), observer, requests),
                ));
                // Subscribe before sampling and include the first result in registration.
                if let Err(error) = crate::doctor::mac::recheck(&checks).await {
                    tracing::warn!(%error, "Initial screen check failed");
                }
                let _ = diagnostics.screen_check.set(checks);
                Some(monitor)
            }
            Err(error) => {
                tracing::warn!(%error, "Cannot watch macOS permissions, disabling remote desktop");
                None
            }
        }
    };
    #[cfg(any(target_os = "linux", target_os = "macos"))]
    let _diagnostics = match crate::doctor::listen(&options.config_path, diagnostics) {
        Ok(task) => Some(tokio_util::task::AbortOnDropHandle::new(task)),
        Err(err) => {
            tracing::warn!(%err, "Service diagnostics unavailable");
            None
        }
    };

    let run_attempt = |recovery| async {
        let node = NodeContext::with_native_screen(
            NodeContextOptions {
                kind: NodeKind::Standalone,
                desktop_version: None,
                keys: ticket_keys.clone(),
                directories: directories.clone(),
                node_id: None,
            },
            native_screen.clone(),
        );
        let iroh_runtime = match IrohHost::start(node.clone(), shutdown.child_token()).await {
            Ok(host) => host,
            Err(error) => {
                node.shutdown();
                return Err(Failure::other(error));
            }
        };
        let _sessions = installed.then(|| {
            let local = local.clone();
            crate::node::agent_presence::observe(node.clone(), move |present| {
                local.send_if_modified(|state| {
                    let changed = state.2 != present;
                    state.2 = present;
                    changed
                });
            })
        });
        let device = Device {
            api: api.clone(),
            node: node.clone(),
            options: &options,
            os_version: &os_version,
            has_agents: &|| latest.borrow().2,
            service: service.clone(),
            running: running.clone(),
            recovery,
        };
        let result = host_runtime::run(
            &device,
            Endpoint::Device(Box::new(iroh_runtime)),
            &device.options.installation_id,
            latest.clone(),
            &shutdown,
        )
        .await;
        node.shutdown();
        result
    };
    let Some(exe) = service.clone() else {
        return run_attempt(None).await.map_err(|failure| failure.message);
    };

    let recovery = RecoveryHooks::new();
    let options = &options;
    run_service_recovery_loop(
        exe,
        recovery.clone(),
        &shutdown,
        || run_attempt(Some(recovery.clone())),
        |exe, minimum, skip_version, shutdown| async move {
            crate::update::self_update_for_recovery(
                &options.home_dir,
                &options.config_path,
                &exe,
                &options.token_manager,
                minimum.as_deref(),
                skip_version.as_ref(),
                &shutdown,
            )
            .await
        },
    )
    .await
}

async fn run_service_recovery_loop<A, AFut, U, UFut>(
    exe: PathBuf,
    recovery: RecoveryHooks,
    shutdown: &CancellationToken,
    mut run_once: A,
    mut check_update: U,
) -> Result<(), String>
where
    A: FnMut() -> AFut,
    AFut: Future<Output = Result<(), Failure>>,
    U: FnMut(PathBuf, Option<String>, Option<Version>, CancellationToken) -> UFut,
    UFut: Future<Output = RecoveryUpdate>,
{
    loop {
        if shutdown.is_cancelled() {
            return Ok(());
        }
        let failure = match run_once().await {
            Ok(()) => return Ok(()),
            Err(failure) => failure,
        };
        if shutdown.is_cancelled() {
            return Ok(());
        }
        tracing::warn!(
            kind = ?failure.kind,
            error = %failure.message,
            "Service attempt ended abnormally; scheduling recovery"
        );
        let (decision, skip_version) = {
            let mut state = recovery.state.lock().unwrap_or_else(|e| e.into_inner());
            let decision = state.on_failure(tokio::time::Instant::now(), failure.kind);
            (decision, state.failed_version().cloned())
        };
        if let Some(check) = decision.update_check {
            let outcome =
                check_update(exe.clone(), check.minimum, skip_version, shutdown.clone()).await;
            match outcome {
                RecoveryUpdate::Installed | RecoveryUpdate::Cancelled => return Ok(()),
                other => {
                    let mut state = recovery.state.lock().unwrap_or_else(|e| e.into_inner());
                    state.record_update_result(tokio::time::Instant::now(), &other);
                }
            }
        }
        if shutdown.is_cancelled() {
            return Ok(());
        }
        if !decision.delay.is_zero() {
            tracing::info!(
                delay_secs = decision.delay.as_secs(),
                "Waiting before next service recovery attempt"
            );
            tokio::select! {
                () = shutdown.cancelled() => return Ok(()),
                () = tokio::time::sleep(decision.delay) => {}
            }
        }
    }
}

struct Device<'a> {
    api: ApiClient,
    node: Arc<NodeContext>,
    options: &'a NodeRuntimeOptions,
    os_version: &'a str,
    has_agents: &'a (dyn Fn() -> bool + Sync),
    service: Option<PathBuf>,
    running: Arc<RunningNode>,
    recovery: Option<RecoveryHooks>,
}

struct DeviceGrant {
    connection_id: String,
    endpoint_id: String,
    channel: String,
}

impl DeviceGrant {
    fn presence_config(&self, api: ApiClient) -> ably_subscriber::SubscribeConfig {
        // The standalone host can preserve HTTP failures and cancel in-flight
        // token requests directly with the subscription.
        let connection_id = self.connection_id.clone();
        let endpoint_id = self.endpoint_id.clone();
        ably_subscriber::SubscribeConfig::new(
            Box::new(move || {
                let api = api.clone();
                let connection_id = connection_id.clone();
                let endpoint_id = endpoint_id.clone();
                Box::pin(async move { api.realtime_token(&connection_id, &endpoint_id).await })
            }),
            self.channel.clone(),
        )
    }
}

fn wrap_token_authority_watch(
    mut config: ably_subscriber::SubscribeConfig,
    rejected: Arc<OnceLock<String>>,
    cancel: CancellationToken,
) -> ably_subscriber::SubscribeConfig {
    let inner = config.get_token;
    config.get_token = Box::new(move || {
        let fut = inner();
        let rejected = rejected.clone();
        let cancel = cancel.clone();
        Box::pin(async move {
            let result = fut.await;
            if let Err(ref err) = result
                && (matches!(
                    err.downcast_ref::<ably_subscriber::TokenRequestStatus>(),
                    Some(ably_subscriber::TokenRequestStatus(401 | 409))
                ) || matches!(
                    err.downcast_ref::<ApiError>(),
                    Some(ApiError::ServiceEnrollmentUnavailable)
                ))
            {
                let _ = rejected.set(err.to_string());
                cancel.cancel();
            }
            result
        })
    });
    config
}

impl Device<'_> {
    // The request queue is best effort and can overflow during a burst of
    // messages. Observe presence independently of that queue and of
    // in-flight access checks.
    async fn watch_service_presence(
        &self,
        mut presence: watch::Receiver<bool>,
    ) -> Result<(), Failure> {
        let Some(recovery) = &self.recovery else {
            return std::future::pending().await;
        };
        loop {
            let online = *presence.borrow_and_update();
            let _ = self.running.set_connected(online);
            // A detach and reattach can coalesce into one watch update.
            // Only a full stable window clears an existing unhealthy period.
            recovery.mark_unhealthy(tokio::time::Instant::now());
            if online {
                if tokio::time::timeout(recovery::STABLE_WINDOW, presence.changed())
                    .await
                    .is_err()
                {
                    recovery.mark_stable();
                    let _ = presence.changed().await;
                }
            } else if tokio::time::timeout(recovery::OFFLINE_WATCHDOG, presence.wait_for(|up| *up))
                .await
                .is_err()
            {
                return Err(Failure::other("V3 presence offline timeout"));
            }
        }
    }

    async fn presence_with<L, LFut>(
        &self,
        grant: &DeviceGrant,
        stop: CancellationToken,
        run_listener: L,
    ) -> Result<(), Failure>
    where
        L: FnOnce(Arc<v3_presence::Client>, CancellationToken) -> LFut,
        LFut: Future<Output = Result<(), Failure>>,
    {
        let (client, mut requests) = v3_presence::Client::new();
        self.node.set_v3(client.clone());
        let update_requested = Arc::new(tokio::sync::Notify::new());
        let listen_stop = stop.child_token();
        let service_mode = self.recovery.is_some();

        let updates = async {
            if let Some(exe) = &self.service
                && let Err(error) = crate::update::supervise(
                    exe.clone(),
                    self.options.home_dir.clone(),
                    self.options.config_path.clone(),
                    update_requested.clone(),
                )
                .await
            {
                tracing::warn!(%error, "Node updates unavailable");
            }
        };

        // Do not block access checks or the health watchdog on a best-effort notice.
        let mut presence = client.presence();
        let announce = async {
            while presence.changed().await.is_ok() {
                if !*presence.borrow_and_update() || !(self.has_agents)() {
                    continue;
                }
                if let Err(error) = self
                    .api
                    .announce_agents(&grant.connection_id, &grant.endpoint_id)
                    .await
                {
                    tracing::warn!(%error, "Cannot announce live Agent sessions");
                }
            }
        };
        let health = self.watch_service_presence(client.presence());
        let listen = async {
            let outcome = run_listener(client.clone(), listen_stop).await;
            client.disconnect();
            let _ = self.running.set_connected(false);
            if !service_mode || stop.is_cancelled() {
                return Ok(());
            }
            stop.cancel();
            let failure = outcome
                .err()
                .unwrap_or_else(|| Failure::other("V3 presence stopped unexpectedly"));
            if matches!(failure.kind, FailureKind::AuthorityRejected) {
                self.node.revoke_all();
            }
            Err(failure)
        };

        let control = async {
            #[cfg(any(target_os = "macos", target_os = "linux"))]
            let mut show_chat_hint = true;
            while let Some(request) = requests.recv().await {
                match request.route {
                    "updateRequested" => update_requested.notify_one(),
                    "v3Ready" | "v3Offline" if !service_mode => {
                        let online = request.route == "v3Ready";
                        let _ = self.running.set_connected(online);
                        #[cfg(any(target_os = "macos", target_os = "linux"))]
                        if std::io::IsTerminal::is_terminal(&std::io::stdout()) {
                            let state = if online {
                                crate::terminal::tr("is online", "已上线")
                            } else {
                                crate::terminal::tr("is offline", "已离线")
                            };
                            println!("{} {state}", self.options.host_name);
                            if online && show_chat_hint {
                                crate::terminal::print_chat_hint(
                                    &self.options.host_name,
                                    &self.options.api_url,
                                );
                                show_chat_hint = false;
                            }
                        }
                    }
                    "v3-access" => match self
                        .api
                        .v3_access(&grant.connection_id, &grant.endpoint_id)
                        .await
                    {
                        Ok(response) => {
                            let _ = request.reply.send(response);
                        }
                        Err(err) => {
                            if let Some(failure) = Failure::from_access(err) {
                                self.node.revoke_all();
                                return Err(failure);
                            }
                        }
                    },
                    _ => {}
                }
            }
            Ok(())
        };

        let supervise = async {
            tokio::select! {
                // Foreground nodes have no updater. Keep their presence listener alive.
                _ = async { tokio::join!(updates, announce) } => {},
                () = stop.cancelled() => {},
            }
        };
        let serve = async {
            let result = tokio::select! {
                biased;
                () = stop.cancelled() => return Ok(()),
                result = health => result,
                result = control => result,
            };
            stop.cancel();
            result
        };
        let (result, listener, ()) = tokio::join!(serve, listen, supervise);
        result.and(listener)
    }
}

impl Host for Device<'_> {
    type Grant = DeviceGrant;
    type State = (Vec<String>, HostPermissions, bool);
    type Error = Failure;

    async fn register(
        &self,
        transport: &Transport,
        state: &Self::State,
    ) -> Result<Registration<DeviceGrant>, Failure> {
        let body = HostRegisterBody {
            has_local_agent_session: Some(state.2),
            installation_id: self.options.installation_id.clone(),
            host_name: self.options.host_name.clone(),
            app_version: NODE_VERSION.to_string(),
            os_version: self.os_version.to_owned(),
            supported_capabilities: state.0.clone(),
            permissions: state.1.clone(),
            // The previous serving API requires this flag to echo the endpoint.
            iroh_transport: Some(Transport {
                endpoint_registration: true,
                ..transport.clone()
            }),
        };
        let registration = self
            .api
            .register_host(&body)
            .await
            .map_err(Failure::from_host)?;
        let connection_id = registration.connection_id;
        if registration.endpoint_id != transport.endpoint_id {
            return Err(Failure::other(
                "Registration does not match the local endpoint",
            ));
        }
        let endpoint_id = registration.endpoint_id;
        self.node
            .update_state(|state| state.node_id = Some(connection_id.clone()));
        tracing::info!(%connection_id, endpoint = %transport.endpoint_id, host_name = %self.options.host_name, "okou-node registered");
        Ok(Registration {
            context: self.node.clone(),
            grant: DeviceGrant {
                connection_id,
                endpoint_id,
                channel: registration.v3_channel,
            },
            relays: Relays {
                urls: registration.iroh_relays,
                token: registration.iroh_relay_token,
                timeout: Duration::from_secs(3),
            },
        })
    }

    async fn publish(
        &self,
        grant: &DeviceGrant,
        transport: &Transport,
        state: &Self::State,
    ) -> Result<Relays, Failure> {
        let body = HostRuntimeBody {
            has_local_agent_session: state.2,
            connection_id: grant.connection_id.clone(),
            installation_id: self.options.installation_id.clone(),
            endpoint_id: grant.endpoint_id.clone(),
            host_name: self.options.host_name.clone(),
            app_version: self.node.node_version(),
            os_version: self.os_version.to_owned(),
            supported_capabilities: state.0.clone(),
            permissions: state.1.clone(),
            iroh_transport: Some(transport.clone()),
        };
        let response = self
            .api
            .publish_state(&body)
            .await
            .map_err(Failure::from_host)?;
        Ok(Relays {
            urls: response.iroh_relays,
            token: response.iroh_relay_token,
            timeout: Duration::from_secs(5),
        })
    }

    async fn presence(&self, grant: &DeviceGrant, stop: CancellationToken) -> Result<(), Failure> {
        if grant.channel.is_empty() {
            return Err(Failure::other(
                "Registration returned an empty V3 presence channel",
            ));
        }
        let api = self.api.clone();
        let watch_token_authority = self.recovery.is_some();
        self.presence_with(grant, stop, move |client, listen_stop| async move {
            let token_rejected = Arc::new(OnceLock::new());
            let mut config = grant.presence_config(api);
            if watch_token_authority {
                config =
                    wrap_token_authority_watch(config, token_rejected.clone(), listen_stop.clone());
            }
            let outcome = v3_presence::listen(
                config,
                v3_presence::Host::Device(&client),
                listen_stop.cancelled(),
            )
            .await;
            if let Some(reason) = token_rejected.get() {
                return Err(Failure::authority_rejected(reason.clone()));
            }
            match outcome {
                Ok(()) => Ok(()),
                Err(error) => Err(Failure::other(format!("V3 presence failed: {error}"))),
            }
        })
        .await
    }

    fn relay_error(&self, error: String) -> Failure {
        Failure::other(error)
    }

    fn endpoint_error(&self) -> Failure {
        Failure::other("Host endpoint stopped")
    }

    async fn drain(&self) {
        let _ = self.running.set_connected(false);
        let node = &self.node;
        // Graceful shutdown: drain tunnel sessions and report host stop.
        node.send_goaway("shutdown");
        if node.has_active_sessions() {
            let deadline = tokio::time::Instant::now() + SHUTDOWN_DRAIN;
            while node.has_active_sessions() && tokio::time::Instant::now() < deadline {
                tokio::time::sleep(Duration::from_millis(25)).await;
            }
        }
    }

    async fn unregister(&self, grant: Option<&DeviceGrant>, failure: Option<&mut Failure>) {
        let Some(grant) = grant else {
            return;
        };
        tokio::time::sleep(EXEC_TERMINATION_GRACE).await;
        if let Err(err) = self
            .api
            .stop_host(&grant.connection_id, &grant.endpoint_id)
            .await
        {
            recovery::record_withdrawal_error(failure.filter(|_| self.recovery.is_some()), err);
        }
    }
}

#[cfg(target_os = "macos")]
async fn monitor_screen(
    native_screen: watch::Sender<bool>,
    state: watch::Sender<(Vec<String>, HostPermissions, bool)>,
    mut observer: tokio::process::Child,
    mut requests: tokio::sync::mpsc::Receiver<crate::doctor::mac::ScreenRequest>,
) {
    use crate::doctor::mac::{self, Screen};
    use tokio::io::AsyncReadExt;
    let Some(mut stdout) = observer.stdout.take() else {
        return;
    };
    let publish = |screen: &Screen| {
        screen.update(&native_screen);
        state.send_if_modified(|(caps, permissions, _)| {
            let before = caps.iter().any(|key| key == "node.screen.v2");
            let next = HostPermissions {
                accessibility: screen.accessibility,
                screen_recording: screen.recording,
            };
            if before == screen.available() && *permissions == next {
                return false;
            }
            caps.retain(|key| key != "node.screen.v2");
            if screen.available() {
                caps.push("node.screen.v2".into());
            }
            *permissions = next;
            true
        });
    };
    let mut events = [0; 256];
    loop {
        let reply = tokio::select! {
            biased;
            read = stdout.read(&mut events) => match read {
                Ok(1..) => None,
                _ => {
                    tracing::warn!("macOS permission observer stopped, disabling remote desktop");
                    publish(&Screen::default());
                    return;
                }
            },
            Some(request) = requests.recv() => Some(request),
        };
        let result = mac::screen().await;
        match &result {
            Ok(screen) => publish(screen),
            Err(error) => {
                tracing::warn!(%error, "Cannot verify macOS permissions, disabling remote desktop");
                publish(&Screen::default());
            }
        }
        if let Some(reply) = reply {
            let _ = reply.send(result);
        }
    }
}

pub fn supported_capabilities() -> Vec<String> {
    vec![
        NODE_TUNNEL_V3_CAPABILITY.into(),
        "node.v3.presence.v1".into(),
        "node.terminal.v1".to_string(),
        "node.agent-pty.v1".to_string(),
        "node.resources.v1".to_string(),
        "node.service.v1".to_string(),
        "node.team.v1".to_string(),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;
    use httpmock::prelude::*;

    #[tokio::test]
    async fn presence_token_preserves_http_status_without_response_body() {
        let server = MockServer::start_async().await;
        let api = ApiClient::with_token_manager(
            server.base_url(),
            Arc::new(TokenManager::static_token("device-token".into()).unwrap()),
        )
        .unwrap();
        let grant = DeviceGrant {
            connection_id: "host".into(),
            endpoint_id: "a".repeat(64),
            channel: "ch".into(),
        };
        let config = grant.presence_config(api);
        for status in [403, 503] {
            let response = server
                .mock_async(|when, then| {
                    when.method(POST)
                        .path("/api/node-tunnel/v3/realtime-token")
                        .header("authorization", "Bearer device-token")
                        .json_body(
                            serde_json::json!({"hostId":"host", "endpointId":"a".repeat(64)}),
                        );
                    then.status(status).body("private error body");
                })
                .await;
            let error = (config.get_token)().await.unwrap_err();
            assert_eq!(
                error
                    .downcast_ref::<ably_subscriber::TokenRequestStatus>()
                    .unwrap()
                    .0,
                status
            );
            assert!(!error.to_string().contains("private error body"));
            response.assert_async().await;
            response.delete_async().await;
        }
    }

    fn test_service_fixture(
        api_url: String,
    ) -> (
        tempfile::TempDir,
        NodeRuntimeOptions,
        Arc<NodeContext>,
        Arc<RunningNode>,
        ApiClient,
        Option<RecoveryHooks>,
    ) {
        let dir = tempfile::tempdir().unwrap();
        let config_path = dir.path().join("node.json");
        crate::config::NodeConfig {
            api_url: api_url.clone(),
            installation_id: "inst".into(),
            host_credential: Some("device-token".into()),
            ..Default::default()
        }
        .save(&config_path)
        .unwrap();
        let token_manager = Arc::new(TokenManager::saved_service_token(
            "device-token".into(),
            config_path.clone(),
        ));
        let api = ApiClient::with_token_manager(&api_url, token_manager.clone()).unwrap();
        let identity = Identity::new(&api_url, "inst", "device-token", "test-host".into());
        let running =
            Arc::new(RunningNode::acquire(&config_path, Instance::Service, &identity).unwrap());
        let node = NodeContext::new(NodeContextOptions {
            kind: NodeKind::Standalone,
            desktop_version: None,
            keys: TicketKeys::from_static(Default::default()),
            directories: Arc::new(DirectoryBrowser::new(dir.path().to_path_buf())),
            node_id: Some("host".into()),
        });
        let options = NodeRuntimeOptions {
            config_path,
            api_url,
            token_manager,
            installation_id: "inst".into(),
            host_name: "test-host".into(),
            home_dir: dir.path().to_path_buf(),
        };
        let recovery = Some(RecoveryHooks::new());
        (dir, options, node, running, api, recovery)
    }

    #[tokio::test]
    async fn service_cannot_register_or_renew_after_logout_or_account_change() {
        let server = MockServer::start_async().await;
        let requests = server
            .mock_async(|when, then| {
                when.method(POST);
                then.status(503);
            })
            .await;
        let (_dir, options, node, running, api, recovery) = test_service_fixture(server.base_url());
        let session = node.session_token();
        let device = Device {
            api,
            node,
            options: &options,
            os_version: "Linux",
            has_agents: &|| false,
            service: None,
            running,
            recovery,
        };
        let transport = crate::node::iroh::identity::IrohIdentity::ephemeral()
            .registration(&options.installation_id);
        let state = (
            supported_capabilities(),
            HostPermissions {
                accessibility: false,
                screen_recording: false,
            },
            false,
        );
        let grant = DeviceGrant {
            connection_id: "host".into(),
            endpoint_id: transport.endpoint_id.clone(),
            channel: "ch".into(),
        };
        // The initial request reaches the API during an outage.
        assert!(matches!(
            device.register(&transport, &state).await,
            Err(Failure {
                kind: FailureKind::Other,
                ..
            })
        ));
        requests.assert_calls_async(1).await;
        let mut saved = crate::config::NodeConfig::load_or_default(&options.config_path).unwrap();
        saved.clear_credentials();
        saved.save(&options.config_path).unwrap();
        let failure = tokio::time::timeout(
            Duration::from_secs(3),
            device.presence(&grant, CancellationToken::new()),
        )
        .await
        .expect("credential loss must terminate presence")
        .unwrap_err();
        assert_eq!(failure.kind, FailureKind::AuthorityRejected);
        assert!(session.is_cancelled());
        for credential in [None, Some("other-account".into())] {
            saved.host_credential = credential;
            saved.save(&options.config_path).unwrap();
            assert!(matches!(
                device.register(&transport, &state).await,
                Err(Failure {
                    kind: FailureKind::AuthorityRejected,
                    ..
                })
            ));
        }
        requests.assert_calls_async(1).await;
    }

    #[tokio::test]
    async fn withdrawal_rejection_after_presence_failure_uses_authority_backoff() {
        let server = MockServer::start_async().await;
        // Local addresses can change during registration. A state refresh
        // must not end the attempt before the token request returns.
        server
            .mock_async(|when, then| {
                when.method(POST).path("/api/node-tunnel/v3/state");
                then.json_body(serde_json::json!({"ok": true, "hostId": "host"}));
            })
            .await;
        server
            .mock_async(|when, then| {
                when.method(POST).path("/api/node-tunnel/v3/register");
                then.respond_with(|request: &httpmock::HttpMockRequest| {
                    let body: serde_json::Value =
                        serde_json::from_slice(request.body_ref()).unwrap();
                    httpmock::HttpMockResponse::builder()
                        .status(200)
                        .body(
                            serde_json::json!({
                                "hostId": "host", "endpointId": body["irohTransport"]["endpointId"],
                                "v3Channel": "host"
                            })
                            .to_string(),
                        )
                        .build()
                });
            })
            .await;
        let token = server
            .mock_async(|when, then| {
                when.method(POST).path("/api/node-tunnel/v3/realtime-token");
                then.status(503);
            })
            .await;
        let (_dir, options, node, running, api, recovery) = test_service_fixture(server.base_url());
        let shutdown = CancellationToken::new();
        let host = IrohHost::start(node.clone(), shutdown.child_token())
            .await
            .unwrap();
        let withdrawal = server
            .mock_async(|when, then| {
                when.method(POST).path("/api/node-tunnel/v3/unregister");
                then.status(409).json_body(serde_json::json!({
                    "error": {"code": "HOST_CONNECTION_INVALID"}
                }));
            })
            .await;
        let device = Device {
            api,
            node,
            options: &options,
            os_version: "Linux",
            has_agents: &|| false,
            service: None,
            running,
            recovery,
        };
        let (_, state) = watch::channel((
            supported_capabilities(),
            HostPermissions {
                accessibility: false,
                screen_recording: false,
            },
            false,
        ));
        let failure = host_runtime::run(
            &device,
            Endpoint::Device(Box::new(host)),
            &options.installation_id,
            state,
            &shutdown,
        )
        .await
        .unwrap_err();
        token.assert_calls_async(1).await;
        withdrawal.assert_calls_async(1).await;
        assert_eq!(failure.kind, FailureKind::AuthorityRejected);
    }

    #[tokio::test]
    async fn attaching_presence_announces_live_agents_on_the_current_endpoint() {
        use futures_util::StreamExt;
        let server = MockServer::start_async().await;
        let (_dir, options, node, running, api, recovery) = test_service_fixture(server.base_url());
        let device = Device {
            api,
            node,
            options: &options,
            os_version: "Linux",
            has_agents: &|| true,
            service: None,
            running,
            recovery,
        };
        let grant = DeviceGrant {
            connection_id: "host".into(),
            endpoint_id: "a".repeat(64),
            channel: "ch".into(),
        };
        let stop = CancellationToken::new();
        let received = stop.clone();
        let ready = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path("/api/computer-use/hosts/host/agent-ready")
                    .header("authorization", "Bearer device-token")
                    .json_body(serde_json::json!({"endpointId": grant.endpoint_id}));
                then.respond_with(move |_| {
                    received.cancel();
                    httpmock::HttpMockResponse::builder()
                        .status(200)
                        .body(r#"{"ok":true}"#)
                        .build()
                });
            })
            .await;
        tokio::time::timeout(
            Duration::from_secs(3),
            device.presence_with(&grant, stop, |client, stop| async move {
                let events = futures_util::stream::iter([ably_subscriber::Event::Connected])
                    .chain(futures_util::stream::pending());
                let host = v3_presence::Host::Device(&client);
                tokio::select! {
                    () = v3_presence::listen_events(&host, events) => {}
                    () = stop.cancelled() => {}
                }
                Ok(())
            }),
        )
        .await
        .unwrap()
        .unwrap();
        ready.assert_calls_async(1).await;
    }

    #[tokio::test]
    async fn unexpected_presence_listener_exit_ends_presence_in_service_mode() {
        let server = MockServer::start_async().await;
        let (_dir, options, node, running, api, recovery) = test_service_fixture(server.base_url());
        let device = Device {
            api,
            node,
            options: &options,
            os_version: "Linux",
            has_agents: &|| false,
            service: None,
            running,
            recovery,
        };
        let grant = DeviceGrant {
            connection_id: "host".into(),
            endpoint_id: "a".repeat(64),
            channel: "ch".into(),
        };
        let err = tokio::time::timeout(
            Duration::from_secs(2),
            device.presence_with(&grant, CancellationToken::new(), |client, _| async move {
                v3_presence::listen_events(
                    &v3_presence::Host::Device(&client),
                    futures_util::stream::iter([
                        ably_subscriber::Event::Connected,
                        ably_subscriber::Event::Error {
                            code: 80019,
                            message: "token rejected".into(),
                        },
                    ]),
                )
                .await;
                Ok(())
            }),
        )
        .await
        .expect("presence must not hang when listener terminates")
        .unwrap_err();
        assert_eq!(err.kind, FailureKind::Other);
    }

    #[tokio::test]
    async fn realtime_token_401_and_409_stop_presence_promptly_as_authority_rejected() {
        let server = MockServer::start_async().await;
        for status in [401u16, 409u16] {
            let mock = server
                .mock_async(|when, then| {
                    when.method(POST).path("/api/node-tunnel/v3/realtime-token");
                    then.status(status);
                })
                .await;
            let (_dir, options, node, running, api, recovery) =
                test_service_fixture(server.base_url());
            let session = node.session_token();
            let device = Device {
                api,
                node,
                options: &options,
                os_version: "Linux",
                has_agents: &|| false,
                service: None,
                running,
                recovery,
            };
            let grant = DeviceGrant {
                connection_id: "host".into(),
                endpoint_id: "a".repeat(64),
                channel: "ch".into(),
            };
            let err = tokio::time::timeout(
                Duration::from_secs(3),
                device.presence(&grant, CancellationToken::new()),
            )
            .await
            .expect("presence must exit promptly on 401/409 realtime-token")
            .unwrap_err();
            assert_eq!(err.kind, FailureKind::AuthorityRejected);
            assert!(
                session.is_cancelled(),
                "authority rejection must revoke active sessions"
            );
            mock.assert_calls_async(1).await;
            mock.delete_async().await;
        }

        // Verify wrap_token_authority_watch cancels renewal/reconnect on 401/409 but not 503.
        let api = ApiClient::with_token_manager(
            server.base_url(),
            Arc::new(TokenManager::static_token("device-token".into()).unwrap()),
        )
        .unwrap();
        let grant = DeviceGrant {
            connection_id: "host".into(),
            endpoint_id: "a".repeat(64),
            channel: "ch".into(),
        };
        for (status, should_cancel) in [(503u16, false), (401u16, true), (409u16, true)] {
            let mock = server
                .mock_async(|when, then| {
                    when.method(POST).path("/api/node-tunnel/v3/realtime-token");
                    then.status(status);
                })
                .await;
            let rejected = Arc::new(OnceLock::new());
            let cancel = CancellationToken::new();
            let config = wrap_token_authority_watch(
                grant.presence_config(api.clone()),
                rejected.clone(),
                cancel.clone(),
            );
            assert!((config.get_token)().await.is_err());
            assert_eq!(cancel.is_cancelled(), should_cancel);
            assert_eq!(rejected.get().is_some(), should_cancel);
            mock.delete_async().await;
        }
    }

    // A batch delivered in one poll can fill the best-effort control queue
    // before the listener observes the next attachment transition.
    fn send_backlog(tx: &tokio::sync::mpsc::UnboundedSender<ably_subscriber::Event>) {
        for _ in 0..64 {
            tx.send(ably_subscriber::Event::Message(ably_subscriber::Message {
                name: Some("accessChanged".into()),
                data: serde_json::Value::Null,
                id: None,
                client_id: None,
                timestamp: None,
            }))
            .unwrap();
        }
    }

    #[tokio::test(start_paused = true)]
    async fn offline_watchdog_exits_presence_even_with_active_detached_terminal() {
        let (_dir, options, node, running, api, recovery) =
            test_service_fixture("http://127.0.0.1:1".into());
        let recovery_ref = recovery.clone().unwrap();
        let _detached = node
            .hold_update_activity()
            .expect("detached terminal activity acquired");
        let device = Device {
            api,
            node,
            options: &options,
            os_version: "Linux",
            has_agents: &|| false,
            service: None,
            running,
            recovery,
        };
        let grant = DeviceGrant {
            connection_id: "host".into(),
            endpoint_id: "a".repeat(64),
            channel: "ch".into(),
        };

        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<ably_subscriber::Event>();
        let presence_fut = device.presence_with(
            &grant,
            CancellationToken::new(),
            move |client, stop| async move {
                let stream = futures_util::stream::unfold(&mut rx, |rx| async move {
                    rx.recv().await.map(|ev| (ev, rx))
                });
                let host = v3_presence::Host::Device(&client);
                tokio::select! {
                    () = v3_presence::listen_events(&host, stream) => {}
                    () = stop.cancelled() => {}
                }
                Ok(())
            },
        );
        tokio::pin!(presence_fut);

        // Short-lived attachment (30s < STABLE_WINDOW) must not reset unhealthy tracking.
        tx.send(ably_subscriber::Event::Connected).unwrap();
        tokio::select! {
            _ = &mut presence_fut => panic!("presence exited while connected"),
            () = tokio::time::sleep(Duration::from_secs(30)) => {}
        }
        send_backlog(&tx);
        tx.send(ably_subscriber::Event::Disconnected { reason: None })
            .unwrap();
        tokio::select! {
            _ = &mut presence_fut => panic!("presence exited before offline watchdog"),
            () = tokio::time::sleep(recovery::OFFLINE_WATCHDOG - Duration::from_secs(1)) => {}
        }

        // Watchdog triggers even though `_detached` holds UpdateWindow.
        let err = tokio::time::timeout(Duration::from_secs(2), &mut presence_fut)
            .await
            .expect("offline watchdog must fire")
            .unwrap_err();
        assert_eq!(err.kind, FailureKind::Other);

        // Drain finishes cleanly without waiting on `_detached`.
        tokio::time::timeout(Duration::from_secs(2), device.drain())
            .await
            .expect("drain must not deadlock on detached terminal");

        // Unhealthy window started at t=0 and was never reset by the 30s connection.
        let decision = recovery_ref
            .state
            .lock()
            .unwrap()
            .on_failure(tokio::time::Instant::now(), FailureKind::Other);
        assert!(decision.update_check.is_some());
    }

    #[tokio::test(start_paused = true)]
    async fn stable_attachment_resets_recovery_state_after_stable_window() {
        let (_dir, options, node, running, api, recovery) =
            test_service_fixture("http://127.0.0.1:1".into());
        let recovery_ref = recovery.clone().unwrap();
        // Advance failure state so backoff is no longer FIRST_BACKOFF.
        let _ = recovery_ref
            .state
            .lock()
            .unwrap()
            .on_failure(tokio::time::Instant::now(), FailureKind::Other);

        let device = Device {
            api,
            node,
            options: &options,
            os_version: "Linux",
            has_agents: &|| false,
            service: None,
            running,
            recovery,
        };
        let grant = DeviceGrant {
            connection_id: "host".into(),
            endpoint_id: "a".repeat(64),
            channel: "ch".into(),
        };
        let stop = CancellationToken::new();
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<ably_subscriber::Event>();
        let presence_fut = device.presence_with(
            &grant,
            stop.clone(),
            move |client, listen_stop| async move {
                let stream = futures_util::stream::unfold(&mut rx, |rx| async move {
                    rx.recv().await.map(|ev| (ev, rx))
                });
                let host = v3_presence::Host::Device(&client);
                tokio::select! {
                    () = v3_presence::listen_events(&host, stream) => {}
                    () = listen_stop.cancelled() => {}
                }
                Ok(())
            },
        );
        tokio::pin!(presence_fut);

        send_backlog(&tx);
        tx.send(ably_subscriber::Event::Connected).unwrap();
        tokio::select! {
            _ = &mut presence_fut => panic!("presence exited while healthy"),
            () = tokio::time::sleep(recovery::STABLE_WINDOW + Duration::from_secs(1)) => {}
        }

        // After 60s continuous attachment, unhealthy_since and backoff are reset.
        let decision = recovery_ref.state.lock().unwrap().on_failure(
            tokio::time::Instant::now() + recovery::UNHEALTHY_UPDATE_THRESHOLD,
            FailureKind::Other,
        );
        assert_eq!(decision.update_check, None);
        assert!(decision.delay <= recovery::FIRST_BACKOFF);

        tokio::select! {
            _ = &mut presence_fut => panic!("watchdog fired while attached"),
            () = tokio::time::sleep(recovery::OFFLINE_WATCHDOG) => {}
        }
        assert!(
            crate::instance::status(&options.config_path)
                .unwrap()
                .unwrap()
                .connected
        );
        stop.cancel();
        presence_fut.await.unwrap();
    }

    #[tokio::test]
    async fn v3_access_revokes_sessions_and_respects_withdrawal_rejections() {
        let server = MockServer::start_async().await;
        let withdrawal = server
            .mock_async(|when, then| {
                when.method(POST).path("/api/node-tunnel/v3/unregister");
                then.status(401);
            })
            .await;
        let cases = [
            (
                409u16,
                r#"{"error":{"code":"HOST_CONNECTION_INVALID","message":"superseded"}}"#,
                FailureKind::AccessConflict,
            ),
            (
                426u16,
                r#"{"minimumSupportedVersion":"2.5.0"}"#,
                FailureKind::UpgradeRequired("2.5.0".into()),
            ),
            (401u16, "unauthorized", FailureKind::AuthorityRejected),
            (403u16, "forbidden", FailureKind::AuthorityRejected),
        ];
        for (status, body, expected_kind) in cases {
            let mock = server
                .mock_async(|when, then| {
                    when.method(POST)
                        .path("/api/computer-use/hosts/host/v3-access");
                    then.status(status).body(body);
                })
                .await;
            let (_dir, options, node, running, api, recovery) =
                test_service_fixture(server.base_url());
            let session = node.session_token();
            let device = Device {
                api,
                node,
                options: &options,
                os_version: "Linux",
                has_agents: &|| false,
                service: None,
                running,
                recovery,
            };
            let grant = DeviceGrant {
                connection_id: "host".into(),
                endpoint_id: "a".repeat(64),
                channel: "ch".into(),
            };
            let mut err = tokio::time::timeout(
                Duration::from_secs(3),
                device.presence_with(
                    &grant,
                    CancellationToken::new(),
                    |client, stop| async move {
                        let _ = client.request("v3-access").await;
                        stop.cancelled().await;
                        Ok(())
                    },
                ),
            )
            .await
            .expect("v3-access failure must exit presence promptly")
            .unwrap_err();
            assert_eq!(err.kind, expected_kind);
            assert!(session.is_cancelled());
            mock.assert_calls_async(1).await;
            mock.delete_async().await;

            if status == 409 {
                device.unregister(Some(&grant), Some(&mut err)).await;
                withdrawal.assert_calls_async(1).await;
                let now = tokio::time::Instant::now();
                let decision = RecoveryState::new(now).on_failure(now, err.kind);
                assert!(
                    (recovery::MIN_AUTH_BACKOFF..=recovery::MAX_AUTH_BACKOFF)
                        .contains(&decision.delay),
                    "unexpected retry delay {:?}",
                    decision.delay
                );
                assert_eq!(decision.update_check, None);
            }
        }
    }

    #[tokio::test(start_paused = true)]
    async fn service_loop_handles_409_to_426_upgrade_and_exits_once_on_install() {
        let start = tokio::time::Instant::now();
        let recovery = RecoveryHooks::new();
        recovery.mark_stable();

        let shutdown = CancellationToken::new();
        let mut attempts = 0usize;
        let mut second_attempt_at = None;
        let mut update_calls = Vec::new();
        run_service_recovery_loop(
            PathBuf::from("/usr/local/bin/okou-node"),
            recovery,
            &shutdown,
            || {
                attempts += 1;
                let attempt = attempts;
                let now = tokio::time::Instant::now();
                if attempt == 2 {
                    second_attempt_at = Some(now);
                }
                async move {
                    match attempt {
                        1 => Err(Failure::access_conflict("409 from v3-access")),
                        2 => Err(Failure::upgrade_required(
                            "2.0.0".into(),
                            "426 from register",
                        )),
                        _ => panic!("loop must exit once after RecoveryUpdate::Installed"),
                    }
                }
            },
            |_exe, minimum, skip, _shutdown| {
                update_calls.push((minimum, skip));
                async { RecoveryUpdate::Installed }
            },
        )
        .await
        .unwrap();

        assert_eq!(attempts, 2);
        // First v3-access 409 retries immediately (zero delay) to surface 426 on /register.
        assert_eq!(second_attempt_at, Some(start));
        assert_eq!(update_calls, vec![(Some("2.0.0".into()), None)]);
    }

    #[tokio::test(start_paused = true)]
    async fn service_loop_gates_non_426_updates_deduplicates_failures_and_cancels_on_shutdown() {
        let start = tokio::time::Instant::now();
        let recovery = RecoveryHooks::new();
        let shutdown = CancellationToken::new();
        let mut attempts = 0usize;
        let mut update_checks: Vec<(tokio::time::Instant, Option<String>, Option<Version>)> =
            Vec::new();
        let bad = Version::new(9, 1, 0);
        let bad_clone = bad.clone();

        run_service_recovery_loop(
            PathBuf::from("/usr/local/bin/okou-node"),
            recovery,
            &shutdown,
            || {
                attempts += 1;
                async { Err(Failure::other("persistent bug")) }
            },
            |_exe, minimum, skip, _shutdown| {
                let now = tokio::time::Instant::now();
                update_checks.push((now, minimum, skip));
                let idx = update_checks.len();
                let bad = bad_clone.clone();
                async move {
                    match idx {
                        1 => RecoveryUpdate::Failed(Some(bad)),
                        2 => RecoveryUpdate::AlreadyFailed,
                        _ => RecoveryUpdate::Installed,
                    }
                }
            },
        )
        .await
        .unwrap();

        assert!(attempts > 3);
        assert_eq!(update_checks.len(), 3);
        // First check happens only after UNHEALTHY_UPDATE_THRESHOLD.
        assert!(
            update_checks[0].0.saturating_duration_since(start)
                >= recovery::UNHEALTHY_UPDATE_THRESHOLD
        );
        assert_eq!(update_checks[0].1, None);
        assert_eq!(update_checks[0].2, None);
        // Second check waits at least MIN_COOLDOWN and passes skip_version = Some(bad).
        assert!(
            update_checks[1]
                .0
                .saturating_duration_since(update_checks[0].0)
                >= recovery::MIN_COOLDOWN
        );
        assert_eq!(update_checks[1].2, Some(bad.clone()));
        // Third check waits at least MIN_COOLDOWN again and exits on Installed.
        assert!(
            update_checks[2]
                .0
                .saturating_duration_since(update_checks[1].0)
                >= recovery::MIN_COOLDOWN
        );
        assert_eq!(update_checks[2].2, Some(bad));

        // Shutdown cancels an in-flight recovery update check immediately.
        let cancel_shutdown = CancellationToken::new();
        let trigger = cancel_shutdown.clone();
        let started = Arc::new(tokio::sync::Notify::new());
        let started_for_task = started.clone();
        let killer = tokio::spawn(async move {
            started_for_task.notified().await;
            trigger.cancel();
        });
        let recovery2 = RecoveryHooks::new();
        run_service_recovery_loop(
            PathBuf::from("/usr/local/bin/okou-node"),
            recovery2,
            &cancel_shutdown,
            || async { Err(Failure::upgrade_required("2.0.0".into(), "426")) },
            |_exe, _min, _skip, stop| {
                let started = started.clone();
                async move {
                    started.notify_one();
                    stop.cancelled().await;
                    RecoveryUpdate::Cancelled
                }
            },
        )
        .await
        .unwrap();
        killer.await.unwrap();
    }

    #[tokio::test(start_paused = true)]
    async fn service_loop_cancels_401_long_backoff_on_shutdown() {
        let recovery = RecoveryHooks::new();
        let shutdown = CancellationToken::new();
        let started = tokio::time::Instant::now();
        let attempts = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let attempts_counter = attempts.clone();
        let stop_handle = shutdown.clone();
        let loop_fut = run_service_recovery_loop(
            PathBuf::from("/usr/local/bin/okou-node"),
            recovery,
            &shutdown,
            move || {
                attempts_counter.fetch_add(1, std::sync::atomic::Ordering::AcqRel);
                async { Err(Failure::authority_rejected("401 unauthorized")) }
            },
            |_, _, _, _| async { panic!("401 before threshold must not check manifest") },
        );
        tokio::pin!(loop_fut);

        // Must still be sleeping after 10 minutes (< MIN_AUTH_BACKOFF = 15 min).
        tokio::select! {
            _ = &mut loop_fut => panic!("exited before shutdown"),
            () = tokio::time::sleep(Duration::from_secs(600)) => {}
        }
        assert_eq!(attempts.load(std::sync::atomic::Ordering::Acquire), 1);

        // Cancelling shutdown wakes long backoff immediately.
        stop_handle.cancel();
        loop_fut.await.unwrap();
        assert_eq!(
            tokio::time::Instant::now().saturating_duration_since(started),
            Duration::from_secs(600)
        );
    }
}
