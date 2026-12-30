#![cfg(test)]
//! Node service behavior over loopback QUIC.

use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use okou_node::directories::DirectoryBrowser;
use okou_node::node::context::{NodeContext, NodeContextOptions, NodeKind, Workspace};
use okou_node::node::exec_codec;
use okou_node::node::frame::{self, Control, read_json, write_json};
use okou_node::node::iroh::{
    TUNNEL_V3_ALPN,
    endpoint::{IrohEndpointConfig, build_endpoint, build_endpoint_addr, endpoint_direct_addrs},
    identity::IrohIdentity,
    server::spawn_server,
    stream::IrohBiStream as Channel,
};
use okou_node::node::ticket::{TicketKeys, now_unix};
use okou_node_test_support::{REPORTS, check_file_contract, encoded_path};
use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
fn identity() -> &'static IrohIdentity {
    static ID: std::sync::OnceLock<IrohIdentity> = std::sync::OnceLock::new();
    ID.get_or_init(IrohIdentity::ephemeral)
}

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
    let service = if scope == ["tcp"] {
        "svc:network"
    } else {
        "svc:control"
    };
    let operations: Vec<_> = scope.iter().map(|s| s.trim_start_matches("svc:")).collect();
    sign_payload(json!({
        "iss": "okou-api", "aud": aud, "sub": "org_1:user_1", "scope": [service], "operations": operations,
        "iat": now_unix(), "exp": exp, "jti": uuid::Uuid::new_v4().to_string(),
    }))
}

fn sign_payload(mut payload: Value) -> String {
    payload["eid"] = json!(identity().endpoint_id_hex());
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

struct Client {
    _server: iroh::Endpoint,
    _client: iroh::Endpoint,
    _guard: tokio_util::sync::DropGuard,
    conn: iroh::endpoint::Connection,
    control: Channel,
    active: Option<Channel>,
}
impl Client {
    async fn connect(node: &Node) -> Self {
        let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
        let config = IrohEndpointConfig {
            bind_addr: Some(([127, 0, 0, 1], 0).into()),
            accept_inbound: true,
            ..Default::default()
        };
        let server = build_endpoint(identity(), &config).await.unwrap();
        node.ctx
            .update_state(|s| s.endpoint_id = Some(identity().endpoint_id_hex()));
        let token = tokio_util::sync::CancellationToken::new();
        spawn_server(server.clone(), node.ctx.clone(), token.clone());
        let client = build_endpoint(
            &IrohIdentity::ephemeral(),
            &IrohEndpointConfig {
                accept_inbound: false,
                ..config
            },
        )
        .await
        .unwrap();
        let addr = build_endpoint_addr(
            identity().endpoint_id(),
            &[],
            &endpoint_direct_addrs(&server).await,
        )
        .unwrap();
        let conn = client.connect(addr, TUNNEL_V3_ALPN).await.unwrap();
        let (send, recv) = conn.open_bi().await.unwrap();
        Self {
            _server: server,
            _client: client,
            _guard: token.drop_guard(),
            conn,
            control: tokio::io::join(recv, send),
            active: None,
        }
    }

    async fn hello(&mut self, ticket: &str, kind: &str) -> Control {
        self.exchange(Control::Hello {
            watch_relay: false,
            versions: [3, 3],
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
        let request = if let Some(address) = target.strip_prefix("tcp://") {
            json!({"target":"svc:network","operation":"tcp","address":address})
        } else {
            json!({"target":"svc:control","operation":target.trim_start_matches("svc:")})
        };
        self.open_with(request).await
    }
    async fn open_with(&mut self, request: Value) -> Control {
        let (send, recv) = self.conn.open_bi().await.unwrap();
        let mut stream = tokio::io::join(recv, send);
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
        assert_ne!(count, 0, "unexpected EOF on tunnel stream");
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
    assert!(
        matches!(&welcome, Control::Welcome { fs_features, .. } if fs_features.is_empty()),
        "{welcome:?}"
    );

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
            fs_features,
            version,
            kind,
            ..
        } => {
            assert_eq!(node_id, NODE_ID);
            assert_eq!(version, 3);
            assert_eq!(kind, "desktop");
            assert_eq!(services, vec!["svc:control"]);
            assert_eq!(
                fs_features,
                [
                    "stat",
                    "entries",
                    "mkdir",
                    "remove",
                    "rename",
                    "writeNoOverwrite",
                    "writeConditional",
                    "fileVersion",
                    "mkdirParents",
                    "removeRecursive",
                    "renameOverwrite",
                    "transfer",
                    "tree",
                ]
            );
        }
        other => panic!("expected welcome, got {other:?}"),
    }
    let response = client
        .http(
            "svc:meta",
            "GET /v1/meta HTTP/1.1\r\nHost: node\r\n\r\n".to_owned(),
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
                "GET /v1/fs/search?workspace={}&q=cargo.toml HTTP/1.1\r\n\r\n",
                encoded_path(env!("CARGO_MANIFEST_DIR"))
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
    assert_eq!(
        rejection_code(&client.open("svc:unknown").await),
        "policy_denied"
    );
}

#[tokio::test]
async fn browser_clients_cannot_open_tcp_or_exec() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["tcp"]), "web").await;
    assert_eq!(
        rejection_code(&client.open("tcp://192.0.2.1:22").await),
        "policy_denied"
    );
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:exec"]), "web").await;
    assert_eq!(
        rejection_code(&client.open("svc:exec").await),
        "policy_denied"
    );
}

async fn start_exec(client: &mut Client, body: Value) -> Vec<u8> {
    start_exec_with_headers(client, body, "").await
}

/// `headers` are extra request header lines, each ending in CRLF.
async fn start_exec_with_headers(client: &mut Client, body: Value, headers: &str) -> Vec<u8> {
    assert_eq!(client.open("svc:exec").await, Control::Opened);
    let body = body.to_string();
    let request = format!(
        "POST /v1/exec HTTP/1.1\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Type: application/json\r\n{headers}Content-Length: {}\r\n\r\n{body}",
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

async fn check_argv_reset(node: &Node, frames: usize) {
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(node).await;
    client.hello(&exec_ticket, "cli").await;
    let thread_id = uuid::Uuid::new_v4().to_string();
    // The shell and its background child share the exec's process group.
    let mut pending = start_exec_with_headers(
        &mut client,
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
    let pending = start_exec(&mut client, json!({ "argv": ["/bin/sh", "-c", "exit 0"] })).await;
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
async fn concurrent_script_execs_complete_without_unexpected_eof() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(&node).await;
    client.hello(&exec_ticket, "cli").await;

    let mut tasks = tokio::task::JoinSet::new();
    for i in 0..8 {
        let conn = client.conn.clone();
        tasks.spawn(async move {
            let (send, recv) = conn.open_bi().await.unwrap();
            let mut stream = tokio::io::join(recv, send);
            write_json(
                &mut stream,
                &json!({"target": "svc:control", "operation": "exec"}),
            )
            .await
            .unwrap();
            assert_eq!(read_json::<Control>(&mut stream).await.unwrap(), Control::Opened);

            let body = json!({ "script": format!("printf 'job-{i}'") }).to_string();
            let request = format!(
                "POST /v1/exec HTTP/1.1\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}",
                body.len()
            );
            stream.write_all(request.as_bytes()).await.unwrap();

            let mut buf = vec![0u8; 65536];
            let mut raw = Vec::new();
            let pending = loop {
                let count = tokio::time::timeout(Duration::from_secs(5), stream.read(&mut buf))
                    .await
                    .unwrap()
                    .unwrap();
                assert_ne!(count, 0, "unexpected EOF waiting for 101 in script {i}");
                raw.extend_from_slice(&buf[..count]);
                if let Some(end) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
                    let head = String::from_utf8_lossy(&raw[..end]);
                    assert!(head.starts_with("HTTP/1.1 101"), "script {i}: {head}");
                    break raw[end + 4..].to_vec();
                }
            };

            let mut decoder = exec_codec::Decoder::default();
            decoder.push(&pending);
            let mut started = false;
            let mut stdout = Vec::new();
            loop {
                while let Some((kind, payload)) = decoder.next_message().unwrap() {
                    match kind {
                        exec_codec::STARTED => started = true,
                        exec_codec::STDOUT => stdout.extend_from_slice(&payload),
                        exec_codec::STDERR => {}
                        exec_codec::EXIT => {
                            let exit: exec_codec::ExitPayload =
                                serde_json::from_slice(&payload).unwrap();
                            return (i, started, stdout, exit);
                        }
                        other => {
                            panic!("script {i} received unexpected frame {other}: {payload:?}")
                        }
                    }
                }
                let count = tokio::time::timeout(Duration::from_secs(5), stream.read(&mut buf))
                    .await
                    .unwrap()
                    .unwrap();
                assert_ne!(
                    count, 0,
                    "unexpected EOF waiting for exec frames in script {i}"
                );
                decoder.push(&buf[..count]);
            }
        });
    }

    while let Some(result) = tasks.join_next().await {
        let (i, started, stdout, exit) = result.unwrap();
        assert!(started, "script {i} missing STARTED frame");
        assert_eq!(String::from_utf8(stdout).unwrap(), format!("job-{i}"));
        assert_eq!(exit.code, Some(0));
    }
}

#[tokio::test]
async fn a_signal_message_stops_the_whole_script_and_reports_the_signal() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(&node).await;
    client.hello(&exec_ticket, "cli").await;
    let mut pending = start_exec(
        &mut client,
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
async fn script_streams_both_files_across_idle_gaps_before_exit() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:exec"]), "cli").await;
    let mut pending = start_exec(
        &mut client,
        json!({
            "script": "printf ready; read -r a; head -c 524288 /dev/zero >&2; read -r b; printf '%s%s' \"$a\" \"$b\"",
            "timeoutMs": 15000
        }),
    ).await;
    let mut decoder = exec_codec::Decoder::default();
    let first = read_exec_until(&mut client, &mut decoder, &mut pending, |(kind, _)| {
        *kind == exec_codec::STDOUT
    })
    .await;
    assert_eq!(first.last().unwrap().1, b"ready");
    client
        .stream()
        .write_all(&exec_codec::encode(exec_codec::STDIN, b"one\n"))
        .await
        .unwrap();
    // More than one batch must be delivered even when the writer blocks on stdin.
    let mut received = 0;
    while received < 524288 {
        let messages = read_exec_until(&mut client, &mut decoder, &mut pending, |_| true).await;
        let (kind, data) = &messages[0];
        assert_eq!(*kind, exec_codec::STDERR);
        assert!(data.iter().all(|byte| *byte == 0));
        received += data.len();
    }
    assert_eq!(received, 524288);
    client
        .stream()
        .write_all(&exec_codec::encode(exec_codec::STDIN, b"two\n"))
        .await
        .unwrap();
    let last = read_exec_until(&mut client, &mut decoder, &mut pending, |(kind, _)| {
        *kind == exec_codec::EXIT
    })
    .await;
    assert_eq!(last[0], (exec_codec::STDOUT, b"onetwo".to_vec()));
    assert_eq!(last.last().unwrap().0, exec_codec::EXIT);
}

#[tokio::test]
async fn script_output_past_max_transfer_bytes_stays_in_its_file() {
    let node = start_node().await;
    let exec_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(&node).await;
    client.hello(&exec_ticket, "cli").await;
    let pending = start_exec(
        &mut client,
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

#[tokio::test]
async fn activity_log_stays_writable_under_a_restrictive_umask() {
    let home = tempfile::tempdir().unwrap();
    let status = tokio::time::timeout(
        Duration::from_secs(30),
        tokio::process::Command::new(std::env::current_exe().unwrap())
            .args(["--ignored", "--exact", "activity_log_umask_child"])
            .env("HOME", home.path())
            .env("OKOU_NODE_ACTIVITY_TEST_HOME", home.path())
            .kill_on_drop(true)
            .status(),
    )
    .await
    .unwrap()
    .unwrap();
    assert!(status.success());

    let log = std::fs::read_to_string(home.path().join(".okou/pipe/activity.jsonl")).unwrap();
    let records: Vec<Value> = log
        .lines()
        .map(|line| serde_json::from_str(line).unwrap())
        .collect();
    assert_eq!(records.len(), 201);
    assert_eq!(records[0]["seed"], 1);
    assert_eq!(records[198]["seed"], 199);
    for (record, name) in records[199..].iter().zip(["compact", "after"]) {
        assert_eq!(record["kind"], "upload");
        assert_eq!(
            record["destination"],
            home.path().join(name).to_str().unwrap()
        );
    }
}

#[tokio::test]
#[ignore = "runs in an isolated process with a temporary HOME and its own umask"]
async fn activity_log_umask_child() {
    use std::fs;
    use std::io::Write;
    use std::os::unix::fs::PermissionsExt;

    let Some(home) = std::env::var_os("OKOU_NODE_ACTIVITY_TEST_HOME") else {
        return;
    };
    let home = std::path::PathBuf::from(home);
    assert_eq!(okou_node::config::home_dir().unwrap(), home);
    nix::sys::stat::umask(nix::sys::stat::Mode::from_bits_truncate(0o222));
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let log = home.join(".okou/pipe/activity.jsonl");
    let mut upload = async |name: &str| {
        let request = format!(
            "PUT /v1/fs/write?path={} HTTP/1.1\r\nContent-Length: 4\r\n\r\nnote",
            encoded_path(home.join(name))
        );
        let response = client.http("svc:fs", request).await;
        assert!(response.starts_with("HTTP/1.1 204"), "{response}");
        assert_eq!(
            fs::metadata(&log).unwrap().permissions().mode() & 0o777,
            0o600
        );
    };
    upload("first").await;
    let first = fs::read_to_string(&log).unwrap();
    assert_eq!(first.lines().count(), 1);
    fs::set_permissions(&log, fs::Permissions::from_mode(0o400)).unwrap();
    upload("recovered").await;
    let recovered = fs::read_to_string(&log).unwrap();
    assert!(recovered.starts_with(&first));
    assert_eq!(recovered.lines().count(), 2);

    // Cross 1 MiB with one old record, leaving small records to retain.
    let mut seed = fs::File::create(&log).unwrap();
    writeln!(seed, "{}", json!({ "padding": "x".repeat(1024 * 1024) })).unwrap();
    for i in 0..200 {
        writeln!(seed, "{}", json!({ "seed": i })).unwrap();
    }
    drop(seed);
    upload("compact").await;
    assert_eq!(fs::read_to_string(&log).unwrap().lines().count(), 200);
    upload("after").await;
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
    let cli_ticket = ticket(&["svc:exec"]);
    let mut client = Client::connect(&node).await;
    client.hello(&cli_ticket, "cli").await;

    // Exec: thread labels from headers, the working directory, and the start
    // of each output stream (stderr exceeds the preview).
    let cwd = std::env::temp_dir().canonicalize().unwrap();
    let pending = start_exec_with_headers(
        &mut client,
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

    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["tcp"]), "cli").await;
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
            "target": "svc:network", "operation": "tcp", "address": format!("{host}:{target_port}"),
            "reason": "dev server",
            "threadId": thread_id,
            "threadTitle": "检查日志",
        });
        assert_eq!(client.open_with(open).await, Control::Opened);
    }
    client.control.shutdown().await.unwrap();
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
    let socket = held.await.unwrap();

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

    // Close the upstream TCP direction as well. A QUIC FIN is a half-close.
    drop(socket);
    client.active.take();
    assert!(
        client.closed().await,
        "session closes once open streams end"
    );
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
async fn service_requests_use_only_the_authorized_stream() {
    let node = start_node().await;
    let meta = service_http(&node, "svc:meta", "GET /v1/meta HTTP/1.1\r\n\r\n").await;
    assert!(meta.starts_with("HTTP/1.1 200"), "{meta}");
    // An HTTP header cannot widen the stream's admitted scope.
    let fs_ticket = ticket(&["svc:fs"]);
    let cross_service = service_http(
        &node,
        "svc:meta",
        &format!("GET /v1/fs/list HTTP/1.1\r\nAuthorization: Bearer {fs_ticket}\r\n\r\n"),
    )
    .await;
    assert!(cross_service.starts_with("HTTP/1.1 404"), "{cross_service}");
}

async fn file_request(client: &mut Client, method: &str, route: &str, status: u16) -> Value {
    let response = client
        .http(
            "svc:fs",
            format!("{method} /v1/fs/{route} HTTP/1.1\r\nContent-Length: 0\r\n\r\n"),
        )
        .await;
    assert!(
        response.starts_with(&format!("HTTP/1.1 {status} ")),
        "{route}: {response}"
    );
    let body = response.split_once("\r\n\r\n").unwrap().1;
    if body.is_empty() {
        Value::Null
    } else {
        serde_json::from_str(body).unwrap()
    }
}

#[tokio::test]
async fn fs_entries_page_all_files_and_directories_without_picker_or_search_filters() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    for (count, kind) in [
        (0, "file"),
        (101, "file"),
        (201, "directory"),
        (16_401, "file"),
    ] {
        let dir = tempfile::tempdir().unwrap();
        let root = encoded_path(dir.path());
        for i in 0..count {
            let path = dir.path().join(format!("item-{i:05}"));
            if kind == "file" {
                std::fs::write(path, []).unwrap();
            } else {
                std::fs::create_dir(path).unwrap();
            }
        }
        let mut cursor = String::new();
        let limit = if count > 1000 { 200 } else { 50 };
        let mut seen = 0;
        loop {
            let page = file_request(
                &mut client,
                "GET",
                &format!("entries?path={root}&limit={limit}{cursor}"),
                200,
            )
            .await;
            assert_eq!(page["incomplete"], false);
            let entries = page["entries"].as_array().unwrap();
            assert!(entries.len() <= limit);
            for entry in entries {
                assert_eq!(entry["name"], format!("item-{seen:05}"));
                assert_eq!(entry["kind"], kind);
                if seen == 0 {
                    let path = encoded_path(entry["path"].as_str().unwrap());
                    let stat =
                        file_request(&mut client, "GET", &format!("stat?path={path}"), 200).await;
                    assert_eq!(stat["name"], entry["name"]);
                    assert_eq!(stat["kind"], kind);
                    assert!(stat["modifiedAt"].is_i64());
                    if kind == "file" {
                        assert_eq!(stat["size"], 0);
                    }
                }
                seen += 1;
            }
            let Some(next) = page["nextCursor"].as_str() else {
                break;
            };
            assert!(!entries.is_empty());
            cursor = format!("&cursor={next}");
        }
        assert_eq!(seen, count);
    }
}

#[tokio::test]
async fn fs_stat_preserves_modification_times_before_the_unix_epoch() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("archive");
    let file = std::fs::File::create(&path).unwrap();
    file.set_modified(std::time::UNIX_EPOCH - Duration::from_millis(1234))
        .unwrap();

    let route = format!("stat?path={}", encoded_path(&path));
    let stat = file_request(&mut client, "GET", &route, 200).await;
    assert_eq!(stat["modifiedAt"], -1234);
}

#[tokio::test]
async fn fs_entries_rechecks_directory_search_permission_on_each_page() {
    use std::os::unix::fs::PermissionsExt;

    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    std::fs::write(root.join("a"), []).unwrap();
    std::fs::write(root.join("b"), []).unwrap();
    let route = format!("entries?path={}&limit=1", encoded_path(root));
    let first = file_request(&mut client, "GET", &route, 200).await;
    let next = format!("{route}&cursor={}", first["nextCursor"].as_str().unwrap());

    // A directory can remain readable even when stat on its children is denied.
    // Privileged processes may still have search access regardless of mode bits.
    std::fs::set_permissions(root, std::fs::Permissions::from_mode(0o400)).unwrap();
    let status = if root.join("b").symlink_metadata().is_ok() {
        200
    } else {
        403
    };
    file_request(&mut client, "GET", &next, status).await;
    std::fs::set_permissions(root, std::fs::Permissions::from_mode(0o700)).unwrap();
    let last = file_request(&mut client, "GET", &next, 200).await;
    assert_eq!(last["entries"][0]["name"], "b");
}

#[tokio::test]
async fn fs_entries_reject_changed_and_mismatched_cursors_and_do_not_follow_links() {
    use std::os::unix::fs::symlink;
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let dir = tempfile::tempdir().unwrap();
    let root = encoded_path(dir.path());
    let file = dir.path().join("secret");
    std::fs::write(&file, "private").unwrap();
    std::fs::write(dir.path().join(".gitignore"), "secret\n!.okou-tmp-*\n").unwrap();
    std::fs::write(
        dir.path()
            .join(format!(".okou-tmp-{}", uuid::Uuid::new_v4())),
        [],
    )
    .unwrap();
    symlink(&file, dir.path().join("link")).unwrap();
    let hits = file_request(
        &mut client,
        "GET",
        &format!("search?workspace={root}&q=okou-tmp"),
        200,
    )
    .await;
    assert_eq!(hits["items"], json!([]));
    let page = file_request(&mut client, "GET", &format!("entries?path={root}"), 200).await;
    let entries = page["entries"].as_array().unwrap();
    assert_eq!(page["incomplete"], true);
    assert_eq!(entries.len(), 3);
    assert_eq!(entries[0]["name"], ".gitignore");
    assert_eq!(entries[1]["kind"], "symlink");
    assert_eq!(entries[2]["name"], "secret");
    let page = file_request(
        &mut client,
        "GET",
        &format!("entries?path={root}&limit=1"),
        200,
    )
    .await;
    let cursor = page["nextCursor"].as_str().unwrap();
    let other = tempfile::tempdir().unwrap();
    file_request(
        &mut client,
        "GET",
        &format!(
            "entries?path={}&cursor={cursor}",
            encoded_path(other.path())
        ),
        409,
    )
    .await;
    for option in ["limit=0", "limit=201", "cursor=garbage"] {
        file_request(
            &mut client,
            "GET",
            &format!("entries?path={root}&{option}"),
            400,
        )
        .await;
    }
    let stat = file_request(&mut client, "GET", &format!("stat?path={root}/link"), 200).await;
    assert_eq!(stat["kind"], "symlink");
    file_request(
        &mut client,
        "POST",
        &format!("remove?path={root}/link"),
        204,
    )
    .await;
    assert_eq!(std::fs::read_to_string(file).unwrap(), "private");
    let stale = file_request(
        &mut client,
        "GET",
        &format!("entries?path={root}&cursor={cursor}"),
        409,
    )
    .await;
    assert_eq!(stale["error"]["reason"], "stale_cursor");
}

#[tokio::test]
async fn fs_explicit_tree_changes_and_atomic_file_replacement() {
    use std::os::unix::fs::{PermissionsExt, symlink};
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let dir = tempfile::tempdir().unwrap();
    let root = encoded_path(dir.path());
    let target = dir.path().join("report");
    std::fs::write(&target, b"old").unwrap();
    for (route, status) in [
        ("mkdir?path=ROOT/a/b&parents=true", 201),
        ("mkdir?path=ROOT/a/b&parents=true", 200),
        ("mkdir?path=ROOT/a/b&parents=false", 409),
        ("mkdir?path=ROOT/report&parents=true", 409),
        ("mkdir?path=ROOT/new&parents=1", 400),
        ("remove?path=ROOT/a&recursive=false", 409),
        ("remove?path=ROOT/a&recursive=true&recursive=false", 400),
        ("remove?path=ROOT/a&recursive=yes", 400),
        ("remove?path=/&recursive=true", 403),
        (
            "rename?source=ROOT/report&destination=ROOT/a&overwrite=true",
            409,
        ),
        (
            "rename?source=ROOT/a&destination=ROOT/report&overwrite=true",
            400,
        ),
        (
            "rename?source=ROOT/report&destination=ROOT/new&overwrite=1",
            400,
        ),
    ] {
        let body = file_request(&mut client, "POST", &route.replace("ROOT", &root), status).await;
        if status == 409 {
            assert_eq!(body["error"]["code"], "conflict");
            let reason = match route.split_once('?').unwrap().0 {
                "mkdir" => "already_exists",
                "remove" => "directory_not_empty",
                _ => "invalid_replacement",
            };
            assert_eq!(body["error"]["reason"], reason);
        }
    }
    assert!(!dir.path().join("new").exists());
    let source = dir.path().join("a/b/source");
    std::fs::write(&source, "fresh").unwrap();
    let route = format!("rename?source={root}/a/b/source&destination={root}/report");
    file_request(&mut client, "POST", &route, 409).await;
    assert_eq!(std::fs::read_to_string(&target).unwrap(), "old");
    let mode = std::fs::metadata(&source).unwrap().permissions().mode() & 0o777;
    std::fs::set_permissions(&target, std::fs::Permissions::from_mode(mode ^ 0o100)).unwrap();
    file_request(&mut client, "POST", &format!("{route}&overwrite=true"), 409).await;
    assert_eq!(
        std::fs::metadata(&source).unwrap().permissions().mode() & 0o777,
        mode
    );
    std::fs::set_permissions(&target, std::fs::Permissions::from_mode(mode)).unwrap();
    file_request(&mut client, "POST", &format!("{route}&overwrite=true"), 204).await;
    assert!(!source.exists());
    symlink(dir.path(), dir.path().join("a/b/back")).unwrap();
    std::fs::write(dir.path().join("a/.hidden"), "file").unwrap();
    file_request(
        &mut client,
        "POST",
        &format!("remove?path={root}/a&recursive=true"),
        204,
    )
    .await;
    assert!(!dir.path().join("a").exists());
    assert_eq!(std::fs::read_to_string(&target).unwrap(), "fresh");
}

#[tokio::test]
async fn fs_changes_are_exact_nonrecursive_and_refresh_search() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let dir = tempfile::tempdir().unwrap();
    let root = encoded_path(dir.path());
    std::fs::write(dir.path().join("note"), "keep").unwrap();
    let search = format!("search?workspace={root}&q=note");
    let before = file_request(&mut client, "GET", &search, 200).await;
    assert_eq!(before["items"][0]["path"], "note");
    let made = file_request(&mut client, "POST", &format!("mkdir?path={root}/new"), 201).await;
    assert_eq!(made["kind"], "directory");
    assert_eq!(made["name"], "new");
    for (route, status) in [
        (format!("mkdir?path={root}/new"), 409),
        (format!("mkdir?path={root}/missing/x"), 404),
        (format!("mkdir?path={root}/note/x"), 400),
        (format!("mkdir?path={root}/.."), 400),
        ("remove?path=/".to_owned(), 403),
        (
            format!("rename?source={root}/note&destination={root}/new"),
            409,
        ),
        (
            format!("rename?source={root}/note&destination={root}/new/note"),
            204,
        ),
        (format!("remove?path={root}/new"), 409),
        (
            format!("rename?source={root}/new&destination={root}/moved"),
            204,
        ),
    ] {
        file_request(&mut client, "POST", &route, status).await;
    }
    assert_eq!(
        std::fs::read_to_string(dir.path().join("moved/note")).unwrap(),
        "keep"
    );
    let after = file_request(&mut client, "GET", &search, 200).await;
    assert_eq!(after["items"][0]["path"], "moved/note");
    for item in ["moved/note", "moved"] {
        file_request(
            &mut client,
            "POST",
            &format!("remove?path={root}/{item}"),
            204,
        )
        .await;
    }
    assert_eq!(
        file_request(&mut client, "GET", &search, 200).await["items"],
        json!([])
    );
}

#[tokio::test]
async fn fs_create_only_and_replacement_preserve_competing_files_and_modes() {
    use std::os::unix::fs::PermissionsExt;
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let dir = tempfile::tempdir().unwrap();
    let note = dir.path().join("note");
    let route = format!("write?path={}", encoded_path(&note));
    file_request(&mut client, "PUT", &format!("{route}&overwrite=false"), 204).await;
    std::fs::write(&note, "keep").unwrap();
    for (value, status) in [("false", 409), ("0", 400), ("false&overwrite=true", 400)] {
        file_request(
            &mut client,
            "PUT",
            &format!("{route}&overwrite={value}"),
            status,
        )
        .await;
        assert_eq!(std::fs::read_to_string(&note).unwrap(), "keep");
    }
    for (mode, option) in [(0o600, ""), (0o755, "&overwrite=true")] {
        std::fs::set_permissions(&note, std::fs::Permissions::from_mode(mode)).unwrap();
        file_request(&mut client, "PUT", &format!("{route}{option}"), 204).await;
        assert_eq!(note.metadata().unwrap().permissions().mode() & 0o7777, mode);
    }
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
}

#[tokio::test]
async fn fs_reports_only_confirmed_partial_changes_and_preserves_unknown_stages() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let dir = tempfile::tempdir().unwrap();
    let root = encoded_path(dir.path());
    let folder = dir.path().join("folder");
    for name in ["one", "two"] {
        std::fs::create_dir_all(folder.join(name)).unwrap();
    }
    // Put the blocker in the last subtree, independent of filesystem sort order.
    let last = std::fs::read_dir(&folder)
        .unwrap()
        .last()
        .unwrap()
        .unwrap()
        .path();
    let stage = last.join(format!(".okou-tmp-{}", uuid::Uuid::new_v4()));
    std::fs::write(&stage, "unknown").unwrap();
    let remove = format!("remove?path={root}/folder&recursive=true");
    for partial in [Some(true), None] {
        let reply = file_request(&mut client, "POST", &remove, 409).await;
        assert_eq!(reply["error"]["reason"], "staging_conflict");
        assert_eq!(
            reply["error"].get("partial").and_then(Value::as_bool),
            partial
        );
        assert_eq!(std::fs::read_dir(&folder).unwrap().count(), 1);
        assert_eq!(std::fs::read_to_string(&stage).unwrap(), "unknown");
    }
}

#[tokio::test]
async fn fs_classifies_directory_type_errors() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let dir = tempfile::tempdir().unwrap();
    let root = encoded_path(dir.path());
    std::fs::write(dir.path().join("file"), "file").unwrap();
    for (method, route, reason) in [
        ("GET", "read?path=ROOT", "is_directory"),
        ("PUT", "write?path=ROOT", "is_directory"),
        ("GET", "entries?path=ROOT/file", "not_directory"),
        (
            "POST",
            "mkdir?path=ROOT/file/sub&parents=true",
            "not_directory",
        ),
    ] {
        let result = file_request(&mut client, method, &route.replace("ROOT", &root), 400).await;
        assert_eq!(result["error"]["reason"], reason);
        assert!(result["error"].get("partial").is_none());
    }
}

#[tokio::test]
async fn fs_writes_reject_duplicate_targets_before_publishing() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let dir = tempfile::tempdir().unwrap();
    let root = encoded_path(dir.path());
    let note = dir.path().join("note");
    std::fs::write(&note, "kept").unwrap();
    file_request(
        &mut client,
        "PUT",
        &format!("write?path={root}/a&%70ath={root}/note"),
        400,
    )
    .await;
    assert_eq!(std::fs::read_to_string(note).unwrap(), "kept");
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
}

#[tokio::test]
async fn fs_read_and_write_share_the_committed_file_version() {
    fn version(response: &str) -> &str {
        assert!(!response.to_ascii_lowercase().contains("\r\netag:"));
        response
            .lines()
            .find_map(|line| {
                let (name, value) = line.split_once(": ")?;
                name.eq_ignore_ascii_case("x-okou-file-version")
                    .then_some(value)
            })
            .unwrap()
    }
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let dir = tempfile::tempdir().unwrap();
    let parent = dir.path().join("sub");
    std::fs::create_dir(&parent).unwrap();
    let note = parent.join("note");
    let path = encoded_path(&note);
    let put = |query: &str, headers: &str, body: &str| {
        format!(
            "PUT /v1/fs/write?path={path}{query} HTTP/1.1\r\nContent-Length: {}\r\n{headers}\r\n{body}",
            body.len()
        )
    };
    let get = |query: &str, headers: &str| {
        format!("GET /v1/fs/read?path={path}{query} HTTP/1.1\r\n{headers}\r\n")
    };
    let create = "If-None-Match: *\r\n";
    let first = client.http("svc:fs", put("", create, "ABCDEFGH")).await;
    assert!(first.starts_with("HTTP/1.1 204 "), "{first}");
    let token = version(&first);
    let condition = format!("&expectedVersion={token}");
    let full = client.http("svc:fs", get("", "")).await;
    assert_eq!(version(&full), token);
    let head = client
        .http("svc:fs", get(&condition, "Range: bytes=0-3\r\n"))
        .await;
    assert!(
        head.starts_with("HTTP/1.1 206 ") && head.ends_with("ABCD"),
        "{head}"
    );
    assert_eq!(version(&head), token);
    for invalid in [
        put("", "If-Match: \"old\"\r\n", "lost"),
        put("", "If-None-Match: \"one\"\r\n", "lost"),
        put("", &create.repeat(2), "lost"),
        put(
            "",
            "If-Unmodified-Since: Mon, 01 Jun 2026 12:00:00 GMT\r\n",
            "lost",
        ),
        put(&condition, create, "lost"),
        put(&format!("{condition}&overwrite=false"), "", "lost"),
        put(&condition.repeat(2), "", "lost"),
        get("&expectedVersion=", ""),
        get(&condition.repeat(2), ""),
        get("", "If-Range: \"old\"\r\nRange: bytes=4-\r\n"),
        get("", "If-Match: \"old\"\r\n"),
    ] {
        let response = client.http("svc:fs", invalid).await;
        assert!(response.starts_with("HTTP/1.1 400 "), "{response}");
    }
    let conflict = client.http("svc:fs", put("", create, "lost")).await;
    assert!(
        conflict.starts_with("HTTP/1.1 412 ") && conflict.contains("already_exists"),
        "{conflict}"
    );
    let saved = client.http("svc:fs", put(&condition, "", "12345678")).await;
    assert!(saved.starts_with("HTTP/1.1 204 "), "{saved}");
    assert_ne!(version(&saved), token);
    assert_eq!(
        version(&client.http("svc:fs", get("", "")).await),
        version(&saved)
    );
    assert_eq!(std::fs::read_to_string(&note).unwrap(), "12345678");
    for state in ["replaced", "removed", "parent removed"] {
        match state {
            "removed" => std::fs::remove_file(&note).unwrap(),
            "parent removed" => std::fs::remove_dir(&parent).unwrap(),
            _ => {}
        }
        for request in [
            put(&condition, "", "stale"),
            get(&condition, ""),
            get(&condition, "Range: bytes=4-\r\n"),
            get(&condition, "Range: bytes=99-\r\n"),
        ] {
            let response = client.http("svc:fs", request).await;
            assert!(
                response.starts_with("HTTP/1.1 412 ") && response.contains("version_mismatch"),
                "{response}"
            );
        }
    }
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0);
}

#[tokio::test]
async fn fs_shared_request_contract_preserves_the_last_committed_file() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "cli").await;
    let dir = tempfile::tempdir().unwrap();
    let reports = dir.path().join(REPORTS);
    let note = reports.join("note");
    std::fs::create_dir(dir.path().join(".hidden")).unwrap();
    std::fs::create_dir(&reports).unwrap();
    std::fs::write(&note, "previous").unwrap();
    std::fs::write(reports.join("n ote"), "other").unwrap();
    check_file_contract(
        dir.path().parent().unwrap().to_str().unwrap(),
        dir.path().to_str().unwrap(),
        async |request| client.http("svc:fs", request).await,
    )
    .await
    .unwrap();
    assert_eq!(std::fs::read_to_string(note).unwrap(), "hello");
    assert_eq!(
        std::fs::read_to_string(reports.join("n ote")).unwrap(),
        "other"
    );
    assert_eq!(std::fs::read_dir(reports).unwrap().count(), 2);
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 2);
}

#[tokio::test]
async fn fs_preserves_names_and_distinguishes_missing_from_invalid_paths() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "web").await;
    let dir = tempfile::Builder::new().prefix("A+B & ").tempdir().unwrap();
    let root = encoded_path(dir.path());
    let child = dir.path().join("Reports ");
    std::fs::create_dir(&child).unwrap();
    std::fs::write(child.join("note"), "body").unwrap();
    let too_long = "x".repeat(256);
    for (method, route, suffix, expected) in [
        ("GET", "list?path", "Reports%20", "200"),
        ("GET", "list?path", "Reports", "404"),
        ("GET", "list?path", "Reports%20/note", "400"),
        ("GET", "search?workspace", "Reports%20/note", "400"),
        ("GET", "read?path", "Reports%20", "400"),
        ("PUT", "write?path", "Reports%20/note/child", "400"),
        ("PUT", "write?path", "missing/child", "404"),
        ("GET", "list?path", &too_long, "400"),
        ("GET", "search?workspace", &too_long, "400"),
        ("GET", "read?path", &too_long, "400"),
        ("PUT", "write?path", &too_long, "400"),
    ] {
        let request = format!("{method} /v1/fs/{route}={root}/{suffix} HTTP/1.1\r\n\r\n");
        let response = client.http("svc:fs", request.clone()).await;
        assert!(
            response.starts_with(&format!("HTTP/1.1 {expected}")),
            "{request}: {response}"
        );
        let body: Value = serde_json::from_str(response.split_once("\r\n\r\n").unwrap().1).unwrap();
        match expected {
            "200" => {
                assert_eq!(body["path"], child.to_str().unwrap());
                assert_eq!(body["parentPath"], dir.path().to_str().unwrap());
            }
            "404" => assert_eq!(body["error"]["code"], "not_found"),
            _ => assert_eq!(body["error"]["code"], "bad_request"),
        }
    }
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
}

#[tokio::test]
async fn fs_upload_follows_parent_links_and_rejects_destination_links() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "web").await;
    let dir = tempfile::tempdir().unwrap();
    let folder = dir.path().join("folder");
    let link = dir.path().join("link");
    let note = link.join("note");
    let alias = dir.path().join("alias");
    std::fs::create_dir(&folder).unwrap();
    std::os::unix::fs::symlink(&folder, &link).unwrap();
    std::os::unix::fs::symlink(&note, &alias).unwrap();

    for (path, status) in [(&note, 204), (&link, 400), (&alias, 400)] {
        let request = format!(
            "PUT /v1/fs/write?path={} HTTP/1.1\r\nContent-Length: 4\r\n\r\nnote",
            encoded_path(path)
        );
        let response = client.http("svc:fs", request).await;
        assert!(
            response.starts_with(&format!("HTTP/1.1 {status}")),
            "{response}"
        );
    }
    assert_eq!(std::fs::read_link(link).unwrap(), folder);
    assert_eq!(std::fs::read_link(alias).unwrap(), note);
    assert_eq!(std::fs::read(folder.join("note")).unwrap(), b"note");
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 3);
}

#[tokio::test]
async fn fs_search_requires_a_readable_workspace_even_on_a_cache_hit() {
    use std::os::unix::fs::PermissionsExt;

    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "web").await;
    for warm in [true, false] {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        std::fs::write(root.join("note"), "").unwrap();
        let search = format!(
            "GET /v1/fs/search?workspace={}&q=note HTTP/1.1\r\n\r\n",
            encoded_path(root)
        );
        if warm {
            let hit = client.http("svc:fs", search.clone()).await;
            assert!(hit.contains("\"path\":\"note\""), "{hit}");
        }
        let original = root.metadata().unwrap().permissions();
        std::fs::set_permissions(root, std::fs::Permissions::from_mode(0o100)).unwrap();
        // Privileged test processes can still read a mode 0100 directory.
        let readable = std::fs::read_dir(root).is_ok();
        let response = client.http("svc:fs", search).await;
        std::fs::set_permissions(root, original).unwrap();
        if readable {
            assert!(response.contains("\"path\":\"note\""), "{response}");
        } else {
            assert!(response.starts_with("HTTP/1.1 403"), "{response}");
            assert!(response.contains("\"permission_denied\""), "{response}");
        }
    }
}

#[tokio::test]
async fn fs_transfer_rejects_invalid_opens_before_staging() {
    let node = start_node().await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    let upload = json!({
        "direction": "upload",
        "path": path,
        "file": {"stamp": {"size": 1, "mtime": 100, "mtimeNs": 0}, "mode": 0o644}
    });
    let mut mixed = upload.clone();
    mixed["existing"] = Value::Null;
    let mut invalid = upload.clone();
    invalid["file"]["stamp"]["mtimeNs"] = json!(1_000_000_000);
    let invalid_existing = json!({
        "direction": "download",
        "path": path,
        "existing": invalid["file"]["stamp"]
    });
    let mut special = upload.clone();
    special["file"]["mode"] = json!(0o4755);
    let mut missing = upload.clone();
    missing["file"] = json!({"stamp": upload["file"]["stamp"]});
    for (protocol, query, body) in [
        ("okou-transfer/2", "", upload.clone()),
        (
            "okou-transfer/1\r\nOkou-File-Chunks: gzip",
            "",
            upload.clone(),
        ),
        (
            "okou-transfer/1\r\nOkou-File-Chunks: zstd\r\nOkou-File-Chunks: zstd",
            "",
            upload.clone(),
        ),
        ("okou-transfer/1", "?overwrite=true", upload),
        ("okou-transfer/1", "", mixed),
        ("okou-transfer/1", "", invalid),
        ("okou-transfer/1", "", invalid_existing),
        ("okou-transfer/1", "", special),
        ("okou-transfer/1", "", missing),
    ] {
        let body = body.to_string();
        let request = format!(
            "POST /v1/fs/transfer{query} HTTP/1.1\r\nConnection: Upgrade\r\nUpgrade: {protocol}\r\nContent-Length: {}\r\n\r\n{body}",
            body.len()
        );
        let response = service_http(&node, "svc:fs", &request).await;
        assert!(response.starts_with("HTTP/1.1 400"), "{response}");
    }
    let too_large = "POST /v1/fs/transfer HTTP/1.1\r\nConnection: Upgrade\r\nUpgrade: okou-transfer/1\r\nContent-Length: 65537\r\n\r\n";
    let response = service_http(&node, "svc:fs", too_large).await;
    assert!(response.starts_with("HTTP/1.1 413"), "{response}");
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0);
}

#[tokio::test]
async fn fs_upload_does_not_replace_a_different_file_on_invalid_utf8() {
    let node = start_node().await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("note\u{fffd} +");
    std::fs::write(&path, "previous").unwrap();
    let root = encoded_path(dir.path());
    let request =
        format!("PUT /v1/fs/write?path={root}/note%FF+%2B HTTP/1.1\r\nContent-Length: 0\r\n\r\n");
    let response = service_http(&node, "svc:fs", &request).await;
    assert_eq!(
        std::fs::read_to_string(&path).unwrap(),
        "previous",
        "{response}"
    );
    assert!(response.starts_with("HTTP/1.1 400"), "{response}");
    let request = format!("GET /v1/fs/read?path={root}/note%EF%BF%BD+%2B HTTP/1.1\r\n\r\n");
    let read = service_http(&node, "svc:fs", &request).await;
    assert!(read.ends_with("\r\n\r\nprevious"), "{read}");
}

#[tokio::test]
async fn fs_write_then_ranged_read_round_trips_a_long_filename() {
    let node = start_node().await;
    let dir = tempfile::tempdir().unwrap();
    // A valid 255-byte name leaves no room for a temporary suffix.
    let path = dir.path().join(format!("{}.txt", "n".repeat(251)));
    std::fs::write(&path, "previous").unwrap();
    let encoded = encoded_path(&path);
    let write = service_http(&node, "svc:fs",
        &format!(
            "PUT /v1/fs/write?path={encoded} HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"
        ),
    )
    .await;
    assert!(write.starts_with("HTTP/1.1 204"), "{write}");
    assert_eq!(std::fs::read_to_string(&path).unwrap(), "hello world");
    let read = service_http(
        &node,
        "svc:fs",
        &format!("GET /v1/fs/read?path={encoded} HTTP/1.1\r\nRange: bytes=6-\r\n\r\n"),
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
    assert_eq!(client.open("svc:meta").await, Control::Opened);
    clock.store(short_exp, Ordering::Release);
    client
        .stream()
        .write_all(b"GET /v1/meta HTTP/1.1\r\n\r\n")
        .await
        .unwrap();
    assert!(client.read().await.starts_with(b"HTTP/1.1 401"));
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
        "iss": "okou-api", "aud": NODE_ID, "sub": "org_1:user_1", "scope": ["svc:control"], "operations": ["meta"],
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
async fn owner_resources_stay_live_when_an_agent_is_revoked() {
    let node = start_node().await;
    let mut owner = Client::connect(&node).await;
    let mut agent = Client::connect(&node).await;
    let signed = sign_payload(json!({
        "iss":"okou-api","aud":NODE_ID,"sub":"org_1:user_1:owner","owner":true,
        "scope":["svc:control"],"operations":["resources"],"exp":now_unix()+300,"jti":"owner",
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
    owner
        .stream()
        .write_all(b"GET /v1/resources HTTP/1.1\r\nAccept: text/event-stream\r\n\r\n")
        .await
        .unwrap();
    let mut response = String::new();
    while !response.ends_with("\n\n") {
        response.push_str(&String::from_utf8(owner.read().await).unwrap());
    }
    let data: Value = serde_json::from_str(response.split_once("data: ").unwrap().1).unwrap();
    assert_eq!(data["link"]["transport"], "Iroh");
    assert!(data["cores"].as_u64().unwrap() > 0);
    assert!(data["memoryTotal"].as_u64().unwrap() > 0);
    assert!(matches!(
        data.get("host"),
        Some(Value::String(_) | Value::Null)
    ));
    assert!(data["load"].is_number());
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
            "GET /v1/resources HTTP/1.1\r\n\r\n".to_owned(),
        )
        .await;
    assert!(after.starts_with("HTTP/1.1 200"));
    node.ctx.revoke_all();
    assert!(owner.closed().await);
}

#[tokio::test]
async fn fs_flushes_416_and_rejects_special_file_reads_and_writes() {
    use nix::sys::stat::Mode;
    use std::os::unix::fs::FileTypeExt;
    use std::os::unix::net::UnixListener;

    let node = start_node().await;
    let dir = tempfile::tempdir().unwrap();
    let file_path = dir.path().join("sample.txt");
    std::fs::write(&file_path, b"hello").unwrap();

    let unsatisfiable = service_http(
        &node,
        "svc:fs",
        &format!(
            "GET /v1/fs/read?path={} HTTP/1.1\r\nRange: bytes=99-100\r\n\r\n",
            encoded_path(&file_path)
        ),
    )
    .await;
    assert!(unsatisfiable.starts_with("HTTP/1.1 416"), "{unsatisfiable}");
    assert!(
        unsatisfiable.contains("Content-Range: bytes */5"),
        "{unsatisfiable}"
    );

    let fifo_path = dir.path().join("pipe.fifo");
    nix::unistd::mkfifo(&fifo_path, Mode::S_IRUSR | Mode::S_IWUSR).unwrap();
    let socket = dir.path().join("node.sock");
    let _listener = UnixListener::bind(&socket).unwrap();
    for path in [&fifo_path, &socket] {
        for route in ["GET /v1/fs/read", "PUT /v1/fs/write"] {
            let request = format!("{route}?path={} HTTP/1.1\r\n\r\n", encoded_path(path));
            let response = tokio::time::timeout(
                Duration::from_secs(2),
                service_http(&node, "svc:fs", &request),
            )
            .await
            .expect("file operations must not hang on special files");
            assert!(
                response.starts_with("HTTP/1.1 400"),
                "{request}: {response}"
            );
            let (_, body) = response.split_once("\r\n\r\n").unwrap();
            let error: Value = serde_json::from_str(body).unwrap();
            assert_eq!(error["error"]["code"], "bad_request");
            if route.starts_with("GET") {
                assert_eq!(error["error"]["message"], "Path is not a file");
            }
        }
    }
    assert!(fifo_path.metadata().unwrap().file_type().is_fifo());
    assert!(socket.metadata().unwrap().file_type().is_socket());
}

#[tokio::test]
async fn http_handlers_return_400_and_413_for_malformed_or_oversized_bodies() {
    let node = start_node().await;
    let dir = tempfile::tempdir().unwrap();
    let write_path = dir.path().join("out.bin");

    let bad_len = service_http(
        &node,
        "svc:meta",
        "PUT /v1/meta/workspaces HTTP/1.1\r\nContent-Length: nope\r\n\r\n",
    )
    .await;
    assert!(bad_len.starts_with("HTTP/1.1 400"), "{bad_len}");

    let too_large_meta = service_http(
        &node,
        "svc:meta",
        "PUT /v1/meta/workspaces HTTP/1.1\r\nContent-Length: 99999999\r\n\r\n",
    )
    .await;
    assert!(
        too_large_meta.starts_with("HTTP/1.1 413"),
        "{too_large_meta}"
    );

    let too_large_exec = service_http(&node, "svc:exec",
        "POST /v1/exec HTTP/1.1\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Length: 99999999\r\n\r\n",
    )
    .await;
    assert!(
        too_large_exec.starts_with("HTTP/1.1 413"),
        "{too_large_exec}"
    );

    for bad_chunked in ["+5\r\nhello\r\n0\r\n\r\n", "5\r\nhelloJUNK\r\n0\r\n\r\n"] {
        let resp = service_http(&node, "svc:fs",
            &format!(
                "PUT /v1/fs/write?path={} HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n{bad_chunked}",
                encoded_path(&write_path)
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
            "GET /v1/fs/read?path={} HTTP/1.1\r\nRange: bytes=0-",
            encoded_path(&sample_path)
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
    let missing_upgrade = service_http(
        &node,
        "svc:exec",
        "POST /v1/exec HTTP/1.1\r\nContent-Length: 2\r\n\r\n{}",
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
        "POST /v1/exec HTTP/1.0\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Length: 2\r\n\r\n{}",
    )
    .await;
    assert!(http10_exec.starts_with("HTTP/1.0 400"), "{http10_exec}");
    assert!(
        http10_exec.contains("Upgrade: okou-exec/1 is required"),
        "{http10_exec}"
    );

    let bad_json = service_http(&node, "svc:exec",
        "POST /v1/exec HTTP/1.1\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Length: 3\r\n\r\nnot",
    )
    .await;
    assert!(bad_json.starts_with("HTTP/1.1 400"), "{bad_json}");
    assert!(bad_json.contains("Invalid exec request"), "{bad_json}");

    let both_modes_body = json!({ "argv": ["/bin/echo", "hi"], "script": "echo hi" }).to_string();
    let both_modes = service_http(&node, "svc:exec",
        &format!(
            "POST /v1/exec HTTP/1.1\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nContent-Length: {}\r\n\r\n{both_modes_body}",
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
        "POST /v1/exec HTTP/1.1\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nTransfer-Encoding: chunked\r\n\r\n{:x}\r\n{body}\r\n0\r\n\r\n",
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

    // Chunked POST /v1/exec upgrades and streams output over a QUIC stream.
    let mut client = Client::connect(&node).await;
    client.hello(&exec_ticket, "cli").await;
    assert_eq!(client.open("svc:exec").await, Control::Opened);
    let tunnel_body = json!({ "argv": ["/bin/sh", "-c", "printf tunnel-ok"] }).to_string();
    let tunnel_chunked = format!(
        "POST /v1/exec HTTP/1.1\r\nUpgrade: okou-exec/1\r\nConnection: Upgrade\r\nTransfer-Encoding: chunked\r\n\r\n{:x}\r\n{tunnel_body}\r\n0\r\n\r\n",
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

#[tokio::test]
async fn browser_reviews_project_git_changes_over_fs() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "web").await;
    let temp = tempfile::tempdir().unwrap();
    let repo = temp.path();
    let git = |args: &[&str]| {
        assert!(
            std::process::Command::new("git")
                .current_dir(repo)
                .args(args)
                .status()
                .unwrap()
                .success()
        );
    };
    git(&["init", "-b", "main"]);
    let sub = repo.join("app");
    std::fs::create_dir(&sub).unwrap();
    std::fs::write(repo.join("outside"), "outside").unwrap();
    std::fs::write(sub.join("one.txt"), "staged\n").unwrap();
    git(&["add", "."]);
    std::fs::write(sub.join("one.txt"), "working\n").unwrap();
    std::fs::write(sub.join("new file"), "new\n").unwrap();
    let query = |op: &str, extra: &str| {
        format!(
            "GET /v1/fs/git/{op}?path={}{extra} HTTP/1.1\r\n\r\n",
            encoded_path(&sub)
        )
    };
    let decode = |response: String| {
        assert!(response.starts_with("HTTP/1.1 200 OK"), "{response}");
        serde_json::from_str::<Value>(response.split_once("\r\n\r\n").unwrap().1).unwrap()
    };
    let summary = decode(client.http("svc:fs", query("summary", "")).await);
    assert_eq!(
        summary,
        json!({"branch":"main","oid":null,"count":2,"lines":{"additions":2,"deletions":0}})
    );
    let status = decode(client.http("svc:fs", query("status", "")).await);
    assert_eq!(status["branch"], "main");
    assert_eq!(
        status["files"],
        json!([{"path":"one.txt","xy":"AM"},{"path":"new file","xy":"??"}])
    );
    for (op, extra, want) in [
        ("diff", "&file=one.txt&kind=staged", "+staged"),
        ("diff", "&file=one.txt&kind=unstaged", "+working"),
        ("diff", "&file=new%20file&kind=untracked", "+new"),
        ("file", "&file=one.txt", "working\n"),
    ] {
        let value = decode(client.http("svc:fs", query(op, extra)).await);
        assert!(value["text"].as_str().unwrap().contains(want), "{value}");
    }
    git(&[
        "-c",
        "user.name=Test",
        "-c",
        "user.email=test@example.com",
        "commit",
        "-m",
        "base",
    ]);
    // The index and working copy differ. Count only the net change from HEAD
    // inside the project, plus the unterminated line in the untracked file.
    git(&["add", "app/one.txt"]);
    std::fs::write(sub.join("one.txt"), "first\nsecond\n").unwrap();
    std::fs::write(sub.join("new file"), "new\nlast").unwrap();
    std::fs::write(sub.join("image"), b"binary\0\n").unwrap();
    std::fs::write(repo.join("outside"), "ignored\n").unwrap();
    let summary = decode(client.http("svc:fs", query("summary", "")).await);
    assert_eq!(summary["count"], 3);
    assert_eq!(summary["lines"], json!({"additions":4,"deletions":1}));
    let invalid = client
        .http("svc:fs", query("file", "&file=../outside"))
        .await;
    assert!(invalid.starts_with("HTTP/1.1 422"), "{invalid}");
}

#[tokio::test]
async fn browser_reviews_project_git_limits_over_fs() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "web").await;
    let temp = tempfile::tempdir().unwrap();
    let repo = temp.path();
    let request = |op: &str, extra: &str| {
        format!(
            "GET /v1/fs/git/{op}?path={}{extra} HTTP/1.1\r\n\r\n",
            encoded_path(repo)
        )
    };
    let status = || request("status", "");
    let not_git = client.http("svc:fs", status()).await;
    assert!(not_git.contains("not_repository"), "{not_git}");
    let git = |args: &[&str]| {
        assert!(
            std::process::Command::new("git")
                .current_dir(repo)
                .args(args)
                .status()
                .unwrap()
                .success()
        );
    };
    git(&["init", "-b", "main"]);
    git(&[
        "-c",
        "user.name=Test",
        "-c",
        "user.email=test@example.com",
        "commit",
        "--allow-empty",
        "-m",
        "base",
    ]);
    git(&["checkout", "--detach"]);
    let result = client.http("svc:fs", status()).await;
    let value = serde_json::from_str::<Value>(result.split_once("\r\n\r\n").unwrap().1).unwrap();
    assert_eq!(value["files"], json!([]));
    assert!(value["branch"].is_null());
    assert_eq!(value["oid"].as_str().unwrap().len(), 8);
    for n in 0..1001 {
        std::fs::write(repo.join(format!("new-{n}")), "").unwrap();
    }
    let summary = client.http("svc:fs", request("summary", "")).await;
    let value = serde_json::from_str::<Value>(summary.split_once("\r\n\r\n").unwrap().1).unwrap();
    assert_eq!(value["count"], 1001);
    assert!(value.get("lines").is_none());
    assert!(value.get("files").is_none());
    assert!(client.http("svc:fs", status()).await.contains("too_large"));
    std::fs::write(repo.join("big"), vec![b'x'; 512 * 1024 + 1]).unwrap();
    let large = client.http("svc:fs", request("file", "&file=big")).await;
    assert!(large.contains("too_large"));
    #[cfg(unix)]
    {
        std::os::unix::fs::symlink("big", repo.join("link")).unwrap();
        let link = client.http("svc:fs", request("file", "&file=link")).await;
        assert!(link.contains("invalid_path"));
    }
    git(&["config", "filter.example.clean", "cat"]);
    let refused = client.http("svc:fs", status()).await;
    assert!(refused.contains("unsafe_filter"));
}

#[tokio::test]
async fn fs_and_git_endpoints_expand_tilde_paths() {
    let node = start_node().await;
    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:fs"]), "web").await;

    let temp = tempfile::tempdir_in(std::env::temp_dir()).unwrap();
    let dir_name = encoded_path(temp.path().file_name().unwrap());
    let repo = temp.path().join("project");
    std::fs::create_dir(&repo).unwrap();
    let git = |args: &[&str]| {
        assert!(
            std::process::Command::new("git")
                .current_dir(&repo)
                .args(args)
                .status()
                .unwrap()
                .success()
        );
    };
    git(&["init", "-b", "main"]);
    std::fs::write(repo.join("notes.txt"), "hello\n").unwrap();

    let tilde_repo = format!("~/{dir_name}/project");
    let decode = |response: String| {
        assert!(response.starts_with("HTTP/1.1 200 OK"), "{response}");
        serde_json::from_str::<Value>(response.split_once("\r\n\r\n").unwrap().1).unwrap()
    };

    let summary = decode(
        client
            .http(
                "svc:fs",
                format!("GET /v1/fs/git/summary?path={tilde_repo} HTTP/1.1\r\n\r\n"),
            )
            .await,
    );
    assert_eq!(
        summary,
        json!({"branch":"main","oid":null,"count":1,"lines":{"additions":1,"deletions":0}})
    );

    let status = decode(
        client
            .http(
                "svc:fs",
                format!("GET /v1/fs/git/status?path={tilde_repo} HTTP/1.1\r\n\r\n"),
            )
            .await,
    );
    assert_eq!(status["files"], json!([{"path":"notes.txt","xy":"??"}]));

    let file = decode(
        client
            .http(
                "svc:fs",
                format!("GET /v1/fs/git/file?path={tilde_repo}&file=notes.txt HTTP/1.1\r\n\r\n"),
            )
            .await,
    );
    assert_eq!(file["text"], "hello\n");

    let search = decode(
        client
            .http(
                "svc:fs",
                format!("GET /v1/fs/search?workspace={tilde_repo}&q=notes HTTP/1.1\r\n\r\n"),
            )
            .await,
    );
    assert_eq!(search["items"][0]["path"], "notes.txt", "{search}");

    let tilde_file = format!("{tilde_repo}/written.txt");
    let wrote = client
        .http(
            "svc:fs",
            format!(
                "PUT /v1/fs/write?path={tilde_file} HTTP/1.1\r\nContent-Length: 5\r\n\r\nworld"
            ),
        )
        .await;
    assert!(wrote.starts_with("HTTP/1.1 204"), "{wrote}");
    let stat = file_request(&mut client, "GET", &format!("stat?path={tilde_file}"), 200).await;
    assert_eq!(stat["size"], 5);
    let page = file_request(
        &mut client,
        "GET",
        &format!("entries?path={tilde_repo}"),
        200,
    )
    .await;
    assert!(
        page["entries"]
            .as_array()
            .unwrap()
            .iter()
            .any(|entry| entry["path"] == stat["path"])
    );

    let refreshed = decode(
        client
            .http(
                "svc:fs",
                format!(
                    "GET /v1/fs/search?workspace={}&q=written HTTP/1.1\r\n\r\n",
                    encoded_path(&repo)
                ),
            )
            .await,
    );
    assert_eq!(refreshed["items"][0]["path"], "written.txt");

    let read = client
        .http(
            "svc:fs",
            format!("GET /v1/fs/read?path={tilde_file} HTTP/1.1\r\n\r\n"),
        )
        .await;
    assert!(read.starts_with("HTTP/1.1 200 OK"), "{read}");
    assert_eq!(read.split_once("\r\n\r\n").unwrap().1, "world");

    let rejected_git = client
        .http(
            "svc:fs",
            "GET /v1/fs/git/status?path=~other/project HTTP/1.1\r\n\r\n".to_string(),
        )
        .await;
    assert!(rejected_git.starts_with("HTTP/1.1 422"), "{rejected_git}");
    assert!(rejected_git.contains("invalid_path"), "{rejected_git}");

    let rejected_read = client
        .http(
            "svc:fs",
            "GET /v1/fs/read?path=~other/project/notes.txt HTTP/1.1\r\n\r\n".to_string(),
        )
        .await;
    assert!(rejected_read.starts_with("HTTP/1.1 400"), "{rejected_read}");
}

#[tokio::test]
async fn exec_expands_tilde_cwd() {
    let node = start_node().await;
    let temp = tempfile::tempdir_in(std::env::temp_dir()).unwrap();
    let dir_name = temp.path().file_name().unwrap().to_str().unwrap();
    let project = temp.path().join("project");
    std::fs::create_dir(&project).unwrap();
    let expected = project.canonicalize().unwrap();

    let mut client = Client::connect(&node).await;
    client.hello(&ticket(&["svc:exec"]), "cli").await;
    let rest = start_exec(
        &mut client,
        json!({ "script": "pwd -P", "cwd": format!("~/{dir_name}/project") }),
    )
    .await;
    let messages = read_exec_messages(&mut client, rest).await;
    let stdout: Vec<u8> = messages
        .iter()
        .filter(|(t, _)| *t == exec_codec::STDOUT)
        .flat_map(|(_, p)| p.clone())
        .collect();
    assert_eq!(
        String::from_utf8(stdout).unwrap().trim(),
        expected.to_string_lossy()
    );
}
