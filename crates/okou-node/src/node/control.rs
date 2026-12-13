//! `okou-node desktop`: the resident node process that Okou Desktop launches
//! as its child. Desktop keeps registration, Ably, and macOS permission
//! prompts; it streams NDJSON control messages on stdin and the node reports
//! readiness on stdout. stdin EOF means the parent exited.

use std::collections::{HashSet, VecDeque};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use serde::Deserialize;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};

use crate::directories::DirectoryBrowser;
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind, Permissions, Workspace};
use crate::node::session::PROTOCOL_VERSION;
use crate::node::ticket::TicketKeys;
use crate::node::{link_relay, server};
use crate::pipe_host::parse_pipe_wake_payload;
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

    let mut seen_pipes = SeenPipes::new(1024);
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
                start_pipe_with_ring(&ctx, &payload, &mut seen_pipes);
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
    tokio::time::sleep(EXEC_TERMINATION_GRACE).await;
    server_task.abort();
    Ok(())
}

struct SeenPipes {
    max: usize,
    set: HashSet<String>,
    order: VecDeque<String>,
}

impl SeenPipes {
    fn new(max: usize) -> Self {
        Self {
            max,
            set: HashSet::new(),
            order: VecDeque::new(),
        }
    }

    fn insert(&mut self, pipe_id: String) -> bool {
        if !self.set.insert(pipe_id.clone()) {
            return false;
        }
        self.order.push_back(pipe_id);
        while self.order.len() > self.max {
            if let Some(evicted) = self.order.pop_front() {
                self.set.remove(&evicted);
            }
        }
        true
    }
}

fn start_pipe_with_ring(ctx: &Arc<NodeContext>, payload: &serde_json::Value, seen: &mut SeenPipes) {
    let request = match parse_pipe_wake_payload(payload) {
        Ok(request) => request,
        Err(err) => {
            tracing::warn!(error = %err, "Ignoring invalid pipeWake payload");
            return;
        }
    };
    if !seen.insert(request.pipe_id.clone()) {
        return;
    }
    spawn_pipe(ctx, request);
}

/// Starts a relay tunnel.
pub fn start_pipe(ctx: &Arc<NodeContext>, payload: &serde_json::Value, seen: &mut HashSet<String>) {
    let request = match parse_pipe_wake_payload(payload) {
        Ok(request) => request,
        Err(err) => {
            tracing::warn!(error = %err, "Ignoring invalid pipeWake payload");
            return;
        }
    };
    if !seen.insert(request.pipe_id.clone()) {
        return;
    }
    if seen.len() > 1024 {
        seen.clear();
        seen.insert(request.pipe_id.clone());
    }
    spawn_pipe(ctx, request);
}

fn spawn_pipe(ctx: &Arc<NodeContext>, mut request: crate::pipe_host::PipeWakeRequest) {
    if let Some(pairing) = request.desktop.take() {
        ctx.desktops.register(pairing);
    }
    let ctx = ctx.clone();
    let cancel = ctx.session_token();
    tokio::spawn(async move {
        let reason = link_relay::run_woken_tunnel(request, ctx, cancel).await;
        tracing::info!(%reason, "Relay tunnel session closed");
    });
}

#[cfg(test)]
mod tests {
    use super::SeenPipes;

    #[test]
    fn seen_pipes_evicts_oldest_instead_of_clearing_all() {
        let mut seen = SeenPipes::new(2);
        assert!(seen.insert("a".into()));
        assert!(seen.insert("b".into()));
        assert!(!seen.insert("a".into()));
        assert!(seen.insert("c".into()));
        assert!(!seen.insert("b".into()));
        assert!(!seen.insert("c".into()));
        assert!(seen.insert("a".into()));
    }
}
