use std::sync::Arc;

use futures_util::{SinkExt, StreamExt};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio_tungstenite::WebSocketStream;
use tokio_tungstenite::tungstenite::Message;

use crate::node::carrier;
use crate::node::context::NodeContext;

use crate::node::session::{self, LinkKind};
use crate::pipe_host::{HEARTBEAT_INTERVAL, RELAY_SILENCE_TIMEOUT};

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
    pump(ws, |transport| async move {
        tokio::select! {
            ()=cancel.cancelled()=>ctx.cancel_reason().to_string(),
            reason=session::run(transport,ctx.clone(),kind)=>reason,
        }
    })
    .await
}

pub(super) async fn pump<S, F>(
    ws: WebSocketStream<S>,
    run: impl FnOnce(tokio::io::DuplexStream) -> F,
) -> String
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
    F: Future<Output = String>,
{
    let (mut sink, mut messages) = ws.split();
    let outcome = {
        let sink = &mut sink;
        let messages = &mut messages;
        carrier::run_bridge(
            carrier::DRAIN_TIMEOUT,
            |mut input| async move {
                loop {
                    let next = {
                        match tokio::time::timeout(RELAY_SILENCE_TIMEOUT, messages.next()).await {
                            Ok(next) => next,
                            Err(_) => return Some("relay timed out".to_string()),
                        }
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
            },
            |mut output| async move {
                let mut buffer = vec![0; carrier::BRIDGE_BUFFER_BYTES];
                let mut heartbeat = tokio::time::interval(HEARTBEAT_INTERVAL);
                loop {
                    let message = tokio::select! {
                        result = output.read(&mut buffer) => match result {
                            Ok(0) => return Ok(()),
                            Ok(count) => Message::Binary(buffer.get(..count).unwrap_or_default().to_vec().into()),
                            Err(_) => return Err("link closed".to_string()),
                        },
                        _ = heartbeat.tick() => Message::Text("ping".into()),
                    };
                    sink.send(message)
                        .await
                        .map_err(|_| "link closed".to_string())?;
                }
            },
            run,
        )
        .await
    };
    if outcome.termination.should_graceful_close() {
        let _ = tokio::time::timeout(carrier::DRAIN_TIMEOUT, async {
            let close = serde_json::json!({"type":"close","reason":outcome.value});
            let _ = sink.send(Message::Text(close.to_string().into())).await;
            // Dropping TCP with unread inbound bytes can reset the connection
            // and discard the final GoAway or ticket error. Finish the close
            // handshake within the existing drain deadline.
            if sink.close().await.is_ok() {
                while let Some(Ok(message)) = messages.next().await {
                    if message.is_close() {
                        break;
                    }
                }
            }
        })
        .await;
    }
    outcome.value
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::{TcpListener, TcpStream};
    use tokio_tungstenite::tungstenite::protocol::Role;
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
            pump(ws, |mut io| async move {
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

    #[tokio::test]
    async fn pump_relay_sends_close_message_after_draining_final_frame() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let client_task = tokio::spawn(async move {
            let tcp = TcpStream::connect(addr).await.unwrap();
            let mut ws = WebSocketStream::from_raw_socket(tcp, Role::Client, None).await;
            let mut saw_binary = false;
            let mut saw_close_json = false;
            while let Some(Ok(msg)) = ws.next().await {
                match msg {
                    Message::Binary(bytes) if bytes.as_ref() == b"goodbye" => saw_binary = true,
                    Message::Text(text) if text == "ping" => {}
                    Message::Text(text) => {
                        let parsed: serde_json::Value = serde_json::from_str(&text).unwrap();
                        assert_eq!(parsed["type"], "close");
                        assert_eq!(parsed["reason"], "access_revoked");
                        saw_close_json = true;
                        break;
                    }
                    _ => {}
                }
            }
            assert!(saw_binary, "expected drained binary frame before close");
            assert!(saw_close_json, "expected relay close control message");
        });
        let (server_tcp, _) = listener.accept().await.unwrap();
        let ws = WebSocketStream::from_raw_socket(server_tcp, Role::Server, None).await;
        let reason = tokio::time::timeout(
            std::time::Duration::from_secs(5),
            pump(ws, |mut io| async move {
                io.write_all(b"goodbye").await.unwrap();
                io.flush().await.unwrap();
                "access_revoked".to_string()
            }),
        )
        .await
        .expect("relay pump must finish promptly");
        assert_eq!(reason, "access_revoked");
        client_task.await.unwrap();
    }
}
