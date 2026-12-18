//! `okou-node desktop`: the resident node process that Okou Desktop launches
//! as its child. Desktop keeps registration and macOS permission
//! prompts; it streams NDJSON control messages on stdin and the node reports
//! readiness on stdout. stdin EOF means the parent exited.

use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use futures_util::StreamExt;
use iroh::Watcher;
use serde::Deserialize;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio_util::sync::CancellationToken;

use crate::directories::DirectoryBrowser;
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind, Permissions, Workspace};
use crate::node::iroh::endpoint::{
    IrohEndpointConfig, apply_relay_urls, build_endpoint, validate_relay_url,
    wait_relay_auth_failure, wait_relay_online,
};
use crate::node::iroh::identity::IrohIdentity;
use crate::node::iroh::server::{IrohServerHandle, spawn_server};
use crate::node::session::PROTOCOL_VERSION;
use crate::node::ticket::TicketKeys;
use crate::node::wake::WakeDispatcher;
use crate::runtime::build_iroh_registration;
const SHUTDOWN_DRAIN: Duration = Duration::from_secs(1);
/// Lets cancelled exec streams finish SIGTERM → SIGKILL before the process exits.
const EXEC_TERMINATION_GRACE: Duration = Duration::from_millis(2500);
pub struct NodeCommandOptions {
    pub api_url: Option<String>,
    pub app_version: String,
    pub home: PathBuf,
    /// Optional Okou Desktop installation ID used to sign Tunnel v3 endpoint proofs.
    pub installation_id: Option<String>,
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
        iroh_relays: Vec<String>,
        #[serde(default)]
        iroh_relay_token: Option<String>,
    },
    V3Presence {
        channel: String,
    },
    V3Response {
        id: uuid::Uuid,
        body: serde_json::Value,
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
        keys,
        directories: Arc::new(DirectoryBrowser::new(options.home.clone())),
        node_id: options.dev_node_id.clone(),
    });

    struct DesktopIrohRuntime {
        identity: IrohIdentity,
        endpoint: iroh::Endpoint,
        relay_urls: Vec<String>,
        relay_token: Option<String>,
        server: IrohServerHandle,
        shutdown: CancellationToken,
        relay_watch_task: tokio::task::JoinHandle<()>,
        relay_failure_rx: tokio::sync::mpsc::Receiver<String>,
        relay_refresh_pending: bool,
    }

    fn spawn_relay_watcher(
        endpoint: iroh::Endpoint,
        cancel: CancellationToken,
        renewed: bool,
    ) -> (
        tokio::task::JoinHandle<()>,
        tokio::sync::mpsc::Receiver<String>,
    ) {
        let (tx, rx) = tokio::sync::mpsc::channel(1);
        let task = tokio::spawn(async move {
            // A rejected replacement must not cause an API refresh loop.
            if renewed && !wait_relay_online(&endpoint, Duration::from_secs(5)).await {
                return;
            }
            tokio::select! {
                _ = cancel.cancelled() => {}
                reason = wait_relay_auth_failure(&endpoint) => {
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
                    relay_only: false,
                    bind_addr: None,
                    accept_inbound: true,
                },
            )
            .await?;
            let new_server = spawn_server(new_ep.clone(), ctx.clone(), self.shutdown.clone());
            let old_server = std::mem::replace(&mut self.server, new_server);
            self.relay_watch_task.abort();
            let old_ep = std::mem::replace(&mut self.endpoint, new_ep.clone());
            old_server.shutdown().await;
            let _ = tokio::time::timeout(Duration::from_secs(2), old_ep.close()).await;
            let (watch_task, failure_rx) = spawn_relay_watcher(new_ep, self.shutdown.clone(), true);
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
            self.server.shutdown().await;
            let _ = tokio::time::timeout(Duration::from_secs(2), self.endpoint.close()).await;
        }
    }

    let mut iroh_runtime = async {
        let identity_path = options.home.join(".okou").join("iroh-identity.key");
        let identity = IrohIdentity::load_or_create(&identity_path)
            .map_err(|err| format!("Failed to initialize desktop iroh identity: {err}"))?;

        let endpoint = build_endpoint(
            &identity,
            &IrohEndpointConfig {
                relay_urls: Vec::new(),
                relay_auth_token: None,
                relay_only: false,
                bind_addr: None,
                accept_inbound: true,
            },
        )
        .await
        .map_err(|err| format!("Failed to start desktop iroh endpoint: {err}"))?;

        ctx.update_state(|state| state.endpoint_id = Some(identity.endpoint_id_hex()));
        let shutdown = CancellationToken::new();
        let server = spawn_server(endpoint.clone(), ctx.clone(), shutdown.clone());

        let (relay_watch_task, relay_failure_rx) =
            spawn_relay_watcher(endpoint.clone(), shutdown.clone(), false);
        Ok::<_, String>(DesktopIrohRuntime {
            identity,
            endpoint,
            relay_urls: Vec::new(),
            relay_token: None,
            server,
            shutdown,
            relay_watch_task,
            relay_failure_rx,
            relay_refresh_pending: false,
        })
    }
    .await
    .map_err(|error| tracing::warn!(%error,"Desktop Tunnel V3 unavailable"))
    .ok();

    #[cfg(target_os = "macos")]
    let _doctor = crate::doctor::listen(&crate::doctor::embedded_path(&options.home), ctx.clone())
        .map(tokio_util::task::AbortOnDropHandle::new)
        .map_err(|err| tracing::warn!(%err,"Desktop diagnostics unavailable"));

    let mut ready = serde_json::json!({
        "type": "ready",
        "protocol": { "min": PROTOCOL_VERSION, "max": PROTOCOL_VERSION },
    });
    if let (Some(rt), Some(fields)) = (&iroh_runtime, ready.as_object_mut()) {
        fields.insert(
            "tunnelV3Version".into(),
            super::iroh::CONTROL_VERSION.into(),
        );
        fields.insert("endpointId".into(), rt.identity.endpoint_id_hex().into());
    }
    let mut stdout = tokio::io::stdout();
    stdout
        .write_all(format!("{ready}\n").as_bytes())
        .await
        .map_err(|err| format!("Could not report readiness: {err}"))?;
    stdout.flush().await.map_err(|err| err.to_string())?;

    let mut addresses = iroh_runtime
        .as_ref()
        .map(|rt| rt.endpoint.watch_addr().stream().skip(1));
    let mut installation_id = options.installation_id.clone();

    let emit_iroh_transport = |rt: &DesktopIrohRuntime, install_id: &str| {
        let reg = build_iroh_registration(&rt.identity, install_id, &rt.endpoint, &rt.relay_urls);
        serde_json::json!({
            "type": "irohTransport",
            "irohTransport": reg,
        })
    };

    if let (Some(install_id), Some(rt)) = (installation_id.as_deref(), iroh_runtime.as_ref()) {
        let msg = emit_iroh_transport(rt, install_id);
        stdout
            .write_all(format!("{msg}\n").as_bytes())
            .await
            .map_err(|e| e.to_string())?;
        stdout.flush().await.map_err(|e| e.to_string())?;
    }

    let mut wakes = WakeDispatcher::new(ctx.clone(), false);
    let mut lines = BufReader::new(tokio::io::stdin()).lines();
    let mut socket = None::<super::rendezvous::Connection>;
    let mut presence = None;
    let mut requests = None::<tokio::sync::mpsc::Receiver<super::v3_presence::Request>>;
    let mut pending = std::collections::HashMap::new();
    let mut preparing = false;
    let mut update_ready = false;
    let mut retry = tokio::time::interval(Duration::from_secs(1));
    let mut proof_refresh = tokio::time::interval(Duration::from_secs(120));
    proof_refresh.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    // Skip the immediate tick; initial transport is emitted above once installation_id is set.
    proof_refresh.tick().await;
    loop {
        let line = tokio::select! {
            _ = async {
                tokio::select! {
                    _ = proof_refresh.tick() => {}
                    Some(_) = async { addresses.as_mut()?.next().await } => {}
                }
            }, if installation_id.is_some() && iroh_runtime.is_some() => {
                if let (Some(install_id), Some(rt)) = (installation_id.as_deref(), iroh_runtime.as_ref()) {
                    let msg = emit_iroh_transport(rt, install_id);
                    stdout.write_all(format!("{msg}\n").as_bytes()).await.map_err(|e| e.to_string())?;
                    stdout.flush().await.map_err(|e| e.to_string())?;
                }
                continue;
            }
            Some(_) = async {
                let rt = iroh_runtime.as_mut()?;
                rt.relay_failure_rx.recv().await?;
                rt.relay_refresh_pending = true;
                Some(())
            } => {
                stdout.write_all(b"{\"type\":\"irohRelayRefresh\"}\n").await.map_err(|e|e.to_string())?;
                stdout.flush().await.map_err(|e|e.to_string())?;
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
            Some(request) = async {
                match &mut requests {
                    Some(rx) => rx.recv().await,
                    None => std::future::pending().await,
                }
            } => {
                let id = uuid::Uuid::new_v4();
                let message = serde_json::json!({"type":"v3Request","id":id,"route":request.route,"ticketId":request.ticket});
                pending.insert(id,request.reply);
                pending.retain(|_,reply| !reply.is_closed());
                stdout.write_all(format!("{message}\n").as_bytes()).await.map_err(|e|e.to_string())?;
                stdout.flush().await.map_err(|e|e.to_string())?;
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
                iroh_relays,
                iroh_relay_token,
            } => {
                let enabled =
                    host_id.is_some() && permissions.screen_recording && permissions.accessibility;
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
                let Some(iroh_runtime) = iroh_runtime.as_mut() else {
                    continue;
                };
                let mut should_emit_transport = false;
                if let Some(new_id) = configured_install_id
                    && !new_id.is_empty()
                    && installation_id.as_deref() != Some(new_id.as_str())
                {
                    installation_id = Some(new_id);
                    should_emit_transport = true;
                }
                if !iroh_relays.is_empty() {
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
                        if iroh_runtime.relay_urls.is_empty() {
                            match apply_relay_urls(
                                &iroh_runtime.endpoint,
                                &validated_relays,
                                iroh_relay_token.as_deref(),
                            )
                            .await
                            {
                                Ok(applied) => {
                                    iroh_runtime.relay_urls = applied;
                                    iroh_runtime.relay_token = iroh_relay_token;
                                    let _ = wait_relay_online(
                                        &iroh_runtime.endpoint,
                                        Duration::from_secs(2),
                                    )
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
                        } else if (iroh_runtime.relay_refresh_pending
                            && iroh_relay_token.is_some()
                            && iroh_relay_token != iroh_runtime.relay_token)
                            || iroh_runtime.relay_urls != validated_relays
                        {
                            // Only credential rotation or a changed relay configuration requires a rebind.
                            match iroh_runtime
                                .rebind_endpoint(&ctx, validated_relays, iroh_relay_token)
                                .await
                            {
                                Ok(()) => {
                                    addresses =
                                        Some(iroh_runtime.endpoint.watch_addr().stream().skip(1));
                                    let _ = wait_relay_online(
                                        &iroh_runtime.endpoint,
                                        Duration::from_secs(2),
                                    )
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
                        }
                    }
                }
                if should_emit_transport && let Some(install_id) = installation_id.as_deref() {
                    let msg = emit_iroh_transport(iroh_runtime, install_id);
                    stdout
                        .write_all(format!("{msg}\n").as_bytes())
                        .await
                        .map_err(|e| e.to_string())?;
                    stdout.flush().await.map_err(|e| e.to_string())?;
                }
            }
            ControlMessage::RefreshIrohTransport => {
                if let (Some(install_id), Some(rt)) =
                    (installation_id.as_deref(), iroh_runtime.as_ref())
                {
                    let msg = emit_iroh_transport(rt, install_id);
                    stdout
                        .write_all(format!("{msg}\n").as_bytes())
                        .await
                        .map_err(|e| e.to_string())?;
                    stdout.flush().await.map_err(|e| e.to_string())?;
                }
            }
            ControlMessage::V3Presence { channel } => {
                let (client, rx, task) = super::v3_presence::Client::start(channel);
                ctx.set_v3(client);
                requests = Some(rx);
                pending.clear();
                drop(presence.replace(task));
            }
            ControlMessage::V3Response { id, body } => {
                if let Some(reply) = pending.remove(&id) {
                    let _ = reply.send(body);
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
