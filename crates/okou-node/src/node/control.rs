//! `okou-node desktop`: the resident node process that Okou Desktop launches
//! as its child. Desktop keeps registration and macOS permission
//! prompts; it streams NDJSON control messages on stdin and the node reports
//! readiness on stdout. stdin EOF means the parent exited.

use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use serde::Deserialize;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio_util::sync::CancellationToken;

use crate::directories::DirectoryBrowser;
use crate::node::bridge::{BridgeConfig, LocalBridge};
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind, Permissions, Workspace};
use crate::node::iroh::endpoint::{
    IrohEndpointConfig, apply_relay_urls, build_endpoint, is_home_relay_connected,
    validate_relay_url, wait_home_relay_disconnected, wait_relay_online,
};
use crate::node::iroh::identity::IrohIdentity;
use crate::node::iroh::server::{IrohServerHandle, spawn_server};
use crate::node::session::PROTOCOL_VERSION;
use crate::node::ticket::TicketKeys;
use crate::node::wake::WakeDispatcher;
use crate::runtime::{NodeIrohOptions, build_iroh_registration, resolve_iroh_relay_urls};
const SHUTDOWN_DRAIN: Duration = Duration::from_secs(1);
/// Lets cancelled exec streams finish SIGTERM → SIGKILL before the process exits.
const EXEC_TERMINATION_GRACE: Duration = Duration::from_millis(2500);
/// Minimum cooldown between `irohRelayRefresh` requests emitted to Okou Desktop.
const IROH_RELAY_REFRESH_COOLDOWN: Duration = Duration::from_secs(5);

pub struct NodeCommandOptions {
    pub api_url: Option<String>,
    pub app_version: String,
    pub home: PathBuf,
    /// Optional Okou Desktop installation ID used to sign Tunnel v3 endpoint proofs.
    pub installation_id: Option<String>,
    /// Tunnel v3 (`iroh` QUIC + local `127.0.0.1` bridge) configuration; default OFF.
    pub iroh: NodeIrohOptions,
    /// Development/interop only: fixed node ID instead of the Desktop-configured host ID.
    pub dev_node_id: Option<String>,
    /// Development/interop only: `{"keys":[...]}` file instead of fetching from the API.
    pub dev_ticket_keys: Option<PathBuf>,
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum ControlMessage {
    #[serde(rename_all = "camelCase")]
    Configure {
        host_id: Option<String>,
        #[serde(default)]
        installation_id: Option<String>,
        workspaces: Vec<Workspace>,
        permissions: Permissions,
        #[serde(default)]
        native_screen: bool,
        #[serde(default)]
        iroh_relays: Vec<String>,
        #[serde(default)]
        iroh_relay_token: Option<String>,
    },
    RefreshIrohTransport,
    DevPipeWake {
        payload: serde_json::Value,
    },
    Rendezvous {
        credentials: super::rendezvous::Credentials,
    },
    PrepareUpdate,
    AccessRevoked,
    DevAgentAccessRevoked,
    Goaway {
        reason: String,
    },
}

pub async fn run_desktop_node(options: NodeCommandOptions) -> Result<(), String> {
    // Interop fixtures inject local events only when using an explicit dev identity.
    let interop = options.dev_node_id.is_some() || options.dev_ticket_keys.is_some();
    let keys = match (&options.dev_ticket_keys, &options.api_url) {
        (Some(path), _) => TicketKeys::from_file(path)?,
        (None, Some(api_url)) => TicketKeys::from_api(api_url),
        (None, None) => return Err("--api-url is required".to_string()),
    };
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Desktop,
        desktop_version: Some(options.app_version.clone()),
        keys: keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(options.home.clone())),
        node_id: options.dev_node_id.clone(),
    });

    struct DesktopIrohRuntime {
        identity: IrohIdentity,
        endpoint: iroh::Endpoint,
        relay_urls: Vec<String>,
        relay_token: Option<String>,
        relay_only: bool,
        server: IrohServerHandle,
        bridge: Option<LocalBridge>,
        shutdown: CancellationToken,
        relay_watch_task: tokio::task::JoinHandle<()>,
        relay_failure_rx: tokio::sync::mpsc::Receiver<String>,
        relay_refresh_pending: bool,
        last_relay_refresh_at: Option<tokio::time::Instant>,
    }

    fn spawn_relay_watcher(
        endpoint: iroh::Endpoint,
        cancel: CancellationToken,
    ) -> (
        tokio::task::JoinHandle<()>,
        tokio::sync::mpsc::Receiver<String>,
    ) {
        let (tx, rx) = tokio::sync::mpsc::channel(1);
        let task = tokio::spawn(async move {
            tokio::select! {
                _ = cancel.cancelled() => {}
                reason = wait_home_relay_disconnected(&endpoint, Duration::from_secs(2)) => {
                    if let Some(reason) = reason {
                        let _ = tx.send(reason).await;
                    }
                }
            }
        });
        (task, rx)
    }

    impl DesktopIrohRuntime {
        async fn rebind_endpoint(
            &mut self,
            ctx: &Arc<NodeContext>,
            relay_urls: Vec<String>,
            relay_token: Option<String>,
        ) -> Result<(), String> {
            let new_ep = build_endpoint(
                &self.identity,
                &IrohEndpointConfig {
                    relay_urls: relay_urls.clone(),
                    relay_auth_token: relay_token.clone(),
                    relay_only: self.relay_only,
                    bind_addr: None,
                    accept_inbound: true,
                },
            )
            .await?;
            let new_server = spawn_server(new_ep.clone(), ctx.clone(), self.shutdown.clone());
            let old_server = std::mem::replace(&mut self.server, new_server);
            if let Some(bridge) = &self.bridge {
                bridge.update_endpoint(new_ep.clone());
            }
            self.relay_watch_task.abort();
            let old_ep = std::mem::replace(&mut self.endpoint, new_ep.clone());
            old_server.shutdown().await;
            let _ = tokio::time::timeout(Duration::from_secs(2), old_ep.close()).await;
            let (watch_task, failure_rx) = spawn_relay_watcher(new_ep, self.shutdown.clone());
            self.relay_watch_task = watch_task;
            self.relay_failure_rx = failure_rx;
            self.relay_urls = relay_urls;
            self.relay_token = relay_token;
            self.relay_refresh_pending = false;
            Ok(())
        }

        async fn shutdown(self) {
            self.shutdown.cancel();
            self.relay_watch_task.abort();
            if let Some(bridge) = self.bridge {
                bridge.shutdown().await;
            }
            self.server.shutdown().await;
            let _ = tokio::time::timeout(Duration::from_secs(2), self.endpoint.close()).await;
        }
    }

    let mut iroh_runtime = if options.iroh.enabled {
        let relay_urls = resolve_iroh_relay_urls(&options.iroh.relay_urls);
        let identity_path = options.home.join(".okou").join("iroh-identity.key");
        let identity = IrohIdentity::load_or_create(&identity_path)
            .map_err(|err| format!("Failed to initialize desktop iroh identity: {err}"))?;
        ctx.update_state(|state| state.endpoint_id = Some(identity.endpoint_id_hex()));

        let endpoint = build_endpoint(
            &identity,
            &IrohEndpointConfig {
                relay_urls: relay_urls.clone(),
                relay_auth_token: None,
                relay_only: options.iroh.relay_only,
                bind_addr: None,
                accept_inbound: true,
            },
        )
        .await
        .map_err(|err| format!("Failed to start desktop iroh endpoint: {err}"))?;

        let shutdown = CancellationToken::new();
        let server = spawn_server(endpoint.clone(), ctx.clone(), shutdown.clone());
        let bridge = if options.iroh.enable_bridge {
            let bridge_cfg = BridgeConfig {
                extra_allowed_origins: options.iroh.bridge_origins.clone(),
                ..Default::default()
            };
            match LocalBridge::start(
                identity.clone(),
                endpoint.clone(),
                keys,
                bridge_cfg,
                shutdown.clone(),
            )
            .await
            {
                Ok(bridge) => Some(bridge),
                Err(err) => {
                    shutdown.cancel();
                    server.shutdown().await;
                    endpoint.close().await;
                    ctx.shutdown();
                    return Err(format!(
                        "Failed to start desktop local 127.0.0.1 Tunnel v3 bridge: {err}"
                    ));
                }
            }
        } else {
            None
        };

        let (relay_watch_task, relay_failure_rx) =
            spawn_relay_watcher(endpoint.clone(), shutdown.clone());
        Some(DesktopIrohRuntime {
            identity,
            endpoint,
            relay_urls,
            relay_token: None,
            relay_only: options.iroh.relay_only,
            server,
            bridge,
            shutdown,
            relay_watch_task,
            relay_failure_rx,
            relay_refresh_pending: false,
            last_relay_refresh_at: None,
        })
    } else {
        None
    };

    #[cfg(target_os = "macos")]
    let _doctor = crate::doctor::listen(&crate::doctor::embedded_path(&options.home), ctx.clone())
        .map(tokio_util::task::AbortOnDropHandle::new)
        .map_err(|err| tracing::warn!(%err,"Desktop diagnostics unavailable"));

    let mut ready = serde_json::json!({
        "type": "ready",
        "trickle": true,
        "rendezvous": true,
        "protocol": { "min": PROTOCOL_VERSION, "max": PROTOCOL_VERSION },
    });
    if let Some(rt) = &iroh_runtime
        && let Some(obj) = ready.as_object_mut()
    {
        obj.insert("tunnelV3".into(), serde_json::json!(true));
        obj.insert(
            "endpointId".into(),
            serde_json::json!(rt.identity.endpoint_id_hex()),
        );
    }
    let mut stdout = tokio::io::stdout();
    stdout
        .write_all(format!("{ready}\n").as_bytes())
        .await
        .map_err(|err| format!("Could not report readiness: {err}"))?;
    stdout.flush().await.map_err(|err| err.to_string())?;

    let mut installation_id = options.installation_id.clone();
    let mut bridge_rx = iroh_runtime
        .as_ref()
        .and_then(|rt| rt.bridge.as_ref().map(LocalBridge::subscribe_descriptor));

    let emit_iroh_transport = |rt: &DesktopIrohRuntime,
                               install_id: &str,
                               rx: Option<
        &tokio::sync::watch::Receiver<crate::node::iroh::identity::SignedBridgeDescriptor>,
    >| {
        let bridge_desc = rx.map(|watch| watch.borrow().clone());
        let reg = build_iroh_registration(
            &rt.identity,
            install_id,
            &rt.endpoint,
            &rt.relay_urls,
            bridge_desc,
        );
        serde_json::json!({
            "type": "irohTransport",
            "irohTransport": reg,
        })
    };

    if let (Some(rt), Some(install_id)) = (&iroh_runtime, installation_id.as_deref()) {
        let msg = emit_iroh_transport(rt, install_id, bridge_rx.as_ref());
        stdout
            .write_all(format!("{msg}\n").as_bytes())
            .await
            .map_err(|e| e.to_string())?;
        stdout.flush().await.map_err(|e| e.to_string())?;
    }

    let mut wakes = WakeDispatcher::new(ctx.clone(), false);
    let mut lines = BufReader::new(tokio::io::stdin()).lines();
    let mut socket = None::<super::rendezvous::Connection>;
    let mut preparing = false;
    let mut update_ready = false;
    let mut retry = tokio::time::interval(Duration::from_secs(1));
    let mut proof_refresh = tokio::time::interval(Duration::from_secs(120));
    proof_refresh.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    // Skip the immediate tick; initial transport is emitted above once installation_id is set.
    proof_refresh.tick().await;
    loop {
        let line = tokio::select! {
            _ = proof_refresh.tick(), if iroh_runtime.is_some() && installation_id.is_some() => {
                if let (Some(rt), Some(install_id)) = (&iroh_runtime, installation_id.as_deref()) {
                    let msg = emit_iroh_transport(rt, install_id, bridge_rx.as_ref());
                    stdout.write_all(format!("{msg}\n").as_bytes()).await.map_err(|e| e.to_string())?;
                    stdout.flush().await.map_err(|e| e.to_string())?;
                }
                continue;
            }
            relay_err = async {
                match iroh_runtime.as_mut() {
                    Some(rt) => rt.relay_failure_rx.recv().await,
                    None => std::future::pending().await,
                }
            } => {
                if let (Some(reason), Some(rt)) = (relay_err, iroh_runtime.as_mut()) {
                    let now_inst = tokio::time::Instant::now();
                    let cooled_down = rt.last_relay_refresh_at.is_none_or(|prev| {
                        now_inst.duration_since(prev) >= IROH_RELAY_REFRESH_COOLDOWN
                    });
                    if cooled_down {
                        rt.relay_refresh_pending = true;
                        rt.last_relay_refresh_at = Some(now_inst);
                        let msg = serde_json::json!({
                            "type": "irohRelayRefresh",
                            "reason": reason,
                        });
                        stdout.write_all(format!("{msg}\n").as_bytes()).await.map_err(|e| e.to_string())?;
                        stdout.flush().await.map_err(|e| e.to_string())?;
                    }
                    // Rearm watcher in case Desktop cannot immediately reach the API.
                    let (watch_task, failure_rx) =
                        spawn_relay_watcher(rt.endpoint.clone(), rt.shutdown.clone());
                    rt.relay_watch_task = watch_task;
                    rt.relay_failure_rx = failure_rx;
                }
                continue;
            }
            rotated = async {
                match &mut bridge_rx {
                    Some(rx) => rx.changed().await.is_ok(),
                    None => std::future::pending().await,
                }
            } => {
                if rotated
                    && let (Some(rt), Some(install_id)) = (&iroh_runtime, installation_id.as_deref())
                {
                    let msg = emit_iroh_transport(rt, install_id, bridge_rx.as_ref());
                    stdout.write_all(format!("{msg}\n").as_bytes()).await.map_err(|e| e.to_string())?;
                    stdout.flush().await.map_err(|e| e.to_string())?;
                }
                continue;
            }
            event = async {
                match &mut socket {
                    Some(active) => active.next(&ctx, &mut wakes, !update_ready).await,
                    None => std::future::pending().await,
                }
            } => {
                if event == "disconnected" {
                    socket = None;
                }
                let message = serde_json::json!({"type":"rendezvous","event":event});
                stdout.write_all(format!("{message}\n").as_bytes()).await.map_err(|e| e.to_string())?;
                stdout.flush().await.map_err(|e| e.to_string())?;
                continue;
            }
            result = lines.next_line() => match result {
                Ok(Some(line)) => line,
                _ => break,
            },
            _ = retry.tick(), if preparing => {
                if wakes.idle() && !ctx.has_active_sessions()
                    && ctx.terminals.is_empty() && super::exec_job::idle() {
                    update_ready = true;
                    preparing = false;
                    stdout.write_all(b"{\"type\":\"updateReady\"}\n").await.map_err(|e| e.to_string())?;
                    stdout.flush().await.map_err(|e| e.to_string())?;
                }
                continue;
            }
        };
        if line.trim().is_empty() {
            continue;
        }
        let message = match serde_json::from_str::<ControlMessage>(&line) {
            Ok(message) => message,
            Err(err) => {
                tracing::warn!(error = %err, "Ignoring invalid node control message");
                continue;
            }
        };
        match message {
            ControlMessage::Configure {
                host_id,
                installation_id: configured_install_id,
                workspaces,
                permissions,
                native_screen,
                iroh_relays,
                iroh_relay_token,
            } => {
                let enabled =
                    native_screen && permissions.screen_recording && permissions.accessibility;
                ctx.native_screen.send_if_modified(|active| {
                    let changed = *active != enabled;
                    *active = enabled;
                    changed
                });
                ctx.update_state(|state| {
                    if options.dev_node_id.is_none() {
                        state.node_id = host_id;
                    }
                    state.workspaces = workspaces;
                    state.permissions = Some(permissions);
                });
                let mut should_emit_transport = false;
                if let Some(new_id) = configured_install_id
                    && !new_id.is_empty()
                    && installation_id.as_deref() != Some(new_id.as_str())
                {
                    installation_id = Some(new_id);
                    should_emit_transport = true;
                }
                if !iroh_relays.is_empty()
                    && let Some(rt) = iroh_runtime.as_mut()
                {
                    let mut validated_relays = Vec::with_capacity(iroh_relays.len());
                    let mut relays_valid = true;
                    for raw in &iroh_relays {
                        match validate_relay_url(raw) {
                            Ok(parsed) => {
                                let normalized = parsed.as_str().trim_end_matches('/').to_string();
                                if !validated_relays.contains(&normalized) {
                                    validated_relays.push(normalized);
                                }
                            }
                            Err(err) => {
                                tracing::warn!(
                                    error = %err,
                                    "Ignoring invalid API-delivered iroh relay URLs in desktop configure"
                                );
                                relays_valid = false;
                                break;
                            }
                        }
                    }
                    if relays_valid && !validated_relays.is_empty() {
                        if rt.relay_urls.is_empty() {
                            match apply_relay_urls(
                                &rt.endpoint,
                                &validated_relays,
                                iroh_relay_token.as_deref(),
                            )
                            .await
                            {
                                Ok(applied) => {
                                    rt.relay_urls = applied;
                                    rt.relay_token = iroh_relay_token;
                                    let _ = wait_relay_online(&rt.endpoint, Duration::from_secs(2))
                                        .await;
                                    should_emit_transport = true;
                                }
                                Err(err) => {
                                    tracing::warn!(
                                        error = %err,
                                        "Failed applying initial API-delivered iroh relays"
                                    );
                                }
                            }
                        } else if rt.relay_refresh_pending
                            || !is_home_relay_connected(&rt.endpoint)
                            || rt.relay_urls != validated_relays
                        {
                            // Rebuild with the same IrohIdentity ONLY when disconnected/errored
                            // or when the relay list itself changed (never on a timer while connected).
                            match rt
                                .rebind_endpoint(&ctx, validated_relays, iroh_relay_token)
                                .await
                            {
                                Ok(()) => {
                                    let _ = wait_relay_online(&rt.endpoint, Duration::from_secs(2))
                                        .await;
                                    should_emit_transport = true;
                                }
                                Err(err) => {
                                    tracing::warn!(
                                        error = %err,
                                        "Failed rebinding desktop iroh endpoint after relay refresh"
                                    );
                                }
                            }
                        } else {
                            // Relay is already connected; keep the active connection untouched.
                            rt.relay_token = iroh_relay_token;
                        }
                    }
                }
                if should_emit_transport
                    && let (Some(rt), Some(install_id)) =
                        (&iroh_runtime, installation_id.as_deref())
                {
                    let msg = emit_iroh_transport(rt, install_id, bridge_rx.as_ref());
                    stdout
                        .write_all(format!("{msg}\n").as_bytes())
                        .await
                        .map_err(|e| e.to_string())?;
                    stdout.flush().await.map_err(|e| e.to_string())?;
                }
            }
            ControlMessage::RefreshIrohTransport => {
                if let (Some(rt), Some(install_id)) = (&iroh_runtime, installation_id.as_deref()) {
                    let msg = emit_iroh_transport(rt, install_id, bridge_rx.as_ref());
                    stdout
                        .write_all(format!("{msg}\n").as_bytes())
                        .await
                        .map_err(|e| e.to_string())?;
                    stdout.flush().await.map_err(|e| e.to_string())?;
                }
            }
            ControlMessage::Rendezvous { credentials } => {
                if !update_ready && socket.is_none() {
                    socket = Some(super::rendezvous::Connection::start(credentials));
                }
            }
            ControlMessage::PrepareUpdate => preparing = !update_ready,
            ControlMessage::DevPipeWake { payload } => {
                if interop && !update_ready {
                    wakes.rendezvous(&payload, None);
                }
            }
            ControlMessage::DevAgentAccessRevoked => {
                if interop {
                    ctx.revoke_agents();
                }
            }
            ControlMessage::AccessRevoked => {
                tracing::warn!("Access revoked; closing tunnel sessions and pipes");
                ctx.revoke_all();
            }
            ControlMessage::Goaway { reason } => ctx.send_goaway(&reason),
        }
    }

    // stdin closed: Desktop quit or crashed.
    ctx.send_goaway("shutdown");
    tokio::time::sleep(SHUTDOWN_DRAIN).await;
    ctx.shutdown();
    if let Some(rt) = iroh_runtime {
        rt.shutdown().await;
    }
    let grace_deadline = tokio::time::Instant::now() + EXEC_TERMINATION_GRACE;
    wakes.drain_and_abort(EXEC_TERMINATION_GRACE).await;
    tokio::time::sleep_until(grace_deadline).await;
    Ok(())
}
