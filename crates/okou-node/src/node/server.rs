//! Loopback listener for the node port.

use std::net::{Ipv4Addr, SocketAddr};
use std::sync::Arc;

use tokio::net::TcpListener;

use crate::node::context::NodeContext;
use crate::node::services;

pub const PREFERRED_PORT: u16 = 43127;

/// Binds `127.0.0.1:43127`, falling back to an ephemeral port when it is taken.
pub async fn bind(preferred: u16) -> std::io::Result<TcpListener> {
    let loopback = Ipv4Addr::LOCALHOST;
    match TcpListener::bind(SocketAddr::from((loopback, preferred))).await {
        Ok(listener) => Ok(listener),
        Err(err) => {
            tracing::warn!(error = %err, port = preferred, "Node port unavailable; using an ephemeral port");
            TcpListener::bind(SocketAddr::from((loopback, 0))).await
        }
    }
}

/// Accepts connections until the node shuts down.
pub async fn serve(listener: TcpListener, ctx: Arc<NodeContext>) {
    if let Ok(addr) = listener.local_addr() {
        ctx.set_port(addr.port());
    }
    // Read the login shell environment before the first script needs it.
    let warm = ctx.clone();
    tokio::spawn(async move {
        warm.shell_env().await;
    });
    let shutdown = ctx.shutdown_token();
    loop {
        let accepted = tokio::select! {
            () = shutdown.cancelled() => return,
            accepted = listener.accept() => accepted,
        };
        match accepted {
            Ok((stream, _)) => {
                let Ok(lease) = ctx.loopback.clone().try_read_owned() else {
                    break;
                };
                let ctx = ctx.clone();
                tokio::spawn(async move {
                    let _lease = lease;
                    if let Err(err) = services::serve(stream, ctx).await {
                        tracing::warn!(error = %err, "Node connection failed");
                    }
                });
            }
            Err(err) => {
                tracing::warn!(error = %err, "Node accept failed");
                tokio::time::sleep(std::time::Duration::from_millis(100)).await;
            }
        }
    }
}
