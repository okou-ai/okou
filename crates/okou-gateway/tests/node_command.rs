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
