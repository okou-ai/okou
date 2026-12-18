//! Inbound `iroh` QUIC accept loop for Okou Tunnel v3.

use std::sync::Arc;

use futures_util::StreamExt;
use iroh::Endpoint;
use iroh::endpoint::{PathEvent, VarInt};
use tokio::task::JoinHandle;
use tokio_util::sync::CancellationToken;

use super::TUNNEL_V3_ALPN;
use super::endpoint::describe_connection_path;
use crate::node::context::NodeContext;
use crate::node::sandbox::Publication;
use crate::node::session;

/// Handle to a running inbound `iroh` QUIC accept loop.
pub struct IrohServerHandle {
    endpoint: Endpoint,
    cancel: CancellationToken,
    task: JoinHandle<()>,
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
    spawn_server_inner(endpoint, ctx, None, shutdown)
}

/// Spawns an inbound `iroh` QUIC accept loop dedicated to a Sandbox [`Publication`].
pub fn spawn_server_sandbox(
    endpoint: Endpoint,
    ctx: Arc<NodeContext>,
    publication: Arc<Publication>,
    shutdown: CancellationToken,
) -> IrohServerHandle {
    spawn_server_inner(endpoint, ctx, Some(publication), shutdown)
}

fn spawn_server_inner(
    endpoint: Endpoint,
    ctx: Arc<NodeContext>,
    sandbox_publication: Option<Arc<Publication>>,
    shutdown: CancellationToken,
) -> IrohServerHandle {
    let cancel = CancellationToken::new();
    let local_endpoint_id = endpoint.id().to_string();
    let loop_endpoint = endpoint.clone();
    let loop_cancel = cancel.clone();

    let task = tokio::spawn(async move {
        loop {
            let incoming = tokio::select! {
                _ = shutdown.cancelled() => {
                    // Each Sandbox publication owns its endpoint. Flush QUIC
                    // CONNECTION_CLOSE before dropping the last endpoint handle.
                    if sandbox_publication.is_some() {
                        loop_endpoint.close().await;
                    }
                    break;
                }
                _ = loop_cancel.cancelled() => break,
                incoming = loop_endpoint.accept() => match incoming {
                    Some(incoming) => incoming,
                    None => break,
                },
            };

            let ctx_conn = ctx.clone();
            let endpoint = loop_endpoint.clone();
            let local_id = local_endpoint_id.clone();
            let publication_conn = sandbox_publication.clone();
            tokio::spawn(async move {
                let conn = match incoming.await {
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
                let path_monitor = tokio::spawn(async move {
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

                let reason = match publication_conn {
                    Some(publication) => {
                        session::run_iroh_sandbox(conn, ctx_conn, publication).await
                    }
                    None => session::run_iroh(conn, ctx_conn, endpoint).await,
                };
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
    }
}
