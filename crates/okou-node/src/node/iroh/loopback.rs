//! Chrome adapter. The first socket owns one dial and carries cancellations
//! even when a data socket is blocked on flow control. No local frames go on QUIC.
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use futures_util::{FutureExt, Sink, SinkExt, StreamExt, stream::FuturesUnordered};
use iroh::endpoint::{Connection, ReadError, VarInt, WriteError};
use iroh::{TransportAddr, Watcher};
use serde::Deserialize;
use serde_json::json;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{Mutex, Semaphore, mpsc};
use tokio::task::JoinSet;
use tokio::time::{Instant, timeout, timeout_at};
use tokio_tungstenite::tungstenite::{
    Message,
    handshake::server::{Request, Response},
    http::StatusCode,
    protocol::{CloseFrame, WebSocketConfig, frame::coding::CloseCode},
};
use tokio_tungstenite::{WebSocketStream, accept_hdr_async_with_config};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use super::endpoint::{IrohEndpointConfig, build_endpoint, build_endpoint_addr, dial_endpoint};
use super::identity::IrohIdentity;
use crate::node::{
    context::NodeContext,
    session::MAX_STREAMS,
    ticket::{Service, TicketError},
};

const ADDRESS: &str = "127.0.0.1:18443";
const HANDSHAKE: Duration = Duration::from_secs(15);
const CHUNK: usize = 64 * 1024;
const WINDOW: usize = 16;
type Socket = WebSocketStream<TcpStream>;
type Sessions = Arc<Mutex<HashMap<Uuid, mpsc::Sender<Socket>>>>;

pub(crate) async fn start(
    ctx: Arc<NodeContext>,
    identity: IrohIdentity,
    shutdown: CancellationToken,
) -> Option<tokio_util::task::AbortOnDropHandle<()>> {
    start_on(ADDRESS, ctx, identity, shutdown).await
}

async fn start_on(
    address: &str,
    ctx: Arc<NodeContext>,
    identity: IrohIdentity,
    shutdown: CancellationToken,
) -> Option<tokio_util::task::AbortOnDropHandle<()>> {
    let listener = match TcpListener::bind(address).await {
        Ok(listener) => listener,
        Err(error) => {
            tracing::warn!(%error, "Local browser bridge unavailable");
            return None;
        }
    };
    Some(tokio_util::task::AbortOnDropHandle::new(tokio::spawn(
        async move {
            let sessions = Sessions::default();
            let mut tasks = JoinSet::new();
            loop {
                tokio::select! {
                    _ = shutdown.cancelled() => break,
                    Some(_) = tasks.join_next() => {}
                    accepted = listener.accept(), if tasks.len() < 2 * MAX_STREAMS => {
                        let Ok((tcp, _)) = accepted else { break };
                        if let Some(device_id) = ctx.node_id() {
                            tasks.spawn(handle(tcp, device_id, ctx.clone(), identity.clone(), sessions.clone()));
                        }
                    }
                }
            }
        },
    )))
}

#[derive(Deserialize)]
#[serde(untagged, deny_unknown_fields)]
enum Open {
    Dial { challenge: Uuid },
    Stream { session: Uuid },
}

async fn read<T: serde::de::DeserializeOwned>(ws: &mut Socket) -> Option<T> {
    let Message::Text(text) = ws.next().await?.ok()? else {
        return None;
    };
    serde_json::from_str(&text).ok()
}

async fn accept(tcp: TcpStream) -> Option<(Socket, Open)> {
    tcp.set_nodelay(true).ok()?;
    let host = tcp.local_addr().ok()?.to_string();
    let config = WebSocketConfig::default()
        .read_buffer_size(8192)
        .max_frame_size(Some(CHUNK))
        .max_message_size(Some(CHUNK));
    let mut ws = accept_hdr_async_with_config(
        tcp,
        |req: &Request, res: Response| {
            let headers = req.headers();
            if req.uri() == "/v3/window"
                && headers.get("host").is_some_and(|h| h == host.as_str())
                && headers
                    .get("origin")
                    .is_some_and(|o| o == "https://app.okou.ai")
                && headers.get_all("origin").iter().count() == 1
            {
                Ok(res)
            } else {
                let mut denied = tokio_tungstenite::tungstenite::http::Response::new(None);
                *denied.status_mut() = StatusCode::FORBIDDEN;
                Err(denied)
            }
        },
        Some(config),
    )
    .await
    .ok()?;
    let open = read(&mut ws).await?;
    Some((ws, open))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Dial {
    node_id: String,
    ticket: String,
    relay_token: Option<String>,
}

// Older pages already treat a close as a failed exchange. Never send raw
// errors here: they can include addresses or credentials.
async fn reject_dial(ws: &mut Socket, reason: &'static str) {
    let _ = ws
        .close(Some(CloseFrame {
            code: CloseCode::Library(4000),
            reason: reason.into(),
        }))
        .await;
}

async fn authorize(
    ws: &mut Socket,
    ctx: &NodeContext,
    device_id: &str,
    nonce: Uuid,
) -> Result<(iroh::Endpoint, iroh::EndpointAddr), &'static str> {
    // Dial only the signed target, never arbitrary URLs supplied by a web page.
    let request: Dial = read(ws).await.ok_or("invalid_dial")?;
    let claims = ctx
        .keys
        .verify(&request.ticket, &request.node_id)
        .await
        .map_err(TicketError::code)?;
    let grant = claims.bridge.ok_or("bridge_grant_missing")?;
    if nonce != grant.nonce {
        return Err("nonce_mismatch");
    }
    if claims.service != Some(Service::Control) {
        return Err("wrong_service");
    }
    if ctx.node_id().as_deref() != Some(device_id) {
        return Err("host_changed");
    }
    let target_id = claims
        .endpoint_id
        .and_then(|id| id.parse().ok())
        .ok_or("invalid_target")?;
    let target = build_endpoint_addr(target_id, &grant.relay_urls, &grant.direct_addrs)
        .map_err(|_| "invalid_routes")?;
    // Isolate browser credentials from the resident host, including self-dials.
    let endpoint = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: grant.relay_urls,
            relay_auth_token: request.relay_token,
            ..Default::default()
        },
    )
    .await
    .map_err(|_| "endpoint_setup_failed")?;
    Ok((endpoint, target))
}

async fn handle(
    tcp: TcpStream,
    device_id: String,
    ctx: Arc<NodeContext>,
    identity: IrohIdentity,
    sessions: Sessions,
) {
    let Ok(Some((mut ws, open))) = timeout(HANDSHAKE, accept(tcp)).await else {
        return;
    };
    let challenge = match open {
        Open::Stream { session } => {
            if let Some(tx) = sessions.lock().await.get(&session) {
                let _ = tx.try_send(ws);
            }
            return;
        }
        Open::Dial { challenge } => challenge,
    };
    let revoke = ctx.session_token();
    let deadline = Instant::now() + HANDSHAKE;
    let nonce = Uuid::new_v4();
    let proof = format!("okou-loopback-v3\n{device_id}\n{challenge}\n{nonce}");
    let signature = identity.secret_key().sign(proof.as_bytes());
    let reply = json!({
        "hostId": device_id, "nonce": nonce, "signature": URL_SAFE_NO_PAD.encode(signature.to_bytes())
    });
    let Ok(Ok(())) = timeout_at(deadline, ws.send(Message::text(reply.to_string()))).await else {
        return;
    };
    let (endpoint, target) =
        match timeout_at(deadline, authorize(&mut ws, &ctx, &device_id, nonce)).await {
            Ok(Ok(authorized)) => authorized,
            Ok(Err(reason)) => return reject_dial(&mut ws, reason).await,
            Err(_) => return reject_dial(&mut ws, "authorization_timeout").await,
        };
    tokio::select! {
        _ = revoke.cancelled() => reject_dial(&mut ws, ctx.cancel_reason()).await,
        _ = ws.next() => {}
        result = dial_endpoint(&endpoint, target) => match result {
            Ok(conn) => serve(ws, &endpoint, conn, sessions, revoke.clone()).await,
            Err(reason) => reject_dial(&mut ws, reason).await,
        }
    }
    endpoint.close().await;
}

// Match the WASM network sample. Never expose a peer IP or a relay credential.
pub(super) fn network(endpoint: &iroh::Endpoint, conn: &Connection) -> serde_json::Value {
    let paths = conn.paths();
    let path = paths.iter().find(|p| p.is_selected());
    let homes = endpoint.home_relay_status().get();
    json!({
        "direct": path.as_ref().is_some_and(|p| p.is_ip()),
        "rttMs": path.as_ref().map(|p| p.rtt().as_secs_f64() * 1000.0),
        "homeRelay": homes.iter().find(|s| s.is_connected()).and_then(|s| s.url().host_str()),
        "pathRelay": path.and_then(|p| match p.remote_addr() {
            TransportAddr::Relay(url) => url.host_str().map(str::to_owned),
            _ => None,
        }),
    })
}

struct StreamControl {
    cancel: CancellationToken,
    window: Semaphore,
}

impl StreamControl {
    fn new() -> Self {
        Self {
            cancel: CancellationToken::new(),
            window: Semaphore::new(WINDOW),
        }
    }

    fn acknowledge(&self) {
        if self.window.available_permits() <= WINDOW / 2 {
            self.window.add_permits(WINDOW / 2);
        }
    }
}

// Only report fixed reasons. Never hold a session or a reset behind a blocked socket.
fn interrupt(ws: &mut (impl Sink<Message> + Unpin), reason: &'static str) {
    let close = Message::Close(Some(CloseFrame {
        code: CloseCode::Library(4001),
        reason: reason.into(),
    }));
    let _ = ws.send(close).now_or_never();
}

async fn serve(
    mut ws: Socket,
    endpoint: &iroh::Endpoint,
    conn: Connection,
    sessions: Sessions,
    revoke: CancellationToken,
) {
    let session = Uuid::new_v4();
    let key = Uuid::new_v4();
    let (tx, mut incoming) = mpsc::channel(MAX_STREAMS);
    sessions.lock().await.insert(session, tx);
    if ws
        .send(Message::text(
            json!({"session":session,"key":key,"network":network(endpoint,&conn)}).to_string(),
        ))
        .await
        .is_ok()
    {
        let mut streams = FuturesUnordered::new();
        let mut active = HashMap::<Uuid, Arc<StreamControl>>::new();
        loop {
            tokio::select! {
                _ = revoke.cancelled() => {
                    interrupt(&mut ws, "session_ended");
                    break;
                }
                _ = conn.closed() => {
                    interrupt(&mut ws, "connection_closed");
                    break;
                }
                command = read::<String>(&mut ws) => {
                    let Some(command) = command else { break };
                    if command == "stats" {
                        if ws.send(Message::text(network(endpoint, &conn).to_string())).await.is_err() {
                            break;
                        }
                    } else if let Some(ack) = command.strip_prefix("ack:") {
                        if let Ok(id) = Uuid::parse_str(ack) && let Some(stream) = active.get(&id) {
                            stream.acknowledge();
                        }
                    } else if let Ok(id) = Uuid::parse_str(&command) && let Some(stream) = active.get(&id) {
                        stream.cancel.cancel();
                    }
                }
                Some(id) = streams.next() => { active.remove(&id); }
                Some(socket) = incoming.recv(), if active.len() <= MAX_STREAMS => {
                    let id = Uuid::new_v4();
                    let stream = Arc::new(StreamControl::new());
                    active.insert(id, stream.clone());
                    streams.push(forward(&conn, socket, key, id, stream));
                }
            }
        }
    }
    sessions.lock().await.remove(&session);
    conn.close(VarInt::from_u32(0), b"browser closed");
}

async fn forward(
    conn: &Connection,
    mut ws: Socket,
    key: Uuid,
    id: Uuid,
    control: Arc<StreamControl>,
) -> Uuid {
    // Prove this socket belongs to the same listener before receiving any V3 bytes.
    if ws
        .send(Message::text(json!({"key":key,"id":id}).to_string()))
        .await
        .is_err()
    {
        return id;
    }
    let (mut send, mut recv) = match control.cancel.run_until_cancelled(conn.open_bi()).await {
        Some(Ok(pair)) => pair,
        Some(Err(_)) => {
            interrupt(&mut ws, "connection_closed");
            return id;
        }
        None => return id,
    };
    let (mut sink, mut source) = ws.split();
    let upload = async {
        while let Some(Ok(Message::Binary(bytes))) = source.next().await {
            if bytes.is_empty() {
                return send.finish().map_err(|_| "forward_failed");
            }
            match send.write_all(&bytes).await {
                Ok(()) => {}
                Err(WriteError::Stopped(_)) => return Ok(()),
                Err(WriteError::ConnectionLost(_)) => return Err("connection_closed"),
                Err(_) => return Err("forward_failed"),
            }
        }
        Err("forward_failed")
    };
    let download = async {
        // Coalesce available QUIC packets without waiting for the buffer to fill.
        let mut buf = vec![0; CHUNK];
        loop {
            // Stop reading QUIC while the browser consumer is behind. The
            // control socket can still return credit or interrupt both halves.
            control
                .window
                .acquire()
                .await
                .map_err(|_| "forward_failed")?
                .forget();
            let n = match recv.read(&mut buf).await {
                Ok(Some(n)) => n,
                Ok(None) => break,
                Err(ReadError::Reset(_)) => return Err("stream_reset"),
                Err(ReadError::ConnectionLost(_)) => return Err("connection_closed"),
                Err(_) => return Err("forward_failed"),
            };
            let chunk = buf.get(..n).ok_or("forward_failed")?;
            sink.send(Message::Binary(bytes::Bytes::copy_from_slice(chunk)))
                .await
                .map_err(|_| "forward_failed")?;
        }
        sink.send(Message::Binary(Default::default()))
            .await
            .map_err(|_| "forward_failed")
    };
    let result = control
        .cancel
        .run_until_cancelled(async { tokio::try_join!(upload, download) })
        .await;
    if let Some(Ok(_)) = result {
        let _ = sink.close().await;
    } else {
        let code = VarInt::from_u32(1);
        let _ = send.reset(code);
        let _ = recv.stop(code);
        if let Some(Err(reason)) = result {
            interrupt(&mut sink, reason);
        }
    }
    id
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::node::iroh::endpoint::test_pair;
    use tokio_tungstenite::{
        client_async,
        tungstenite::{client::IntoClientRequest, http::Uri},
    };

    async fn connect(
        listener: &TcpListener,
        origin: &'static str,
        path: &'static str,
    ) -> Option<Socket> {
        let addr = listener.local_addr().unwrap();
        let mut req = Uri::builder()
            .scheme("ws")
            .authority(addr.to_string())
            .path_and_query(path)
            .build()
            .unwrap()
            .into_client_request()
            .unwrap();
        req.headers_mut().insert("Origin", origin.parse().unwrap());
        let tcp = TcpStream::connect(addr).await.unwrap();
        Some(client_async(req, tcp).await.ok()?.0)
    }

    async fn sockets(origin: &'static str, path: &'static str) -> Option<(Socket, Socket)> {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (client, server) = tokio::join!(
            async {
                let mut ws = connect(&listener, origin, path).await?;
                ws.send(Message::text(json!({"session":Uuid::new_v4()}).to_string()))
                    .await
                    .unwrap();
                Some(ws)
            },
            async { accept(listener.accept().await.unwrap().0).await }
        );
        let (socket, _) = server?;
        Some((client?, socket))
    }

    #[tokio::test]
    async fn rejects_other_websites_before_they_can_probe_the_node() {
        assert!(
            sockets("https://app.okou.ai.example.org", "/v3/window")
                .await
                .is_none()
        );
        assert!(sockets("null", "/v3/window").await.is_none());
    }

    async fn rejected_dial(request: Option<serde_json::Value>) -> Message {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let dir = tempfile::tempdir().unwrap();
        let ctx = test_context(&dir);
        let server = async {
            handle(
                listener.accept().await.unwrap().0,
                ctx.node_id().unwrap(),
                ctx,
                IrohIdentity::ephemeral(),
                Sessions::default(),
            )
            .await;
        };
        let browser = async {
            let mut ws = connect(&listener, "https://app.okou.ai", "/v3/window")
                .await
                .unwrap();
            ws.send(Message::text(
                json!({"challenge": Uuid::new_v4()}).to_string(),
            ))
            .await
            .unwrap();
            let proof = read::<serde_json::Value>(&mut ws).await.unwrap();
            assert!(proof["nonce"].is_string());
            if let Some(request) = request {
                ws.send(Message::text(request.to_string())).await.unwrap();
            } else {
                // The browser is still waiting for the API to issue a ticket.
                raw_http_test_support::clock::advance_timer_phase(HANDSHAKE).await;
            }
            ws.next().await.unwrap().unwrap()
        };
        tokio::join!(server, browser).1
    }

    #[tokio::test]
    async fn rejected_ticket_closes_with_only_the_verifier_code() {
        let request = json!({"nodeId": "target", "ticket": "bad-ticket", "relayToken": "private"});
        assert_eq!(
            rejected_dial(Some(request)).await,
            Message::Close(Some(CloseFrame {
                code: CloseCode::Library(4000),
                reason: "ticket_invalid".into(),
            }))
        );
    }

    #[tokio::test]
    async fn missing_dial_reports_authorization_timeout() {
        assert_eq!(
            rejected_dial(None).await,
            Message::Close(Some(CloseFrame {
                code: CloseCode::Library(4000),
                reason: "authorization_timeout".into(),
            }))
        );
    }

    #[tokio::test]
    async fn windowed_stream_resumes_on_credit_and_can_reset_at_zero_credit() {
        let (host, client, conn, remote) = test_pair().await;
        let sessions = Sessions::default();
        let (mut commands, bridge) = sockets("https://app.okou.ai", "/v3/window").await.unwrap();
        let stop = CancellationToken::new();
        let server = serve(bridge, &client, conn, sessions.clone(), stop.clone());
        let exchange = async {
            let ready = read::<serde_json::Value>(&mut commands).await.unwrap();
            let session: Uuid = serde_json::from_value(ready["session"].clone()).unwrap();
            let (mut ws, socket) = sockets("https://app.okou.ai", "/v3/window").await.unwrap();
            sessions
                .lock()
                .await
                .get(&session)
                .unwrap()
                .try_send(socket)
                .unwrap();
            let ack = read::<serde_json::Value>(&mut ws).await.unwrap();
            let id = ack["id"].as_str().unwrap();
            ws.send(Message::binary(b"open".as_slice())).await.unwrap();
            let (mut reply, mut input) = remote.accept_bi().await.unwrap();
            // Round trips keep QUIC from coalescing frames. Exhaust the
            // initial window, replenish it once, then cancel at zero credit.
            for i in 0..WINDOW + WINDOW / 2 {
                let byte = [u8::try_from(i).unwrap()];
                reply.write_all(&byte).await.unwrap();
                if i == WINDOW {
                    assert!(
                        timeout(Duration::from_millis(100), ws.next())
                            .await
                            .is_err()
                    );
                    commands
                        .send(Message::text(json!(format!("ack:{id}")).to_string()))
                        .await
                        .unwrap();
                }
                assert_eq!(
                    ws.next().await.unwrap().unwrap().into_data(),
                    byte.as_slice()
                );
            }
            commands
                .send(Message::text(json!(id).to_string()))
                .await
                .unwrap();
            assert!(matches!(
                input.read_to_end(16).await,
                Err(iroh::endpoint::ReadToEndError::Read(
                    iroh::endpoint::ReadError::Reset(_)
                ))
            ));
            stop.cancel();
        };
        timeout(HANDSHAKE, async { tokio::join!(server, exchange) })
            .await
            .unwrap();
        client.close().await;
        host.close().await;
    }

    #[tokio::test]
    async fn bridge_reports_session_end_or_connection_loss_without_peer_text() {
        for reason in ["session_ended", "connection_closed"] {
            let (host, client, conn, remote) = test_pair().await;
            let (mut commands, bridge) =
                sockets("https://app.okou.ai", "/v3/window").await.unwrap();
            let stop = CancellationToken::new();
            let server = serve(bridge, &client, conn, Sessions::default(), stop.clone());
            let exchange = async {
                read::<serde_json::Value>(&mut commands).await.unwrap();
                if reason == "session_ended" {
                    stop.cancel();
                } else {
                    remote.close(VarInt::from_u32(42), b"private peer detail");
                }
                assert_eq!(
                    commands.next().await.unwrap().unwrap(),
                    Message::Close(Some(CloseFrame {
                        code: CloseCode::Library(4001),
                        reason: reason.into(),
                    }))
                );
            };
            timeout(HANDSHAKE, async { tokio::join!(server, exchange) })
                .await
                .unwrap();
            client.close().await;
            host.close().await;
        }
    }

    #[tokio::test]
    async fn peer_reset_interrupts_the_download_after_a_partial_reply() {
        let (host, client, conn, remote) = test_pair().await;
        let (mut ws, socket) = sockets("https://app.okou.ai", "/v3/window").await.unwrap();
        let pump = forward(
            &conn,
            socket,
            Uuid::new_v4(),
            Uuid::new_v4(),
            Arc::new(StreamControl::new()),
        );
        let exchange = async {
            read::<serde_json::Value>(&mut ws).await.unwrap();
            ws.send(Message::binary(b"request".as_slice()))
                .await
                .unwrap();
            let (mut reply, _input) = remote.accept_bi().await.unwrap();
            reply.write_all(b"x").await.unwrap();
            assert_eq!(
                ws.next().await.unwrap().unwrap(),
                Message::binary(b"x".as_slice())
            );
            reply.reset(VarInt::from_u32(42)).unwrap();
            assert_eq!(
                ws.next().await.unwrap().unwrap(),
                Message::Close(Some(CloseFrame {
                    code: CloseCode::Library(4001),
                    reason: "stream_reset".into(),
                }))
            );
        };
        timeout(HANDSHAKE, async { tokio::join!(pump, exchange) })
            .await
            .unwrap();
        client.close().await;
        host.close().await;
    }

    #[tokio::test]
    async fn upload_fin_still_allows_a_reply() {
        let (host, client, conn, remote) = test_pair().await;
        let (mut ws, socket) = sockets("https://app.okou.ai", "/v3/window").await.unwrap();
        let stream = Arc::new(StreamControl::new());
        let id = Uuid::new_v4();
        let pump = forward(&conn, socket, Uuid::new_v4(), id, stream);
        let exchange = async {
            assert_eq!(
                read::<serde_json::Value>(&mut ws).await.unwrap()["id"],
                json!(id)
            );
            ws.send(Message::binary(b"hello".as_slice())).await.unwrap();
            ws.send(Message::binary(Vec::new())).await.unwrap();
            let (mut reply, mut input) = remote.accept_bi().await.unwrap();
            assert_eq!(input.read_to_end(16).await.unwrap(), b"hello");
            reply.write_all(b"ok").await.unwrap();
            reply.finish().unwrap();
            assert_eq!(
                ws.next().await.unwrap().unwrap().into_data(),
                b"ok".as_slice()
            );
            assert_eq!(
                ws.next().await.unwrap().unwrap(),
                Message::binary(Vec::new())
            );
        };
        timeout(HANDSHAKE, async { tokio::join!(pump, exchange) })
            .await
            .unwrap();
        client.close().await;
        host.close().await;
    }

    fn test_context(dir: &tempfile::TempDir) -> Arc<NodeContext> {
        NodeContext::new(crate::node::context::NodeContextOptions {
            kind: crate::node::context::NodeKind::Standalone,
            desktop_version: None,
            keys: crate::node::ticket::TicketKeys::from_static(Default::default()),
            directories: Arc::new(crate::directories::DirectoryBrowser::new(
                dir.path().to_path_buf(),
            )),
            node_id: Some("local".to_owned()),
        })
    }

    #[tokio::test]
    async fn shutdown_releases_listener_so_immediate_rebind_succeeds() {
        let probe = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = probe.local_addr().unwrap().to_string();
        drop(probe);

        let dir = tempfile::tempdir().unwrap();
        let ctx = test_context(&dir);

        let first_stop = CancellationToken::new();
        let first = start_on(
            &addr,
            ctx.clone(),
            IrohIdentity::ephemeral(),
            first_stop.clone(),
        )
        .await
        .expect("first loopback bind should succeed");
        assert_eq!(
            TcpListener::bind(&addr).await.unwrap_err().kind(),
            std::io::ErrorKind::AddrInUse
        );

        first_stop.cancel();
        first.await.unwrap();

        let second_stop = CancellationToken::new();
        let second = start_on(&addr, ctx, IrohIdentity::ephemeral(), second_stop.clone())
            .await
            .expect("immediate rebind after loopback shutdown should succeed");
        second_stop.cancel();
        second.await.unwrap();
    }
}
