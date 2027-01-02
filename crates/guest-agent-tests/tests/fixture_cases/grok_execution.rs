//! Exercise the Grok ACP peer through Guest's real control and delivery paths.

use std::collections::HashMap;
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::time::{Duration, Instant};

use api_contracts::generated::constants::paid_tools::ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR;
use guest_agent::active_input::{ActiveInputControlOutcome, ActiveInputRuntime};
use guest_agent::cli::test_support::{capture_debug_event_payloads, capture_session_output};
use guest_agent::cli::{
    CliExecutionControls, JsonlResultStatus, execute_cli_with_controls_for_config_started_at,
};
use guest_agent::env::{GuestConfig, GuestConfigRaw};
use guest_agent::http::HttpClient;
use guest_agent::paths::GuestPaths;
use guest_agent::session_metadata::{SessionMetadataStore, SessionSource};
use guest_agent_tests as common;
use guest_contracts::diagnostics::{CliTerminationReason, FailureReason};
use tokio_util::sync::CancellationToken;

const RUN: &str = "cc8ec675-4a68-4bf1-af0d-a3be79807935";
const THREAD: &str = "61795dd2-782c-420a-9a17-7fe8773aa34d";
const FOLLOW_UP: &str = "6bd71939-58df-48f2-81d4-468da3c788a5";
const PREVIOUS: &str = "01a2d5e2-5188-7ba0-be83-bb1f082a9c27";
type TestResult = Result<(), Box<dyn std::error::Error>>;

#[tokio::test]
async fn grok_native_search_requires_opt_in_and_respects_explicit_denial() -> TestResult {
    for mode in ["search-default", "search-enabled", "search-denied"] {
        exercise(mode).await?;
    }
    Ok(())
}

#[tokio::test]
async fn grok_projects_native_events_once_and_reconciles_previews() -> TestResult {
    for mode in ["success", "retry"] {
        exercise(mode).await?;
    }
    Ok(())
}

#[tokio::test]
async fn grok_recovers_automatic_misses_and_requires_the_selected_identity() -> TestResult {
    for mode in [
        "missing", "corrupt", "partial", "explicit", "mismatch", "wrong-id", "unsaved",
    ] {
        exercise(mode).await?;
    }
    Ok(())
}

#[tokio::test]
async fn grok_queues_skill_follow_ups_and_delivers_cancellation() -> TestResult {
    for mode in ["steer", "cancel", "cancel-steer"] {
        exercise(mode).await?;
    }
    Ok(())
}

#[tokio::test]
async fn grok_limits_forbidden_diagnostics_to_fixed_prompt_hints() -> TestResult {
    for mode in [
        "forbidden-oauth",
        "forbidden-team",
        "forbidden-free",
        "forbidden-multiple",
        "forbidden-rpc",
        "forbidden-envelope",
        "forbidden-unknown",
        "forbidden-quoted",
        "forbidden-malformed",
        "forbidden-setup",
        "quota-403",
    ] {
        exercise(mode).await?;
    }
    Ok(())
}

#[tokio::test]
async fn grok_requires_compatible_runtime_and_structured_success_even_on_clean_exit() -> TestResult
{
    for mode in [
        "old",
        "model",
        "auth",
        "credits",
        "forbidden",
        "quota",
        "throttle",
        "gateway",
        "server",
        "unknown",
        "denied",
        "eof",
        "event-id",
    ] {
        exercise(mode).await?;
    }
    Ok(())
}

async fn exercise(mode: &str) -> TestResult {
    common::ensure_canonical_workspace_for_test()?;
    let root = tempfile::tempdir()?;
    let dir = root.path();
    let home = dir.join("home");
    let grok = dir.join("grok");
    fs::create_dir_all(home.join(".grok"))?;
    fs::write(home.join(".grok/AGENTS.md"), "managed rule")?;
    let follow_up = if mode == "steer" {
        let skill = home.join(".agents/skills/demo--review");
        fs::create_dir_all(&skill)?;
        fs::write(skill.join("SKILL.md"), "Review $ARGUMENTS")?;
        "/demo--review #123 --keep-value a--b"
    } else {
        "Follow up"
    };
    let transcript = home.join(".grok/okou-session.jsonl");
    let previous = format!(
        "{{\"sessionId\":\"{PREVIOUS}\"}}\n{}\n{}\n",
        r#"{"type":"user","content":[{"type":"text","text":"old prompt"}],"prompt_index":0}"#,
        r#"{"type":"assistant","content":"old reply"}"#,
    );
    if mode == "corrupt" {
        // Grok silently drops this question and retains its answer on resume.
        fs::write(&transcript, previous.replace("\"old prompt\"", "42"))?;
    } else if mode == "partial" {
        fs::write(
            &transcript,
            previous.replacen('{', r#"{"partial":true,"#, 1),
        )?;
    } else if mode != "missing" {
        fs::write(&transcript, &previous)?;
    }
    let peer = dir.join("grok-peer");
    fs::write(&peer, include_str!("../fixtures/grok-peer.py"))?;
    fs::set_permissions(&peer, fs::Permissions::from_mode(0o700))?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let payload = common::write_run_payload_file_for_test(
        dir,
        &guest_contracts::env::RunPayload {
            prompt: "Hello".into(),
            continue_session: matches!(
                mode,
                "missing"
                    | "corrupt"
                    | "partial"
                    | "wrong-id"
                    | "retry"
                    | "cancel"
                    | "cancel-steer"
                    | "unsaved"
            ),
            append_system_prompt: "current run".into(),
            disallowed_tools: match mode {
                "denied" => "Edit,CronCreate,AskUserQuestion,MCPTool",
                "search-denied" => "Edit,CronCreate,AskUserQuestion,WebSearch",
                _ => "Edit,CronCreate,AskUserQuestion",
            }
            .into(),
            ..Default::default()
        },
    )?;
    let mut config = GuestConfig::from_raw(GuestConfigRaw {
        run_id: RUN.into(),
        resume_session_id: match mode {
            "explicit" => PREVIOUS.into(),
            "mismatch" => FOLLOW_UP.into(),
            _ => String::new(),
        },
        cli_agent_type: "grok".into(),
        debug_run: true,
        api_url: server.base_url.clone(),
        api_token: "fixture-token".into(),
        sandbox_id: THREAD.into(),
        guest_runtime_dir: Some(dir.to_owned()),
        home: Some(home.display().to_string()),
        run_payload_file: payload.display().to_string(),
        ..Default::default()
    })?;
    config.test_acp_cli_path = Some(peer.display().to_string());
    config.user_env = HashMap::from([
        ("GROK_HOME".into(), grok.display().to_string()),
        ("OKOU_GROK_MODEL".into(), "grok-4.7".into()),
        ("OKOU_REASONING_EFFORT".into(), "high".into()),
        ("OKOU_CHAT_THREAD_ID".into(), THREAD.into()),
        ("GROK_TEST_MODE".into(), mode.into()),
    ]);
    if matches!(mode, "search-enabled" | "search-denied") {
        config
            .user_env
            .insert(ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR.into(), "true".into());
    }
    let paths = GuestPaths::from_runtime_dir(dir);
    let http = HttpClient::for_config(&config)?;
    let input = ActiveInputRuntime::new(RUN, &config.prompt, http.clone());
    let controller = input.controller();
    let token = CancellationToken::new();
    let metadata = SessionMetadataStore::default();
    let execute = execute_cli_with_controls_for_config_started_at(
        common::spawn_dummy_heartbeat(),
        http,
        CliExecutionControls::new(input.into_writer(), token.clone(), None)
            .with_session_metadata_store(metadata.clone()),
        &config,
        &paths,
        Instant::now(),
    );
    let control = async {
        if matches!(mode, "steer" | "cancel" | "cancel-steer") {
            common::wait_for_path(&grok.join("ready"), Duration::from_secs(5)).await?;
            if mode == "cancel" {
                token.cancel();
            } else {
                let frame =
                    guest_contracts::active_input::encode_active_input(FOLLOW_UP, follow_up)?;
                for _ in 0..2 {
                    assert_eq!(
                        controller.handle_control_payload(&frame),
                        ActiveInputControlOutcome::Accepted
                    );
                }
                if mode == "cancel-steer" {
                    common::wait_for_path(&grok.join("queued"), Duration::from_secs(5)).await?;
                    token.cancel();
                }
            }
        }
        TestResult::Ok(())
    };
    let (((result, payloads), previews), controlled) =
        tokio::time::timeout(Duration::from_secs(10), async {
            tokio::join!(
                capture_session_output(capture_debug_event_payloads(execute)),
                control
            )
        })
        .await?;
    controlled?;
    let failure =
        guest_agent::failure_diagnostics::select_cli_failure(&config, metadata.captured(), &result);
    if let Some(failure) = &failure {
        assert_eq!(
            failure
                .diagnostic
                .eligible_for_provider_network_auth_classification(&failure.message),
            matches!(mode, "model" | "gateway" | "server"),
            "{mode}: {failure:?}"
        );
    }
    let protocol_error = match mode {
        "old" => Some("Unsupported Grok ACP version"),
        "model" => Some("requested model"),
        "event-id" => Some("Invalid Grok text event ID"),
        "mismatch" => Some("Requested Grok session does not match"),
        "wrong-id" => Some("Grok resumed a different session"),
        _ => None,
    };
    if let Some(expected) = protocol_error {
        let message = result.unwrap_err().to_string();
        assert!(message.contains(expected), "{message}");
        assert!(previews.is_empty());
        if matches!(mode, "mismatch" | "wrong-id") {
            assert!(!grok.join("prompted").exists());
            assert_eq!(fs::read_to_string(&transcript)?, previous);
        }
        return Ok(());
    }
    let result = result?;
    let events = common::debug_payload_events(&payloads)?;
    let requests = server.requests()?;
    assert!(result.stderr_lines.is_empty());
    assert!(!events.iter().any(|e| e.to_string().contains("private")));
    if matches!(mode, "cancel" | "cancel-steer") {
        assert_eq!(fs::read_to_string(&transcript)?, previous);
        assert_eq!(
            result.cli_termination.unwrap().reason,
            CliTerminationReason::UserCancellation
        );
        assert!(grok.join("cancelled").is_file());
        assert!(requests.iter().all(|r| !r.path.ends_with("/steered")));
        return Ok(());
    }
    assert_eq!(events.iter().filter(|e| e["type"] == "result").count(), 1);
    let content = |i: usize| &events[i]["message"]["content"][0];
    if mode.starts_with("search") {
        let denied = mode != "search-enabled";
        assert_eq!(result.exit_code, 0);
        assert_eq!(content(1)["name"], "web_search");
        assert_eq!(content(2)["tool_use_id"], "search");
        assert_eq!(content(2)["is_error"], denied);
        let expected = if denied {
            "Hook denied"
        } else {
            "Native search result"
        };
        assert_eq!(content(2)["content"], expected);
        assert_eq!(events[4]["result"], expected);
        assert_eq!(common::webhook_event_sequences(&requests)?, [0, 3, 4]);
        return Ok(());
    }
    if matches!(
        mode,
        "success" | "retry" | "steer" | "missing" | "corrupt" | "partial" | "explicit" | "unsaved"
    ) {
        let observed = metadata
            .captured()
            .ok_or("missing Grok session observation")?;
        let id = observed.cli_agent_session_id();
        assert_eq!(observed.source(), Some(&SessionSource::Grok(id.into())));
        assert_eq!(events[0]["session_id"], id);
        let resumed = matches!(mode, "retry" | "partial" | "explicit" | "unsaved");
        assert_eq!(id == PREVIOUS, resumed);
        let saved = fs::read_to_string(&transcript)?;
        assert_eq!(saved.contains("old reply"), resumed);
        if mode == "partial" {
            assert!(saved.starts_with(&previous));
            assert!(!saved.contains("okou chat messages"));
        }
        if mode == "unsaved" {
            assert_eq!(saved, previous);
        } else {
            assert!(saved.contains("Hello"));
        }
        assert_eq!(result.exit_code, 0);
        assert_eq!(
            result.jsonl_result.unwrap().status,
            JsonlResultStatus::Success
        );
        assert!(grok.join("closed").is_file());
        match mode {
            "missing" | "corrupt" | "partial" | "explicit" | "unsaved" => {
                assert_eq!(events.len(), 3);
                assert_eq!(content(1)["text"], "new reply");
                assert_eq!(events[2]["result"], "new reply");
            }
            "success" => {
                assert_eq!(common::webhook_event_sequences(&requests)?, [0, 5, 6]);
                assert_eq!(content(1)["name"], "run_terminal_command");
                assert_eq!(content(2)["tool_use_id"], "cmd");
                assert_eq!(content(3)["input"]["tool_name"], "demo__echo");
                assert!(content(4).to_string().contains("echoed"));
                assert_eq!(content(5)["text"], "haha");
                assert_eq!(events[6]["result"], "haha");
                assert!(!previews.is_empty());
                for preview in previews {
                    assert_eq!(preview.run_event_id, events[5]["runEventId"]);
                }
            }
            "retry" => {
                assert_eq!(common::webhook_event_sequences(&requests)?, [0, 1, 2]);
                assert_eq!(content(1)["text"], "partial answer");
                assert_eq!(events[2]["result"], "partial answer");
                assert_eq!(previews.len(), 1);
                assert_eq!(previews[0].delta, "partial");
                assert_eq!(previews[0].run_event_id, events[1]["runEventId"]);
            }
            _ => {
                assert_eq!(common::webhook_event_sequences(&requests)?, [0, 1, 2, 3]);
                assert_eq!(content(1)["text"], "First");
                assert_eq!(content(2)["text"], "Second");
                assert_ne!(events[1]["runEventId"], events[2]["runEventId"]);
                let path = format!("/api/runners/runs/{RUN}/steerable-inputs/{FOLLOW_UP}/steered");
                assert_eq!(requests.iter().filter(|r| r.path == path).count(), 1);
            }
        }
    } else {
        assert_ne!(result.exit_code, 0, "{mode}");
        assert!(result.cli_termination.is_none());
        let diagnostic = result.failure_diagnostic.unwrap();
        assert!(!diagnostic.message.contains("private"));
        let expected = match mode {
            "auth" => Some(FailureReason::InvalidCredentials),
            "credits" => Some(FailureReason::ProviderInsufficientCredits),
            "quota" | "quota-403" => Some(FailureReason::UsageLimit),
            mode if mode.starts_with("forbidden") => {
                let message = match mode {
                    "forbidden-oauth" => "Grok rejected the request (HTTP 403, OAuth2 required)",
                    "forbidden-team" => {
                        "Grok rejected the request (HTTP 403, missing team permission)"
                    }
                    "forbidden-free" => {
                        "Grok rejected the request (HTTP 403, free usage exhausted)"
                    }
                    _ => "Grok rejected the request (HTTP 403)",
                };
                assert_eq!(diagnostic.message, message, "{mode}");
                let failure = failure.unwrap();
                assert_eq!(failure.message, message, "{mode}");
                assert_eq!(
                    failure.diagnostic.failure_reason,
                    Some(FailureReason::ProviderBadRequest),
                    "{mode}"
                );
                let terminal = events.last().unwrap();
                assert_eq!(terminal["result"], message, "{mode}");
                assert_eq!(terminal["failureReason"], "provider_bad_request", "{mode}");
                Some(FailureReason::ProviderBadRequest)
            }
            "throttle" => Some(FailureReason::ProviderRateLimited),
            "gateway" | "server" => Some(FailureReason::ProviderServerError),
            "denied" => {
                assert!(diagnostic.message.contains("permission was rejected"));
                assert_eq!(content(2)["is_error"], true);
                None
            }
            _ => None,
        };
        assert_eq!(diagnostic.failure_reason, expected, "{mode}");
    }
    Ok(())
}
