//! Exercise exact final requests and failure controls through the real sender.
use super::bounded_event_delivery::json_string_bytes;
use super::event_delivery::*;
use crate::env::Framework;
use crate::events;
use crate::http::HttpClient;
use crate::masker::SecretMasker;
use guest_telemetry::test_support::SystemLogOverrideGuard;
use httpmock::prelude::*;
use serde_json::{Value, json};
use std::time::Duration;

const LIMIT: usize = 4 * 1024 * 1024;
const RUN_ID: &str = "delivery-\"\\-你好";

#[test]
fn json_string_byte_lengths_match_compact_encoded_bytes() {
    for content in [
        "",
        "ordinary / text",
        "é",
        "你好",
        "🙂",
        "\u{85}\u{2028}\u{2029}\u{10ffff}",
    ] {
        assert_eq!(
            json_string_bytes(content),
            serde_json::to_vec(content).unwrap().len(),
        );
        for padding in [
            0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 15, 16, 17, 31, 32, 33, 63, 64, 65,
        ] {
            for byte in 0..=127u8 {
                let text = format!("{}{}{content}\"\\\n", "x".repeat(padding), char::from(byte),);
                assert_eq!(
                    json_string_bytes(&text),
                    serde_json::to_vec(&text).unwrap().len(),
                    "{text:?}",
                );
            }
        }
    }
}

fn body(event: &Value) -> String {
    format!("{{\"runId\":{},\"events\":[{event}]}}", json!(RUN_ID))
}

fn body_len(event: &Value) -> usize {
    #[derive(serde::Serialize)]
    struct Body<'a> {
        #[serde(rename = "runId")]
        run_id: &'a str,
        events: [&'a Value; 1],
    }
    cli_test_support::json_fixture::serialized_len(&Body {
        run_id: RUN_ID,
        events: [event],
    })
    .unwrap()
}

fn text_event(framework: Framework, text: impl Into<String>) -> Value {
    text_event_at_sequence(framework, text, 19)
}

fn text_event_at_sequence(framework: Framework, text: impl Into<String>, sequence: u32) -> Value {
    let text = Value::String(text.into());
    let event = match framework {
        Framework::ClaudeCode | Framework::Pi | Framework::Antigravity => {
            let mut event = json!({"type":"assistant","message":{"id":"message","role":"assistant","model":"test","usage":{"input_tokens":2},"content":[{"type":"text","text":null}]}});
            event["message"]["content"][0]["text"] = text;
            event
        }
        _ => {
            let mut event = json!({"type":"item.completed","thread_id":"thread","turn_id":"turn","item":{"id":"item","type":"agent_message","text":null}});
            event["item"]["text"] = text;
            event
        }
    };
    events::prepare_event_for_delivery(event, sequence, &SecretMasker::from_raw(""))
}

fn collaboration_event(states: Value) -> Result<Value, &'static str> {
    let receiver_ids = states
        .as_object()
        .ok_or("child states must be an object")?
        .keys()
        .cloned()
        .map(Value::String)
        .collect();
    let item = Value::Object(serde_json::Map::from_iter([
        ("id".into(), "wait".into()),
        ("type".into(), "collab_agent_tool_call".into()),
        ("tool".into(), "wait".into()),
        ("status".into(), "completed".into()),
        ("sender_thread_id".into(), "parent".into()),
        ("receiver_thread_ids".into(), Value::Array(receiver_ids)),
        ("prompt".into(), Value::Null),
        ("model".into(), "test-model".into()),
        ("reasoning_effort".into(), "high".into()),
        ("agents_states".into(), states),
    ]));
    let event = Value::Object(serde_json::Map::from_iter([
        ("type".into(), "item.completed".into()),
        ("thread_id".into(), "parent".into()),
        ("turn_id".into(), "turn".into()),
        ("item".into(), item),
    ]));
    Ok(events::prepare_event_for_delivery(
        event,
        19,
        &SecretMasker::from_raw(""),
    ))
}

#[test]
fn owned_collaboration_fixture_preserves_canonical_bytes_and_receiver_order() {
    for states in [
        json!({}),
        json!({"child":{"status":"errored", "message":"你好\"\\\n\0"}}),
        json!({
            "z-child":{"status":"running", "message":null},
            "a-child":{"status":"completed", "message":""},
            "child-11":{"status":"errored", "message":"text"}
        }),
    ] {
        let receivers = states.as_object().unwrap().keys().collect::<Vec<_>>();
        let expected = events::prepare_event_for_delivery(
            json!({
                "type":"item.completed", "thread_id":"parent", "turn_id":"turn",
                "item":{
                    "id":"wait", "type":"collab_agent_tool_call", "tool":"wait",
                    "status":"completed", "sender_thread_id":"parent",
                    "receiver_thread_ids":receivers, "prompt":null,
                    "model":"test-model", "reasoning_effort":"high", "agents_states":states
                }
            }),
            19,
            &SecretMasker::from_raw(""),
        );
        assert_eq!(
            collaboration_event(states).unwrap().to_string(),
            expected.to_string()
        );
    }
    for states in [Value::Null, json!(false), json!([])] {
        assert_eq!(
            collaboration_event(states).unwrap_err(),
            "child states must be an object"
        );
    }
}

#[tokio::test]
async fn sender_preserves_normal_bytes_and_accounts_for_exact_request_envelopes() {
    let server = MockServer::start_async().await;
    let http = HttpClient::with_api_config(
        server.base_url(),
        "test-token",
        "test-session",
        Duration::ZERO,
    )
    .unwrap();
    for (framework, collaboration) in [
        (Framework::ClaudeCode, false),
        (Framework::Pi, false),
        (Framework::Codex, false),
        (Framework::Codex, true),
    ] {
        let make_event = |text: String| {
            if collaboration {
                let mut states = json!({
                    "status": {"status": "errored", "message": null},
                    "null-child": {"status": "running", "message": null},
                    "empty-child": {"status": "completed", "message": ""},
                });
                states["status"]["message"] = Value::String(text);
                collaboration_event(states).unwrap()
            } else {
                text_event(framework, text)
            }
        };
        for overflow in [None, Some(0), Some(1)] {
            let empty = make_event(String::new());
            let retained = overflow.map_or(5, |extra| LIMIT - body(&empty).len() + extra);
            let event = make_event("x".repeat(retained));
            let expected_body = (overflow != Some(1)).then(|| body(&event));
            if let Some(extra) = overflow {
                assert_eq!(
                    expected_body
                        .as_ref()
                        .map_or_else(|| body_len(&event), String::len),
                    LIMIT + extra
                );
            }
            // Only non-message structure is compared after content reduction.
            let expected_event = (collaboration && overflow == Some(1)).then(|| {
                let mut expected = empty;
                expected["item"]["agents_states"]["status"]["message"] = Value::Null;
                expected
            });
            let request = server.mock(|when, then| {
                when.method(POST)
                    .path("/api/webhooks/run/events")
                    .is_true(move |request| {
                        if overflow != Some(1) {
                            return request.body_ref()
                                == expected_body.as_ref().unwrap().as_bytes();
                        }
                        let mut payload: Value =
                            serde_json::from_slice(request.body_ref()).unwrap();
                        request.body_ref().len() <= LIMIT
                            && String::from_utf8_lossy(request.body_ref())
                                .contains("bytes truncated for delivery")
                            && payload["events"][0]["sequenceNumber"] == 19
                            && (!collaboration || {
                                let expected_event = expected_event.as_ref().unwrap();
                                let mut actual = std::mem::take(&mut payload["events"][0]);
                                actual["item"]["agents_states"]["status"]["message"] = Value::Null;
                                actual == *expected_event
                            })
                    });
                then.status(200);
            });
            let runtime = EventDeliveryRuntime::start_with_options(
                http.clone(),
                RUN_ID,
                super::event_delivery::EventDeliveryOptions {
                    debug_run: true,
                    direct_debug_events: false,
                    activity_snapshot_path: None,
                },
            )
            .unwrap();
            runtime
                .sender()
                .try_send_for_framework(19, event, framework, &SecretMasker::from_raw(""))
                .unwrap();
            let report = runtime.finish().await.unwrap();
            assert_eq!(report.last_acknowledged_sequence, Some(19));
            assert!(report.diagnostic.is_none());
            request.assert_calls_async(1).await;
            server.reset_async().await;
        }
    }
}

#[tokio::test]
async fn collaboration_fallback_preserves_structure_beyond_content_discovery_limits() {
    let server = MockServer::start_async().await;
    let http = HttpClient::with_api_config(
        server.base_url(),
        "test-token",
        "test-session",
        Duration::ZERO,
    )
    .unwrap();
    for (child_count, key_bytes, message) in [
        (40, 0, Some("x".repeat(256 * 1024))),
        (300, 0, Some("x".repeat(32 * 1024))),
        (1500, 0, None),
        (1, 257, Some("x".repeat(LIMIT))),
        (30_000, 0, Some("\0".repeat(30))),
    ] {
        let child_state = json!({"status": "errored", "message": message});
        let expected_message = message
            .as_ref()
            .map(|_| "[event content truncated for delivery]");
        let expected_child_state = json!({"status": "errored", "message": expected_message});
        let key_suffix = "k".repeat(key_bytes);
        let mut states = serde_json::Map::new();
        let mut expected_states = serde_json::Map::new();
        let children = std::iter::repeat_n((child_state, expected_child_state), child_count);
        for (index, (state, expected_state)) in children.enumerate() {
            let key = format!("child-{index:04}{key_suffix}");
            expected_states.insert(key.clone(), expected_state);
            states.insert(key, state);
        }
        if message.is_none() {
            states.insert(
                "zz-last-child".into(),
                json!({"status": "completed", "message": "x".repeat(LIMIT)}),
            );
            expected_states.insert(
                "zz-last-child".into(),
                json!({"status": "completed", "message": "[event content truncated for delivery]"}),
            );
        }
        for states in [&mut states, &mut expected_states] {
            states.insert(
                "empty-child".into(),
                json!({"status": "running", "message": ""}),
            );
            states.insert(
                "null-child".into(),
                json!({"status": "pending_init", "message": null}),
            );
            states.insert(
                "short-child".into(),
                json!({"status": "completed", "message": "done"}),
            );
        }
        let mut event = collaboration_event(Value::Object(states)).unwrap();
        event["item"]["prompt"] = Value::String("p".repeat(LIMIT));
        let mut expected = collaboration_event(Value::Object(expected_states)).unwrap();
        expected["item"]["prompt"] = json!("[event content truncated for delivery]");

        let request = server.mock(|when, then| {
            when.method(POST)
                .path("/api/webhooks/run/events")
                .is_true(move |request| {
                    let mut payload: Value = serde_json::from_slice(request.body_ref()).unwrap();
                    let mut actual = std::mem::take(&mut payload["events"][0]);
                    let Some(actual_states) = actual
                        .get_mut("item")
                        .and_then(|item| item.get_mut("agents_states"))
                    else {
                        return false;
                    };
                    for (child_id, state) in expected["item"]["agents_states"].as_object().unwrap()
                    {
                        if state["message"] == "[event content truncated for delivery]" {
                            let Some(Value::String(message)) = actual_states
                                .get_mut(child_id)
                                .and_then(|state| state.get_mut("message"))
                            else {
                                return false;
                            };
                            // A per-field notice can be smaller than the fallback notice
                            // for short strings that expand under JSON escaping.
                            if message.as_str() != "[event content truncated for delivery]"
                                && !message.contains("bytes truncated for delivery")
                            {
                                return false;
                            }
                            message.clear();
                            message.push_str(state["message"].as_str().unwrap());
                        }
                    }
                    request.body_ref().len() <= LIMIT
                        && payload["events"].as_array().map(Vec::len) == Some(1)
                        && actual == expected
                });
            then.status(200);
        });
        let runtime = EventDeliveryRuntime::start_with_options(
            http.clone(),
            RUN_ID,
            super::event_delivery::EventDeliveryOptions {
                debug_run: true,
                direct_debug_events: false,
                activity_snapshot_path: None,
            },
        )
        .unwrap();
        runtime
            .sender()
            .try_send_for_framework(19, event, Framework::Codex, &SecretMasker::from_raw(""))
            .unwrap();
        let report = runtime.finish().await.unwrap();
        assert_eq!(report.last_acknowledged_sequence, Some(19));
        assert!(report.diagnostic.is_none());
        request.assert_calls_async(1).await;
        server.reset_async().await;
    }
}

#[tokio::test]
async fn irreducible_events_are_skipped_and_later_uploads_advance_across_gaps() {
    let server = MockServer::start_async().await;
    let http = HttpClient::with_api_config(
        server.base_url(),
        "test-token",
        "test-session",
        Duration::ZERO,
    )
    .unwrap();
    let request = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/events")
            .json_body_includes(r#"{"events":[{"sequenceNumber":20}]}"#);
        then.status(200);
    });
    for (framework, mut event) in [
        (Framework::Pi, text_event(Framework::Pi, "text")),
        (
            Framework::ClaudeCode,
            text_event(Framework::ClaudeCode, "text"),
        ),
        (Framework::Codex, text_event(Framework::Codex, "text")),
        (
            Framework::Codex,
            collaboration_event(json!({"child": {"status": "errored", "message": "text"}}))
                .unwrap(),
        ),
        (
            Framework::Codex,
            collaboration_event(json!({"child": {"status": "errored", "message": "text"}}))
                .unwrap(),
        ),
        (
            Framework::Codex,
            collaboration_event(json!({"child": {"status": "errored", "message": "text"}}))
                .unwrap(),
        ),
    ]
    .into_iter()
    .enumerate()
    .map(|(i, (framework, mut event))| {
        match i {
            0 | 1 => event["message"]["id"] = Value::String("x".repeat(LIMIT)),
            2 => event["item"]["id"] = Value::String("x".repeat(LIMIT)),
            3 => {
                event["item"]["receiver_thread_ids"] =
                    Value::Array(vec![Value::String("x".repeat(LIMIT))])
            }
            4 => {
                event["item"]["agents_states"] =
                    json!({"x".repeat(LIMIT): {"status": "errored", "message": "text"}})
            }
            _ => event["item"]["reasoning_effort"] = Value::String("x".repeat(LIMIT)),
        }
        (framework, event)
    }) {
        let runtime = EventDeliveryRuntime::start_with_options(
            http.clone(),
            RUN_ID,
            super::event_delivery::EventDeliveryOptions {
                debug_run: true,
                direct_debug_events: false,
                activity_snapshot_path: None,
            },
        )
        .unwrap();
        runtime
            .sender()
            .try_send_for_framework(19, event.take(), framework, &SecretMasker::from_raw(""))
            .unwrap();
        runtime
            .sender()
            .try_send_for_framework(
                20,
                text_event_at_sequence(framework, "later output", 20),
                framework,
                &SecretMasker::from_raw(""),
            )
            .unwrap();
        // A discarded tail must not be reported as successfully uploaded.
        let mut tail = text_event_at_sequence(framework, "tail", 21);
        match framework {
            Framework::ClaudeCode | Framework::Pi | Framework::Antigravity => {
                tail["message"]["id"] = Value::String("x".repeat(LIMIT));
            }
            Framework::Codex => tail["item"]["id"] = Value::String("x".repeat(LIMIT)),
        }
        runtime
            .sender()
            .try_send_for_framework(21, tail, framework, &SecretMasker::from_raw(""))
            .unwrap();
        let report = runtime.finish().await.unwrap();
        assert_eq!(report.last_acknowledged_sequence, Some(20));
        assert!(report.diagnostic.is_none());
    }
    request.assert_calls_async(6).await;
}

#[tokio::test]
async fn reduced_http_failure_still_breaks_acknowledgement_and_retries_identical_bytes() {
    let server = MockServer::start_async().await;
    let seen = std::sync::Arc::new(std::sync::Mutex::new(Vec::<Vec<u8>>::new()));
    let captured = seen.clone();
    let request = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/events")
            .is_true(move |request| {
                captured.lock().unwrap().push(request.body_vec());
                request.body_ref().len() <= LIMIT
                    && String::from_utf8_lossy(request.body_ref())
                        .contains("bytes truncated for delivery")
            });
        then.status(500);
    });
    let http = HttpClient::with_api_config(
        server.base_url(),
        "test-token",
        "test-session",
        Duration::ZERO,
    )
    .unwrap();
    let runtime = EventDeliveryRuntime::start(http, RUN_ID).unwrap();
    runtime
        .sender()
        .try_send_for_framework(
            19,
            text_event(Framework::Pi, "x".repeat(LIMIT)),
            Framework::Pi,
            &SecretMasker::from_raw(""),
        )
        .unwrap();
    let report = runtime.finish().await.unwrap();
    assert_eq!(report.last_acknowledged_sequence, None);
    assert!(report.diagnostic.is_some());
    assert!(request.calls_async().await > 1);
    let requests = seen.lock().unwrap();
    assert!(requests.len() > 1);
    assert!(requests.iter().all(|body| body == &requests[0]));
}

#[tokio::test]
async fn delivery_request_log_names_the_delivered_record_type() {
    let _system_log_state_guard = crate::lock_system_log_test_state_async().await;
    let tmp = tempfile::tempdir().unwrap();
    let system_log_path = tmp.path().join("system.log");
    let _system_log_guard = SystemLogOverrideGuard::set(&system_log_path);

    // The system log is process-global, so use sequences unique to this test
    // and select only the lines emitted for the event under assertion.
    for (framework, sequence, labels) in [
        (
            Framework::Pi,
            4_000_000_019,
            "event_type=assistant item_type=text",
        ),
        (
            Framework::Codex,
            4_000_000_020,
            "event_type=item.completed item_type=agent_message",
        ),
    ] {
        let server = MockServer::start_async().await;
        let request = server.mock(|when, then| {
            when.method(POST).path("/api/webhooks/run/events");
            then.status(200);
        });
        let http = HttpClient::with_api_config(
            server.base_url(),
            "test-token",
            "test-session",
            Duration::ZERO,
        )
        .unwrap();
        let runtime = EventDeliveryRuntime::start(http, RUN_ID).unwrap();
        runtime
            .sender()
            .try_send_for_framework(
                sequence,
                text_event_at_sequence(framework, "ordinary delivery", sequence),
                framework,
                &SecretMasker::from_raw(""),
            )
            .unwrap();
        let report = runtime.finish().await.unwrap();
        assert_eq!(report.last_acknowledged_sequence, Some(sequence));
        request.assert_calls_async(1).await;

        let log = std::fs::read_to_string(&system_log_path).unwrap();
        let sequence_range = format!("first_sequence={sequence} last_sequence={sequence}");
        let delivered = log
            .lines()
            .find(|line| line.contains("Event delivery request:") && line.contains(&sequence_range))
            .expect("ordinary delivery is logged");
        assert!(
            delivered.contains("events=1 conservative_bytes=")
                && delivered.contains(&format!("{labels} result=success")),
            "unexpected delivery line: {delivered}"
        );
        // The labels reach the ordinary line, not only the reduction one.
        assert!(
            !log.lines().any(|line| {
                line.contains(&format!("event reduced for delivery: seq={sequence} "))
            }),
            "ordinary delivery was unexpectedly reduced: {log}"
        );
    }
}
