//! Advertise only the first and last live session transitions.
use super::{Change, Events, Tools};
use crate::node::{
    agent_tools,
    context::NodeContext,
    process_group::{DropPolicy, ManagedProcessGroup, SessionSetup},
};
use futures_util::StreamExt;
use serde_json::Value;
use std::{io, process::Stdio, sync::Arc};
use tokio_util::codec::{FramedRead, LinesCodec};

// One events process serves discovery and all local viewers for this Node.
// Only the presence bit leaves the host outside an authorized stream.
pub(crate) fn observe(
    node: Arc<NodeContext>,
    publish: impl Fn(bool) + Send + Sync + 'static,
) -> tokio_util::task::AbortOnDropHandle<()> {
    tokio_util::task::AbortOnDropHandle::new(tokio::spawn(async move {
        let Some(dir) = agent_tools::tools() else {
            return;
        };
        let tools = Tools {
            dir,
            shell: node.shell_env().await,
        };
        if let Err(error) = tools.ensure_current_core().await {
            tracing::warn!(%error, "Could not verify or restart herdr-core daemon");
        }
        observe_tools(&node.agent_events, &tools, publish).await;
    }))
}

pub(super) async fn observe_tools(events: &Events, tools: &Tools, publish: impl Fn(bool)) {
    while let Err(error) = listen(events, tools, &publish).await {
        // Core restart ends the event pipe. Arm the wakeup before closing
        // existing subscriptions so an immediate reconnect cannot be missed.
        let next = events.subscribed.notified();
        let _ = events.changes.send(Arc::new(Change::Stopped));
        tracing::warn!(%error, "Agent session discovery stopped");
        publish(false);
        next.await;
    }
}

async fn listen(events: &Events, tools: &Tools, publish: impl Fn(bool)) -> io::Result<()> {
    let mut cmd = tools.core();
    cmd.args(["events", "--json"])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    let mut group =
        ManagedProcessGroup::spawn(cmd, SessionSetup::NewSession, DropPolicy::KillGroup)?;
    let stdout = group.take_stdout().ok_or(io::ErrorKind::BrokenPipe)?;
    let mut lines = FramedRead::new(stdout, LinesCodec::new_with_max_length(32 * 1024 * 1024));
    let mut present = None;
    loop {
        // Subscribe before the first sample. A single list serves every viewer
        // for structural changes, and status updates use the event directly.
        match tools.sessions().await {
            Ok(sessions) => {
                let next = sessions.iter().any(|row| row.state != "ended");
                if present != Some(next) {
                    present = Some(next);
                    publish(next);
                }
                let _ = events.changes.send(Arc::new(Change::Reload(sessions)));
            }
            Err(error) => tracing::warn!(%error, "Cannot read local Agent sessions"),
        }
        loop {
            let line = lines
                .next()
                .await
                .ok_or(io::ErrorKind::BrokenPipe)?
                .map_err(io::Error::other)?;
            let event: Value = serde_json::from_str(&line)?;
            let kind = event.pointer("/params/type").and_then(Value::as_str);
            if event.get("terminals").is_some()
                || event.get("method").and_then(Value::as_str) == Some("missed")
                || matches!(
                    kind,
                    Some("created" | "finished" | "lost" | "restarted" | "removed" | "labels")
                )
            {
                break;
            }
            if kind == Some("status")
                && let Some(address) = event.pointer("/params/terminal").and_then(Value::as_str)
            {
                let _ = events.changes.send(Arc::new(Change::Status {
                    address: address.to_owned(),
                    state: event
                        .pointer("/params/data/status/state")
                        .and_then(Value::as_str)
                        .unwrap_or("unknown")
                        .to_owned(),
                }));
            }
        }
    }
}
