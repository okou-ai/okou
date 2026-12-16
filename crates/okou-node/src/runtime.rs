use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use ably_subscriber::{Event as AblyEvent, SubscribeConfig};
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
};
use crate::node::iroh::identity::{
    IrohIdentity, IrohTransportRegistration, SignedBridgeDescriptor,
};
use crate::node::iroh::server::spawn_server;
use crate::node::ticket::{TicketKeys, now_unix};
use crate::node::wake::WakeDispatcher;

pub const ACCESS_REVOKED_EVENT: &str = "accessRevoked";
pub const PIPE_WAKE_EVENT: &str = "pipeWake";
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
    pub ably_host: Option<String>,
    pub ably_rest_host: Option<String>,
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
        endpoint: iroh::Endpoint,
        relay_urls: Vec<String>,
        server: crate::node::iroh::server::IrohServerHandle,
        bridge: Option<LocalBridge>,
        shutdown: CancellationToken,
    }

    impl ActiveIrohRuntime {
        async fn shutdown(self) {
            self.shutdown.cancel();
            if let Some(bridge) = self.bridge {
                bridge.shutdown().await;
            }
            self.server.shutdown().await;
            self.endpoint.close().await;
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

        Some(ActiveIrohRuntime {
            identity: iroh_identity,
            endpoint: iroh_endpoint,
            relay_urls: iroh_relay_urls,
            server: iroh_server,
            bridge: local_bridge,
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
                build_iroh_registration(
                    &rt.identity,
                    &options.installation_id,
                    &rt.endpoint,
                    &rt.relay_urls,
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
    let uses_presence = registration.liveness_mode.as_deref() == Some("presence");
    let channel_name = registration.command_notifications.channel_name.clone();

    tracing::info!(
        host_id = %host_id,
        generation,
        uses_presence,
        host_name = %options.host_name,
        "okou-node registered"
    );

    let fatal_tx = Arc::new(tokio::sync::Mutex::new(Option::<String>::None));
    let runtime_cancel = shutdown.child_token();

    if registration.rendezvous {
        capabilities.push("node.rendezvous.v1".to_string());
    }

    if let Some(rt) = iroh_runtime.as_mut()
        && !registration.iroh_relays.is_empty()
    {
        match apply_relay_urls(
            &rt.endpoint,
            &registration.iroh_relays,
            &registration.iroh_relays,
        )
        .await
        {
            Ok(applied) => {
                let mut changed = false;
                for relay in applied {
                    if !rt.relay_urls.contains(&relay) {
                        rt.relay_urls.push(relay);
                        changed = true;
                    }
                }
                if changed {
                    let _ =
                        tokio::time::timeout(Duration::from_secs(3), rt.endpoint.online()).await;
                    let bridge_desc = rt.bridge.as_ref().map(LocalBridge::signed_descriptor);
                    let updated_transport = build_iroh_registration(
                        &rt.identity,
                        &options.installation_id,
                        &rt.endpoint,
                        &rt.relay_urls,
                        bridge_desc,
                    );
                    let state_body = HostRuntimeBody {
                        installation_id: options.installation_id.clone(),
                        connection_generation: generation,
                        host_name: options.host_name.clone(),
                        app_version: node.node_version(),
                        os_version: os_version.clone(),
                        supported_capabilities: capabilities.clone(),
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
    // Retire legacy registration after pre-rendezvous APIs stop serving
    // and are excluded from production rollback.
    let mut ably_sub = if registration.rendezvous {
        None
    } else {
        let api_for_token = api.clone();
        let host_id_for_ably = host_id.clone();
        let mut config = SubscribeConfig::new(
            Box::new(move || {
                let api = api_for_token.clone();
                let host_id = host_id_for_ably.clone();
                Box::pin(async move {
                    api.fetch_realtime_token(&host_id, generation)
                        .await
                        .map_err(|err| Box::new(err) as ably_subscriber::BoxError)
                })
            }),
            channel_name.clone(),
        );
        config.enter_presence = uses_presence;
        config.report_presence_latency = uses_presence;
        config.host = options.ably_host.clone();
        config.rest_host = options.ably_rest_host.clone();

        match tokio::select! {
            _ = shutdown.cancelled() => None,
            res = ably_subscriber::subscribe(config) => Some(res),
        } {
            Some(Ok(sub)) => Some(sub),
            Some(Err(err)) => {
                tracing::warn!(error = %err, "Initial Ably connection failed; continuing with fallback heartbeat");
                None
            }
            None => None,
        }
    };

    if shutdown.is_cancelled() {
        if let Some(rt) = iroh_runtime {
            rt.shutdown().await;
        }
        node.shutdown();
        if let Some(sub) = ably_sub.take() {
            let _ = sub.close_and_wait().await;
        }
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

    // Optional heartbeat fallback when server is not in presence mode, or when
    // Ably failed to connect initially, or to republish rotated local bridge certificates.
    let use_heartbeat = !registration.rendezvous && (!uses_presence || ably_sub.is_none());
    let mut bridge_rx = iroh_runtime
        .as_ref()
        .and_then(|rt| rt.bridge.as_ref().map(LocalBridge::subscribe_descriptor));
    let heartbeat_handle = if use_heartbeat || cfg!(target_os = "macos") || bridge_rx.is_some() {
        let api_hb = api.clone();
        let node_hb = node.clone();
        let host_id_hb = host_id.clone();
        let installation_id_hb = options.installation_id.clone();
        let host_name_hb = options.host_name.clone();
        let os_version_hb = os_version.clone();
        let caps_hb = capabilities.clone();
        let perms_hb = permissions.clone();
        let cancel_hb = runtime_cancel.clone();
        let fatal_hb = fatal_tx.clone();
        let iroh_hb = iroh_runtime.as_ref().map(|rt| {
            (
                rt.identity.clone(),
                rt.endpoint.clone(),
                rt.relay_urls.clone(),
            )
        });
        Some(tokio::spawn(async move {
            let mut interval = tokio::time::interval(Duration::from_secs(15));
            #[cfg(target_os = "macos")]
            let mut published = (caps_hb.clone(), perms_hb.clone());
            loop {
                let bridge_rotated = tokio::select! {
                    _ = cancel_hb.cancelled() => break,
                    res = async {
                        match &mut bridge_rx {
                            Some(rx) => rx.changed().await.is_ok(),
                            None => std::future::pending().await,
                        }
                    } => res,
                    _ = interval.tick() => false,
                };
                #[cfg(target_os = "macos")]
                let (caps_hb, perms_hb) = {
                    let mut caps = caps_hb.clone();
                    let perms = refresh_screen(&node_hb, &mut caps).await;
                    if !use_heartbeat
                        && !bridge_rotated
                        && published.0 == caps
                        && published.1 == perms
                    {
                        continue;
                    }
                    (caps, perms)
                };
                #[cfg(not(target_os = "macos"))]
                if !use_heartbeat && !bridge_rotated {
                    continue;
                }
                let bridge_desc = bridge_rx.as_ref().map(|rx| rx.borrow().clone());
                let iroh_transport = iroh_hb.as_ref().map(|(id, ep, relays)| {
                    build_iroh_registration(id, &installation_id_hb, ep, relays, bridge_desc)
                });
                let runtime_body = HostRuntimeBody {
                    installation_id: installation_id_hb.clone(),
                    connection_generation: generation,
                    host_name: host_name_hb.clone(),
                    app_version: node_hb.node_version(),
                    os_version: os_version_hb.clone(),
                    supported_capabilities: caps_hb.clone(),
                    permissions: perms_hb.clone(),
                    iroh_transport,
                };
                let result = if use_heartbeat {
                    api_hb.heartbeat_host(&host_id_hb, &runtime_body).await
                } else {
                    api_hb.publish_state(&host_id_hb, &runtime_body).await
                };
                match result {
                    Ok(_) => {
                        #[cfg(target_os = "macos")]
                        {
                            published = (caps_hb, perms_hb);
                        }
                    }
                    Err(err) if is_fatal_authority(&err) => {
                        *fatal_hb.lock().await = Some(err.to_string());
                        cancel_hb.cancel();
                        break;
                    }
                    Err(err) => {
                        tracing::warn!(error = %err, "Host heartbeat failed");
                    }
                }
            }
        }))
    } else {
        None
    };

    // A generation uses one control transport for both wakes and revocation.
    let mut wakes = WakeDispatcher::new(node.clone(), options.shareable);
    if registration.rendezvous {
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
        tokio::select! {()=runtime_cancel.cancelled()=>{},()=serve=>{}}
        let _ = running.set_connected(false);
    } else if let Some(mut sub) = ably_sub {
        loop {
            tokio::select! {
                _ = runtime_cancel.cancelled() => break,
                event = sub.next() => {
                    match event {
                        Some(AblyEvent::Connected) => {
                            if let Err(error) = running.set_connected(true) {
                                tracing::warn!(%error, "Could not publish node status");
                            }
                            tracing::info!("Ably presence active and subscribed");
                            let _ = api
                                .report_connection_event(&host_id, generation, "ready", None)
                                .await;
                        }
                        Some(AblyEvent::Message(msg)) => {
                            if msg.name.as_deref() == Some(ACCESS_REVOKED_EVENT) {
                                if msg.data == "agents" {
                                    node.revoke_agents();
                                } else {
                                    node.revoke_all();
                                }
                            } else if msg.name.as_deref() == Some("updateRequested") {
                                update_requested.notify_one();
                            } else if msg.name.as_deref() == Some(PIPE_WAKE_EVENT) {
                                wakes.dispatch(&msg.data, |_, name, sender| {
                                    sub.subscribe_transient(name, sender);
                                });
                            }
                        }
                        Some(AblyEvent::Disconnected { reason }) => {
                            if let Err(error) = running.set_connected(false) {
                                tracing::warn!(%error, "Could not publish node status");
                            }
                            tracing::warn!(?reason, "Ably disconnected; waiting for reconnect");
                            let _ = api
                                .report_connection_event(&host_id, generation, "unavailable", None)
                                .await;
                        }
                        Some(AblyEvent::Error { code, message }) => {
                            let _ = running.set_connected(false);
                            tracing::error!(code, %message, "Ably terminal error");
                            let _ = api
                                .report_connection_event(&host_id, generation, "unavailable", Some(code))
                                .await;
                            *fatal_tx.lock().await = Some(format!("Realtime error ({code}): {message}"));
                            runtime_cancel.cancel();
                            break;
                        }
                        None => {
                            runtime_cancel.cancel();
                            break;
                        }
                    }
                }
            }
        }
        let _ = running.set_connected(false);
        let _ = sub.close_and_wait().await;
    } else {
        runtime_cancel.cancelled().await;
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
    if let Some(handle) = heartbeat_handle {
        let _ = handle.await;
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
    if !cli_urls.is_empty() {
        return cli_urls.to_vec();
    }
    std::env::var("OKOU_IROH_RELAY_URLS")
        .ok()
        .map(|raw| {
            raw.split(',')
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
                .collect()
        })
        .unwrap_or_default()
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
        relay_urls: relay_urls.to_vec(),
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
