//! Advertise only the first and last live session transitions.
use super::{Change, Entry, Tools};
use crate::node::{agent_tools, context::NodeContext};
use std::{io, sync::Arc};
use tokio::sync::broadcast;

// Subscribe before sampling so the first session is discoverable even when
// no browser is connected. Never forward the list or individual activity.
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
        if let Err(error) = observe_tools(&node.terminals.agents, &tools, &publish).await {
            tracing::warn!(%error, "Agent session discovery stopped");
            publish(false);
        }
    }))
}

pub(super) async fn observe_tools(
    agents: &super::Agents,
    tools: &Tools,
    publish: impl Fn(bool),
) -> io::Result<()> {
    let monitor = agents.subscribe(tools)?;
    let mut changes = monitor
        .changes
        .upgrade()
        .ok_or(io::ErrorKind::BrokenPipe)?
        .subscribe();
    let any_live = |rows: &[Entry]| rows.iter().any(|row| row.state != "ended");
    let mut present = None;
    let mut sample = tools.sessions().await.map(|rows| any_live(&rows));
    loop {
        match sample {
            Ok(next) if present != Some(next) => {
                present = Some(next);
                publish(next);
            }
            Ok(_) => {}
            // A failed local list is not evidence that every session ended.
            // Keep the listener and sample again on the next structural event.
            Err(error) => tracing::warn!(%error, "Cannot read local Agent sessions"),
        }
        sample = loop {
            match changes.recv().await {
                Ok(change) => match change.as_ref() {
                    Change::Status { .. } => continue,
                    Change::Reload(shared) => {
                        break shared
                            .get_or_try_init(|| tools.sessions())
                            .await
                            .map(|rows| any_live(rows));
                    }
                },
                Err(broadcast::error::RecvError::Lagged(_)) => {
                    changes = changes.resubscribe();
                    break tools.sessions().await.map(|rows| any_live(&rows));
                }
                Err(broadcast::error::RecvError::Closed) => {
                    return Err(io::ErrorKind::BrokenPipe.into());
                }
            }
        };
    }
}
