//! `okou-node desktop`: the resident node process that Okou Desktop launches
//! as its child. Desktop keeps registration, Ably, and macOS permission
//! prompts; it streams NDJSON control messages on stdin and the node reports
//! readiness on stdout. stdin EOF means the parent exited.

use futures_util::{StreamExt, stream::FuturesUnordered};
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use serde::Deserialize;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio_util::sync::CancellationToken;

use crate::directories::DirectoryBrowser;
use crate::node::bridge::{BridgeConfig, LocalBridge};
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind, Permissions, Workspace};
use crate::node::iroh::endpoint::{IrohEndpointConfig, apply_relay_urls, build_endpoint};
use crate::node::iroh::identity::IrohIdentity;
use crate::node::iroh::server::{IrohServerHandle, spawn_server};
use crate::node::session::PROTOCOL_VERSION;
use crate::node::ticket::TicketKeys;
use crate::node::wake::{self, WakeDispatcher};
use crate::runtime::{NodeIrohOptions, build_iroh_registration, resolve_iroh_relay_urls};
const SHUTDOWN_DRAIN: Duration = Duration::from_secs(1);
/// Lets cancelled exec streams finish SIGTERM → SIGKILL before the process exits.
const EXEC_TERMINATION_GRACE: Duration = Duration::from_millis(2500);
/// Periodically re-signs the Ed25519 endpoint proof well inside the API's 300 s
/// clock-skew window so Okou Desktop state/heartbeat calls never fail with 403.
const IROH_PROOF_REFRESH_INTERVAL: Duration = Duration::from_secs(120);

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
    },
    RefreshIrohTransport,
    PipeWake {
        payload: serde_json::Value,
    },
    #[serde(rename_all = "camelCase")]
    RtcSignal {
        pipe_id: String,
        data: serde_json::Value,
    },
    Rendezvous {
        credentials: super::rendezvous::Credentials,
    },
    PrepareUpdate,
    AccessRevoked,
    AgentAccessRevoked,
    Goaway {
        reason: String,
    },
}

pub async fn run_desktop_node(options: NodeCommandOptions) -> Result<(), String> {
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
        server: IrohServerHandle,
        bridge: Option<LocalBridge>,
        shutdown: CancellationToken,
    }

    impl DesktopIrohRuntime {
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
        let relay_urls = resolve_iroh_relay_urls(&options.iroh.relay_urls);
        let identity_path = options.home.join(".okou").join("iroh-identity.key");
        let identity = IrohIdentity::load_or_create(&identity_path)
            .map_err(|err| format!("Failed to initialize desktop iroh identity: {err}"))?;
        ctx.update_state(|state| state.endpoint_id = Some(identity.endpoint_id_hex()));

        let endpoint = build_endpoint(
            &identity,
            &IrohEndpointConfig {
                relay_urls: relay_urls.clone(),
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

        Some(DesktopIrohRuntime {
            identity,
            endpoint,
            relay_urls,
            server,
            bridge,
            shutdown,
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
    let mut signals = HashMap::new();
    let mut completed = FuturesUnordered::new();
    let mut lines = BufReader::new(tokio::io::stdin()).lines();
    let mut socket = None::<super::rendezvous::Connection>;
    let mut preparing = false;
    let mut update_ready = false;
    let mut retry = tokio::time::interval(Duration::from_secs(1));
    let mut proof_refresh = tokio::time::interval(IROH_PROOF_REFRESH_INTERVAL);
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
            Some((pipe_id, channel)) = completed.next(), if !completed.is_empty() => {
                signals.remove(&pipe_id);
                let done = serde_json::json!({"type": "rtcDone", "channel": channel});
                stdout.write_all(format!("{done}\n").as_bytes()).await.map_err(|e| e.to_string())?;
                stdout.flush().await.map_err(|e| e.to_string())?;
                continue;
            }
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
                    match apply_relay_urls(&rt.endpoint, &iroh_relays, &iroh_relays).await {
                        Ok(applied) => {
                            let mut relays_changed = false;
                            for relay in applied {
                                if !rt.relay_urls.contains(&relay) {
                                    rt.relay_urls.push(relay);
                                    relays_changed = true;
                                }
                            }
                            if relays_changed {
                                let _ = tokio::time::timeout(
                                    Duration::from_secs(2),
                                    rt.endpoint.online(),
                                )
                                .await;
                                should_emit_transport = true;
                            }
                        }
                        Err(err) => {
                            tracing::warn!(
                                error = %err,
                                "Ignoring invalid API-delivered iroh relay URLs in desktop configure"
                            );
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
            ControlMessage::PipeWake { payload } => {
                if !update_ready {
                    wakes.dispatch(&payload, |pipe_id, channel, sender| {
                        signals.insert(pipe_id.clone(), sender.clone());
                        completed.push(async move {
                            sender.closed().await;
                            (pipe_id, channel)
                        });
                    });
                }
            }
            ControlMessage::RtcSignal { pipe_id, data } => {
                if let Some(sender) = signals.get(&pipe_id) {
                    let _ = sender.try_send(data);
                }
            }
            ControlMessage::AgentAccessRevoked => {
                ctx.revoke_agents();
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

/// Starts a relay tunnel.
pub fn start_pipe(ctx: &Arc<NodeContext>, payload: &serde_json::Value, seen: &mut HashSet<String>) {
    wake::start_detached_pipe(ctx, payload, seen);
}
