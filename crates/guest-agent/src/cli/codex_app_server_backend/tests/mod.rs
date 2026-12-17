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

#[tokio::test]
async fn initial_turn_stages_voice_during_startup_and_waits_for_both() {
    use tokio::sync::oneshot;

    for voice_first in [false, true] {
        let (started, startup) = oneshot::channel();
        let (downloaded, audio) = oneshot::channel();
        let initializing = std::cell::Cell::new(false);
        let downloading = std::cell::Cell::new(false);
        let mut monitor = None;
        let ready = prepare_initial_turn(
            async {
                initializing.set(true);
                startup.await.unwrap()
            },
            async {
                downloading.set(true);
                audio.await.unwrap()
            },
            &mut monitor,
        );
        tokio::pin!(ready);
        assert!(futures_util::poll!(&mut ready).is_pending());
        assert!(initializing.get() && downloading.get());

        let thread = ThreadIdentity {
            wire_id: "thread".into(),
            canonical_id: "thread".into(),
        };
        let input = json!([{"type":"localAudio","path":"voice.wav"}]);
        if voice_first {
            downloaded.send(input.clone()).unwrap();
            assert!(futures_util::poll!(&mut ready).is_pending());
            assert!(started.send(Ok(thread)).is_ok());
        } else {
            assert!(started.send(Ok(thread)).is_ok());
            assert!(futures_util::poll!(&mut ready).is_pending());
            downloaded.send(input.clone()).unwrap();
        }
        let (thread, prepared) = ready.await.map_err(|e| e.to_string()).unwrap();
        assert_eq!(thread.wire_id, "thread");
        assert_eq!(prepared, input);
    }
}

#[tokio::test]
async fn startup_failure_drops_pending_voice_download() {
    let (abort, startup) = tokio::sync::oneshot::channel();
    let (download, audio) = tokio::sync::oneshot::channel();
    let mut monitor = None;
    let ready = prepare_initial_turn(
        async {
            startup.await.unwrap();
            Err(AgentError::Execution("startup failed".into()))
        },
        async { audio.await.unwrap() },
        &mut monitor,
    );
    tokio::pin!(ready);
    assert!(futures_util::poll!(&mut ready).is_pending());
    abort.send(()).unwrap();
    assert!(
        matches!(ready.await, Err(NativeRunError::Execution(AgentError::Execution(message))) if message == "startup failed")
    );
    assert!(download.is_closed());
}

#[tokio::test]
async fn heartbeat_loss_cancels_startup_and_voice_download() {
    let (stop, heartbeat) = tokio::sync::oneshot::channel();
    let (started, startup) = tokio::sync::oneshot::channel();
    let (download, audio) = tokio::sync::oneshot::channel();
    let mut monitor = Some(heartbeat);
    let ready = prepare_initial_turn(
        async { startup.await.unwrap() },
        async { audio.await.unwrap() },
        &mut monitor,
    );
    tokio::pin!(ready);
    assert!(futures_util::poll!(&mut ready).is_pending());
    assert!(stop.send(crate::cli::HeartbeatStatus::Stopped).is_ok());
    assert!(matches!(ready.await, Err(NativeRunError::Execution(_))));
    assert!(started.is_closed());
    assert!(download.is_closed());
}

#[tokio::test]
async fn secondary_notifications_only_publish_related_live_metadata() {
    use std::process::Stdio;
    use tokio::io::{AsyncBufReadExt, BufReader};

    let root = "11111111-1111-4111-8111-111111111111";
    let child = "22222222-2222-4222-8222-222222222222";
    let other = "33333333-3333-4333-8333-333333333333";
    let mut echo = tokio::process::Command::new("cat")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let mut lines = BufReader::new(echo.stdout.take().unwrap()).lines();
    let mut state = CodexNotificationState {
        progress: live_progress::LiveProgress::new(echo),
        ..Default::default()
    };
    let mut observe = |method: &str, params: Value| {
        let prepared = prepare_notification_ingest(
            ServerNotification {
                method: method.to_owned(),
                params: Some(params),
            },
            true,
            root,
            "root-turn",
            &mut state,
        )
        .unwrap();
        if prepared.events.is_empty() {
            assert!(!prepared.active_input_ready);
        } else {
            assert_eq!(prepared.events.len(), 1);
            assert!(
                prepared.events[0]["item"]["type"] == "sub_agent_activity"
                    || prepared.events[0]["type"] == "turn.plan.updated"
            );
            assert_eq!(prepared.events[0]["thread_id"], root);
        }
        assert!(prepared.terminal_exit_code.is_none());
        assert!(prepared.output_item_start.is_none());
    };
    observe(
        "thread/started",
        json!({"thread":{"id":other,"agentNickname":"Unrelated"}}),
    );
    observe(
        "turn/started",
        json!({"threadId":other,"turn":{"id":"other"}}),
    );
    observe("turn/started", json!({"threadId":child,"turn":{"id":"a"}}));
    observe(
        "thread/started",
        json!({"thread":{"id":child,"parentThreadId":root,
        "agentNickname":"Ada","agentRole":"reviewer","preview":"private"}}),
    );
    observe(
        "item/started",
        json!({"threadId":child,"turnId":"a","item":{
        "id":"cmd","type":"commandExecution","command":"private"}}),
    );
    async fn next(lines: &mut tokio::io::Lines<BufReader<tokio::process::ChildStdout>>) -> Value {
        let line = tokio::time::timeout(Duration::from_secs(3), lines.next_line())
            .await
            .unwrap()
            .unwrap()
            .unwrap();
        serde_json::from_str(&line).unwrap()
    }
    let active = next(&mut lines).await;
    assert!(active.get("plan").is_none());
    assert_eq!(
        active["subagents"],
        json!([{"id":0,"name":"Ada","task":"reviewer","status":"running",
        "activity":"command","elapsed":active["subagents"][0]["elapsed"]}])
    );
    let steps = json!([
        {"step":"Read","status":"completed"},
        {"step":"Review","status":"inProgress"},
        {"step":"Verify","status":"pending"}
    ]);
    observe(
        "turn/plan/updated",
        json!({"threadId":root,"turnId":"root-turn",
        "explanation":"private","plan":steps}),
    );
    let planned = next(&mut lines).await;
    assert_eq!(planned["plan"], json!({"steps":steps,"truncated":false}));
    assert_eq!(planned["subagents"][0]["activity"], "command");
    observe(
        "turn/plan/updated",
        json!({"threadId":child,"turnId":"a","plan":[]}),
    );
    observe(
        "turn/completed",
        json!({"threadId":child,"turn":{"id":"a","status":"failed"}}),
    );
    let failed = next(&mut lines).await;
    assert_eq!(failed["plan"], planned["plan"]);
    assert_eq!(failed["subagents"][0]["status"], "failed");
    assert!(failed["subagents"][0]["activity"].is_null());
    observe("turn/started", json!({"threadId":child,"turn":{"id":"b"}}));
    observe(
        "turn/completed",
        json!({"threadId":child,"turn":{"id":"a","status":"completed"}}),
    );
    // Parent and child notifications are delivered by separate listeners.
    observe(
        "item/completed",
        json!({"threadId":root,"turnId":"root-turn","completedAtMs":99,
        "item":{"id":"subagent-completed-a","type":"subAgentActivity","kind":"completed",
        "agentThreadId":child,"agentPath":"/root/reviewer"}}),
    );
    observe(
        "item/started",
        json!({"threadId":child,"turnId":"b","item":{"id":"edit","type":"fileChange"}}),
    );
    let resumed = next(&mut lines).await;
    assert_eq!(resumed["subagents"][0]["activity"], "editing");
    assert_eq!(resumed["subagents"][0]["status"], "running");
    assert_eq!(resumed["subagents"].as_array().unwrap().len(), 1);
    observe(
        "item/completed",
        json!({"threadId":root,"turnId":"root-turn","completedAtMs":100,
        "item":{"id":"spawn","type":"subAgentActivity","kind":"started",
        "agentThreadId":other,"agentPath":"/root/inspect"}}),
    );
    let announced = next(&mut lines).await;
    assert_eq!(announced["subagents"][1]["task"], "inspect");
    assert_eq!(announced["subagents"][1]["name"], Value::Null);
    observe(
        "turn/plan/updated",
        json!({"threadId":root,"turnId":"root-turn","plan":[
        {"step":"界".repeat(300),"status":"completed"}]}),
    );
    let replaced = next(&mut lines).await;
    assert_eq!(
        replaced["plan"],
        json!({"steps":[{"step":"界".repeat(256),"status":"completed"}],"truncated":true})
    );
    observe(
        "turn/plan/updated",
        json!({"threadId":root,"turnId":"root-turn","plan":[]}),
    );
    let cleared = next(&mut lines).await;
    assert_eq!(cleared["plan"], json!({"steps":[],"truncated":false}));
    assert_eq!(cleared["subagents"].as_array().unwrap().len(), 2);
}

#[test]
fn image_delivery_is_limited_to_native_web_runs() {
    for (integration, enabled, expected) in [
        ("web", "true", true),
        ("slack", "true", false),
        ("web", "false", false),
        ("", "true", false),
    ] {
        let env = HashMap::from([
            (
                "OKOU_CURRENT_INTEGRATION".to_string(),
                integration.to_string(),
            ),
            (
                crate::cli::ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR.to_string(),
                enabled.to_string(),
            ),
        ]);
        let runtime =
            crate::cli::tests::runtime_for_command_test(Framework::Codex, "prompt", "", &env);
        assert_eq!(
            ImageUploadReminder::for_turn(&runtime) == ImageUploadReminder::AwaitingImage,
            expected
        );
    }
}

#[test]
fn image_reminder_requires_a_saved_image_in_the_active_thread() {
    let root = "11111111-1111-4111-8111-111111111111";
    let child = "22222222-2222-4222-8222-222222222222";
    let mut state = CodexNotificationState {
        image_upload: ImageUploadReminder::AwaitingImage,
        ..Default::default()
    };
    for (thread, status, path) in [
        (child, "completed", Some("/tmp/subagent.png")),
        (root, "failed", Some("/tmp/failed.png")),
        (root, "completed", None),
    ] {
        let notification = ServerNotification {
            method: "item/completed".to_owned(),
            params: Some(json!({
                "threadId": thread, "turnId": "turn", "completedAtMs": 123,
                "item": {"type":"imageGeneration", "id":"image", "status":status, "savedPath":path}
            })),
        };
        prepare_notification_ingest(notification, true, root, "turn", &mut state).unwrap();
        assert!(state.image_upload == ImageUploadReminder::AwaitingImage);
    }
}
