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
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind, Permissions, Workspace};
use crate::node::iroh::host::{HostEvent, IrohHost};
use crate::node::ticket::TicketKeys;
const SHUTDOWN_DRAIN: Duration = Duration::from_secs(1);
/// Lets cancelled exec streams finish SIGTERM → SIGKILL before the process exits.
const EXEC_TERMINATION_GRACE: Duration = Duration::from_millis(2500);
pub struct NodeCommandOptions {
    pub api_url: Option<String>,
    pub host_ticket_keys: bool,
    pub app_version: String,
    pub home: PathBuf,
    /// Optional Okou Desktop installation ID used to sign Tunnel v3 endpoint proofs.
    pub installation_id: Option<String>,
    /// Development/interop only: fixed node ID instead of the Desktop-configured connection ID.
    pub dev_node_id: Option<String>,
    /// Development/interop only: `{"keys":[...]}` file instead of fetching from the API.
    pub dev_ticket_keys: Option<PathBuf>,
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum ControlMessage {
    #[serde(rename_all = "camelCase")]
    Configure {
        #[serde(rename = "hostId")]
        connection_id: Option<String>,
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
    Chrome {
        extension: Option<String>,
    },
    ChromeManage {
        profile: uuid::Uuid,
        name: Option<String>,
    },
    RefreshIrohTransport,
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
    let (key_tx, mut key_requests) = tokio::sync::mpsc::channel(1);
    let keys = if options.host_ticket_keys {
        TicketKeys::from_fetcher(Default::default(), key_tx)
    } else if let Some(path) = &options.dev_ticket_keys {
        TicketKeys::from_file(path)?
    } else if let Some(url) = &options.api_url {
        TicketKeys::from_api(url)
    } else {
        return Err("--api-url is required".to_string());
    };
    // TicketKeys serializes refreshes. A late response must not satisfy a newer request.
    let mut pending_keys = None;
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Desktop,
        desktop_version: Some(options.app_version.clone()),
        keys,
        directories: Arc::new(DirectoryBrowser::new(options.home.clone())),
        node_id: options.dev_node_id.clone(),
    });

    let mut iroh_runtime = IrohHost::start(ctx.clone(), CancellationToken::new()).await?;

    #[cfg(target_os = "macos")]
    let _doctor = crate::doctor::listen(
        &crate::doctor::embedded_path(&options.home),
        Arc::new(crate::doctor::Diagnostics {
            desktop: true,
            native_screen: ctx.native_screen.clone(),
            screen_check: Default::default(),
        }),
    )
    .map(tokio_util::task::AbortOnDropHandle::new)
    .map_err(|err| tracing::warn!(%err, "Desktop diagnostics unavailable"));

    let ready = serde_json::json!({
        "type": "ready",
        "tunnelV3Version": super::iroh::CONTROL_VERSION,
        "endpointId": iroh_runtime.endpoint_id(),
    });
    let mut stdout = tokio::io::stdout();
    stdout
        .write_all(format!("{ready}\n").as_bytes())
        .await
        .map_err(|err| format!("Could not report readiness: {err}"))?;
    stdout.flush().await.map_err(|err| err.to_string())?;

    let mut installation_id = options.installation_id.clone();

    let emit_iroh_transport = async |rt: &mut IrohHost, install_id: &str| {
        let reg = rt.registration(install_id).await;
        serde_json::json!({
            "type": "irohTransport",
            "irohTransport": reg,
        })
    };

    if let Some(install_id) = installation_id.as_deref() {
        let msg = emit_iroh_transport(&mut iroh_runtime, install_id).await;
        stdout
            .write_all(format!("{msg}\n").as_bytes())
            .await
            .map_err(|e| e.to_string())?;
        stdout.flush().await.map_err(|e| e.to_string())?;
    }

    let mut lines = BufReader::new(tokio::io::stdin()).lines();
    let mut presence = None;
    let mut catalog = None;
    let mut requests = None::<tokio::sync::mpsc::Receiver<super::v3_presence::Request>>;
    let mut pending = std::collections::HashMap::new();
    let mut chrome = super::chrome::Host::default();
    let mut chrome_status = ctx.chrome.changed();
    let mut sessions = ctx.agent_sessions.subscribe();
    let _observer = super::catalog::observe(ctx.clone(), |_| {});
    loop {
        let line = tokio::select! {
            Ok(()) = sessions.changed() => {
                let message = serde_json::json!({"type":"agentPresence","hasLocalAgentSession": *sessions.borrow_and_update()});
                stdout.write_all(format!("{message}\n").as_bytes()).await.map_err(|e| e.to_string())?;
                stdout.flush().await.map_err(|e| e.to_string())?;
                continue;
            }
            Ok(()) = chrome_status.changed() => {
                let message = serde_json::json!({"type":"chromeProfiles","extension":chrome.active_id(),"profiles":ctx.chrome.profiles()});
                stdout.write_all(format!("{message}\n").as_bytes()).await.map_err(|e| e.to_string())?;
                stdout.flush().await.map_err(|e| e.to_string())?;
                continue;
            }
            Some(event) = iroh_runtime.next_event() => {
                match event {
                    HostEvent::RefreshCredentials => {
                        stdout.write_all(b"{\"type\":\"irohRelayRefresh\"}\n").await.map_err(|e| e.to_string())?;
                    }
                    HostEvent::AddressChanged => {
                        let Some(install_id) = installation_id.as_deref() else { continue };
                        let msg = emit_iroh_transport(&mut iroh_runtime, install_id).await;
                        stdout.write_all(format!("{msg}\n").as_bytes()).await.map_err(|e| e.to_string())?;
                    }
                }
                stdout.flush().await.map_err(|e| e.to_string())?;
                continue;
            }
            Some(reply) = key_requests.recv(), if options.host_ticket_keys => {
                let id = uuid::Uuid::new_v4();
                pending_keys = Some((id, reply));
                let message = serde_json::json!({
                    "type": "v3Request", "id": id, "route": "ticket-keys",
                });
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
                let message = serde_json::json!({
                    "type": "v3Request",
                    "id": id,
                    "route": request.route,
                });
                pending.insert(id, request.reply);
                pending.retain(|_, reply| !reply.is_closed());
                stdout.write_all(format!("{message}\n").as_bytes()).await.map_err(|e| e.to_string())?;
                stdout.flush().await.map_err(|e| e.to_string())?;
                continue;
            }
            result = lines.next_line() => match result {
                Ok(Some(line)) => line,
                _ => break,
            },
            _ = ctx.updates.ready.notified() => {
                stdout.write_all(b"{\"type\":\"updateReady\"}\n").await.map_err(|e| e.to_string())?;
                stdout.flush().await.map_err(|e| e.to_string())?;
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
                connection_id,
                installation_id: configured_install_id,
                workspaces,
                permissions,
                iroh_relays,
                iroh_relay_token,
            } => {
                let enabled = connection_id.is_some()
                    && permissions.screen_recording
                    && permissions.accessibility;
                if !enabled || ctx.node_id() != connection_id {
                    chrome.stop(&ctx);
                }
                ctx.native_screen.send_if_modified(|active| {
                    let changed = *active != enabled;
                    *active = enabled;
                    changed
                });
                ctx.update_state(|state| {
                    if options.dev_node_id.is_none() {
                        state.node_id = connection_id;
                    }
                    state.workspaces = workspaces;
                    state.permissions = Some(permissions);
                });
                let iroh_runtime = &mut iroh_runtime;
                let mut should_emit_transport = false;
                if let Some(new_id) = configured_install_id
                    && !new_id.is_empty()
                    && installation_id.as_deref() != Some(new_id.as_str())
                {
                    installation_id = Some(new_id);
                    should_emit_transport = true;
                }
                match iroh_runtime
                    .configure(&iroh_relays, iroh_relay_token, Duration::from_secs(2))
                    .await
                {
                    Ok(changed) => should_emit_transport |= changed,
                    Err(err) => {
                        tracing::warn!(error = %err, "Failed applying desktop iroh relay configuration")
                    }
                }
                if should_emit_transport && let Some(install_id) = installation_id.as_deref() {
                    let msg = emit_iroh_transport(iroh_runtime, install_id).await;
                    stdout
                        .write_all(format!("{msg}\n").as_bytes())
                        .await
                        .map_err(|e| e.to_string())?;
                    stdout.flush().await.map_err(|e| e.to_string())?;
                }
            }
            ControlMessage::RefreshIrohTransport => {
                if let Some(install_id) = installation_id.as_deref() {
                    let msg = emit_iroh_transport(&mut iroh_runtime, install_id).await;
                    stdout
                        .write_all(format!("{msg}\n").as_bytes())
                        .await
                        .map_err(|e| e.to_string())?;
                    stdout.flush().await.map_err(|e| e.to_string())?;
                }
            }
            ControlMessage::V3Presence { channel } => {
                let (client, rx, task) = super::v3_presence::Client::start(channel);
                drop(catalog.replace(super::catalog::start(ctx.clone(), client.clone())));
                ctx.set_v3(client);
                requests = Some(rx);
                pending.clear();
                pending_keys = None;
                drop(presence.replace(task));
            }
            ControlMessage::V3Response { id, body } => {
                if let Some((_, reply)) = pending_keys.take_if(|(expected, _)| *expected == id) {
                    if let Ok(set) = serde_json::from_value(body) {
                        let _ = reply.send(set);
                    }
                } else if let Some(reply) = pending.remove(&id) {
                    let _ = reply.send(body);
                }
            }
            ControlMessage::Chrome { extension } => {
                if let Err(error) = chrome.configure(&ctx, &options.home, extension) {
                    tracing::warn!(%error,"Cannot start Chrome messaging");
                }
            }
            ControlMessage::ChromeManage { profile, name } => ctx.chrome.manage(profile, name),
            ControlMessage::PrepareUpdate => {
                chrome.stop(&ctx);
                ctx.updates.prepare();
            }
            ControlMessage::DevAgentAccessRevoked => {
                if interop {
                    ctx.revoke_agents();
                }
            }
            ControlMessage::AccessRevoked => {
                tracing::warn!("Access revoked; closing tunnel sessions");
                ctx.revoke_all();
            }
            ControlMessage::Goaway { reason } => ctx.send_goaway(&reason),
        }
    }

    // stdin closed: Desktop quit or crashed.
    chrome.stop(&ctx);
    ctx.send_goaway("shutdown");
    tokio::time::sleep(SHUTDOWN_DRAIN).await;
    ctx.shutdown();
    iroh_runtime.shutdown().await;
    tokio::time::sleep(EXEC_TERMINATION_GRACE).await;
    Ok(())
}
