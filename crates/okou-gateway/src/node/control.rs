//! `okou-gateway node`: the resident node process that Okou Desktop launches
//! as its child. Desktop keeps registration, Ably, and macOS permission
//! prompts; it streams NDJSON control messages on stdin and the node reports
//! readiness on stdout. stdin EOF means the parent exited.

use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use serde::Deserialize;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio_util::sync::CancellationToken;

use crate::directories::DirectoryBrowser;
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind, Permissions, Workspace};
use crate::node::session::PROTOCOL_VERSION;
use crate::node::ticket::TicketKeys;
use crate::node::{link_relay, server};
use crate::pipe_host::{
    PipeHostConfig, PipeHostMode, parse_pipe_wake_payload, run_pipe_host_with_config,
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
        local_token: String,
        workspaces: Vec<Workspace>,
        permissions: Permissions,
        /// Desktop's Shell setting; `svc:exec` and `tcp` stay closed without it.
        #[serde(default)]
        shell_enabled: bool,
    },
    PipeWake {
        payload: serde_json::Value,
    },
    AccessRevoked,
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
        // Production Desktop nodes stay closed until `configure` reports the
        // Shell setting; dev nodes (interop tests) start open.
        shell_enabled: options.dev_node_id.is_some(),
        fs_root: None,
        keys,
        directories: Arc::new(DirectoryBrowser::new(options.home.clone(), None)),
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

    let mut legacy_cancel = ctx.shutdown_token().child_token();
    let mut seen_pipes: HashSet<String> = HashSet::new();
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
                local_token,
                workspaces,
                permissions,
                shell_enabled,
            } => {
                ctx.set_shell_enabled(shell_enabled);
                ctx.update_state(|state| {
                    if options.dev_node_id.is_none() {
                        state.node_id = host_id;
                    }
                    state.local_token = Some(local_token);
                    state.workspaces = workspaces;
                    state.permissions = Some(permissions);
                });
            }
            ControlMessage::PipeWake { payload } => {
                start_pipe(&ctx, &payload, &legacy_cancel, &mut seen_pipes);
            }
            ControlMessage::AccessRevoked => {
                tracing::warn!("Access revoked; closing tunnel sessions and pipes");
                ctx.revoke_all();
                legacy_cancel.cancel();
                legacy_cancel = ctx.shutdown_token().child_token();
            }
            ControlMessage::Goaway { reason } => ctx.send_goaway(&reason),
        }
    }

    // stdin closed: Desktop quit or crashed.
    ctx.send_goaway("shutdown");
    tokio::time::sleep(SHUTDOWN_DRAIN).await;
    ctx.shutdown_token().cancel();
    tokio::time::sleep(EXEC_TERMINATION_GRACE).await;
    server_task.abort();
    Ok(())
}

/// Starts a relay tunnel (mode `tunnel`) or a legacy in-process pipe host.
pub fn start_pipe(
    ctx: &Arc<NodeContext>,
    payload: &serde_json::Value,
    legacy_cancel: &CancellationToken,
    seen: &mut HashSet<String>,
) {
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
    let mode = request.mode;
    if mode == PipeHostMode::Tunnel {
        let ctx = ctx.clone();
        let cancel = ctx.session_token();
        tokio::spawn(async move {
            let reason = link_relay::run_relay_tunnel(&request.host_url, ctx, cancel).await;
            tracing::info!(%reason, "Relay tunnel session closed");
        });
        return;
    }
    // N2: remove — legacy forward/remote/directories pipe modes.
    if matches!(mode, PipeHostMode::Forward | PipeHostMode::Remote) && !ctx.shell_enabled() {
        tracing::warn!(
            ?mode,
            "Rejecting pipeWake because shell execution is disabled"
        );
        return;
    }
    let config = PipeHostConfig {
        mode,
        directories: Some(ctx.directories.clone()),
        cancel: legacy_cancel.child_token(),
        register_pid: false,
    };
    tokio::spawn(async move {
        if let Err(err) = run_pipe_host_with_config(&request.host_url, config).await {
            tracing::warn!(?mode, error = %err, "Pipe host exited with error");
        }
    });
}

#[cfg(test)]
mod tests {
    use super::ControlMessage;

    #[test]
    fn configure_without_shell_setting_keeps_shell_closed() {
        let message: ControlMessage = serde_json::from_str(
            r#"{"type":"configure","hostId":"h","localToken":"t","workspaces":[],"permissions":{"accessibility":false,"screenRecording":false}}"#,
        )
        .unwrap();
        assert!(matches!(
            message,
            ControlMessage::Configure {
                shell_enabled: false,
                ..
            }
        ));
    }

    #[test]
    fn configure_carries_shell_setting() {
        let message: ControlMessage = serde_json::from_str(
            r#"{"type":"configure","hostId":"h","localToken":"t","workspaces":[],"permissions":{"accessibility":true,"screenRecording":true},"shellEnabled":true}"#,
        )
        .unwrap();
        assert!(matches!(
            message,
            ControlMessage::Configure {
                shell_enabled: true,
                ..
            }
        ));
    }
}
