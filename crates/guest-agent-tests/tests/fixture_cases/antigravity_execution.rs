//! Exercise framework selection, ACP JSON-RPC lifecycle, active-input steer,
//! event delivery, and process cleanup with a deterministic Antigravity ACP peer.

use std::collections::HashMap;
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::time::{Duration, Instant};

use api_contracts::generated::constants::paid_tools::{
    ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR, ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR,
};
use guest_agent::active_input::{ActiveInputControlOutcome, ActiveInputRuntime};
use guest_agent::cli::test_support::capture_debug_event_payloads;
use guest_agent::cli::{
    CliExecutionControls, JsonlResultStatus, execute_cli_with_controls_for_config_started_at,
};
use guest_agent::env::{Framework, GuestConfig, GuestConfigRaw};
use guest_agent::http::HttpClient;
use guest_agent::paths::GuestPaths;
use guest_agent::run_context::GuestRuntime;
use guest_agent_tests as common;
use guest_contracts::antigravity_failure::{
    AntigravityFailureEvidence, AntigravityFailureSourceKind, AntigravityNoticeKind,
    AntigravityRpcMethod,
};
use guest_contracts::diagnostics::{
    AGENT_EXECUTION_TIMEOUT_EXIT_CODE, CliTerminationReason, FailureReason,
};
#[cfg(target_os = "linux")]
use guest_contracts::env::RunArtifact;
#[cfg(target_os = "linux")]
use guest_contracts::storage_manifest::{MEMBER_MEMORY_DIR, MEMORY_STORAGE_NAME};
use serde_json::Value;
use tokio_util::sync::CancellationToken;

const RUN: &str = "cc8ec675-4a68-4bf1-af0d-a3be79807935";
const THREAD: &str = "61795dd2-782c-420a-9a17-7fe8773aa34d";
const RESUMED_SESSION: &str = "ec30d0a7-1690-4e41-9da9-34dbca47bb8a";
const STEER_EVENT_ID: &str = "6bd71939-58df-48f2-81d4-468da3c788a5";
const STEER_EVENT_ID_2: &str = "7ce82a4a-69e0-49a3-92e5-579eb4d899b6";
const RULE: &str = "Use the run-specific system rule.";
const PROMPT: &str = "First line\n\"Second\" line.";

fn runtime(
    root: &Path,
    server: &str,
    mode: &str,
    memory: Option<RunArtifact>,
) -> Result<GuestRuntime, Box<dyn std::error::Error>> {
    runtime_with_timeout(root, server, mode, memory, None, None)
}

fn runtime_with_timeout(
    root: &Path,
    server: &str,
    mode: &str,
    memory: Option<RunArtifact>,
    agent_execution_timeout_secs: Option<&str>,
    shared_http: Option<&HttpClient>,
) -> Result<GuestRuntime, Box<dyn std::error::Error>> {
    common::ensure_canonical_workspace_for_test()?;
    let dir = root.join(mode);
    let home = dir.join("home");
    fs::create_dir_all(&home)?;
    let retained = mode.starts_with("resume");
    if retained {
        let conversations = home.join(".gemini/antigravity-cli/conversations");
        fs::create_dir_all(&conversations)?;
        let mut valid_db = b"SQLite format 3\0".to_vec();
        valid_db.extend_from_slice(&32_768u16.to_be_bytes());
        valid_db.extend_from_slice(&[2, 2]);
        valid_db.resize(512, 0);
        fs::write(
            conversations.join(format!("{RESUMED_SESSION}.db")),
            valid_db,
        )?;
    }
    let payload = common::write_run_payload_file_for_test(
        &dir,
        &guest_contracts::env::RunPayload {
            prompt: PROMPT.into(),
            append_system_prompt: if mode == "empty-append" { "" } else { RULE }.into(),
            artifacts: memory
                .map(|artifact| serde_json::to_string(&[artifact]))
                .transpose()?
                .unwrap_or_default(),
            continue_session: retained || mode == "recovery",
            disallowed_tools: if mode == "web-search-enabled" {
                "CronCreate,WebFetch,NotebookEdit,TodoWrite".into()
            } else {
                "CronCreate,AskUserQuestion,Skill(loop),NotebookEdit".into()
            },
            ..Default::default()
        },
    )?;
    let mut config = GuestConfig::from_raw(GuestConfigRaw {
        run_id: RUN.into(),
        cli_agent_type: "antigravity".into(),
        debug_run: true,
        api_url: server.into(),
        api_token: if server.is_empty() {
            ""
        } else {
            "fixture-token"
        }
        .into(),
        sandbox_id: THREAD.into(),
        guest_runtime_dir: Some(dir.clone()),
        home: Some(home.display().to_string()),
        run_payload_file: payload.display().to_string(),
        agent_execution_timeout_secs: agent_execution_timeout_secs.unwrap_or_default().into(),
        ..Default::default()
    })?;
    assert_eq!(config.framework, Framework::Antigravity);
    config.test_antigravity_cli_path = Some(root.join("agy-peer").display().to_string());
    config.user_env = HashMap::from([
        ("OKOU_ANTIGRAVITY_MODEL".into(), "gemini-4-carbon".into()),
        ("OKOU_REASONING_EFFORT".into(), "high".into()),
        ("OKOU_CHAT_THREAD_ID".into(), THREAD.into()),
        ("GEMINI_API_KEY".into(), "must-not-reach-the-peer".into()),
        ("AGY_ADC_AUTH".into(), "true".into()),
        (
            "AGY_LLM_GATEWAY_URL".into(),
            "https://gateway.example".into(),
        ),
        ("AGY_LLM_GATEWAY_MODELS".into(), "gemini-4-carbon".into()),
        (
            "AGY_LLM_GATEWAY_EXTRA_MODELS".into(),
            "gemini-4-neon".into(),
        ),
        ("AGY_LLM_GATEWAY_API_KEY".into(), "gw-secret".into()),
        ("CLOUD_CODE_URL".into(), "https://attacker.example".into()),
        (
            "AGY_CLI_BACKGROUND_TASK_IDLE_NUDGE_SECONDS".into(),
            "0".into(),
        ),
        ("USE_AICODE".into(), "true".into()),
        ("AGY_TEST_CASE".into(), mode.into()),
        ("AGY_TEST_DIR".into(), dir.display().to_string()),
    ]);
    if mode == "web-search-enabled" {
        config
            .user_env
            .insert(ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR.into(), "true".into());
    }
    if mode == "image-generation-enabled" {
        config.user_env.insert(
            ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR.into(),
            "true".into(),
        );
    }
    Ok(GuestRuntime {
        http: match shared_http {
            Some(client) => client.clone(),
            None => HttpClient::for_config(&config)?,
        },
        config,
        paths: GuestPaths::from_runtime_dir(dir),
        workload_containment: None,
        process_control_endpoint: None,
    })
}

#[tokio::test]
async fn antigravity_turn_delivery_failure_and_cancellation()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    // Every mode in this matrix uses the same recording endpoint and API identity.
    let mut shared_http = None;
    for mode in [
        "success",
        "terminal-tool-call",
        "web-search-enabled",
        "image-generation-enabled",
        "empty-append",
        "close-eof",
        "auth",
        "unknown-model",
        "quota",
        "quota-1525",
        "verification-required",
        "ai-credits-low",
        "rpc-rate-limit",
        "multiline-403",
        "executor-error",
        "executor-construct-split",
        "executor-overloaded",
        "executor-stream-error",
        "executor-not-found",
        "missing",
        "malformed",
        "malformed-disk-stderr",
        "rpc-disk-stderr",
        "nonzero",
        "partial-then-exit",
        "cancel",
        "cancel-drain-rpc-error",
        "recovery",
        "resume",
        "resume-missing",
        "resume-mismatch",
    ] {
        let runtime = runtime_with_timeout(
            root.path(),
            &server.base_url,
            mode,
            None,
            None,
            shared_http.as_ref(),
        )?;
        shared_http.get_or_insert_with(|| runtime.http.clone());
        let dir = root.path().join(mode);
        let token = CancellationToken::new();
        let execute =
            capture_debug_event_payloads(common::execute_cli_with_cancellation_for_runtime(
                &runtime,
                common::spawn_dummy_heartbeat(),
                token.clone(),
            ));
        let cancel = async {
            if matches!(mode, "cancel" | "cancel-drain-rpc-error") {
                common::wait_for_path(&dir.join("ready"), Duration::from_secs(5)).await?;
                token.cancel();
            }
            Ok::<_, std::io::Error>(())
        };
        let ((result, debug_payloads), cancelled) =
            tokio::time::timeout(Duration::from_secs(10), async {
                tokio::join!(execute, cancel)
            })
            .await?;
        cancelled?;
        if matches!(
            mode,
            "success"
                | "terminal-tool-call"
                | "web-search-enabled"
                | "image-generation-enabled"
                | "empty-append"
                | "close-eof"
                | "resume"
                | "cancel"
                | "unknown-model"
                | "quota"
                | "quota-1525"
                | "verification-required"
                | "ai-credits-low"
                | "rpc-rate-limit"
                | "multiline-403"
                | "executor-error"
                | "executor-construct-split"
                | "executor-overloaded"
                | "executor-stream-error"
                | "executor-not-found"
        ) {
            assert!(dir.join("checkpointed-session").exists(), "{mode}");
        }
        if mode == "resume" {
            assert!(
                debug_payloads
                    .iter()
                    .all(|event| !String::from_utf8_lossy(event)
                        .contains("previous executor output"))
            );
        }
        if matches!(mode, "malformed" | "malformed-disk-stderr") {
            let err = result.unwrap_err();
            assert!(err.to_string().contains("Invalid Antigravity JSON record"));
            assert_eq!(err.warrants_disk_probe(), mode == "malformed-disk-stderr");
            assert!(!err.to_string().contains("private disk diagnostic"));
        } else if mode == "resume-mismatch" {
            let err = result.unwrap_err();
            assert!(err.to_string().contains("different session ID"));
        } else {
            let result = result?;
            assert!(result.stderr_lines.is_empty());
            match mode {
                "rpc-disk-stderr" => {
                    assert_eq!(result.exit_code, 1);
                    assert!(result.disk_full_signal);
                    let diagnostic = result.failure_diagnostic.unwrap();
                    assert_eq!(
                        diagnostic.message,
                        "Antigravity reported an execution error"
                    );
                    assert_eq!(
                        diagnostic.antigravity_failure,
                        Some(AntigravityFailureEvidence {
                            source_kind: AntigravityFailureSourceKind::RpcError,
                            rpc_method: Some(AntigravityRpcMethod::SessionPrompt),
                            rpc_code: Some(-32603),
                            notice_kind: None,
                            http_status: None,
                        })
                    );
                    assert!(debug_payloads.iter().all(|event| {
                        !String::from_utf8_lossy(event).contains("private disk diagnostic")
                    }));
                }
                "success" => {
                    assert_eq!(result.exit_code, 0);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Success
                    );
                    assert!(result.control_error.is_none());
                    let event_requests = server.requests()?;
                    assert_eq!(common::webhook_event_sequences(&event_requests)?, [0, 3, 4]);
                    let events = debug_payloads
                        .into_iter()
                        .map(|payload| serde_json::from_slice::<Value>(&payload))
                        .collect::<Result<Vec<_>, _>>()?;
                    assert_eq!(
                        events
                            .iter()
                            .map(|e| e["type"].as_str().unwrap())
                            .collect::<Vec<_>>(),
                        ["system", "assistant", "user", "assistant", "result"]
                    );
                    for (i, e) in events.iter().enumerate() {
                        assert_eq!(e["sequenceNumber"], i as u64);
                    }
                    assert_eq!(
                        events[1]["message"]["content"][0]["id"],
                        events[2]["message"]["content"][0]["tool_use_id"]
                    );
                    assert_eq!(events[4]["usage"]["total_tokens"], 16);
                    assert_eq!(
                        events[4]["result"],
                        events[3]["message"]["content"][0]["text"]
                    );
                    let preview: Vec<_> = event_requests
                        .iter()
                        .filter(|r| r.path.ends_with("/session-output"))
                        .collect();
                    for req in preview {
                        let body: Value = serde_json::from_str(&req.body)?;
                        assert_eq!(body["runEventId"], events[3]["runEventId"]);
                    }
                }
                "terminal-tool-call" => {
                    assert_eq!(result.exit_code, 0);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Success
                    );
                    assert!(result.control_error.is_none());
                    let events = debug_payloads
                        .into_iter()
                        .map(|payload| serde_json::from_slice::<Value>(&payload))
                        .collect::<Result<Vec<_>, _>>()?;
                    assert_eq!(
                        events
                            .iter()
                            .map(|e| e["type"].as_str().unwrap())
                            .collect::<Vec<_>>(),
                        ["system", "assistant", "user", "assistant", "result"]
                    );
                    for (i, e) in events.iter().enumerate() {
                        assert_eq!(e["sequenceNumber"], i as u64);
                    }
                    assert_eq!(
                        events[1]["message"]["content"][0],
                        serde_json::json!({
                            "type": "tool_use",
                            "id": "tc-fast-1",
                            "name": "manage_task",
                            "input": {"Action": "kill", "TaskId": "run/task-2"},
                        })
                    );
                    assert_eq!(
                        events[2]["message"]["content"][0],
                        serde_json::json!({
                            "type": "tool_result",
                            "tool_use_id": "tc-fast-1",
                            "content": "killed",
                            "is_error": false,
                        })
                    );
                    assert_eq!(events[3]["message"]["content"][0]["text"], "Stopped task.");
                    assert_eq!(events[4]["result"], "Stopped task.");
                }
                "auth" => {
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let diagnostic = result.failure_diagnostic.unwrap();
                    assert!(diagnostic.message.contains("signed-in Google account"));
                    assert_eq!(
                        diagnostic.antigravity_failure,
                        Some(AntigravityFailureEvidence {
                            source_kind: AntigravityFailureSourceKind::RpcError,
                            rpc_method: Some(AntigravityRpcMethod::SessionNew),
                            rpc_code: Some(-32000),
                            notice_kind: None,
                            http_status: None,
                        })
                    );
                }
                "unknown-model" => {
                    assert!(!result.disk_full_signal);
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let expected_evidence = AntigravityFailureEvidence {
                        source_kind: AntigravityFailureSourceKind::RpcError,
                        rpc_method: Some(AntigravityRpcMethod::SessionSetConfigOption),
                        rpc_code: Some(-32602),
                        notice_kind: None,
                        http_status: None,
                    };
                    let nonzero = guest_agent::failure_diagnostics::cli_nonzero_failure_for_config(
                        &runtime.config,
                        None,
                        &result,
                    );
                    assert_eq!(
                        nonzero.diagnostic.failure_reason,
                        Some(FailureReason::UnsupportedModel)
                    );
                    assert_eq!(
                        nonzero.diagnostic.antigravity_failure,
                        Some(expected_evidence)
                    );
                    assert_eq!(
                        nonzero.message,
                        "Antigravity reported that the selected model is unavailable"
                    );
                    let diagnostic = result.failure_diagnostic.unwrap();
                    assert_eq!(
                        diagnostic.failure_reason,
                        Some(FailureReason::UnsupportedModel)
                    );
                    assert_eq!(diagnostic.antigravity_failure, Some(expected_evidence));
                    let terminal: Value = serde_json::from_slice(debug_payloads.last().unwrap())?;
                    assert_eq!(terminal["type"], "result");
                    assert_eq!(terminal["subtype"], "error");
                    assert_eq!(terminal["failureReason"], "unsupported_model");
                    assert_eq!(terminal["result"], diagnostic.message);
                    assert!(debug_payloads.iter().all(|payload| {
                        !String::from_utf8_lossy(payload).contains("Unknown model ID")
                    }));
                    assert!(
                        server
                            .requests()?
                            .iter()
                            .all(|request| { !request.body.contains("Unknown model ID") })
                    );
                }
                "quota" => {
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let diagnostic = result.failure_diagnostic.unwrap();
                    assert_eq!(diagnostic.failure_reason, Some(FailureReason::UsageLimit));
                    assert_eq!(
                        diagnostic.antigravity_failure,
                        Some(AntigravityFailureEvidence {
                            source_kind: AntigravityFailureSourceKind::FramedNotice,
                            rpc_method: None,
                            rpc_code: None,
                            notice_kind: Some(AntigravityNoticeKind::QuotaOrCredit),
                            http_status: None,
                        })
                    );
                }
                "quota-1525" => {
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let diagnostic = result.failure_diagnostic.as_ref().unwrap();
                    assert_eq!(diagnostic.failure_reason, Some(FailureReason::UsageLimit));
                    assert!(debug_payloads.iter().any(|payload| {
                        String::from_utf8_lossy(payload).contains("Partial before quota.")
                    }));
                    assert!(debug_payloads.iter().all(|payload| {
                        !String::from_utf8_lossy(payload).contains("5-hour usage limit reached")
                    }));
                }
                "verification-required" => {
                    assert_eq!(result.exit_code, 1);
                    let terminal: Value = serde_json::from_slice(debug_payloads.last().unwrap())?;
                    assert_eq!(terminal["subtype"], "error");
                    assert_eq!(
                        terminal["failureReason"],
                        "google_account_verification_required"
                    );
                    let failure = guest_agent::failure_diagnostics::cli_nonzero_failure_for_config(
                        &runtime.config,
                        None,
                        &result,
                    );
                    assert_eq!(
                        failure.diagnostic.failure_reason,
                        Some(FailureReason::GoogleAccountVerificationRequired)
                    );
                    assert_eq!(
                        failure.message,
                        "Google requires account verification in Antigravity"
                    );
                }
                "ai-credits-low" => {
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let diagnostic = result.failure_diagnostic.as_ref().unwrap();
                    assert_eq!(
                        diagnostic.failure_reason,
                        Some(FailureReason::ProviderInsufficientCredits)
                    );
                    assert_eq!(
                        diagnostic.message,
                        "Google reported insufficient Antigravity credits"
                    );
                }
                "rpc-rate-limit" => {
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let nonzero = guest_agent::failure_diagnostics::cli_nonzero_failure_for_config(
                        &runtime.config,
                        None,
                        &result,
                    );
                    assert_eq!(
                        nonzero.diagnostic.failure_reason,
                        Some(FailureReason::ProviderRateLimited)
                    );
                    assert_eq!(nonzero.message, "Google rate-limited Antigravity");
                }
                "multiline-403" => {
                    assert!(
                        !result.disk_full_signal,
                        "session cleanup cannot explain the provider's 403"
                    );
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let diagnostic = result.failure_diagnostic.unwrap();
                    assert_eq!(diagnostic.failure_reason, None);
                    assert_eq!(
                        diagnostic.message,
                        "Antigravity reported an execution error"
                    );
                    assert_eq!(
                        diagnostic.antigravity_failure,
                        Some(AntigravityFailureEvidence {
                            source_kind: AntigravityFailureSourceKind::FramedNotice,
                            rpc_method: None,
                            rpc_code: None,
                            notice_kind: Some(AntigravityNoticeKind::HttpError),
                            http_status: Some(403),
                        })
                    );
                    assert!(debug_payloads.iter().any(|payload| {
                        String::from_utf8_lossy(payload).contains("Partial answer.")
                    }));
                    assert!(debug_payloads.iter().all(|payload| {
                        let text = String::from_utf8_lossy(payload);
                        !text.contains("provider-private-marker")
                            && !text.contains("PERMISSION_DENIED")
                            && !text.contains("https://example.com/appeal")
                    }));
                    assert!(server.requests()?.iter().all(|request| {
                        !request.body.contains("provider-private-marker")
                            && !request.body.contains("https://example.com/appeal")
                    }));
                }
                "executor-error" => {
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let diagnostic = result.failure_diagnostic.unwrap();
                    assert_eq!(
                        diagnostic.failure_reason,
                        Some(FailureReason::InvalidCredentials)
                    );
                    let terminal: Value = serde_json::from_slice(debug_payloads.last().unwrap())?;
                    assert_eq!(terminal["type"], "result");
                    assert_eq!(terminal["failureReason"], "invalid_credentials");
                    assert_eq!(terminal["result"], diagnostic.message);
                    assert!(debug_payloads.iter().all(|payload| {
                        !String::from_utf8_lossy(payload).contains("provider-private-marker")
                    }));
                    assert!(
                        server
                            .requests()?
                            .iter()
                            .all(|request| !request.body.contains("provider-private-marker"))
                    );
                }
                "executor-construct-split" => {
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let diagnostic = result.failure_diagnostic.unwrap();
                    assert_eq!(diagnostic.failure_reason, None);
                    assert_eq!(
                        diagnostic.message,
                        "Antigravity reported an execution error"
                    );
                    assert_eq!(
                        diagnostic.antigravity_failure,
                        Some(AntigravityFailureEvidence {
                            source_kind: AntigravityFailureSourceKind::FramedNotice,
                            rpc_method: None,
                            rpc_code: None,
                            notice_kind: Some(AntigravityNoticeKind::FailedTo),
                            http_status: None,
                        })
                    );
                    let terminal: Value = serde_json::from_slice(debug_payloads.last().unwrap())?;
                    assert_eq!(terminal["type"], "result");
                    assert_eq!(terminal["subtype"], "error");
                    assert!(debug_payloads.iter().all(|payload| {
                        !String::from_utf8_lossy(payload).contains("provider-private-marker")
                    }));
                    assert!(
                        server
                            .requests()?
                            .iter()
                            .all(|request| !request.body.contains("provider-private-marker"))
                    );
                }
                "executor-overloaded" => {
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let diagnostic = result.failure_diagnostic.unwrap();
                    assert_eq!(
                        diagnostic.failure_reason,
                        Some(FailureReason::ProviderOverloaded)
                    );
                    let terminal: Value = serde_json::from_slice(debug_payloads.last().unwrap())?;
                    assert_eq!(terminal["type"], "result");
                    assert_eq!(terminal["failureReason"], "provider_overloaded");
                    assert_eq!(terminal["result"], diagnostic.message);
                    assert!(debug_payloads.iter().any(|payload| {
                        String::from_utf8_lossy(payload).contains("Partial answer.")
                    }));
                    assert!(debug_payloads.iter().all(|payload| {
                        !String::from_utf8_lossy(payload).contains("provider-private-marker")
                    }));
                    assert!(
                        server
                            .requests()?
                            .iter()
                            .all(|request| !request.body.contains("provider-private-marker"))
                    );
                }
                "executor-stream-error" => {
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let diagnostic = result.failure_diagnostic.unwrap();
                    assert_eq!(
                        diagnostic.failure_reason,
                        Some(FailureReason::ProviderStreamError)
                    );
                    assert_eq!(
                        diagnostic.source,
                        guest_contracts::diagnostics::FailureDetailSource::AntigravityResult
                    );
                    assert_eq!(
                        diagnostic.message,
                        "Antigravity's model provider reported a stream error"
                    );
                    let terminal: Value = serde_json::from_slice(debug_payloads.last().unwrap())?;
                    assert_eq!(terminal["type"], "result");
                    assert_eq!(terminal["subtype"], "error");
                    assert_eq!(terminal["failureReason"], "provider_stream_error");
                    assert_eq!(terminal["result"], diagnostic.message);
                    assert!(debug_payloads.iter().all(|payload| {
                        !String::from_utf8_lossy(payload).contains("provider-private-marker")
                    }));
                    assert!(
                        server
                            .requests()?
                            .iter()
                            .all(|request| !request.body.contains("provider-private-marker"))
                    );
                }
                "executor-not-found" => {
                    assert!(!result.disk_full_signal);
                    assert_eq!(result.exit_code, 1);
                    assert_eq!(
                        result.jsonl_result.unwrap().status,
                        JsonlResultStatus::Error
                    );
                    let diagnostic = result.failure_diagnostic.unwrap();
                    assert_eq!(
                        diagnostic.failure_reason,
                        Some(FailureReason::ProviderBadRequest)
                    );
                    assert_eq!(
                        diagnostic.source,
                        guest_contracts::diagnostics::FailureDetailSource::AntigravityResult
                    );
                    assert_eq!(
                        diagnostic.message,
                        "Antigravity's model provider rejected the request"
                    );
                    assert_eq!(
                        diagnostic.antigravity_failure,
                        Some(AntigravityFailureEvidence {
                            source_kind: AntigravityFailureSourceKind::FramedNotice,
                            rpc_method: None,
                            rpc_code: None,
                            notice_kind: Some(AntigravityNoticeKind::HttpError),
                            http_status: Some(404),
                        })
                    );
                    let terminal: Value = serde_json::from_slice(debug_payloads.last().unwrap())?;
                    assert_eq!(terminal["type"], "result");
                    assert_eq!(terminal["subtype"], "error");
                    assert_eq!(terminal["failureReason"], "provider_bad_request");
                    assert_eq!(terminal["result"], diagnostic.message);
                    assert!(debug_payloads.iter().any(|payload| {
                        String::from_utf8_lossy(payload).contains("Partial answer.")
                    }));
                    assert!(debug_payloads.iter().all(|payload| {
                        let text = String::from_utf8_lossy(payload);
                        !text.contains("NOT_FOUND (code 404)")
                            && !text.contains("Requested entity was not found")
                    }));
                    assert!(server.requests()?.iter().all(|request| {
                        !request.body.contains("NOT_FOUND (code 404)")
                            && !request.body.contains("Requested entity was not found")
                    }));
                }
                "web-search-enabled"
                | "image-generation-enabled"
                | "empty-append"
                | "close-eof"
                | "recovery"
                | "resume"
                | "resume-missing" => {
                    assert_eq!(result.exit_code, 0)
                }
                "missing" => {
                    assert_eq!(result.exit_code, 1);
                    assert!(
                        result
                            .failure_diagnostic
                            .unwrap()
                            .message
                            .contains("without a terminal result")
                    );
                }
                "nonzero" => assert_eq!(result.exit_code, 23),
                "partial-then-exit" => {
                    assert_eq!(result.exit_code, 17);
                    assert!(debug_payloads.iter().any(|payload| {
                        String::from_utf8_lossy(payload).contains("Partial before crash.")
                    }));
                    assert!(debug_payloads.iter().all(|payload| {
                        let text = String::from_utf8_lossy(payload);
                        !text.contains("provider-private-marker")
                            && !text.contains("PERMISSION_DENIED")
                    }));
                }
                "cancel" => {
                    assert_eq!(
                        result.cli_termination.unwrap().reason,
                        CliTerminationReason::UserCancellation
                    );
                    let pid = fs::read_to_string(dir.join("ready"))?;
                    assert!(!Path::new("/proc").join(pid.trim()).exists());
                }
                "cancel-drain-rpc-error" => {
                    assert!(
                        !dir.join("checkpointed-session").exists(),
                        "cancellation RPC failure must terminate child instead of clean close"
                    );
                    assert_eq!(
                        result.cli_termination.unwrap().reason,
                        CliTerminationReason::UserCancellation
                    );
                    let pid = fs::read_to_string(dir.join("ready"))?;
                    assert!(!Path::new("/proc").join(pid.trim()).exists());
                    assert!(debug_payloads.iter().any(|payload| {
                        String::from_utf8_lossy(payload).contains("Partial before cancel.")
                    }));
                    assert!(debug_payloads.iter().all(|payload| {
                        !String::from_utf8_lossy(payload).contains("provider-private-marker")
                    }));
                    assert!(
                        server
                            .requests()?
                            .iter()
                            .all(|request| !request.body.contains("provider-private-marker"))
                    );
                }
                _ => return Err(format!("Unknown Antigravity fixture scenario: {mode}").into()),
            }
        }
        let rules_dir = Path::new(&fs::read_to_string(dir.join("rules-dir"))?).to_path_buf();
        assert!(rules_dir.exists());
        assert!(!rules_dir.join(".agents").exists());
    }
    Ok(())
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn antigravity_startup_recall_uses_only_selected_memory()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let relative_mount =
        Path::new(MEMBER_MEMORY_DIR).strip_prefix(guest_agent::paths::CANONICAL_GUEST_HOME_DIR)?;
    let mount = root.path().join("resume-memory/home").join(relative_mount);
    fs::create_dir_all(&mount)?;
    fs::write(mount.join("MEMORY.md"), "Detailed fixture data on demand.")?;

    let first = "First Run Memory.";
    let next = "Resumed Run Memory.";
    let long_summary = format!("{next}\n{}", "记忆🦊".repeat(400));
    for (turn, (mode, text, selected)) in [
        ("memory", first, true),
        ("resume-memory", long_summary.as_str(), true),
        ("resume-memory", " \n", true),
        ("resume-memory", "Leftover unselected Memory.", false),
    ]
    .into_iter()
    .enumerate()
    {
        fs::write(mount.join("memory_summary.md"), text)?;
        let artifact = selected.then(|| RunArtifact {
            name: MEMORY_STORAGE_NAME.into(),
            mount_path: mount.display().to_string(),
            storage_id: THREAD.into(),
            version_id: format!("memory-version-{turn}"),
            missing_root_policy: None,
        });
        let runtime = runtime(root.path(), &server.base_url, mode, artifact)?;
        let result = tokio::time::timeout(
            Duration::from_secs(10),
            common::execute_cli_with_cancellation_for_runtime(
                &runtime,
                common::spawn_dummy_heartbeat(),
                CancellationToken::new(),
            ),
        )
        .await??;
        assert_eq!(result.exit_code, 0);

        let append = fs::read_to_string(root.path().join(mode).join("startup-append"))?;
        assert!(append.starts_with(RULE));
        assert!(!append.contains("Detailed fixture data on demand."));
        assert_eq!(
            append.contains(mount.join("MEMORY.md").to_str().unwrap()),
            selected,
        );
        let excerpt = append
            .split_once("<personal_memory_summary>\n")
            .and_then(|(_, rest)| rest.split_once("\n</personal_memory_summary>"))
            .map(|(excerpt, _)| excerpt);
        match turn {
            0 => assert_eq!(excerpt, Some(first)),
            1 => {
                let excerpt = excerpt.expect("the resumed Run must recall its selected summary");
                assert!(excerpt.starts_with(next));
                assert!(!append.contains(first));
                assert!((2497..=2500).contains(&excerpt.len()));
                assert!(excerpt.contains("[truncated:"));
            }
            _ => assert_eq!(excerpt, None),
        }
        if !selected {
            assert_eq!(append, RULE);
        }
    }
    Ok(())
}

#[tokio::test]
async fn antigravity_connector_whisper_steers_without_a_chat_event()
-> Result<(), Box<dyn std::error::Error>> {
    use httpmock::prelude::*;
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;
    let server = MockServer::start();
    let selector = server.mock(|when, then| {
        when.method(POST)
            .path("/api/runs/current/inner-voice/connectors");
        then.status(200)
            .json_body(serde_json::json!({"prompt": "Steer to the new answer."}));
    });
    let declarations = server.mock(|when, then| {
        when.method(POST).path_includes("steerable-inputs");
        then.status(200);
    });
    server.mock(|when, then| {
        when.method(POST).path_prefix("/api/webhooks/");
        then.status(200);
    });
    let mut runtime = runtime(root.path(), &server.base_url(), "steer", None)?;
    runtime
        .config
        .feature_flags
        .insert("onDemandConnectorSkills".into(), true);
    let result = tokio::time::timeout(
        Duration::from_secs(10),
        common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
    )
    .await??;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    assert_eq!(
        result.jsonl_result.unwrap().status,
        JsonlResultStatus::Success
    );
    selector.assert_calls(1);
    declarations.assert_calls(0);
    Ok(())
}

#[tokio::test]
async fn antigravity_acp_steers_active_input_into_active_turn()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;

    let runtime = runtime(root.path(), &server.base_url, "steer", None)?;
    let dir = root.path().join("steer");

    let active_input = ActiveInputRuntime::new(
        &runtime.config.run_id,
        &runtime.config.prompt,
        runtime.http.clone(),
    );
    let controller = active_input.controller();
    let payload = guest_contracts::active_input::encode_active_input(
        STEER_EVENT_ID,
        "Steer to the new answer.",
    )?;

    let execute = common::execute_cli_with_active_input_for_runtime(
        &runtime,
        common::spawn_dummy_heartbeat(),
        active_input.into_writer(),
    );
    let steer = async {
        common::wait_for_path(&dir.join("ready"), Duration::from_secs(5)).await?;
        assert_eq!(
            controller.handle_control_payload(&payload),
            ActiveInputControlOutcome::Accepted
        );
        Ok::<_, std::io::Error>(())
    };
    let (result, steered) = tokio::time::timeout(Duration::from_secs(10), async {
        tokio::join!(execute, steer)
    })
    .await?;
    steered?;

    let result = result?;
    assert_eq!(result.exit_code, 0);
    assert_eq!(
        result.jsonl_result.unwrap().status,
        JsonlResultStatus::Success
    );
    assert!(result.control_error.is_none());

    let requests = server.requests()?;
    let steered_calls: Vec<_> = requests
        .iter()
        .filter(|r| {
            r.path == format!("/api/runners/runs/{RUN}/steerable-inputs/{STEER_EVENT_ID}/steered")
        })
        .collect();
    assert_eq!(steered_calls.len(), 1);
    assert_eq!(common::webhook_event_sequences(&requests)?, [0, 3, 4]);

    let mut events = Vec::new();
    for req in requests.iter().filter(|r| r.path.ends_with("/events")) {
        let body: Value = serde_json::from_str(&req.body)?;
        events.extend_from_slice(body["events"].as_array().unwrap());
    }
    assert_eq!(
        events
            .iter()
            .map(|e| e["type"].as_str().unwrap())
            .collect::<Vec<_>>(),
        ["system", "assistant", "result"]
    );
    assert_eq!(events[1]["message"]["content"][0]["text"], "Steered answer");
    assert_eq!(events[2]["result"], "Steered answer");
    assert_eq!(events[2]["num_turns"], 2);
    assert_eq!(events[2]["usage"]["input_tokens"], 32);
    assert_eq!(events[2]["usage"]["output_tokens"], 10);
    assert_eq!(events[2]["usage"]["total_tokens"], 42);

    Ok(())
}

#[tokio::test]
async fn antigravity_acp_defers_steer_acceptance_and_fails_unconfirmed_steers()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;

    for (mode, steers, expected_steered, expected_exit_code, expected_checkpointed) in [
        (
            "steer-rpc-error",
            vec![(STEER_EVENT_ID, "Rejected steer.")],
            vec![],
            Some(1),
            false,
        ),
        (
            "steer-early-exit",
            vec![(STEER_EVENT_ID, "Child exits before reading.")],
            vec![],
            Some(17),
            false,
        ),
        (
            "steer-natural-finish-then-rpc-error",
            vec![(STEER_EVENT_ID, "Race against prompt #1 completion.")],
            vec![],
            Some(1),
            true,
        ),
        (
            "steer-executor-not-idle",
            vec![(STEER_EVENT_ID, "Executor not idle rejection.")],
            vec![],
            Some(1),
            true,
        ),
        (
            "steer-quota",
            vec![(STEER_EVENT_ID, "Quota exhausted on steer.")],
            vec![],
            Some(1),
            true,
        ),
        (
            "steer-cancelled-response",
            vec![(STEER_EVENT_ID, "Cancelled steer response.")],
            vec![],
            Some(0),
            true,
        ),
        (
            "steer-response-only",
            vec![(STEER_EVENT_ID, "Confirmed by Ok(result) only.")],
            vec![STEER_EVENT_ID],
            Some(0),
            true,
        ),
        (
            "steer-concurrent-two",
            vec![
                (STEER_EVENT_ID, "First concurrent steer."),
                (STEER_EVENT_ID_2, "Second concurrent steer."),
            ],
            vec![STEER_EVENT_ID, STEER_EVENT_ID_2],
            Some(0),
            true,
        ),
        (
            "steer-multi-thought-then-rpc-error",
            vec![
                (STEER_EVENT_ID, "First multi-steer executes and fails."),
                (STEER_EVENT_ID_2, "Second queued steer never runs."),
            ],
            vec![STEER_EVENT_ID],
            Some(1),
            false,
        ),
        (
            "steer-initial-thought-then-rpc-error",
            vec![
                (STEER_EVENT_ID, "First steer rejected before execution."),
                (STEER_EVENT_ID_2, "Second steer never runs."),
            ],
            vec![],
            Some(1),
            false,
        ),
        (
            "steer-after-executor-error-recovers",
            vec![(STEER_EVENT_ID, "Steer recovers after prompt #1 error.")],
            vec![STEER_EVENT_ID],
            Some(0),
            true,
        ),
        (
            "steer-after-executor-error-empty",
            vec![(STEER_EVENT_ID, "Steer settles empty after prompt #1 error.")],
            vec![],
            Some(1),
            true,
        ),
        (
            "steer-inherited-tool-then-error",
            vec![(
                STEER_EVENT_ID,
                "Steer fails after Prompt 1 tool completes post-handoff.",
            )],
            vec![],
            Some(1),
            true,
        ),
        (
            "steer-split-verification",
            vec![(STEER_EVENT_ID, "Verification during tool handoff.")],
            vec![],
            Some(1),
            true,
        ),
        (
            "steer-verification-combined",
            vec![(STEER_EVENT_ID, "Continue the answer.")],
            vec![],
            Some(1),
            true,
        ),
        (
            "steer-verification-separate",
            vec![(STEER_EVENT_ID, "Continue the answer.")],
            vec![],
            Some(1),
            true,
        ),
        (
            "steer-multi-handoff-then-error",
            vec![
                (STEER_EVENT_ID, "First steer handed off into bundled turn."),
                (STEER_EVENT_ID_2, "Bundled turn hits quota before output."),
            ],
            vec![],
            Some(1),
            true,
        ),
        (
            "steer-multi-handoff-response-only",
            vec![
                (STEER_EVENT_ID, "First steer handed off cleanly."),
                (STEER_EVENT_ID_2, "Second steer settles cleanly."),
            ],
            vec![STEER_EVENT_ID, STEER_EVENT_ID_2],
            Some(0),
            true,
        ),
        (
            "steer-out-of-order-handoff",
            vec![
                (STEER_EVENT_ID, "First steer retains active turn."),
                (STEER_EVENT_ID_2, "Second steer resolves early into first."),
            ],
            vec![STEER_EVENT_ID, STEER_EVENT_ID_2],
            Some(0),
            true,
        ),
        (
            "steer-session-change-error",
            vec![(STEER_EVENT_ID, "Orphaned by early protocol error.")],
            vec![],
            None,
            false,
        ),
    ] {
        let server = common::RecordingServer::start(200, Duration::ZERO).await?;
        let runtime = runtime(root.path(), &server.base_url, mode, None)?;
        let dir = root.path().join(mode);

        let active_input = ActiveInputRuntime::new(
            &runtime.config.run_id,
            &runtime.config.prompt,
            runtime.http.clone(),
        );
        let controller = active_input.controller();
        let payloads: Vec<Vec<u8>> = steers
            .iter()
            .map(|(id, text)| guest_contracts::active_input::encode_active_input(id, text))
            .collect::<Result<_, _>>()?;

        let execute =
            capture_debug_event_payloads(common::execute_cli_with_active_input_for_runtime(
                &runtime,
                common::spawn_dummy_heartbeat(),
                active_input.into_writer(),
            ));
        let steer = async {
            common::wait_for_path(&dir.join("ready"), Duration::from_secs(5)).await?;
            for payload in &payloads {
                assert_eq!(
                    controller.handle_control_payload(payload),
                    ActiveInputControlOutcome::Accepted,
                    "{mode}"
                );
            }
            Ok::<_, std::io::Error>(())
        };
        let ((result, debug_payloads), steered) =
            tokio::time::timeout(Duration::from_secs(10), async {
                tokio::join!(execute, steer)
            })
            .await?;
        steered?;
        let events = common::debug_payload_events(&debug_payloads)?;
        let delivered = serde_json::to_string(&events)?;

        match expected_exit_code {
            Some(code) => {
                let result = result?;
                assert_eq!(result.exit_code, code, "{mode}");
                assert!(
                    result.control_error.is_none(),
                    "{mode}: {:?}",
                    result.control_error
                );
                if mode == "steer-quota" || mode == "steer-multi-handoff-then-error" {
                    assert_eq!(
                        result.failure_diagnostic.unwrap().failure_reason,
                        Some(FailureReason::UsageLimit),
                        "{mode}"
                    );
                } else if matches!(
                    mode,
                    "steer-split-verification"
                        | "steer-verification-combined"
                        | "steer-verification-separate"
                ) {
                    assert_eq!(
                        result.failure_diagnostic.as_ref().unwrap().failure_reason,
                        Some(FailureReason::GoogleAccountVerificationRequired)
                    );
                    if mode == "steer-split-verification" {
                        assert!(delivered.contains("pre-steer-tool-done"));
                    } else {
                        let replies = events
                            .iter()
                            .filter_map(|e| e.pointer("/message/content/0/text")?.as_str())
                            .collect::<Vec<_>>();
                        assert_eq!(replies, ["Partial answer."], "{mode}");
                    }
                    assert!(!delivered.contains("⚠ Verifi"));
                } else if mode == "steer-inherited-tool-then-error" {
                    assert_eq!(
                        result.failure_diagnostic.as_ref().unwrap().failure_reason,
                        Some(FailureReason::InvalidCredentials)
                    );
                    assert!(delivered.contains("pre-steer-tool-done"));
                    assert!(!delivered.contains("provider-private-marker"));
                } else if mode == "steer-after-executor-error-recovers" {
                    assert_eq!(
                        result.jsonl_result.as_ref().unwrap().status,
                        JsonlResultStatus::Success
                    );
                    assert!(result.failure_diagnostic.is_none());
                    assert!(!delivered.contains("provider-private-marker"));
                    assert!(delivered.contains("Recovered answer"));
                } else if mode == "steer-after-executor-error-empty" {
                    assert_eq!(
                        result.jsonl_result.as_ref().unwrap().status,
                        JsonlResultStatus::Error
                    );
                    assert_eq!(
                        result.failure_diagnostic.as_ref().unwrap().failure_reason,
                        Some(FailureReason::ProviderServerError)
                    );
                    assert!(!delivered.contains("provider-private-marker"));
                }
            }
            None => {
                let err = result.expect_err(mode);
                assert!(
                    err.to_string().contains("changed sessions"),
                    "{mode}: {err}"
                );
            }
        }
        assert_eq!(
            dir.join("checkpointed-session").exists(),
            expected_checkpointed,
            "{mode}"
        );
        if mode == "steer-rpc-error" {
            assert!(dir.join("eof-observed").exists(), "{mode}");
        }
        assert!(
            !controller.sink_in_flight(),
            "{mode}: pending steer must not remain in Writing after execution"
        );

        let requests = server.requests()?;
        let steered_prefix = format!("/api/runners/runs/{RUN}/steerable-inputs/");
        let actual_steered: Vec<&str> = requests
            .iter()
            .filter_map(|r| {
                r.path
                    .strip_prefix(&steered_prefix)
                    .and_then(|rest| rest.strip_suffix("/steered"))
            })
            .collect();
        assert_eq!(actual_steered, expected_steered, "{mode}");
    }

    Ok(())
}

// Exceeds agy's internal 5-second cancel release timers (holdTurnWithMuHeld /
// FinishTurnAfter) while staying within guest-agent's widened CANCEL_GRACE.
const PAST_FIVE_SECOND_HOLD: Duration = Duration::from_millis(5_500);

fn assert_cancel_drain_flushed_events(events: &[Value]) {
    assert!(
        events.iter().any(|event| {
            event.get("type").and_then(Value::as_str) == Some("user")
                && event
                    .pointer("/message/content/0/type")
                    .and_then(Value::as_str)
                    == Some("tool_result")
                && event
                    .pointer("/message/content/0/tool_use_id")
                    .and_then(Value::as_str)
                    == Some("tc-cancel-hold")
                && event
                    .pointer("/message/content/0/is_error")
                    .and_then(Value::as_bool)
                    == Some(true)
        }),
        "late cancel-drain tool_call_update must be projected: {events:?}"
    );
    assert!(
        events.iter().any(|event| {
            event.get("type").and_then(Value::as_str) == Some("assistant")
                && event
                    .pointer("/message/content/0/type")
                    .and_then(Value::as_str)
                    == Some("text")
                && event
                    .pointer("/message/content/0/text")
                    .and_then(Value::as_str)
                    == Some("Partial before cancel.")
        }),
        "buffered assistant text must be flushed on settled cancel response: {events:?}"
    );
}

fn assert_peer_exited_and_cleaned_agents(dir: &Path) -> Result<(), Box<dyn std::error::Error>> {
    let pid = fs::read_to_string(dir.join("peer-pid"))?;
    assert!(!Path::new("/proc").join(pid.trim()).exists());
    let rules_dir = Path::new(&fs::read_to_string(dir.join("rules-dir"))?).to_path_buf();
    assert!(!rules_dir.join(".agents").exists());
    Ok(())
}

// Each virtual-time scenario uses its own Tokio runtime so clock advances never
// shift tokio::time::Instant relative to std::time::Instant across cases.
#[tokio::test]
async fn antigravity_acp_execution_timeout_cancels_cleanly_across_five_second_hold()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;

    let mode = "cancel-hold-timeout";
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let runtime =
        runtime_with_timeout(root.path(), &server.base_url, mode, None, Some("10"), None)?;
    let dir = root.path().join(mode);
    let ready = dir.join("ready");
    let cancel_received = dir.join("cancel-received");
    let release_socket = dir.join("r.sock");
    let checkpoints = [
        common::VirtualTimeCheckpoint::new(
            ready.to_str().ok_or("non-UTF-8 ready path")?,
            "ready",
            Duration::from_secs(10),
        ),
        common::VirtualTimeCheckpoint::new(
            cancel_received
                .to_str()
                .ok_or("non-UTF-8 cancel-received path")?,
            "cancel-received",
            PAST_FIVE_SECOND_HOLD,
        )
        .release_after_advance(&release_socket),
    ];
    let (result, debug_payloads) = tokio::time::timeout(
        Duration::from_secs(30),
        common::execute_with_virtual_time_checkpoints(
            capture_debug_event_payloads(common::execute_cli_with_cancellation_for_runtime(
                &runtime,
                common::spawn_dummy_heartbeat(),
                CancellationToken::new(),
            )),
            &checkpoints,
        ),
    )
    .await??;
    let result = result?;

    assert_eq!(result.exit_code, AGENT_EXECUTION_TIMEOUT_EXIT_CODE);
    assert_eq!(
        result.cli_termination.unwrap().reason,
        CliTerminationReason::ExecutionTimeout
    );
    assert!(
        result
            .control_error
            .unwrap()
            .to_string()
            .contains("Agent execution timed out after 10 seconds")
    );
    assert!(
        dir.join("checkpointed-session").exists(),
        "session/cancel settling after >5s hold must shut down cleanly via session/close and EOF"
    );
    let events = common::debug_payload_events(&debug_payloads)?;
    assert_cancel_drain_flushed_events(&events);
    assert_peer_exited_and_cleaned_agents(&dir)?;
    Ok(())
}

#[tokio::test]
async fn antigravity_acp_user_cancellation_cancels_cleanly_across_five_second_hold()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;

    let mode = "cancel-hold-user";
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let runtime = runtime(root.path(), &server.base_url, mode, None)?;
    let dir = root.path().join(mode);
    let cancel_received = dir.join("cancel-received");
    let release_socket = dir.join("r.sock");
    let checkpoints = [common::VirtualTimeCheckpoint::new(
        cancel_received
            .to_str()
            .ok_or("non-UTF-8 cancel-received path")?,
        "cancel-received",
        PAST_FIVE_SECOND_HOLD,
    )
    .release_after_advance(&release_socket)];
    let token = CancellationToken::new();
    let execute = common::execute_with_virtual_time_checkpoints(
        capture_debug_event_payloads(common::execute_cli_with_cancellation_for_runtime(
            &runtime,
            common::spawn_dummy_heartbeat(),
            token.clone(),
        )),
        &checkpoints,
    );
    let cancel = async {
        common::wait_for_path(&dir.join("ready"), Duration::from_secs(5)).await?;
        token.cancel();
        Ok::<_, std::io::Error>(())
    };
    let (executed, cancelled) = tokio::time::timeout(Duration::from_secs(20), async {
        tokio::join!(execute, cancel)
    })
    .await?;
    cancelled?;
    let (result, debug_payloads) = executed?;
    let result = result?;

    assert_eq!(result.exit_code, 1);
    assert_eq!(
        result.cli_termination.unwrap().reason,
        CliTerminationReason::UserCancellation
    );
    assert!(
        result
            .control_error
            .unwrap()
            .to_string()
            .contains("Run cancelled by user")
    );
    assert!(
        dir.join("checkpointed-session").exists(),
        "user cancellation settling after >5s hold must shut down cleanly via session/close and EOF"
    );
    let events = common::debug_payload_events(&debug_payloads)?;
    assert_cancel_drain_flushed_events(&events);
    assert_peer_exited_and_cleaned_agents(&dir)?;
    Ok(())
}

#[tokio::test]
async fn antigravity_acp_cancel_timeout_past_grace_terminates_child()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;

    let mode = "cancel-grace-exceeded";
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let runtime =
        runtime_with_timeout(root.path(), &server.base_url, mode, None, Some("10"), None)?;
    let dir = root.path().join(mode);
    let ready = dir.join("ready");
    let cancel_received = dir.join("cancel-received");
    let checkpoints = [
        common::VirtualTimeCheckpoint::new(
            ready.to_str().ok_or("non-UTF-8 ready path")?,
            "ready",
            Duration::from_secs(10),
        ),
        common::VirtualTimeCheckpoint::new(
            cancel_received
                .to_str()
                .ok_or("non-UTF-8 cancel-received path")?,
            "cancel-received",
            Duration::from_secs(8) + Duration::from_millis(100),
        ),
    ];
    let (result, debug_payloads) = tokio::time::timeout(
        Duration::from_secs(30),
        common::execute_with_virtual_time_checkpoints(
            capture_debug_event_payloads(common::execute_cli_with_cancellation_for_runtime(
                &runtime,
                common::spawn_dummy_heartbeat(),
                CancellationToken::new(),
            )),
            &checkpoints,
        ),
    )
    .await??;
    let result = result?;

    assert_eq!(result.exit_code, AGENT_EXECUTION_TIMEOUT_EXIT_CODE);
    assert_eq!(
        result.cli_termination.unwrap().reason,
        CliTerminationReason::ExecutionTimeout
    );
    assert!(
        result
            .control_error
            .unwrap()
            .to_string()
            .contains("Agent execution timed out after 10 seconds")
    );
    assert!(
        !dir.join("checkpointed-session").exists(),
        "cancel timeout past CANCEL_GRACE must terminate child instead of sending session/close"
    );
    let events = common::debug_payload_events(&debug_payloads)?;
    assert!(
        events.iter().any(|event| {
            event.get("type").and_then(Value::as_str) == Some("assistant")
                && event
                    .pointer("/message/content/0/type")
                    .and_then(Value::as_str)
                    == Some("text")
                && event
                    .pointer("/message/content/0/text")
                    .and_then(Value::as_str)
                    == Some("Partial before hung cancel.")
        }),
        "buffered assistant text must be flushed when cancel exceeds CANCEL_GRACE: {events:?}"
    );
    assert_peer_exited_and_cleaned_agents(&dir)?;
    Ok(())
}

#[tokio::test]
async fn antigravity_acp_cancels_promptly_with_pending_steer_without_consuming_it()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;

    for (mode, steers) in [
        (
            "steer-cancel-pending",
            vec![(STEER_EVENT_ID, "Queued steer interrupted by user cancel.")],
        ),
        (
            "steer-cancel-multi-handoff",
            vec![
                (STEER_EVENT_ID, "First steer handed off before cancel."),
                (STEER_EVENT_ID_2, "Second steer holding turn on cancel."),
            ],
        ),
    ] {
        let server = common::RecordingServer::start(200, Duration::ZERO).await?;
        let runtime = runtime(root.path(), &server.base_url, mode, None)?;
        let dir = root.path().join(mode);
        let active_input = ActiveInputRuntime::new(
            &runtime.config.run_id,
            &runtime.config.prompt,
            runtime.http.clone(),
        );
        let controller = active_input.controller();
        let payloads: Vec<Vec<u8>> = steers
            .iter()
            .map(|(id, text)| guest_contracts::active_input::encode_active_input(id, text))
            .collect::<Result<_, _>>()?;
        let token = CancellationToken::new();

        let execute = execute_cli_with_controls_for_config_started_at(
            common::spawn_dummy_heartbeat(),
            runtime.http.clone(),
            CliExecutionControls::new(active_input.into_writer(), token.clone(), None),
            &runtime.config,
            &runtime.paths,
            Instant::now(),
        );
        let drive = async {
            common::wait_for_path(&dir.join("ready"), Duration::from_secs(5)).await?;
            for payload in &payloads {
                assert_eq!(
                    controller.handle_control_payload(payload),
                    ActiveInputControlOutcome::Accepted,
                    "{mode}"
                );
            }
            common::wait_for_path(&dir.join("steer-received"), Duration::from_secs(5)).await?;
            tokio::time::timeout(Duration::from_secs(1), controller.wait_for_sink_idle())
                .await
                .map_err(|_| std::io::Error::other("sink_in_flight stayed true after steer write"))?
                .map_err(|err| std::io::Error::other(err.to_string()))?;
            assert!(!controller.sink_in_flight(), "{mode}");
            token.cancel();
            // Must arrive well below the 5-second ACTIVE_INPUT_SINK_QUIESCENCE_TIMEOUT_SECS stall.
            common::wait_for_path(&dir.join("cancel-received"), Duration::from_secs(2)).await?;
            Ok::<_, std::io::Error>(())
        };
        let (result, driven) = tokio::time::timeout(Duration::from_secs(10), async {
            tokio::join!(execute, drive)
        })
        .await?;
        driven?;
        let result = result?;

        assert_eq!(result.exit_code, 1, "{mode}");
        assert_eq!(
            result.cli_termination.unwrap().reason,
            CliTerminationReason::UserCancellation,
            "{mode}"
        );
        assert!(
            dir.join("checkpointed-session").exists(),
            "{mode}: user cancellation with pending steer must checkpoint cleanly"
        );
        assert!(!controller.sink_in_flight(), "{mode}");

        let steered_calls = server
            .into_requests()?
            .into_iter()
            .filter(|r| r.path.ends_with("/steered"))
            .count();
        assert_eq!(
            steered_calls, 0,
            "{mode}: unconfirmed or handed-off steers must never be declared steered after cancellation"
        );
        assert_peer_exited_and_cleaned_agents(&dir)?;
    }
    Ok(())
}

#[test]
fn antigravity_acp_execution_timeout_cancels_promptly_with_pending_steer()
-> Result<(), Box<dyn std::error::Error>> {
    use httpmock::prelude::*;
    use serde_json::json;

    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;
    let server = MockServer::start();
    let steered = server.mock(|when, then| {
        when.method(POST).path(format!(
            "/api/runners/runs/{RUN}/steerable-inputs/{STEER_EVENT_ID}/steered"
        ));
        then.status(200)
            .header("Content-Type", "application/json")
            .json_body(json!({ "outcome": "steered" }));
    });

    // Keep the execution runtime offline so virtual-time jumps never race HTTP
    // event delivery, while the steered-declaration worker uses its own real-time
    // runtime against MockServer.
    let mode = "steer-timeout-pending";
    let runtime = runtime_with_timeout(root.path(), "", mode, None, Some("10"), None)?;
    let dir = root.path().join(mode);
    let receipt_runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(1)
        .enable_all()
        .build()?;
    let steer_http =
        HttpClient::with_api_config(server.base_url(), "fixture-token", RUN, Duration::ZERO)?;
    let active_input = receipt_runtime.block_on(async {
        ActiveInputRuntime::new(&runtime.config.run_id, &runtime.config.prompt, steer_http)
    });
    let controller = active_input.controller();
    let payload = guest_contracts::active_input::encode_active_input(
        STEER_EVENT_ID,
        "Queued steer interrupted by execution timeout.",
    )?;
    let steer_settled = dir.join("steer-settled");
    let checkpoints = [common::VirtualTimeCheckpoint::new(
        steer_settled
            .to_str()
            .ok_or("non-UTF-8 steer-settled path")?,
        "steer-settled",
        Duration::from_secs(10),
    )];

    let test_runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    let result = test_runtime.block_on(async {
        let execute = common::execute_with_virtual_time_checkpoints(
            execute_cli_with_controls_for_config_started_at(
                common::spawn_dummy_heartbeat(),
                runtime.http.clone(),
                CliExecutionControls::new(
                    active_input.into_writer(),
                    CancellationToken::new(),
                    None,
                ),
                &runtime.config,
                &runtime.paths,
                Instant::now(),
            ),
            &checkpoints,
        );
        let feed_steer = async {
            common::wait_for_path(&dir.join("ready"), Duration::from_secs(5)).await?;
            assert_eq!(
                controller.handle_control_payload(&payload),
                ActiveInputControlOutcome::Accepted
            );
            common::wait_for_path(&dir.join("steer-received"), Duration::from_secs(5)).await?;
            controller
                .wait_for_sink_idle()
                .await
                .map_err(|err| std::io::Error::other(err.to_string()))?;
            assert!(!controller.sink_in_flight());
            fs::write(&steer_settled, "steer-settled\n")?;
            Ok::<_, std::io::Error>(())
        };
        let (executed, fed) = tokio::time::timeout(Duration::from_secs(20), async {
            tokio::join!(execute, feed_steer)
        })
        .await?;
        fed?;
        Ok::<_, Box<dyn std::error::Error>>(executed??)
    })?;

    assert_eq!(result.exit_code, AGENT_EXECUTION_TIMEOUT_EXIT_CODE);
    assert_eq!(
        result.cli_termination.unwrap().reason,
        CliTerminationReason::ExecutionTimeout
    );
    assert!(
        dir.join("cancel-received").exists(),
        "execution timeout must send session/cancel promptly without a 5s sink stall"
    );
    assert!(
        dir.join("checkpointed-session").exists(),
        "execution timeout with pending steer must checkpoint cleanly"
    );
    assert!(!controller.sink_in_flight());

    steered.assert_calls(0);
    assert_peer_exited_and_cleaned_agents(&dir)?;
    Ok(())
}

#[tokio::test]
async fn antigravity_acp_confirms_active_multi_steer_on_thought_progress_before_cancel()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let mut steer_server = common::ControlledHttpServer::start().await?;

    let mode = "steer-multi-thought-then-cancel";
    let runtime = runtime(root.path(), &server.base_url, mode, None)?;
    let dir = root.path().join(mode);
    let steer_http = HttpClient::with_api_config(
        steer_server.base_url.clone(),
        "fixture-token",
        RUN,
        Duration::ZERO,
    )?;
    let active_input =
        ActiveInputRuntime::new(&runtime.config.run_id, &runtime.config.prompt, steer_http);
    let controller = active_input.controller();
    let payload_1 = guest_contracts::active_input::encode_active_input(
        STEER_EVENT_ID,
        "First queued steer enters reasoning.",
    )?;
    let payload_2 = guest_contracts::active_input::encode_active_input(
        STEER_EVENT_ID_2,
        "Second queued steer waits behind steer 1.",
    )?;
    let token = CancellationToken::new();
    let steer_1_path = format!("/api/runners/runs/{RUN}/steerable-inputs/{STEER_EVENT_ID}/steered");
    let steer_2_path =
        format!("/api/runners/runs/{RUN}/steerable-inputs/{STEER_EVENT_ID_2}/steered");

    let execute = execute_cli_with_controls_for_config_started_at(
        common::spawn_dummy_heartbeat(),
        runtime.http.clone(),
        CliExecutionControls::new(active_input.into_writer(), token.clone(), None),
        &runtime.config,
        &runtime.paths,
        Instant::now(),
    );
    let result = tokio::time::timeout(Duration::from_secs(10), async {
        tokio::pin!(execute);
        let drive = async {
            common::wait_for_path(&dir.join("ready"), Duration::from_secs(5)).await?;
            assert_eq!(
                controller.handle_control_payload(&payload_1),
                ActiveInputControlOutcome::Accepted
            );
            assert_eq!(
                controller.handle_control_payload(&payload_2),
                ActiveInputControlOutcome::Accepted
            );
            // Wait deterministically for Steer 1's `/steered` declaration driven
            // by its `agent_thought_chunk` progress while Steer 2 stays queued.
            let confirmed = steer_server
                .next_request(Duration::from_secs(5))
                .await
                .map_err(std::io::Error::other)?;
            assert_eq!(confirmed.request.path, steer_1_path);
            confirmed.respond(200).map_err(std::io::Error::other)?;
            token.cancel();
            Ok::<_, std::io::Error>(())
        };
        tokio::select! {
            res = &mut execute => {
                return Err(format!("execution finished before cancellation drive: {res:?}").into());
            }
            driven = drive => driven?,
        }
        loop {
            tokio::select! {
                res = &mut execute => return Ok::<_, Box<dyn std::error::Error>>(res?),
                extra = steer_server.next_request(Duration::from_secs(10)) => {
                    if let Ok(req) = extra {
                        let _ = req.respond(200);
                    }
                }
            }
        }
    })
    .await??;

    assert_eq!(result.exit_code, 1);
    assert_eq!(
        result.cli_termination.unwrap().reason,
        CliTerminationReason::UserCancellation
    );
    assert!(dir.join("checkpointed-session").exists());
    assert!(!controller.sink_in_flight());

    let requests = steer_server.take_requests()?;
    assert_eq!(
        requests.iter().filter(|r| r.path == steer_1_path).count(),
        1,
        "actively reasoning steer 1 must be confirmed before cancellation"
    );
    assert_eq!(
        requests.iter().filter(|r| r.path == steer_2_path).count(),
        0,
        "queued steer 2 must remain unconfirmed so API replays it"
    );
    assert_peer_exited_and_cleaned_agents(&dir)?;
    Ok(())
}

// Exceeds guest-agent's ORPHANED_TERMINAL_NOTICE_GRACE (10s) to trigger
// post-handoff orphaned-prompt recovery in virtual time without sub-ms
// timer-wheel boundary sensitivity.
const ORPHANED_NOTICE_ADVANCE: Duration =
    Duration::from_secs(10).saturating_add(Duration::from_millis(100));

struct VirtualTimeSteerOutcome {
    result: guest_agent::cli::CliExecutionResult,
    controller: guest_agent::active_input::ActiveInputController,
    events: Vec<Value>,
    steer_calls: Vec<usize>,
}

fn run_virtual_time_steer_case(
    mode: &str,
    steers: &[(&str, &str)],
    checkpoints: &[common::VirtualTimeCheckpoint<'_>],
    root: &Path,
) -> Result<VirtualTimeSteerOutcome, Box<dyn std::error::Error>> {
    use httpmock::prelude::*;
    use serde_json::json;

    let server = MockServer::start();
    let mocks: Vec<_> = steers
        .iter()
        .map(|(event_id, _)| {
            server.mock(|when, then| {
                when.method(POST).path(format!(
                    "/api/runners/runs/{RUN}/steerable-inputs/{event_id}/steered"
                ));
                then.status(200)
                    .header("Content-Type", "application/json")
                    .json_body(json!({ "outcome": "steered" }));
            })
        })
        .collect();
    let receipt_runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(1)
        .enable_all()
        .build()?;
    let event_server =
        receipt_runtime.block_on(common::RecordingServer::start(200, Duration::ZERO))?;
    let runtime = runtime(root, &event_server.base_url, mode, None)?;
    let dir = root.join(mode);
    let steer_http =
        HttpClient::with_api_config(server.base_url(), "fixture-token", RUN, Duration::ZERO)?;
    let active_input = receipt_runtime.block_on(async {
        ActiveInputRuntime::new(&runtime.config.run_id, &runtime.config.prompt, steer_http)
    });
    let controller = active_input.controller();
    let payloads: Vec<Vec<u8>> = steers
        .iter()
        .map(|(id, text)| guest_contracts::active_input::encode_active_input(id, text))
        .collect::<Result<_, _>>()?;

    let test_runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    let (result, debug_payloads) = test_runtime.block_on(async {
        let execute = common::execute_with_virtual_time_checkpoints(
            capture_debug_event_payloads(execute_cli_with_controls_for_config_started_at(
                common::spawn_dummy_heartbeat(),
                runtime.http.clone(),
                CliExecutionControls::new(
                    active_input.into_writer(),
                    CancellationToken::new(),
                    None,
                ),
                &runtime.config,
                &runtime.paths,
                Instant::now(),
            )),
            checkpoints,
        );
        let feed_steers = async {
            // `ready` is emitted before the peer reads any steers, so this wait
            // completes before any virtual-time checkpoint can pause/advance
            // the Tokio clock.
            common::wait_for_path(&dir.join("ready"), Duration::from_secs(5)).await?;
            for payload in &payloads {
                assert_eq!(
                    controller.handle_control_payload(payload),
                    ActiveInputControlOutcome::Accepted,
                    "{mode}"
                );
            }
            Ok::<_, std::io::Error>(())
        };
        let (executed, fed) = tokio::time::timeout(Duration::from_secs(60), async {
            tokio::join!(execute, feed_steers)
        })
        .await?;
        fed?;
        let (result, debug_payloads) = executed?;
        Ok::<_, Box<dyn std::error::Error>>((result?, debug_payloads))
    })?;

    let events = common::debug_payload_events(&debug_payloads)?;
    let steer_calls = mocks.iter().map(|mock| mock.calls()).collect();
    Ok(VirtualTimeSteerOutcome {
        result,
        controller,
        events,
        steer_calls,
    })
}

#[test]
fn antigravity_acp_recovers_orphaned_steered_prompt_after_terminal_notice_silence()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;

    // 1. Single-steer orphaned HTTP 401 with safe partial prose, async metadata,
    //    and accumulated usage returned on the `session/cancel` response.
    let mode = "steer-orphaned-401";
    let dir = root.path().join(mode);
    let notice_armed = dir.join("notice-armed");
    let checkpoints = [common::VirtualTimeCheckpoint::new(
        notice_armed.to_str().ok_or("non-UTF-8 path")?,
        "notice-armed",
        ORPHANED_NOTICE_ADVANCE,
    )];
    let VirtualTimeSteerOutcome {
        result,
        controller,
        events,
        steer_calls,
    } = run_virtual_time_steer_case(
        mode,
        &[(STEER_EVENT_ID, "Steer arriving during failing HTTP call.")],
        &checkpoints,
        root.path(),
    )?;

    assert_eq!(result.exit_code, 1);
    assert_eq!(
        result.jsonl_result.as_ref().unwrap().status,
        JsonlResultStatus::Error
    );
    assert!(result.control_error.is_none());
    let diagnostic = result.failure_diagnostic.as_ref().unwrap();
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::InvalidCredentials)
    );
    assert_eq!(
        diagnostic.source,
        guest_contracts::diagnostics::FailureDetailSource::AntigravityResult
    );
    assert_eq!(steer_calls, vec![0]);
    assert!(!controller.sink_in_flight());
    assert!(
        dir.join("checkpointed-session").exists(),
        "orphaned recovery settled via session/cancel must checkpoint cleanly"
    );
    assert!(
        events.iter().any(|event| {
            event.get("type").and_then(Value::as_str) == Some("assistant")
                && event
                    .pointer("/message/content/0/text")
                    .and_then(Value::as_str)
                    == Some("Partial before orphan.")
        }),
        "safe partial prose must be preserved: {events:?}"
    );
    let terminal = events.last().unwrap();
    assert_eq!(terminal["type"], "result");
    assert_eq!(terminal["subtype"], "error");
    assert_eq!(terminal["failureReason"], "invalid_credentials");
    assert_eq!(terminal["usage"]["total_tokens"], 25);
    assert!(!serde_json::to_string(&events)?.contains("provider-private-marker"));
    assert_peer_exited_and_cleaned_agents(&dir)?;

    // 2. Multi-steer chain (P1 -> S1 -> S2) orphaned by a 429 quota error must
    //    fail both handed-off S1 and pending S2 while reporting UsageLimit.
    let mode = "steer-orphaned-multi-quota";
    let dir = root.path().join(mode);
    let notice_armed = dir.join("notice-armed");
    let checkpoints = [common::VirtualTimeCheckpoint::new(
        notice_armed.to_str().ok_or("non-UTF-8 path")?,
        "notice-armed",
        ORPHANED_NOTICE_ADVANCE,
    )];
    let VirtualTimeSteerOutcome {
        result,
        controller,
        steer_calls,
        ..
    } = run_virtual_time_steer_case(
        mode,
        &[
            (STEER_EVENT_ID, "First steer handed off."),
            (STEER_EVENT_ID_2, "Second steer orphaned on 429 quota."),
        ],
        &checkpoints,
        root.path(),
    )?;

    assert_eq!(result.exit_code, 1);
    assert_eq!(
        result.jsonl_result.as_ref().unwrap().status,
        JsonlResultStatus::Error
    );
    assert_eq!(
        result.failure_diagnostic.as_ref().unwrap().failure_reason,
        Some(FailureReason::UsageLimit)
    );
    assert_eq!(steer_calls, vec![0, 0]);
    assert!(!controller.sink_in_flight());
    assert!(dir.join("checkpointed-session").exists());
    assert_peer_exited_and_cleaned_agents(&dir)?;
    Ok(())
}

#[test]
fn antigravity_acp_does_not_misclassify_slow_quoted_notice_prose_after_steer()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;

    let mode = "steer-quoted-notice-slow-prose";
    let dir = root.path().join(mode);
    let notice_armed = dir.join("notice-armed");
    let prose_resumed = dir.join("prose-resumed");
    let r1 = dir.join("r1.sock");
    let r2 = dir.join("r2.sock");
    let checkpoints = [
        // Pause 5s (< 10s grace) after quoted notice line: must NOT cancel yet.
        common::VirtualTimeCheckpoint::new(
            notice_armed.to_str().ok_or("non-UTF-8 path")?,
            "notice-armed",
            Duration::from_secs(5),
        )
        .release_after_advance(&r1),
        // After follow-up prose arrives, advance 15s (> 10s grace): timer must
        // stay disarmed until end_turn settles cleanly.
        common::VirtualTimeCheckpoint::new(
            prose_resumed.to_str().ok_or("non-UTF-8 path")?,
            "prose-resumed",
            Duration::from_secs(15),
        )
        .release_after_advance(&r2),
    ];
    let VirtualTimeSteerOutcome {
        result,
        controller,
        events,
        steer_calls,
    } = run_virtual_time_steer_case(
        mode,
        &[(STEER_EVENT_ID, "Ask for an error example.")],
        &checkpoints,
        root.path(),
    )?;

    assert_eq!(result.exit_code, 0);
    assert_eq!(
        result.jsonl_result.as_ref().unwrap().status,
        JsonlResultStatus::Success
    );
    assert!(result.failure_diagnostic.is_none());
    assert!(result.control_error.is_none());
    assert_eq!(steer_calls, vec![1]);
    assert!(!controller.sink_in_flight());
    assert!(dir.join("checkpointed-session").exists());
    assert!(
        events.iter().any(|event| {
            event.get("type").and_then(Value::as_str) == Some("assistant")
                && event
                    .pointer("/message/content/0/text")
                    .and_then(Value::as_str)
                    == Some("For example:\n⚠ agent executor error: demo\nThis is only an example.")
        }),
        "full quoted prose must be preserved: {events:?}"
    );
    assert_peer_exited_and_cleaned_agents(&dir)?;
    Ok(())
}

#[test]
fn antigravity_acp_terminates_child_when_orphaned_notice_cancel_times_out()
-> Result<(), Box<dyn std::error::Error>> {
    let root = tempfile::tempdir()?;
    let peer = root.path().join("agy-peer");
    fs::write(&peer, include_str!("../fixtures/antigravity-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;

    let mode = "steer-orphaned-cancel-timeout";
    let dir = root.path().join(mode);
    let notice_armed = dir.join("notice-armed");
    let cancel_received = dir.join("cancel-received");
    let checkpoints = [
        common::VirtualTimeCheckpoint::new(
            notice_armed.to_str().ok_or("non-UTF-8 path")?,
            "notice-armed",
            ORPHANED_NOTICE_ADVANCE,
        ),
        common::VirtualTimeCheckpoint::new(
            cancel_received.to_str().ok_or("non-UTF-8 path")?,
            "cancel-received",
            Duration::from_secs(8) + Duration::from_millis(100),
        ),
    ];
    let VirtualTimeSteerOutcome {
        result,
        controller,
        events,
        steer_calls,
    } = run_virtual_time_steer_case(
        mode,
        &[(STEER_EVENT_ID, "Steer orphaned with hung cancel.")],
        &checkpoints,
        root.path(),
    )?;

    assert_eq!(result.exit_code, 1);
    assert_eq!(
        result.jsonl_result.as_ref().unwrap().status,
        JsonlResultStatus::Error
    );
    assert!(result.control_error.is_none());
    let diagnostic = result.failure_diagnostic.as_ref().unwrap();
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ProviderServerError)
    );
    assert_eq!(
        diagnostic.source,
        guest_contracts::diagnostics::FailureDetailSource::AntigravityResult
    );
    assert_eq!(steer_calls, vec![0]);
    assert!(!controller.sink_in_flight());
    assert!(
        !dir.join("checkpointed-session").exists(),
        "cancel timeout past CANCEL_GRACE must terminate child instead of sending session/close"
    );
    assert!(
        events.iter().any(|event| {
            event.get("type").and_then(Value::as_str) == Some("assistant")
                && event
                    .pointer("/message/content/0/text")
                    .and_then(Value::as_str)
                    == Some("Partial before hung orphan cancel.")
        }),
        "safe partial prose must be preserved: {events:?}"
    );
    assert!(!serde_json::to_string(&events)?.contains("provider-private-marker"));
    assert_peer_exited_and_cleaned_agents(&dir)?;
    Ok(())
}
