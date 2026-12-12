#![cfg(test)]
//! `okou-gateway node`: the Desktop-supervised resident node process.

use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpStream;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use serde_json::{Value, json};

fn http_get(port: u16, request: &str) -> String {
    let mut socket = TcpStream::connect(("127.0.0.1", port)).unwrap();
    socket.write_all(request.as_bytes()).unwrap();
    let mut response = String::new();
    socket.read_to_string(&mut response).unwrap();
    response
}

#[test]
fn reports_readiness_applies_configuration_and_exits_when_the_parent_closes_stdin() {
    let keys = concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../fixtures/node-tunnel/tickets.json"
    );
    let mut child = Command::new(env!("CARGO_BIN_EXE_okou-gateway"))
        .args([
            "node",
            "--app-version",
            "1.8.0",
            "--port",
            "0",
            "--dev-ticket-keys",
            keys,
        ])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .unwrap();
    let mut stdout = BufReader::new(child.stdout.take().unwrap());
    let mut line = String::new();
    stdout.read_line(&mut line).unwrap();
    let ready: Value = serde_json::from_str(&line).unwrap();
    assert_eq!(ready["type"], "ready");
    assert_eq!(ready["protocol"], json!({ "min": 1, "max": 1 }));
    let port = u16::try_from(ready["port"].as_u64().unwrap()).unwrap();

    let mut stdin = child.stdin.take().unwrap();
    let configure = json!({
        "type": "configure",
        "hostId": "host-1",
        "localToken": "local-token",
        "workspaces": [],
        "permissions": { "accessibility": true, "screenRecording": false },
    });
    writeln!(stdin, "{configure}").unwrap();
    stdin.flush().unwrap();

    let request = "GET /ping HTTP/1.1\r\nOrigin: https://app.okou.ai\r\nAuthorization: Bearer local-token\r\n\r\n";
    let deadline = Instant::now() + Duration::from_secs(5);
    let response = loop {
        let response = http_get(port, request);
        if response.contains("host-1") || Instant::now() > deadline {
            break response;
        }
        std::thread::sleep(Duration::from_millis(50));
    };
    assert!(response.contains("\"hostId\":\"host-1\""), "{response}");
    assert!(response.contains("\"appVersion\":\"1.8.0\""), "{response}");

    drop(stdin);
    let deadline = Instant::now() + Duration::from_secs(10);
    let status = loop {
        if let Some(status) = child.try_wait().unwrap() {
            break status;
        }
        assert!(
            Instant::now() < deadline,
            "node did not exit after stdin closed"
        );
        std::thread::sleep(Duration::from_millis(100));
    };
    assert!(status.success());
}

type RelaySocket = tokio_tungstenite::tungstenite::WebSocket<TcpStream>;

/// Accepts the node's `role=host` connection, pairs it, and waits for the
/// node's first frame.
fn accept_tunnel_host(relay: &std::net::TcpListener) -> RelaySocket {
    use tokio_tungstenite::tungstenite::Message;
    let deadline = Instant::now() + Duration::from_secs(10);
    let socket = loop {
        match relay.accept() {
            Ok((socket, _)) => break socket,
            Err(err) if err.kind() == std::io::ErrorKind::WouldBlock => {
                assert!(Instant::now() < deadline, "node did not dial the relay");
                std::thread::sleep(Duration::from_millis(20));
            }
            Err(err) => panic!("relay accept failed: {err}"),
        }
    };
    socket.set_nonblocking(false).unwrap();
    socket
        .set_read_timeout(Some(Duration::from_secs(10)))
        .unwrap();
    let mut ws = tokio_tungstenite::tungstenite::accept(socket).unwrap();
    ws.send(Message::Text(r#"{"type":"paired"}"#.into()))
        .unwrap();
    loop {
        match ws.read().unwrap() {
            Message::Binary(_) => return ws,
            Message::Text(text) if text.as_str() == "ping" => {
                ws.send(Message::Text("pong".into())).unwrap();
            }
            _ => {}
        }
    }
}

/// Reads until the host's close message and returns its reason.
fn close_reason(ws: &mut RelaySocket) -> String {
    use tokio_tungstenite::tungstenite::Message;
    loop {
        match ws.read().unwrap() {
            Message::Text(text) if text.as_str() == "ping" => {
                ws.send(Message::Text("pong".into())).unwrap();
            }
            Message::Text(text) => {
                if let Ok(value) = serde_json::from_str::<Value>(text.as_str())
                    && value["type"] == "close"
                {
                    return value["reason"].as_str().unwrap_or_default().to_string();
                }
            }
            _ => {}
        }
    }
}

#[test]
fn stdin_wakes_start_tunnels_that_end_with_revocation_and_with_the_parent() {
    let keys = concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../fixtures/node-tunnel/tickets.json"
    );
    let mut child = Command::new(env!("CARGO_BIN_EXE_okou-gateway"))
        .args([
            "node",
            "--app-version",
            "1.8.0",
            "--port",
            "0",
            "--dev-ticket-keys",
            keys,
        ])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .unwrap();
    let mut stdout = BufReader::new(child.stdout.take().unwrap());
    let mut line = String::new();
    stdout.read_line(&mut line).unwrap();
    let ready: Value = serde_json::from_str(&line).unwrap();
    assert_eq!(ready["type"], "ready");
    let mut stdin = child.stdin.take().unwrap();

    let relay = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    relay.set_nonblocking(true).unwrap();
    let relay_port = relay.local_addr().unwrap().port();
    let exp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs()
        + 600;
    let wake = |pipe: &str| {
        json!({
            "type": "pipeWake",
            "payload": {
                "pipeId": pipe.repeat(43),
                "sub": "org_1:user_1",
                "port": 1,
                "exp": exp,
                "hostSig": "s".repeat(43),
                "mode": "tunnel",
                "relayUrl": format!("ws://127.0.0.1:{relay_port}"),
            },
        })
    };

    // A wake starts a relay tunnel; `accessRevoked` ends it as revoked.
    writeln!(stdin, "{}", wake("a")).unwrap();
    stdin.flush().unwrap();
    let mut revoked = accept_tunnel_host(&relay);
    writeln!(stdin, "{}", json!({ "type": "accessRevoked" })).unwrap();
    stdin.flush().unwrap();
    assert_eq!(close_reason(&mut revoked), "access_revoked");
    drop(revoked);

    // The node keeps taking wakes; when Desktop goes away the tunnel ends
    // as a shutdown and the node exits.
    writeln!(stdin, "{}", wake("b")).unwrap();
    stdin.flush().unwrap();
    let mut stopped = accept_tunnel_host(&relay);
    drop(stdin);
    assert_eq!(close_reason(&mut stopped), "shutdown");
    drop(stopped);

    let deadline = Instant::now() + Duration::from_secs(10);
    let status = loop {
        if let Some(status) = child.try_wait().unwrap() {
            break status;
        }
        assert!(
            Instant::now() < deadline,
            "node did not exit after stdin closed"
        );
        std::thread::sleep(Duration::from_millis(100));
    };
    assert!(status.success());
}
