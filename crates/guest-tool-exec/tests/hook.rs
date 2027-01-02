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

#[test]
fn passive_hooks_only_emit_guest_context_for_the_main_agent() {
    use serde_json::json;
    use std::os::unix::net::UnixListener;

    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("voice");
    let listener = UnixListener::bind(&path).unwrap();
    let invoke = |input: Value| {
        let mut child = Command::new(env!("CARGO_BIN_EXE_guest-tool-exec"))
            .arg("inner-voice")
            .env(guest_contracts::env::INNER_VOICE_SOCKET_ENV, &path)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        serde_json::to_writer(child.stdin.take().unwrap(), &input).unwrap();
        let output = child.wait_with_output().unwrap();
        assert!(output.status.success());
        serde_json::from_slice::<Value>(&output.stdout).unwrap()
    };
    for input in [
        json!({"hook_event_name":"PostToolBatch","agent_id":"child"}),
        json!({"hook_event_name":"PostToolUse","agent_id":"child","session_id":"parent"}),
        json!({"hookEventName":"post_tool_use","hook_event_name":"PostToolUse","subagentType":"explore"}),
        json!({"hookEventName":"PreInvocation","conversationId":"child","rootConversationId":"parent"}),
    ] {
        assert_eq!(invoke(input), json!({}));
    }
    listener.set_nonblocking(true).unwrap();
    assert_eq!(
        listener.accept().unwrap_err().kind(),
        std::io::ErrorKind::WouldBlock
    );
    listener.set_nonblocking(false).unwrap();
    let server = std::thread::spawn(move || {
        for _ in 0..5 {
            let (mut stream, _) = listener.accept().unwrap();
            stream.write_all(b"Use GitHub.").unwrap();
        }
    });
    for event in ["UserPromptSubmit", "PostToolBatch", "PostToolUse"] {
        let result = invoke(json!({"hook_event_name":event,"tool_response":"not a reminder"}));
        assert_eq!(
            result,
            json!({"hookSpecificOutput":{"hookEventName":event,"additionalContext":"Use GitHub."}})
        );
    }
    let result = invoke(json!({
        "hookEventName":"post_tool_use","hook_event_name":"PostToolUse","session_id":"root"
    }));
    assert_eq!(
        result,
        json!({"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"Use GitHub."}})
    );
    let result = invoke(
        json!({"hookEventName":"PreInvocation","conversationId":"root","rootConversationId":"root"}),
    );
    assert_eq!(
        result,
        json!({"injectSteps":[{"systemMessage":{"systemMessage":"Use GitHub."}}]})
    );
    server.join().unwrap();
    assert_eq!(invoke(json!({"hook_event_name":"PostToolUse"})), json!({}));
}
