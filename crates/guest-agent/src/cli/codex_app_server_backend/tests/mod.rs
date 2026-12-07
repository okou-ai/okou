use super::*;

use crate::cli::native_execution::with_stderr_tail;

#[test]
fn execution_stderr_preserves_primary_error_and_escapes_controls() {
    let error = with_stderr_tail(
        AgentError::Execution("initialize failed".to_string()),
        &["第一行\r\u{1b}".to_string(), "second\tline".to_string()],
    );
    assert_eq!(
        error.to_string(),
        "execution: initialize failed; stderr tail: 第一行\\r\\u{1b}\\nsecond\\tline"
    );
}

#[test]
fn execution_stderr_bounds_rendered_controls_and_unicode() {
    for character in ['界', '\u{1b}', '\n'] {
        let error = with_stderr_tail(
            AgentError::Execution("initialize failed".to_string()),
            &[format!(
                "{}last diagnostic",
                character.to_string().repeat(5000)
            )],
        );
        let message = error.to_string();
        let (_, tail) = message.split_once("; stderr tail: ").unwrap();
        assert!(tail.len() <= 4096);
        assert!(tail.starts_with("[truncated] "));
        assert!(tail.ends_with("last diagnostic"));
        assert!(!tail.chars().any(char::is_control));
    }
}

#[test]
fn execution_stderr_leaves_empty_tail_and_typed_failure_unchanged() {
    let error = with_stderr_tail(AgentError::Execution("initialize failed".to_string()), &[]);
    assert_eq!(error.to_string(), "execution: initialize failed");
    let error = with_stderr_tail(
        AgentError::CodexInputTooLarge {
            actual_chars: 100,
            max_chars: 50,
        },
        &["secondary diagnostic".to_string()],
    );
    assert!(matches!(
        error,
        AgentError::CodexInputTooLarge {
            actual_chars: 100,
            max_chars: 50
        }
    ));
}

#[test]
fn execution_stderr_retains_text_without_treating_http_response_as_disk_evidence() {
    for (line, probe) in [
        (
            "unexpected status 400 Bad Request: invalid parameter SQLITE_FULL",
            false,
        ),
        ("could not persist rollout: SQLITE_FULL", true),
    ] {
        let error = with_stderr_tail(
            AgentError::Execution("initialize failed".to_string()),
            &[line.to_string()],
        );
        assert!(error.to_string().contains(line));
        assert_eq!(error.warrants_disk_probe(), probe);
    }
}

#[test]
fn active_input_is_read_only_after_source_and_turn_are_ready() {
    assert!(!can_read_active_input(false, false));
    assert!(!can_read_active_input(false, true));
    assert!(!can_read_active_input(true, false));
    assert!(can_read_active_input(true, true));
}

#[test]
fn codex_agent_message_text_reads_completed_agent_message_only() {
    let agent_message = json!({
        "type": "item.completed",
        "item": {
            "type": "agent_message",
            "text": "RESULT=ok"
        }
    });
    let plan_message = json!({
        "type": "item.completed",
        "item": {
            "type": "plan",
            "text": "not final output"
        }
    });
    let started_agent_message = json!({
        "type": "item.started",
        "item": {
            "type": "agent_message",
            "text": "not completed"
        }
    });

    assert_eq!(codex_agent_message_text(&agent_message), Some("RESULT=ok"));
    assert_eq!(codex_agent_message_text(&plan_message), None);
    assert_eq!(codex_agent_message_text(&started_agent_message), None);
}

#[test]
fn codex_message_preview_streams_resets_on_restart_and_links_completion() {
    let (sender, mut rx) = session_output::test_channel(16, "run-1");
    let mut preview = CodexMessagePreview::new(Some(sender));

    preview.push("turn-1", "item-1", "stale ");
    preview.reset_item("turn-1", "item-1");
    preview.push("turn-1", "item-1", "Hello ");
    preview.push("turn-1", "item-1", "world!");

    let completed_id = preview
        .finish_item("turn-1", "item-1")
        .expect("previewed item should yield runEventId");
    assert_eq!(preview.finish_item("turn-1", "item-1"), None);
    assert_eq!(preview.finish_item("turn-1", "unseen"), None);

    let mut chunks = Vec::new();
    while let Ok(chunk) = rx.try_recv() {
        chunks.push((chunk.run_event_id, chunk.delta));
    }
    assert_eq!(chunks.len(), 3);
    assert_ne!(chunks[0].0, completed_id);
    assert_eq!(chunks[0].1, "stale ");
    assert_eq!(chunks[1], (completed_id.clone(), "Hello ".to_string()));
    assert_eq!(chunks[2], (completed_id, "world!".to_string()));
}
