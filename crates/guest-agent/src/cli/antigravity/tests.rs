use super::acp::{AcpNotification, JsonRpcError};
use super::backend::{has_non_empty_recovery_prompt, session_id_from_response};
use super::events::{EventProjector, UsageTotals};
use super::*;
use guest_contracts::diagnostics::FailureReason;
use guest_contracts::env::NativeContinuation;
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
fn official_model_families_have_distinct_effort_limits() {
    for family in ["gemini-4-neon", "gemini-4-carbon", "gemini-4-hydrogen"] {
        let default_spec = model_spec(Some(family), None).unwrap();
        assert_eq!(default_spec.family, family);
        assert_eq!(default_spec.effort, "medium");
        assert_eq!(default_spec.slug, format!("{family}-medium"));
        for effort in ["low", "medium", "high", "xhigh"] {
            assert_eq!(
                model_spec(Some(family), Some(effort)).is_ok(),
                (family, effort) != ("gemini-4-carbon", "xhigh")
            );
        }
    }
    assert!(model_spec(None, None).is_err());
    assert!(model_spec(Some("gemini-4-neon"), Some("")).is_err());
    assert!(model_spec(Some("gemini-4-neon-custom"), None).is_err());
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
fn live_preview_masks_across_chunks_and_reconciles_to_one_durable_block() {
    let masker = crate::masker::SecretMasker::from_raw("Y29uZmlndXJlZC1zZWNyZXQ=");
    let (output, mut chunks) = crate::cli::session_output::test_channel(16, "test");
    let mut projector = EventProjector::new(MODEL, Some(output), &masker);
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
                "content": {"type": "text", "text": format!("{prefix}configured-")},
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
                "content": {"type": "text", "text": "secret"},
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
    let mut durable = flushed.into_iter().next().unwrap();
    masker.mask_value(&mut durable);

    while let Ok(chunk) = chunks.try_recv() {
        assert_eq!(chunk.run_event_id, first.run_event_id);
        preview.push_str(&chunk.delta);
    }
    assert!(preview.starts_with(prefix));
    assert!(!preview.contains("configured-secret"));
    assert_eq!(durable["runEventId"], first.run_event_id);
    assert_eq!(durable["message"]["content"][0]["text"], preview);
}

#[test]
fn tool_call_and_update_project_to_tool_use_and_tool_result() {
    let masker = crate::masker::SecretMasker::from_raw("");
    let mut projector = EventProjector::new(MODEL, None, &masker);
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
fn terminal_first_update_flushes_text_and_synthesizes_tool_use_once() {
    let masker = crate::masker::SecretMasker::from_raw("");
    let mut projector = EventProjector::new(MODEL, None, &masker);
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
    let masker = crate::masker::SecretMasker::from_raw("");
    let mut projector = EventProjector::new(MODEL, None, &masker);
    let (events, diag) = projector.finish_rpc_error(&JsonRpcError {
        code: -32000,
        message: "Authentication required".into(),
        data: None,
    });
    assert_eq!(events.len(), 1);
    assert_eq!(events[0]["type"], "result");
    assert_eq!(events[0]["subtype"], "error");
    assert_eq!(diag.failure_reason, Some(FailureReason::InvalidCredentials));

    let (_events, rate_diag) = projector.finish_rpc_error(&JsonRpcError {
        code: -32000,
        message: "RESOURCE_EXHAUSTED: quota".into(),
        data: None,
    });
    assert_eq!(
        rate_diag.failure_reason,
        Some(FailureReason::ProviderRateLimited)
    );
}

const QUOTA_NOTICE: &str = "\n⚠ Individual quota reached. Please upgrade your subscription to increase your limits. Resets in 68h12m36s.\n";

fn agent_text(text: &str) -> AcpNotification {
    session_update(json!({
        "sessionUpdate": "agent_message_chunk",
        "content": {"type": "text", "text": text},
    }))
}

#[test]
fn final_quota_notice_finishes_settled_prompts_as_usage_limit() {
    let masker = crate::masker::SecretMasker::from_raw("");
    let mut projector = EventProjector::new(MODEL, None, &masker);
    projector.begin_session(SESSION_ID.into());

    assert!(
        projector
            .project_notification(&agent_text(QUOTA_NOTICE))
            .unwrap()
            .is_empty()
    );
    let flushed = projector.record_prompt_response(&json!({"stopReason": "end_turn"}));
    assert_eq!(flushed.len(), 1);
    assert_eq!(flushed[0]["message"]["content"][0]["text"], QUOTA_NOTICE);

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
    let masker = crate::masker::SecretMasker::from_raw("");
    let finishes_as_usage_limit = |updates: Vec<AcpNotification>| {
        let mut projector = EventProjector::new(MODEL, None, &masker);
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
fn has_non_empty_recovery_prompt_requires_non_blank_prompt() {
    assert!(!has_non_empty_recovery_prompt(None));
    assert!(!has_non_empty_recovery_prompt(Some(&NativeContinuation {
        session_id: Some(SESSION_ID.into()),
        generation_run_id: Some(SESSION_ID.into()),
        recovery_prompt: None,
    })));
    assert!(!has_non_empty_recovery_prompt(Some(&NativeContinuation {
        session_id: Some(SESSION_ID.into()),
        generation_run_id: Some(SESSION_ID.into()),
        recovery_prompt: Some(String::new()),
    })));
    assert!(!has_non_empty_recovery_prompt(Some(&NativeContinuation {
        session_id: Some(SESSION_ID.into()),
        generation_run_id: Some(SESSION_ID.into()),
        recovery_prompt: Some("   \n\t  ".into()),
    })));
    assert!(has_non_empty_recovery_prompt(Some(&NativeContinuation {
        session_id: Some(SESSION_ID.into()),
        generation_run_id: Some(SESSION_ID.into()),
        recovery_prompt: Some("Previous chat messages go here.".into()),
    })));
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
fn tool_policy_always_denies_swarm_and_maps_disallowed_tools() {
    let dir = tempfile::tempdir().unwrap();
    super::write_tool_policy(dir.path(), "").unwrap();
    let policy: serde_json::Value =
        serde_json::from_slice(&fs::read(dir.path().join("hooks.json")).unwrap()).unwrap();
    assert_eq!(
        policy["okou-tool-policy"]["PreToolUse"][0]["matcher"],
        "^(swarm)$"
    );

    super::write_tool_policy(dir.path(), "CronCreate,AskUserQuestion,WebSearch").unwrap();
    let policy: serde_json::Value =
        serde_json::from_slice(&fs::read(dir.path().join("hooks.json")).unwrap()).unwrap();
    assert_eq!(
        policy["okou-tool-policy"]["PreToolUse"][0]["matcher"],
        "^(ask_question|schedule|search_web|swarm)$"
    );
}

#[test]
fn custom_agent_definition_sets_okou_identity_overrides_and_tool_allowlist() {
    let dir = tempfile::tempdir().unwrap();
    super::write_custom_agent(dir.path()).unwrap();
    let content = fs::read_to_string(dir.path().join("agents/okou.md")).unwrap();
    assert!(content.contains("name: okou"));
    assert!(content.contains("mainAgent: true"));
    assert!(content.contains("subagent: false"));
    assert!(content.contains("inheritCustomizations: true"));
    assert!(!content.contains("excludeDefaultComponents"));
    for allowed in [
        "read_file",
        "edit_file",
        "write_file",
        "run_command",
        "manage_task",
        "update_steps",
        "invoke_subagent",
        "define_subagent",
        "manage_subagents",
        "send_message",
    ] {
        assert!(
            content.contains(&format!("- {allowed}")),
            "missing {allowed}"
        );
    }
    for disallowed in [
        "schedule",
        "ask_question",
        "search_web",
        "swarm",
        "run_workflow",
    ] {
        assert!(
            !content.contains(&format!("- {disallowed}")),
            "unexpected tool {disallowed}"
        );
    }
    assert!(content.contains("file://"));
    assert!(content.contains("/artifact"));
    assert!(content.contains("~/.gemini/antigravity-cli/brain/"));
}

#[test]
fn skills_manifest_excludes_antigravity_builtin_skills() {
    let dir = tempfile::tempdir().unwrap();
    super::write_skills_manifest(dir.path()).unwrap();
    let manifest: serde_json::Value =
        serde_json::from_slice(&fs::read(dir.path().join("skills.json")).unwrap()).unwrap();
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

#[test]
fn split_system_prompt_prefers_headings_then_lines_then_utf8_boundaries() {
    assert!(super::split_system_prompt_chunks("", 100).is_empty());

    let headings = "# First\nalpha\n\n# Second\nbeta\n\n# Third\ngamma";
    let chunks = super::split_system_prompt_chunks(headings, 20);
    assert_eq!(
        chunks,
        vec!["# First\nalpha\n", "# Second\nbeta\n", "# Third\ngamma"]
    );

    let long_section = "# Tools\n- rule one\n- rule two\n- rule three";
    let line_chunks = super::split_system_prompt_chunks(long_section, 20);
    assert_eq!(
        line_chunks,
        vec!["# Tools\n- rule one", "- rule two", "- rule three"]
    );

    let utf8_line = "你好世界测试分段规则";
    let utf8_chunks = super::split_system_prompt_chunks(utf8_line, 10);
    assert!(utf8_chunks.iter().all(|c| c.len() <= 10));
    assert_eq!(utf8_chunks.concat(), utf8_line);
}

#[test]
fn system_prompt_rules_chunk_escape_and_prune_stale_files() {
    let dir = tempfile::tempdir().unwrap();
    let big_section = format!("# Big\n{}", "- bullet line for testing\n".repeat(1200));
    let prompt = format!("# Intro\nSee @[file](secret.txt)\n\n{big_section}");

    super::write_system_prompt_rules(dir.path(), &prompt).unwrap();
    let rules_dir = dir.path().join("rules");
    let mut files: Vec<String> = fs::read_dir(&rules_dir)
        .unwrap()
        .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
        .collect();
    files.sort();
    assert!(files.len() >= 2, "expected multi-file split, got {files:?}");
    assert_eq!(files[0], "okou-01.md");
    assert_eq!(files[1], "okou-02.md");

    let mut combined = String::new();
    for file in &files {
        let content = fs::read_to_string(rules_dir.join(file)).unwrap();
        assert!(content.len() <= super::MAX_RULE_FILE_BYTES);
        assert!(content.starts_with("---\ntrigger: always_on\n"));
        assert!(!content.contains("@["));
        combined.push_str(&content);
    }
    assert!(combined.contains("@\\[file](secret.txt)"));

    // A shorter subsequent turn must remove stale higher-numbered chunk files.
    super::write_system_prompt_rules(dir.path(), "# Short\nupdated turn").unwrap();
    let remaining: Vec<String> = fs::read_dir(&rules_dir)
        .unwrap()
        .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
        .collect();
    assert_eq!(remaining, vec!["okou-01.md"]);
    let short_content = fs::read_to_string(rules_dir.join("okou-01.md")).unwrap();
    assert!(short_content.contains("updated turn"));

    // An empty prompt clears all okou-*.md rule files.
    super::write_system_prompt_rules(dir.path(), "   ").unwrap();
    assert_eq!(fs::read_dir(&rules_dir).unwrap().count(), 0);
}
