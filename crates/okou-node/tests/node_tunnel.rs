#![cfg(test)]
//! Node tunnel behavior over the Pipe relay and WebRTC.

use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use futures_util::{SinkExt, StreamExt};
use okou_node::directories::DirectoryBrowser;
use okou_node::node::context::{NodeContext, NodeContextOptions, NodeKind, Workspace};
use okou_node::node::exec_codec;
use okou_node::node::frame::{self, Control, read_json, write_json};
use okou_node::node::ticket::{TicketKeys, now_unix};
use serde_json::{Value, json};
use std::future::poll_fn;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, oneshot};
use tokio_tungstenite::WebSocketStream;
use tokio_tungstenite::tungstenite::Message;
use tokio_util::compat::{Compat, FuturesAsyncReadCompatExt, TokioAsyncReadCompatExt};

const NODE_ID: &str = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
/// RFC 8032 test vector 1; the same key signs `fixtures/node-tunnel/tickets.json`.
const SEED_HEX: &str = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60";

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
    start_node_with(static_keys()).await
}

async fn start_node_with(keys: Arc<TicketKeys>) -> Node {
    start_node_with_clock(keys, Arc::new(now_unix)).await
}

async fn start_node_with_clock(
    keys: Arc<TicketKeys>,
    clock: Arc<dyn Fn() -> u64 + Send + Sync>,
) -> Node {
    // Give worker processes the same activity logging as in-process services.
    okou_node::configure_activity_log(true, false);
    let home = std::env::temp_dir();
    let ctx = NodeContext::with_clock(
        NodeContextOptions {
            kind: NodeKind::Desktop,
            desktop_version: Some("9.9.9".to_string()),
            keys,
            directories: Arc::new(DirectoryBrowser::new(home)),
            node_id: Some(NODE_ID.to_string()),
        },
        clock,
    );
    ctx.update_state(|state| {
        state.workspaces = vec![Workspace {
            id: "ws_1".to_string(),
            path: env!("CARGO_MANIFEST_DIR").to_string(),
        }];
    });
    Node { ctx }
}

type Channel = Compat<yamux::Stream>;

struct Client {
    requests: mpsc::Sender<oneshot::Sender<Channel>>,
    control: Channel,
    active: Option<Channel>,
}

impl Client {
    async fn connect(node: &Node) -> Self {
        let relay = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let relay_port = relay.local_addr().unwrap().port();
        let url = format!("ws://127.0.0.1:{relay_port}/v1/pipes/test?role=host");
        let ctx = node.ctx.clone();
        tokio::spawn(async move {
            let cancel = ctx.session_token();
            okou_node::node::link_relay::run_relay_tunnel(&url, ctx, cancel).await
        });
        let mut ws = accept_relay(&relay).await;
        ws.send(Message::Text(json!({"type":"paired"}).to_string().into()))
            .await
            .unwrap();
        Self::paired(ws).await
    }

    async fn paired<S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Send + Unpin + 'static>(
        mut ws: WebSocketStream<S>,
    ) -> Self {
        let (io, mut socket) = tokio::io::duplex(65536);
        tokio::spawn(async move {
            let mut buffer = vec![0; 65536];
            loop {
                tokio::select! {
                    message = ws.next() => match message {
                        Some(Ok(Message::Binary(data))) => {
                            if socket.write_all(&data).await.is_err() {
                                break;
                            }
                        }
                        Some(Ok(Message::Text(_) | Message::Ping(_) | Message::Pong(_))) => {}
                        _ => break,
                    },
                    result = socket.read(&mut buffer) => match result {
                        Ok(0) | Err(_) => break,
                        Ok(count) => {
                            let data = Message::Binary(buffer[..count].to_vec().into());
                            if ws.send(data).await.is_err() {
                                break;
                            }
                        }
                    }
                }
            }
            let _ = socket.shutdown().await;
            let _ = tokio::io::copy(&mut socket, &mut tokio::io::sink()).await;
        });
        Self::over(io).await
    }
    async fn over(io: tokio::io::DuplexStream) -> Self {
        let mut mux =
            yamux::Connection::new(io.compat(), yamux::Config::default(), yamux::Mode::Client);
        let control = poll_fn(|cx| mux.poll_new_outbound(cx))
            .await
            .unwrap()
            .compat();
        let (requests, mut incoming) = mpsc::channel::<oneshot::Sender<Channel>>(1);
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = poll_fn(|cx| mux.poll_next_inbound(cx)) => break,
                    request = incoming.recv() => {
                        let Some(reply) = request else { break };
                        let Ok(stream) = poll_fn(|cx| mux.poll_new_outbound(cx)).await else {
                            break;
                        };
                        let _ = reply.send(stream.compat());
                    }
                }
            }
        });
        Self {
            requests,
            control,
            active: None,
        }
    }

    async fn hello(&mut self, ticket: &str, kind: &str) -> Control {
        self.exchange(Control::Hello {
            watch_relay: false,
            versions: [2, 2],
            ticket: ticket.into(),
            client: frame::ClientInfo {
                kind: kind.into(),
                version: "test".into(),
            },
        })
        .await
    }
    async fn exchange(&mut self, request: Control) -> Control {
        write_json(&mut self.control, &request).await.unwrap();
        read_json(&mut self.control).await.unwrap()
    }
    async fn closed(&mut self) -> bool {
        tokio::time::timeout(Duration::from_secs(5), self.control.read_u8())
            .await
            .unwrap()
            .is_err()
    }
    async fn open(&mut self, target: &str) -> Control {
        self.open_with(json!({"target":target})).await
    }
    async fn open_with(&mut self, request: Value) -> Control {
        let (sender, receiver) = oneshot::channel();
        self.requests.send(sender).await.unwrap();
        let mut stream = receiver.await.unwrap();
        write_json(&mut stream, &request).await.unwrap();
        let reply = read_json(&mut stream).await.unwrap();
        if reply == Control::Opened {
            self.active = Some(stream);
        }
        reply
    }
    fn stream(&mut self) -> &mut Channel {
        self.active.as_mut().unwrap()
    }
    async fn read(&mut self) -> Vec<u8> {
        let mut bytes = vec![0; 65536];
        let count = tokio::time::timeout(Duration::from_secs(5), self.stream().read(&mut bytes))
            .await
            .unwrap()
            .unwrap();
        assert_ne!(count, 0);
        bytes.truncate(count);
        bytes
    }
    async fn http(&mut self, target: &str, request: String) -> String {
        assert_eq!(self.open(target).await, Control::Opened);
        self.stream().write_all(request.as_bytes()).await.unwrap();
        self.stream().shutdown().await.unwrap();
        let mut response = String::new();
        self.stream().read_to_string(&mut response).await.unwrap();
        response
    }
}

fn rejection_code(reply: &Control) -> &str {
    let Control::Error { code, .. } = reply else {
        panic!("Expected refusal, got {reply:?}")
    };
    code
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
        let mut client = Client::connect(&node).await;
        match client.hello(&ticket, "web").await {
            Control::Error { code, .. } => assert_eq!(code, expected),
            other => panic!("expected error, got {other:?}"),
        }
        assert!(client.closed().await, "link closes after a handshake error");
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
    let node = start_node_with(TicketKeys::from_api(&api.base_url())).await;
    let mut client = Client::connect(&node).await;
    let welcome = client.hello(&ticket(&["svc:meta"]), "web").await;
    assert!(matches!(welcome, Control::Welcome { .. }), "{welcome:?}");

    // An API from before the keys route answers 404: no ticket verifies.
    let old_api = httpmock::MockServer::start_async().await;
    let node = start_node_with(TicketKeys::from_api(&old_api.base_url())).await;
    let mut client = Client::connect(&node).await;
    match client.hello(&ticket(&["svc:meta"]), "web").await {
        Control::Error { code, .. } => assert_eq!(code, "ticket_invalid"),
        other => panic!("expected error, got {other:?}"),
    }
}

#[tokio::test]
async fn serves_meta_over_the_tunnel_and_enforces_ticket_scope() {
    let node = start_node().await;
    let meta_ticket = ticket(&["svc:meta", "svc:fs"]);
    let mut client = Client::connect(&node).await;
    match client.hello(&meta_ticket, "web").await {
        Control::Welcome {
            node_id,
            services,
            version,
            kind,
            ..
        } => {
            assert_eq!(node_id, NODE_ID);
            assert_eq!(version, 2);
            assert_eq!(kind, "desktop");
            assert_eq!(services, vec!["svc:meta", "svc:fs"]);
        }
        other => panic!("expected welcome, got {other:?}"),
    }
    let response = client
        .http(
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
            "svc:fs",
            format!(
                "GET /v1/fs/search?workspace={}&q=cargo.toml HTTP/1.1\r\nAuthorization: Bearer {meta_ticket}\r\n\r\n",
                env!("CARGO_MANIFEST_DIR")
            ),
        )
        .await;
    let body: Value = serde_json::from_str(search.split("\r\n\r\n").nth(1).unwrap()).unwrap();
    assert_eq!(body["items"][0]["path"], "Cargo.toml", "{search}");

    assert_eq!(
        rejection_code(&client.open("svc:exec").await),
        "policy_denied"
    );
    assert_eq!(
        rejection_code(&client.open("tcp://printer.invalid:1").await),
        "policy_denied"
    );
    assert_eq!(rejection_code(&client.open("svc:unknown").await), "refused");
}

#[tokio::test]
async fn browser_clients_cannot_open_tcp_targets() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["tcp", "svc:exec"]), "web").await;
    assert_eq!(
        rejection_code(&client.open("tcp://192.0.2.1:22").await),
        "policy_denied"
    );
    assert_eq!(
        rejection_code(&client.open("svc:exec").await),
        "policy_denied"
    );
}

async fn start_exec(client: &mut Client, exec_ticket: &str, body: Value) -> Vec<u8> {
    start_exec_with_headers(client, exec_ticket, body, "").await
}

/// `headers` are extra request header lines, each ending in CRLF.
async fn start_exec_with_headers(
    client: &mut Client,
    exec_ticket: &str,
    body: Value,
    headers: &str,
) -> Vec<u8> {
    assert_eq!(client.open("svc:exec").await, Control::Opened);
    let body = body.to_string();
    let request = format!(
        "POST /v1/exec HTTP/1.1\r\nAuthorization: Bearer {exec_ticket}\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Type: application/json\r\n{headers}Content-Length: {}\r\n\r\n{body}",
        body.len()
    );
    client.stream().write_all(request.as_bytes()).await.unwrap();
    let mut bytes = Vec::new();
    loop {
        bytes.extend_from_slice(&client.read().await);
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
        decoder.push(&client.read().await);
    }
}

#[tokio::test]
async fn exec_streams_stdio_and_reports_exit() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(&node).await;
    client.hello(&exec_ticket, "cli").await;
    let rest = start_exec(
        &mut client,
        &exec_ticket,
        json!({ "script": "read line; echo \"got $line\"; echo err >&2; exit 3" }),
    )
    .await;
    let stdin = exec_codec::encode(exec_codec::STDIN, b"hello\n");
    let eof = exec_codec::encode(exec_codec::STDIN_EOF, b"");
    client
        .stream()
        .write_all(&[stdin, eof].concat())
        .await
        .unwrap();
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

async fn exec_with_inherited_pipe(request: Value) -> (exec_codec::ExitPayload, Value) {
    let node = start_node().await;
    let auth = ticket(&["svc:exec"]);
    let mut client = Client::connect(&node).await;
    client.hello(&auth, "cli").await;
    let thread_id = uuid::Uuid::new_v4().to_string();
    let pending = start_exec_with_headers(
        &mut client,
        &auth,
        request,
        &format!("X-Okou-Thread-Id: {thread_id}\r\n"),
    )
    .await;
    let messages = tokio::time::timeout(
        Duration::from_secs(2),
        read_exec_messages(&mut client, pending),
    )
    .await
    .expect("EXIT should arrive before the inherited pipe closes");
    let stdout: Vec<_> = messages
        .iter()
        .filter(|(tag, _)| *tag == exec_codec::STDOUT)
        .flat_map(|(_, bytes)| bytes.iter().copied())
        .collect();
    assert_eq!(stdout, b"tail");
    let exit = serde_json::from_slice(&messages.last().unwrap().1).unwrap();
    let records = activity_records(2, |r| r["threadId"] == thread_id).await;
    assert_eq!(records.len(), 2, "{records:?}");
    assert_eq!(records[0]["status"], "running");
    (exit, records[1].clone())
}

#[tokio::test]
async fn argv_drains_trailing_bytes_without_waiting_for_inherited_stdout() {
    // Wait for the shell to be reaped before writing the last stdout bytes.
    let command = r#"
        (while kill -0 "$$" 2>/dev/null; do sleep 0.01; done
         printf tail; exec sleep 3) 2>/dev/null &
    "#;
    let (exit, record) =
        exec_with_inherited_pipe(json!({ "argv": ["/bin/sh", "-c", command] })).await;
    assert!(!exit.timed_out);
    assert_eq!(exit.code, Some(0));
    assert_eq!(record["status"], "succeeded");
    assert_eq!(record["stdout"], "tail");
}

#[tokio::test]
async fn argv_reports_timeout_without_waiting_for_inherited_stderr() {
    // Only the child inherits SIG_IGN and keeps stderr open after TERM.
    let command = "trap '' TERM; sleep 3 >/dev/null & trap - TERM; printf tail; wait";
    let (exit, record) = exec_with_inherited_pipe(json!({
        "argv": ["/bin/sh", "-c", command], "timeoutMs": 150,
    }))
    .await;
    assert!(exit.timed_out);
    assert_eq!(exit.signal.as_deref(), Some("TERM"));
    assert_eq!(record["status"], "failed");
    assert_eq!(record["signal"], "TERM");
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
        *pending = client.read().await;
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

// Allow 64 KiB for the child pipe on top of the 1 MiB stdin queue.
const STALLED_STDIN_FRAMES: usize = 17;

#[tokio::test]
async fn resetting_an_argv_exec_stream_ends_its_process_group_and_records_the_cancel() {
    let node = start_node().await;
    check_argv_reset(&node, 0).await;
}

#[tokio::test]
async fn resetting_an_argv_stream_with_stalled_stdin_cancels_only_that_exec() {
    let node = start_node().await;
    check_argv_reset(&node, STALLED_STDIN_FRAMES).await;
}

#[tokio::test]
async fn resetting_an_argv_stream_with_stalled_stdin_reaches_the_worker() {
    use okou_node::node::worker::Worker;
    let node = start_node().await;
    let exe = std::path::Path::new(env!("CARGO_BIN_EXE_okou-node"));
    node.ctx.set_worker(Some(
        Worker::start(exe, env!("CARGO_PKG_VERSION")).await.unwrap(),
    ));
    // Also exhaust the receive window between the supervisor and worker.
    check_argv_reset(&node, 256).await;
}

async fn check_argv_reset(node: &Node, frames: usize) {
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(node).await;
    client.hello(&exec_ticket, "cli").await;
    let thread_id = uuid::Uuid::new_v4().to_string();
    // The shell and its background child share the exec's process group.
    let mut pending = start_exec_with_headers(
        &mut client,
        &exec_ticket,
        json!({ "argv": ["/bin/sh", "-c", "sleep 30 & echo $$ $!; wait"] }),
        &format!("X-Okou-Thread-Id: {thread_id}\r\n"),
    )
    .await;
    let mut decoder = exec_codec::Decoder::default();
    let pids = shell_and_sleep_pids(&mut client, &mut decoder, &mut pending).await;
    assert_eq!(pids.len(), 2);
    if frames > 0 {
        // Neither process reads stdin. The relay may run out of credit.
        let frame = exec_codec::encode(exec_codec::STDIN, &vec![42; exec_codec::MAX_PAYLOAD_BYTES]);
        let stream = client.stream();
        tokio::time::timeout(Duration::from_secs(5), async {
            for _ in 0..STALLED_STDIN_FRAMES {
                stream.write_all(&frame).await.unwrap();
            }
            stream.flush().await.unwrap();
        })
        .await
        .expect("could not fill stdin");
        if frames > STALLED_STDIN_FRAMES {
            let flood = async {
                for _ in STALLED_STDIN_FRAMES..frames {
                    stream.write_all(&frame).await.unwrap();
                }
            };
            assert!(
                tokio::time::timeout(Duration::from_millis(500), flood)
                    .await
                    .is_err(),
                "stalled input should backpressure the client"
            );
        }
    }
    assert!(pids.iter().all(|pid| process_alive(*pid)));
    client.active.take();
    let pending = start_exec(
        &mut client,
        &exec_ticket,
        json!({ "argv": ["/bin/sh", "-c", "exit 0"] }),
    )
    .await;
    let messages = read_exec_messages(&mut client, pending).await;
    let exit: exec_codec::ExitPayload =
        serde_json::from_slice(&messages.last().unwrap().1).unwrap();
    assert_eq!(exit.code, Some(0));
    let survivors = wait_for_exit(&pids).await;
    assert!(
        survivors.is_empty(),
        "exec processes {survivors:?} survived stream reset"
    );

    let records = activity_records(2, |record| {
        record["threadId"] == thread_id && record["pid"] == pids[0]
    })
    .await;
    assert_eq!(records.len(), 2, "{records:?}");
    assert_eq!(records[0]["status"], "running");
    assert_eq!(records[1]["status"], "cancelled");
}

#[tokio::test]
async fn a_script_keeps_running_after_its_stream_resets_like_a_legacy_remote_exec() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(&node).await;
    client.hello(&exec_ticket, "cli").await;
    let mut pending = start_exec(
        &mut client,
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

    client.active.take();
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
    let mut client = Client::connect(&node).await;
    client.hello(&exec_ticket, "cli").await;
    let mut pending = start_exec(
        &mut client,
        &exec_ticket,
        json!({ "script": "sleep 30 & echo $$ $!; wait" }),
    )
    .await;
    let mut decoder = exec_codec::Decoder::default();
    let pids = shell_and_sleep_pids(&mut client, &mut decoder, &mut pending).await;
    client
        .stream()
        .write_all(&exec_codec::encode(exec_codec::SIGNAL, b"KILL"))
        .await
        .unwrap();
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
    let mut client = Client::connect(&node).await;
    client.hello(&exec_ticket, "cli").await;
    let pending = start_exec(
        &mut client,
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

#[tokio::test]
async fn preview_keeps_middle_failure_and_final_result_in_one_bounded_reply() {
    let node = start_node().await;
    let auth = ticket(&["svc:exec"]);
    let mut client = Client::connect(&node).await;
    client.hello(&auth, "cli").await;
    let pending = start_exec(
        &mut client,
        &auth,
        json!({
            "script": r#"awk 'BEGIN {
              for (i=1; i<=15000; i++)
                if (i==8100) print "not ok 8100\nexpected 12, received 11"
                else print "ok", i
              print "14999 passed, 1 failed"
            }'; printf 'warning\n' >&2; exit 3"#,
            "previewBytes": 16384,
        }),
    )
    .await;
    let messages = read_exec_messages(&mut client, pending).await;
    let output = |kind| {
        messages
            .iter()
            .filter(|(t, _)| *t == kind)
            .flat_map(|(_, p)| p.iter().copied())
            .collect::<Vec<_>>()
    };
    let preview = String::from_utf8(output(exec_codec::STDOUT)).unwrap();
    let stderr = output(exec_codec::STDERR);
    assert!(preview.len() + stderr.len() <= 16384);
    assert_eq!(stderr, b"warning\n");
    assert!(preview.starts_with("L1: ok 1\n"));
    assert!(preview.contains("L8100: not ok 8100\nL8101: expected 12, received 11"));
    assert!(preview.contains("L15002: 14999 passed, 1 failed"));
    let kept: exec_codec::TruncatedPayload =
        serde_json::from_slice(&output(exec_codec::TRUNCATED)).unwrap();
    assert_eq!(kept.bytes_sent, preview.len() as u64);
    let raw = std::fs::read_to_string(&kept.path).unwrap();
    assert_eq!(raw.lines().count(), 15002);
    let exit: exec_codec::ExitPayload = serde_json::from_slice(&output(exec_codec::EXIT)).unwrap();
    assert_eq!(exit.code, Some(3));
    assert_eq!(exit.stdout_bytes, Some(raw.len() as u64));
    std::fs::remove_dir_all(std::path::Path::new(&kept.path).parent().unwrap()).unwrap();
}

#[tokio::test]
async fn binary_preview_points_to_original_bytes_without_sending_them() {
    let node = start_node().await;
    let auth = ticket(&["svc:exec"]);
    let mut client = Client::connect(&node).await;
    client.hello(&auth, "cli").await;
    let pending = start_exec(
        &mut client,
        &auth,
        json!({
            "script": "printf 'a\\000b'; printf '检查' >&2", "previewBytes": 16384,
        }),
    )
    .await;
    let messages = read_exec_messages(&mut client, pending).await;
    let kept: exec_codec::TruncatedPayload = serde_json::from_slice(&messages[1].1).unwrap();
    assert_eq!(kept.bytes_sent, 0);
    assert_eq!(std::fs::read(&kept.path).unwrap(), b"a\0b");
    assert_eq!(
        messages[2],
        (exec_codec::STDERR, "检查".as_bytes().to_vec())
    );
    std::fs::remove_dir_all(std::path::Path::new(&kept.path).parent().unwrap()).unwrap();
}

/// Waits until the Desktop activity log has `count` records matching `filter`.
async fn activity_records(count: usize, filter: impl Fn(&Value) -> bool) -> Vec<Value> {
    let log = okou_node::config::home_dir()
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
    let mut client = Client::connect(&node).await;
    client.hello(&cli_ticket, "cli").await;

    // Exec: thread labels from headers, the working directory, and the start
    // of each output stream (stderr exceeds the preview).
    let cwd = std::env::temp_dir().canonicalize().unwrap();
    let pending = start_exec_with_headers(
        &mut client,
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

    // Forward: distinct targets on the same port have separate records.
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target_port = target.local_addr().unwrap().port();
    tokio::spawn(async move {
        loop {
            let _ = target.accept().await;
        }
    });
    for host in ["127.0.0.1", "localhost", "localhost"] {
        let open = json!({
            "target": format!("tcp://{host}:{target_port}"),
            "reason": "dev server",
            "threadId": thread_id,
            "threadTitle": "检查日志",
        });
        assert_eq!(client.open_with(open).await, Control::Opened);
    }
    drop(client);
    let forwards = activity_records(4, |record| {
        record["kind"] == "pipe" && record["threadId"] == thread_id.as_str()
    })
    .await;
    assert_eq!(forwards.len(), 4, "{forwards:?}");
    for host in ["127.0.0.1", "localhost"] {
        let records: Vec<_> = forwards
            .iter()
            .filter(|record| record["host"] == host)
            .collect();
        assert_eq!(records.len(), 2);
        assert_eq!(records[0]["status"], "running");
        assert_eq!(records[1]["status"], "succeeded");
        assert_eq!(records[0]["id"], records[1]["id"]);
    }
    for record in forwards {
        assert_eq!(record["port"], target_port);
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
        let mut client = Client::connect(&node).await;
        client.hello(&exec_ticket, "cli").await;
        start_exec(
            &mut client,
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
async fn tcp_half_close_keeps_the_reply_direction_open() {
    let node = start_node().await;
    let target = TcpListener::bind("[::1]:0").await.unwrap();
    let port = target.local_addr().unwrap().port();
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["tcp"]), "cli").await;
    assert_eq!(
        client.open(&format!("tcp://[::1]:{port}")).await,
        Control::Opened
    );
    let (mut socket, _) = target.accept().await.unwrap();
    client.stream().write_all(b"request").await.unwrap();
    client.stream().shutdown().await.unwrap();
    let mut request = Vec::new();
    tokio::time::timeout(Duration::from_secs(5), socket.read_to_end(&mut request))
        .await
        .unwrap()
        .unwrap();
    assert_eq!(request, b"request");
    socket.write_all(b"response").await.unwrap();
    socket.shutdown().await.unwrap();
    let mut response = Vec::new();
    tokio::time::timeout(
        Duration::from_secs(5),
        client.stream().read_to_end(&mut response),
    )
    .await
    .unwrap()
    .unwrap();
    assert_eq!(response, b"response");
}

#[tokio::test]
async fn goaway_rejects_new_streams_and_closes_after_open_streams_end() {
    let node = start_node().await;
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target_port = target.local_addr().unwrap().port();
    let held = tokio::spawn(async move { target.accept().await.unwrap() });
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["tcp"]), "cli").await;
    let tcp_target = format!("tcp://127.0.0.1:{target_port}");
    assert_eq!(client.open(&tcp_target).await, Control::Opened);
    let _socket = held.await.unwrap();

    node.ctx.send_goaway("upgrade");
    assert_eq!(
        read_json::<Control>(&mut client.control).await.unwrap(),
        Control::Goaway {
            reason: "upgrade".into()
        }
    );
    assert_eq!(
        rejection_code(&client.open(&tcp_target).await),
        "going_away"
    );

    client.active.take();
    assert!(
        client.closed().await,
        "session closes once open streams end"
    );
}

/// Accepts one host connection on a fake relay and returns its server-side socket.
async fn accept_relay(listener: &TcpListener) -> WebSocketStream<TcpStream> {
    let (socket, _) = listener.accept().await.unwrap();
    tokio_tungstenite::accept_async(socket).await.unwrap()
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
            okou_node::node::link_relay::run_relay_tunnel(&url, ctx, cancel).await
        });
        let mut ws = accept_relay(&relay).await;
        ws.send(Message::Text(
            json!({ "type": "paired" }).to_string().into(),
        ))
        .await
        .unwrap();
        let mut client = Client::paired(ws).await;
        assert!(matches!(
            client.hello(&ticket(&["svc:meta"]), "cli").await,
            Control::Welcome { .. }
        ));

        if revoke {
            node.ctx.revoke_all();
        } else {
            node.ctx.shutdown_token().cancel();
        }
        assert!(client.closed().await);
        assert_eq!(tunnel.await.unwrap(), expected);
    }
}

#[tokio::test]
async fn restricted_tickets_cannot_open_or_renew_relay_sessions() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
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
            okou_node::node::link_relay::run_relay_tunnel(&url, ctx, cancel).await
        });
        let mut ws = accept_relay(&relay).await;
        ws.send(Message::Text(
            json!({ "type": "paired" }).to_string().into(),
        ))
        .await
        .unwrap();
        let mut relay_client = Client::paired(ws).await;
        let reply = relay_client.hello(&hello_ticket, "web").await;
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
        let reply = relay_client.exchange(reauth).await;
        assert!(
            matches!(&reply, Control::Error { code, .. } if code == "ticket_invalid"),
            "{reply:?}"
        );
    }
}

#[tokio::test]
async fn reauth_extends_the_ticket_for_the_same_subject() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:meta"]), "web").await;
    let exp = now_unix() + 600;
    let reauth = Control::Reauth {
        ticket: sign_ticket(NODE_ID, &["svc:meta"], exp),
    };
    let reply = client.exchange(reauth).await;
    assert_eq!(reply, Control::ReauthOk { ticket_exp: exp });
}

async fn service_http(node: &Node, target: &str, request: &str) -> String {
    let mut client = Client::connect(node).await;
    client.hello(&ticket(&[target]), "cli").await;
    client.http(target, request.to_owned()).await
}

#[tokio::test]
async fn service_requests_need_a_ticket() {
    let node = start_node().await;
    let missing = service_http(&node, "svc:meta", "GET /v1/meta HTTP/1.1\r\n\r\n").await;
    assert!(missing.starts_with("HTTP/1.1 401"), "{missing}");
    let meta_ticket = ticket(&["svc:fs"]);
    let wrong_scope = service_http(
        &node,
        "svc:meta",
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
    let write = service_http(&node, "svc:fs",
        &format!(
            "PUT /v1/fs/write?path={} HTTP/1.1\r\nAuthorization: Bearer {fs_ticket}\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n",
            path.display()
        ),
    )
    .await;
    assert!(write.starts_with("HTTP/1.1 204"), "{write}");
    assert_eq!(std::fs::read_to_string(&path).unwrap(), "hello world");
    let read = service_http(&node, "svc:fs",
        &format!(
            "GET /v1/fs/read?path={} HTTP/1.1\r\nAuthorization: Bearer {fs_ticket}\r\nRange: bytes=6-\r\n\r\n",
            path.display()
        ),
    )
    .await;
    assert!(read.starts_with("HTTP/1.1 206"), "{read}");
    assert!(read.ends_with("\r\n\r\nworld"), "{read}");
}

#[tokio::test]
async fn expired_session_tickets_reject_new_streams_until_reauth() {
    use std::sync::atomic::{AtomicU64, Ordering};

    let initial_now = now_unix();
    let clock = Arc::new(AtomicU64::new(initial_now));
    let node = start_node_with_clock(static_keys(), {
        let clock = Arc::clone(&clock);
        Arc::new(move || clock.load(Ordering::Acquire))
    })
    .await;
    let mut client = Client::connect(&node).await;
    let short_exp = initial_now + 10;
    let welcome = client
        .hello(&sign_ticket(NODE_ID, &["svc:meta"], short_exp), "web")
        .await;
    assert!(matches!(welcome, Control::Welcome { .. }), "{welcome:?}");
    clock.store(short_exp, Ordering::Release);
    assert_eq!(
        rejection_code(&client.open("svc:meta").await),
        "unauthorized"
    );
    let reauth = Control::Reauth {
        ticket: sign_ticket(NODE_ID, &["svc:meta"], initial_now + 300),
    };
    let reply = client.exchange(reauth).await;
    assert!(matches!(reply, Control::ReauthOk { .. }), "{reply:?}");
    assert_eq!(client.open("svc:meta").await, Control::Opened);
}

#[tokio::test]
async fn owner_grant_expiry_closes_the_session_even_after_ticket_renewal() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    let end = now_unix() + 2;
    let grant = sign_payload(json!({
        "iss": "okou-api", "aud": NODE_ID, "sub": "org_1:user_1", "scope": ["svc:meta"],
        "iat": now_unix(), "exp": end, "access_exp": end, "jti": uuid::Uuid::new_v4().to_string(),
    }));
    client.hello(&grant, "cli").await;
    let reply = client
        .exchange(Control::Reauth {
            ticket: ticket(&["svc:meta"]),
        })
        .await;
    assert!(matches!(reply, Control::ReauthOk { .. }));
    assert!(client.closed().await);
}

#[tokio::test]
async fn access_revocation_closes_every_session() {
    let node = start_node().await;
    let mut first = Client::connect(&node).await;
    let mut second = Client::connect(&node).await;
    first.hello(&ticket(&["svc:meta"]), "web").await;
    second.hello(&ticket(&["svc:meta"]), "cli").await;
    node.ctx.revoke_all();
    assert!(first.closed().await);
    assert!(second.closed().await);
    let mut after = Client::connect(&node).await;
    assert!(matches!(
        after.hello(&ticket(&["svc:meta"]), "web").await,
        Control::Welcome { .. }
    ));
}

#[tokio::test]
async fn delegated_session_requires_its_own_pipe_and_exact_services() {
    let node = start_node().await;
    let relay = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let pipe_id = "x".repeat(43);
    let wake = okou_node::pipe_host::parse_pipe_wake_payload(&json!({
        "mode":"tunnel","pipeId":pipe_id,"sub":"org_1:user_1","port":16,"exp":now_unix()+300,
        "hostSig":"h".repeat(43),"relayUrl":format!("ws://127.0.0.1:{}",relay.local_addr().unwrap().port()),
    })).unwrap();
    let _host = tokio::spawn(okou_node::node::link_relay::run_woken_tunnel(
        wake,
        node.ctx.clone(),
        node.ctx.session_token(),
    ));
    let mut ws = accept_relay(&relay).await;
    ws.send(Message::Text(r#"{"type":"paired"}"#.into()))
        .await
        .unwrap();
    let mut client = Client::paired(ws).await;
    let jwt = link_ticket(&["tcp"], &format!("relay:delegate:{pipe_id}"));
    assert!(matches!(
        client.hello(&jwt, "cli").await,
        Control::Welcome { .. }
    ));
    let other = link_ticket(&["svc:exec"], "relay:delegate:another");
    assert!(
        matches!(client.exchange(Control::Reauth{ticket:other}).await,Control::Error{code,..} if code=="ticket_invalid")
    );
    for target in ["svc:exec", "svc:meta", "svc:fs", "tcp://example.test:80"] {
        assert!(
            matches!(client.open(target).await,Control::Error{code,..} if code=="policy_denied"),
            "{target}"
        );
    }
}

#[tokio::test]
async fn delegated_pipe_forwards_until_the_worker_revokes_the_host_link() {
    use std::process::Stdio;
    use tokio::{
        io::{AsyncBufReadExt, BufReader},
        process::Command,
    };
    let api = httpmock::MockServer::start_async().await;
    let public_key = URL_SAFE_NO_PAD.encode(key_pair().public_key().as_ref());
    api.mock_async(|when, then| {
        when.method(httpmock::Method::GET)
            .path("/api/node-tunnel/keys");
        then.status(200)
            .json_body(json!({"keys":[{"kid":"test","publicKey":public_key}]}));
    })
    .await;
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let relay = format!("ws://127.0.0.1:{}", listener.local_addr().unwrap().port());
    let pipe_id = "p".repeat(43);
    let exp = now_unix() + 300;
    let grant = json!({
        "mode":"tunnel","pipeId":pipe_id,"sub":"org_1:user_1","port":16,"exp":exp,
        "clientSig":"c".repeat(43),"relayUrl":relay,
    });
    let ticket = sign_payload(json!({
        "iss":"okou-api","aud":NODE_ID,"sub":"org_1:user_1","scope":["tcp"],
        "iat":now_unix(),"exp":exp,"access_exp":exp,"jti":"delegated",
        "link":format!("relay:delegate:{pipe_id}"),"grant":grant,
    }));
    let mut host = Command::new(env!("CARGO_BIN_EXE_okou-node"))
        .args([
            "desktop",
            "--app-version",
            "1.8.0",
            "--api-url",
            &api.base_url(),
            "--dev-node-id",
            NODE_ID,
        ])
        .kill_on_drop(true)
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .spawn()
        .unwrap();
    let wake = json!({"type":"devPipeWake","payload":{
        "mode":"tunnel","pipeId":pipe_id,"sub":"org_1:user_1","port":16,"exp":exp,
        "hostSig":"h".repeat(43),"relayUrl":relay,
    }});
    host.stdin
        .as_mut()
        .unwrap()
        .write_all(format!("{wake}\n").as_bytes())
        .await
        .unwrap();
    let mut to_host = tokio::time::timeout(Duration::from_secs(5), accept_relay(&listener))
        .await
        .unwrap();
    let mut client = Command::new(env!("CARGO_BIN_EXE_okou-node"))
        .args([
            "pipe",
            "0",
            "--connection-id",
            NODE_ID,
            "--target",
            &format!("tcp://{}", target.local_addr().unwrap()),
            "--api-url",
            &api.base_url(),
        ])
        .kill_on_drop(true)
        .stdin(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    client
        .stdin
        .take()
        .unwrap()
        .write_all(format!("{ticket}\n").as_bytes())
        .await
        .unwrap();
    let mut to_client = tokio::time::timeout(Duration::from_secs(5), accept_relay(&listener))
        .await
        .unwrap();
    for socket in [&mut to_host, &mut to_client] {
        socket
            .send(Message::Text(r#"{"type":"paired"}"#.into()))
            .await
            .unwrap();
    }
    let (revoke, mut revoked) = oneshot::channel();
    let worker = tokio::spawn(async move {
        loop {
            tokio::select! {
                _=&mut revoked=>{
                    to_host.send(Message::Text(r#"{"type":"closed","reason":"revoked"}"#.into())).await.unwrap();
                    return (to_host,to_client);
                },
                Some(Ok(msg)) = to_host.next() => if msg.is_binary() {to_client.send(msg).await.unwrap()},
                Some(Ok(msg)) = to_client.next() => if msg.is_binary() {to_host.send(msg).await.unwrap()},
            }
        }
    });
    tokio::time::timeout(Duration::from_secs(10), async {
        let mut lines = BufReader::new(client.stderr.take().unwrap()).lines();
        let ready = lines.next_line().await.unwrap().unwrap();
        let addr = ready.strip_suffix(" relay connected").expect(&ready);
        let mut a = TcpStream::connect(addr).await.unwrap();
        a.write_all(b"hello").await.unwrap();
        let (mut b, _) = target.accept().await.unwrap();
        let mut payload = [0; 5];
        b.read_exact(&mut payload).await.unwrap();
        assert_eq!(&payload, b"hello");
        b.write_all(b"world").await.unwrap();
        a.read_exact(&mut payload).await.unwrap();
        assert_eq!(&payload, b"world");
        revoke.send(()).unwrap();
        let _sockets = worker.await.unwrap();
        assert_eq!(b.read(&mut payload).await.unwrap(), 0);
        assert!(host.try_wait().unwrap().is_none());
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn owner_resources_stay_live_when_an_agent_is_revoked() {
    let node = start_node().await;
    let mut owner = Client::connect(&node).await;
    let mut agent = Client::connect(&node).await;
    let signed = sign_payload(json!({
        "iss":"okou-api","aud":NODE_ID,"sub":"org_1:user_1:owner","owner":true,
        "scope":["svc:resources"],"exp":now_unix()+300,"jti":"owner",
    }));
    owner.hello(&signed, "web").await;
    // The client label is not proof of ownership.
    agent.hello(&ticket(&["svc:fs"]), "web").await;
    assert!(matches!(
        agent.open("svc:resources").await,
        Control::Error { .. }
    ));
    assert!(matches!(owner.open("svc:fs").await, Control::Error { .. }));
    assert_eq!(owner.open("svc:resources").await, Control::Opened);
    owner.stream().write_all(format!("GET /v1/resources HTTP/1.1\r\nAccept: text/event-stream\r\nAuthorization: Bearer {signed}\r\n\r\n").as_bytes()).await.unwrap();
    let mut response = String::new();
    while !response.ends_with("\n\n") {
        response.push_str(&String::from_utf8(owner.read().await).unwrap());
    }
    let data: Value = serde_json::from_str(response.split_once("data: ").unwrap().1).unwrap();
    assert_eq!(data["link"]["transport"], "Relay");
    assert!(data["cores"].as_u64().unwrap() > 0);
    assert!(data["memoryTotal"].as_u64().unwrap() > 0);
    node.ctx.revoke_agents();
    assert!(agent.closed().await);
    // Allow scheduling jitter while distinguishing a one-second stream from the old interval.
    let next = tokio::time::timeout(Duration::from_secs(3), owner.read())
        .await
        .expect("the owner's next resource event should arrive within three seconds");
    assert!(next.starts_with(b"data: ") || next.starts_with(b": keepalive"));
    let after = owner
        .http(
            "svc:resources",
            format!("GET /v1/resources HTTP/1.1\r\nAuthorization: Bearer {signed}\r\n\r\n"),
        )
        .await;
    assert!(after.starts_with("HTTP/1.1 200"));
    node.ctx.revoke_all();
    assert!(owner.closed().await);
}

#[tokio::test]
async fn managed_resources_bind_the_owner_to_the_signed_relay_mask() {
    let node = start_node().await;
    let relay = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let relay_port = relay.local_addr().unwrap().port();
    let ctx = node.ctx.clone();
    let task = tokio::spawn(async move {
        let url = format!(
            "ws://127.0.0.1:{relay_port}/v1/pipes/test?role=host&sub=org_1:user_1&port=112"
        );
        let cancel = ctx.session_token();
        okou_node::node::link_relay::run_relay_tunnel(&url, ctx, cancel).await
    });
    let mut ws = accept_relay(&relay).await;
    ws.send(Message::Text(json!({"type":"paired"}).to_string().into()))
        .await
        .unwrap();
    let mut owner = Client::paired(ws).await;
    let make_ticket = |port: u16| {
        sign_payload(json!({
            "iss":"okou-api", "aud":NODE_ID,"sub":"org_1:user_1:owner","owner":true,
            "scope":["svc:resources"],"exp":now_unix()+300,"jti":"owner",
            "link":format!("relay:org_1:user_1:{port}")
        }))
    };
    let signed = make_ticket(112);
    assert!(matches!(
        owner.hello(&signed, "web").await,
        Control::Welcome { .. }
    ));
    for (port, expected) in [(48, "HTTP/1.1 403"), (112, "HTTP/1.1 200")] {
        let response = owner
            .http(
                "svc:resources",
                format!(
                    "GET /v1/resources HTTP/1.1\r\nAuthorization: Bearer {}\r\n\r\n",
                    make_ticket(port)
                ),
            )
            .await;
        assert!(response.starts_with(expected));
        assert!(!response.contains("user_1"));
        if port == 112 {
            assert!(response.contains("\"transport\":\"Relay\""));
        }
    }
    node.ctx.revoke_all();
    assert_eq!(task.await.unwrap(), "access_revoked");
}

#[tokio::test]
async fn managed_direct_sessions_bind_member_and_service_on_open_http_and_renewal() {
    use okou_node::node::session::{self, LinkKind};
    let node = start_node().await;
    let (io, peer) = tokio::io::duplex(65536);
    let binding = "relay:org_1:user_1:18";
    let task = tokio::spawn(session::run(
        peer,
        node.ctx.clone(),
        LinkKind::WebRtc {
            managed: Some(binding.into()),
        },
    ));
    let mut client = Client::over(io).await;
    let signed = link_ticket(&["svc:meta"], binding);
    assert!(matches!(
        client.hello(&signed, "cli").await,
        Control::Welcome { .. }
    ));
    for (link, status) in [
        ("relay:org_1:user_2:18", "403"),
        ("relay:org_1:user_1:17", "403"),
        (binding, "200"),
    ] {
        let ticket = link_ticket(&["svc:meta"], link);
        let result = client
            .exchange(Control::Reauth {
                ticket: ticket.clone(),
            })
            .await;
        assert_eq!(matches!(result, Control::ReauthOk { .. }), link == binding);
        let response = client
            .http(
                "svc:meta",
                format!("GET /v1/meta HTTP/1.1\r\nAuthorization: Bearer {ticket}\r\n\r\n"),
            )
            .await;
        assert!(response.starts_with(&format!("HTTP/1.1 {status}")));
    }
    node.ctx.revoke_agents();
    assert!(client.closed().await);
    assert_eq!(task.await.unwrap(), "access_revoked");
}

#[tokio::test]
async fn loopback_only_ticket_is_rejected_on_relay_and_webrtc_http_requests() {
    use okou_node::node::session::{self, LinkKind};

    let node = start_node().await;
    let remote_ticket = ticket(&["svc:meta"]);
    let loopback_ticket = link_ticket(&["svc:meta"], "loopback");

    for kind in [
        LinkKind::Relay {
            managed: None,
            colo: None,
            country: None,
        },
        LinkKind::WebRtc { managed: None },
    ] {
        let (io, peer) = tokio::io::duplex(65536);
        let task = tokio::spawn(session::run(peer, node.ctx.clone(), kind));
        let mut client = Client::over(io).await;
        assert!(matches!(
            client.hello(&remote_ticket, "cli").await,
            Control::Welcome { .. }
        ));

        let denied = client
            .http(
                "svc:meta",
                format!("GET /v1/meta HTTP/1.1\r\nAuthorization: Bearer {loopback_ticket}\r\n\r\n"),
            )
            .await;
        assert!(denied.starts_with("HTTP/1.1 403"), "{denied}");
        assert!(denied.contains("policy_denied"), "{denied}");

        let allowed = client
            .http(
                "svc:meta",
                format!("GET /v1/meta HTTP/1.1\r\nAuthorization: Bearer {remote_ticket}\r\n\r\n"),
            )
            .await;
        assert!(allowed.starts_with("HTTP/1.1 200"), "{allowed}");

        drop(client);
        let _ = task.await;
    }
}

#[tokio::test]
async fn fs_read_flushes_416_and_rejects_fifo_without_hanging() {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;

    let node = start_node().await;
    let dir = tempfile::tempdir().unwrap();
    let file_path = dir.path().join("sample.txt");
    std::fs::write(&file_path, b"hello").unwrap();
    let fs_ticket = ticket(&["svc:fs"]);

    let unsatisfiable = service_http(&node, "svc:fs",
        &format!(
            "GET /v1/fs/read?path={} HTTP/1.1\r\nAuthorization: Bearer {fs_ticket}\r\nRange: bytes=99-100\r\n\r\n",
            file_path.display()
        ),
    )
    .await;
    assert!(unsatisfiable.starts_with("HTTP/1.1 416"), "{unsatisfiable}");
    assert!(
        unsatisfiable.contains("Content-Range: bytes */5"),
        "{unsatisfiable}"
    );

    let fifo_path = dir.path().join("pipe.fifo");
    let c_fifo = CString::new(fifo_path.as_os_str().as_bytes()).unwrap();
    // SAFETY: `c_fifo` is a valid NUL-terminated path for creating a test FIFO.
    assert_eq!(unsafe { libc::mkfifo(c_fifo.as_ptr(), 0o600) }, 0);

    let fifo_resp = tokio::time::timeout(
        Duration::from_secs(2),
        service_http(
            &node,
            "svc:fs",
            &format!(
                "GET /v1/fs/read?path={} HTTP/1.1\r\nAuthorization: Bearer {fs_ticket}\r\n\r\n",
                fifo_path.display()
            ),
        ),
    )
    .await
    .expect("fs_read must not hang on a FIFO");
    assert!(fifo_resp.starts_with("HTTP/1.1 400"), "{fifo_resp}");
    assert!(fifo_resp.contains("Path is not a file"), "{fifo_resp}");
}

#[tokio::test]
async fn http_handlers_return_400_and_413_for_malformed_or_oversized_bodies() {
    let node = start_node().await;
    let dir = tempfile::tempdir().unwrap();
    let write_path = dir.path().join("out.bin");
    let all_ticket = ticket(&["svc:meta", "svc:fs", "svc:exec"]);

    let bad_len = service_http(&node, "svc:meta",
        &format!(
            "PUT /v1/meta/workspaces HTTP/1.1\r\nAuthorization: Bearer {all_ticket}\r\nContent-Length: nope\r\n\r\n"
        ),
    )
    .await;
    assert!(bad_len.starts_with("HTTP/1.1 400"), "{bad_len}");

    let too_large_meta = service_http(&node, "svc:meta",
        &format!(
            "PUT /v1/meta/workspaces HTTP/1.1\r\nAuthorization: Bearer {all_ticket}\r\nContent-Length: 99999999\r\n\r\n"
        ),
    )
    .await;
    assert!(
        too_large_meta.starts_with("HTTP/1.1 413"),
        "{too_large_meta}"
    );

    let too_large_exec = service_http(&node, "svc:exec",
        &format!(
            "POST /v1/exec HTTP/1.1\r\nAuthorization: Bearer {all_ticket}\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Length: 99999999\r\n\r\n"
        ),
    )
    .await;
    assert!(
        too_large_exec.starts_with("HTTP/1.1 413"),
        "{too_large_exec}"
    );

    for bad_chunked in ["+5\r\nhello\r\n0\r\n\r\n", "5\r\nhelloJUNK\r\n0\r\n\r\n"] {
        let resp = service_http(&node, "svc:fs",
            &format!(
                "PUT /v1/fs/write?path={} HTTP/1.1\r\nAuthorization: Bearer {all_ticket}\r\nTransfer-Encoding: chunked\r\n\r\n{bad_chunked}",
                write_path.display()
            ),
        )
        .await;
        assert!(resp.starts_with("HTTP/1.1 400"), "{resp}");
    }
    assert!(!write_path.exists());
}

#[tokio::test]
async fn argv_exec_timeout_and_backpressured_stdin_complete_cleanly() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(&node).await;
    client.hello(&exec_ticket, "cli").await;

    // 1. Timeout sends SIGTERM and reports timed_out cleanly.
    let pending = start_exec(
        &mut client,
        &exec_ticket,
        json!({ "argv": ["/bin/sh", "-c", "sleep 10"], "timeoutMs": 150 }),
    )
    .await;
    let messages = tokio::time::timeout(
        Duration::from_secs(5),
        read_exec_messages(&mut client, pending),
    )
    .await
    .expect("timed-out argv exec should exit promptly");
    let exit: exec_codec::ExitPayload =
        serde_json::from_slice(&messages.last().unwrap().1).unwrap();
    assert!(exit.timed_out);
    assert_eq!(exit.signal.as_deref(), Some("TERM"));

    // 2. Streaming > STDIN_BUFFER_BYTES (1 MiB) through `cat` must not deadlock on backpressure.
    // Keep the pipe full until the client has queued more than 1 MiB.
    let dir = tempfile::tempdir().unwrap();
    let pending = start_exec(
        &mut client,
        &exec_ticket,
        json!({
            "argv": ["/bin/sh", "-c", "while [ ! -f ready ]; do sleep 0.01; done; exec /bin/cat"],
            "cwd": dir.path()
        }),
    )
    .await;
    let stream = client.active.take().unwrap();
    let (mut reader, mut writer) = tokio::io::split(stream);
    let total_chunks = 48usize;
    let chunk_len = 32 * 1024usize;
    let total_bytes = total_chunks * chunk_len;

    let ready = dir.path().join("ready");
    let writer_task = tokio::spawn(async move {
        for i in 0..total_chunks {
            let chunk = vec![(i % 251) as u8; chunk_len];
            let frame = exec_codec::encode(exec_codec::STDIN, &chunk);
            writer.write_all(&frame).await.unwrap();
            if (i + 1) * chunk_len == STALLED_STDIN_FRAMES * exec_codec::MAX_PAYLOAD_BYTES {
                std::fs::write(&ready, b"").unwrap();
            }
        }
        writer
            .write_all(&exec_codec::encode(exec_codec::STDIN_EOF, b""))
            .await
            .unwrap();
        writer.flush().await.unwrap();
    });

    let mut decoder = exec_codec::Decoder::default();
    decoder.push(&pending);
    let mut received = 0usize;
    let mut exit_payload = None;
    let mut buf = vec![0u8; 64 * 1024];
    tokio::time::timeout(Duration::from_secs(10), async {
        loop {
            while let Some((msg_type, payload)) = decoder.next_message().unwrap() {
                match msg_type {
                    exec_codec::STDOUT => {
                        for byte in payload {
                            assert_eq!(byte, (received / chunk_len) as u8);
                            received += 1;
                        }
                    }
                    exec_codec::EXIT => {
                        exit_payload = Some(
                            serde_json::from_slice::<exec_codec::ExitPayload>(&payload).unwrap(),
                        );
                        return;
                    }
                    _ => {}
                }
            }
            let n = reader.read(&mut buf).await.unwrap();
            assert_ne!(n, 0, "unexpected EOF before EXIT");
            decoder.push(&buf[..n]);
        }
    })
    .await
    .expect("large backpressured stdin exec should complete without deadlock");

    writer_task.await.unwrap();
    assert_eq!(received, total_bytes);
    assert_eq!(exit_payload.unwrap().code, Some(0));
}

#[tokio::test]
async fn upgrade_endpoints_reject_invalid_requests_and_support_chunked_exec() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let fs_ticket = ticket(&["svc:fs"]);
    // Non-UTF-8 Range header must be rejected with 416 rather than falling back to 200.
    let dir = tempfile::tempdir().unwrap();
    let sample_path = dir.path().join("sample.txt");
    std::fs::write(&sample_path, b"hello").unwrap();
    let mut raw_range = Vec::new();
    raw_range.extend_from_slice(
        format!(
            "GET /v1/fs/read?path={} HTTP/1.1\r\nAuthorization: Bearer {fs_ticket}\r\nRange: bytes=0-",
            sample_path.display()
        )
        .as_bytes(),
    );
    raw_range.push(0xff);
    raw_range.extend_from_slice(b"\r\n\r\n");
    let mut range_client = Client::connect(&node).await;
    range_client.hello(&fs_ticket, "cli").await;
    assert_eq!(range_client.open("svc:fs").await, Control::Opened);
    let range_tcp = range_client.stream();
    range_tcp.write_all(&raw_range).await.unwrap();
    let mut range_resp = String::new();
    range_tcp.read_to_string(&mut range_resp).await.unwrap();
    assert!(range_resp.starts_with("HTTP/1.1 416"), "{range_resp}");
    assert!(
        range_resp.contains("Content-Range: bytes */5"),
        "{range_resp}"
    );

    // POST /v1/exec rejects missing Upgrade, HTTP/1.0, invalid JSON, and ambiguous argv+script.
    let missing_upgrade = service_http(&node, "svc:exec",
        &format!(
            "POST /v1/exec HTTP/1.1\r\nAuthorization: Bearer {exec_ticket}\r\nContent-Length: 2\r\n\r\n{{}}"
        ),
    )
    .await;
    assert!(
        missing_upgrade.starts_with("HTTP/1.1 400"),
        "{missing_upgrade}"
    );
    assert!(
        missing_upgrade.contains("Upgrade: okou-exec/1 is required"),
        "{missing_upgrade}"
    );

    let http10_exec = service_http(&node, "svc:exec",
        &format!(
            "POST /v1/exec HTTP/1.0\r\nAuthorization: Bearer {exec_ticket}\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Length: 2\r\n\r\n{{}}"
        ),
    )
    .await;
    assert!(http10_exec.starts_with("HTTP/1.0 400"), "{http10_exec}");
    assert!(
        http10_exec.contains("Upgrade: okou-exec/1 is required"),
        "{http10_exec}"
    );

    let bad_json = service_http(&node, "svc:exec",
        &format!(
            "POST /v1/exec HTTP/1.1\r\nAuthorization: Bearer {exec_ticket}\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Length: 3\r\n\r\nnot"
        ),
    )
    .await;
    assert!(bad_json.starts_with("HTTP/1.1 400"), "{bad_json}");
    assert!(bad_json.contains("Invalid exec request"), "{bad_json}");

    let both_modes_body = json!({ "argv": ["/bin/echo", "hi"], "script": "echo hi" }).to_string();
    let both_modes = service_http(&node, "svc:exec",
        &format!(
            "POST /v1/exec HTTP/1.1\r\nAuthorization: Bearer {exec_ticket}\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Length: {}\r\n\r\n{both_modes_body}",
            both_modes_body.len()
        ),
    )
    .await;
    assert!(both_modes.starts_with("HTTP/1.1 400"), "{both_modes}");
    assert!(
        both_modes.contains("Provide exactly one of argv or script"),
        "{both_modes}"
    );

    // Chunked POST /v1/exec upgrades and preserves pipelined exec frames.
    let body = json!({ "argv": ["/bin/cat"] }).to_string();
    let mut chunked_request = format!(
        "POST /v1/exec HTTP/1.1\r\nAuthorization: Bearer {exec_ticket}\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nTransfer-Encoding: chunked\r\n\r\n{:x}\r\n{body}\r\n0\r\n\r\n",
        body.len()
    )
    .into_bytes();
    chunked_request.extend_from_slice(&exec_codec::encode(exec_codec::STDIN, b"pipelined-ok"));
    chunked_request.extend_from_slice(&exec_codec::encode(exec_codec::STDIN_EOF, b""));
    let mut exec_client = Client::connect(&node).await;
    exec_client.hello(&exec_ticket, "cli").await;
    assert_eq!(exec_client.open("svc:exec").await, Control::Opened);
    let tcp = exec_client.stream();
    tcp.write_all(&chunked_request).await.unwrap();
    let mut bytes = Vec::new();
    let mut buf = [0u8; 4096];
    let pending = loop {
        let n = tcp.read(&mut buf).await.unwrap();
        assert_ne!(n, 0, "unexpected EOF waiting for 101");
        bytes.extend_from_slice(&buf[..n]);
        if let Some(end) = bytes.windows(4).position(|w| w == b"\r\n\r\n") {
            let head = String::from_utf8_lossy(&bytes[..end]).to_string();
            assert!(head.starts_with("HTTP/1.1 101"), "{head}");
            break bytes[end + 4..].to_vec();
        }
    };
    let mut decoder = exec_codec::Decoder::default();
    decoder.push(&pending);
    let mut stdout = Vec::new();
    let mut exit = None;
    loop {
        while let Some((kind, payload)) = decoder.next_message().unwrap() {
            match kind {
                exec_codec::STDOUT => stdout.extend_from_slice(&payload),
                exec_codec::EXIT => {
                    exit =
                        Some(serde_json::from_slice::<exec_codec::ExitPayload>(&payload).unwrap());
                }
                _ => {}
            }
        }
        if exit.is_some() {
            break;
        }
        let n = tcp.read(&mut buf).await.unwrap();
        assert_ne!(n, 0, "unexpected EOF before EXIT");
        decoder.push(&buf[..n]);
    }
    assert_eq!(stdout, b"pipelined-ok");
    assert_eq!(exit.unwrap().code, Some(0));

    // Chunked POST /v1/exec upgrades and streams output over a Yamux tunnel stream.
    let mut client = Client::connect(&node).await;
    client.hello(&exec_ticket, "cli").await;
    assert_eq!(client.open("svc:exec").await, Control::Opened);
    let tunnel_body = json!({ "argv": ["/bin/sh", "-c", "printf tunnel-ok"] }).to_string();
    let tunnel_chunked = format!(
        "POST /v1/exec HTTP/1.1\r\nAuthorization: Bearer {exec_ticket}\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nTransfer-Encoding: chunked\r\n\r\n{:x}\r\n{tunnel_body}\r\n0\r\n\r\n",
        tunnel_body.len()
    );
    client
        .stream()
        .write_all(tunnel_chunked.as_bytes())
        .await
        .unwrap();
    let mut tunnel_bytes = Vec::new();
    let tunnel_pending = loop {
        tunnel_bytes.extend_from_slice(&client.read().await);
        if let Some(end) = tunnel_bytes.windows(4).position(|w| w == b"\r\n\r\n") {
            let head = String::from_utf8_lossy(&tunnel_bytes[..end]).to_string();
            assert!(head.starts_with("HTTP/1.1 101"), "{head}");
            break tunnel_bytes[end + 4..].to_vec();
        }
    };
    let messages = read_exec_messages(&mut client, tunnel_pending).await;
    let tunnel_stdout: Vec<u8> = messages
        .iter()
        .filter(|(kind, _)| *kind == exec_codec::STDOUT)
        .flat_map(|(_, data)| data.iter().copied())
        .collect();
    let tunnel_exit: exec_codec::ExitPayload =
        serde_json::from_slice(&messages.last().unwrap().1).unwrap();
    assert_eq!(tunnel_stdout, b"tunnel-ok");
    assert_eq!(tunnel_exit.code, Some(0));
}

/// Exercise a real worker process per generation, reusing one authenticated
/// connection for every new command while other streams are backpressured.
#[tokio::test]
async fn live_updates_preserve_exec_download_and_forward() {
    use okou_node::node::worker::Worker;
    let exe = std::path::Path::new(env!("CARGO_BIN_EXE_okou-node"));
    let version = env!("CARGO_PKG_VERSION");
    let node = start_node().await;
    let auth = ticket(&["svc:exec", "svc:fs", "tcp"]);
    let mut commands = Client::connect(&node).await;
    commands.hello(&auth, "cli").await;
    let mut file = Client::connect(&node).await;
    file.hello(&auth, "cli").await;
    let mut forward = Client::connect(&node).await;
    forward.hello(&auth, "cli").await;
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    assert_eq!(
        forward
            .open(&format!("tcp://{}", target.local_addr().unwrap()))
            .await,
        Control::Opened
    );
    let (mut socket, _) = target.accept().await.unwrap();
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("large");
    let data = vec![0xab; 4 * 1024 * 1024];
    std::fs::write(&path, &data).unwrap();
    node.ctx
        .set_worker(Some(Worker::start(exe, version).await.unwrap()));
    let mut long = Client::connect(&node).await;
    long.hello(&auth, "cli").await;
    let pending = start_exec(
        &mut long,
        &auth,
        json!({"script":"read line; echo done:$line"}),
    )
    .await;
    assert_eq!(file.open("svc:fs").await, Control::Opened);
    file.stream()
        .write_all(
            format!(
                "GET /v1/fs/read?path={} HTTP/1.1\r\nAuthorization: Bearer {auth}\r\n\r\n",
                path.display()
            )
            .as_bytes(),
        )
        .await
        .unwrap();
    let mut bytes = file.read().await;
    let mut parents = std::collections::HashSet::new();
    for n in 1..=3 {
        node.ctx
            .set_worker(Some(Worker::start(exe, version).await.unwrap()));
        let rest = start_exec(&mut commands, &auth, json!({"script":"echo $PPID"})).await;
        let messages = read_exec_messages(&mut commands, rest).await;
        let stdout: Vec<_> = messages
            .into_iter()
            .filter(|(tag, _)| *tag == exec_codec::STDOUT)
            .flat_map(|(_, data)| data)
            .collect();
        let pid = String::from_utf8(stdout)
            .unwrap()
            .trim()
            .parse::<u32>()
            .unwrap();
        assert_ne!(pid, std::process::id());
        assert!(parents.insert(pid));
        socket.write_all(&[n]).await.unwrap();
        assert_eq!(forward.read().await, [n]);
    }
    assert!(Worker::start(exe, "0.0.0").await.is_err());
    long.stream()
        .write_all(&exec_codec::encode(exec_codec::STDIN, b"ok\n"))
        .await
        .unwrap();
    let result = read_exec_messages(&mut long, pending).await;
    assert!(
        result
            .iter()
            .any(|(t, p)| *t == exec_codec::STDOUT && p == b"done:ok\n")
    );
    tokio::time::timeout(
        Duration::from_secs(10),
        file.stream().read_to_end(&mut bytes),
    )
    .await
    .unwrap()
    .unwrap();
    let (_, body) = bytes.split_at(bytes.windows(4).position(|b| b == b"\r\n\r\n").unwrap() + 4);
    assert_eq!(body.len(), data.len());
    assert!(body == data);
}
