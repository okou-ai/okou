use std::io::Write;
use std::process::{Command, Stdio};

use serde_json::Value;

#[test]
fn unsupported_hook_tool_writes_denial_and_exits_successfully() {
    let mut child = Command::new(env!("CARGO_BIN_EXE_guest-tool-exec"))
        .arg("hook")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .expect("spawn guest-tool-exec hook");
    let write_result = child
        .stdin
        .take()
        .expect("piped hook stdin")
        .write_all(br#"{"hook_event_name":"PreToolUse","tool_name":"Read","tool_input":{}}"#);
    let output = child
        .wait_with_output()
        .expect("wait for guest-tool-exec hook");
    write_result.expect("write hook request");

    assert_eq!(
        output.status.code(),
        Some(0),
        "hook stderr: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let response: Value =
        serde_json::from_slice(&output.stdout).expect("parse hook stdout as JSON");
    let decision = &response["hookSpecificOutput"];
    assert_eq!(decision["hookEventName"], "PreToolUse");
    assert_eq!(decision["permissionDecision"], "deny");
    assert!(
        decision["permissionDecisionReason"]
            .as_str()
            .expect("denial reason")
            .contains("expected a PreToolUse Bash hook payload"),
        "{decision}"
    );
}
