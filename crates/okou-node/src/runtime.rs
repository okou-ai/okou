use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use tokio_util::sync::CancellationToken;

use crate::api::{
    ApiClient, ApiError, HostPermissions, HostRegisterBody, HostRegisterResponse, HostRuntimeBody,
    TokenManager,
};
use crate::config::{NODE_VERSION, os_version_string};
use crate::directories::DirectoryBrowser;
use crate::instance::{Identity, Instance, RunningNode};
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind};
use crate::node::iroh::NODE_TUNNEL_V3_CAPABILITY;
use crate::node::iroh::host::{HostEvent, IrohHost};
use crate::node::ticket::TicketKeys;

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

    let identity_path = options
        .config_path
        .parent()
        .unwrap_or_else(|| Path::new("."))
        .join("iroh-identity.key");
    let mut iroh_runtime =
        IrohHost::start(&identity_path, node.clone(), shutdown.child_token()).await?;

    let mut capabilities = supported_capabilities();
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
    let (local, mut latest) = tokio::sync::watch::channel((capabilities, permissions));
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
    let diagnostics = match crate::doctor::listen(&options.config_path, node.clone()) {
        Ok(task) => Some(tokio_util::task::AbortOnDropHandle::new(task)),
        Err(err) => {
            tracing::warn!(%err, "Service diagnostics unavailable");
            None
        }
    };

    let mut observed = latest.borrow_and_update().clone();
    let mut published_transport = None;
    let registration = register_once(
        &api,
        async {
            let iroh_transport = Some(iroh_runtime.registration(&options.installation_id).await);
            published_transport.clone_from(&iroh_transport);
            observed = latest.borrow_and_update().clone();
            HostRegisterBody {
                installation_id: options.installation_id.clone(),
                host_name: options.host_name.clone(),
                app_version: NODE_VERSION.to_string(),
                os_version: os_version.clone(),
                supported_capabilities: observed.0.clone(),
                permissions: observed.1.clone(),
                iroh_transport,
            }
        },
        &shutdown,
        service.as_deref(),
    )
    .await;
    let registration = match registration {
        Ok(registration) => registration,
        Err(err) => {
            iroh_runtime.shutdown().await;
            node.shutdown();
            return Err(err);
        }
    };
    let Some(registration) = registration else {
        iroh_runtime.shutdown().await;
        node.shutdown();
        return Ok(());
    };

    let host_id = registration.host_id.clone();
    node.update_state(|state| state.node_id = Some(host_id.clone()));
    let generation = registration.connection_generation;

    tracing::info!(
        host_id = %host_id,
        generation,
        host_name = %options.host_name,
        "okou-node registered"
    );

    let fatal_tx = Arc::new(tokio::sync::Mutex::new(Option::<String>::None));
    let runtime_cancel = shutdown.child_token();

    let channel = registration.v3_channel;
    if channel.is_empty() {
        iroh_runtime.shutdown().await;
        node.shutdown();
        let _ = api.stop_host(&host_id, generation).await;
        return Err("Registration returned an empty V3 presence channel".into());
    };
    let (ready, mut readiness) = tokio::sync::watch::channel(false);
    let update_requested = Arc::new(tokio::sync::Notify::new());
    let _presence = {
        let update_requested = update_requested.clone();
        let (client, mut requests, subscription) = crate::node::v3_presence::Client::start(channel);
        node.set_v3(client);
        let api = api.clone();
        let host = host_id.clone();
        let cancel = runtime_cancel.clone();
        let fatal = fatal_tx.clone();
        let ctx = node.clone();
        let api_task = tokio_util::task::AbortOnDropHandle::new(tokio::spawn(async move {
            while let Some(request) = requests.recv().await {
                match request.route {
                    "updateRequested" => update_requested.notify_one(),
                    "v3Ready" => {
                        ready.send_replace(true);
                    }
                    "v3Offline" => {
                        ready.send_replace(false);
                    }
                    _ => {
                        let checking = request.route == "v3-access";
                        if let Err(err) = api.v3_request(&host, generation, request).await
                            && checking
                            && is_fatal_authority(&err)
                        {
                            ctx.revoke_all();
                            *fatal.lock().await = Some(err.to_string());
                            cancel.cancel();
                            break;
                        }
                    }
                }
            }
        }));
        (subscription, api_task)
    };
    if let Err(err) = iroh_runtime
        .configure(
            &registration.iroh_relays,
            registration.iroh_relay_token,
            Duration::from_secs(3),
        )
        .await
    {
        tracing::warn!(error = %err, "Ignoring invalid API-delivered iroh relay URLs");
    }
    if shutdown.is_cancelled() {
        iroh_runtime.shutdown().await;
        node.shutdown();
        let _ = api.stop_host(&host_id, generation).await;
        return Ok(());
    }

    // A request lives only as long as this registration. Foreground nodes
    // have no service manager to restart them and never advertise updates.
    let updates = service.map(|exe| {
        let requests = update_requested.clone();
        let config = options.config_path.clone();
        let stop = runtime_cancel.clone();
        tokio::spawn(async move {
            tokio::select! {
                _ = stop.cancelled() => {}
                result = crate::update::supervise(exe, config, requests) => if let Err(error) = result {
                    tracing::warn!(%error, "Node updates unavailable");
                }
            }
        })
    });

    // Use a single writer for permission changes, address updates and token
    // refreshes so a slow request cannot overwrite a newer home relay.
    let publish = async {
        // Configured relays can change without iroh selecting a new home.
        let mut check_now = true;
        let mut unpublished = false;
        loop {
            let event = if std::mem::take(&mut check_now) {
                Some(HostEvent::AddressChanged)
            } else {
                tokio::select! {
                    Some(event) = iroh_runtime.next_event() => Some(event),
                    Ok(()) = latest.changed() => None,
                    () = tokio::time::sleep(Duration::from_secs(15)), if unpublished => None,
                    else => return,
                }
            };
            let transport = iroh_runtime.registration(&options.installation_id).await;
            let (caps, perms) = latest.borrow_and_update().clone();
            let permissions_changed = observed.0 != caps || observed.1 != perms;
            let same_addresses = published_transport.as_ref().is_some_and(|old| {
                old.relay_urls == transport.relay_urls && old.direct_addrs == transport.direct_addrs
            });
            unpublished = permissions_changed || !same_addresses;
            if !unpublished && !matches!(event, Some(HostEvent::RefreshCredentials)) {
                continue;
            }
            let body = HostRuntimeBody {
                installation_id: options.installation_id.clone(),
                connection_generation: generation,
                host_name: options.host_name.clone(),
                app_version: node.node_version(),
                os_version: os_version.clone(),
                supported_capabilities: caps,
                permissions: perms,
                iroh_transport: Some(transport),
            };
            match api.publish_state(&host_id, &body).await {
                Ok(response) => {
                    unpublished = false;
                    observed = (body.supported_capabilities, body.permissions);
                    published_transport = body.iroh_transport;
                    match iroh_runtime
                        .configure(
                            &response.iroh_relays,
                            response.iroh_relay_token,
                            Duration::from_secs(5),
                        )
                        .await
                    {
                        Ok(changed) => check_now = changed,
                        Err(err) => {
                            tracing::warn!(error = %err, "Failed applying iroh relay configuration")
                        }
                    }
                }
                Err(err) if is_fatal_authority(&err) => {
                    *fatal_tx.lock().await = Some(err.to_string());
                    return;
                }
                Err(err) => tracing::warn!(error = %err, "Publishing host state failed"),
            }
        }
    };

    tokio::select! {
        () = runtime_cancel.cancelled() => {}
        () = publish => {}
        () = async {
            while readiness.changed().await.is_ok() {
                let _ = running.set_connected(*readiness.borrow_and_update());
            }
        } => {}
    }
    let _ = running.set_connected(false);
    #[cfg(any(target_os = "linux", target_os = "macos"))]
    drop(diagnostics);
    runtime_cancel.cancel();
    if let Some(updates) = updates {
        let _ = updates.await;
    }
    // Graceful shutdown: drain tunnel sessions and report host stop.
    node.send_goaway("shutdown");
    if node.has_active_sessions() {
        let deadline = tokio::time::Instant::now() + SHUTDOWN_DRAIN;
        while node.has_active_sessions() && tokio::time::Instant::now() < deadline {
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
    }
    node.shutdown();
    iroh_runtime.shutdown().await;
    tokio::time::sleep(EXEC_TERMINATION_GRACE).await;

    if let Err(err) = api.stop_host(&host_id, generation).await {
        tracing::warn!(error = %err, "Failed to report host stop");
    }

    if let Some(fatal) = fatal_tx.lock().await.take() {
        return Err(fatal);
    }
    Ok(())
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
        "node.resources.v1".to_string(),
        "node.service.v1".to_string(),
        "node.team.v1".to_string(),
    ]
}

async fn register_once(
    api: &ApiClient,
    body: impl Future<Output = HostRegisterBody>,
    shutdown: &CancellationToken,
    service: Option<&std::path::Path>,
) -> Result<Option<HostRegisterResponse>, String> {
    // Discovery can wait on the kernel. Once registration starts we need
    // the response to retire the new generation on shutdown.
    let body = tokio::select! {
        biased;
        () = shutdown.cancelled() => return Ok(None),
        body = body => body,
    };
    match api.register_host(&body).await {
        Ok(resp) => Ok(Some(resp)),
        Err(err) if is_fatal_authority(&err) => {
            if let (
                Some(exe),
                ApiError::UpgradeRequired {
                    minimum_supported_version,
                },
            ) = (service, &err)
                && let Err(error) = crate::update::required(exe, minimum_supported_version).await
            {
                tracing::warn!(%error, "Required node update failed");
            }
            Err(err.to_string())
        }
        Err(err) => Err(err.to_string()),
    }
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

    #[tokio::test]
    async fn shutdown_during_address_discovery_skips_registration() {
        let server = httpmock::MockServer::start_async().await;
        let registration = server
            .mock_async(|when, then| {
                when.path("/api/computer-use/hosts/register");
                then.status(403);
            })
            .await;
        let token = TokenManager::static_token("test".into()).unwrap();
        let api = ApiClient::with_token_manager(server.base_url(), Arc::new(token)).unwrap();
        let shutdown = CancellationToken::new();
        let build = async {
            shutdown.cancelled().await;
            HostRegisterBody {
                installation_id: uuid::Uuid::new_v4().to_string(),
                host_name: "test".into(),
                app_version: NODE_VERSION.into(),
                os_version: "Linux".into(),
                supported_capabilities: supported_capabilities(),
                permissions: HostPermissions {
                    accessibility: false,
                    screen_recording: false,
                },
                iroh_transport: None,
            }
        };
        let mut start = std::pin::pin!(register_once(&api, build, &shutdown, None));
        assert!(futures_util::poll!(&mut start).is_pending());
        shutdown.cancel();
        let result = start.await;
        registration.assert_calls_async(0).await;
        assert!(result.unwrap().is_none());
    }
}
