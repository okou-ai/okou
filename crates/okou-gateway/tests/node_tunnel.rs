#![cfg(test)]
//! Node tunnel behavior over the loopback WebSocket link.

use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use futures_util::{SinkExt, StreamExt};
use okou_gateway::directories::DirectoryBrowser;
use okou_gateway::node::context::{NodeContext, NodeContextOptions, NodeKind, Workspace};
use okou_gateway::node::frame::{self, Control, Frame};
use okou_gateway::node::session::WINDOW_UPDATE_THRESHOLD_BYTES;
use okou_gateway::node::ticket::{TicketKeys, now_unix};
use okou_gateway::node::{exec_codec, server};
use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{MaybeTlsStream, WebSocketStream};

const NODE_ID: &str = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
/// RFC 8032 test vector 1; the same key signs `fixtures/node-tunnel/tickets.json`.
const SEED_HEX: &str = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60";
const LOCAL_TOKEN: &str = "legacy-local-token";

fn hex(input: &str) -> Vec<u8> {
    (0..input.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&input[i..i + 2], 16).unwrap())
        .collect()
}

fn key_pair() -> Ed25519KeyPair {
    Ed25519KeyPair::from_seed_unchecked(&hex(SEED_HEX)).unwrap()
}

fn sign_ticket(aud: &str, scope: &[&str], exp: u64) -> String {
    sign_payload(json!({
        "iss": "okou-api", "aud": aud, "sub": "org_1:user_1", "scope": scope,
        "iat": now_unix(), "exp": exp, "jti": uuid::Uuid::new_v4().to_string(),
    }))
}

/// A ticket the API issues without Remote Device approval (or a forged `link`).
fn link_ticket(scope: &[&str], link: &str) -> String {
    sign_payload(json!({
        "iss": "okou-api", "aud": NODE_ID, "sub": "org_1:user_1", "scope": scope,
        "iat": now_unix(), "exp": now_unix() + 300,
        "jti": uuid::Uuid::new_v4().to_string(), "link": link,
    }))
}

fn sign_payload(payload: Value) -> String {
    let header = json!({ "alg": "EdDSA", "typ": "okou-node-ticket", "kid": "test" });
    let input = format!(
        "{}.{}",
        URL_SAFE_NO_PAD.encode(serde_json::to_vec(&header).unwrap()),
        URL_SAFE_NO_PAD.encode(serde_json::to_vec(&payload).unwrap())
    );
    let signature = key_pair().sign(input.as_bytes());
    format!("{input}.{}", URL_SAFE_NO_PAD.encode(signature.as_ref()))
}

fn ticket(scope: &[&str]) -> String {
    sign_ticket(NODE_ID, scope, now_unix() + 300)
}

struct Node {
    port: u16,
    ctx: Arc<NodeContext>,
}

fn static_keys() -> Arc<TicketKeys> {
    let mut keys = HashMap::new();
    keys.insert(
        "test".to_string(),
        key_pair().public_key().as_ref().to_vec(),
    );
    TicketKeys::from_static(keys)
}

async fn start_node() -> Node {
    start_node_with(None, static_keys()).await
}

/// `fs_root` is the boundary a Gateway gets from `--allow-dir`.
async fn start_node_with(fs_root: Option<std::path::PathBuf>, keys: Arc<TicketKeys>) -> Node {
    let home = std::env::temp_dir();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Desktop,
        desktop_version: Some("9.9.9".to_string()),
        fs_root: fs_root.clone(),
        keys,
        directories: Arc::new(DirectoryBrowser::new(home, fs_root)),
        node_id: Some(NODE_ID.to_string()),
    });
    ctx.update_state(|state| {
        state.local_token = Some(LOCAL_TOKEN.to_string());
        state.workspaces = vec![Workspace {
            id: "ws_1".to_string(),
            path: env!("CARGO_MANIFEST_DIR").to_string(),
        }];
    });
    let listener = server::bind(0).await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(server::serve(listener, ctx.clone()));
    Node { port, ctx }
}

struct Client {
    ws: WebSocketStream<MaybeTlsStream<TcpStream>>,
}

impl Client {
    async fn connect(port: u16) -> Self {
        let (ws, _) = tokio_tungstenite::connect_async(format!("ws://127.0.0.1:{port}/v1/tunnel"))
            .await
            .unwrap();
        Self { ws }
    }

    async fn send(&mut self, frame_type: u8, stream_id: u32, payload: Vec<u8>) {
        let bytes = Frame::new(frame_type, stream_id, payload).encode();
        self.ws.send(Message::Binary(bytes.into())).await.unwrap();
    }

    async fn recv(&mut self) -> Option<Frame> {
        loop {
            let next = tokio::time::timeout(Duration::from_secs(5), self.ws.next())
                .await
                .expect("timed out waiting for a frame");
            match next {
                Some(Ok(Message::Binary(bytes))) => return Some(frame::decode(&bytes).unwrap()),
                Some(Ok(Message::Close(_))) | None | Some(Err(_)) => return None,
                Some(Ok(_)) => {}
            }
        }
    }

    async fn recv_quiet(&mut self, quiet: Duration) -> Option<Frame> {
        match tokio::time::timeout(quiet, self.ws.next()).await {
            Ok(Some(Ok(Message::Binary(bytes)))) => Some(frame::decode(&bytes).unwrap()),
            _ => None,
        }
    }

    async fn hello(&mut self, ticket: &str, kind: &str) -> Control {
        let hello = Control::Hello {
            versions: [1, 1],
            ticket: ticket.to_string(),
            client: frame::ClientInfo {
                kind: kind.to_string(),
                version: "test".to_string(),
            },
        };
        self.send(frame::CONTROL, 0, serde_json::to_vec(&hello).unwrap())
            .await;
        let reply = self.recv().await.unwrap();
        assert_eq!(reply.frame_type, frame::CONTROL);
        serde_json::from_slice(&reply.payload).unwrap()
    }

    async fn open(&mut self, stream_id: u32, target: &str) -> Frame {
        let payload = serde_json::to_vec(&json!({ "target": target })).unwrap();
        self.send(frame::OPEN, stream_id, payload).await;
        self.recv().await.unwrap()
    }

    /// Sends one HTTP request on a new `svc:*` stream and returns the raw response.
    async fn http(&mut self, stream_id: u32, target: &str, request: String) -> String {
        assert_eq!(
            self.open(stream_id, target).await.frame_type,
            frame::OPEN_OK
        );
        self.send(frame::DATA, stream_id, request.into_bytes())
            .await;
        let mut response = Vec::new();
        loop {
            let frame = self.recv().await.unwrap();
            match frame.frame_type {
                frame::DATA => response.extend_from_slice(&frame.payload),
                frame::END => break,
                frame::WINDOW => {}
                other => panic!("unexpected frame {other:#x}"),
            }
        }
        String::from_utf8(response).unwrap()
    }
}

fn rst_code(frame: &Frame) -> String {
    assert_eq!(frame.frame_type, frame::RST);
    let payload: Value = serde_json::from_slice(&frame.payload).unwrap();
    payload["code"].as_str().unwrap().to_string()
}

#[tokio::test]
async fn handshake_rejects_expired_wrong_audience_and_tampered_tickets() {
    let node = start_node().await;
    let cases = [
        (
            sign_ticket(NODE_ID, &["svc:meta"], now_unix() - 1),
            "ticket_expired",
        ),
        (
            sign_ticket(
                "00000000-0000-4000-8000-000000000000",
                &["svc:meta"],
                now_unix() + 300,
            ),
            "wrong_audience",
        ),
        ("not-a-ticket".to_string(), "ticket_invalid"),
    ];
    for (ticket, expected) in cases {
        let mut client = Client::connect(node.port).await;
        match client.hello(&ticket, "web").await {
            Control::Error { code, .. } => assert_eq!(code, expected),
            other => panic!("expected error, got {other:?}"),
        }
        assert!(
            client.recv().await.is_none(),
            "link closes after a handshake error"
        );
    }
}

#[tokio::test]
async fn ticket_keys_come_from_the_api_and_tickets_fail_closed_without_them() {
    let api = httpmock::MockServer::start_async().await;
    let public_key = URL_SAFE_NO_PAD.encode(key_pair().public_key().as_ref());
    api.mock_async(|when, then| {
        when.method(httpmock::Method::GET)
            .path("/api/node-tunnel/keys");
        then.status(200)
            .json_body(json!({ "keys": [{ "kid": "test", "publicKey": public_key }] }));
    })
    .await;
    let node = start_node_with(None, TicketKeys::from_api(&api.base_url())).await;
    let mut client = Client::connect(node.port).await;
    let welcome = client.hello(&ticket(&["svc:meta"]), "web").await;
    assert!(matches!(welcome, Control::Welcome { .. }), "{welcome:?}");

    // An API from before the keys route answers 404: no ticket verifies.
    let old_api = httpmock::MockServer::start_async().await;
    let node = start_node_with(None, TicketKeys::from_api(&old_api.base_url())).await;
    let mut client = Client::connect(node.port).await;
    match client.hello(&ticket(&["svc:meta"]), "web").await {
        Control::Error { code, .. } => assert_eq!(code, "ticket_invalid"),
        other => panic!("expected error, got {other:?}"),
    }
}

#[tokio::test]
async fn the_tunnel_upgrade_refuses_origins_outside_the_allowlist() {
    use tokio_tungstenite::tungstenite::client::IntoClientRequest;
    let node = start_node().await;
    let url = format!("ws://127.0.0.1:{}/v1/tunnel", node.port);
    let connect = |origin: &'static str| {
        let mut request = url.as_str().into_client_request().unwrap();
        request
            .headers_mut()
            .insert("Origin", origin.parse().unwrap());
        tokio_tungstenite::connect_async(request)
    };

    // A page from another site cannot open a tunnel to the local node.
    match connect("https://app.okou.ai.example.com").await.map(|_| ()) {
        Err(tokio_tungstenite::tungstenite::Error::Http(response)) => {
            assert_eq!(response.status().as_u16(), 403);
        }
        other => panic!("expected a 403 handshake response, got {other:?}"),
    }
    // The App's own origin upgrades and can start a session.
    let (ws, _) = connect("https://app.okou.ai").await.unwrap();
    let mut client = Client { ws };
    let welcome = client.hello(&ticket(&["svc:meta"]), "web").await;
    assert!(matches!(welcome, Control::Welcome { .. }), "{welcome:?}");
}

#[tokio::test]
async fn serves_meta_over_the_tunnel_and_enforces_ticket_scope() {
    let node = start_node().await;
    let meta_ticket = ticket(&["svc:meta", "svc:fs"]);
    let mut client = Client::connect(node.port).await;
    match client.hello(&meta_ticket, "web").await {
        Control::Welcome {
            node_id,
            services,
            version,
            kind,
            ..
        } => {
            assert_eq!(node_id, NODE_ID);
            assert_eq!(version, 1);
            assert_eq!(kind, "desktop");
            assert_eq!(services, vec!["svc:meta", "svc:fs"]);
        }
        other => panic!("expected welcome, got {other:?}"),
    }
    let response = client
        .http(
            1,
            "svc:meta",
            format!(
                "GET /v1/meta HTTP/1.1\r\nHost: node\r\nAuthorization: Bearer {meta_ticket}\r\n\r\n"
            ),
        )
        .await;
    assert!(response.starts_with("HTTP/1.1 200 OK"), "{response}");
    let body: Value = serde_json::from_str(response.split("\r\n\r\n").nth(1).unwrap()).unwrap();
    assert_eq!(body["nodeId"], NODE_ID);
    assert_eq!(body["workspaces"][0]["id"], "ws_1");

    let search = client
        .http(
            3,
            "svc:fs",
            format!(
                "GET /v1/fs/search?workspace={}&q=cargo.toml HTTP/1.1\r\nAuthorization: Bearer {meta_ticket}\r\n\r\n",
                env!("CARGO_MANIFEST_DIR")
            ),
        )
        .await;
    let body: Value = serde_json::from_str(search.split("\r\n\r\n").nth(1).unwrap()).unwrap();
    assert_eq!(body["items"][0]["path"], "Cargo.toml", "{search}");

    assert_eq!(rst_code(&client.open(5, "svc:exec").await), "policy_denied");
    assert_eq!(
        rst_code(&client.open(7, "tcp://127.0.0.1:1").await),
        "policy_denied"
    );
    assert_eq!(rst_code(&client.open(9, "svc:unknown").await), "refused");
}

#[tokio::test]
async fn tcp_stream_stops_at_the_window_until_the_client_grants_credit() {
    let node = start_node().await;
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target_port = target.local_addr().unwrap().port();
    tokio::spawn(async move {
        let (mut socket, _) = target.accept().await.unwrap();
        socket.write_all(&vec![7u8; 6 * 1024 * 1024]).await.unwrap();
    });
    let mut client = Client::connect(node.port).await;
    client.hello(&ticket(&["tcp"]), "cli").await;
    assert_eq!(
        client
            .open(1, &format!("tcp://127.0.0.1:{target_port}"))
            .await
            .frame_type,
        frame::OPEN_OK
    );
    let mut received = 0usize;
    while let Some(frame) = client.recv_quiet(Duration::from_millis(500)).await {
        assert_eq!(frame.frame_type, frame::DATA);
        assert!(frame.payload.len() <= frame::MAX_FRAME_PAYLOAD_BYTES);
        received += frame.payload.len();
    }
    assert_eq!(received, 4 * 1024 * 1024);

    let grant = (1024 * 1024u32).to_be_bytes().to_vec();
    client.send(frame::WINDOW, 1, grant.clone()).await;
    client.send(frame::WINDOW, 0, grant).await;
    let mut more = 0usize;
    while let Some(frame) = client.recv_quiet(Duration::from_millis(500)).await {
        more += frame.payload.len();
    }
    assert_eq!(more, 1024 * 1024);
}

#[tokio::test]
async fn short_streams_return_connection_credit_for_every_byte_they_consume() {
    let node = start_node().await;
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target_port = target.local_addr().unwrap().port();
    tokio::spawn(async move {
        while let Ok((mut socket, _)) = target.accept().await {
            tokio::spawn(async move {
                let mut sink = Vec::new();
                let _ = socket.read_to_end(&mut sink).await;
            });
        }
    });
    let mut client = Client::connect(node.port).await;
    client.hello(&ticket(&["tcp"]), "cli").await;

    // Each stream stays below the 256 KiB batch; together they exceed the 4 MiB
    // connection window, which only returned credit keeps open.
    const STREAMS: u32 = 24;
    const PER_STREAM: usize = 200 * 1024;
    let mut credited = 0usize;
    for index in 0..STREAMS {
        let id = index * 2 + 1;
        assert_eq!(
            client
                .open(id, &format!("tcp://127.0.0.1:{target_port}"))
                .await
                .frame_type,
            frame::OPEN_OK
        );
        for chunk in vec![5u8; PER_STREAM].chunks(frame::MAX_FRAME_PAYLOAD_BYTES) {
            client.send(frame::DATA, id, chunk.to_vec()).await;
        }
        client.send(frame::END, id, Vec::new()).await;
        loop {
            let frame = client.recv().await.unwrap();
            match (frame.frame_type, frame.stream_id) {
                (frame::WINDOW, 0) => {
                    credited += u32::from_be_bytes(frame.payload.try_into().unwrap()) as usize;
                }
                (frame::END, end) if end == id => break,
                (frame::WINDOW, _) => {}
                (other, stream) => panic!("unexpected frame {other:#x} on stream {stream}"),
            }
        }
    }
    let sent = STREAMS as usize * PER_STREAM;
    assert!(
        credited + WINDOW_UPDATE_THRESHOLD_BYTES >= sent,
        "credited {credited} of {sent} bytes"
    );
}

#[tokio::test]
async fn browser_clients_cannot_open_tcp_targets() {
    let node = start_node().await;
    let mut client = Client::connect(node.port).await;
    client.hello(&ticket(&["tcp", "svc:exec"]), "web").await;
    assert_eq!(
        rst_code(&client.open(1, "tcp://127.0.0.1:22").await),
        "policy_denied"
    );
    assert_eq!(rst_code(&client.open(3, "svc:exec").await), "policy_denied");
}

async fn start_exec(
    client: &mut Client,
    stream_id: u32,
    exec_ticket: &str,
    body: Value,
) -> Vec<u8> {
    start_exec_with_headers(client, stream_id, exec_ticket, body, "").await
}

/// `headers` are extra request header lines, each ending in CRLF.
async fn start_exec_with_headers(
    client: &mut Client,
    stream_id: u32,
    exec_ticket: &str,
    body: Value,
    headers: &str,
) -> Vec<u8> {
    assert_eq!(
        client.open(stream_id, "svc:exec").await.frame_type,
        frame::OPEN_OK
    );
    let body = body.to_string();
    let request = format!(
        "POST /v1/exec HTTP/1.1\r\nAuthorization: Bearer {exec_ticket}\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Type: application/json\r\n{headers}Content-Length: {}\r\n\r\n{body}",
        body.len()
    );
    client
        .send(frame::DATA, stream_id, request.into_bytes())
        .await;
    let mut bytes = Vec::new();
    loop {
        let frame = client.recv().await.unwrap();
        assert_eq!(frame.frame_type, frame::DATA);
        bytes.extend_from_slice(&frame.payload);
        if let Some(end) = bytes.windows(4).position(|w| w == b"\r\n\r\n") {
            let head = String::from_utf8_lossy(&bytes[..end]).to_string();
            assert!(head.starts_with("HTTP/1.1 101"), "{head}");
            return bytes[end + 4..].to_vec();
        }
    }
}

async fn read_exec_messages(client: &mut Client, mut pending: Vec<u8>) -> Vec<(u8, Vec<u8>)> {
    let mut decoder = exec_codec::Decoder::default();
    decoder.push(&pending);
    pending.clear();
    let mut messages = Vec::new();
    loop {
        while let Some(message) = decoder.next_message().unwrap() {
            let done = message.0 == exec_codec::EXIT;
            messages.push(message);
            if done {
                return messages;
            }
        }
        let frame = client.recv().await.unwrap();
        if frame.frame_type == frame::DATA {
            decoder.push(&frame.payload);
        }
    }
}

#[tokio::test]
async fn exec_streams_stdio_and_reports_exit() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(node.port).await;
    client.hello(&exec_ticket, "cli").await;
    let rest = start_exec(
        &mut client,
        1,
        &exec_ticket,
        json!({ "script": "read line; echo \"got $line\"; echo err >&2; exit 3" }),
    )
    .await;
    let stdin = exec_codec::encode(exec_codec::STDIN, b"hello\n");
    let eof = exec_codec::encode(exec_codec::STDIN_EOF, b"");
    client.send(frame::DATA, 1, [stdin, eof].concat()).await;
    let messages = read_exec_messages(&mut client, rest).await;
    let stdout: Vec<u8> = messages
        .iter()
        .filter(|(t, _)| *t == exec_codec::STDOUT)
        .flat_map(|(_, p)| p.clone())
        .collect();
    assert_eq!(String::from_utf8(stdout).unwrap(), "got hello\n");
    assert!(
        messages
            .iter()
            .any(|(t, p)| *t == exec_codec::STDERR && p == b"err\n")
    );
    let (_, exit) = messages.last().unwrap();
    let exit: exec_codec::ExitPayload = serde_json::from_slice(exit).unwrap();
    assert_eq!(exit.code, Some(3));
}

/// True while `pid` runs; a killed process that lingers as a zombie until its
/// new parent reaps it counts as gone.
fn process_alive(pid: i32) -> bool {
    // SAFETY: signal 0 only probes whether the process exists.
    if unsafe { libc::kill(pid, 0) } != 0 {
        return false;
    }
    std::fs::read_to_string(format!("/proc/{pid}/stat")).map_or(true, |stat| {
        !stat
            .rsplit(')')
            .next()
            .is_some_and(|rest| rest.trim_start().starts_with('Z'))
    })
}

/// Reads exec messages until `done` accepts one, returning them all.
async fn read_exec_until(
    client: &mut Client,
    decoder: &mut exec_codec::Decoder,
    pending: &mut Vec<u8>,
    done: impl Fn(&(u8, Vec<u8>)) -> bool,
) -> Vec<(u8, Vec<u8>)> {
    let mut messages = Vec::new();
    loop {
        decoder.push(pending);
        pending.clear();
        while let Some(message) = decoder.next_message().unwrap() {
            let finished = done(&message);
            messages.push(message);
            if finished {
                return messages;
            }
        }
        let frame = client.recv().await.unwrap();
        if frame.frame_type == frame::DATA {
            *pending = frame.payload;
        }
    }
}

/// The pids a `sleep 30 & echo $$ $!; wait` command prints.
async fn shell_and_sleep_pids(
    client: &mut Client,
    decoder: &mut exec_codec::Decoder,
    pending: &mut Vec<u8>,
) -> Vec<i32> {
    let messages =
        read_exec_until(client, decoder, pending, |(t, _)| *t == exec_codec::STDOUT).await;
    let (_, stdout) = messages.last().unwrap();
    String::from_utf8(stdout.clone())
        .unwrap()
        .split_whitespace()
        .map(|pid| pid.parse().unwrap())
        .collect()
}

/// Waits until none of `pids` runs and returns the survivors.
async fn wait_for_exit(pids: &[i32]) -> Vec<i32> {
    let mut survivors = pids.to_vec();
    for _ in 0..50 {
        survivors.retain(|pid| process_alive(*pid));
        if survivors.is_empty() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    survivors
}

fn reset_frame() -> Vec<u8> {
    json!({ "code": "cancelled", "message": "cancelled" })
        .to_string()
        .into_bytes()
}

#[tokio::test]
async fn resetting_an_argv_exec_stream_ends_its_process_group_and_records_the_cancel() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(node.port).await;
    client.hello(&exec_ticket, "cli").await;
    // The shell and its background child share the exec's process group.
    let mut pending = start_exec(
        &mut client,
        1,
        &exec_ticket,
        json!({ "argv": ["/bin/sh", "-c", "sleep 30 & echo $$ $!; wait"] }),
    )
    .await;
    let mut decoder = exec_codec::Decoder::default();
    let pids = shell_and_sleep_pids(&mut client, &mut decoder, &mut pending).await;
    assert_eq!(pids.len(), 2);
    assert!(pids.iter().all(|pid| process_alive(*pid)));
    client.send(frame::RST, 1, reset_frame()).await;
    let survivors = wait_for_exit(&pids).await;
    assert!(
        survivors.is_empty(),
        "exec processes {survivors:?} survived stream reset"
    );

    let shell_pid = pids[0];
    let cancelled = activity_records(1, |record| {
        record["pid"] == shell_pid && record["status"] == "cancelled"
    })
    .await;
    assert_eq!(
        cancelled.len(),
        1,
        "no cancelled activity record for exec {shell_pid}"
    );
}

#[tokio::test]
async fn a_script_keeps_running_after_its_stream_resets_like_a_legacy_remote_exec() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(node.port).await;
    client.hello(&exec_ticket, "cli").await;
    let mut pending = start_exec(
        &mut client,
        1,
        &exec_ticket,
        json!({ "script": "sleep 30 & echo $$ $!; wait" }),
    )
    .await;
    let mut decoder = exec_codec::Decoder::default();
    let messages = read_exec_until(&mut client, &mut decoder, &mut pending, |(t, _)| {
        *t == exec_codec::STARTED
    })
    .await;
    let started: exec_codec::StartedPayload =
        serde_json::from_slice(&messages.last().unwrap().1).unwrap();
    let pids = shell_and_sleep_pids(&mut client, &mut decoder, &mut pending).await;
    assert_eq!(pids[0], i32::try_from(started.pid).unwrap());

    client.send(frame::RST, 1, reset_frame()).await;
    tokio::time::sleep(Duration::from_millis(500)).await;
    assert!(
        pids.iter().all(|pid| process_alive(*pid)),
        "a reset stream must not stop the command"
    );

    // Stopping it by hand still yields the final record, from the node's
    // supervisor rather than the closed stream.
    // SAFETY: SIGKILL to the script's own session group.
    unsafe {
        libc::killpg(pids[0], libc::SIGKILL);
    }
    let survivors = wait_for_exit(&pids).await;
    assert!(survivors.is_empty(), "{survivors:?} survived SIGKILL");
    let records = activity_records(1, |record| {
        record["pid"] == pids[0] && record["finishedAt"].is_string()
    })
    .await;
    assert_eq!(records.len(), 1, "no final record for script {}", pids[0]);
    assert_eq!(records[0]["status"], "failed");
    assert_eq!(records[0]["signal"], "KILL");
}

#[tokio::test]
async fn a_signal_message_stops_the_whole_script_and_reports_the_signal() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(node.port).await;
    client.hello(&exec_ticket, "cli").await;
    let mut pending = start_exec(
        &mut client,
        1,
        &exec_ticket,
        json!({ "script": "sleep 30 & echo $$ $!; wait" }),
    )
    .await;
    let mut decoder = exec_codec::Decoder::default();
    let pids = shell_and_sleep_pids(&mut client, &mut decoder, &mut pending).await;
    client
        .send(
            frame::DATA,
            1,
            exec_codec::encode(exec_codec::SIGNAL, b"KILL"),
        )
        .await;
    let messages = read_exec_until(&mut client, &mut decoder, &mut pending, |(t, _)| {
        *t == exec_codec::EXIT
    })
    .await;
    let exit: exec_codec::ExitPayload =
        serde_json::from_slice(&messages.last().unwrap().1).unwrap();
    assert_eq!(exit.code, None);
    assert_eq!(exit.signal.as_deref(), Some("KILL"));
    let survivors = wait_for_exit(&pids).await;
    assert!(survivors.is_empty(), "{survivors:?} survived SIGNAL KILL");
}

#[tokio::test]
async fn script_output_past_max_transfer_bytes_stays_in_its_file() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(node.port).await;
    client.hello(&exec_ticket, "cli").await;
    let pending = start_exec(
        &mut client,
        1,
        &exec_ticket,
        json!({
            "script": "head -c 100000 /dev/zero | tr '\\0' x; printf done >&2",
            "maxTransferBytes": 1000,
        }),
    )
    .await;
    let messages = read_exec_messages(&mut client, pending).await;
    assert_eq!(messages[0].0, exec_codec::STARTED);
    let stdout: usize = messages
        .iter()
        .filter(|(t, _)| *t == exec_codec::STDOUT)
        .map(|(_, p)| p.len())
        .sum();
    assert_eq!(stdout, 1000);
    let truncated: Vec<exec_codec::TruncatedPayload> = messages
        .iter()
        .filter(|(t, _)| *t == exec_codec::TRUNCATED)
        .map(|(_, p)| serde_json::from_slice(p).unwrap())
        .collect();
    assert_eq!(truncated.len(), 1, "{truncated:?}");
    assert_eq!(truncated[0].stream, "stdout");
    assert_eq!(truncated[0].bytes_sent, 1000);
    let kept = std::fs::read(&truncated[0].path).unwrap();
    assert_eq!(kept.len(), 100_000);
    let exit: exec_codec::ExitPayload =
        serde_json::from_slice(&messages.last().unwrap().1).unwrap();
    assert_eq!(exit.code, Some(0));
    assert_eq!(exit.stdout_bytes, Some(100_000));
    assert_eq!(exit.stderr_bytes, Some(4));
    let parent = std::path::Path::new(&truncated[0].path).parent().unwrap();
    std::fs::remove_dir_all(parent).unwrap();
}

/// Waits until the Desktop activity log has `count` records matching `filter`.
async fn activity_records(count: usize, filter: impl Fn(&Value) -> bool) -> Vec<Value> {
    let log = okou_gateway::config::home_dir()
        .unwrap()
        .join(".okou/pipe/activity.jsonl");
    let mut records = Vec::new();
    for _ in 0..50 {
        records = std::fs::read_to_string(&log)
            .unwrap_or_default()
            .lines()
            .filter_map(|line| serde_json::from_str::<Value>(line).ok())
            .filter(|record| filter(record))
            .collect();
        if records.len() >= count {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    records
}

#[tokio::test]
async fn activity_records_link_exec_and_forwards_to_their_thread_like_the_legacy_log() {
    let node = start_node().await;
    let thread_id = uuid::Uuid::new_v4().to_string();
    let cli_ticket = ticket(&["svc:exec", "tcp"]);
    let mut client = Client::connect(node.port).await;
    client.hello(&cli_ticket, "cli").await;

    // Exec: thread labels from headers, the working directory, and the start
    // of each output stream (stderr exceeds the preview).
    let cwd = std::env::temp_dir().canonicalize().unwrap();
    let pending = start_exec_with_headers(
        &mut client,
        1,
        &cli_ticket,
        json!({
            "script": "printf hello; head -c 70000 /dev/zero | tr '\\0' x >&2",
            "cwd": cwd,
        }),
        &format!("X-Okou-Thread-Id: {thread_id}\r\nX-Okou-Thread-Title: 检查日志\r\n"),
    )
    .await;
    read_exec_messages(&mut client, pending).await;
    let exec = activity_records(2, |record| {
        record["kind"] == "exec" && record["threadId"] == thread_id.as_str()
    })
    .await;
    assert_eq!(exec.len(), 2, "{exec:?}");
    assert_eq!(exec[0]["status"], "running");
    let done = &exec[1];
    assert_eq!(done["status"], "succeeded");
    assert_eq!(done["threadTitle"], "检查日志");
    assert_eq!(done["cwd"], cwd.display().to_string());
    assert_eq!(done["stdout"], "hello");
    assert_eq!(done["stdoutTruncated"], false);
    assert_eq!(done["stderr"].as_str().unwrap().len(), 64 * 1024);
    assert_eq!(done["stderrTruncated"], true);

    // Forward: one record per port for the whole session, not per stream.
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target_port = target.local_addr().unwrap().port();
    tokio::spawn(async move {
        loop {
            let _ = target.accept().await;
        }
    });
    for stream_id in [3, 5] {
        let open = json!({
            "target": format!("tcp://127.0.0.1:{target_port}"),
            "reason": "dev server",
            "threadId": thread_id,
            "threadTitle": "检查日志",
        });
        client
            .send(frame::OPEN, stream_id, serde_json::to_vec(&open).unwrap())
            .await;
        // Skip credit and END frames left over from the exec stream.
        let reply = loop {
            let reply = client.recv().await.unwrap();
            if reply.stream_id == stream_id {
                break reply;
            }
        };
        assert_eq!(reply.frame_type, frame::OPEN_OK);
    }
    drop(client);
    let forwards = activity_records(2, |record| {
        record["kind"] == "pipe" && record["threadId"] == thread_id.as_str()
    })
    .await;
    assert_eq!(forwards.len(), 2, "{forwards:?}");
    for (record, status) in forwards.iter().zip(["running", "succeeded"]) {
        assert_eq!(record["status"], status);
        assert_eq!(record["port"], target_port);
        assert_eq!(record["host"], "localhost");
        assert_eq!(record["reason"], "dev server");
        assert_eq!(record["threadTitle"], "检查日志");
    }
}

#[tokio::test]
async fn rsync_transfers_record_the_remote_path_in_the_field_desktop_logs_reads() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    // A stand-in `rsync` on the request's PATH keeps the real exec path
    // without depending on an installed rsync.
    let bin = tempfile::tempdir().unwrap();
    let stand_in = ["/usr/bin/true", "/bin/true"]
        .into_iter()
        .find(|path| std::path::Path::new(path).exists())
        .unwrap();
    std::os::unix::fs::symlink(stand_in, bin.path().join("rsync")).unwrap();
    let empty = tempfile::tempdir().unwrap();

    // (direction flag, PATH for the request, record kind, final status)
    let cases = [
        (Some("--sender"), bin.path(), "download", "succeeded"),
        (None, bin.path(), "upload", "succeeded"),
        (Some("--sender"), empty.path(), "download", "failed"),
    ];
    for (sender, path_dir, kind, status) in cases {
        let target = format!("/srv/{}/coverage.out", uuid::Uuid::new_v4());
        let mut argv = vec!["rsync", "--server"];
        argv.extend(sender);
        argv.extend(["-logDtpre.iLsfxC", ".", target.as_str()]);
        let mut client = Client::connect(node.port).await;
        client.hello(&exec_ticket, "cli").await;
        start_exec(
            &mut client,
            1,
            &exec_ticket,
            json!({ "argv": argv, "env": { "PATH": path_dir } }),
        )
        .await;

        // A download reads the remote path (`source`); an upload writes it
        // (`destination`). Desktop Logs shows each from its own field.
        let (field, other) = match kind {
            "download" => ("source", "destination"),
            _ => ("destination", "source"),
        };
        let finished = activity_records(1, |record| {
            record[field] == target.as_str() && record["status"] == status
        })
        .await;
        assert_eq!(finished.len(), 1, "no {status} {kind} record for {target}");
        assert_eq!(finished[0]["kind"], kind);
        assert!(finished[0][other].is_null(), "{:?}", finished[0]);
    }
}

#[tokio::test]
async fn goaway_rejects_new_streams_and_closes_after_open_streams_end() {
    let node = start_node().await;
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target_port = target.local_addr().unwrap().port();
    let held = tokio::spawn(async move { target.accept().await.unwrap() });
    let mut client = Client::connect(node.port).await;
    client.hello(&ticket(&["tcp"]), "cli").await;
    let tcp_target = format!("tcp://127.0.0.1:{target_port}");
    assert_eq!(client.open(1, &tcp_target).await.frame_type, frame::OPEN_OK);
    let _socket = held.await.unwrap();

    node.ctx.send_goaway("upgrade");
    let goaway = client.recv().await.unwrap();
    assert_eq!(goaway.frame_type, frame::GOAWAY);
    let payload: Value = serde_json::from_slice(&goaway.payload).unwrap();
    assert_eq!(payload, json!({ "lastStreamId": 1, "reason": "upgrade" }));
    assert_eq!(rst_code(&client.open(3, &tcp_target).await), "going_away");

    let rst = json!({ "code": "cancelled", "message": "done" }).to_string();
    client.send(frame::RST, 1, rst.into_bytes()).await;
    assert!(
        client.recv().await.is_none(),
        "session closes once open streams end"
    );
}

/// Accepts one host connection on a fake relay and returns its server-side socket.
async fn accept_relay(listener: &TcpListener) -> WebSocketStream<TcpStream> {
    let (socket, _) = listener.accept().await.unwrap();
    tokio_tungstenite::accept_async(socket).await.unwrap()
}

async fn next_binary(ws: &mut WebSocketStream<TcpStream>) -> Frame {
    loop {
        let message = tokio::time::timeout(Duration::from_secs(5), ws.next())
            .await
            .expect("timed out waiting for the host")
            .unwrap()
            .unwrap();
        if let Message::Binary(bytes) = message {
            return frame::decode(&bytes).unwrap();
        }
        if let Message::Text(text) = message
            && text.as_str() == "ping"
        {
            ws.send(Message::Text("pong".into())).await.unwrap();
        }
    }
}

fn sequenced(frame_type: u8, seq: u32, payload: Vec<u8>) -> Message {
    Message::Binary(frame::encode(frame_type, 0, seq, &payload).into())
}

#[tokio::test]
async fn relay_link_resumes_and_replays_unacknowledged_frames_after_a_drop() {
    let node = start_node().await;
    let relay = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let relay_port = relay.local_addr().unwrap().port();
    let url = format!("ws://127.0.0.1:{relay_port}/v1/pipes/test?role=host");
    let ctx = node.ctx.clone();
    tokio::spawn(async move {
        okou_gateway::node::link_relay::run_relay_tunnel(
            &url,
            ctx,
            tokio_util::sync::CancellationToken::new(),
        )
        .await
    });

    let mut ws = accept_relay(&relay).await;
    ws.send(Message::Text(
        json!({ "type": "paired" }).to_string().into(),
    ))
    .await
    .unwrap();
    let resume = next_binary(&mut ws).await;
    assert_eq!(
        (resume.frame_type, frame::decode_u32(&resume.payload)),
        (frame::RESUME, Some(0))
    );
    ws.send(sequenced(frame::RESUME, 0, 0u32.to_be_bytes().to_vec()))
        .await
        .unwrap();
    let hello = Control::Hello {
        versions: [1, 1],
        ticket: ticket(&["svc:meta"]),
        client: frame::ClientInfo {
            kind: "cli".to_string(),
            version: "test".to_string(),
        },
    };
    ws.send(sequenced(
        frame::CONTROL,
        0,
        serde_json::to_vec(&hello).unwrap(),
    ))
    .await
    .unwrap();
    let welcome = next_binary(&mut ws).await;
    assert_eq!((welcome.frame_type, welcome.seq), (frame::CONTROL, 0));

    // Drop the relay connection before acknowledging the welcome.
    drop(ws);
    let mut ws = accept_relay(&relay).await;
    ws.send(Message::Text(
        json!({ "type": "paired" }).to_string().into(),
    ))
    .await
    .unwrap();
    let resume = next_binary(&mut ws).await;
    assert_eq!(
        (resume.frame_type, frame::decode_u32(&resume.payload)),
        (frame::RESUME, Some(1))
    );
    ws.send(sequenced(frame::RESUME, 0, 0u32.to_be_bytes().to_vec()))
        .await
        .unwrap();
    let replayed = next_binary(&mut ws).await;
    assert_eq!(
        replayed, welcome,
        "unacknowledged welcome is replayed with the same seq"
    );

    // A duplicate of an already accepted frame is dropped; the next seq is served.
    ws.send(sequenced(
        frame::CONTROL,
        0,
        serde_json::to_vec(&hello).unwrap(),
    ))
    .await
    .unwrap();
    let open = json!({ "target": "svc:meta" }).to_string().into_bytes();
    ws.send(Message::Binary(
        frame::encode(frame::OPEN, 1, 1, &open).into(),
    ))
    .await
    .unwrap();
    let open_ok = next_binary(&mut ws).await;
    assert_eq!(
        (open_ok.frame_type, open_ok.stream_id, open_ok.seq),
        (frame::OPEN_OK, 1, 1)
    );
}

#[tokio::test]
async fn relay_sessions_report_whether_revocation_or_shutdown_cut_them() {
    for (revoke, expected) in [(true, "access_revoked"), (false, "shutdown")] {
        let node = start_node().await;
        let relay = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let relay_port = relay.local_addr().unwrap().port();
        let url = format!("ws://127.0.0.1:{relay_port}/v1/pipes/test?role=host");
        let ctx = node.ctx.clone();
        let tunnel = tokio::spawn(async move {
            let cancel = ctx.session_token();
            okou_gateway::node::link_relay::run_relay_tunnel(&url, ctx, cancel).await
        });
        let mut ws = accept_relay(&relay).await;
        ws.send(Message::Text(
            json!({ "type": "paired" }).to_string().into(),
        ))
        .await
        .unwrap();
        assert_eq!(next_binary(&mut ws).await.frame_type, frame::RESUME);

        if revoke {
            node.ctx.revoke_all();
        } else {
            node.ctx.shutdown_token().cancel();
        }
        let close = loop {
            let message = tokio::time::timeout(Duration::from_secs(5), ws.next())
                .await
                .expect("timed out waiting for the close message")
                .unwrap()
                .unwrap();
            if let Message::Text(text) = message
                && let Ok(value) = serde_json::from_str::<Value>(text.as_str())
                && value["type"] == "close"
            {
                break value;
            }
        };
        assert_eq!(close, json!({ "type": "close", "reason": expected }));
        // Like the relay, answer the node's Close and then close the connection.
        while let Some(Ok(_)) = ws.next().await {}
        drop(ws);
        assert_eq!(tunnel.await.unwrap(), expected);
    }
}

#[tokio::test]
async fn loopback_only_tickets_open_loopback_sessions_and_nothing_else() {
    let node = start_node().await;
    let mut client = Client::connect(node.port).await;
    let welcome = client
        .hello(&link_ticket(&["svc:fs"], "loopback"), "web")
        .await;
    assert!(matches!(welcome, Control::Welcome { .. }), "{welcome:?}");

    let mut client = Client::connect(node.port).await;
    let unknown = client.hello(&link_ticket(&["svc:fs"], "lan"), "web").await;
    assert!(
        matches!(&unknown, Control::Error { code, .. } if code == "ticket_invalid"),
        "{unknown:?}"
    );

    // Over the relay, the same ticket fails the handshake and a session opened
    // with an approved ticket cannot re-authenticate to it.
    let relay = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let relay_port = relay.local_addr().unwrap().port();
    for (hello_ticket, reauth_ticket) in [
        (link_ticket(&["svc:fs"], "loopback"), None),
        (
            ticket(&["svc:fs"]),
            Some(link_ticket(&["svc:fs"], "loopback")),
        ),
    ] {
        let url = format!("ws://127.0.0.1:{relay_port}/v1/pipes/test?role=host");
        let ctx = node.ctx.clone();
        tokio::spawn(async move {
            let cancel = ctx.session_token();
            okou_gateway::node::link_relay::run_relay_tunnel(&url, ctx, cancel).await
        });
        let mut ws = accept_relay(&relay).await;
        ws.send(Message::Text(
            json!({ "type": "paired" }).to_string().into(),
        ))
        .await
        .unwrap();
        assert_eq!(next_binary(&mut ws).await.frame_type, frame::RESUME);
        ws.send(sequenced(frame::RESUME, 0, 0u32.to_be_bytes().to_vec()))
            .await
            .unwrap();
        let hello = Control::Hello {
            versions: [1, 1],
            ticket: hello_ticket,
            client: frame::ClientInfo {
                kind: "web".to_string(),
                version: "test".to_string(),
            },
        };
        ws.send(sequenced(
            frame::CONTROL,
            0,
            serde_json::to_vec(&hello).unwrap(),
        ))
        .await
        .unwrap();
        let reply: Control = serde_json::from_slice(&next_binary(&mut ws).await.payload).unwrap();
        let Some(reauth_ticket) = reauth_ticket else {
            assert!(
                matches!(&reply, Control::Error { code, .. } if code == "ticket_invalid"),
                "{reply:?}"
            );
            continue;
        };
        assert!(matches!(reply, Control::Welcome { .. }), "{reply:?}");
        let reauth = Control::Reauth {
            ticket: reauth_ticket,
        };
        ws.send(sequenced(
            frame::CONTROL,
            1,
            serde_json::to_vec(&reauth).unwrap(),
        ))
        .await
        .unwrap();
        let reply: Control = serde_json::from_slice(&next_binary(&mut ws).await.payload).unwrap();
        assert!(
            matches!(&reply, Control::Error { code, .. } if code == "ticket_invalid"),
            "{reply:?}"
        );
    }
}

#[tokio::test]
async fn reauth_extends_the_ticket_for_the_same_subject() {
    let node = start_node().await;
    let mut client = Client::connect(node.port).await;
    client.hello(&ticket(&["svc:meta"]), "web").await;
    let exp = now_unix() + 600;
    let reauth = Control::Reauth {
        ticket: sign_ticket(NODE_ID, &["svc:meta"], exp),
    };
    client
        .send(frame::CONTROL, 0, serde_json::to_vec(&reauth).unwrap())
        .await;
    let reply: Control = serde_json::from_slice(&client.recv().await.unwrap().payload).unwrap();
    assert_eq!(reply, Control::ReauthOk { ticket_exp: exp });
}

async fn direct_http(port: u16, request: &str) -> String {
    let mut socket = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    socket.write_all(request.as_bytes()).await.unwrap();
    let mut response = String::new();
    socket.read_to_string(&mut response).await.unwrap();
    response
}

#[tokio::test]
async fn legacy_endpoints_keep_origin_and_local_token_rules() {
    let node = start_node().await;
    let ok = direct_http(
        node.port,
        &format!("GET /ping HTTP/1.1\r\nOrigin: https://app.okou.ai\r\nAuthorization: Bearer {LOCAL_TOKEN}\r\n\r\n"),
    )
    .await;
    assert!(ok.starts_with("HTTP/1.1 200 OK"), "{ok}");
    assert!(ok.contains("Access-Control-Allow-Origin: https://app.okou.ai"));
    assert!(ok.contains(&format!("\"hostId\":\"{NODE_ID}\"")));
    assert!(ok.contains("\"appVersion\":\"9.9.9\""));

    let no_origin = direct_http(
        node.port,
        &format!("GET /ping HTTP/1.1\r\nAuthorization: Bearer {LOCAL_TOKEN}\r\n\r\n"),
    )
    .await;
    assert!(no_origin.starts_with("HTTP/1.1 403"), "{no_origin}");
    let bad_token = direct_http(
        node.port,
        "GET /ping HTTP/1.1\r\nOrigin: https://app.okou.ai\r\nAuthorization: Bearer nope\r\n\r\n",
    )
    .await;
    assert!(bad_token.starts_with("HTTP/1.1 401"), "{bad_token}");
    let preflight = direct_http(
        node.port,
        "OPTIONS /files/search HTTP/1.1\r\nOrigin: http://localhost:3000\r\n\r\n",
    )
    .await;
    assert!(preflight.starts_with("HTTP/1.1 204"), "{preflight}");
    assert!(preflight.contains("Access-Control-Allow-Private-Network: true"));

    let search = direct_http(
        node.port,
        &format!("GET /files/search?workspaceId=ws_1&q=cargo.toml HTTP/1.1\r\nOrigin: https://app.okou.ai\r\nAuthorization: Bearer {LOCAL_TOKEN}\r\n\r\n"),
    )
    .await;
    assert!(search.contains("\"path\":\"Cargo.toml\""), "{search}");
}

#[tokio::test]
async fn direct_service_requests_need_a_ticket() {
    let node = start_node().await;
    let missing = direct_http(node.port, "GET /v1/meta HTTP/1.1\r\n\r\n").await;
    assert!(missing.starts_with("HTTP/1.1 401"), "{missing}");
    let meta_ticket = ticket(&["svc:fs"]);
    let wrong_scope = direct_http(
        node.port,
        &format!("GET /v1/meta HTTP/1.1\r\nAuthorization: Bearer {meta_ticket}\r\n\r\n"),
    )
    .await;
    assert!(wrong_scope.starts_with("HTTP/1.1 403"), "{wrong_scope}");
}

#[tokio::test]
async fn fs_write_then_ranged_read_round_trips() {
    let node = start_node().await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("note.txt");
    let fs_ticket = ticket(&["svc:fs"]);
    let write = direct_http(
        node.port,
        &format!(
            "PUT /v1/fs/write?path={} HTTP/1.1\r\nAuthorization: Bearer {fs_ticket}\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n",
            path.display()
        ),
    )
    .await;
    assert!(write.starts_with("HTTP/1.1 204"), "{write}");
    assert_eq!(std::fs::read_to_string(&path).unwrap(), "hello world");
    let read = direct_http(
        node.port,
        &format!(
            "GET /v1/fs/read?path={} HTTP/1.1\r\nAuthorization: Bearer {fs_ticket}\r\nRange: bytes=6-\r\n\r\n",
            path.display()
        ),
    )
    .await;
    assert!(read.starts_with("HTTP/1.1 206"), "{read}");
    assert!(read.ends_with("\r\n\r\nworld"), "{read}");
}

async fn fs_get(port: u16, fs_ticket: &str, target: &str) -> String {
    direct_http(
        port,
        &format!("GET {target} HTTP/1.1\r\nAuthorization: Bearer {fs_ticket}\r\n\r\n"),
    )
    .await
}

#[tokio::test]
async fn an_allowed_root_confines_search_read_write_and_listing() {
    let outer = tempfile::tempdir().unwrap();
    let outer_path = outer.path().canonicalize().unwrap();
    let root = outer_path.join("root");
    std::fs::create_dir_all(root.join("releases/v2")).unwrap();
    std::os::unix::fs::symlink("releases/v2", root.join("current")).unwrap();
    std::fs::write(root.join("inside-note.txt"), "kept in the root").unwrap();
    std::fs::write(outer_path.join("outside-secret.txt"), "beyond the root").unwrap();
    let node = start_node_with(Some(root.clone()), static_keys()).await;
    let fs_ticket = ticket(&["svc:fs"]);
    let root = root.display();
    let parent = outer_path.display();

    // `..` after a symlink names the root to the OS and its parent to code
    // that removes `..` lexically. The search scans what the check approved.
    let through_symlink = format!("{root}/current/../..");
    let outside = fs_get(
        node.port,
        &fs_ticket,
        &format!("/v1/fs/search?workspace={through_symlink}&q=outside-secret"),
    )
    .await;
    assert!(outside.starts_with("HTTP/1.1 200"), "{outside}");
    assert!(!outside.contains("outside-secret"), "{outside}");
    let inside = fs_get(
        node.port,
        &fs_ticket,
        &format!("/v1/fs/search?workspace={through_symlink}&q=inside-note"),
    )
    .await;
    assert!(inside.starts_with("HTTP/1.1 200"), "{inside}");
    assert!(inside.contains("\"path\":\"inside-note.txt\""), "{inside}");

    // Each service refuses a path outside the root.
    let search = fs_get(
        node.port,
        &fs_ticket,
        &format!("/v1/fs/search?workspace={parent}&q=outside-secret"),
    )
    .await;
    assert!(search.starts_with("HTTP/1.1 403"), "{search}");
    assert!(
        search.contains("\"code\":\"permission_denied\""),
        "{search}"
    );
    let list = fs_get(node.port, &fs_ticket, &format!("/v1/fs/list?path={parent}")).await;
    assert!(list.starts_with("HTTP/1.1 403"), "{list}");
    assert!(list.contains("\"code\":\"permission_denied\""), "{list}");
    let read = fs_get(
        node.port,
        &fs_ticket,
        &format!("/v1/fs/read?path={parent}/outside-secret.txt"),
    )
    .await;
    assert!(read.starts_with("HTTP/1.1 400"), "{read}");
    assert!(!read.contains("beyond the root"), "{read}");
    let write = direct_http(
        node.port,
        &format!(
            "PUT /v1/fs/write?path={parent}/planted.txt HTTP/1.1\r\nAuthorization: Bearer {fs_ticket}\r\nContent-Length: 1\r\n\r\nx"
        ),
    )
    .await;
    assert!(write.starts_with("HTTP/1.1 400"), "{write}");
    assert!(!outer_path.join("planted.txt").exists());

    // Inside the root the same services answer.
    let read = fs_get(
        node.port,
        &fs_ticket,
        &format!("/v1/fs/read?path={root}/current/../../inside-note.txt"),
    )
    .await;
    assert!(read.starts_with("HTTP/1.1 200"), "{read}");
    assert!(read.ends_with("kept in the root"), "{read}");
}

#[tokio::test]
async fn expired_session_tickets_reject_new_streams_until_reauth() {
    let node = start_node().await;
    let mut client = Client::connect(node.port).await;
    client
        .hello(&sign_ticket(NODE_ID, &["svc:meta"], now_unix() + 1), "web")
        .await;
    tokio::time::sleep(Duration::from_millis(2100)).await;
    assert_eq!(rst_code(&client.open(1, "svc:meta").await), "unauthorized");
    let reauth = Control::Reauth {
        ticket: ticket(&["svc:meta"]),
    };
    client
        .send(frame::CONTROL, 0, serde_json::to_vec(&reauth).unwrap())
        .await;
    let reply: Control = serde_json::from_slice(&client.recv().await.unwrap().payload).unwrap();
    assert!(matches!(reply, Control::ReauthOk { .. }), "{reply:?}");
    assert_eq!(client.open(3, "svc:meta").await.frame_type, frame::OPEN_OK);
}

#[tokio::test]
async fn access_revocation_closes_every_session() {
    let node = start_node().await;
    let mut first = Client::connect(node.port).await;
    let mut second = Client::connect(node.port).await;
    first.hello(&ticket(&["svc:meta"]), "web").await;
    second.hello(&ticket(&["svc:meta"]), "cli").await;
    node.ctx.revoke_all();
    assert!(first.recv().await.is_none());
    assert!(second.recv().await.is_none());
    let mut after = Client::connect(node.port).await;
    assert!(matches!(
        after.hello(&ticket(&["svc:meta"]), "web").await,
        Control::Welcome { .. }
    ));
}
