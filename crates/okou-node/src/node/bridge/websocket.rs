//! Local loopback WebSocket bridge (`ws://127.0.0.1:0/bridge`) for Chrome.
//!
//! Security handshake before any `bridgeToken` is ever transmitted:
//! 1. Strict HTTP upgrade validation (`path == "/bridge"`, exact `Host: 127.0.0.1:<port>`, strict `Origin`).
//! 2. Browser sends `{ "type": "challenge", "nonce": "<base64url-32B>" }`.
//! 3. Bridge signs `okou-bridge-challenge-v3\n{endpointId}\n{wsPort}\n{origin}\n{nonce}` with Ed25519
//!    and returns `{ "type": "proof", "endpointId", "signature" }`.
//! 4. Only after browser verifies the Ed25519 proof does it send `{ "type": "connect", "bridgeToken" }`.
//! 5. Bridge validates single-use `bridgeToken`, dials exact `claims.target` over `iroh` QUIC,
//!    and switches to the 9-byte binary mux with per-stream flow control and datagrams.

use std::collections::HashMap;
use std::net::{Ipv4Addr, SocketAddr};
use std::str::FromStr;
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;

use bytes::Bytes;
use futures_util::{SinkExt, StreamExt};
use iroh::endpoint::VarInt;
use iroh::{Endpoint, EndpointId};
use serde::{Deserialize, Serialize};
use tokio::io::AsyncWriteExt;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{Notify, mpsc, watch};
use tokio::task::JoinHandle;
use tokio::time::timeout;
use tokio_tungstenite::accept_hdr_async;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::handshake::server::{
    ErrorResponse, Request as WsRequest, Response as WsResponse,
};
use tokio_tungstenite::tungstenite::http::StatusCode;
use tokio_util::sync::CancellationToken;

use super::auth::BridgeAuth;
use super::dial_iroh_target;
use super::mux::{INITIAL_STREAM_WINDOW, MAX_MUX_PAYLOAD, MuxFrame};
use crate::node::iroh::endpoint::{
    apply_relay_urls, build_endpoint_addr, describe_connection_path, wait_relay_online,
};
use crate::node::iroh::identity::IrohIdentity;

const BRIDGE_PATH: &str = "/bridge";
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
const DIAL_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_MUX_STREAMS: usize = 256;
const READ_CHUNK_SIZE: usize = 32 * 1024;
const WS_OUTBOX_CAPACITY: usize = 256;
const STREAM_INBOX_CAPACITY: usize = 64;

#[derive(Debug, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum ClientHandshake {
    Challenge {
        nonce: String,
    },
    #[serde(rename_all = "camelCase")]
    Connect {
        bridge_token: String,
    },
}

#[derive(Debug, Serialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum ServerHandshake {
    #[serde(rename_all = "camelCase")]
    Proof {
        endpoint_id: String,
        signature: String,
    },
    #[serde(rename_all = "camelCase")]
    Connected {
        target_endpoint_id: String,
        path: String,
        remote_addr: String,
        rtt_ms: u64,
    },
    Error {
        code: String,
        message: String,
    },
}

enum StreamInbound {
    Data(Vec<u8>),
    Fin,
    Reset,
}

struct ActiveStream {
    tx: mpsc::Sender<StreamInbound>,
    credit: Arc<AtomicUsize>,
    credit_notify: Arc<Notify>,
    reader_task: JoinHandle<()>,
    writer_task: JoinHandle<()>,
}

/// Running local WebSocket bridge bound strictly to `127.0.0.1:<port>`.
pub struct WebSocketBridge {
    port: u16,
    cancel: CancellationToken,
    task: JoinHandle<()>,
}

impl WebSocketBridge {
    pub async fn start(
        identity: IrohIdentity,
        iroh_endpoint: watch::Receiver<Endpoint>,
        auth: Arc<BridgeAuth>,
        shutdown: CancellationToken,
    ) -> Result<Self, String> {
        let listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)))
            .await
            .map_err(|err| format!("Failed to bind local WebSocket bridge: {err}"))?;
        let port = listener
            .local_addr()
            .map_err(|err| format!("Failed to read WebSocket bridge local addr: {err}"))?
            .port();

        let cancel = shutdown.child_token();
        let loop_cancel = cancel.clone();

        let task = tokio::spawn(async move {
            loop {
                let accepted = tokio::select! {
                    _ = loop_cancel.cancelled() => break,
                    res = listener.accept() => res,
                };
                let Ok((tcp, _peer)) = accepted else {
                    break;
                };
                let _ = tcp.set_nodelay(true);
                let id_conn = identity.clone();
                let ep_conn = iroh_endpoint.borrow().clone();
                let auth_conn = auth.clone();
                let conn_cancel = loop_cancel.child_token();
                tokio::spawn(async move {
                    handle_connection(tcp, port, id_conn, ep_conn, auth_conn, conn_cancel).await;
                });
            }
        });

        tracing::info!(
            ws_port = port,
            "Local WebSocket bridge listening on 127.0.0.1"
        );
        Ok(Self { port, cancel, task })
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    pub async fn shutdown(self) {
        self.cancel.cancel();
        let _ = self.task.await;
    }
}

async fn handle_connection(
    tcp: TcpStream,
    ws_port: u16,
    identity: IrohIdentity,
    iroh_endpoint: Endpoint,
    auth: Arc<BridgeAuth>,
    cancel: CancellationToken,
) {
    let captured_origin = Arc::new(std::sync::Mutex::new(String::new()));
    let origin_slot = captured_origin.clone();
    let auth_hdr = auth.clone();

    let ws_stream = match accept_hdr_async(tcp, move |req: &WsRequest, resp: WsResponse| {
        if req.uri().path() != BRIDGE_PATH {
            return Err(http_reject(StatusCode::NOT_FOUND, "Not found"));
        }
        let host = req.headers().get("host").and_then(|v| v.to_str().ok());
        if !BridgeAuth::is_host_allowed(host, ws_port) {
            tracing::warn!(host = ?host, ws_port, "Rejected WS bridge with invalid Host header");
            return Err(http_reject(StatusCode::FORBIDDEN, "Forbidden host"));
        }
        let origin = req.headers().get("origin").and_then(|v| v.to_str().ok());
        if !auth_hdr.is_origin_allowed(origin) {
            tracing::warn!(origin = ?origin, "Rejected WS bridge from unauthorized origin");
            return Err(http_reject(StatusCode::FORBIDDEN, "Forbidden origin"));
        }
        if let Some(origin_str) = origin {
            *origin_slot.lock().unwrap_or_else(|err| err.into_inner()) =
                origin_str.trim().to_string();
        }
        Ok(resp)
    })
    .await
    {
        Ok(ws) => ws,
        Err(err) => {
            tracing::warn!(error = %err, "WS local bridge upgrade rejected/failed");
            return;
        }
    };

    let origin = captured_origin
        .lock()
        .unwrap_or_else(|err| err.into_inner())
        .clone();
    let (mut ws_tx, mut ws_rx) = ws_stream.split();

    // Phase 1: Ed25519 challenge-response proof BEFORE browser sends bridgeToken.
    let challenge = match timeout(HANDSHAKE_TIMEOUT, read_handshake(&mut ws_rx)).await {
        Ok(Ok(ClientHandshake::Challenge { nonce })) if !nonce.is_empty() && nonce.len() <= 128 => {
            nonce
        }
        _ => {
            let _ = send_handshake(
                &mut ws_tx,
                &ServerHandshake::Error {
                    code: "protocol_error".into(),
                    message: "Expected challenge frame with non-empty nonce".into(),
                },
            )
            .await;
            let _ = ws_tx.close().await;
            return;
        }
    };

    let signature = identity.sign_ws_challenge(ws_port, &origin, &challenge);
    if send_handshake(
        &mut ws_tx,
        &ServerHandshake::Proof {
            endpoint_id: identity.endpoint_id_hex(),
            signature,
        },
    )
    .await
    .is_err()
    {
        return;
    }

    // Phase 2: Receive single-use bridgeToken and dial exact signed target.
    let bridge_token = match timeout(HANDSHAKE_TIMEOUT, read_handshake(&mut ws_rx)).await {
        Ok(Ok(ClientHandshake::Connect { bridge_token })) => bridge_token,
        _ => {
            let _ = send_handshake(
                &mut ws_tx,
                &ServerHandshake::Error {
                    code: "protocol_error".into(),
                    message: "Expected connect frame with bridgeToken".into(),
                },
            )
            .await;
            let _ = ws_tx.close().await;
            return;
        }
    };

    let claims = match auth.verify_connect_token(&bridge_token).await {
        Ok(claims) => claims,
        Err(err) => {
            let _ = send_handshake(
                &mut ws_tx,
                &ServerHandshake::Error {
                    code: err.code.into(),
                    message: err.message,
                },
            )
            .await;
            let _ = ws_tx.close().await;
            return;
        }
    };

    let target_id = match EndpointId::from_str(&claims.target) {
        Ok(id) => id,
        Err(err) => {
            let _ = send_handshake(
                &mut ws_tx,
                &ServerHandshake::Error {
                    code: "invalid_target".into(),
                    message: format!("Invalid target endpointId: {err}"),
                },
            )
            .await;
            let _ = ws_tx.close().await;
            return;
        }
    };

    let target_addr = match build_endpoint_addr(target_id, &claims.relay_urls, &claims.direct_addrs)
    {
        Ok(addr) => addr,
        Err(err) => {
            let _ = send_handshake(
                &mut ws_tx,
                &ServerHandshake::Error {
                    code: "invalid_target".into(),
                    message: err,
                },
            )
            .await;
            let _ = ws_tx.close().await;
            return;
        }
    };
    if !claims.relay_urls.is_empty() {
        let _ = apply_relay_urls(
            &iroh_endpoint,
            &claims.relay_urls,
            claims.relay_token.as_deref(),
        )
        .await;
        let _ = wait_relay_online(&iroh_endpoint, Duration::from_secs(3)).await;
    }

    let (iroh_conn, loopback_ep) = match timeout(
        DIAL_TIMEOUT,
        dial_iroh_target(
            &iroh_endpoint,
            target_id,
            target_addr,
            &claims.relay_urls,
            claims.relay_token.as_deref(),
        ),
    )
    .await
    {
        Ok(Ok(pair)) => pair,
        Ok(Err(err)) => {
            let _ = send_handshake(
                &mut ws_tx,
                &ServerHandshake::Error {
                    code: "target_unreachable".into(),
                    message: err,
                },
            )
            .await;
            let _ = ws_tx.close().await;
            return;
        }
        Err(_) => {
            let _ = send_handshake(
                &mut ws_tx,
                &ServerHandshake::Error {
                    code: "target_timeout".into(),
                    message: "Timed out dialing target iroh endpoint".into(),
                },
            )
            .await;
            let _ = ws_tx.close().await;
            return;
        }
    };

    let path = describe_connection_path(&iroh_conn);
    if send_handshake(
        &mut ws_tx,
        &ServerHandshake::Connected {
            target_endpoint_id: target_id.to_string(),
            path: path.transport_path.to_string(),
            remote_addr: path.remote_addr.clone(),
            rtt_ms: path.rtt_ms,
        },
    )
    .await
    .is_err()
    {
        iroh_conn.close(VarInt::from_u32(0), b"ws_handshake_write_failed");
        if let Some(ep) = loopback_ep {
            ep.close().await;
        }
        return;
    }

    tracing::info!(
        target_endpoint_id = %target_id,
        transport_path = path.transport_path,
        remote_addr = %path.remote_addr,
        rtt_ms = path.rtt_ms,
        "WebSocket local bridge paired with iroh QUIC target"
    );

    // Phase 3: 9-byte binary mux pump.
    run_binary_mux(ws_tx, ws_rx, iroh_conn, cancel).await;
    if let Some(ep) = loopback_ep {
        ep.close().await;
    }
}

async fn run_binary_mux<S, R>(
    mut ws_tx: S,
    mut ws_rx: R,
    iroh_conn: iroh::endpoint::Connection,
    cancel: CancellationToken,
) where
    S: futures_util::Sink<Message> + Unpin + Send + 'static,
    R: futures_util::Stream<Item = Result<Message, tokio_tungstenite::tungstenite::Error>>
        + Unpin
        + Send
        + 'static,
{
    let (outbox_tx, mut outbox_rx) = mpsc::channel::<MuxFrame>(WS_OUTBOX_CAPACITY);
    let writer_cancel = cancel.child_token();
    let ws_writer = tokio::spawn(async move {
        loop {
            let frame = tokio::select! {
                _ = writer_cancel.cancelled() => break,
                frame = outbox_rx.recv() => match frame {
                    Some(frame) => frame,
                    None => break,
                },
            };
            let Ok(bytes) = frame.encode() else {
                continue;
            };
            if ws_tx.send(Message::Binary(bytes.into())).await.is_err() {
                break;
            }
        }
        let _ = ws_tx.close().await;
    });

    // Forward remote QUIC datagrams to WS.
    let dg_iroh = iroh_conn.clone();
    let dg_outbox = outbox_tx.clone();
    let dg_task = tokio::spawn(async move {
        while let Ok(dgram) = dg_iroh.read_datagram().await {
            if dgram.len() <= MAX_MUX_PAYLOAD
                && dg_outbox
                    .send(MuxFrame::Dgram {
                        payload: dgram.to_vec(),
                    })
                    .await
                    .is_err()
            {
                break;
            }
        }
    });

    let mut streams: HashMap<u32, ActiveStream> = HashMap::new();

    loop {
        let next = tokio::select! {
            _ = cancel.cancelled() => break,
            _ = iroh_conn.closed() => break,
            msg = ws_rx.next() => msg,
        };
        let Some(Ok(msg)) = next else {
            break;
        };
        match msg {
            Message::Binary(bytes) => {
                let Ok(frame) = MuxFrame::decode(&bytes) else {
                    break;
                };
                match frame {
                    MuxFrame::Open { stream_id } => {
                        if streams.len() >= MAX_MUX_STREAMS || streams.contains_key(&stream_id) {
                            let _ = outbox_tx
                                .send(MuxFrame::Reset {
                                    stream_id,
                                    reason: "stream_limit_or_duplicate".into(),
                                })
                                .await;
                            continue;
                        }
                        match iroh_conn.open_bi().await {
                            Ok((iroh_send, iroh_recv)) => {
                                let handle = spawn_stream_bridge(
                                    stream_id,
                                    iroh_send,
                                    iroh_recv,
                                    outbox_tx.clone(),
                                );
                                streams.insert(stream_id, handle);
                            }
                            Err(err) => {
                                let _ = outbox_tx
                                    .send(MuxFrame::Reset {
                                        stream_id,
                                        reason: format!("open_failed: {err}"),
                                    })
                                    .await;
                            }
                        }
                    }
                    MuxFrame::Data { stream_id, payload } => {
                        if let Some(active) = streams.get(&stream_id)
                            && active.tx.send(StreamInbound::Data(payload)).await.is_err()
                            && let Some(removed) = streams.remove(&stream_id)
                        {
                            removed.reader_task.abort();
                            removed.writer_task.abort();
                        }
                    }
                    MuxFrame::Fin { stream_id } => {
                        if let Some(active) = streams.get(&stream_id) {
                            let _ = active.tx.send(StreamInbound::Fin).await;
                        }
                    }
                    MuxFrame::Reset { stream_id, .. } => {
                        if let Some(active) = streams.remove(&stream_id) {
                            let _ = active.tx.try_send(StreamInbound::Reset);
                            active.reader_task.abort();
                            active.writer_task.abort();
                        }
                    }
                    MuxFrame::Window {
                        stream_id,
                        increment,
                    } => {
                        if let Some(active) = streams.get(&stream_id) {
                            active
                                .credit
                                .fetch_add(increment as usize, Ordering::AcqRel);
                            active.credit_notify.notify_one();
                        }
                    }
                    MuxFrame::Dgram { payload } => {
                        let _ = iroh_conn.send_datagram(Bytes::from(payload));
                    }
                }
            }
            Message::Ping(_) | Message::Pong(_) => {}
            Message::Close(_) | Message::Text(_) | Message::Frame(_) => break,
        }
    }

    for (_, active) in streams.drain() {
        active.reader_task.abort();
        active.writer_task.abort();
    }
    dg_task.abort();
    drop(outbox_tx);
    iroh_conn.close(VarInt::from_u32(0), b"ws_bridge_closed");
    let _ = ws_writer.await;
}

fn spawn_stream_bridge(
    stream_id: u32,
    mut iroh_send: iroh::endpoint::SendStream,
    mut iroh_recv: iroh::endpoint::RecvStream,
    outbox: mpsc::Sender<MuxFrame>,
) -> ActiveStream {
    let (tx, mut rx) = mpsc::channel::<StreamInbound>(STREAM_INBOX_CAPACITY);
    let credit = Arc::new(AtomicUsize::new(INITIAL_STREAM_WINDOW));
    let credit_notify = Arc::new(Notify::new());

    let outbox_writer = outbox.clone();
    let writer_task = tokio::spawn(async move {
        while let Some(msg) = rx.recv().await {
            match msg {
                StreamInbound::Data(payload) => {
                    let len = payload.len();
                    if iroh_send.write_all(&payload).await.is_err() {
                        let _ = outbox_writer
                            .send(MuxFrame::Reset {
                                stream_id,
                                reason: "write_failed".into(),
                            })
                            .await;
                        return;
                    }
                    if len > 0 {
                        let _ = outbox_writer
                            .send(MuxFrame::Window {
                                stream_id,
                                increment: len as u32,
                            })
                            .await;
                    }
                }
                StreamInbound::Fin => {
                    let _ = iroh_send.shutdown().await;
                    return;
                }
                StreamInbound::Reset => {
                    let _ = iroh_send.reset(VarInt::from_u32(0));
                    return;
                }
            }
        }
        let _ = iroh_send.shutdown().await;
    });

    let read_credit = credit.clone();
    let read_notify = credit_notify.clone();
    let reader_task = tokio::spawn(async move {
        let mut buf = vec![0u8; READ_CHUNK_SIZE];
        loop {
            let available = loop {
                let current = read_credit.load(Ordering::Acquire);
                if current > 0 {
                    break current;
                }
                read_notify.notified().await;
            };
            let max_read = available.min(READ_CHUNK_SIZE);
            let Some(slice) = buf.get_mut(..max_read) else {
                break;
            };
            match iroh_recv.read(slice).await {
                Ok(None) | Ok(Some(0)) => {
                    let _ = outbox.send(MuxFrame::Fin { stream_id }).await;
                    break;
                }
                Ok(Some(n)) => {
                    read_credit.fetch_sub(n, Ordering::AcqRel);
                    let Some(data) = slice.get(..n) else {
                        break;
                    };
                    if outbox
                        .send(MuxFrame::Data {
                            stream_id,
                            payload: data.to_vec(),
                        })
                        .await
                        .is_err()
                    {
                        break;
                    }
                }
                Err(err) => {
                    let _ = outbox
                        .send(MuxFrame::Reset {
                            stream_id,
                            reason: format!("read_failed: {err}"),
                        })
                        .await;
                    break;
                }
            }
        }
    });

    ActiveStream {
        tx,
        credit,
        credit_notify,
        reader_task,
        writer_task,
    }
}

async fn read_handshake<R>(ws_rx: &mut R) -> Result<ClientHandshake, String>
where
    R: futures_util::Stream<Item = Result<Message, tokio_tungstenite::tungstenite::Error>> + Unpin,
{
    while let Some(item) = ws_rx.next().await {
        match item.map_err(|err| err.to_string())? {
            Message::Text(text) => {
                return serde_json::from_str(text.as_str()).map_err(|err| err.to_string());
            }
            Message::Ping(_) | Message::Pong(_) => continue,
            _ => return Err("Expected JSON text handshake frame".to_string()),
        }
    }
    Err("WebSocket closed before handshake completed".to_string())
}

async fn send_handshake<S>(ws_tx: &mut S, value: &ServerHandshake) -> Result<(), String>
where
    S: futures_util::Sink<Message> + Unpin,
{
    let text = serde_json::to_string(value).map_err(|err| err.to_string())?;
    ws_tx
        .send(Message::Text(text.into()))
        .await
        .map_err(|_| "Failed sending WS handshake message".to_string())
}

fn http_reject(status: StatusCode, body: &str) -> ErrorResponse {
    tokio_tungstenite::tungstenite::http::Response::builder()
        .status(status)
        .body(Some(body.to_string()))
        .unwrap_or_else(|_| ErrorResponse::new(Some(body.to_string())))
}
