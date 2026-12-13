//! `okou-node desktop`: the resident node process that Okou Desktop launches
//! as its child. Desktop keeps registration, Ably, and macOS permission
//! prompts; it streams NDJSON control messages on stdin and the node reports
//! readiness on stdout. stdin EOF means the parent exited.

use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use serde::Deserialize;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};

use crate::directories::DirectoryBrowser;
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind, Permissions, Workspace};
use crate::node::server;
use crate::node::session::PROTOCOL_VERSION;
use crate::node::ticket::TicketKeys;
use crate::node::wake::{
    DEFAULT_MAX_RECENT_PIPE_IDS, WakeDispatcher, log_rejection, parse_wake_request,
    spawn_detached_pipe,
};
const SHUTDOWN_DRAIN: Duration = Duration::from_secs(1);
/// Lets cancelled exec streams finish SIGTERM → SIGKILL before the process exits.
const EXEC_TERMINATION_GRACE: Duration = Duration::from_millis(2500);

pub struct NodeCommandOptions {
    pub api_url: Option<String>,
    pub app_version: String,
    pub port: u16,
    pub home: PathBuf,
    /// Development/interop only: fixed node ID instead of the Desktop-configured host ID.
    pub dev_node_id: Option<String>,
    /// Development/interop only: `{"keys":[...]}` file instead of fetching from the API.
    pub dev_ticket_keys: Option<PathBuf>,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum ControlMessage {
    #[serde(rename_all = "camelCase")]
    Configure {
        host_id: Option<String>,
        workspaces: Vec<Workspace>,
        permissions: Permissions,
    },
    PipeWake {
        payload: serde_json::Value,
    },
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
        keys,
        directories: Arc::new(DirectoryBrowser::new(options.home.clone())),
        node_id: options.dev_node_id.clone(),
    });
    let listener = server::bind(options.port)
        .await
        .map_err(|err| format!("Could not bind the node port: {err}"))?;
    let port = listener
        .local_addr()
        .map_err(|err| format!("Could not read the node port: {err}"))?
        .port();
    let server_task = tokio::spawn(server::serve(listener, ctx.clone()));
    let ready = serde_json::json!({
        "type": "ready",
        "port": port,
        "protocol": { "min": PROTOCOL_VERSION, "max": PROTOCOL_VERSION },
    });
    let mut stdout = tokio::io::stdout();
    stdout
        .write_all(format!("{ready}\n").as_bytes())
        .await
        .map_err(|err| format!("Could not report readiness: {err}"))?;
    stdout.flush().await.map_err(|err| err.to_string())?;

    let mut wakes = WakeDispatcher::new(ctx.clone(), false);
    let mut lines = BufReader::new(tokio::io::stdin()).lines();
    while let Ok(Some(line)) = lines.next_line().await {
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
                workspaces,
                permissions,
            } => {
                ctx.update_state(|state| {
                    if options.dev_node_id.is_none() {
                        state.node_id = host_id;
                    }
                    state.workspaces = workspaces;
                    state.permissions = Some(permissions);
                });
            }
            ControlMessage::PipeWake { payload } => {
                wakes.dispatch(&payload);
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
    let grace_deadline = tokio::time::Instant::now() + EXEC_TERMINATION_GRACE;
    wakes.drain_and_abort(EXEC_TERMINATION_GRACE).await;
    tokio::time::sleep_until(grace_deadline).await;
    server_task.abort();
    Ok(())
}

/// Starts a relay tunnel.
pub fn start_pipe(ctx: &Arc<NodeContext>, payload: &serde_json::Value, seen: &mut HashSet<String>) {
    let request = match parse_wake_request(payload, false) {
        Ok(request) => request,
        Err(reject) => {
            log_rejection(reject);
            return;
        }
    };
    if !seen.insert(request.pipe_id.clone()) {
        return;
    }
    if seen.len() > DEFAULT_MAX_RECENT_PIPE_IDS {
        seen.clear();
        seen.insert(request.pipe_id.clone());
    }
    spawn_detached_pipe(ctx, request);
}
