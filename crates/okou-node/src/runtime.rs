use std::collections::{HashSet, VecDeque};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use ably_subscriber::{Event as AblyEvent, SubscribeConfig};
use tokio::sync::Mutex;
use tokio_util::sync::CancellationToken;

use crate::api::{
    ApiClient, ApiError, HostPermissions, HostRegisterBody, HostRegisterResponse, HostRuntimeBody,
    TokenManager,
};
use crate::config::{NODE_VERSION, os_version_string};
use crate::directories::DirectoryBrowser;
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind};
use crate::node::ticket::TicketKeys;
use crate::node::{NODE_TUNNEL_CAPABILITY, link_relay, server};
use crate::pipe_host::parse_pipe_wake_payload;

pub const ACCESS_REVOKED_EVENT: &str = "accessRevoked";
pub const PIPE_WAKE_EVENT: &str = "pipeWake";
const MAX_RECENT_PIPE_IDS: usize = 256;
const SHUTDOWN_DRAIN: Duration = Duration::from_secs(1);
/// Lets cancelled exec streams finish SIGTERM → SIGKILL before the process exits.
const EXEC_TERMINATION_GRACE: Duration = Duration::from_millis(2500);

struct DirectPipeRegistry {
    active: HashSet<String>,
    recent_order: VecDeque<String>,
    recent_set: HashSet<String>,
}

impl DirectPipeRegistry {
    fn new() -> Self {
        Self {
            active: HashSet::new(),
            recent_order: VecDeque::new(),
            recent_set: HashSet::new(),
        }
    }

    fn try_claim(&mut self, pipe_id: &str) -> bool {
        if self.active.contains(pipe_id) || self.recent_set.contains(pipe_id) {
            return false;
        }
        self.active.insert(pipe_id.to_string());
        true
    }

    fn finish(&mut self, pipe_id: &str) {
        self.active.remove(pipe_id);
        if self.recent_set.insert(pipe_id.to_string()) {
            self.recent_order.push_back(pipe_id.to_string());
            while self.recent_order.len() > MAX_RECENT_PIPE_IDS {
                if let Some(evicted) = self.recent_order.pop_front() {
                    self.recent_set.remove(&evicted);
                }
            }
        }
    }
}

pub struct NodeRuntimeOptions {
    pub shareable: bool,
    pub api_url: String,
    pub token_manager: Arc<TokenManager>,
    pub installation_id: String,
    pub host_name: String,
    pub home_dir: PathBuf,
    pub ably_host: Option<String>,
    pub ably_rest_host: Option<String>,
    /// Preferred loopback node port (`node::server::PREFERRED_PORT` in production).
    pub node_port: u16,
}

pub async fn run_node(
    options: NodeRuntimeOptions,
    shutdown: CancellationToken,
) -> Result<(), String> {
    let api = ApiClient::with_token_manager(&options.api_url, options.token_manager.clone())
        .map_err(|err| err.to_string())?;

    let directories = Arc::new(DirectoryBrowser::new(options.home_dir.clone()));

    let node = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: TicketKeys::from_api(&options.api_url),
        directories: directories.clone(),
        node_id: None,
    });
    let node_listener = if options.shareable {
        None
    } else {
        Some(
            server::bind(options.node_port)
                .await
                .map_err(|err| format!("Could not bind the node port: {err}"))?,
        )
    };
    let local_port = node_listener
        .as_ref()
        .and_then(|listener| listener.local_addr().ok())
        .map(|addr| addr.port());
    let server_context = node.clone();
    let node_server = tokio::spawn(async move {
        if let Some(listener) = node_listener {
            server::serve(listener, server_context).await;
        }
    });

    let mut capabilities = supported_capabilities();
    if options.shareable {
        capabilities.push("node.team.v1".to_string());
        capabilities.push("node.webrtc.managed.v1".to_string());
    }
    let os_version = os_version_string();
    let permissions = HostPermissions {
        accessibility: false,
        screen_recording: false,
    };

    let register_body = HostRegisterBody {
        installation_id: options.installation_id.clone(),
        liveness_mode: "presence",
        presence_only: true,
        host_name: options.host_name.clone(),
        app_version: NODE_VERSION.to_string(),
        os_version: os_version.clone(),
        supported_capabilities: capabilities.clone(),
        permissions: permissions.clone(),
        local_port,
    };

    let registration = register_with_retry(&api, &register_body, &shutdown).await;
    let registration = match registration {
        Ok(registration) => registration,
        Err(err) => {
            node.shutdown();
            node_server.abort();
            return Err(err);
        }
    };
    let Some(registration) = registration else {
        node.shutdown();
        node_server.abort();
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
    let direct_pipes = Arc::new(Mutex::new(DirectPipeRegistry::new()));

    // Start Ably presence + realtime wake/revocation subscription.
    let mut ably_sub = {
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
        node.shutdown();
        node_server.abort();
        if let Some(sub) = ably_sub.take() {
            let _ = sub.close_and_wait().await;
        }
        let _ = api.stop_host(&host_id, generation).await;
        return Ok(());
    }

    // Optional heartbeat fallback when server is not in presence mode, or when
    // Ably failed to connect initially.
    let heartbeat_handle = if !uses_presence || ably_sub.is_none() {
        let api_hb = api.clone();
        let host_id_hb = host_id.clone();
        let installation_id_hb = options.installation_id.clone();
        let host_name_hb = options.host_name.clone();
        let os_version_hb = os_version.clone();
        let caps_hb = capabilities.clone();
        let perms_hb = permissions.clone();
        let cancel_hb = runtime_cancel.clone();
        let fatal_hb = fatal_tx.clone();
        Some(tokio::spawn(async move {
            let mut interval = tokio::time::interval(Duration::from_secs(15));
            loop {
                tokio::select! {
                    _ = cancel_hb.cancelled() => break,
                    _ = interval.tick() => {
                        let runtime_body = HostRuntimeBody {
                            installation_id: installation_id_hb.clone(),
                            connection_generation: generation,
                            host_name: host_name_hb.clone(),
                            app_version: NODE_VERSION.to_string(),
                            os_version: os_version_hb.clone(),
                            supported_capabilities: caps_hb.clone(),
                            permissions: perms_hb.clone(),
                            local_port,
                        };
                        match api_hb.heartbeat_host(&host_id_hb, &runtime_body).await {
                            Ok(_) => {}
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
                }
            }
        }))
    } else {
        None
    };

    // Main event loop: handle Ably `pipeWake`, immediate `accessRevoked`
    // termination, and presence transitions.
    let mut relay_tasks = tokio::task::JoinSet::new();
    if let Some(mut sub) = ably_sub {
        loop {
            tokio::select! {
                _ = runtime_cancel.cancelled() => break,
                event = sub.next() => {
                    match event {
                        Some(AblyEvent::Connected) => {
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
                            } else if msg.name.as_deref() == Some(PIPE_WAKE_EVENT) {
                                match parse_pipe_wake_payload(&msg.data) {
                                    Ok(req) if options.shareable && !req.managed => {
                                        tracing::warn!("Rejected unscoped relay on shareable host");
                                    }
                                    Ok(mut req) => {
                                        if !direct_pipes.lock().await.try_claim(&req.pipe_id) {
                                            continue;
                                        }
                                        if let Some(pairing) = req.desktop.take() {
                                            node.desktops.register(pairing);
                                        }
                                        let pipes_ref = direct_pipes.clone();
                                        let node_ref = node.clone();
                                        let pipe_id = req.pipe_id.clone();
                                        let session_cancel = node.session_token();
                                        while relay_tasks.try_join_next().is_some() {}
                                        relay_tasks.spawn(async move {
                                            let reason = link_relay::run_woken_tunnel(req, node_ref, session_cancel).await;
                                            tracing::info!(%reason, "Relay tunnel session closed");
                                            pipes_ref.lock().await.finish(&pipe_id);
                                        });
                                    }
                                    Err(err) => {
                                        tracing::warn!(error = %err, "Ignoring invalid pipeWake payload");
                                    }
                                }
                            }
                        }
                        Some(AblyEvent::Disconnected { reason }) => {
                            tracing::warn!(?reason, "Ably disconnected; waiting for reconnect");
                            let _ = api
                                .report_connection_event(&host_id, generation, "unavailable", None)
                                .await;
                        }
                        Some(AblyEvent::Error { code, message }) => {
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
        let _ = sub.close_and_wait().await;
    } else {
        runtime_cancel.cancelled().await;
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
    let _ = tokio::time::timeout(EXEC_TERMINATION_GRACE, async {
        while relay_tasks.join_next().await.is_some() {}
    })
    .await;
    relay_tasks.abort_all();
    node_server.abort();
    runtime_cancel.cancel();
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

pub fn supported_capabilities() -> Vec<String> {
    vec![
        NODE_TUNNEL_CAPABILITY.to_string(),
        "node.webrtc.v1".to_string(),
        "node.delegate.v1".to_string(),
        "node.terminal.v1".to_string(),
        "node.resources.v1".to_string(),
    ]
}

async fn register_with_retry(
    api: &ApiClient,
    body: &HostRegisterBody,
    shutdown: &CancellationToken,
) -> Result<Option<HostRegisterResponse>, String> {
    let mut attempt: u32 = 0;
    loop {
        if shutdown.is_cancelled() {
            return Ok(None);
        }
        match api.register_host(body).await {
            Ok(resp) => return Ok(Some(resp)),
            Err(err) if is_fatal_authority(&err) => return Err(err.to_string()),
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

fn is_fatal_authority(err: &ApiError) -> bool {
    matches!(
        err,
        ApiError::Unauthorized
            | ApiError::Forbidden
            | ApiError::ConnectionInvalid
            | ApiError::UpgradeRequired { .. }
    )
}
