use std::sync::Arc;

use futures_util::{SinkExt, StreamExt};
use http_body::Body as _;
use hyper::header::{self, HeaderValue};
use hyper::{Method, StatusCode, Version};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio_tungstenite::WebSocketStream;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::handshake::derive_accept_key;
use tokio_tungstenite::tungstenite::protocol::Role;

use crate::node::context::NodeContext;
use crate::node::http::{self, Request, Response, UpgradeSlot};

use crate::node::session::{self, LinkKind};
use crate::pipe_host::{HEARTBEAT_INTERVAL, RELAY_SILENCE_TIMEOUT};

const BUFFER_SIZE: usize = 64 * 1024;

pub fn prepare(mut req: Request, upgrade: UpgradeSlot, ctx: Arc<NodeContext>) -> Response {
    for origin in req.headers().get_all(header::ORIGIN) {
        if std::str::from_utf8(origin.as_bytes())
            .ok()
            .map(str::trim)
            .is_none_or(|value| !is_allowed_origin(value))
        {
            return http::error_response(
                StatusCode::FORBIDDEN,
                "policy_denied",
                "Origin is not allowed",
            );
        }
    }
    let Some(key) = http::header(req.headers(), "sec-websocket-key").filter(|key| {
        !key.is_empty()
            && req.version() == Version::HTTP_11
            && *req.method() == Method::GET
            && http::has_upgrade(req.headers(), "websocket")
            && req.body().is_end_stream()
    }) else {
        return http::error_response(
            StatusCode::BAD_REQUEST,
            "bad_request",
            "WebSocket upgrade required",
        );
    };
    let Ok(accept) = HeaderValue::from_str(&derive_accept_key(key.as_bytes())) else {
        return http::error_response(
            StatusCode::BAD_REQUEST,
            "bad_request",
            "WebSocket upgrade required",
        );
    };
    let on_upgrade = hyper::upgrade::on(&mut req);
    upgrade.arm(on_upgrade, move |io| async move {
        let ws = WebSocketStream::from_raw_socket(io, Role::Server, None).await;
        let reason = run_ws_link(ws, ctx.clone(), ctx.session_token(), LinkKind::Loopback).await;
        tracing::info!(%reason, "Loopback tunnel session closed");
        Ok(())
    });
    http::upgrade_response("websocket", &[(header::SEC_WEBSOCKET_ACCEPT, accept)])
}

#[derive(serde::Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum RelayControl {
    Paired,
    Closed { reason: String },
}

pub(super) fn relay_control(text: &str) -> Result<(), String> {
    match serde_json::from_str(text) {
        Ok(RelayControl::Paired) => Ok(()),
        Ok(RelayControl::Closed { reason }) => Err(reason),
        Err(_) => Err("Invalid relay message".into()),
    }
}

pub(super) async fn run_ws_link<S>(
    ws: WebSocketStream<S>,
    ctx: Arc<NodeContext>,
    cancel: tokio_util::sync::CancellationToken,
    kind: LinkKind,
) -> String
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    pump(ws, kind != LinkKind::Loopback, |transport| async move {
        tokio::select! {
            ()=cancel.cancelled()=>ctx.cancel_reason().to_string(),
            reason=session::run(transport,ctx.clone(),kind)=>reason,
        }
    })
    .await
}

pub(super) async fn pump<S, F>(
    ws: WebSocketStream<S>,
    relay: bool,
    run: impl FnOnce(tokio::io::DuplexStream) -> F,
) -> String
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
    F: Future<Output = String>,
{
    let (mut sink, mut messages) = ws.split();
    let (transport, socket) = tokio::io::duplex(BUFFER_SIZE);
    let (mut output, mut input) = tokio::io::split(socket);
    let receive = async {
        loop {
            let next = if relay {
                match tokio::time::timeout(RELAY_SILENCE_TIMEOUT, messages.next()).await {
                    Ok(next) => next,
                    Err(_) => return Some("relay timed out".to_string()),
                }
            } else {
                messages.next().await
            };
            match next {
                Some(Ok(Message::Binary(bytes))) => {
                    if input.write_all(&bytes).await.is_err() {
                        return None;
                    }
                }
                Some(Ok(Message::Text(text))) if text == "pong" => {}
                Some(Ok(Message::Text(text))) => {
                    return Some(
                        relay_control(&text)
                            .err()
                            .unwrap_or_else(|| "Unexpected relay pairing".into()),
                    );
                }
                Some(Ok(Message::Ping(_) | Message::Pong(_))) => {}
                _ => return Some("link closed".into()),
            }
        }
    };
    let (reason, drain_timed_out) = {
        let transmit = async {
            let mut buffer = vec![0; BUFFER_SIZE];
            let mut heartbeat = tokio::time::interval(HEARTBEAT_INTERVAL);
            loop {
                let message = tokio::select! {
                    result = output.read(&mut buffer) => match result {
                        Ok(0) => return Ok(()),
                        Ok(count) => Message::Binary(buffer.get(..count).unwrap_or_default().to_vec().into()),
                        Err(_) => return Err("link closed"),
                    },
                    _ = heartbeat.tick(), if relay => Message::Text("ping".into()),
                };
                sink.send(message).await.map_err(|_| "link closed")?;
            }
        };
        let serve = run(transport);
        tokio::pin!(transmit);
        tokio::pin!(serve);
        tokio::select! {
            Some(reason) = receive => (reason, false),
            result = &mut transmit => match result {
                Ok(()) => (serve.await, false),
                Err(reason) => (reason.into(), false),
            },
            reason = &mut serve => {
                // Give transmit a short window to flush any final control frame (e.g. Goaway/Error)
                // without hanging indefinitely if the peer stopped reading.
                let timed_out =
                    tokio::time::timeout(std::time::Duration::from_secs(1), &mut transmit)
                        .await
                        .is_err();
                (reason, timed_out)
            }
        }
    };
    if !drain_timed_out {
        let _ = tokio::time::timeout(std::time::Duration::from_secs(1), async {
            if relay {
                let close = serde_json::json!({"type":"close","reason":reason});
                let _ = sink.send(Message::Text(close.to_string().into())).await;
            }
            if sink.close().await.is_ok() && !relay {
                while let Some(Ok(message)) = messages.next().await {
                    if message.is_close() {
                        break;
                    }
                }
            }
        })
        .await;
    }
    reason
}

pub fn is_allowed_origin(origin: &str) -> bool {
    let Ok(url) = url::Url::parse(origin) else {
        return false;
    };
    let Some(host) = url.host_str().map(str::to_ascii_lowercase) else {
        return false;
    };
    match url.scheme() {
        "https" => {
            host == "app.okou.ai"
                || host == "okou.ai"
                || host.ends_with(".okou.ai")
                || host.ends_with(".vm0.ai")
                || host.ends_with(".vm0.dev")
        }
        "http" => host == "localhost" || host == "127.0.0.1",
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::{TcpListener, TcpStream};

    #[tokio::test]
    async fn pump_flushes_final_frame_and_returns_serve_reason() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let client_task = tokio::spawn(async move {
            let tcp = TcpStream::connect(addr).await.unwrap();
            let mut ws = WebSocketStream::from_raw_socket(tcp, Role::Client, None).await;
            let msg = ws.next().await.unwrap().unwrap();
            assert_eq!(msg, Message::Binary(b"goodbye".to_vec().into()));
        });
        let (server_tcp, _) = listener.accept().await.unwrap();
        let ws = WebSocketStream::from_raw_socket(server_tcp, Role::Server, None).await;
        let reason = tokio::time::timeout(
            std::time::Duration::from_secs(5),
            pump(ws, false, |mut io| async move {
                io.write_all(b"goodbye").await.unwrap();
                io.flush().await.unwrap();
                "access_revoked".to_string()
            }),
        )
        .await
        .expect("pump must finish promptly");
        assert_eq!(reason, "access_revoked");
        client_task.await.unwrap();
    }

    #[tokio::test]
    async fn pump_returns_promptly_when_peer_stops_reading() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        // Hold the client socket open without ever reading so the TCP send buffer fills.
        let _stalled_client = TcpStream::connect(addr).await.unwrap();
        let (server_tcp, _) = listener.accept().await.unwrap();
        let ws = WebSocketStream::from_raw_socket(server_tcp, Role::Server, None).await;
        let reason = tokio::time::timeout(
            std::time::Duration::from_secs(4),
            pump(ws, false, |mut io| async move {
                let chunk = vec![b'x'; 64 * 1024];
                // Fill the loopback send/recv buffers until `sink.send` stalls on backpressure.
                for _ in 0..512 {
                    if tokio::time::timeout(
                        std::time::Duration::from_millis(50),
                        io.write_all(&chunk),
                    )
                    .await
                    .is_err()
                    {
                        break;
                    }
                }
                "access_revoked".to_string()
            }),
        )
        .await
        .expect("pump must not hang when transmit is stalled on a non-reading peer");
        assert_eq!(reason, "access_revoked");
    }
}
