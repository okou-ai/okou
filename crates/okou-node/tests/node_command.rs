#![cfg(test)]
//! `okou-node desktop`: the Desktop-supervised resident node process.

use std::io::{BufRead, BufReader, Write};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use serde_json::{Value, json};

#[test]
fn reports_readiness_and_exits_when_the_parent_closes_stdin() {
    let keys = concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../fixtures/node-tunnel/tickets.json"
    );
    let mut child = Command::new(env!("CARGO_BIN_EXE_okou-node"))
        .args([
            "desktop",
            "--app-version",
            "1.8.0",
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
    assert_eq!(ready["tunnelV3Version"], 3);

    let mut stdin = child.stdin.take().unwrap();
    let configure = json!({
        "type": "configure",
        "hostId": "host-1",
        "workspaces": [],
        "permissions": { "accessibility": true, "screenRecording": false },
    });
    writeln!(stdin, "{configure}").unwrap();
    stdin.flush().unwrap();

    writeln!(stdin, "{}", json!({"type":"prepareUpdate"})).unwrap();
    line.clear();
    stdout.read_line(&mut line).unwrap();
    assert_eq!(
        serde_json::from_str::<Value>(&line).unwrap()["type"],
        "updateReady"
    );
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
