use std::path::{Path, PathBuf};
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};
use std::time::Duration;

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
use crate::node::iroh::identity::{
    IrohTransportRegistration as Transport, LEGACY_IDENTITY_FILE_NAME, remove_legacy_file,
};
use crate::node::ticket::TicketKeys;
use crate::node::v3_presence;

mod presence;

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
    let running = RunningNode::acquire(&options.config_path, instance, &identity)
        .map_err(|err| format!("Cannot start node: {err}"))?;
    let api = ApiClient::with_token_manager(&options.api_url, options.token_manager.clone())
        .map_err(|err| err.to_string())?;

    let directories = Arc::new(DirectoryBrowser::new(options.home_dir.clone()));

    let ticket_keys = TicketKeys::from_api(&options.api_url);
    let node = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: ticket_keys,
        directories,
        node_id: None,
    });

    let legacy_identity_path = options
        .config_path
        .parent()
        .unwrap_or_else(|| Path::new("."))
        .join(LEGACY_IDENTITY_FILE_NAME);
    remove_legacy_file(&legacy_identity_path);
    let iroh_runtime = IrohHost::start(node.clone(), shutdown.child_token()).await?;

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
    if installed && crate::node::agent_tools::tools().is_some() {
        capabilities.push("node.agent.v1".into());
        capabilities.push("node.agent.catalog.v1".into());
    }
    if let Some(exe) = &service
        && crate::update::supports_remote_update(&options.config_path, exe)
    {
        capabilities.push("node.update.v1".into());
    }
    #[cfg(target_os = "linux")]
    if crate::node::screen::greeter_socket().is_some() || crate::doctor::linux::session().is_some()
    {
        node.native_screen.send_replace(true);
        capabilities.push("node.screen.v2".to_string());
    }
    let os_version = os_version_string();
    let permissions = HostPermissions {
        accessibility: false,
        screen_recording: false,
    };
    let (local, latest) = tokio::sync::watch::channel((capabilities, permissions));
    #[cfg(not(target_os = "macos"))]
    drop(local);
    #[cfg(target_os = "macos")]
    let _monitor = {
        if let Err(error) = crate::doctor::mac::register_host().await {
            tracing::warn!(%error, "Cannot register Okou Node.app with Launch Services");
        }
        match crate::doctor::mac::watch_screen().await {
            Ok(observer) => {
                let (checks, requests) = tokio::sync::mpsc::channel(1);
                let monitor = tokio_util::task::AbortOnDropHandle::new(tokio::spawn(
                    monitor_screen(node.clone(), local, observer, requests),
                ));
                // Subscribe before sampling and include the first result in registration.
                if let Err(error) = crate::doctor::mac::recheck(&checks).await {
                    tracing::warn!(%error, "Initial screen check failed");
                }
                let _ = node.screen_check.set(checks);
                Some(monitor)
            }
            Err(error) => {
                tracing::warn!(%error, "Cannot watch macOS permissions, disabling remote desktop");
                None
            }
        }
    };
    #[cfg(any(target_os = "linux", target_os = "macos"))]
    let _diagnostics = match crate::doctor::listen(&options.config_path, node.clone()) {
        Ok(task) => Some(tokio_util::task::AbortOnDropHandle::new(task)),
        Err(err) => {
            tracing::warn!(%err, "Service diagnostics unavailable");
            None
        }
    };

    let device = Device {
        api,
        node: node.clone(),
        options,
        os_version,
        service,
        running,
        authority_loss: AuthorityLoss::default(),
    };
    let result = host_runtime::run(
        &device,
        Endpoint::Device(Box::new(iroh_runtime)),
        &device.options.installation_id,
        latest,
        &shutdown,
    )
    .await;
    node.shutdown();
    device.authority_loss.finish(result, &shutdown).await
}

// Presence, state publication and withdrawal can each discover a rejection.
// Keep it for this registration even when another task ends the host first.
#[derive(Default)]
struct AuthorityLoss {
    confirmed: AtomicBool,
    access_conflict: AtomicBool,
    withdrawn: AtomicBool,
}

impl AuthorityLoss {
    fn record(&self, node: &NodeContext) {
        if !self.confirmed.swap(true, Ordering::Relaxed) {
            tracing::warn!("Device authority lost, retiring this registration");
            node.revoke_all();
        }
    }

    fn access_conflict(&self, node: &NodeContext) {
        self.access_conflict.store(true, Ordering::Relaxed);
        node.revoke_all();
    }

    fn withdrawal(&self, node: &NodeContext, result: Result<(), ApiError>) {
        match result {
            Ok(()) => self.withdrawn.store(true, Ordering::Relaxed),
            Err(ApiError::Unauthorized | ApiError::Forbidden | ApiError::ConnectionInvalid) => {
                self.record(node);
            }
            Err(err) => tracing::warn!(error = %err, "Failed to report host stop"),
        }
    }

    async fn finish(
        &self,
        result: Result<(), String>,
        shutdown: &CancellationToken,
    ) -> Result<(), String> {
        // v3-access also returns HOST_CONNECTION_INVALID below the minimum
        // version. Only the current endpoint can successfully unregister.
        // A confirmed denial from another task always takes precedence.
        let unresolved =
            self.access_conflict.load(Ordering::Relaxed) && !self.withdrawn.load(Ordering::Relaxed);
        if !self.confirmed.load(Ordering::Relaxed) && !unresolved {
            return result;
        }
        // Exiting would let the service manager register over the new owner.
        shutdown.cancelled().await;
        Ok(())
    }
}

struct Device {
    authority_loss: AuthorityLoss,
    api: ApiClient,
    node: Arc<NodeContext>,
    options: NodeRuntimeOptions,
    os_version: String,
    service: Option<PathBuf>,
    running: RunningNode,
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

impl Host for Device {
    type Grant = DeviceGrant;
    type State = (Vec<String>, HostPermissions);
    type Error = String;

    async fn register(
        &self,
        transport: &Transport,
        state: &Self::State,
    ) -> Result<Registration<DeviceGrant>, String> {
        let body = HostRegisterBody {
            installation_id: self.options.installation_id.clone(),
            host_name: self.options.host_name.clone(),
            app_version: NODE_VERSION.to_string(),
            os_version: self.os_version.clone(),
            supported_capabilities: state.0.clone(),
            permissions: state.1.clone(),
            // The previous serving API requires this flag to echo the endpoint.
            iroh_transport: Some(Transport {
                endpoint_registration: true,
                ..transport.clone()
            }),
        };
        let registration = match self.api.register_host(&body).await {
            Ok(reply) => reply,
            Err(err) => {
                if let (
                    Some(exe),
                    ApiError::UpgradeRequired {
                        minimum_supported_version,
                    },
                ) = (self.service.as_deref(), &err)
                    && let Err(error) =
                        crate::update::required(exe, minimum_supported_version).await
                {
                    tracing::warn!(%error, "Required node update failed");
                }
                return Err(err.to_string());
            }
        };
        let connection_id = registration.connection_id;
        if registration.endpoint_id != transport.endpoint_id {
            return Err("Registration does not match the local endpoint".into());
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
    ) -> Result<Relays, String> {
        let body = HostRuntimeBody {
            connection_id: grant.connection_id.clone(),
            installation_id: self.options.installation_id.clone(),
            endpoint_id: grant.endpoint_id.clone(),
            host_name: self.options.host_name.clone(),
            app_version: self.node.node_version(),
            os_version: self.os_version.clone(),
            supported_capabilities: state.0.clone(),
            permissions: state.1.clone(),
            iroh_transport: Some(transport.clone()),
        };
        // An address change can reveal a replaced registration before the
        // next renewal. A rejected transport proof (403) is a separate error.
        let response = self.api.publish_state(&body).await.map_err(|err| {
            if matches!(err, ApiError::Unauthorized | ApiError::ConnectionInvalid) {
                self.authority_loss.record(&self.node);
            }
            err.to_string()
        })?;
        Ok(Relays {
            urls: response.iroh_relays,
            token: response.iroh_relay_token,
            timeout: Duration::from_secs(5),
        })
    }

    async fn presence(&self, grant: &DeviceGrant, stop: CancellationToken) -> Result<(), String> {
        let update_requested = Arc::new(tokio::sync::Notify::new());
        let updates = async {
            if let Some(exe) = &self.service
                && let Err(error) = crate::update::supervise(
                    exe.clone(),
                    self.options.config_path.clone(),
                    update_requested.clone(),
                )
                .await
            {
                tracing::warn!(%error, "Node updates unavailable");
            }
        };
        #[cfg(any(target_os = "macos", target_os = "linux"))]
        let mut show_chat_hint = true;
        let connected = |online| {
            let _ = self.running.set_connected(online);
            #[cfg(any(target_os = "macos", target_os = "linux"))]
            if self.service.is_none() && std::io::IsTerminal::is_terminal(&std::io::stdout()) {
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
        };
        let control = async |request: v3_presence::Request| {
            match request.route {
                "updateRequested" => update_requested.notify_one(),
                "v3-access" | "agent-catalog" => match self
                    .api
                    .v3_access(
                        &grant.connection_id,
                        &grant.endpoint_id,
                        request.route == "agent-catalog",
                    )
                    .await
                {
                    Ok(response) => {
                        let _ = request.reply.send(response);
                    }
                    Err(err) if is_fatal_authority(&err) => return Err(err),
                    Err(_) => {}
                },
                _ => {}
            }
            Ok(())
        };
        let serve = presence::run(
            &self.node,
            &self.authority_loss,
            &stop,
            || grant.presence_config(self.api.clone()),
            connected,
            control,
        );
        tokio::pin!(serve);
        tokio::select! {
            result = &mut serve => result,
            () = updates => serve.await,
        }
    }

    fn relay_error(&self, error: String) -> String {
        error
    }

    fn endpoint_error(&self) -> String {
        "Host endpoint stopped".into()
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

    async fn unregister(&self, grant: Option<&DeviceGrant>, _: Option<&String>) {
        let Some(grant) = grant else {
            return;
        };
        tokio::time::sleep(EXEC_TERMINATION_GRACE).await;
        let result = self
            .api
            .stop_host(&grant.connection_id, &grant.endpoint_id)
            .await;
        self.authority_loss.withdrawal(&self.node, result);
    }
}

#[cfg(target_os = "macos")]
async fn monitor_screen(
    node: Arc<NodeContext>,
    state: tokio::sync::watch::Sender<(Vec<String>, HostPermissions)>,
    mut observer: tokio::process::Child,
    mut requests: tokio::sync::mpsc::Receiver<crate::doctor::mac::ScreenRequest>,
) {
    use crate::doctor::mac::{self, Screen};
    use tokio::io::AsyncReadExt;
    let Some(mut stdout) = observer.stdout.take() else {
        return;
    };
    let publish = |screen: &Screen| {
        screen.update(&node.native_screen);
        state.send_if_modified(|(caps, permissions)| {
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

fn is_fatal_authority(err: &ApiError) -> bool {
    matches!(
        err,
        ApiError::Unauthorized
            | ApiError::Forbidden
            | ApiError::ConnectionInvalid
            | ApiError::UpgradeRequired { .. }
    )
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
}
