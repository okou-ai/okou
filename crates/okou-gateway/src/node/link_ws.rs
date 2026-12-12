//! Loopback WebSocket link (`GET /v1/tunnel`). No L2: frames carry `seq = 0`.

use std::io;
use std::sync::Arc;

use futures_util::{SinkExt, StreamExt};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::mpsc;
use tokio_tungstenite::WebSocketStream;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::handshake::derive_accept_key;
use tokio_tungstenite::tungstenite::protocol::Role;

use crate::node::context::NodeContext;
use crate::node::http::{self, Request};
use crate::node::legacy::is_allowed_origin;
use crate::node::session::{self, LinkIo};

const LINK_CAPACITY: usize = 64;

pub async fn accept<S>(mut io: S, request: Request, ctx: Arc<NodeContext>) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    if let Some(origin) = request.header("origin")
        && !is_allowed_origin(origin)
    {
        return http::write_error(&mut io, 403, "policy_denied", "Origin is not allowed").await;
    }
    let Some(key) = request
        .header("sec-websocket-key")
        .filter(|_| request.method == "GET" && request.has_upgrade("websocket"))
    else {
        return http::write_error(&mut io, 400, "bad_request", "WebSocket upgrade required").await;
    };
    http::write_head(
        &mut io,
        101,
        &[
            ("Upgrade", "websocket".to_string()),
            ("Connection", "Upgrade".to_string()),
            ("Sec-WebSocket-Accept", derive_accept_key(key.as_bytes())),
        ],
    )
    .await?;
    let ws = WebSocketStream::from_raw_socket(io, Role::Server, None).await;
    let reason = run_ws_link(ws, ctx.clone(), ctx.session_token()).await;
    tracing::info!(%reason, "Loopback tunnel session closed");
    Ok(())
}

/// Adapts a WebSocket (one binary message per frame) into a session link.
pub async fn run_ws_link<S>(
    ws: WebSocketStream<S>,
    ctx: Arc<NodeContext>,
    cancel: tokio_util::sync::CancellationToken,
) -> String
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    let (mut sink, mut stream) = ws.split();
    let (to_link_tx, mut to_link_rx) = mpsc::channel::<Vec<u8>>(LINK_CAPACITY);
    let (from_link_tx, from_link_rx) = mpsc::unbounded_channel::<Vec<u8>>();
    let writer = tokio::spawn(async move {
        while let Some(bytes) = to_link_rx.recv().await {
            if sink.send(Message::Binary(bytes.into())).await.is_err() {
                break;
            }
        }
        let _ = sink.close().await;
    });
    let reader = tokio::spawn(async move {
        while let Some(message) = stream.next().await {
            match message {
                Ok(Message::Binary(bytes)) => {
                    if from_link_tx.send(bytes.to_vec()).is_err() {
                        break;
                    }
                }
                Ok(Message::Close(_)) | Err(_) => break,
                Ok(_) => {}
            }
        }
    });
    let reason = session::run(
        LinkIo {
            tx: to_link_tx,
            rx: from_link_rx,
        },
        ctx,
        cancel,
        session::LinkKind::Loopback,
    )
    .await;
    reader.abort();
    let _ = writer.await;
    reason
}
