use std::io::Write;
use std::process::{Command, Stdio};

use guest_contracts::managed_command::{GROK_TERMINAL_TOOL, decode_managed_shell_command};
use serde_json::{Value, json};

fn run_hook(input: Value) -> Result<(Value, String), Box<dyn std::error::Error>> {
    let mut child = Command::new(env!("CARGO_BIN_EXE_guest-tool-exec"))
        .arg("hook")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()?;
    let stdin = child.stdin.take().ok_or("missing hook stdin")?;
    let write_result = serde_json::to_writer(stdin, &input);
    let output = child.wait_with_output()?;
    write_result?;

    assert_eq!(
        output.status.code(),
        Some(0),
        "hook stderr: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    Ok((
        serde_json::from_slice(&output.stdout)?,
        String::from_utf8(output.stderr)?,
    ))
}

#[test]
fn unsupported_hook_tool_writes_denial_and_exits_successfully() {
    let (response, _) = run_hook(json!({
        "hook_event_name": "PreToolUse", "tool_name": "Read", "tool_input": {}
    }))
    .unwrap();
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
fn managed_hooks_enforce_the_utf8_byte_limit_without_disclosing_the_command() {
    let command = "echo λ ".repeat(8192);
    assert_eq!(command.len(), 64 * 1024);
    for tool in ["Bash", GROK_TERMINAL_TOOL] {
        let invoke = |command: &str| {
            run_hook(json!({
                "hook_event_name": "PreToolUse",
                "tool_name": tool,
                "tool_input": {"command": command}
            }))
            .unwrap()
        };
        let (allowed, _) = invoke(&command);
        let decision = &allowed["hookSpecificOutput"];
        assert_eq!(decision["permissionDecision"], "allow");
        let rewrite = decision["updatedInput"]["command"].as_str().unwrap();
        assert_eq!(
            decode_managed_shell_command(rewrite).unwrap().as_deref(),
            Some(command.as_str())
        );

        let (denied, stderr) = invoke(&format!("{command}x"));
        let decision = &denied["hookSpecificOutput"];
        assert_eq!(decision["permissionDecision"], "deny");
        assert!(decision.get("updatedInput").is_none());
        let reason = decision["permissionDecisionReason"].as_str().unwrap();
        assert!(reason.contains("65536 bytes"));
        for message in [denied.to_string(), stderr] {
            assert!(!message.contains("echo λ"));
            assert!(!message.contains("vm0.command."));
        }
    }
}

#[test]
fn passive_hooks_only_emit_guest_context_for_the_main_agent() {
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
