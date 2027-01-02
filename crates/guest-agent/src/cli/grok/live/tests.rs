use super::*;
use crate::cli::acp::AcpNotification;
use crate::cli::grok::events::Messages;
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, BufReader, Lines};
use tokio::process::ChildStdout;

// Grok 1.0.122 with a simulated model. The same session can resume in another Run.
const ROOT: &str = "parent";
const NOTIFICATION: &str = "_x.ai/session_notification";

fn run(window: Value) -> (Messages<'static>, Lines<BufReader<ChildStdout>>) {
    let mut echo = tokio::process::Command::new("cat")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let lines = BufReader::new(echo.stdout.take().unwrap()).lines();
    let session = json!({"models":{"currentModelId":"grok-4.7","availableModels":[
        {"modelId":"grok-4.6","_meta":{"totalContextTokens":999}},
        {"modelId":"grok-4.7","_meta":{"totalContextTokens":window}}
    ]}});
    let mut messages = Messages::new("grok-4.7", "run", None);
    messages.start(ROOT.into());
    messages.live = LiveContext::new(echo, 8, &session);
    (messages, lines)
}

fn event(method: &str, session: &str, sequence: u64, update: Value) -> AcpNotification {
    AcpNotification {
        method: method.into(),
        params: Some(json!({
            "sessionId":session, "update":update,
            "_meta":{"eventId":format!("{session}-{sequence}"),"totalTokens":1334}
        })),
    }
}

async fn read(lines: &mut Lines<BufReader<ChildStdout>>) -> Value {
    let line = tokio::time::timeout(Duration::from_secs(3), lines.next_line())
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    serde_json::from_str(&line).unwrap()
}

#[tokio::test]
async fn current_input_replaces_the_previous_response_and_excludes_child_and_turn_totals() {
    let (mut messages, mut lines) = run(json!(256000));
    let initial = read(&mut lines).await;
    assert_eq!(
        initial,
        json!({
            "context":{"runtime":"grok","input":null,"window":256000,
              "bytes":{"instructions":0,"user":8,"assistant":0,"calls":0,"results":0}},
            "subagents":[]
        })
    );
    // The CLI does not number response_completed notifications.
    let response = |id: &str, input: u64| AcpNotification {
        method: NOTIFICATION.into(),
        params: Some(json!({
            "sessionId":id,
            "update":{"sessionUpdate":"response_completed","usage":{
                "input_tokens":input,"cache_read_input_tokens":32,"cache_creation_input_tokens":0,
                "output_tokens":17
            }}
        })),
    };
    messages.project(response(ROOT, 1468)).unwrap();
    assert_eq!(read(&mut lines).await["context"]["input"], 1500);
    let text = |seq, content| {
        event(
            "session/update",
            ROOT,
            seq,
            json!({
                "sessionUpdate":"agent_message_chunk","content":{"type":"text","text":content}
            }),
        )
    };
    messages.project(text(2, "discard")).unwrap();
    messages
        .project(event(
            NOTIFICATION,
            ROOT,
            3,
            json!({"sessionUpdate":"retry_state","type":"retrying"}),
        ))
        .unwrap();
    messages.project(text(4, "新")).unwrap();
    messages.project(text(4, "新")).unwrap();
    messages.project(response("child", 1605)).unwrap();
    messages
        .project(event(
            NOTIFICATION,
            ROOT,
            5,
            json!({
                "sessionUpdate":"turn_completed", "usage":{"inputTokens":4911,"modelCalls":3}
            }),
        ))
        .unwrap();
    messages.live.as_mut().unwrap().add_user(4);
    assert_eq!(read(&mut lines).await["context"]["input"], 1500);
    messages.project(response(ROOT, 1742)).unwrap();
    let latest = read(&mut lines).await;
    assert_eq!(latest["context"]["input"], 1774);
    assert_eq!(latest["context"]["bytes"]["assistant"], 3);
    assert_eq!(
        messages.flush().unwrap()["message"]["content"][0]["text"],
        "新"
    );
    messages
        .project(event(
            NOTIFICATION,
            ROOT,
            6,
            json!({"sessionUpdate":"response_completed"}),
        ))
        .unwrap();
    assert_eq!(read(&mut lines).await["context"]["input"], Value::Null);
}

#[tokio::test]
async fn only_confirmed_children_are_published_and_replays_do_not_restart_them() {
    let (mut messages, mut lines) = run(json!(0));
    assert_eq!(read(&mut lines).await["context"]["window"], Value::Null);
    let tool = event(
        "session/update",
        ROOT,
        1,
        json!({
            "sessionUpdate":"tool_call","title":"spawn_subagent","toolCallId":"call",
            "rawInput":{"prompt":"private", "background":true}
        }),
    );
    let events = messages.project(tool.clone()).unwrap();
    assert_eq!(events[0]["message"]["content"][0]["name"], "spawn_subagent");
    assert!(messages.project(tool).unwrap().is_empty());
    let frame = read(&mut lines).await;
    assert_eq!(frame["subagents"], json!([]));
    assert!(frame["context"]["bytes"]["calls"].as_u64().unwrap() > 0);
    let spawn = event(
        NOTIFICATION,
        ROOT,
        2,
        json!({
            "sessionUpdate":"subagent_spawned","parent_session_id":ROOT,
            "child_session_id":"child","subagent_id":"child","attempt_id":"at1.private",
            "description":"Review\n changes","subagent_type":"general-purpose"
        }),
    );
    assert!(messages.project(spawn.clone()).unwrap().is_empty());
    let active = read(&mut lines).await;
    assert_eq!(
        active["subagents"],
        json!([{
            "id":0,"name":"Review changes","task":"general-purpose",
            "activity":null,"status":"running","elapsed":active["subagents"][0]["elapsed"]
        }])
    );
    let finish = |attempt| {
        event(
            NOTIFICATION,
            ROOT,
            3,
            json!({
                "sessionUpdate":"subagent_finished","subagent_id":"child",
                "attempt_id":attempt,"status":"completed","output":"private"
            }),
        )
    };
    messages.project(finish("old")).unwrap();
    messages.project(finish("at1.private")).unwrap();
    assert_eq!(
        read(&mut lines).await["subagents"][0]["status"],
        "completed"
    );
    messages.project(spawn).unwrap();
    messages.live.as_mut().unwrap().add_user(4);
    let frame = read(&mut lines).await;
    assert_eq!(frame["context"]["bytes"]["user"], 12);
    assert_eq!(frame["subagents"].as_array().unwrap().len(), 1);
    assert_eq!(frame["subagents"][0]["status"], "completed");
    assert!(!frame.to_string().contains("private"));
}

#[tokio::test]
async fn dropping_a_cancelled_run_closes_its_stream_and_resuming_starts_empty() {
    let (mut messages, mut lines) = run(json!(256000));
    read(&mut lines).await;
    messages
        .project(event(
            NOTIFICATION,
            ROOT,
            1,
            json!({
                "sessionUpdate":"subagent_spawned","parent_session_id":ROOT,
                "subagent_id":"child","attempt_id":"attempt"
            }),
        ))
        .unwrap();
    assert_eq!(read(&mut lines).await["subagents"][0]["status"], "running");
    drop(messages);
    assert!(
        tokio::time::timeout(Duration::from_secs(3), lines.next_line())
            .await
            .unwrap()
            .unwrap()
            .is_none()
    );
    let (_resumed, mut next) = run(Value::Null);
    let initial = read(&mut next).await;
    assert_eq!(initial["subagents"], json!([]));
    assert_eq!(initial["context"]["input"], Value::Null);
    assert_eq!(initial["context"]["window"], Value::Null);
}
