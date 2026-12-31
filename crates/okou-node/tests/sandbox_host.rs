//! The Run socket must outlive the inbound Thread endpoint.
#![cfg(test)]
#![cfg(unix)]
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use okou_node::node::{
    frame::{read_json, write_json},
    iroh::{
        endpoint::{IrohEndpointConfig, build_endpoint},
        identity::IrohIdentity,
    },
};
use raw_http_test_support::raw_http::{json_response, read_http_request};
use serde_json::{Value, json};
use std::{path::Path, process::Stdio, time::Duration};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::{TcpListener, TcpStream, UnixStream},
    process::Command,
    time::timeout,
};
use uuid::Uuid;

async fn request(api: &TcpListener, route: &str) -> (TcpStream, Value) {
    let (mut stream, _) = api.accept().await.unwrap();
    let raw = read_http_request(&mut stream).await.unwrap();
    assert!(raw.starts_with(&format!("POST /api/node-tunnel/v3/{route} ")));
    let body = serde_json::from_str(raw.split_once("\r\n\r\n").unwrap().1).unwrap();
    (stream, body)
}

async fn publish(path: &str) -> UnixStream {
    let mut client = UnixStream::connect(path).await.unwrap();
    write_json(&mut client, &json!({"ports":[3100],"context":false}))
        .await
        .unwrap();
    client
}

struct Dial {
    control: UnixStream,
    peer: iroh::Endpoint,
    incoming: iroh::endpoint::Connection,
    stream_path: String,
}

async fn remote_dial(path: &str) -> Dial {
    let peer = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            accept_inbound: true,
            bind_addr: Some("127.0.0.1:0".parse().unwrap()),
            ..Default::default()
        },
    )
    .await
    .unwrap();
    let mut control = UnixStream::connect(path).await.unwrap();
    write_json(
        &mut control,
        &json!({
            "endpointId":peer.id().to_string(), "directAddrs":[peer.bound_sockets()[0].to_string()]
        }),
    )
    .await
    .unwrap();
    let (incoming, reply) = tokio::join!(
        async { peer.accept().await.unwrap().await.unwrap() },
        read_json::<Value>(&mut control)
    );
    let reply = reply.unwrap();
    Dial {
        control,
        peer,
        incoming,
        stream_path: reply["path"].as_str().unwrap().to_owned(),
    }
}

async fn round_trip(dial: &Dial) {
    let mut stream = UnixStream::connect(&dial.stream_path).await.unwrap();
    stream.read_u32().await.unwrap();
    stream.write_all(b"\0\0\0\x04ping").await.unwrap();
    let (mut tx, mut rx) = dial.incoming.accept_bi().await.unwrap();
    let mut bytes = [0; 4];
    rx.read_exact(&mut bytes).await.unwrap();
    assert_eq!(&bytes, b"ping");
    tx.write_all(b"pong").await.unwrap();
    let mut reply = Vec::new();
    while reply.len() < 4 {
        let n = stream.read_u32().await.unwrap() as usize;
        assert!((1..=4).contains(&n));
        let mut chunk = [0; 4];
        stream.read_exact(&mut chunk[..n]).await.unwrap();
        reply.extend_from_slice(&chunk[..n]);
    }
    assert_eq!(reply, b"pong");
}

#[derive(Clone, Copy, PartialEq)]
enum Failure {
    Register,
    Presence,
    #[cfg(feature = "dev-relay")]
    Refresh,
    #[cfg(all(feature = "dev-relay", target_os = "linux"))]
    RunSocket,
    Relay,
}

// The loopback peer is only available to dev-relay binaries. Wake the
// registered endpoint over its subscription before testing state writes.
async fn request_relay(
    api: &TcpListener,
    mut presence: TcpStream,
) -> tokio_tungstenite::WebSocketStream<TcpStream> {
    use ably_subscriber::protocol::{AblyMessage, ProtocolMessage, action, decode_msg, encode_msg};
    use futures_util::{SinkExt, StreamExt};
    use tokio_tungstenite::tungstenite::Message;

    let now = chrono::Utc::now().timestamp_millis();
    let signed = json!({
        "keyName": "test", "timestamp": now, "nonce": "test", "mac": "test", "capability": "{}"
    });
    presence
        .write_all(&json_response("200 OK", &signed.to_string()))
        .await
        .unwrap();
    let (mut exchange, _) = api.accept().await.unwrap();
    let raw = read_http_request(&mut exchange).await.unwrap();
    assert!(raw.starts_with("POST /keys/test/requestToken "));
    let token =
        json!({"token": "fixture", "clientId": "user", "issued": now, "expires": now + 3_600_000});
    exchange
        .write_all(&json_response("200 OK", &token.to_string()))
        .await
        .unwrap();

    let (socket, _) = api.accept().await.unwrap();
    let mut peer = tokio_tungstenite::accept_async(socket).await.unwrap();
    let frame = |msg| Message::Binary(encode_msg(&msg).unwrap().into());
    peer.send(frame(ProtocolMessage {
        action: action::CONNECTED,
        connection_id: Some("fixture".into()),
        ..Default::default()
    }))
    .await
    .unwrap();
    let attach = decode_msg(&peer.next().await.unwrap().unwrap().into_data()).unwrap();
    assert_eq!(attach.action, action::ATTACH);
    assert_eq!(attach.channel.as_deref(), Some("test"));
    peer.send(frame(ProtocolMessage {
        action: action::ATTACHED,
        channel: attach.channel.clone(),
        ..Default::default()
    }))
    .await
    .unwrap();
    let enter = decode_msg(&peer.next().await.unwrap().unwrap().into_data()).unwrap();
    assert_eq!(enter.action, action::PRESENCE);
    // Leave the presence ACK outstanding while the endpoint refreshes.
    peer.send(frame(ProtocolMessage {
        action: action::MESSAGE,
        channel: attach.channel,
        messages: Some(vec![AblyMessage {
            name: Some("relayRequested".into()),
            ..Default::default()
        }]),
        ..Default::default()
    }))
    .await
    .unwrap();
    peer
}

async fn rejecting_relay(
    authorization: &'static str,
) -> (httpmock::MockServer, tokio::sync::mpsc::Receiver<()>) {
    let relay = httpmock::MockServer::start_async().await;
    relay
        .mock_async(|when, then| {
            when.path("/ping");
            then.status(200);
        })
        .await;
    let (seen, rx) = tokio::sync::mpsc::channel(1);
    relay
        .mock_async(|when, then| {
            when.path("/relay").header("Authorization", authorization);
            then.respond_with(move |_: &httpmock::HttpMockRequest| {
                let _ = seen.try_send(());
                httpmock::HttpMockResponse::builder().status(401).build()
            });
        })
        .await;
    (relay, rx)
}

async fn renew_relay(api: &TcpListener, mut reply: Value, endpoint: &Value) -> TcpStream {
    // A 401 must fetch a new credential even when hints haven't changed.
    let (mut hints, first) = request(api, "state").await;
    hints
        .write_all(&json_response("200 OK", &reply.to_string()))
        .await
        .unwrap();
    let (mut renewal, second) = request(api, "state").await;
    for key in ["endpointId", "relayUrls", "directAddrs"] {
        assert_eq!(first["irohTransport"][key], second["irohTransport"][key]);
    }
    let (replacement, mut seen) = rejecting_relay("Bearer okr1.fresh").await;
    reply["irohRelayToken"] = json!("okr1.fresh");
    reply["irohRelays"] = json!([replacement.base_url()]);
    renewal
        .write_all(&json_response("200 OK", &reply.to_string()))
        .await
        .unwrap();
    let (update, hints) = request(api, "state").await;
    assert_eq!(&hints["irohTransport"]["endpointId"], endpoint);
    assert_eq!(hints["irohTransport"]["relayUrls"], reply["irohRelays"]);
    seen.recv().await.unwrap();
    update
}

#[cfg(all(feature = "dev-relay", target_os = "linux"))]
async fn fail_run_socket(
    node: &mut tokio::process::Child,
    path: &str,
    peer: &iroh::Endpoint,
    transport: &Value,
) {
    let port = transport["directAddrs"]
        .as_array()
        .unwrap()
        .iter()
        .find_map(|addr| addr.as_str()?.parse::<std::net::SocketAddrV4>().ok())
        .unwrap()
        .port();
    let addr = iroh::EndpointAddr::new(transport["endpointId"].as_str().unwrap().parse().unwrap())
        .with_ip_addr(([127, 0, 0, 1], port).into());
    let conn = peer
        .connect(addr, okou_node::node::iroh::TUNNEL_V3_ALPN)
        .await
        .unwrap();
    // Confirm QUIC is established while the control stream is still unopened.
    let mut probe = conn.open_uni().await.unwrap();
    probe.finish().unwrap();
    probe.stopped().await.unwrap();

    // Force accept(2) to fail in this child alone, with the Guest pipe still open.
    let limit = libc::rlimit {
        rlim_cur: 3,
        rlim_max: 3,
    };
    let pid = node.id().unwrap() as libc::pid_t;
    // SAFETY: the unreaped child owns this PID and the kernel reads a valid limit.
    let result = unsafe { libc::prlimit(pid, libc::RLIMIT_NOFILE, &limit, std::ptr::null_mut()) };
    assert_eq!(result, 0, "{}", std::io::Error::last_os_error());
    // The failed accept drops the listener. If that wins the race with
    // Tokio checking the queued connection, the client sees ECONNRESET.
    let pending = UnixStream::connect(path).await;
    if let Err(error) = &pending {
        assert_eq!(error.kind(), std::io::ErrorKind::ConnectionReset);
    }
    let reason = conn.closed().await;
    // Either the active endpoint (empty reason) or its session can close first.
    // Neither may claim Guest exit or an independent publisher withdrawal.
    assert!(
        matches!(&reason, iroh::endpoint::ConnectionError::ApplicationClosed(close)
        if close.error_code.into_inner() == 0
            && matches!(close.reason.as_ref(), b"" | b"link closed")),
        "{reason:?}"
    );
    // Child::wait closes stdin unless we keep the Guest's end of the pipe.
    let _guest = node.stdin.take().unwrap();
    assert_eq!(node.wait().await.unwrap().code(), Some(1));
    assert!(!Path::new(path).exists());
}

async fn exercise(failure: Failure) {
    let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
    let run = Uuid::new_v4();
    let thread = Uuid::new_v4();
    let path = format!("/tmp/okou-node-{run}.sock");
    let payload = URL_SAFE_NO_PAD.encode(
        json!({
            "orgId":"org","userId":"user","chatThreadId":thread,"runId":run,
            "nodeAssignment":{"runnerId":Uuid::new_v4(),"heartbeatGeneration":42}
        })
        .to_string(),
    );
    let api = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let mut node = Command::new(env!("CARGO_BIN_EXE_okou-node"))
        .args(["sandbox", &run.to_string()])
        .env("OKOU_TOKEN", format!("vm0_sandbox_test.{payload}.proxy"))
        .env(
            "OKOU_API_BACKEND_URL",
            format!("http://{}", api.local_addr().unwrap()),
        )
        .env("NO_PROXY", "127.0.0.1")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let mut out = node.stdout.take().unwrap();
    assert_eq!(out.read_u8().await.unwrap(), 1);
    let (mut register, body) = request(&api, "register").await;
    let endpoint = &body["irohTransport"]["endpointId"];
    assert!(endpoint.is_string());
    let mut publisher = publish(&path).await;
    assert_eq!(
        read_json::<Value>(&mut publisher).await.unwrap()["runId"],
        json!(run)
    );
    let mut existing = remote_dial(&path).await;
    let mut pending = None;
    let (mut failing, stage) = if failure == Failure::Register {
        (register, "register")
    } else {
        let mut reply = json!({"runId":run,"nodeId":thread,"subject":"org:user","keys":[],
            "v3Channel":"test","relayOnDemand":true,"irohRelays":["https://127.0.0.1:1"],"irohRelayToken":"test"});
        let expired = if failure == Failure::Relay {
            let (relay, _) = rejecting_relay("Bearer okr1.expired").await;
            reply["irohRelays"] = json!([relay.base_url()]);
            reply["irohRelayToken"] = json!("okr1.expired");
            Some(relay)
        } else {
            None
        };
        register
            .write_all(&json_response("200 OK", &reply.to_string()))
            .await
            .unwrap();
        let (presence, _) = request(&api, "realtime-token").await;
        if failure == Failure::Presence {
            (presence, "realtime-token")
        } else {
            pending = Some(request_relay(&api, presence).await);
            if expired.is_some() {
                (renew_relay(&api, reply, endpoint).await, "refresh")
            } else {
                let (state, hints) = request(&api, "state").await;
                assert_eq!(&hints["irohTransport"]["endpointId"], endpoint);
                #[cfg(all(feature = "dev-relay", target_os = "linux"))]
                if failure == Failure::RunSocket {
                    fail_run_socket(&mut node, &path, &existing.peer, &hints["irohTransport"])
                        .await;
                    existing.peer.close().await;
                    return;
                }
                (state, "refresh")
            }
        }
    };
    failing
        .write_all(&json_response("503 Service Unavailable", "{}"))
        .await
        .unwrap();
    let (mut withdraw, body) = request(&api, "unregister").await;
    assert_eq!(&body["endpointId"], endpoint);
    // Local revocation must precede a potentially slow remote withdrawal.
    assert_eq!(publisher.read(&mut [0]).await.unwrap(), 0);
    assert_eq!(publish(&path).await.read(&mut [0]).await.unwrap(), 0);
    withdraw
        .write_all(&json_response("200 OK", "{}"))
        .await
        .unwrap();
    drop(pending);
    let mut report = String::new();
    BufReader::new(out).read_line(&mut report).await.unwrap();
    assert_eq!(
        serde_json::from_str::<Value>(&report).unwrap(),
        json!({"stage":stage,"status":503})
    );
    let mut fresh = remote_dial(&path).await;
    tokio::join!(round_trip(&existing), round_trip(&fresh));
    drop(node.stdin.take());
    assert!(node.wait().await.unwrap().success());
    assert!(!Path::new(&existing.stream_path).exists());
    assert!(!Path::new(&fresh.stream_path).exists());
    assert_eq!(existing.control.read(&mut [0]).await.unwrap(), 0);
    assert_eq!(fresh.control.read(&mut [0]).await.unwrap(), 0);
    assert!(!Path::new(&path).exists());
    tokio::join!(existing.peer.close(), fresh.peer.close());
}

#[tokio::test]
async fn registration_failure_keeps_remote_dials() {
    timeout(Duration::from_secs(15), exercise(Failure::Register))
        .await
        .unwrap();
}

#[tokio::test]
async fn presence_failure_keeps_remote_dials() {
    timeout(Duration::from_secs(15), exercise(Failure::Presence))
        .await
        .unwrap();
}

#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn refresh_failure_keeps_remote_dials() {
    timeout(Duration::from_secs(15), exercise(Failure::Refresh))
        .await
        .unwrap();
}

#[cfg(all(feature = "dev-relay", target_os = "linux"))]
#[tokio::test]
async fn run_socket_failure_while_guest_is_alive_reports_link_loss() {
    timeout(Duration::from_secs(15), exercise(Failure::RunSocket))
        .await
        .unwrap();
}

#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn relay_rejection_renews_the_same_endpoint_while_presence_is_pending() {
    timeout(Duration::from_secs(15), exercise(Failure::Relay))
        .await
        .unwrap();
}
