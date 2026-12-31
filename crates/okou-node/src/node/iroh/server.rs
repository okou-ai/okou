//! Inbound `iroh` QUIC accept loop for Okou Tunnel v3.

use std::sync::Arc;

use futures_util::StreamExt;
use iroh::Endpoint;
use iroh::endpoint::{PathEvent, VarInt};
use tokio::task::JoinHandle;
use tokio_util::sync::CancellationToken;
use tokio_util::task::TaskTracker;

use super::TUNNEL_V3_ALPN;
use super::endpoint::describe_connection_path;
use crate::node::context::{NodeContext, NodeKind};
use crate::node::session;

/// Handle to a running inbound `iroh` QUIC accept loop.
pub struct IrohServerHandle {
    endpoint: Endpoint,
    cancel: CancellationToken,
    task: JoinHandle<()>,
    connections: TaskTracker,
}

impl IrohServerHandle {
    /// Returns a clone of the bound `iroh::Endpoint`.
    pub fn endpoint(&self) -> Endpoint {
        self.endpoint.clone()
    }

    /// Stops accepting new connections and waits for the accept loop to finish.
    pub async fn shutdown(self) {
        self.cancel.cancel();
        let _ = self.task.await;
    }

    // A replacement can accept immediately while direct sessions stay on
    // this endpoint. Keep its QUIC driver alive to flush their close frames.
    pub(super) fn retire(self, tasks: &TaskTracker) {
        self.cancel.cancel();
        tasks.spawn(async move {
            let _ = self.task.await;
            self.connections.close();
            self.connections.wait().await;
            self.endpoint.close().await;
        });
    }
}

/// Spawns the inbound `iroh` QUIC accept loop for `endpoint`.
///
/// Every accepted connection is validated against [`TUNNEL_V3_ALPN`], logs its
/// active transport path (`direct` vs `relay`), monitors path upgrades, and runs
/// `session::run_iroh`.
pub fn spawn_server(
    endpoint: Endpoint,
    ctx: Arc<NodeContext>,
    shutdown: CancellationToken,
) -> IrohServerHandle {
    let cancel = shutdown.child_token();
    let run_exit = (ctx.kind == NodeKind::Sandbox).then_some(shutdown);
    let local_endpoint_id = endpoint.id().to_string();
    let loop_endpoint = endpoint.clone();
    let loop_cancel = cancel.clone();
    let connections = TaskTracker::new();
    let loop_connections = connections.clone();

    let task = tokio::spawn(async move {
        loop {
            let incoming = tokio::select! {
                biased;
                _ = loop_cancel.cancelled() => break,
                incoming = loop_endpoint.accept() => match incoming {
                    Some(incoming) => incoming,
                    None => break,
                },
            };

            let ctx_conn = ctx.clone();
            let run_exit = run_exit.clone();
            let endpoint = loop_endpoint.clone();
            let local_id = local_endpoint_id.clone();
            loop_connections.spawn(async move {
                let mut handshake = incoming.into_future();
                let accepted = tokio::select! {
                    biased;
                    _ = ctx_conn.shutdown.cancelled() => {
                        // QUIC strips the application reason before the handshake
                        // completes. Run exit keeps the endpoint alive to drain.
                        if run_exit.is_some_and(|token| token.is_cancelled())
                            && let Ok(conn) = handshake.await
                        {
                            conn.close(VarInt::from_u32(403), b"shutdown");
                        }
                        return;
                    }
                    result = &mut handshake => result,
                };
                let conn = match accepted {
                    Ok(conn) => conn,
                    Err(err) => {
                        tracing::warn!(error = %err, "Inbound iroh connection failed handshake");
                        return;
                    }
                };

                if conn.alpn() != TUNNEL_V3_ALPN {
                    tracing::warn!(
                        local_endpoint_id = %local_id,
                        remote_endpoint_id = %conn.remote_id(),
                        alpn = %String::from_utf8_lossy(conn.alpn()),
                        "Rejected iroh connection with unexpected ALPN"
                    );
                    conn.close(VarInt::from_u32(400), b"unsupported_alpn");
                    return;
                }

                let remote_endpoint_id = conn.remote_id().to_string();
                let path = describe_connection_path(&conn);
                tracing::info!(
                    local_endpoint_id = %local_id,
                    remote_endpoint_id = %remote_endpoint_id,
                    transport_path = path.transport_path,
                    remote_addr = %path.remote_addr,
                    rtt_ms = path.rtt_ms,
                    "Accepted iroh QUIC connection"
                );

                let mut path_events = conn.path_events();
                let log_local = local_id.clone();
                let log_remote = remote_endpoint_id.clone();
                let path_monitor = ctx_conn.tunnel_tasks.spawn(async move {
                    while let Some(event) = path_events.next().await {
                        if let PathEvent::Selected { remote_addr, .. } = event {
                            tracing::info!(
                                local_endpoint_id = %log_local,
                                remote_endpoint_id = %log_remote,
                                remote_addr = %remote_addr,
                                "iroh QUIC selected path updated"
                            );
                        }
                    }
                });

                // An accept-only shutdown leaves existing sessions running.
                let reason = session::run_iroh(conn, ctx_conn, endpoint.clone()).await;
                drop(endpoint);
                path_monitor.abort();
                tracing::info!(
                    local_endpoint_id = %local_id,
                    remote_endpoint_id = %remote_endpoint_id,
                    reason = %reason,
                    "iroh tunnel session ended"
                );
            });
        }
    });

    IrohServerHandle {
        endpoint,
        cancel,
        task,
        connections,
    }
}
