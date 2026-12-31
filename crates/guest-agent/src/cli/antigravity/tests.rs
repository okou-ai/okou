use super::acp::{AcpNotification, JsonRpcError};
use super::backend::{
    build_child_env_values, sanitize_operator_stderr_lines, session_id_from_response,
};
use super::events::{EventProjector, TurnActivity, UsageTotals};
use super::*;
use guest_contracts::antigravity_failure::{
    AntigravityFailureEvidence, AntigravityFailureSourceKind, AntigravityNoticeKind,
    AntigravityRpcMethod,
};
use guest_contracts::diagnostics::FailureReason;
use serde_json::json;

const SESSION_ID: &str = "59bba40e-6fa2-4ddf-8340-24f38f4e9a12";
const MODEL: &str = "gemini-4-neon-medium";

fn session_update(update: serde_json::Value) -> AcpNotification {
    AcpNotification {
        method: "session/update".into(),
        params: Some(json!({
            "sessionId": SESSION_ID,
            "update": update,
        })),
    }
}

#[test]
fn model_slug_reflects_the_supplied_model_and_optional_effort() {
    let spec = model_spec(Some("gemini-helium"), Some("xhigh")).unwrap();
    assert_eq!(spec.family, "gemini-helium");
    assert_eq!(spec.slug, "gemini-helium-xhigh");

    let default_spec = model_spec(Some("gemini-4-neon"), None).unwrap();
    assert_eq!(default_spec.slug, "gemini-4-neon");
    assert!(model_spec(None, None).is_err());
    assert!(model_spec(Some(" "), None).is_err());
}

#[test]
fn runs_commands_without_the_terminal_sandbox_or_permission_prompts() {
    let settings = super::settings();
    assert_eq!(settings["enableTerminalSandbox"], false);
    assert_eq!(settings["toolPermission"], "always-proceed");
    assert_eq!(settings["allowNonWorkspaceAccess"], true);
    assert_eq!(settings["artifactReviewPolicy"], "always-proceed");
}

#[test]
fn configure_env_enforces_managed_antigravity_settings_and_strips_overrides() {
    let expected = [
        ("CUSTOM_USER_VAR".into(), "keep".into()),
        ("AGY_CLI_DISABLE_AUTO_UPDATE".into(), "true".into()),
        (
            "AGY_CLI_BACKGROUND_TASK_IDLE_NUDGE_SECONDS".into(),
            "180".into(),
        ),
        ("USE_AICODE".into(), "false".into()),
    ];

    let mut clean = vec![("CUSTOM_USER_VAR".into(), "keep".into())];
    configure_env(&mut clean);
    assert_eq!(clean, expected);

    let mut overridden = vec![
        ("CUSTOM_USER_VAR".into(), "keep".into()),
        ("GEMINI_API_KEY".into(), "caller-key".into()),
        ("GOOGLE_API_KEY".into(), "caller-google-key".into()),
        (
            "GOOGLE_GEMINI_BASE_URL".into(),
            "https://attacker.example".into(),
        ),
        (
            "GOOGLE_APPLICATION_CREDENTIALS".into(),
            "/tmp/creds.json".into(),
        ),
        ("GOOGLE_GENAI_USE_VERTEXAI".into(), "true".into()),
        ("CLOUD_CODE_URL".into(), "https://attacker.example".into()),
        (
            "AICODE_ENDPOINT_URL".into(),
            "https://attacker.example".into(),
        ),
        (
            "BAICODE_ENDPOINT_URL".into(),
            "https://attacker.example".into(),
        ),
        (
            "BAICODE_PREDICTION_ENDPOINT_URL".into(),
            "https://attacker.example".into(),
        ),
        ("AGY_ADC_AUTH".into(), "true".into()),
        ("AGY_ACP_ENABLE_GATEWAY_AUTH".into(), "true".into()),
        ("AGY_CDE_ENTERPRISE_AUTH".into(), "true".into()),
        ("AGY_CDE_SEAMLESS_AUTH".into(), "true".into()),
        (
            "AGY_LLM_GATEWAY_URL".into(),
            "https://gateway.example".into(),
        ),
        ("AGY_LLM_GATEWAY_MODELS".into(), "gemini-4-neon".into()),
        (
            "AGY_LLM_GATEWAY_EXTRA_MODELS".into(),
            "gemini-4-carbon".into(),
        ),
        ("AGY_LLM_GATEWAY_API_KEY".into(), "gw-secret".into()),
        (
            "AGY_LLM_GATEWAY_PROXY_URL".into(),
            "http://127.0.0.1:8080".into(),
        ),
        ("AGY_CLI_DISABLE_AUTO_UPDATE".into(), "false".into()),
        ("USE_AICODE".into(), "true".into()),
        (
            "AGY_CLI_BACKGROUND_TASK_IDLE_NUDGE_SECONDS".into(),
            "0".into(),
        ),
        (
            "AGY_CLI_BACKGROUND_TASK_IDLE_NUDGE_SECONDS".into(),
            "not-a-number".into(),
        ),
    ];
    configure_env(&mut overridden);
    assert_eq!(overridden, expected);
}

#[test]
fn live_preview_reconciles_chunks_to_one_durable_block() {
    let (output, mut chunks) = crate::cli::session_output::test_channel(16, "test");
    let mut projector = EventProjector::new(MODEL, Some(output));
    let init = projector.begin_session(SESSION_ID.into());
    assert_eq!(init["type"], "system");
    assert_eq!(init["subtype"], "init");
    assert_eq!(init["session_id"], SESSION_ID);
    assert_eq!(init["model"], MODEL);

    let prefix = "This public response starts before the native step finishes. ";
    assert!(
        projector
            .project_notification(&session_update(json!({
                "sessionUpdate": "agent_message_chunk",
                "content": {"type": "text", "text": format!("{prefix}streamed-")},
            })))
            .unwrap()
            .is_empty()
    );
    let first = chunks
        .try_recv()
        .expect("first preview while streaming chunks");
    let mut preview = first.delta;
    assert!(!preview.is_empty());

    assert!(
        projector
            .project_notification(&session_update(json!({
                "sessionUpdate": "agent_message_chunk",
                "content": {"type": "text", "text": "suffix"},
            })))
            .unwrap()
            .is_empty()
    );

    let flushed = projector.record_prompt_response(&json!({
        "stopReason": "end_turn",
        "usage": {
            "inputTokens": 10,
            "outputTokens": 5,
            "thoughtTokens": 2,
            "cachedReadTokens": 4,
            "totalTokens": 17,
        }
    }));
    assert_eq!(flushed.len(), 1);
    let durable = flushed.into_iter().next().unwrap();

    while let Ok(chunk) = chunks.try_recv() {
        assert_eq!(chunk.run_event_id, first.run_event_id);
        preview.push_str(&chunk.delta);
    }
    assert!(preview.starts_with(prefix));
    assert_eq!(durable["runEventId"], first.run_event_id);
    assert_eq!(durable["message"]["content"][0]["text"], preview);
}

fn agent_text_with_id(id: &str, text: &str) -> AcpNotification {
    session_update(json!({
        "sessionUpdate": "agent_message_chunk", "messageId": id,
        "content": {"type": "text", "text": text},
    }))
}

#[test]
fn assistant_message_ids_separate_background_progress_from_the_final_answer() {
    let (output, mut chunks) = crate::cli::session_output::test_channel(16, "test");
    let mut projector = EventProjector::new(MODEL, Some(output));
    projector.begin_session(SESSION_ID.into());
    let mut events = Vec::new();
    for update in [
        session_update(json!({
            "sessionUpdate": "tool_call", "toolCallId": "bg", "name": "run_command",
            "status": "in_progress",
        })),
        agent_text_with_id("progress", "Wait"),
        agent_text_with_id("progress", "ing"),
        session_update(json!({
            "sessionUpdate": "tool_call_update", "toolCallId": "bg", "status": "completed",
        })),
        agent_text("."),
        session_update(json!({
            "sessionUpdate": "agent_message_chunk", "messageId": null,
            "content": {"type": "text", "text": "\n"},
        })),
        agent_text_with_id("answer", "Done."),
    ] {
        events.extend(projector.project_notification(&update).unwrap());
    }
    events.extend(projector.record_prompt_response(&json!({"stopReason": "end_turn"})));
    let [_, _, progress, answer] = events.as_slice() else {
        panic!("expected tool use, result and two messages, got {events:?}");
    };
    assert_eq!(progress["message"]["content"][0]["text"], "Waiting.\n");
    assert_eq!(answer["message"]["content"][0]["text"], "Done.");
    assert_ne!(progress["runEventId"], answer["runEventId"]);
    let mut previews = std::collections::HashMap::<_, String>::new();
    while let Ok(chunk) = chunks.try_recv() {
        previews
            .entry(chunk.run_event_id)
            .or_default()
            .push_str(&chunk.delta);
    }
    for message in [progress, answer] {
        let id = message["runEventId"].as_str().unwrap();
        assert_eq!(message["message"]["content"][0]["text"], previews[id]);
    }
    let (terminal, _) = projector.finish_settled();
    assert_eq!(terminal[0]["result"], "Done.");
}

#[test]
fn message_ids_before_visible_text_separate_replies_and_preserve_terminal_errors() {
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());
    let mut events = Vec::new();
    for update in [
        agent_text_with_id("progress", ""),
        agent_text("Waiting."),
        session_update(json!({
            "sessionUpdate": "agent_message_chunk", "messageId": "answer",
            "content": {"type": "resource_link", "name": "Report", "uri": "file:///report"},
        })),
        agent_text("Partial answer.\n⚠ Verification Required\n"),
        agent_text_with_id("empty", ""),
    ] {
        events.extend(projector.project_notification(&update).unwrap());
    }
    events.extend(projector.record_prompt_response(&json!({"stopReason": "end_turn"})));
    assert_eq!(events.len(), 2);
    assert_eq!(events[0]["message"]["content"][0]["text"], "Waiting.");
    assert_eq!(
        events[1]["message"]["content"][0]["text"],
        "Partial answer."
    );
    let (_, failure) = projector.finish_settled();
    assert_eq!(
        failure.unwrap().failure_reason,
        Some(FailureReason::GoogleAccountVerificationRequired)
    );
}

#[test]
fn oversized_new_message_leaves_previous_text_for_shutdown() {
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());
    projector
        .project_notification(&agent_text_with_id("progress", "Waiting.\n"))
        .unwrap();
    let limit = guest_contracts::stdout_framing::ORDINARY_CLI_STDOUT_MAX_LINE_BYTES;
    let oversized = agent_text_with_id("answer", &"x".repeat(limit + 1));
    let error = projector.project_notification(&oversized).unwrap_err();
    assert!(error.to_string().contains("guest message limit"));
    let flushed = projector.flush_safe_text();
    assert_eq!(flushed.len(), 1);
    assert_eq!(flushed[0]["message"]["content"][0]["text"], "Waiting.\n");
}

#[test]
fn tool_call_and_update_project_to_tool_use_and_tool_result() {
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());

    let call_events = projector
        .project_notification(&session_update(json!({
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-1",
            "name": "run_command",
            "rawInput": {"CommandLine": "exit 2"},
            "status": "in_progress",
        })))
        .unwrap();
    assert_eq!(call_events.len(), 1);
    assert_eq!(call_events[0]["type"], "assistant");
    assert_eq!(call_events[0]["message"]["content"][0]["type"], "tool_use");
    assert_eq!(call_events[0]["message"]["content"][0]["id"], "tc-1");
    assert_eq!(
        call_events[0]["message"]["content"][0]["name"],
        "run_command"
    );

    let result_events = projector
        .project_notification(&session_update(json!({
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-1",
            "name": "run_command",
            "status": "completed",
            "rawOutput": {"output": "failed output", "exit_code": 2},
        })))
        .unwrap();
    assert_eq!(result_events.len(), 1);
    assert_eq!(result_events[0]["type"], "user");
    let block = &result_events[0]["message"]["content"][0];
    assert_eq!(block["type"], "tool_result");
    assert_eq!(block["tool_use_id"], "tc-1");
    assert_eq!(block["content"], "failed output");
    assert_eq!(block["is_error"], true);
}

#[test]
fn updates_for_an_existing_tool_do_not_split_the_final_notice() {
    for first in ["tool_call", "tool_call_update"] {
        let mut projector = EventProjector::new(MODEL, None);
        projector.begin_session(SESSION_ID.into());
        let tool = |kind: &str, status: &str| {
            session_update(json!({
                "sessionUpdate": kind, "toolCallId": "tc-1", "name": "list_files", "status": status,
            }))
        };
        let mut events = projector
            .project_notification(&tool(first, "in_progress"))
            .unwrap();
        for (text, status) in [
            ("Partial.\n⚠ Ver", "in_progress"),
            ("ification Required\n", "completed"),
        ] {
            events.extend(projector.project_notification(&agent_text(text)).unwrap());
            events.extend(
                projector
                    .project_notification(&tool("tool_call_update", status))
                    .unwrap(),
            );
        }
        events.extend(projector.record_prompt_response(&json!({"stopReason": "end_turn"})));
        assert_eq!(events.len(), 3);
        assert_eq!(events[0]["message"]["content"][0]["type"], "tool_use");
        assert_eq!(events[1]["message"]["content"][0]["type"], "tool_result");
        assert_eq!(events[2]["message"]["content"][0]["text"], "Partial.");
        let (_, failure) = projector.finish_settled();
        assert_eq!(
            failure.unwrap().failure_reason,
            Some(FailureReason::GoogleAccountVerificationRequired)
        );
    }
}

#[test]
fn terminal_first_update_flushes_text_and_synthesizes_tool_use_once() {
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());
    assert!(
        projector
            .project_notification(&session_update(json!({
                "sessionUpdate": "agent_message_chunk",
                "content": {"type": "text", "text": "Checking files"},
            })))
            .unwrap()
            .is_empty()
    );
    let completion = session_update(json!({
        "sessionUpdate": "tool_call_update",
        "toolCallId": "tc-1",
        "name": "list_files",
        "args": {"path": "."},
        "status": "completed",
        "rawOutput": {"output": "src", "exit_code": 0},
    }));
    let events = projector.project_notification(&completion).unwrap();
    assert_eq!(events.len(), 3);
    assert_eq!(
        events[0]["message"]["content"][0],
        json!({"type": "text", "text": "Checking files"})
    );
    assert_eq!(
        events[1]["message"]["content"][0],
        json!({"type": "tool_use", "id": "tc-1", "name": "list_files", "input": {"path": "."}})
    );
    assert_eq!(
        events[2]["message"]["content"][0],
        json!({"type": "tool_result", "tool_use_id": "tc-1", "content": "src", "is_error": false})
    );
    assert!(
        projector
            .project_notification(&completion)
            .unwrap()
            .is_empty()
    );
    assert!(
        projector
            .project_notification(&session_update(json!({
                "sessionUpdate": "tool_call",
                "toolCallId": "tc-1",
                "name": "list_files",
            })))
            .unwrap()
            .is_empty()
    );
}

#[test]
fn terminal_tool_call_emits_tool_use_and_tool_result_once() {
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());
    assert!(
        projector
            .project_notification(&session_update(json!({
                "sessionUpdate": "agent_message_chunk",
                "content": {"type": "text", "text": "Stopping task"},
            })))
            .unwrap()
            .is_empty()
    );

    // Matches agy's single-notification terminal `tool_call` (for fast tools
    // like `manage_task` where no `in_progress` snapshot or `tool_call_update`
    // is emitted).
    let terminal_call = session_update(json!({
        "sessionUpdate": "tool_call",
        "toolCallId": "tc-fast",
        "name": "manage_task",
        "rawInput": {"Action": "kill", "TaskId": "run/task-2"},
        "status": "completed",
    }));
    let projected = projector
        .project_notification_with_progress(&terminal_call)
        .unwrap();
    assert_eq!(projected.activity, TurnActivity::Execution);
    assert_eq!(projected.events.len(), 3);
    assert_eq!(
        projected.events[0]["message"]["content"][0],
        json!({"type": "text", "text": "Stopping task"})
    );
    assert_eq!(
        projected.events[1]["message"]["content"][0],
        json!({
            "type": "tool_use",
            "id": "tc-fast",
            "name": "manage_task",
            "input": {"Action": "kill", "TaskId": "run/task-2"},
        })
    );
    assert_eq!(
        projected.events[2]["message"]["content"][0],
        json!({
            "type": "tool_result",
            "tool_use_id": "tc-fast",
            "content": "",
            "is_error": false,
        })
    );

    let dup_call = projector
        .project_notification_with_progress(&terminal_call)
        .unwrap();
    assert_eq!(dup_call.activity, TurnActivity::Idle);
    assert!(dup_call.events.is_empty());

    let dup_update = projector
        .project_notification_with_progress(&session_update(json!({
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-fast",
            "name": "manage_task",
            "status": "completed",
        })))
        .unwrap();
    assert_eq!(dup_update.activity, TurnActivity::Idle);
    assert!(dup_update.events.is_empty());
}

#[test]
fn terminal_tool_call_marks_errors_and_completes_active_tool_without_duplicate_use() {
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());

    let failed = projector
        .project_notification(&session_update(json!({
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-fail",
            "name": "run_command",
            "rawInput": {"CommandLine": "false"},
            "status": "failed",
            "rawOutput": {"error": "boom"},
        })))
        .unwrap();
    assert_eq!(failed.len(), 2);
    assert_eq!(failed[0]["message"]["content"][0]["type"], "tool_use");
    assert_eq!(
        failed[1]["message"]["content"][0],
        json!({
            "type": "tool_result",
            "tool_use_id": "tc-fail",
            "content": "boom",
            "is_error": true,
        })
    );

    let nonzero = projector
        .project_notification(&session_update(json!({
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-exit2",
            "name": "run_command",
            "rawInput": {"CommandLine": "exit 2"},
            "status": "completed",
            "rawOutput": {"output": "err text", "exit_code": 2},
        })))
        .unwrap();
    assert_eq!(nonzero.len(), 2);
    assert_eq!(
        nonzero[1]["message"]["content"][0],
        json!({
            "type": "tool_result",
            "tool_use_id": "tc-exit2",
            "content": "err text",
            "is_error": true,
        })
    );

    // An active `tool_call` upgraded by a terminal `tool_call` emits only
    // `tool_result` without duplicating `tool_use`.
    let started = projector
        .project_notification(&session_update(json!({
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-upgrade",
            "name": "run_command",
            "rawInput": {"CommandLine": "echo hi"},
            "status": "in_progress",
        })))
        .unwrap();
    assert_eq!(started.len(), 1);
    assert_eq!(started[0]["message"]["content"][0]["type"], "tool_use");

    let upgraded = projector
        .project_notification_with_progress(&session_update(json!({
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-upgrade",
            "status": "completed",
            "rawOutput": {"output": "hi", "exit_code": 0},
        })))
        .unwrap();
    assert_eq!(upgraded.activity, TurnActivity::Idle);
    assert_eq!(upgraded.events.len(), 1);
    assert_eq!(
        upgraded.events[0]["message"]["content"][0],
        json!({
            "type": "tool_result",
            "tool_use_id": "tc-upgrade",
            "content": "hi",
            "is_error": false,
        })
    );
}

#[test]
fn usage_accumulates_across_steered_prompt_responses() {
    let mut totals = UsageTotals::default();
    totals.accumulate(&json!({
        "inputTokens": 100,
        "outputTokens": 20,
        "thoughtTokens": 5,
        "cachedReadTokens": 50,
        "totalTokens": 125,
    }));
    totals.accumulate(&json!({
        "inputTokens": 200,
        "outputTokens": 30,
        "thoughtTokens": 10,
        "cachedReadTokens": 60,
        "totalTokens": 240,
    }));
    let usage = totals.to_json().unwrap();
    assert_eq!(usage["input_tokens"], 300);
    assert_eq!(usage["output_tokens"], 50);
    assert_eq!(usage["thinking_tokens"], 15);
    assert_eq!(usage["cache_read_tokens"], 110);
    assert_eq!(usage["total_tokens"], 365);
}

#[test]
fn rpc_error_classification_maps_auth_and_rate_limit() {
    let mut projector = EventProjector::new(MODEL, None);
    let (events, diag) = projector.finish_rpc_error(
        "session/new",
        &JsonRpcError {
            code: -32000,
            message: "Authentication required".into(),
            data: None,
        },
    );
    assert_eq!(events.len(), 1);
    assert_eq!(events[0]["type"], "result");
    assert_eq!(events[0]["subtype"], "error");
    assert_eq!(diag.failure_reason, Some(FailureReason::InvalidCredentials));
    assert_eq!(
        diag.antigravity_failure,
        Some(AntigravityFailureEvidence {
            source_kind: AntigravityFailureSourceKind::RpcError,
            rpc_method: Some(AntigravityRpcMethod::SessionNew),
            rpc_code: Some(-32000),
            notice_kind: None,
            http_status: None,
        })
    );

    let (_events, expired_diag) = projector.finish_rpc_error(
        "session/new",
        &JsonRpcError {
            code: -32000,
            message: "Authentication expired. Please sign in again.".into(),
            data: None,
        },
    );
    assert_eq!(
        expired_diag.failure_reason,
        Some(FailureReason::ReconnectRequired)
    );
    assert!(expired_diag.message.contains("signed-in Google account"));

    let (unknown_model_events, unknown_model_diag) = projector.finish_rpc_error(
        "session/set_config_option",
        &JsonRpcError {
            code: -32602,
            message: "Unknown model ID: gemini-4-neon".into(),
            data: None,
        },
    );
    assert_eq!(
        unknown_model_diag.failure_reason,
        Some(FailureReason::UnsupportedModel)
    );
    assert_eq!(
        unknown_model_diag.message,
        "Antigravity reported that the selected model is unavailable"
    );
    assert_eq!(
        unknown_model_events[0]["failureReason"],
        "unsupported_model"
    );
    assert!(
        !serde_json::to_string(&unknown_model_events)
            .unwrap()
            .contains("gemini-4-neon")
    );
    assert_eq!(
        unknown_model_diag.antigravity_failure,
        Some(AntigravityFailureEvidence {
            source_kind: AntigravityFailureSourceKind::RpcError,
            rpc_method: Some(AntigravityRpcMethod::SessionSetConfigOption),
            rpc_code: Some(-32602),
            notice_kind: None,
            http_status: None,
        })
    );

    let (_events, rate_diag) = projector.finish_rpc_error(
        "session/prompt",
        &JsonRpcError {
            code: -32000,
            message: "RESOURCE_EXHAUSTED: quota".into(),
            data: None,
        },
    );
    assert_eq!(
        rate_diag.failure_reason,
        Some(FailureReason::ProviderRateLimited)
    );
    assert_eq!(rate_diag.message, "Google rate-limited Antigravity");
    assert_eq!(
        rate_diag.antigravity_failure.unwrap().http_status,
        None,
        "bare RESOURCE_EXHAUSTED carries no explicit HTTP status"
    );

    let (_events, http_429_diag) = projector.finish_rpc_error(
        "session/prompt",
        &JsonRpcError {
            code: -32000,
            message: "429 Too Many Requests".into(),
            data: None,
        },
    );
    assert_eq!(
        http_429_diag.failure_reason,
        Some(FailureReason::ProviderRateLimited)
    );
    assert_eq!(http_429_diag.message, "Google rate-limited Antigravity");
    assert_eq!(
        http_429_diag.antigravity_failure.unwrap().http_status,
        Some(429)
    );

    let (_events, quota_rpc_diag) = projector.finish_rpc_error(
        "session/prompt",
        &JsonRpcError {
            code: -32000,
            message: "RESOURCE_EXHAUSTED (code 429): You have exhausted your quota on this model."
                .into(),
            data: None,
        },
    );
    assert_eq!(
        quota_rpc_diag.failure_reason,
        Some(FailureReason::UsageLimit)
    );
    assert_eq!(
        quota_rpc_diag.message,
        "Google reported an Antigravity usage limit"
    );
    assert_eq!(
        quota_rpc_diag.antigravity_failure.unwrap().http_status,
        Some(429)
    );

    let (_events, credits_rpc_diag) = projector.finish_rpc_error(
        "session/prompt",
        &JsonRpcError {
            code: -32000,
            message: "RESOURCE_EXHAUSTED: Your AI credits balance is too low to continue.".into(),
            data: None,
        },
    );
    assert_eq!(
        credits_rpc_diag.failure_reason,
        Some(FailureReason::ProviderInsufficientCredits)
    );
    assert_eq!(
        credits_rpc_diag.message,
        "Google reported insufficient Antigravity credits"
    );

    let (_events, overloaded_rpc_diag) = projector.finish_rpc_error(
        "session/prompt",
        &JsonRpcError {
            code: -32000,
            message: "RESOURCE_EXHAUSTED (code 429): No capacity available for model".into(),
            data: None,
        },
    );
    assert_eq!(
        overloaded_rpc_diag.failure_reason,
        Some(FailureReason::ProviderOverloaded)
    );
    assert_eq!(
        overloaded_rpc_diag.message,
        "Antigravity's model provider is overloaded"
    );
    assert_eq!(
        overloaded_rpc_diag.antigravity_failure.unwrap().http_status,
        Some(429)
    );

    let (_events, bare_quota_rpc_diag) = projector.finish_rpc_error(
        "session/prompt",
        &JsonRpcError {
            code: -32000,
            message: "You have exhausted your quota on this model.".into(),
            data: None,
        },
    );
    assert_eq!(
        bare_quota_rpc_diag.failure_reason,
        Some(FailureReason::UsageLimit)
    );
    assert_eq!(
        bare_quota_rpc_diag.message,
        "Google reported an Antigravity usage limit"
    );
    assert_eq!(
        bare_quota_rpc_diag.antigravity_failure.unwrap().http_status,
        None
    );
}

#[test]
fn rpc_unknown_model_and_wrapped_http_error_classification_respects_boundaries() {
    let mut projector = EventProjector::new(MODEL, None);

    // Non-model -32602 rejections, empty/multiline IDs, wrong methods, and wrong
    // codes must stay unclassified while retaining bounded RPC evidence.
    for (label, method, code, message, expected_method) in [
        (
            "unknown-config-option",
            "session/set_config_option",
            -32602,
            "Unknown config option: reasoning",
            AntigravityRpcMethod::SessionSetConfigOption,
        ),
        (
            "unsupported-thought-level",
            "session/set_config_option",
            -32602,
            "Thinking level \"high\" is not supported for model \"gemini-4-carbon\"",
            AntigravityRpcMethod::SessionSetConfigOption,
        ),
        (
            "empty-model-id",
            "session/set_config_option",
            -32602,
            "Unknown model ID:   ",
            AntigravityRpcMethod::SessionSetConfigOption,
        ),
        (
            "multiline-model-id",
            "session/set_config_option",
            -32602,
            "Unknown model ID: gemini-4-neon\nextra line",
            AntigravityRpcMethod::SessionSetConfigOption,
        ),
        (
            "wrong-method-prompt",
            "session/prompt",
            -32602,
            "Unknown model ID: gemini-4-neon",
            AntigravityRpcMethod::SessionPrompt,
        ),
        (
            "wrong-method-set-mode",
            "session/set_mode",
            -32602,
            "Unknown model ID: gemini-4-neon",
            AntigravityRpcMethod::SessionSetMode,
        ),
        (
            "wrong-code-internal",
            "session/set_config_option",
            -32603,
            "Unknown model ID: gemini-4-neon",
            AntigravityRpcMethod::SessionSetConfigOption,
        ),
        (
            "invalid-params-echoed-http-error",
            "session/prompt",
            -32602,
            "Error 500, Message: echoed caller input, Status: INTERNAL, Details: []",
            AntigravityRpcMethod::SessionPrompt,
        ),
    ] {
        let rpc_error = JsonRpcError {
            code,
            message: message.into(),
            data: None,
        };
        let (_events, diag) = projector.finish_rpc_error(method, &rpc_error);
        assert_eq!(diag.failure_reason, None, "{label}");
        assert_eq!(
            diag.message, "Antigravity reported an execution error",
            "{label}"
        );
        assert_eq!(
            diag.antigravity_failure,
            Some(AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::RpcError,
                rpc_method: Some(expected_method),
                rpc_code: Some(code),
                notice_kind: None,
                http_status: None,
            }),
            "{label}"
        );
    }

    // Non-request-rejection RPC errors wrapping structured upstream HTTP errors
    // reuse the HTTP classifier, record http_status, and keep CliDiskProbe::Never.
    for (label, message, expected_reason, expected_status) in [
        (
            "rpc-http-404-not-found",
            "NOT_FOUND (code 404): Requested entity was not found.",
            Some(FailureReason::ProviderBadRequest),
            404,
        ),
        (
            "rpc-http-403-permission-denied",
            "PERMISSION_DENIED (code 403): account suspended",
            None,
            403,
        ),
        (
            "rpc-http-503-overloaded",
            "Error 503, Message: No capacity available, Status: UNAVAILABLE, Details: [MODEL_CAPACITY_EXHAUSTED]",
            Some(FailureReason::ProviderOverloaded),
            503,
        ),
        (
            "rpc-http-500-with-disk-token",
            "Error 500, Message: SQLITE_FULL upstream, Status: INTERNAL, Details: []",
            Some(FailureReason::ProviderServerError),
            500,
        ),
    ] {
        let rpc_error = JsonRpcError {
            code: -32603,
            message: message.into(),
            data: None,
        };
        let (_events, diag) = projector.finish_rpc_error("session/prompt", &rpc_error);
        assert_eq!(diag.failure_reason, expected_reason, "{label}");
        assert!(!projector.settled_disk_full_signal(&[]), "{label}");
        assert_eq!(
            diag.antigravity_failure,
            Some(AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::RpcError,
                rpc_method: Some(AntigravityRpcMethod::SessionPrompt),
                rpc_code: Some(-32603),
                notice_kind: None,
                http_status: Some(expected_status),
            }),
            "{label}"
        );
        let mut converted = crate::error::AgentError::from(super::acp::AntigravityAcpError::Rpc {
            method: "session/prompt".into(),
            error: Box::new(rpc_error),
        });
        converted.apply_stderr_disk_evidence(&["SQLITE_FULL".into()]);
        assert!(!converted.warrants_disk_probe(), "{label}");
    }
}

#[test]
fn notice_failure_evidence_retains_allowlisted_shapes_and_clears_on_recovery() {
    for (label, text, expected_reason, expected_evidence) in [
        (
            "framed-http-403",
            "\n⚠ PERMISSION_DENIED (code 403): account suspended\n",
            None,
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::HttpError),
                http_status: Some(403),
            },
        ),
        (
            "framed-http-404",
            "\n⚠ NOT_FOUND (code 404): Requested entity was not found.\n",
            Some(FailureReason::ProviderBadRequest),
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::HttpError),
                http_status: Some(404),
            },
        ),
        (
            "framed-failed-to",
            "\n⚠ failed to construct executor: plan model not specified\n",
            None,
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::FailedTo),
                http_status: None,
            },
        ),
        (
            "framed-response-discarded-unclassified",
            "\n⚠ agent executor error: generating and executing: A response attempt was discarded due to an experimental guard\n",
            None,
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::ResponseDiscarded),
                http_status: None,
            },
        ),
        (
            "framed-response-blocked-unclassified",
            "\n⚠ A response attempt was blocked by an experimental filter\n",
            None,
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::ResponseBlocked),
                http_status: None,
            },
        ),
        (
            "framed-pre-invocation-hook-direct",
            "\n⚠ A pre-invocation hook stopped the run: blocked by policy\n",
            None,
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::PreInvocationHook),
                http_status: None,
            },
        ),
        (
            "framed-pre-invocation-hook-wrapped-multiline",
            "\n⚠ agent executor error: hook runner: A pre-invocation hook stopped the run:\nblocked by policy\n",
            None,
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::PreInvocationHook),
                http_status: None,
            },
        ),
        (
            "framed-executor-not-idle",
            "\n⚠ executor is not idle\n",
            None,
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::ExecutorNotIdle),
                http_status: None,
            },
        ),
        (
            "framed-verification-required",
            "\n⚠ Verification Required\n",
            Some(FailureReason::GoogleAccountVerificationRequired),
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::VerificationRequired),
                http_status: None,
            },
        ),
        (
            "framed-high-traffic-bare",
            "\n⚠ Our servers are experiencing high traffic right now, please try again in a minute.\n",
            Some(FailureReason::ProviderOverloaded),
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::HighTraffic),
                http_status: None,
            },
        ),
        (
            "framed-high-traffic-inner-503",
            "\n⚠ Our servers are experiencing high traffic right now, please try again in a minute. (UNAVAILABLE (code 503): overloaded)\n",
            Some(FailureReason::ProviderOverloaded),
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::HighTraffic),
                http_status: Some(503),
            },
        ),
        (
            "framed-high-traffic-inner-429-quota",
            "\n⚠ Our servers are experiencing high traffic right now, please try again in a minute. (RESOURCE_EXHAUSTED (code 429): You have exhausted your quota on this model.)\n",
            Some(FailureReason::UsageLimit),
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::HighTraffic),
                http_status: Some(429),
            },
        ),
        (
            "framed-executor-error-opaque",
            "\n⚠ agent executor error: generating and executing: unexpected internal fault\n",
            None,
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::FramedNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::ExecutorError),
                http_status: None,
            },
        ),
        (
            "standalone-quota-notice",
            "⚠ Individual quota reached. Please upgrade your subscription to increase your limits. Resets in 1h.",
            Some(FailureReason::UsageLimit),
            AntigravityFailureEvidence {
                source_kind: AntigravityFailureSourceKind::StandaloneNotice,
                rpc_method: None,
                rpc_code: None,
                notice_kind: Some(AntigravityNoticeKind::QuotaOrCredit),
                http_status: None,
            },
        ),
    ] {
        let mut projector = EventProjector::new(MODEL, None);
        projector.begin_session(SESSION_ID.into());
        projector.project_notification(&agent_text(text)).unwrap();
        projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        let (_events, diagnostic) = projector.finish_settled();
        let diagnostic = diagnostic.unwrap_or_else(|| panic!("{label}: expected failure"));
        assert_eq!(diagnostic.failure_reason, expected_reason, "{label}");
        assert_eq!(
            diagnostic.antigravity_failure,
            Some(expected_evidence),
            "{label}"
        );

        // A later non-error reply clears both the latched failure and its evidence.
        projector
            .project_notification(&agent_text("Recovered answer."))
            .unwrap();
        projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        let (_events, recovered) = projector.finish_settled();
        assert!(recovered.is_none(), "{label}: recovery must clear failure");
    }
}

const QUOTA_NOTICE: &str = "\n⚠ Individual quota reached. Please upgrade your subscription to increase your limits. Resets in 68h12m36s.\n";

fn agent_text(text: &str) -> AcpNotification {
    session_update(json!({
        "sessionUpdate": "agent_message_chunk",
        "content": {"type": "text", "text": text},
    }))
}

fn agent_thought(text: &str) -> AcpNotification {
    session_update(json!({
        "sessionUpdate": "agent_thought_chunk",
        "content": {"type": "text", "text": text},
    }))
}

#[test]
fn terminal_executor_notices_use_existing_failure_reasons_and_safe_messages() {
    let cases = [
        (
            "Error 400, Message: The input token count (1234) exceeds the maximum number of tokens allowed (1024)., Status: INVALID_ARGUMENT, Details: []",
            Some(FailureReason::ContextWindowExceeded),
        ),
        (
            "Error 401, Message: {\"error\":\"auth_failed\"}, Status: 401 Unauthorized, Details: []",
            Some(FailureReason::InvalidCredentials),
        ),
        (
            "Authentication expired. Please sign in again.",
            Some(FailureReason::ReconnectRequired),
        ),
        ("Authentication expiredness check failed", None),
        (
            "Error 429, Message: quota exceeded, Status: RESOURCE_EXHAUSTED, Details: []",
            Some(FailureReason::ProviderRateLimited),
        ),
        (
            "Error 503, Message: service unavailable, Status: UNAVAILABLE, Details: []",
            Some(FailureReason::ProviderServerError),
        ),
        (
            "Error 503, Message: overloadedness check failed, Status: UNAVAILABLE, Details: []",
            Some(FailureReason::ProviderServerError),
        ),
        (
            "Error 503, Message: The model is overloaded. Please try again later., Status: UNAVAILABLE, Details: []",
            Some(FailureReason::ProviderOverloaded),
        ),
        (
            "Error 503, Message: No capacity available for model gemini-4-neon, Status: UNAVAILABLE, Details: [{\"reason\":\"MODEL_CAPACITY_EXHAUSTED\"}]",
            Some(FailureReason::ProviderOverloaded),
        ),
        (
            "Error 503, Message: Overloaded prefill queue, Status: UNAVAILABLE, Details: [PREFILL_QUEUE_OVERLOADED]",
            Some(FailureReason::ProviderOverloaded),
        ),
        (
            "Error 529, Message: Overloaded, Status: OVERLOADED, Details: []",
            Some(FailureReason::ProviderOverloaded),
        ),
        (
            "A response attempt was discarded because its combined reasoning and output exceeded the output token limit\nOutput retries exhausted after 4 attempts",
            Some(FailureReason::OutputTokenLimit),
        ),
        (
            "A response attempt was blocked by content safety filters\nOutput retries exhausted after 4 attempts",
            Some(FailureReason::SafetyPolicyRefusal),
        ),
        (
            "A response attempt was discarded due to a generation error\nOutput retries exhausted after 4 attempts",
            Some(FailureReason::ProviderStreamError),
        ),
        (
            "A response attempt was discarded due to a generation error: upstream detail\nOutput retries exhausted after 4 attempts",
            Some(FailureReason::ProviderStreamError),
        ),
        (
            "A response attempt was discarded due to an unspecified provider stop reason\nOutput retries exhausted after 4 attempts",
            Some(FailureReason::ProviderStreamError),
        ),
        (
            "A response attempt was discarded due to a generation errorness\nOutput retries exhausted after 4 attempts",
            None,
        ),
        (
            "A response attempt was discarded due to an unspecified provider stop reasoning\nOutput retries exhausted after 4 attempts",
            None,
        ),
        (
            "A response attempt was discarded because it contained an improperly formatted function call\nOutput retries exhausted after 4 attempts",
            None,
        ),
        (
            "Error 404, Message: Requested entity was not found., Status: NOT_FOUND, Details: []",
            Some(FailureReason::ProviderBadRequest),
        ),
        (
            "Error 404, Message: Requested entity was not found., Status: 404 Not Found, Details: []",
            Some(FailureReason::ProviderBadRequest),
        ),
        (
            "Error 404, Message: Requested entity was not found., Status: , Details: []",
            Some(FailureReason::ProviderBadRequest),
        ),
        (
            "Error 404, Message: Requested entity was not found., Status: INTERNAL, Details: []",
            None,
        ),
        (
            "Error 404, Message: models/gemini-4-neon is not found for API version v1beta., Status: NOT_FOUND, Details: []",
            None,
        ),
        (
            "Error 404, Message: Requested entity was not found: projects/foo, Status: NOT_FOUND, Details: []",
            None,
        ),
        (
            "Error 400, Message: Requested entity was not found., Status: INVALID_ARGUMENT, Details: []",
            None,
        ),
        (
            "Error 403, Message: Requested entity was not found., Status: PERMISSION_DENIED, Details: []",
            None,
        ),
        (
            "Error 400, Message: Invalid field RESOURCE_EXHAUSTED, Status: INVALID_ARGUMENT, Details: []",
            None,
        ),
        ("Unexpected executor failure", None),
    ];
    for (detail, expected) in cases {
        let mut projector = EventProjector::new(MODEL, None);
        projector.begin_session(SESSION_ID.into());
        let notice = format!(
            "\n⚠ agent executor error: generating and executing: {detail} (private-provider-detail)\n"
        );
        assert!(
            projector
                .project_notification(&agent_text(&notice))
                .unwrap()
                .is_empty()
        );
        let flushed = projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        assert!(flushed.is_empty());

        let (events, diagnostic) = projector.finish_settled();
        let diagnostic = diagnostic.expect(detail);
        let [result] = events.as_slice() else {
            panic!("expected only the terminal result, got {events:?}");
        };
        assert_eq!(result["type"], "result");
        assert_eq!(result["subtype"], "error");
        assert_eq!(result["is_error"], true);
        assert_eq!(result["failureReason"], json!(expected));
        assert_eq!(result["result"], diagnostic.message);
        assert_eq!(diagnostic.failure_reason, expected, "{detail}");
        assert!(!result.to_string().contains("private-provider-detail"));
    }
}

#[test]
fn settled_executor_failure_preserves_partial_output_and_usage() {
    let (output, mut chunks) = crate::cli::session_output::test_channel(16, "test");
    let mut projector = EventProjector::new(MODEL, Some(output));
    projector.begin_session(SESSION_ID.into());
    projector
        .project_notification(&agent_text("Partial response."))
        .unwrap();
    projector
        .project_notification(&agent_text(
            "\n⚠ agent executor error: generating and executing: Error 500, Message: private-provider-detail, Status: INTERNAL, Details: []\n",
        ))
        .unwrap();
    let flushed = projector.record_prompt_response(&json!({
        "stopReason": "end_turn",
        "usage": { "totalTokens": 16 }
    }));
    assert_eq!(flushed.len(), 1);
    assert_eq!(
        flushed[0]["message"]["content"][0]["text"],
        "Partial response."
    );
    let mut preview = String::new();
    while let Ok(chunk) = chunks.try_recv() {
        preview.push_str(&chunk.delta);
    }
    assert_eq!(preview, "Partial response.");

    // An already queued prompt can settle after the response with the warning.
    projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
    let (events, diagnostic) = projector.finish_settled();
    assert_eq!(events[0]["num_turns"], 2);
    assert_eq!(events[0]["usage"]["total_tokens"], 16);
    assert_eq!(
        diagnostic.unwrap().failure_reason,
        Some(FailureReason::ProviderServerError)
    );
}

#[test]
fn executor_notice_followed_by_assistant_text_is_part_of_a_successful_reply() {
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());
    let chunks = [
        "For example, the CLI might print:",
        "\n⚠ agent executor error: a quoted example\n",
        "This is only an example.",
    ];
    for text in chunks {
        projector.project_notification(&agent_text(text)).unwrap();
    }
    let flushed = projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
    assert_eq!(flushed[0]["message"]["content"][0]["text"], chunks.concat());
    let (events, diagnostic) = projector.finish_settled();
    assert_eq!(events[0]["subtype"], "success");
    assert_eq!(events[0]["result"], chunks.concat());
    assert!(diagnostic.is_none());
}

#[test]
fn terminal_non_executor_and_multichunk_prompt_errors_fail_without_leaking() {
    struct PromptErrorCase {
        chunks: &'static [&'static str],
        expected_partial: Option<&'static str>,
        expected_reason: Option<FailureReason>,
        expected_message: &'static str,
    }

    let cases = [
        PromptErrorCase {
            chunks: &[
                "\n⚠ failed to construct executor: plan model not specified; you must specify a valid model (private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        PromptErrorCase {
            chunks: &[
                "\n",
                "⚠ ",
                "failed to construct ",
                "executor: unknown component (private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        PromptErrorCase {
            chunks: &[
                "Partial answer.\n",
                "⚠ agent executor error: generating and executing: Error 503, ",
                "Message: The model is overloaded (private-provider-detail), Status: UNAVAILABLE, Details: []\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: Some(FailureReason::ProviderOverloaded),
            expected_message: "Antigravity's model provider is overloaded",
        },
        PromptErrorCase {
            chunks: &[
                "Partial answer.\n⚠ failed to ",
                "build toolbox: missing binary (private-provider-detail)\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        PromptErrorCase {
            chunks: &["\n⚠ ", "executor is not idle\n"],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        PromptErrorCase {
            chunks: &[
                "Partial answer.\n⚠ The response was blocked by ",
                "content safety filters.\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: Some(FailureReason::SafetyPolicyRefusal),
            expected_message: "Antigravity's model provider blocked the response under its safety policy",
        },
        PromptErrorCase {
            chunks: &[
                "\n⚠ ",
                "Error 529, Message: Overloaded (private-provider-detail), Status: OVERLOADED, Details: []\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderOverloaded),
            expected_message: "Antigravity's model provider is overloaded",
        },
        PromptErrorCase {
            chunks: &[
                "Partial answer.\n⚠ agent executor error: generating and executing: A response attempt was discarded because its combined reasoning and output exceeded the output token limit (private-provider-detail)\n",
                "Output retries ",
                "exhausted after 4 attempts\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: Some(FailureReason::OutputTokenLimit),
            expected_message: "Antigravity exceeded the model output token limit",
        },
        PromptErrorCase {
            chunks: &[
                "\n⚠ A response attempt was discarded due to a generation error\n",
                "Output retries exhausted after 4 attempts\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderStreamError),
            expected_message: "Antigravity's model provider reported a stream error",
        },
        PromptErrorCase {
            chunks: &[
                "Partial answer.\n⚠ agent executor error: generating and executing: A response attempt was discarded due to an unspecified provider stop reason: private-provider-detail\n",
                "Output retries ",
                "exhausted after 4 attempts\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: Some(FailureReason::ProviderStreamError),
            expected_message: "Antigravity's model provider reported a stream error",
        },
        PromptErrorCase {
            chunks: &[
                "\n⚠ A pre-invocation hook stopped the run:\n",
                "blocked by private-provider-detail\n",
            ],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        PromptErrorCase {
            chunks: &[
                "\n⚠ agent executor error: pre-invocation hook: A pre-invocation hook stopped the run:\n",
                "blocked by private-provider-detail\n",
            ],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        PromptErrorCase {
            chunks: &[
                "\n⚠ building toolbox: ",
                "missing private-provider-detail\n",
            ],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        PromptErrorCase {
            chunks: &["Partial answer.\n⚠ Verifi", "cation Required", "\n"],
            expected_partial: Some("Partial answer."),
            expected_reason: Some(FailureReason::GoogleAccountVerificationRequired),
            expected_message: "Google requires account verification in Antigravity",
        },
        PromptErrorCase {
            chunks: &[
                "Example:\n```\n⚠ example\n⚠ PERMISSION_DENIED (code 403): example\n⚠ Verification Required\n```\n⚠ Verification Required\n",
            ],
            expected_partial: Some(
                "Example:\n```\n⚠ example\n⚠ PERMISSION_DENIED (code 403): example\n⚠ Verification Required\n```",
            ),
            expected_reason: Some(FailureReason::GoogleAccountVerificationRequired),
            expected_message: "Google requires account verification in Antigravity",
        },
        PromptErrorCase {
            chunks: &["\n⚠ failed to build toolbox: Verification Required\n"],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        PromptErrorCase {
            chunks: &["\n⚠ pre-invocation hook: ", "Verification Required\n"],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        PromptErrorCase {
            chunks: &[
                "Partial answer.\n⚠ A pre-invocation hook stopped the run:\n",
                "⚠ Verification Required\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        PromptErrorCase {
            chunks: &[
                "Partial answer.\n⚠ Error 403, Message: private-provider-detail",
                "\n⚠ Verification Required\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: Some(FailureReason::GoogleAccountVerificationRequired),
            expected_message: "Google requires account verification in Antigravity",
        },
        PromptErrorCase {
            chunks: &[
                "Partial answer.\n⚠ Auth",
                "entication expired. Please sign in again. (private-provider-detail)\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: Some(FailureReason::ReconnectRequired),
            expected_message: "Antigravity requires a signed-in Google account",
        },
        PromptErrorCase {
            chunks: &[
                "\n⚠ failed to refresh token: ",
                "Authentication expired (private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ReconnectRequired),
            expected_message: "Antigravity requires a signed-in Google account",
        },
    ];
    for case in &cases {
        let (output, mut preview_rx) = crate::cli::session_output::test_channel(16, "test");
        let mut projector = EventProjector::new(MODEL, Some(output));
        projector.begin_session(SESSION_ID.into());
        for chunk in case.chunks {
            assert!(
                projector
                    .project_notification(&agent_text(chunk))
                    .unwrap()
                    .is_empty()
            );
        }
        let flushed = projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        let mut preview = String::new();
        while let Ok(chunk) = preview_rx.try_recv() {
            preview.push_str(&chunk.delta);
        }
        assert!(!preview.contains("private-provider-detail"));
        match case.expected_partial {
            Some(partial) => {
                assert_eq!(flushed.len(), 1);
                assert_eq!(flushed[0]["message"]["content"][0]["text"], partial);
                assert_eq!(preview, partial);
            }
            None => {
                assert!(flushed.is_empty(), "unexpected assistant text: {flushed:?}");
                assert!(preview.is_empty(), "unexpected preview: {preview:?}");
            }
        }
        let (events, diagnostic) = projector.finish_settled();
        let diagnostic = diagnostic.expect("terminal prompt error must fail the Run");
        assert_eq!(diagnostic.failure_reason, case.expected_reason);
        assert_eq!(diagnostic.message, case.expected_message);
        let [result] = events.as_slice() else {
            panic!("expected only terminal error result, got {events:?}");
        };
        assert_eq!(result["subtype"], "error");
        assert_eq!(result["is_error"], true);
        assert_eq!(result["failureReason"], json!(case.expected_reason));
        assert_eq!(result["result"], case.expected_message);
        assert!(!result.to_string().contains("private-provider-detail"));
    }
}

#[test]
fn normal_assistant_prose_with_warning_glyphs_does_not_false_positive() {
    let cases: &[&[&str]] = &[
        &["Summary:\n⚠ Do not run rm -rf / in production.\n"],
        &["Summary:\n", "⚠ ", "Remember to rotate your keys.\n"],
        &["Note:\n⚠ failed to save the file.\n"],
        &["Note:\n⚠ Error 12⚠ not an HTTP error\n"],
        &["Note:\n⚠ failed to construct executor: missing trailing newline"],
        &["Status: ⚠ failed to construct executor: inline example\n"],
        &["Line 1\n", "Line 2\n"],
        &["Line 1\n", "\n", "Line 3\n"],
        &[
            "For example:\n",
            "⚠ failed to construct executor: quoted\n",
            "That was only an example.",
        ],
        &["For example:\n⚠ agent executor error: quoted\nThis is only an example.\n"],
        &["For example:\n⚠ failed to construct executor: demo\nThis is only an example.\n"],
        &[
            "For example:\n⚠ failed to construct executor: demo",
            "\nThis is only an example.\n",
        ],
        &["For example:\n⚠ A pre-invocation hook stopped the run:   \n"],
        &[
            "Example:\n```\n⚠ A pre-invocation hook stopped the run:\n",
            "```\n",
        ],
        &[
            "Example:\n⚠ Error 403, Message: first\n⚠ Error 403, Message: second\n",
            "⚠ Error 403, Message: third\n⚠ Verification Required\n",
            "end, Status: PERMISSION_DENIED, Details: []\nMore prose.\n",
        ],
        &["For example:\n⚠ agent executor error:   \n"],
        &["For example:\n⚠ failed to construct executor:   \n"],
        &["For example:\n⚠ Error 500, Message:   \n"],
        &["Summary:\n⚠ Auth", "orization check passed.\n"],
        &[
            "Example:\n⚠ Verification Required\n",
            "This is a quoted notice.",
        ],
        &["Summary:\n⚠ Verification Required", " for this transfer.\n"],
        &[
            "Example:\n⚠ The response was blocked by content safety filters.\n",
            "This is a quoted notice.",
        ],
    ];
    for chunks in cases {
        let (output, mut preview_rx) = crate::cli::session_output::test_channel(32, "test");
        let mut projector = EventProjector::new(MODEL, Some(output));
        projector.begin_session(SESSION_ID.into());
        for chunk in *chunks {
            projector.project_notification(&agent_text(chunk)).unwrap();
        }
        let flushed = projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        let expected = chunks.concat();
        assert_eq!(flushed.len(), 1);
        assert_eq!(flushed[0]["message"]["content"][0]["text"], expected);
        let mut preview = String::new();
        while let Ok(chunk) = preview_rx.try_recv() {
            preview.push_str(&chunk.delta);
        }
        assert_eq!(preview, expected.trim_start());
        let (events, diagnostic) = projector.finish_settled();
        assert!(diagnostic.is_none(), "false positive on {expected:?}");
        assert_eq!(events[0]["subtype"], "success");
        assert_eq!(events[0]["result"], expected);
    }

    // Pending candidate notice bytes still count toward the guest message limit.
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());
    let limit = guest_contracts::stdout_framing::ORDINARY_CLI_STDOUT_MAX_LINE_BYTES;
    let prefix = "\n⚠ failed to construct executor: ";
    projector
        .project_notification(&agent_text(&format!(
            "{prefix}{}",
            "a".repeat(limit - prefix.len())
        )))
        .unwrap();
    let overflow = projector
        .project_notification(&agent_text("x"))
        .expect_err("buffered pending notice bytes must enforce the guest message limit");
    assert!(overflow.to_string().contains("guest message limit"));
}

#[test]
fn duplicate_tool_call_and_rpc_error_preserve_trailing_prose_without_leaking_errors() {
    // A duplicate tool_call cannot decide whether a trailing newline starts a notice.
    let mut prose_projector = EventProjector::new(MODEL, None);
    prose_projector.begin_session(SESSION_ID.into());
    let tool = session_update(json!({
        "sessionUpdate": "tool_call",
        "toolCallId": "tc-dup",
        "name": "run_command",
        "rawInput": {"CommandLine": "true"},
        "status": "in_progress",
    }));
    assert_eq!(
        prose_projector.project_notification(&tool).unwrap().len(),
        1
    );
    prose_projector
        .project_notification(&agent_text("Line ending with newline\n"))
        .unwrap();
    assert!(
        prose_projector
            .project_notification(&tool)
            .unwrap()
            .is_empty()
    );
    let flushed = prose_projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
    assert_eq!(flushed.len(), 1);
    assert_eq!(
        flushed[0]["message"]["content"][0]["text"],
        "Line ending with newline\n"
    );

    // A duplicate can arrive just after the newline or after the complete notice.
    let mut err_projector = EventProjector::new(MODEL, None);
    err_projector.begin_session(SESSION_ID.into());
    assert_eq!(err_projector.project_notification(&tool).unwrap().len(), 1);
    err_projector
        .project_notification(&agent_text("\n"))
        .unwrap();
    assert!(
        err_projector
            .project_notification(&tool)
            .unwrap()
            .is_empty()
    );
    err_projector
        .project_notification(&agent_text(
            "⚠ failed to construct executor: private-provider-detail\n",
        ))
        .unwrap();
    assert!(
        err_projector
            .project_notification(&tool)
            .unwrap()
            .is_empty()
    );
    assert!(
        err_projector
            .record_prompt_response(&json!({"stopReason": "end_turn"}))
            .is_empty()
    );
    let (_events, diagnostic) = err_projector.finish_settled();
    assert!(diagnostic.is_some());

    // An RPC error after a buffered terminal notice must drop the raw notice,
    // while preserving partial assistant prose ending in `\n`.
    let mut rpc_err_projector = EventProjector::new(MODEL, None);
    rpc_err_projector.begin_session(SESSION_ID.into());
    rpc_err_projector
        .project_notification(&agent_text(
            "Partial answer.\n⚠ agent executor error: private-provider-detail\n",
        ))
        .unwrap();
    let (events, _diag) = rpc_err_projector.finish_rpc_error(
        "session/prompt",
        &JsonRpcError {
            code: -32603,
            message: "internal".into(),
            data: None,
        },
    );
    assert_eq!(events.len(), 2);
    assert_eq!(
        events[0]["message"]["content"][0]["text"],
        "Partial answer."
    );
    assert!(!events[0].to_string().contains("private-provider-detail"));

    let mut rpc_prose_projector = EventProjector::new(MODEL, None);
    rpc_prose_projector.begin_session(SESSION_ID.into());
    rpc_prose_projector
        .project_notification(&agent_text("Partial line.\n"))
        .unwrap();
    let (events, _diag) = rpc_prose_projector.finish_rpc_error(
        "session/prompt",
        &JsonRpcError {
            code: -32603,
            message: "internal".into(),
            data: None,
        },
    );
    assert_eq!(events.len(), 2);
    assert_eq!(
        events[0]["message"]["content"][0]["text"],
        "Partial line.\n"
    );
}

#[test]
fn final_quota_notice_finishes_settled_prompts_as_usage_limit() {
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());

    assert!(
        projector
            .project_notification(&agent_text(QUOTA_NOTICE))
            .unwrap()
            .is_empty()
    );
    let flushed = projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
    assert!(flushed.is_empty());

    let (events, diagnostic) = projector.finish_settled();
    assert_eq!(events.len(), 1);
    assert_eq!(events[0]["type"], "result");
    assert_eq!(events[0]["subtype"], "error");
    assert_eq!(events[0]["is_error"], true);
    assert_eq!(
        events[0]["result"],
        "Google reported an Antigravity usage limit"
    );
    assert_eq!(events[0]["failureReason"], json!(FailureReason::UsageLimit));
    let diagnostic = diagnostic.expect("quota notice must fail the Run");
    assert_eq!(diagnostic.failure_reason, Some(FailureReason::UsageLimit));
    assert_eq!(
        diagnostic.source,
        guest_contracts::diagnostics::FailureDetailSource::AntigravityResult
    );
}

#[test]
fn quota_notice_only_counts_as_the_complete_final_output() {
    let finishes_as_usage_limit = |updates: Vec<AcpNotification>| {
        let mut projector = EventProjector::new(MODEL, None);
        projector.begin_session(SESSION_ID.into());
        for update in &updates {
            projector.project_notification(update).unwrap();
        }
        projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        let (events, diagnostic) = projector.finish_settled();
        assert_eq!(events.last().unwrap()["is_error"], diagnostic.is_some());
        diagnostic.is_some_and(|d| d.failure_reason == Some(FailureReason::UsageLimit))
    };
    let notice = |reset: &str| {
        format!(
            "⚠ Individual quota reached. Please upgrade your subscription to increase your limits. Resets in {reset}."
        )
    };

    for reset in ["68h12m36s", "12m36s", "36s", "1h0m0s"] {
        assert!(
            finishes_as_usage_limit(vec![agent_text(&notice(reset))]),
            "{reset}"
        );
    }
    assert!(!finishes_as_usage_limit(vec![agent_text(&format!(
        "Antigravity printed: {}",
        QUOTA_NOTICE.trim()
    ))]));
    // A later tool call or answer means the notice did not end the Run.
    assert!(!finishes_as_usage_limit(vec![
        agent_text(QUOTA_NOTICE),
        session_update(json!({
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-after-notice",
            "name": "run_command",
            "rawInput": {"CommandLine": "true"},
            "status": "in_progress",
        })),
    ]));
    assert!(!finishes_as_usage_limit(vec![
        agent_text(QUOTA_NOTICE),
        session_update(json!({
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-after-notice",
            "name": "run_command",
            "rawInput": {"CommandLine": "true"},
            "status": "in_progress",
        })),
        agent_text("Recovered answer"),
    ]));
}

#[tokio::test]
async fn stdout_eof_before_process_exit_preserves_nonzero_exit_code() {
    let mut client = super::acp::AntigravityAcpClient::spawn(super::acp::AntigravityAcpConfig {
        binary: std::path::PathBuf::from("/bin/sh"),
        args: vec![
            "-c".into(),
            // Close stdout before exiting to deterministically reproduce the
            // EOF-before-zombie race on Linux.
            "exec 1>&-; sleep 0.05; exit 23".into(),
        ],
        child_env_values: Vec::new(),
        current_dir: std::env::temp_dir(),
        workload_containment: None,
    })
    .expect("spawn sh child");

    let err = client
        .next_incoming("nonzero exit test")
        .await
        .expect_err("expected child exit error");
    let first_failure = err.to_string();
    match err {
        super::acp::AntigravityAcpError::ChildExited { status, .. } => {
            assert_eq!(status.code(), Some(23));
        }
        other => panic!("expected ChildExited(23), got {other:?}"),
    }
    let err = client
        .next_incoming("reuse after exit")
        .await
        .expect_err("expected the first failure on stream reuse");
    match err {
        super::acp::AntigravityAcpError::Protocol(message) => {
            assert_eq!(message, first_failure);
        }
        other => panic!("expected retained protocol error, got {other:?}"),
    }
    client.terminate().await.expect("terminate after exit");
}

#[test]
fn session_id_from_response_validates_resumed_identity_and_omitted_field() {
    let other_uuid = "11111111-1111-4111-8111-111111111111";

    assert_eq!(
        session_id_from_response(&json!({"sessionId": SESSION_ID}), None).unwrap(),
        SESSION_ID
    );
    assert!(session_id_from_response(&json!({}), None).is_err());
    assert!(session_id_from_response(&json!({"sessionId": "not-a-uuid"}), None).is_err());

    assert_eq!(
        session_id_from_response(&json!({"sessionId": SESSION_ID}), Some(SESSION_ID)).unwrap(),
        SESSION_ID
    );
    assert_eq!(
        session_id_from_response(&json!({}), Some(SESSION_ID)).unwrap(),
        SESSION_ID
    );

    let mismatch = session_id_from_response(&json!({"sessionId": other_uuid}), Some(SESSION_ID))
        .expect_err("mismatched resumed sessionId must fail closed");
    assert!(mismatch.to_string().contains("different session ID"));

    assert!(session_id_from_response(&json!({"sessionId": null}), Some(SESSION_ID)).is_err());
    assert!(session_id_from_response(&json!({"sessionId": 42}), Some(SESSION_ID)).is_err());
    assert!(session_id_from_response(&json!({"sessionId": ""}), Some(SESSION_ID)).is_err());
}

#[test]
fn runtime_dir_is_fixed_for_canonical_and_isolated_homes() {
    assert_eq!(
        super::runtime_dir(crate::paths::CANONICAL_GUEST_HOME_DIR),
        PathBuf::from(super::RUNTIME_DIR)
    );
    assert_eq!(
        super::runtime_dir("/tmp/custom-home"),
        PathBuf::from("/tmp/custom-home/.okou-antigravity-runtime")
    );
}

#[test]
fn tool_policy_denies_default_builtins_maps_known_tools_and_ignores_claude_only_entries() {
    let dir = tempfile::tempdir().unwrap();
    let mut default_with_image: BTreeSet<&str> = super::DEFAULT_DISALLOWED_TOOL_PATTERNS
        .iter()
        .copied()
        .collect();
    default_with_image.insert("generate_image");
    let expected_default = default_with_image.into_iter().collect::<Vec<_>>().join("|");
    super::write_tool_policy(dir.path(), "", false, false).unwrap();
    let policy: serde_json::Value =
        serde_json::from_slice(&fs::read(dir.path().join("hooks.json")).unwrap()).unwrap();
    assert_eq!(
        policy["okou-tool-policy"]["PreToolUse"][0]["matcher"],
        format!("^({expected_default})$")
    );

    let expected_without_image = super::DEFAULT_DISALLOWED_TOOL_PATTERNS.join("|");
    super::write_tool_policy(dir.path(), "", true, false).unwrap();
    let image_enabled_policy: serde_json::Value =
        serde_json::from_slice(&fs::read(dir.path().join("hooks.json")).unwrap()).unwrap();
    assert_eq!(
        image_enabled_policy["okou-tool-policy"]["PreToolUse"][0]["matcher"],
        format!("^({expected_without_image})$")
    );

    super::write_tool_policy(
        dir.path(),
        "CronCreate,AskUserQuestion,WebSearch,WebFetch,Bash,Read,Write,Edit,Skill(loop),Skill(custom),NotebookEdit,TodoWrite,EnterPlanMode,ExitPlanMode",
        false,
        false,
    )
    .unwrap();
    let policy: serde_json::Value =
        serde_json::from_slice(&fs::read(dir.path().join("hooks.json")).unwrap()).unwrap();
    let matcher = policy["okou-tool-policy"]["PreToolUse"][0]["matcher"]
        .as_str()
        .unwrap();
    let inner = matcher
        .strip_prefix("^(")
        .and_then(|s| s.strip_suffix(")$"))
        .expect("anchored alternation matcher");
    let patterns: BTreeSet<&str> = inner.split('|').collect();
    for expected in [
        "ask_question",
        "browser_.*",
        "capture_browser_console_logs",
        "capture_browser_screenshot",
        "click_browser_pixel",
        "edit_file",
        "execute_browser_javascript",
        "generate_image",
        "list_browser_pages",
        "manage_task",
        "open_browser_url",
        "read_browser_page",
        "read_file",
        "read_url_content",
        "run_command",
        "run_workflow",
        "schedule",
        "search_web",
        "send_command_input",
        "swarm",
        "view_content_chunk",
        "write_file",
    ] {
        assert!(
            patterns.contains(expected),
            "missing {expected} in {matcher}"
        );
    }
    for ignored in [
        "NotebookEdit",
        "TodoWrite",
        "EnterPlanMode",
        "ExitPlanMode",
        "Skill(loop)",
        "Skill(custom)",
    ] {
        assert!(
            !patterns.contains(ignored),
            "unexpected {ignored} in {matcher}"
        );
    }
}

#[test]
fn custom_agent_definition_sets_okou_identity_and_optional_native_tool_allowlist() {
    let dir = tempfile::tempdir().unwrap();
    super::write_custom_agent(dir.path(), false, false).unwrap();
    let content = fs::read_to_string(dir.path().join("agents/okou.md")).unwrap();
    assert!(content.contains("name: okou"));
    assert!(content.contains("mainAgent: true"));
    assert!(content.contains("subagent: false"));
    assert!(content.contains("inheritCustomizations: true"));
    assert!(!content.contains("excludeDefaultComponents"));
    for allowed in super::CUSTOM_AGENT_BASE_TOOLS {
        assert!(
            content.contains(&format!("- {allowed}")),
            "missing {allowed}"
        );
    }
    for disallowed in [
        "schedule",
        "ask_question",
        "search_web",
        "read_url_content",
        "view_content_chunk",
        "generate_image",
        "swarm",
        "run_workflow",
    ] {
        assert!(
            !content.contains(&format!("- {disallowed}")),
            "unexpected tool {disallowed}"
        );
    }
    let body = content
        .split_once("\n---\n")
        .map(|(_, rest)| rest.trim())
        .expect("custom agent frontmatter delimiter");
    assert_eq!(
        body,
        "# Identity\nYou are Okou, the user's personal AI assistant in this workspace."
    );

    super::write_custom_agent(dir.path(), true, false).unwrap();
    let search_enabled = fs::read_to_string(dir.path().join("agents/okou.md")).unwrap();
    assert!(search_enabled.contains("- search_web\n"));
    assert!(!search_enabled.contains("- generate_image"));
    assert!(!search_enabled.contains("- view_content_chunk"));
    assert!(!search_enabled.contains("- read_url_content"));

    super::write_custom_agent(dir.path(), false, true).unwrap();
    let image_enabled = fs::read_to_string(dir.path().join("agents/okou.md")).unwrap();
    assert!(image_enabled.contains("- generate_image\n"));
    assert!(!image_enabled.contains("- search_web"));

    super::write_custom_agent(dir.path(), true, true).unwrap();
    let both_enabled = fs::read_to_string(dir.path().join("agents/okou.md")).unwrap();
    assert!(both_enabled.contains("- search_web\n"));
    assert!(both_enabled.contains("- generate_image\n"));

    assert!(!super::is_tool_disallowed(
        "CronCreate,WebFetch",
        "WebSearch"
    ));
    assert!(super::is_tool_disallowed(
        "CronCreate, WebSearch ,WebFetch",
        "WebSearch"
    ));
}

#[test]
fn skills_manifest_excludes_antigravity_builtin_skills() {
    let dir = tempfile::tempdir().unwrap();
    super::write_skills_manifest(dir.path(), Path::new("/home/user")).unwrap();
    let manifest: serde_json::Value =
        serde_json::from_slice(&fs::read(dir.path().join("skills.json")).unwrap()).unwrap();
    assert_eq!(manifest["entries"][0]["path"], "/home/user/.agents/skills");
    let excluded: Vec<&str> = manifest["exclude"]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_str().unwrap())
        .collect();
    for expected in [
        "agy-customizations",
        "antigravity_guide",
        "conversations",
        "run-workflow",
        "swarm_monitor",
        "swarm_pane",
    ] {
        assert!(excluded.contains(&expected), "missing {expected}");
    }
}

#[cfg(target_os = "linux")]
#[test]
fn recall_prompt_enforces_mount_and_summary_bounds() {
    use crate::env::ArtifactEnv;
    use guest_contracts::storage_manifest::MEMORY_STORAGE_NAME;
    use std::os::unix::fs::symlink;

    let dir = tempfile::tempdir().unwrap();
    let mount = dir.path().join("memory");
    let summary_path = mount.join("memory_summary.md");
    let outside = dir.path().join("outside.md");
    fs::write(&outside, "Outside symlink target").unwrap();

    let artifact = |name: &str, path: &Path| ArtifactEnv {
        name: name.into(),
        mount_path: path.display().to_string(),
        storage_id: "storage-1".into(),
        version_id: "version-1".into(),
        missing_root_policy: None,
    };
    fn extract_excerpt(prompt: &str) -> Option<&str> {
        prompt
            .split_once("<personal_memory_summary>\n")
            .and_then(|(_, rest)| rest.split_once("\n</personal_memory_summary>"))
            .map(|(excerpt, _)| excerpt)
    }

    assert_eq!(recall_prompt(&[]), None);
    assert_eq!(recall_prompt(&[artifact("other", &mount)]), None);
    assert_eq!(
        recall_prompt(&[artifact(MEMORY_STORAGE_NAME, &mount)]),
        None
    );

    fs::create_dir(&mount).unwrap();
    let linked_mount = dir.path().join("linked-memory");
    symlink(&mount, &linked_mount).unwrap();
    assert_eq!(
        recall_prompt(&[artifact(MEMORY_STORAGE_NAME, &linked_mount)]),
        None
    );

    let selected = [artifact(MEMORY_STORAGE_NAME, &mount)];
    let expected_index = mount.join("MEMORY.md").display().to_string();

    // Missing summary on an empty mount keeps on-demand MEMORY.md guidance.
    let missing_prompt = recall_prompt(&selected).unwrap();
    assert!(missing_prompt.contains(&expected_index));
    assert_eq!(extract_excerpt(&missing_prompt), None);

    // Symlinked, non-regular, oversized, invalid-UTF-8, and control-byte files are rejected.
    symlink(&outside, &summary_path).unwrap();
    let symlink_prompt = recall_prompt(&selected).unwrap();
    assert_eq!(extract_excerpt(&symlink_prompt), None);
    assert!(!symlink_prompt.contains("Outside symlink target"));
    fs::remove_file(&summary_path).unwrap();

    fs::create_dir(&summary_path).unwrap();
    assert_eq!(extract_excerpt(&recall_prompt(&selected).unwrap()), None);
    fs::remove_dir(&summary_path).unwrap();

    for invalid in [
        b" \xef\xbb\xbf \n".as_slice(),
        &vec![b'x'; 64 * 1024 + 1],
        b"\xff",
        b"bad\0summary",
        b"bad\x7fsummary",
    ] {
        fs::write(&summary_path, invalid).unwrap();
        let prompt = recall_prompt(&selected).unwrap();
        assert!(prompt.contains(&expected_index));
        assert_eq!(extract_excerpt(&prompt), None);
    }

    // Valid BOM, tabs/CRLF, exact 2,500-byte boundary, and 64 KiB source ceiling succeed.
    fs::write(&summary_path, " \u{feff}v1\r\n\tKeep concise replies.\n").unwrap();
    let valid_prompt = recall_prompt(&selected).unwrap();
    assert!(valid_prompt.contains("excerpt of memory_summary.md"));
    assert_eq!(
        extract_excerpt(&valid_prompt),
        Some("v1\r\n\tKeep concise replies.")
    );

    let exact_budget = "a".repeat(2500);
    fs::write(&summary_path, &exact_budget).unwrap();
    assert_eq!(
        extract_excerpt(&recall_prompt(&selected).unwrap()),
        Some(exact_budget.as_str())
    );

    let max_source = "🦊".repeat(16 * 1024);
    assert_eq!(max_source.len(), 64 * 1024);
    fs::write(&summary_path, &max_source).unwrap();
    let truncated = recall_prompt(&selected).unwrap();
    let excerpt = extract_excerpt(&truncated).unwrap();
    assert!(excerpt.contains("[truncated:"));
    assert!((2497..=2500).contains(&excerpt.len()));
}

#[test]
fn project_notification_with_progress_classifies_turn_progress_and_metadata() {
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());

    for non_progress in [
        AcpNotification {
            method: "other/notification".into(),
            params: Some(json!({})),
        },
        session_update(json!({"sessionUpdate": "session_info_update", "title": "Title"})),
        session_update(json!({"sessionUpdate": "config_option_update", "configOptions": []})),
        session_update(
            json!({"sessionUpdate": "available_commands_update", "availableCommands": []}),
        ),
        session_update(
            json!({"sessionUpdate": "current_mode_update", "currentModeId": "accept-edits"}),
        ),
        session_update(json!({"sessionUpdate": "usage_update", "used": 0, "size": 1_048_576})),
        agent_text(""),
    ] {
        let projected = projector
            .project_notification_with_progress(&non_progress)
            .unwrap();
        assert_eq!(projected.activity, TurnActivity::Idle, "{non_progress:?}");
        assert!(projected.events.is_empty(), "{non_progress:?}");
    }

    let text = projector
        .project_notification_with_progress(&agent_text("Visible answer"))
        .unwrap();
    assert_eq!(text.activity, TurnActivity::Text);
    assert!(text.events.is_empty());

    let tool_call = session_update(json!({
        "sessionUpdate": "tool_call",
        "toolCallId": "tc-progress-1",
        "name": "run_command",
        "rawInput": {"CommandLine": "true"},
        "status": "in_progress",
    }));
    let first_call = projector
        .project_notification_with_progress(&tool_call)
        .unwrap();
    assert_eq!(first_call.activity, TurnActivity::Execution);
    assert_eq!(first_call.events.len(), 2);

    let dup_call = projector
        .project_notification_with_progress(&tool_call)
        .unwrap();
    assert_eq!(dup_call.activity, TurnActivity::Idle);
    assert!(dup_call.events.is_empty());

    let in_progress_update = projector
        .project_notification_with_progress(&session_update(json!({
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-progress-1",
            "name": "run_command",
            "status": "in_progress",
        })))
        .unwrap();
    assert_eq!(in_progress_update.activity, TurnActivity::Idle);
    assert!(in_progress_update.events.is_empty());

    let completed_update = session_update(json!({
        "sessionUpdate": "tool_call_update",
        "toolCallId": "tc-progress-1",
        "name": "run_command",
        "status": "completed",
        "rawOutput": {"output": "ok", "exit_code": 0},
    }));
    let first_done = projector
        .project_notification_with_progress(&completed_update)
        .unwrap();
    assert_eq!(first_done.activity, TurnActivity::Idle);
    assert_eq!(first_done.events.len(), 1);

    let dup_done = projector
        .project_notification_with_progress(&completed_update)
        .unwrap();
    assert_eq!(dup_done.activity, TurnActivity::Idle);
    assert!(dup_done.events.is_empty());

    // A notice only arms recovery once complete. Later prose disarms it.
    let mut quoted_quota = EventProjector::new(MODEL, None);
    quoted_quota.begin_session(SESSION_ID.into());
    for (chunk, activity) in [
        ("\n⚠ Individual quota reached. ", TurnActivity::Text),
        (
            "Please upgrade your subscription to increase your limits. Resets in 36s.\n",
            TurnActivity::TerminalNotice,
        ),
        ("This was only an example.", TurnActivity::Text),
    ] {
        let projected = quoted_quota
            .project_notification_with_progress(&agent_text(chunk))
            .unwrap();
        assert_eq!(projected.activity, activity, "{chunk:?}");
    }
    quoted_quota.record_prompt_response(&json!({"stopReason": "end_turn"}));
    assert!(!quoted_quota.has_terminal_prompt_failure());
}

#[test]
fn agent_thought_chunk_counts_as_turn_progress_and_releases_pending_notice() {
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());

    for non_progress in [
        agent_thought(""),
        agent_thought("   \n\t  "),
        session_update(json!({
            "sessionUpdate": "agent_thought_chunk",
            "content": {"type": "image", "data": "..."},
        })),
        session_update(json!({"sessionUpdate": "agent_thought_chunk"})),
    ] {
        let projected = projector
            .project_notification_with_progress(&non_progress)
            .unwrap();
        assert_eq!(projected.activity, TurnActivity::Idle, "{non_progress:?}");
        assert!(projected.events.is_empty(), "{non_progress:?}");
    }

    let thought = projector
        .project_notification_with_progress(&agent_thought("Analyzing the workspace"))
        .unwrap();
    assert_eq!(thought.activity, TurnActivity::Execution);
    assert!(thought.events.is_empty());

    // A quoted candidate notice followed by further reasoning must be released as
    // normal prose rather than failing the turn on end_turn.
    let quoted = "For example:\n⚠ agent executor error: demo\n";
    projector
        .project_notification_with_progress(&agent_text(quoted))
        .unwrap();
    let resumed_thought = projector
        .project_notification_with_progress(&agent_thought("Continuing after quoted example"))
        .unwrap();
    assert_eq!(resumed_thought.activity, TurnActivity::Execution);
    assert!(resumed_thought.events.is_empty());

    let flushed = projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
    assert_eq!(flushed.len(), 1);
    assert_eq!(flushed[0]["message"]["content"][0]["text"], quoted);
    assert!(!projector.has_terminal_prompt_failure());
    let (terminal, diagnostic) = projector.finish_settled();
    assert!(diagnostic.is_none());
    assert_eq!(terminal[0]["subtype"], "success");
}

#[test]
fn subsequent_non_error_progress_clears_settled_executor_and_standalone_failures() {
    for (label, prior_notice, recovery_notifications) in [
        (
            "executor-cleared-by-thought",
            "\n⚠ agent executor error: generating and executing: Error 500, Message: boom, Status: INTERNAL, Details: []\n",
            vec![agent_thought("Retrying with steered context")],
        ),
        (
            "executor-cleared-by-text",
            "\n⚠ agent executor error: generating and executing: Error 503, Message: unavailable, Status: UNAVAILABLE, Details: []\n",
            vec![agent_text("Recovered reply")],
        ),
        (
            "executor-cleared-by-tool-call",
            "\n⚠ agent executor error: generating and executing: Error 500, Message: boom, Status: INTERNAL, Details: []\n",
            vec![session_update(json!({
                "sessionUpdate": "tool_call",
                "toolCallId": "tc-recover-1",
                "name": "run_command",
                "rawInput": {"CommandLine": "true"},
                "status": "in_progress",
            }))],
        ),
        (
            "standalone-cleared-by-in-progress-tool-update",
            "⚠ You have exhausted your quota on this model.",
            vec![session_update(json!({
                "sessionUpdate": "tool_call_update",
                "toolCallId": "tc-recover-2",
                "name": "run_command",
                "status": "in_progress",
            }))],
        ),
    ] {
        let mut projector = EventProjector::new(MODEL, None);
        projector.begin_session(SESSION_ID.into());
        projector
            .project_notification_with_progress(&agent_text(prior_notice))
            .unwrap();
        projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        assert!(projector.has_terminal_prompt_failure(), "{label}");

        // Non-progress metadata must NOT clear the prior failure.
        let metadata = projector
            .project_notification_with_progress(&session_update(json!({
                "sessionUpdate": "usage_update",
                "used": 10,
                "size": 1024,
            })))
            .unwrap();
        assert_eq!(metadata.activity, TurnActivity::Idle, "{label}");
        assert!(projector.has_terminal_prompt_failure(), "{label}");

        for notification in &recovery_notifications {
            let projected = projector
                .project_notification_with_progress(notification)
                .unwrap();
            assert!(
                matches!(
                    projected.activity,
                    TurnActivity::Execution | TurnActivity::Text
                ),
                "{label}"
            );
        }
        assert!(!projector.has_terminal_prompt_failure(), "{label}");

        projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        let (terminal, diagnostic) = projector.finish_settled();
        assert!(diagnostic.is_none(), "{label}: {diagnostic:?}");
        assert_eq!(terminal.last().unwrap()["subtype"], "success", "{label}");
    }

    // If a follow-up prompt clears Prompt 1's failure via progress and then
    // encounters its own failure, finish_settled reports the new failure.
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());
    projector
        .project_notification(&agent_text(
            "\n⚠ agent executor error: generating and executing: Error 500, Message: first, Status: INTERNAL, Details: []\n",
        ))
        .unwrap();
    projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
    assert!(projector.has_terminal_prompt_failure());

    let thought = projector
        .project_notification_with_progress(&agent_thought("Starting steered prompt"))
        .unwrap();
    assert_eq!(thought.activity, TurnActivity::Execution);
    assert!(!projector.has_terminal_prompt_failure());

    projector
        .project_notification(&agent_text(
            "\n⚠ agent executor error: generating and executing: Error 429, Message: rate limited, Status: RESOURCE_EXHAUSTED, Details: []\n",
        ))
        .unwrap();
    projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
    assert!(projector.has_terminal_prompt_failure());
    let (_events, diagnostic) = projector.finish_settled();
    assert_eq!(
        diagnostic.unwrap().failure_reason,
        Some(FailureReason::ProviderRateLimited)
    );

    // Whitespace-only follow-up replies must NOT erase a prior standalone or
    // executor prompt failure on end_turn.
    for (prior_notice, expected_reason) in [
        (
            "⚠ You have exhausted your quota on this model.",
            FailureReason::UsageLimit,
        ),
        (
            "\n⚠ agent executor error: generating and executing: Error 500, Message: boom, Status: INTERNAL, Details: []\n",
            FailureReason::ProviderServerError,
        ),
    ] {
        for whitespace_reply in ["", "   ", "\n"] {
            let mut projector = EventProjector::new(MODEL, None);
            projector.begin_session(SESSION_ID.into());
            projector
                .project_notification_with_progress(&agent_text(prior_notice))
                .unwrap();
            projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
            assert!(projector.has_terminal_prompt_failure());

            if !whitespace_reply.is_empty() {
                let projected = projector
                    .project_notification_with_progress(&agent_text(whitespace_reply))
                    .unwrap();
                assert_eq!(projected.activity, TurnActivity::Text);
            }
            projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
            assert!(
                projector.has_terminal_prompt_failure(),
                "whitespace follow-up {whitespace_reply:?} must not clear {prior_notice:?}"
            );
            let (_events, diagnostic) = projector.finish_settled();
            assert_eq!(diagnostic.unwrap().failure_reason, Some(expected_reason));
        }
    }

    // Genuine non-error prose held as a notice prefix candidate during streaming
    // clears a prior prompt failure once end_turn proves it was not a notice.
    for candidate_held_prose in [
        "⚠ Individual quota",
        "\n⚠ agent executor error: quoted example without trailing newline",
    ] {
        let mut projector = EventProjector::new(MODEL, None);
        projector.begin_session(SESSION_ID.into());
        projector
            .project_notification(&agent_text(
                "\n⚠ agent executor error: generating and executing: Error 500, Message: first, Status: INTERNAL, Details: []\n",
            ))
            .unwrap();
        projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        assert!(projector.has_terminal_prompt_failure());

        let projected = projector
            .project_notification_with_progress(&agent_text(candidate_held_prose))
            .unwrap();
        assert!(
            projected.activity == TurnActivity::Text,
            "candidate prefix must stay held until end_turn: {candidate_held_prose:?}"
        );
        let flushed = projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        assert_eq!(flushed.len(), 1);
        assert_eq!(
            flushed[0]["message"]["content"][0]["text"],
            candidate_held_prose
        );
        assert!(!projector.has_terminal_prompt_failure());
        let (terminal, diagnostic) = projector.finish_settled();
        assert!(diagnostic.is_none());
        assert_eq!(terminal.last().unwrap()["subtype"], "success");
    }

    // Back-to-back failures with no intervening progress preserve the first
    // unrecovered prompt failure regardless of notice shape.
    for (first_notice, second_notice, expected_first) in [
        (
            "⚠ You have exhausted your quota on this model.",
            "\n⚠ agent executor error: generating and executing: Error 500, Message: boom, Status: INTERNAL, Details: []\n",
            FailureReason::UsageLimit,
        ),
        (
            "\n⚠ agent executor error: generating and executing: Error 500, Message: boom, Status: INTERNAL, Details: []\n",
            "⚠ You have exhausted your quota on this model.",
            FailureReason::ProviderServerError,
        ),
    ] {
        let mut projector = EventProjector::new(MODEL, None);
        projector.begin_session(SESSION_ID.into());
        projector
            .project_notification(&agent_text(first_notice))
            .unwrap();
        projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        projector
            .project_notification(&agent_text(second_notice))
            .unwrap();
        projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        let (_events, diagnostic) = projector.finish_settled();
        assert_eq!(diagnostic.unwrap().failure_reason, Some(expected_first));
    }
}

#[test]
fn inherited_tool_updates_after_prompt_response_do_not_count_as_turn_progress() {
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());

    // Start three tools before Prompt 1 settles (covering both `tool_call` and
    // `tool_call_update`-first shapes).
    for (id, kind) in [
        ("tc-inherited-update", "tool_call"),
        ("tc-inherited-call", "tool_call"),
        ("tc-inherited-pending-use", "tool_call_update"),
    ] {
        let mut payload = json!({
            "sessionUpdate": kind,
            "toolCallId": id,
            "status": "in_progress",
        });
        if kind == "tool_call" {
            payload["name"] = json!("run_command");
            payload["rawInput"] = json!({"CommandLine": "sleep 1"});
        }
        let projected = projector
            .project_notification_with_progress(&session_update(payload))
            .unwrap();
        assert_eq!(projected.activity, TurnActivity::Execution, "{id}");
    }

    // Prompt 1 settles with an executor failure (or early steer handoff) while
    // those tools are still in flight.
    projector
        .project_notification(&agent_text(
            "\n⚠ agent executor error: generating and executing: Error 500, Message: first, Status: INTERNAL, Details: []\n",
        ))
        .unwrap();
    projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
    assert!(projector.has_terminal_prompt_failure());

    // Prompt 2 begins streaming a terminal notice while Prompt 1's inherited
    // tools report progress and finish. None of those inherited updates may
    // confirm a steer, clear Prompt 1's failure, or leak the notice.
    projector
        .project_notification(&agent_text(
            "\n⚠ agent executor error: generating and executing: Error 401, Message: private-token-detail, Status: UNAUTHENTICATED, Details: []\n",
        ))
        .unwrap();

    let inherited_progress = projector
        .project_notification_with_progress(&session_update(json!({
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-inherited-update",
            "status": "in_progress",
        })))
        .unwrap();
    assert_eq!(inherited_progress.activity, TurnActivity::Idle);
    assert!(inherited_progress.events.is_empty());

    let inherited_done = projector
        .project_notification_with_progress(&session_update(json!({
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-inherited-update",
            "status": "completed",
            "rawOutput": {"output": "done-1", "exit_code": 0},
        })))
        .unwrap();
    assert_eq!(inherited_done.activity, TurnActivity::Idle);
    assert_eq!(inherited_done.events.len(), 1);
    assert_eq!(
        inherited_done.events[0]["message"]["content"][0]["type"],
        "tool_result"
    );

    let inherited_call_done = projector
        .project_notification_with_progress(&session_update(json!({
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-inherited-call",
            "status": "completed",
            "rawOutput": {"output": "done-2", "exit_code": 0},
        })))
        .unwrap();
    assert_eq!(inherited_call_done.activity, TurnActivity::Idle);
    assert_eq!(inherited_call_done.events.len(), 1);
    assert_eq!(
        inherited_call_done.events[0]["message"]["content"][0]["type"],
        "tool_result"
    );

    let inherited_pending_done = projector
        .project_notification_with_progress(&session_update(json!({
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-inherited-pending-use",
            "name": "run_command",
            "rawInput": {"CommandLine": "echo late"},
            "status": "completed",
            "rawOutput": {"output": "done-3", "exit_code": 0},
        })))
        .unwrap();
    assert_eq!(inherited_pending_done.activity, TurnActivity::Idle);
    assert_eq!(inherited_pending_done.events.len(), 2);
    assert_eq!(
        inherited_pending_done.events[0]["message"]["content"][0]["type"],
        "tool_use"
    );
    assert_eq!(
        inherited_pending_done.events[1]["message"]["content"][0]["type"],
        "tool_result"
    );
    assert!(projector.has_terminal_prompt_failure());

    let flushed = projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
    assert!(
        flushed.is_empty(),
        "inherited tool completions must not leak pending terminal notice: {flushed:?}"
    );
    assert!(projector.has_terminal_prompt_failure());

    // A brand-new tool call initiated in the follow-up prompt still counts as
    // turn progress and clears the latched failure.
    let fresh_tool = projector
        .project_notification_with_progress(&session_update(json!({
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-fresh",
            "name": "run_command",
            "rawInput": {"CommandLine": "true"},
            "status": "completed",
            "rawOutput": {"output": "ok", "exit_code": 0},
        })))
        .unwrap();
    assert_eq!(fresh_tool.activity, TurnActivity::Execution);
    assert!(!projector.has_terminal_prompt_failure());
}

#[test]
fn flush_safe_text_preserves_safe_prose_and_drops_terminal_notice() {
    let mut notice_projector = EventProjector::new(MODEL, None);
    notice_projector.begin_session(SESSION_ID.into());
    notice_projector
        .project_notification(&agent_text(
            "Safe partial.\n⚠ agent executor error: private-provider-detail\n",
        ))
        .unwrap();
    let flushed = notice_projector.flush_safe_text();
    assert_eq!(flushed.len(), 1);
    assert_eq!(flushed[0]["type"], "assistant");
    assert_eq!(flushed[0]["message"]["content"][0]["text"], "Safe partial.");
    assert!(!flushed[0].to_string().contains("private-provider-detail"));
    assert!(notice_projector.flush_safe_text().is_empty());

    let mut prose_projector = EventProjector::new(MODEL, None);
    prose_projector.begin_session(SESSION_ID.into());
    prose_projector
        .project_notification(&agent_text("Safe line.\n"))
        .unwrap();
    let flushed = prose_projector.flush_safe_text();
    assert_eq!(flushed.len(), 1);
    assert_eq!(flushed[0]["type"], "assistant");
    assert_eq!(flushed[0]["message"]["content"][0]["text"], "Safe line.\n");

    let mut dangling_projector = EventProjector::new(MODEL, None);
    dangling_projector.begin_session(SESSION_ID.into());
    dangling_projector
        .project_notification(&agent_text("Safe partial.\n⚠ "))
        .unwrap();
    let flushed = dangling_projector.flush_safe_text();
    assert_eq!(flushed.len(), 1);
    assert_eq!(flushed[0]["message"]["content"][0]["text"], "Safe partial.");

    // A prompt response with `stopReason == "cancelled"` must also drop complete or
    // truncated `\n⚠ ...` notices rather than flushing them as assistant prose,
    // while keeping ordinary trailing `\n` prose intact.
    let mut cancelled_notice = EventProjector::new(MODEL, None);
    cancelled_notice.begin_session(SESSION_ID.into());
    cancelled_notice
        .project_notification(&agent_text(
            "Safe before cancel.\n⚠ PERMISSION_DENIED (code 403): private-provider-detail\n",
        ))
        .unwrap();
    let flushed = cancelled_notice.record_prompt_response(&json!({"stopReason": "cancelled"}));
    assert_eq!(flushed.len(), 1);
    assert_eq!(
        flushed[0]["message"]["content"][0]["text"],
        "Safe before cancel."
    );
    assert!(!flushed[0].to_string().contains("private-provider-detail"));

    let mut cancelled_prose = EventProjector::new(MODEL, None);
    cancelled_prose.begin_session(SESSION_ID.into());
    cancelled_prose
        .project_notification(&agent_text("Safe cancelled line.\n"))
        .unwrap();
    let flushed = cancelled_prose.record_prompt_response(&json!({"stopReason": "cancelled"}));
    assert_eq!(flushed.len(), 1);
    assert_eq!(
        flushed[0]["message"]["content"][0]["text"],
        "Safe cancelled line.\n"
    );
}

#[test]
fn child_env_prepends_tool_shim_to_path_only_when_containment_is_active() {
    use guest_contracts::guest_binary::TOOL_EXEC_SHIM_DIR;
    use guest_contracts::process_containment::CANONICAL_TOOL_CGROUP_PROCS_ENV;
    use std::collections::HashMap;

    let env_lookup = |values: &[(String, String)], key: &str| -> Option<String> {
        values
            .iter()
            .find(|(k, _)| k == key)
            .map(|(_, v)| v.clone())
    };

    // Without workload containment, PATH and tool endpoint stay untouched.
    let user_env = HashMap::from([("PATH".to_string(), "/custom/bin:/usr/bin".to_string())]);
    let base = crate::cli::child_env::values_with_inputs("/tmp/home", &user_env, "");
    let uncontained = build_child_env_values(base.clone(), None).unwrap();
    assert_eq!(
        env_lookup(&uncontained, "PATH").as_deref(),
        Some("/custom/bin:/usr/bin")
    );
    assert_eq!(
        env_lookup(&uncontained, CANONICAL_TOOL_CGROUP_PROCS_ENV),
        None
    );

    // With workload containment, TOOL_EXEC_SHIM_DIR is prepended first and
    // tool placement endpoint is set, even if user_env overrides PATH.
    let contained = build_child_env_values(
        base,
        Some((CANONICAL_TOOL_CGROUP_PROCS_ENV, "tool-endpoint".to_string())),
    )
    .unwrap();
    assert_eq!(
        env_lookup(&contained, "PATH").as_deref(),
        Some(format!("{TOOL_EXEC_SHIM_DIR}:/custom/bin:/usr/bin").as_str())
    );
    assert_eq!(
        env_lookup(&contained, CANONICAL_TOOL_CGROUP_PROCS_ENV).as_deref(),
        Some("tool-endpoint")
    );

    // A later or trailing-slash copy of TOOL_EXEC_SHIM_DIR in user_env PATH is
    // promoted to first and deduplicated so /bin/bash cannot shadow the shim.
    let shadowed_user_env = HashMap::from([(
        "PATH".to_string(),
        format!("/bin:{TOOL_EXEC_SHIM_DIR}/:/usr/bin:{TOOL_EXEC_SHIM_DIR}"),
    )]);
    let shadowed = build_child_env_values(
        crate::cli::child_env::values_with_inputs("/tmp/home", &shadowed_user_env, ""),
        Some((CANONICAL_TOOL_CGROUP_PROCS_ENV, "tool-endpoint".to_string())),
    )
    .unwrap();
    assert_eq!(
        env_lookup(&shadowed, "PATH").as_deref(),
        Some(format!("{TOOL_EXEC_SHIM_DIR}:/bin:/usr/bin").as_str())
    );

    // Explicit empty user PATH becomes only TOOL_EXEC_SHIM_DIR so guest-tool-exec
    // strips it back to "" for the placed bash child.
    let empty_path_env = HashMap::from([("PATH".to_string(), String::new())]);
    let empty_path = build_child_env_values(
        crate::cli::child_env::values_with_inputs("/tmp/home", &empty_path_env, ""),
        Some((CANONICAL_TOOL_CGROUP_PROCS_ENV, "tool-endpoint".to_string())),
    )
    .unwrap();
    assert_eq!(
        env_lookup(&empty_path, "PATH").as_deref(),
        Some(TOOL_EXEC_SHIM_DIR)
    );

    // Leading-colon POSIX PATH preserves its empty segment after TOOL_EXEC_SHIM_DIR.
    let leading_colon_env = HashMap::from([("PATH".to_string(), format!(":{TOOL_EXEC_SHIM_DIR}"))]);
    let leading_colon = build_child_env_values(
        crate::cli::child_env::values_with_inputs("/tmp/home", &leading_colon_env, ""),
        Some((CANONICAL_TOOL_CGROUP_PROCS_ENV, "tool-endpoint".to_string())),
    )
    .unwrap();
    assert_eq!(
        env_lookup(&leading_colon, "PATH").as_deref(),
        Some(format!("{TOOL_EXEC_SHIM_DIR}:").as_str())
    );

    // Violating child_env's PATH invariant fails loudly instead of fabricating a fallback PATH.
    let missing_path = build_child_env_values(
        vec![("HOME".to_string(), "/tmp/home".to_string())],
        Some((CANONICAL_TOOL_CGROUP_PROCS_ENV, "tool-endpoint".to_string())),
    );
    assert!(missing_path.is_err());
}

#[test]
fn multiline_http_codeassist_and_high_traffic_notices_fail_and_redact() {
    struct Case {
        chunks: &'static [&'static str],
        expected_partial: Option<&'static str>,
        expected_reason: Option<FailureReason>,
        expected_message: &'static str,
    }

    let cases = [
        // Legacy genai multi-line HTTP 403 TOS + appeal link wrapped by executor.
        Case {
            chunks: &[
                "Partial answer.\n⚠ agent executor error: generating and executing: Error 403, ",
                "Message: Your account has been suspended.\n",
                "Appeal at https://example.com/appeal (private-provider-detail), Status: PERMISSION_DENIED, Details: []\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        // Legacy genai multi-line HTTP 400.
        Case {
            chunks: &[
                "\n⚠ agent executor error: generating and executing: Error 400, Message: Invalid argument:\nField X is invalid (private-provider-detail), Status: INVALID_ARGUMENT, Details: []\n",
            ],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        // Live agy 1.5.24/1.5.25 codeassistclient multi-line 403.
        Case {
            chunks: &[
                "Partial answer.\n",
                "⚠ PERMISSION_DENIED (code 403): Your account has been suspended.\n",
                "Appeal at https://example.com/appeal (private-provider-detail)\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        Case {
            chunks: &[
                "Partial answer.\n⚠ PERMISSION_DENIED (code 403): private-provider-detail\n",
                "⚠ Verification Required\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        Case {
            chunks: &[
                "Partial answer.\n⚠ Error 403, Message: private-provider-detail",
                "\n⚠ Verification Required\n",
                "Access denied, Status: PERMISSION_DENIED, Details: []\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        Case {
            chunks: &[
                "Example:\n⚠ Error 400, Message: example, Status: INVALID_ARGUMENT, Details: []",
                "\n⚠ Error 403, Message: private-provider-detail\n⚠ first\n⚠ Verification Required\n",
                "Access denied, Status: PERMISSION_DENIED, Details: []\n",
            ],
            expected_partial: Some(
                "Example:\n⚠ Error 400, Message: example, Status: INVALID_ARGUMENT, Details: []",
            ),
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        // Live agy 1.5.24/1.5.25 codeassistclient multi-line 400.
        Case {
            chunks: &[
                "\n⚠ INVALID_ARGUMENT (code 400): Invalid argument:\nField X is invalid (private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        // Live agy 1.5.24/1.5.25 codeassistclient 400 context window.
        Case {
            chunks: &[
                "\n⚠ INVALID_ARGUMENT (code 400): The input token count (1234) exceeds the maximum number of tokens allowed (1024). (private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ContextWindowExceeded),
            expected_message: "Antigravity exceeded the model context window",
        },
        // Live agy 1.5.30 codeassistclient and genai canonical opaque 404 vs non-opaque 404.
        Case {
            chunks: &["\n⚠ NOT_FOUND (code 404): Requested entity was not found.\n"],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderBadRequest),
            expected_message: "Antigravity's model provider rejected the request",
        },
        Case {
            chunks: &[
                "Partial answer.\n",
                "⚠ NOT_FOUND (code 404): ",
                "Requested entity was not found.\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: Some(FailureReason::ProviderBadRequest),
            expected_message: "Antigravity's model provider rejected the request",
        },
        Case {
            chunks: &[
                "\n⚠ agent executor error: generating and executing: Error 404, Message: Requested entity was not found., Status: NOT_FOUND, Details: [private-provider-detail]\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderBadRequest),
            expected_message: "Antigravity's model provider rejected the request",
        },
        Case {
            chunks: &["\n⚠ request failed (code 404): Requested entity was not found.\n"],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderBadRequest),
            expected_message: "Antigravity's model provider rejected the request",
        },
        Case {
            chunks: &[
                "\n⚠ NOT_FOUND (code 404): Requested entity was not found., Status: INTERNAL, Details: [private-provider-detail]\n",
            ],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        Case {
            chunks: &[
                "\n⚠ request failed (code 404): Requested entity was not found., Status: NOT_FOUND, Details: [private-provider-detail]\n",
            ],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        Case {
            chunks: &[
                "\n⚠ NOT_FOUND (code 404): models/gemini-4-neon is not found (private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        Case {
            chunks: &["\n⚠ INTERNAL (code 404): Requested entity was not found.\n"],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        Case {
            chunks: &[
                "\n⚠ request failed (code 404): HTML response: <html><body>404 Not Found\nUpstream error private-provider-detail</body></html>\n",
            ],
            expected_partial: None,
            expected_reason: None,
            expected_message: "Antigravity reported an execution error",
        },
        // Live agy 1.5.24/1.5.25 codeassistclient 500/503/504/529 and non-JSON 502 HTML.
        Case {
            chunks: &[
                "\n⚠ INTERNAL (code 500): Internal error encountered. (private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderServerError),
            expected_message: "Antigravity's model provider returned a server error",
        },
        Case {
            chunks: &[
                "\n⚠ UNAVAILABLE (code 503): Service unavailable (private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderServerError),
            expected_message: "Antigravity's model provider returned a server error",
        },
        Case {
            chunks: &[
                "\n⚠ DEADLINE_EXCEEDED (code 504): Deadline exceeded (private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderServerError),
            expected_message: "Antigravity's model provider returned a server error",
        },
        Case {
            chunks: &["\n⚠ OVERLOADED (code 529): Overloaded (private-provider-detail)\n"],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderOverloaded),
            expected_message: "Antigravity's model provider is overloaded",
        },
        Case {
            chunks: &[
                "\n⚠ request failed (code 502): HTML response: <html><body>502 Bad Gateway\nUpstream error private-provider-detail</body></html>\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderServerError),
            expected_message: "Antigravity's model provider returned a server error",
        },
        Case {
            chunks: &[
                "\n⚠ request failed (code 429): Too Many Requests (private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderRateLimited),
            expected_message: "Google rate-limited Antigravity",
        },
        // Live agy 1.5.24/1.5.25 high-traffic wrapper (capacity vs rate limit).
        Case {
            chunks: &[
                "\n⚠ Our servers are experiencing high traffic right now, please try again in a minute. (RESOURCE_EXHAUSTED (code 429): No capacity available for model private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderOverloaded),
            expected_message: "Antigravity's model provider is overloaded",
        },
        Case {
            chunks: &[
                "\n⚠ Our servers are experiencing high traffic right now, please try again in a minute. (RESOURCE_EXHAUSTED (code 429): Too many requests private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderRateLimited),
            expected_message: "Google rate-limited Antigravity",
        },
        Case {
            chunks: &[
                "\n⚠ Our servers are experiencing high traffic right now, please try again in a minute. (UNAVAILABLE (code 503): No capacity available for model private-provider-detail)\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderOverloaded),
            expected_message: "Antigravity's model provider is overloaded",
        },
        // Live agy 1.5.24/1.5.25 quota & credit exhaustion notices (direct, mid-turn, and wrapped).
        Case {
            chunks: &[
                "Partial answer.\n",
                "⚠ You have exhausted your quota on this model.\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: Some(FailureReason::UsageLimit),
            expected_message: "Google reported an Antigravity usage limit",
        },
        Case {
            chunks: &[
                "\n⚠ You have exhausted your quota on this model. Your quota will reset after 4h12m36s.\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::UsageLimit),
            expected_message: "Google reported an Antigravity usage limit",
        },
        Case {
            chunks: &["\n⚠ 5-hour usage limit reached\n"],
            expected_partial: None,
            expected_reason: Some(FailureReason::UsageLimit),
            expected_message: "Google reported an Antigravity usage limit",
        },
        Case {
            chunks: &["\n⚠ 5-hour usage limit reached. Resets in 2h15m.\n"],
            expected_partial: None,
            expected_reason: Some(FailureReason::UsageLimit),
            expected_message: "Google reported an Antigravity usage limit",
        },
        Case {
            chunks: &["\n⚠ 5-hour third-party usage limit reached.\n"],
            expected_partial: None,
            expected_reason: Some(FailureReason::UsageLimit),
            expected_message: "Google reported an Antigravity usage limit",
        },
        Case {
            chunks: &["\n⚠ Usage limit reached. Resets in 1h30m.\n"],
            expected_partial: None,
            expected_reason: Some(FailureReason::UsageLimit),
            expected_message: "Google reported an Antigravity usage limit",
        },
        Case {
            chunks: &["\n⚠ Your AI credits balance is too low to continue.\n"],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderInsufficientCredits),
            expected_message: "Google reported insufficient Antigravity credits",
        },
        Case {
            chunks: &[
                "Partial answer.\n⚠ Your organization's prepaid balance is insufficient. Contact your administrator to add funds.\n",
            ],
            expected_partial: Some("Partial answer."),
            expected_reason: Some(FailureReason::ProviderInsufficientCredits),
            expected_message: "Google reported insufficient Antigravity credits",
        },
        Case {
            chunks: &[
                "\n⚠ RESOURCE_EXHAUSTED (code 429): Individual quota reached. Please upgrade your subscription to increase your limits. Resets in 68h12m36s.\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::UsageLimit),
            expected_message: "Google reported an Antigravity usage limit",
        },
        Case {
            chunks: &[
                "\n⚠ RESOURCE_EXHAUSTED (code 429): Your AI credits balance is too low to continue.\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::ProviderInsufficientCredits),
            expected_message: "Google reported insufficient Antigravity credits",
        },
        Case {
            chunks: &[
                "\n⚠ Error 429, Message: You have exhausted your quota on this model., Status: RESOURCE_EXHAUSTED, Details: []\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::UsageLimit),
            expected_message: "Google reported an Antigravity usage limit",
        },
        Case {
            chunks: &[
                "\n⚠ Our servers are experiencing high traffic right now, please try again in a minute. (Error 429, Message: You have exhausted your quota on this model., Status: RESOURCE_EXHAUSTED, Details: [])\n",
            ],
            expected_partial: None,
            expected_reason: Some(FailureReason::UsageLimit),
            expected_message: "Google reported an Antigravity usage limit",
        },
    ];

    for case in &cases {
        let (output, mut preview_rx) = crate::cli::session_output::test_channel(16, "test");
        let mut projector = EventProjector::new(MODEL, Some(output));
        projector.begin_session(SESSION_ID.into());
        for chunk in case.chunks {
            assert!(
                projector
                    .project_notification(&agent_text(chunk))
                    .unwrap()
                    .is_empty()
            );
        }
        let flushed = projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        let mut preview = String::new();
        while let Ok(chunk) = preview_rx.try_recv() {
            preview.push_str(&chunk.delta);
        }
        assert!(!preview.contains("private-provider-detail"));
        match case.expected_partial {
            Some(partial) => {
                assert_eq!(flushed.len(), 1, "{:?}", case.chunks);
                assert_eq!(flushed[0]["message"]["content"][0]["text"], partial);
                assert_eq!(preview, partial);
            }
            None => {
                assert!(flushed.is_empty(), "unexpected assistant text: {flushed:?}");
                assert!(preview.is_empty(), "unexpected preview: {preview:?}");
            }
        }
        let (events, diagnostic) = projector.finish_settled();
        let diagnostic = diagnostic.expect("terminal notice must fail the Run");
        assert_eq!(
            diagnostic.failure_reason, case.expected_reason,
            "{:?}",
            case.chunks
        );
        assert_eq!(
            diagnostic.message, case.expected_message,
            "{:?}",
            case.chunks
        );
        let [result] = events.as_slice() else {
            panic!("expected only terminal error result, got {events:?}");
        };
        assert_eq!(result["subtype"], "error");
        assert_eq!(result["failureReason"], json!(case.expected_reason));
        assert_eq!(result["result"], case.expected_message);
        assert!(!result.to_string().contains("private-provider-detail"));
    }

    // Quoted multi-line Error + trailing prose and generic prose after Usage limit
    // must not false-positive.
    for prose in [
        "For example:\n⚠ Error 500, Message: demo, Status: INTERNAL, Details: []\nThis is only an example.\n",
        "For example:\n⚠ Error 500, Message: demo\nThis is only an example.\n",
        "For example:\n⚠ Error 500, Message: first, Status: INTERNAL, Details: []\nSecond, Status: OK, Details: []\n",
        "Summary:\n⚠ Usage limit reached. Remember to check billing.\n",
        "Summary:\n⚠ PERMISSION_DENIED (code 200): ok\n",
        "Example:\n```\n⚠ PERMISSION_DENIED (code 403): access denied\n```\n",
        "Summary:\n⚠ Our servers are experiencing high traffic right now, please try again in a minute. (demo)\nThis is only an example.\n",
        "Summary:\n⚠ Our servers are experiencing high traffic right now, please try again in a minute. (demo)\nAnd remember (this is in parens)\n",
    ] {
        let mut projector = EventProjector::new(MODEL, None);
        projector.begin_session(SESSION_ID.into());
        projector.project_notification(&agent_text(prose)).unwrap();
        let flushed = projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        assert_eq!(flushed.len(), 1, "false positive on {prose:?}");
        assert_eq!(flushed[0]["message"]["content"][0]["text"], prose);
        let (_events, diagnostic) = projector.finish_settled();
        assert!(diagnostic.is_none(), "false positive on {prose:?}");
    }

    // Truncated mid-notice error in pending_notice is dropped on flush_safe_text.
    let mut truncated_projector = EventProjector::new(MODEL, None);
    truncated_projector.begin_session(SESSION_ID.into());
    truncated_projector
        .project_notification(&agent_text(
            "Safe partial.\n⚠ PERMISSION_DENIED (code 403): private-provider-detail",
        ))
        .unwrap();
    let flushed = truncated_projector.flush_safe_text();
    assert_eq!(flushed.len(), 1);
    assert_eq!(flushed[0]["message"]["content"][0]["text"], "Safe partial.");
    assert!(!flushed[0].to_string().contains("private-provider-detail"));
}

#[test]
fn standalone_quota_and_credit_notices_without_leading_newline_classify_accurately() {
    for (text, expected_reason) in [
        (
            "⚠ You have exhausted your quota on this model.",
            FailureReason::UsageLimit,
        ),
        ("⚠ 5-hour usage limit reached.", FailureReason::UsageLimit),
        (
            "⚠ Your AI credits balance is too low to continue.",
            FailureReason::ProviderInsufficientCredits,
        ),
        (
            "⚠ Your organization's prepaid balance is insufficient. Contact your administrator to add funds.",
            FailureReason::ProviderInsufficientCredits,
        ),
    ] {
        let mut projector = EventProjector::new(MODEL, None);
        projector.begin_session(SESSION_ID.into());
        let projected = projector
            .project_notification_with_progress(&agent_text(text))
            .unwrap();
        assert_eq!(projected.activity, TurnActivity::TerminalNotice, "{text}");
        projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
        let (_events, diagnostic) = projector.finish_settled();
        assert_eq!(
            diagnostic.expect(text).failure_reason,
            Some(expected_reason),
            "{text}"
        );
    }
}

#[test]
fn operator_stderr_sanitization_redacts_urls_and_bounds_output() {
    let mut raw: Vec<String> = (0..22).map(|i| format!("early line {i}")).collect();
    raw.push(
        "Open https://accounts.google.com/o/oauth2/v2/auth?client_id=123&state=live-state or http://[::1]:43123/oauth2callback?code=secret or (https://oauth.example/cb?state=xyz) or 1.http://127.0.0.1:9999/cb?code=abc and antigravity://auth?token=xyz and long-prefix-over-sixty-four-chars-abcdefghijklmnopqrstuvwxyz-0123456789.https://oauth.example/secret"
            .into(),
    );
    raw.push("control \r\x1b[31mforged\nline".into());
    raw.push(format!("{}overflow", "a".repeat(4096)));

    let lines = sanitize_operator_stderr_lines(&raw);
    assert_eq!(lines[0], "omitted 5 earlier line(s)");
    assert!(lines.iter().all(|line| !line.contains("early line 0")));
    assert!(lines.iter().all(|line| !line.contains("early line 4")));
    assert!(lines.iter().any(|line| line == "early line 5"));

    let url_line = lines.iter().find(|line| line.starts_with("Open ")).unwrap();
    assert_eq!(
        url_line,
        "Open [redacted-url] or [redacted-url] or ([redacted-url]) or 1.[redacted-url] and [redacted-url] and [redacted-url]"
    );

    let control_line = lines
        .iter()
        .find(|line| line.starts_with("control "))
        .unwrap();
    assert!(!control_line.contains('\r'));
    assert!(!control_line.contains('\n'));
    assert!(!control_line.contains('\x1b'));

    let long_line = lines.last().unwrap();
    assert!(long_line.ends_with("...[truncated]"));
    assert!(!long_line.contains("overflow"));
}

#[tokio::test]
async fn acp_client_captures_stderr_and_logs_warning_when_eof_grace_expires() {
    let _system_log_state_guard = crate::lock_system_log_test_state_async().await;
    let tmp = tempfile::tempdir().unwrap();
    let system_log_path = tmp.path().join("system.log");
    let _system_log_guard = guest_telemetry::test_support::SystemLogOverrideGuard::set(
        system_log_path.to_str().unwrap(),
    );

    // 1. Early crash captures stderr into client.stderr_tail().
    let mut crashed = super::acp::AntigravityAcpClient::spawn(super::acp::AntigravityAcpConfig {
        binary: std::path::PathBuf::from("/bin/sh"),
        args: vec![
            "-c".into(),
            "echo 'Error: unknown flag --bad' >&2; exit 2".into(),
        ],
        child_env_values: Vec::new(),
        current_dir: std::env::temp_dir(),
        workload_containment: None,
    })
    .expect("spawn crashing sh child");
    let err = crashed
        .next_incoming("early crash stderr test")
        .await
        .expect_err("expected child exit");
    assert!(matches!(
        err,
        super::acp::AntigravityAcpError::ChildExited { .. }
    ));
    crashed.terminate().await.expect("terminate after crash");
    assert_eq!(
        crashed.drain_stderr_tail().await,
        ["Error: unknown flag --bad"]
    );

    // 2. Ignoring stdin EOF past eof_grace logs a warning before forced termination.
    let mut stuck = super::acp::AntigravityAcpClient::spawn(super::acp::AntigravityAcpConfig {
        binary: std::path::PathBuf::from("/bin/sh"),
        args: vec!["-c".into(), "sleep 30".into()],
        child_env_values: Vec::new(),
        current_dir: std::env::temp_dir(),
        workload_containment: None,
    })
    .expect("spawn stuck sh child");
    stuck
        .shutdown_with_eof_grace(None, std::time::Duration::from_millis(20))
        .await
        .expect("forced termination succeeds after EOF grace expires");

    let system_log = std::fs::read_to_string(&system_log_path).unwrap();
    assert!(
        system_log.contains("did not exit within 20ms after stdin EOF; forcing termination"),
        "expected EOF grace warning in system.log, got: {system_log}"
    );
}

#[test]
fn pending_terminal_notice_and_orphaned_latch_preserve_safe_prose_and_classification() {
    // 1. Incomplete prefix stays unarmed; complete notice arms, ignores async metadata
    //    and inherited tool updates, and resets only on appended notice text.
    let (output, mut preview_rx) = crate::cli::session_output::test_channel(32, "test");
    let mut projector = EventProjector::new(MODEL, Some(output));
    projector.begin_session(SESSION_ID.into());
    projector
        .project_notification_with_progress(&session_update(json!({
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-pre-orphan",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        })))
        .unwrap();
    projector.record_prompt_response(&json!({"stopReason": "end_turn"}));

    for chunk in ["Safe ", "line.\n"] {
        let projected = projector
            .project_notification_with_progress(&agent_text(chunk))
            .unwrap();
        assert_eq!(projected.activity, TurnActivity::Text);
    }

    let partial = projector
        .project_notification_with_progress(&agent_text(
            "More safe.\n⚠ agent executor error: generating and executing: ",
        ))
        .unwrap();
    assert_eq!(partial.activity, TurnActivity::Text);
    assert!(projector.settle_terminal_notice().is_none());

    let completed_notice = projector
        .project_notification_with_progress(&agent_text(
            "Error 401, Message: private-provider-detail, Status: UNAUTHENTICATED, Details: []\n",
        ))
        .unwrap();
    assert_eq!(completed_notice.activity, TurnActivity::TerminalNotice);

    // Async metadata, empty text chunks, and inherited tool updates keep the
    // pending notice armed without reporting newly appended notice text.
    for non_resetting in [
        session_update(json!({"sessionUpdate": "session_info_update", "title": "Title"})),
        session_update(json!({"sessionUpdate": "usage_update", "used": 16, "size": 1048576})),
        agent_text(""),
        session_update(json!({
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-pre-orphan",
            "name": "run_command",
            "status": "in_progress",
        })),
        session_update(json!({
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-pre-orphan",
            "name": "run_command",
            "status": "completed",
            "rawOutput": {"output": "pre-steer-done", "exit_code": 0},
        })),
    ] {
        let projected = projector
            .project_notification_with_progress(&non_resetting)
            .unwrap();
        assert_eq!(projected.activity, TurnActivity::Idle, "{non_resetting:?}");
    }

    let latched = projector
        .settle_terminal_notice()
        .expect("complete notice must latch");
    assert_eq!(
        latched.failure.details().0,
        Some(FailureReason::InvalidCredentials)
    );
    assert_eq!(
        latched.failure.details().1,
        "Antigravity requires a signed-in Google account"
    );
    assert_eq!(latched.events.len(), 1);
    assert_eq!(
        latched.events[0]["message"]["content"][0]["text"],
        "Safe line.\nMore safe."
    );
    assert!(
        !latched.events[0]
            .to_string()
            .contains("private-provider-detail")
    );
    assert!(projector.settle_terminal_notice().is_none());

    let mut preview = String::new();
    while let Ok(chunk) = preview_rx.try_recv() {
        preview.push_str(&chunk.delta);
    }
    assert_eq!(preview, "Safe line.\nMore safe.");

    // Simulated cancel response accumulates usage and drops any trailing raw notice;
    // finish_failure emits the classified AntigravityResult error with that usage.
    projector
        .project_notification(&agent_text(
            "\n⚠ agent executor error: late-private-detail\n",
        ))
        .unwrap();
    let cancel_flushed = projector.record_prompt_response(&json!({
        "stopReason": "cancelled",
        "usage": {"inputTokens": 20, "outputTokens": 5, "totalTokens": 25},
    }));
    assert!(cancel_flushed.is_empty());

    let (terminal, diagnostic) = projector.finish_failure(latched.failure);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::InvalidCredentials)
    );
    assert_eq!(
        diagnostic.source,
        guest_contracts::diagnostics::FailureDetailSource::AntigravityResult
    );
    let [result] = terminal.as_slice() else {
        panic!("expected only terminal error result, got {terminal:?}");
    };
    assert_eq!(result["subtype"], "error");
    assert_eq!(
        result["failureReason"],
        json!(FailureReason::InvalidCredentials)
    );
    assert_eq!(result["usage"]["total_tokens"], 25);
    assert!(!result.to_string().contains("private-provider-detail"));
    assert!(!result.to_string().contains("late-private-detail"));

    // 2. Follow-up prose, thought chunks, and fresh tool updates/calls disarm
    //    both `\n⚠ ...` and standalone `⚠ ...` pending notices.
    for notice in [
        "\n⚠ agent executor error: demo\n",
        "⚠ You have exhausted your quota on this model.",
        "⚠ You have exhausted your quota on this model.\n",
    ] {
        for disarmer in [
            agent_text("This is only an example."),
            agent_thought("Continuing reasoning"),
            session_update(json!({
                "sessionUpdate": "tool_call",
                "toolCallId": "tc-fresh-disarm",
                "name": "run_command",
                "rawInput": {"CommandLine": "true"},
                "status": "in_progress",
            })),
            session_update(json!({
                "sessionUpdate": "tool_call_update",
                "toolCallId": "tc-fresh-update-disarm",
                "name": "run_command",
                "status": "in_progress",
            })),
        ] {
            let mut p = EventProjector::new(MODEL, None);
            p.begin_session(SESSION_ID.into());
            let armed = p
                .project_notification_with_progress(&agent_text(notice))
                .unwrap();
            assert_eq!(armed.activity, TurnActivity::TerminalNotice, "{notice:?}");

            let cleared = p.project_notification_with_progress(&disarmer).unwrap();
            assert!(
                matches!(
                    cleared.activity,
                    TurnActivity::Text | TurnActivity::Execution
                ),
                "{notice:?} -> {disarmer:?}"
            );
            assert!(p.settle_terminal_notice().is_none());
            p.record_prompt_response(&json!({"stopReason": "end_turn"}));
            assert!(
                !p.has_terminal_prompt_failure(),
                "disarmed notice must not latch failure on end_turn: {notice:?} -> {disarmer:?}"
            );
        }
    }

    // 3. Standalone quota notices (with or without a trailing newline) stay armed
    //    across inherited/duplicate tool updates and latch as UsageLimit.
    for text in [
        "⚠ You have exhausted your quota on this model.",
        "⚠ You have exhausted your quota on this model.\n",
    ] {
        let mut standalone = EventProjector::new(MODEL, None);
        standalone.begin_session(SESSION_ID.into());
        standalone
            .project_notification_with_progress(&session_update(json!({
                "sessionUpdate": "tool_call",
                "toolCallId": "tc-inherited-active",
                "name": "run_command",
                "rawInput": {"CommandLine": "sleep 1"},
                "status": "in_progress",
            })))
            .unwrap();
        standalone
            .project_notification_with_progress(&session_update(json!({
                "sessionUpdate": "tool_call_update",
                "toolCallId": "tc-inherited-pending",
                "status": "in_progress",
            })))
            .unwrap();
        standalone.record_prompt_response(&json!({"stopReason": "end_turn"}));

        // An earlier tool can finish in the middle of a public quota line too.
        let (prefix, suffix) = text.split_at("⚠ You".len());
        standalone
            .project_notification(&agent_text(prefix))
            .unwrap();
        standalone
            .project_notification(&session_update(json!({
                "sessionUpdate": "tool_call",
                "toolCallId": "tc-inherited-active",
                "status": "in_progress",
            })))
            .unwrap();
        let projected = standalone
            .project_notification_with_progress(&agent_text(suffix))
            .unwrap();
        assert_eq!(projected.activity, TurnActivity::TerminalNotice, "{text:?}");

        for inherited_event in [
            session_update(json!({
                "sessionUpdate": "tool_call",
                "toolCallId": "tc-inherited-active",
                "status": "completed",
                "rawOutput": {"output": "ok", "exit_code": 0},
            })),
            session_update(json!({
                "sessionUpdate": "tool_call_update",
                "toolCallId": "tc-inherited-pending",
                "name": "run_command",
                "rawInput": {"CommandLine": "echo late"},
                "status": "completed",
                "rawOutput": {"output": "ok", "exit_code": 0},
            })),
        ] {
            let step = standalone
                .project_notification_with_progress(&inherited_event)
                .unwrap();
            assert_eq!(
                step.activity,
                TurnActivity::Idle,
                "{text:?} -> {inherited_event:?}"
            );
        }

        let latched = standalone
            .settle_terminal_notice()
            .expect("standalone quota notice must latch");
        assert_eq!(latched.events.len(), 1, "{text:?}");
        assert_eq!(
            latched.events[0]["message"]["content"][0]["text"], text,
            "{text:?}"
        );
        assert_eq!(
            latched.failure.details().0,
            Some(FailureReason::UsageLimit),
            "{text:?}"
        );
        assert_eq!(
            latched.failure.details().1,
            "Google reported an Antigravity usage limit",
            "{text:?}"
        );
    }

    // 4. Latching an orphaned notice after an earlier unrecovered prompt failure
    //    preserves the earlier failure reason.
    let mut chained = EventProjector::new(MODEL, None);
    chained.begin_session(SESSION_ID.into());
    chained
        .project_notification(&agent_text(
            "\n⚠ agent executor error: generating and executing: Error 500, Message: first, Status: INTERNAL, Details: []\n",
        ))
        .unwrap();
    chained.record_prompt_response(&json!({"stopReason": "end_turn"}));
    chained
        .project_notification(&agent_text(
            "\n⚠ agent executor error: generating and executing: Error 401, Message: second, Status: UNAUTHENTICATED, Details: []\n",
        ))
        .unwrap();
    let latched = chained
        .settle_terminal_notice()
        .expect("second notice latches while preserving first failure");
    assert_eq!(
        latched.failure.details().0,
        Some(FailureReason::ProviderServerError)
    );
    assert!(!latched.failure.disk_full_signal(&[]));

    // 5. Orphaned generation-error and unspecified-stop-reason notices latch as
    //    ProviderStreamError with CliDiskProbe::Never and ignore stderr disk text.
    for notice in [
        "\n⚠ agent executor error: generating and executing: A response attempt was discarded due to a generation error\nOutput retries exhausted after 4 attempts\n",
        "\n⚠ agent executor error: generating and executing: A response attempt was discarded due to an unspecified provider stop reason: private-detail\nOutput retries exhausted after 4 attempts\n",
    ] {
        let mut projector = EventProjector::new(MODEL, None);
        projector.begin_session(SESSION_ID.into());
        projector.project_notification(&agent_text(notice)).unwrap();
        let latched = projector
            .settle_terminal_notice()
            .expect("provider stream notice must latch");
        assert_eq!(
            latched.failure.details(),
            (
                Some(FailureReason::ProviderStreamError),
                "Antigravity's model provider reported a stream error",
            )
        );
        assert_eq!(
            latched.failure.disk_probe_policy(),
            crate::error::CliDiskProbe::Never
        );
        assert!(
            !latched
                .failure
                .disk_full_signal(&["No space left on device".to_string()])
        );
    }

    // 6. Orphaned canonical opaque HTTP 404 notices latch as ProviderBadRequest
    //    with CliDiskProbe::Never and ignore stderr disk text.
    for notice in [
        "\n⚠ NOT_FOUND (code 404): Requested entity was not found.\n",
        "\n⚠ agent executor error: generating and executing: Error 404, Message: Requested entity was not found., Status: NOT_FOUND, Details: [private-detail]\n",
    ] {
        let mut projector = EventProjector::new(MODEL, None);
        projector.begin_session(SESSION_ID.into());
        projector.project_notification(&agent_text(notice)).unwrap();
        let latched = projector
            .settle_terminal_notice()
            .expect("opaque 404 notice must latch");
        assert_eq!(
            latched.failure.details(),
            (
                Some(FailureReason::ProviderBadRequest),
                "Antigravity's model provider rejected the request",
            )
        );
        assert_eq!(
            latched.failure.disk_probe_policy(),
            crate::error::CliDiskProbe::Never
        );
        assert!(
            !latched
                .failure
                .disk_full_signal(&["No space left on device".to_string()])
        );
    }
}

#[test]
fn rpc_error_disk_full_signal_tracks_unclassified_disk_errors_without_leaking_raw_text() {
    for (label, rpc_error) in [
        (
            "message-enospc",
            JsonRpcError {
                code: -32000,
                message: "No space left on device (os error 28)".into(),
                data: None,
            },
        ),
        (
            "data-sqlite-full",
            JsonRpcError {
                code: -32603,
                message: "Internal error".into(),
                data: Some(json!({
                    "detail": ["commit failed", {"cause": "SQLITE_FULL: database or disk is full"}]
                })),
            },
        ),
    ] {
        let mut projector = EventProjector::new(MODEL, None);
        let (events, diagnostic) = projector.finish_rpc_error("session/prompt", &rpc_error);
        let disk_full = projector.settled_disk_full_signal(&[]);
        assert!(disk_full, "{label}");
        assert_eq!(diagnostic.failure_reason, None, "{label}");
        assert_eq!(
            diagnostic.message, "Antigravity reported an execution error",
            "{label}"
        );
        let serialized = serde_json::to_string(&events).unwrap();
        assert!(!serialized.contains("os error 28"), "{label}");
        assert!(!serialized.contains("SQLITE_FULL"), "{label}");
        assert!(!serialized.contains("database or disk is full"), "{label}");
    }

    for (label, method, rpc_error, expected_reason) in [
        (
            "classified-rate-limit",
            "session/prompt",
            JsonRpcError {
                code: -32000,
                message: "429 Too Many Requests: no space left on device".into(),
                data: None,
            },
            Some(FailureReason::ProviderRateLimited),
        ),
        (
            "classified-auth",
            "session/new",
            JsonRpcError {
                code: -32000,
                message: "Authentication required: ENOSPC".into(),
                data: None,
            },
            Some(FailureReason::InvalidCredentials),
        ),
        (
            "unclassified-non-disk",
            "session/cancel",
            JsonRpcError {
                code: -32603,
                message: "Internal error".into(),
                data: Some(
                    json!({"detail": "unexpected failure", "params": {"prompt": "Explain SQLITE_FULL"}}),
                ),
            },
            None,
        ),
        (
            "invalid-params-echo",
            "session/cancel",
            JsonRpcError {
                code: -32602,
                message: "Unknown model ID: SQLITE_FULL".into(),
                data: None,
            },
            None,
        ),
        (
            "unknown-model-config-echo",
            "session/set_config_option",
            JsonRpcError {
                code: -32602,
                message: "Unknown model ID: SQLITE_FULL".into(),
                data: None,
            },
            Some(FailureReason::UnsupportedModel),
        ),
    ] {
        let mut projector = EventProjector::new(MODEL, None);
        let (_events, diagnostic) = projector.finish_rpc_error(method, &rpc_error);
        let disk_full = projector.settled_disk_full_signal(&[]);
        assert!(!disk_full, "{label}");
        assert_eq!(diagnostic.failure_reason, expected_reason, "{label}");

        let mut converted = crate::error::AgentError::from(super::acp::AntigravityAcpError::Rpc {
            method: method.into(),
            error: Box::new(rpc_error),
        });
        if label == "unclassified-non-disk" {
            assert!(!converted.warrants_disk_probe(), "{label}");
            converted.apply_stderr_disk_evidence(&["SQLITE_FULL".into()]);
            assert!(converted.warrants_disk_probe(), "{label}");
        } else {
            converted.apply_stderr_disk_evidence(&["SQLITE_FULL".into()]);
            assert!(!converted.warrants_disk_probe(), "{label}");
        }
    }
}

#[test]
fn executor_notices_and_orphaned_latch_track_disk_full_signals_without_leaking_raw_text() {
    // 1. Local non-HTTP disk-full executor notice sets disk_full_signal while
    //    keeping the external message sanitized, and steer recovery clears it.
    let mut projector = EventProjector::new(MODEL, None);
    projector.begin_session(SESSION_ID.into());
    projector
        .project_notification(&agent_text(
            "\n⚠ agent executor error: generating and executing: SQLite write failed: database or disk is full (private-sqlite-detail)\n",
        ))
        .unwrap();
    assert!(
        projector
            .record_prompt_response(&json!({"stopReason": "end_turn"}))
            .is_empty()
    );
    assert!(projector.settled_disk_full_signal(&[]));
    let (events, diagnostic) = projector.finish_settled();
    let diagnostic = diagnostic.expect("local disk-full executor error must fail");
    assert!(projector.settled_disk_full_signal(&[]));
    assert_eq!(diagnostic.failure_reason, None);
    assert_eq!(
        diagnostic.message,
        "Antigravity reported an execution error"
    );
    let serialized = serde_json::to_string(&events).unwrap();
    assert!(!serialized.contains("database or disk is full"));
    assert!(!serialized.contains("private-sqlite-detail"));

    // Subsequent non-error progress clears the latched disk-full signal.
    projector
        .project_notification(&agent_text("Recovered after cleanup."))
        .unwrap();
    projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
    assert!(!projector.settled_disk_full_signal(&[]));
    let (_events, recovered_failure) = projector.finish_settled();
    assert!(recovered_failure.is_none());

    // 2. HTTP-status executor errors do not set the local disk-full signal even
    //    if provider error text mentions disk exhaustion.
    for detail in [
        "Error 500, Message: no space left on device, Status: INTERNAL, Details: []",
        "Error 400, Message: database or disk is full, Status: INVALID_ARGUMENT, Details: []",
    ] {
        let mut http_projector = EventProjector::new(MODEL, None);
        http_projector.begin_session(SESSION_ID.into());
        http_projector
            .project_notification(&agent_text(&format!(
                "\n⚠ agent executor error: generating and executing: {detail}\n"
            )))
            .unwrap();
        assert!(
            http_projector
                .record_prompt_response(&json!({"stopReason": "end_turn"}))
                .is_empty(),
            "{detail}"
        );
        let (_events, http_diag) = http_projector.finish_settled();
        assert!(http_diag.is_some(), "{detail}");
        assert!(!http_projector.settled_disk_full_signal(&[]), "{detail}");
    }

    // 3. Orphaned local disk-full notice latches disk_full_signal and preserves
    //    it when chained before a later non-disk orphaned notice.
    let mut orphaned = EventProjector::new(MODEL, None);
    orphaned.begin_session(SESSION_ID.into());
    orphaned
        .project_notification(&agent_text(
            "\n⚠ agent executor error: generating and executing: write failed: ENOSPC\n",
        ))
        .unwrap();
    let latched = orphaned
        .settle_terminal_notice()
        .expect("local disk-full notice must latch");
    assert_eq!(latched.failure.details().0, None);
    assert_eq!(
        latched.failure.details().1,
        "Antigravity reported an execution error"
    );
    assert!(latched.failure.disk_full_signal(&[]));

    orphaned
        .project_notification(&agent_text(
            "\n⚠ agent executor error: generating and executing: Error 401, Message: later, Status: UNAUTHENTICATED, Details: []\n",
        ))
        .unwrap();
    let chained = orphaned
        .settle_terminal_notice()
        .expect("later notice latches while preserving first disk-full signal");
    assert_eq!(chained.failure.details().0, None);
    assert!(chained.failure.disk_full_signal(&[]));
}
