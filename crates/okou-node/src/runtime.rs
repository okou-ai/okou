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
use crate::node::NODE_TUNNEL_CAPABILITY;
use crate::node::bridge::{BridgeConfig, LocalBridge};
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind};
use crate::node::iroh::NODE_TUNNEL_V3_CAPABILITY;
use crate::node::iroh::endpoint::{
    IrohEndpointConfig, apply_relay_urls, build_endpoint, endpoint_direct_addrs,
    ordered_host_relay_urls, wait_home_relay_disconnected, wait_relay_online,
};
use crate::node::iroh::identity::{
    IrohIdentity, IrohTransportRegistration, SignedBridgeDescriptor,
};
use crate::node::iroh::server::spawn_server;
use crate::node::ticket::{TicketKeys, now_unix};
use crate::node::wake::WakeDispatcher;

const SHUTDOWN_DRAIN: Duration = Duration::from_secs(1);
/// Lets cancelled exec streams finish SIGTERM → SIGKILL before the process exits.
const EXEC_TERMINATION_GRACE: Duration = Duration::from_millis(2500);

/// Runtime configuration for Okou Tunnel v3 (`iroh` QUIC + local `127.0.0.1` bridge).
///
/// Disabled by default (`enabled = false`); opt in via `--enable-tunnel-v3` or `OKOU_TUNNEL_V3=1`.
#[derive(Debug, Clone)]
pub struct NodeIrohOptions {
    pub enabled: bool,
    pub relay_urls: Vec<String>,
    pub relay_only: bool,
    pub bridge_origins: Vec<String>,
    pub enable_bridge: bool,
}

impl NodeIrohOptions {
    /// Returns whether `OKOU_TUNNEL_V3` opts this process into Tunnel v3.
    pub fn env_enabled() -> bool {
        std::env::var("OKOU_TUNNEL_V3")
            .ok()
            .is_some_and(|raw| matches!(raw.trim().to_ascii_lowercase().as_str(), "1" | "true"))
    }
}

impl Default for NodeIrohOptions {
    fn default() -> Self {
        Self {
            enabled: false,
            relay_urls: Vec::new(),
            relay_only: false,
            bridge_origins: Vec::new(),
            enable_bridge: true,
        }
    }
}

pub struct NodeRuntimeOptions {
    pub config_path: PathBuf,
    pub shareable: bool,
    pub api_url: String,
    pub token_manager: Arc<TokenManager>,
    pub installation_id: String,
    pub host_name: String,
    pub home_dir: PathBuf,
    pub iroh: NodeIrohOptions,
}

pub async fn run_node(
    options: NodeRuntimeOptions,
    shutdown: CancellationToken,
) -> Result<(), String> {
    run_node_service(options, shutdown, None).await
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
        keys: ticket_keys.clone(),
        directories: directories.clone(),
        node_id: None,
    });

    struct ActiveIrohRuntime {
        identity: IrohIdentity,
        endpoint_tx: tokio::sync::watch::Sender<iroh::Endpoint>,
        relay_urls: Arc<tokio::sync::Mutex<Vec<String>>>,
        server: Arc<tokio::sync::Mutex<Option<crate::node::iroh::server::IrohServerHandle>>>,
        bridge: Option<LocalBridge>,
        relay_only: bool,
        shutdown: CancellationToken,
    }

    impl ActiveIrohRuntime {
        fn current_endpoint(&self) -> iroh::Endpoint {
            self.endpoint_tx.borrow().clone()
        }

        async fn shutdown(self) {
            self.shutdown.cancel();
            let endpoint = self.endpoint_tx.borrow().clone();
            if let Some(bridge) = self.bridge {
                bridge.shutdown().await;
            }
            if let Some(server) = self.server.lock().await.take() {
                server.shutdown().await;
            }
            let _ = tokio::time::timeout(Duration::from_secs(2), endpoint.close()).await;
        }
    }

    let mut iroh_runtime = if options.iroh.enabled {
        let iroh_relay_urls = resolve_iroh_relay_urls(&options.iroh.relay_urls);
        let iroh_identity_path = options
            .config_path
            .parent()
            .unwrap_or_else(|| Path::new("."))
            .join("iroh-identity.key");
        let iroh_identity = IrohIdentity::load_or_create(&iroh_identity_path)
            .map_err(|err| format!("Failed to initialize iroh identity: {err}"))?;
        node.update_state(|state| state.endpoint_id = Some(iroh_identity.endpoint_id_hex()));

        let iroh_endpoint = build_endpoint(
            &iroh_identity,
            &IrohEndpointConfig {
                relay_urls: iroh_relay_urls.clone(),
                relay_auth_token: None,
                relay_only: options.iroh.relay_only,
                bind_addr: None,
                accept_inbound: true,
            },
        )
        .await
        .map_err(|err| format!("Failed to start iroh endpoint: {err}"))?;

        let iroh_shutdown = shutdown.child_token();
        let iroh_server = spawn_server(iroh_endpoint.clone(), node.clone(), iroh_shutdown.clone());

        let local_bridge = if options.iroh.enable_bridge {
            let bridge_cfg = BridgeConfig {
                extra_allowed_origins: options.iroh.bridge_origins.clone(),
                ..Default::default()
            };
            match LocalBridge::start(
                iroh_identity.clone(),
                iroh_endpoint.clone(),
                ticket_keys,
                bridge_cfg,
                iroh_shutdown.clone(),
            )
            .await
            {
                Ok(bridge) => Some(bridge),
                Err(err) => {
                    // Fail closed: never silently degrade a V3 host without its local bridge.
                    iroh_shutdown.cancel();
                    iroh_server.shutdown().await;
                    iroh_endpoint.close().await;
                    node.shutdown();
                    return Err(format!(
                        "Failed to start local 127.0.0.1 Tunnel v3 bridge: {err}"
                    ));
                }
            }
        } else {
            None
        };

        let (endpoint_tx, _) = tokio::sync::watch::channel(iroh_endpoint);
        Some(ActiveIrohRuntime {
            identity: iroh_identity,
            endpoint_tx,
            relay_urls: Arc::new(tokio::sync::Mutex::new(iroh_relay_urls)),
            server: Arc::new(tokio::sync::Mutex::new(Some(iroh_server))),
            bridge: local_bridge,
            relay_only: options.iroh.relay_only,
            shutdown: iroh_shutdown,
        })
    } else {
        None
    };

    let mut capabilities = supported_capabilities();
    if iroh_runtime.is_some() {
        capabilities.push(NODE_TUNNEL_V3_CAPABILITY.to_string());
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
    if options.shareable {
        capabilities.push("node.team.v1".to_string());
        capabilities.push("node.webrtc.managed.v1".to_string());
    }
    let os_version = os_version_string();
    #[cfg(not(target_os = "macos"))]
    let permissions = HostPermissions {
        accessibility: false,
        screen_recording: false,
    };

    #[cfg(target_os = "macos")]
    let permissions = {
        if let Err(error) = crate::doctor::mac::register_host().await {
            tracing::warn!(%error, "Cannot register Okou Node.app with Launch Services");
        }
        refresh_screen(&node, &mut capabilities).await
    };
    let diagnostics = match crate::doctor::listen(&options.config_path, node.clone()) {
        Ok(task) => Some(tokio_util::task::AbortOnDropHandle::new(task)),
        Err(err) => {
            tracing::warn!(%err, "Service diagnostics unavailable");
            None
        }
    };

    let registration = register_with_retry(
        &api,
        || {
            let iroh_transport = iroh_runtime.as_ref().map(|rt| {
                let bridge_desc = rt.bridge.as_ref().map(LocalBridge::signed_descriptor);
                let ep = rt.current_endpoint();
                let relays = rt
                    .relay_urls
                    .try_lock()
                    .map(|guard| guard.clone())
                    .unwrap_or_default();
                build_iroh_registration(
                    &rt.identity,
                    &options.installation_id,
                    &ep,
                    &relays,
                    bridge_desc,
                )
            });
            HostRegisterBody {
                installation_id: options.installation_id.clone(),
                liveness_mode: "presence",
                presence_only: true,
                host_name: options.host_name.clone(),
                app_version: NODE_VERSION.to_string(),
                os_version: os_version.clone(),
                supported_capabilities: capabilities.clone(),
                permissions: permissions.clone(),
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
            if let Some(rt) = iroh_runtime {
                rt.shutdown().await;
            }
            node.shutdown();
            return Err(err);
        }
    };
    let Some(registration) = registration else {
        if let Some(rt) = iroh_runtime {
            rt.shutdown().await;
        }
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

    if !registration.rendezvous {
        node.shutdown();
        let _ = api.stop_host(&host_id, generation).await;
        return Err("Registration did not enable Node rendezvous".into());
    }
    if let Some(rt) = iroh_runtime.as_mut()
        && !registration.iroh_relays.is_empty()
    {
        let endpoint = rt.current_endpoint();
        match apply_relay_urls(
            &endpoint,
            &registration.iroh_relays,
            registration.iroh_relay_token.as_deref(),
        )
        .await
        {
            Ok(applied) => {
                let updated_relays = {
                    let mut relays = rt.relay_urls.lock().await;
                    let mut changed = false;
                    for relay in applied {
                        if !relays.contains(&relay) {
                            relays.push(relay);
                            changed = true;
                        }
                    }
                    changed.then(|| relays.clone())
                };
                if let Some(relays) = updated_relays {
                    let _ = wait_relay_online(&endpoint, Duration::from_secs(3)).await;
                    let bridge_desc = rt.bridge.as_ref().map(LocalBridge::signed_descriptor);
                    let updated_transport = build_iroh_registration(
                        &rt.identity,
                        &options.installation_id,
                        &endpoint,
                        &relays,
                        bridge_desc,
                    );
                    let mut state_caps = capabilities.clone();
                    state_caps.push("node.rendezvous.v1".into());
                    let state_body = HostRuntimeBody {
                        installation_id: options.installation_id.clone(),
                        connection_generation: generation,
                        host_name: options.host_name.clone(),
                        app_version: node.node_version(),
                        os_version: os_version.clone(),
                        supported_capabilities: state_caps,
                        permissions: permissions.clone(),
                        iroh_transport: Some(updated_transport),
                    };
                    if let Err(err) = api.publish_state(&host_id, &state_body).await {
                        tracing::warn!(
                            error = %err,
                            "Failed to publish API-delivered iroh relay state immediately"
                        );
                    }
                }
            }
            Err(err) => {
                tracing::warn!(
                    error = %err,
                    "Ignoring invalid API-delivered iroh relay URLs"
                );
            }
        }
    }
    if shutdown.is_cancelled() {
        if let Some(rt) = iroh_runtime {
            rt.shutdown().await;
        }
        node.shutdown();
        let _ = api.stop_host(&host_id, generation).await;
        return Ok(());
    }

    // A request lives only as long as this registration. Foreground nodes
    // have no service manager to restart them and never advertise updates.
    let update_requested = Arc::new(tokio::sync::Notify::new());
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

    let mut bridge_rx = iroh_runtime
        .as_ref()
        .and_then(|rt| rt.bridge.as_ref().map(LocalBridge::subscribe_descriptor));
    let relay_recovery_task = iroh_runtime.as_ref().map(|rt| {
        let api = api.clone();
        let node = node.clone();
        let host_id = host_id.clone();
        let installation_id = options.installation_id.clone();
        let host_name = options.host_name.clone();
        let os_version = os_version.clone();
        let capabilities = capabilities.clone();
        let permissions = permissions.clone();
        let cancel = runtime_cancel.clone();
        let fatal = fatal_tx.clone();
        let identity = rt.identity.clone();
        let endpoint_tx = rt.endpoint_tx.clone();
        let mut endpoint_rx = rt.endpoint_tx.subscribe();
        let relay_urls = rt.relay_urls.clone();
        let server_slot = rt.server.clone();
        let bridge_ep_tx = rt.bridge.as_ref().map(LocalBridge::endpoint_updater);
        let bridge_desc_rx = rt.bridge.as_ref().map(LocalBridge::subscribe_descriptor);
        let relay_only = rt.relay_only;
        let iroh_shutdown = rt.shutdown.clone();

        tokio::spawn(async move {
            let mut backoff_secs = 2u64;
            loop {
                let current_ep = endpoint_rx.borrow().clone();
                let failure = tokio::select! {
                    _ = cancel.cancelled() => break,
                    reason = wait_home_relay_disconnected(&current_ep, Duration::from_secs(2)) => reason,
                };
                let Some(reason) = failure else {
                    if tokio::select! {
                        _ = cancel.cancelled() => true,
                        changed = endpoint_rx.changed() => changed.is_err(),
                    } {
                        break;
                    }
                    continue;
                };
                tracing::warn!(
                    reason = %reason,
                    "Host iroh home relay disconnected and failed to reconnect; refreshing relay token from API"
                );
                let mut state_caps = capabilities.clone();
                state_caps.push("node.rendezvous.v1".into());
                let current_relays = relay_urls.lock().await.clone();
                let bridge_desc = bridge_desc_rx.as_ref().map(|rx| rx.borrow().clone());
                let refresh_body = HostRuntimeBody {
                    installation_id: installation_id.clone(),
                    connection_generation: generation,
                    host_name: host_name.clone(),
                    app_version: node.node_version(),
                    os_version: os_version.clone(),
                    supported_capabilities: state_caps.clone(),
                    permissions: permissions.clone(),
                    iroh_transport: Some(build_iroh_registration(
                        &identity,
                        &installation_id,
                        &current_ep,
                        &current_relays,
                        bridge_desc.clone(),
                    )),
                };
                let refreshed = match api.publish_state(&host_id, &refresh_body).await {
                    Ok(resp) => resp,
                    Err(err) if is_fatal_authority(&err) => {
                        *fatal.lock().await = Some(err.to_string());
                        cancel.cancel();
                        break;
                    }
                    Err(err) => {
                        tracing::warn!(
                            error = %err,
                            backoff_secs,
                            "Failed fetching fresh iroh relay token from API; retrying"
                        );
                        tokio::select! {
                            _ = cancel.cancelled() => break,
                            _ = tokio::time::sleep(Duration::from_secs(backoff_secs)) => {}
                        }
                        backoff_secs = (backoff_secs * 2).min(30);
                        continue;
                    }
                };
                let next_relays = if refreshed.iroh_relays.is_empty() {
                    current_relays
                } else {
                    refreshed.iroh_relays
                };
                if next_relays.is_empty() {
                    tokio::select! {
                        _ = cancel.cancelled() => break,
                        _ = tokio::time::sleep(Duration::from_secs(backoff_secs)) => {}
                    }
                    backoff_secs = (backoff_secs * 2).min(30);
                    continue;
                }
                // Upstream `iroh 1.7.0` keeps an inactive `ActiveRelayActor` (with the old
                // token) alive for 60 s after `remove_relay`, so `insert_relay` reuses the
                // expired token. Rebinding `Endpoint` with the same `IrohIdentity` preserves
                // the host's `EndpointId` and reconnects immediately with the fresh token.
                let new_ep = match build_endpoint(
                    &identity,
                    &IrohEndpointConfig {
                        relay_urls: next_relays.clone(),
                        relay_auth_token: refreshed.iroh_relay_token.clone(),
                        relay_only,
                        bind_addr: None,
                        accept_inbound: true,
                    },
                )
                .await
                {
                    Ok(ep) => ep,
                    Err(err) => {
                        tracing::warn!(
                            error = %err,
                            backoff_secs,
                            "Failed rebuilding iroh endpoint with refreshed relay token"
                        );
                        tokio::select! {
                            _ = cancel.cancelled() => break,
                            _ = tokio::time::sleep(Duration::from_secs(backoff_secs)) => {}
                        }
                        backoff_secs = (backoff_secs * 2).min(30);
                        continue;
                    }
                };
                let new_server = spawn_server(new_ep.clone(), node.clone(), iroh_shutdown.clone());
                let old_server = server_slot.lock().await.replace(new_server);
                endpoint_tx.send_replace(new_ep.clone());
                if let Some(bridge_tx) = &bridge_ep_tx {
                    bridge_tx.send_replace(new_ep.clone());
                }
                *relay_urls.lock().await = next_relays.clone();
                if let Some(old_server) = old_server {
                    old_server.shutdown().await;
                }
                let _ = tokio::time::timeout(Duration::from_secs(2), current_ep.close()).await;

                if wait_relay_online(&new_ep, Duration::from_secs(5)).await {
                    backoff_secs = 2;
                    tracing::info!("Host iroh endpoint reconnected to relay with fresh token");
                    let updated_body = HostRuntimeBody {
                        installation_id: installation_id.clone(),
                        connection_generation: generation,
                        host_name: host_name.clone(),
                        app_version: node.node_version(),
                        os_version: os_version.clone(),
                        supported_capabilities: state_caps,
                        permissions: permissions.clone(),
                        iroh_transport: Some(build_iroh_registration(
                            &identity,
                            &installation_id,
                            &new_ep,
                            &next_relays,
                            bridge_desc,
                        )),
                    };
                    if let Err(err) = api.publish_state(&host_id, &updated_body).await {
                        tracing::warn!(
                            error = %err,
                            "Failed publishing refreshed iroh endpoint state"
                        );
                    }
                } else {
                    tracing::warn!(
                        backoff_secs,
                        "Rebound iroh endpoint did not come online within 5 s"
                    );
                    tokio::select! {
                        _ = cancel.cancelled() => break,
                        _ = tokio::time::sleep(Duration::from_secs(backoff_secs)) => {}
                    }
                    backoff_secs = (backoff_secs * 2).min(30);
                }
            }
        })
    });
    let state_task = if cfg!(target_os = "macos") || bridge_rx.is_some() {
        let api = api.clone();
        let node = node.clone();
        let host_id = host_id.clone();
        let installation_id = options.installation_id.clone();
        let host_name = options.host_name.clone();
        let os_version = os_version.clone();
        let capabilities = capabilities.clone();
        let permissions = permissions.clone();
        let cancel = runtime_cancel.clone();
        let fatal = fatal_tx.clone();
        let iroh_state = iroh_runtime.as_ref().map(|rt| {
            (
                rt.identity.clone(),
                rt.endpoint_tx.subscribe(),
                rt.relay_urls.clone(),
            )
        });
        Some(tokio::spawn(async move {
            let mut interval = tokio::time::interval(Duration::from_secs(15));
            let mut initial = capabilities.clone();
            initial.push("node.rendezvous.v1".into());
            let mut published = (initial, permissions);
            loop {
                let bridge_rotated = tokio::select! {
                    _ = cancel.cancelled() => break,
                    res = async {
                        match &mut bridge_rx {
                            Some(rx) => rx.changed().await.is_ok(),
                            None => std::future::pending().await,
                        }
                    } => res,
                    _ = interval.tick() => false,
                };
                #[cfg(target_os = "macos")]
                let (caps, perms) = {
                    let mut caps = capabilities.clone();
                    let perms = refresh_screen(&node, &mut caps).await;
                    caps.push("node.rendezvous.v1".into());
                    if !bridge_rotated && published.0 == caps && published.1 == perms {
                        continue;
                    }
                    (caps, perms)
                };
                #[cfg(not(target_os = "macos"))]
                let (caps, perms) = {
                    if !bridge_rotated {
                        continue;
                    }
                    let mut caps = capabilities.clone();
                    caps.push("node.rendezvous.v1".into());
                    (caps, published.1.clone())
                };
                let bridge_desc = bridge_rx.as_ref().map(|rx| rx.borrow().clone());
                let iroh_transport = match &iroh_state {
                    Some((id, ep_rx, relays)) => {
                        let ep = ep_rx.borrow().clone();
                        let relay_list = relays.lock().await.clone();
                        Some(build_iroh_registration(
                            id,
                            &installation_id,
                            &ep,
                            &relay_list,
                            bridge_desc,
                        ))
                    }
                    None => None,
                };
                let body = HostRuntimeBody {
                    installation_id: installation_id.clone(),
                    connection_generation: generation,
                    host_name: host_name.clone(),
                    app_version: node.node_version(),
                    os_version: os_version.clone(),
                    supported_capabilities: caps,
                    permissions: perms,
                    iroh_transport,
                };
                match api.publish_state(&host_id, &body).await {
                    Ok(_) => published = (body.supported_capabilities, body.permissions),
                    Err(err) if is_fatal_authority(&err) => {
                        *fatal.lock().await = Some(err.to_string());
                        cancel.cancel();
                        break;
                    }
                    Err(err) => tracing::warn!(error = %err, "Publishing host state failed"),
                }
            }
        }))
    } else {
        None
    };

    // A generation uses one control transport for both wakes and revocation.
    let mut wakes = WakeDispatcher::new(node.clone(), options.shareable);
    {
        let serve = async {
            let mut delay = 1;
            loop {
                match api.rendezvous(&host_id, generation).await {
                    Ok(credentials) => {
                        let mut connection =
                            crate::node::rendezvous::Connection::start(credentials);
                        loop {
                            match connection.next(&node, &mut wakes, true).await {
                                "ready" => {
                                    delay = 1;
                                    let _ = running.set_connected(true);
                                }
                                "updateRequested" => update_requested.notify_one(),
                                "disconnected" => {
                                    let _ = running.set_connected(false);
                                    break;
                                }
                                _ => {}
                            }
                        }
                    }
                    Err(err) if is_fatal_authority(&err) => {
                        *fatal_tx.lock().await = Some(err.to_string());
                        break;
                    }
                    Err(_) => {}
                }
                tokio::time::sleep(Duration::from_secs(delay)).await;
                delay = (delay * 2).min(30);
            }
        };
        tokio::select! {
            () = runtime_cancel.cancelled() => {},
            () = serve => {},
        }
        let _ = running.set_connected(false);
    }

    drop(diagnostics);
    runtime_cancel.cancel();
    if let Some(updates) = updates {
        let _ = updates.await;
    }
    // Graceful shutdown: drain active sessions, stop active pipes, and report host stop.
    node.send_goaway("shutdown");
    if node.has_active_sessions() {
        let deadline = tokio::time::Instant::now() + SHUTDOWN_DRAIN;
        while node.has_active_sessions() && tokio::time::Instant::now() < deadline {
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
    }
    node.shutdown();
    if let Some(rt) = iroh_runtime {
        rt.shutdown().await;
    }
    wakes.drain_and_abort(EXEC_TERMINATION_GRACE).await;
    if let Some(state_task) = state_task {
        let _ = state_task.await;
    }
    if let Some(recovery_task) = relay_recovery_task {
        let _ = recovery_task.await;
    }

    if let Err(err) = api.stop_host(&host_id, generation).await {
        tracing::warn!(error = %err, "Failed to report host stop");
    }

    if let Some(fatal) = fatal_tx.lock().await.take() {
        return Err(fatal);
    }
    Ok(())
}

#[cfg(target_os = "macos")]
async fn refresh_screen(node: &NodeContext, capabilities: &mut Vec<String>) -> HostPermissions {
    let state = crate::doctor::mac::screen().await.unwrap_or_default();
    state.update(&node.native_screen);
    capabilities.retain(|key| key != "node.screen.v2");
    if state.available() {
        capabilities.push("node.screen.v2".into());
    }
    HostPermissions {
        accessibility: state.accessibility,
        screen_recording: state.recording,
    }
}

pub fn supported_capabilities() -> Vec<String> {
    vec![
        NODE_TUNNEL_CAPABILITY.to_string(),
        "node.webrtc.v1".to_string(),
        "node.webrtc.trickle.v1".to_string(),
        "node.delegate.v1".to_string(),
        "node.terminal.v1".to_string(),
        "node.resources.v1".to_string(),
        "node.service.v1".to_string(),
    ]
}

async fn register_with_retry(
    api: &ApiClient,
    mut build_body: impl FnMut() -> HostRegisterBody,
    shutdown: &CancellationToken,
    service: Option<&std::path::Path>,
) -> Result<Option<HostRegisterResponse>, String> {
    let mut attempt: u32 = 0;
    loop {
        if shutdown.is_cancelled() {
            return Ok(None);
        }
        let body = build_body();
        match api.register_host(&body).await {
            Ok(resp) => return Ok(Some(resp)),
            Err(err) if is_fatal_authority(&err) => {
                if let (
                    Some(exe),
                    ApiError::UpgradeRequired {
                        minimum_supported_version,
                    },
                ) = (service, &err)
                    && let Err(error) =
                        crate::update::required(exe, minimum_supported_version).await
                {
                    tracing::warn!(%error, "Required node update failed");
                }
                return Err(err.to_string());
            }
            Err(err) => {
                attempt = attempt.saturating_add(1);
                let delay_secs = (2u64.saturating_pow(attempt.saturating_sub(1).min(5))).min(60);
                tracing::warn!(attempt, delay_secs, error = %err, "Host registration failed; retrying");
                tokio::select! {
                    _ = shutdown.cancelled() => return Ok(None),
                    _ = tokio::time::sleep(Duration::from_secs(delay_secs)) => {}
                }
            }
        }
    }
}

pub(crate) fn resolve_iroh_relay_urls(cli_urls: &[String]) -> Vec<String> {
    cli_urls.to_vec()
}

pub(crate) fn build_iroh_registration(
    identity: &IrohIdentity,
    installation_id: &str,
    endpoint: &iroh::Endpoint,
    relay_urls: &[String],
    local_bridge: Option<SignedBridgeDescriptor>,
) -> IrohTransportRegistration {
    let proof_timestamp = now_unix();
    let endpoint_proof = identity.sign_endpoint_proof(installation_id, proof_timestamp);
    IrohTransportRegistration {
        endpoint_id: identity.endpoint_id_hex(),
        endpoint_proof,
        proof_timestamp,
        relay_urls: ordered_host_relay_urls(endpoint, relay_urls),
        direct_addrs: endpoint_direct_addrs(endpoint),
        local_bridge,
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
