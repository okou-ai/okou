//! Oversized Codex app-server events retain bounded delivery payloads and
//! complete local normalized events.

use common::delivery_image;
use guest_agent_tests as common;

use base64::Engine as _;
use guest_agent::cli::test_support::capture_debug_event_payloads;
use guest_agent::masker::SecretMasker;
use serde::{Serialize, ser::SerializeMap as _};
use serde_json::Value;
use std::{
    io::{BufRead, BufReader, BufWriter, Read, Write},
    time::Duration,
};

const RUN_ID: &str = "codex-app-server-oversized-event-delivery-test";
const MAX_REQUEST_BYTES: usize = 4 * 1024 * 1024;
const SECRET: &str = "delivery-secret-value";
const DELIVERY_MARKER: &str = "bytes truncated for delivery";
const FALLBACK_MARKER: &str = "[event content truncated for delivery]";

#[derive(Clone, Copy, serde::Serialize)]
#[serde(tag = "type")]
enum CodexOutput<'a> {
    #[serde(rename = "input_image")]
    Image { image_url: &'a str },
    #[serde(rename = "input_text")]
    Text { text: &'a str },
}

// Keep independent original Values while encoding repeated child states once.
struct DeliveryItem<'a>(&'a Value);

impl Serialize for DeliveryItem<'_> {
    fn serialize<S: serde::Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        let Some(fields) = self.0.as_object() else {
            return self.0.serialize(serializer);
        };
        let mut object = serializer.serialize_map(Some(fields.len()))?;
        for (key, value) in fields {
            if key == "agentsStates"
                && let Some(states) = value.as_object()
            {
                object.serialize_entry(key, &RepeatedStates(states))?;
            } else {
                object.serialize_entry(key, value)?;
            }
        }
        object.end()
    }
}

struct RepeatedStates<'a>(&'a serde_json::Map<String, Value>);

impl Serialize for RepeatedStates<'_> {
    fn serialize<S: serde::Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        let Some(first) = self
            .0
            .values()
            .next()
            .and_then(Value::as_object)
            .filter(|fields| fields.values().all(Value::is_string))
        else {
            return self.0.serialize(serializer);
        };
        // Value equality ignores object order. Reuse only identical flat fields
        // in the same order, including when preserve_order is enabled.
        let same_state = |value: &Value| {
            value
                .as_object()
                .is_some_and(|fields| first.keys().eq(fields.keys()) && first == fields)
        };
        if !self.0.values().skip(1).any(same_state) {
            return self.0.serialize(serializer);
        }
        let canonical =
            serde_json::value::to_raw_value(first).map_err(serde::ser::Error::custom)?;
        let mut object = serializer.serialize_map(Some(self.0.len()))?;
        for (key, value) in self.0 {
            if same_state(value) {
                object.serialize_entry(key, &canonical)?;
            } else {
                object.serialize_entry(key, value)?;
            }
        }
        object.end()
    }
}

fn image(url: &str) -> CodexOutput<'_> {
    CodexOutput::Image { image_url: url }
}

fn owned_image(image_url: String) -> Value {
    Value::Object(serde_json::Map::from_iter([
        ("type".into(), Value::String("input_image".into())),
        ("image_url".into(), Value::String(image_url)),
    ]))
}

fn failed_command_item(output: String) -> Value {
    Value::Object(serde_json::Map::from_iter([
        ("type".into(), "commandExecution".into()),
        ("id".into(), "failed-command".into()),
        ("command".into(), "false".into()),
        ("status".into(), "failed".into()),
        ("exitCode".into(), 7.into()),
        ("durationMs".into(), 42.into()),
        ("aggregatedOutput".into(), Value::String(output)),
    ]))
}

#[test]
fn owned_failed_command_fixture_preserves_canonical_bytes() {
    for output in [String::new(), "你好\"\\\n\0".into(), "x".repeat(4_096)] {
        let expected = serde_json::json!({
            "type":"commandExecution", "id":"failed-command", "command":"false",
            "status":"failed", "exitCode":7, "durationMs":42, "aggregatedOutput":output
        });
        assert_eq!(
            failed_command_item(output).to_string(),
            expected.to_string()
        );
    }
}

#[test]
fn borrowed_codex_output_fixtures_preserve_canonical_bytes() {
    for url in ["", "data:image/png;base64,AA==", "你好\"\\\n\0"] {
        for count in [0, 1, 11] {
            let actual = std::iter::once(image(url))
                .chain(std::iter::repeat_n(CodexOutput::Text { text: url }, count))
                .collect::<Vec<_>>();
            let expected =
                std::iter::once(serde_json::json!({"type":"input_image", "image_url":url}))
                    .chain(std::iter::repeat_n(
                        serde_json::json!({"type":"input_text", "text":url}),
                        count,
                    ))
                    .collect::<Vec<_>>();
            assert_eq!(
                serde_json::json!(actual).to_string(),
                serde_json::json!(expected).to_string()
            );
        }
    }
}

#[tokio::test]
async fn codex_app_server_reduces_oversized_events_before_delivery()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock_codex()?;
    let tmp = tempfile::tempdir()?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;

    unsafe {
        common::setup_codex_app_server_env(
            &mock,
            tmp.path(),
            common::CodexAppServerEnvConfig {
                run_id: RUN_ID,
                prompt: "drive oversized app-server event delivery",
                scenario: Some("runtime-oversized-delivery"),
                resume_session_id: None,
            },
        )?;
        std::env::set_var(
            guest_contracts::env::CANONICAL_API_URL_ENV,
            &server.base_url,
        );
        std::env::set_var(guest_contracts::env::CANONICAL_API_TOKEN_ENV, "test-token");
        std::env::set_var(guest_contracts::env::CANONICAL_DEBUG_RUN_ENV, "1");
    }
    let mut runtime = common::guest_runtime_from_process_env()?;
    runtime.http = guest_agent::http::HttpClient::with_api_config(
        &server.base_url,
        "test-token",
        RUN_ID,
        Duration::ZERO,
    )?;
    let small_image = delivery_image::png_data_uri(1, 1)?;
    let half_image = delivery_image::png_data_uri(1024, 512)?;
    let large_image = delivery_image::png_data_uri(1024, 1024)?;
    // A few thousand entries still exceed the reducer's candidate bound;
    // long content keeps the event oversized without allocating 100,000 objects.
    let structure_text = "bounded-content".repeat(80);
    let mut delivery_items = Value::Array(vec![
        serde_json::json!({"type":"functionCallOutput","id":"small-image","name":"read","output":[image(&small_image)]}),
        serde_json::json!({"type":"functionCallOutput","id":"large-image","name":"read","namespace":"tools","output":[image(&large_image)]}),
        serde_json::json!({"type":"functionCallOutput","id":"aggregate-images","name":"read","output":[image(&half_image),image(&half_image),image(&small_image)]}),
        serde_json::json!({"type":"functionCallOutput","id":"structure-output","name":"read","namespace":"tools","output":std::iter::once(image(&half_image)).chain(std::iter::repeat_n(CodexOutput::Text { text: &structure_text },4_100)).collect::<Vec<_>>()}),
        failed_command_item(format!(
            "failed-output-head-{}-failed-output-tail",
            "x".repeat(MAX_REQUEST_BYTES)
        )),
    ]);
    let collaboration_items = [
        collaboration_item("large-collaboration", 1, 850_000),
        collaboration_item("aggregate-collaboration", 8, 80_000),
        collaboration_item("fallback-collaboration", 40, 24_000),
    ];
    let collaboration_start = delivery_items
        .as_array()
        .ok_or("delivery items must be an array")?
        .len();
    delivery_items
        .as_array_mut()
        .ok_or("delivery items must be an array")?
        .extend(collaboration_items);
    // Retain canonical bytes on disk, not a second large allocation throughout
    // execution. The mock receives its own file so mutations remain observable.
    let original_items_path = tmp.path().join("original-delivery-items.json");
    // Batch escaped-string writes while retaining every canonical fixture byte.
    {
        let mut original_items =
            BufWriter::with_capacity(1024 * 1024, std::fs::File::create(&original_items_path)?);
        let items = delivery_items
            .as_array()
            .ok_or("delivery items must be an array")?
            .iter()
            .map(DeliveryItem)
            .collect::<Vec<_>>();
        serde_json::to_writer(&mut original_items, &items)?;
        original_items.flush()?;
    }
    let items_path = tmp.path().join("delivery-items.json");
    std::fs::copy(&original_items_path, &items_path)?;
    // Only collaboration assertions still need their original in-memory values.
    let original_collaborations = delivery_items
        .as_array_mut()
        .ok_or("delivery items must be an array")?
        .split_off(collaboration_start);
    drop(delivery_items);
    runtime.config.user_env.insert(
        "MOCK_CODEX_DELIVERY_ITEMS_PATH".into(),
        items_path.to_string_lossy().into_owned(),
    );
    let _run_files = common::RunFilesGuard::new_for_paths(&runtime.paths);
    let _system_log = common::SystemLogOverrideGuard::set(runtime.paths.system_log_file());
    let encoded_secret = base64::engine::general_purpose::STANDARD.encode(SECRET);
    let masker = SecretMasker::from_raw(&encoded_secret);

    let (result, debug_payloads) = capture_debug_event_payloads(tokio::time::timeout(
        Duration::from_secs(30),
        common::execute_cli_for_runtime(&runtime, &masker, common::spawn_dummy_heartbeat()),
    ))
    .await;
    let result = result.expect("oversized Codex delivery should finish promptly")?;

    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    assert!(result.control_error.is_none());
    assert!(result.event_delivery.is_none());
    assert_eq!(result.last_event_sequence, Some(2));

    // Execution joined delivery, and the server records before responding.
    let requests = server
        .into_requests()?
        .into_iter()
        .filter(|request| request.path == "/api/webhooks/run/events")
        .collect::<Vec<_>>();
    assert!(!requests.is_empty());
    assert!(
        requests
            .iter()
            .all(|request| request.body.len() <= MAX_REQUEST_BYTES)
    );

    assert_eq!(common::webhook_event_sequences(&requests)?, [0, 2]);
    drop(requests);

    let mut debug_events = Vec::new();
    for payload in debug_payloads {
        assert!(payload.len() < MAX_REQUEST_BYTES);
        debug_events.push(serde_json::from_slice::<Value>(&payload)?);
    }
    assert_eq!(debug_events.len(), 20);
    assert_eq!(
        debug_events
            .iter()
            .map(|event| event["sequenceNumber"].as_u64())
            .collect::<Vec<_>>(),
        (0..20).map(Some).collect::<Vec<_>>()
    );

    for item_id in [
        "oversized-agent-message",
        "oversized-reasoning",
        "oversized-plan",
        "oversized-command",
        "oversized-file-change",
        "oversized-multi-change",
    ] {
        let event = debug_item(&debug_events, item_id)?;
        assert_eq!(event["item"]["id"], item_id);
        assert_eq!(event["type"], "item.completed");
    }

    let agent_message = debug_item(&debug_events, "oversized-agent-message")?;
    let agent_text = agent_message["item"]["text"]
        .as_str()
        .ok_or("reduced agent message omitted text")?;
    assert!(agent_text.starts_with("agent-head-***-"));
    assert!(agent_text.ends_with("-agent-tail"));
    assert!(agent_text.contains(DELIVERY_MARKER));
    assert!(!agent_text.contains(SECRET));
    assert_eq!(agent_message["item"]["type"], "agent_message");

    let reasoning = debug_item(&debug_events, "oversized-reasoning")?;
    assert_eq!(reasoning["item"]["type"], "reasoning");
    assert!(reasoning["item"]["text"].as_str().is_some_and(|text| {
        text.starts_with("reasoning-head-")
            && text.ends_with("-reasoning-tail")
            && text.contains(DELIVERY_MARKER)
    }));

    let plan = debug_item(&debug_events, "oversized-plan")?;
    assert_eq!(plan["item"]["type"], "plan");
    assert!(
        plan["item"]["text"]
            .as_str()
            .is_some_and(|text| text.starts_with("plan-head-")
                && text.ends_with("-plan-tail")
                && text.contains(DELIVERY_MARKER))
    );

    let command = debug_item(&debug_events, "oversized-command")?;
    assert_eq!(command["item"]["type"], "command_execution");
    assert_eq!(command["item"]["status"], "completed");
    assert_eq!(command["item"]["exit_code"], 0);
    assert!(command["item"]["command"].as_str().is_some_and(|text| {
        text.starts_with("command-head-***-")
            && text.ends_with("-command-tail")
            && text.contains(DELIVERY_MARKER)
    }));
    assert!(
        !command["item"]["command"]
            .as_str()
            .is_some_and(|text| text.contains("guest-tool-exec") || text.contains("vm0.command"))
    );
    assert!(
        command["item"]["aggregated_output"]
            .as_str()
            .is_some_and(|text| text.starts_with("output-head-***-")
                && text.ends_with("-output-tail")
                && text.contains(DELIVERY_MARKER))
    );
    let file_change = debug_item(&debug_events, "oversized-file-change")?;
    assert_eq!(file_change["item"]["type"], "file_change");
    assert_eq!(file_change["item"]["status"], "completed");
    assert_eq!(file_change["item"]["changes"][0]["path"], "large.txt");
    assert!(
        file_change["item"]["changes"][0]["diff"]
            .as_str()
            .is_some_and(|text| text.starts_with("diff-head-***-")
                && text.ends_with("-diff-tail")
                && text.contains(DELIVERY_MARKER))
    );

    let fallback_plan = debug_events
        .iter()
        .find(|event| event["type"] == "turn.plan.updated")
        .ok_or("oversized plan update was not offered for diagnostics")?;
    assert_eq!(fallback_plan["sequenceNumber"], 7);
    assert_eq!(
        fallback_plan["plan"],
        serde_json::json!([{
            "step": FALLBACK_MARKER,
            "status": "pending",
        }])
    );
    assert_eq!(fallback_plan["explanation"], FALLBACK_MARKER);

    let multi_change = debug_items(&debug_events, "oversized-multi-change");
    assert_eq!(multi_change.len(), 2);
    assert_eq!(
        multi_change
            .iter()
            .map(|event| event["sequenceNumber"].as_u64())
            .collect::<Vec<_>>(),
        vec![Some(8), Some(9)]
    );
    assert_eq!(
        multi_change
            .iter()
            .map(|event| event["item"]["changes"][0]["path"].as_str())
            .collect::<Vec<_>>(),
        vec![Some("structure-a.txt"), Some("structure-b.txt")]
    );
    for (event, (head, tail)) in multi_change.iter().zip([
        ("structure-a-head-***-", "-structure-a-tail"),
        ("structure-b-head-***-", "-structure-b-tail"),
    ]) {
        assert_eq!(event["item"]["type"], "file_change");
        assert_eq!(event["item"]["status"], "completed");
        assert_eq!(event["item"]["changes"].as_array().map(Vec::len), Some(1));
        assert_eq!(event["item"]["changes"][0]["kind"], "modify");
        assert!(
            event["item"]["changes"][0]["diff"]
                .as_str()
                .is_some_and(|text| text.starts_with(head)
                    && text.ends_with(tail)
                    && text.contains(DELIVERY_MARKER))
        );
    }

    let warning = debug_events
        .iter()
        .find(|event| event["type"] == "warning")
        .ok_or("normal warning was not offered for diagnostics")?;
    assert_eq!(warning["message"], "codex-mock warning 999");

    let failed = debug_item(&debug_events, "failed-command")?;
    assert_eq!(failed["item"]["status"], "failed");
    assert_eq!(failed["item"]["exit_code"], 7);
    assert_eq!(failed["item"]["duration_ms"], 42);
    assert_eq!(failed["item"]["command"], "false");
    assert!(
        failed["item"]["aggregated_output"]
            .as_str()
            .is_some_and(|text| text.starts_with("failed-output-head-")
                && text.ends_with("-failed-output-tail")
                && text.contains(DELIVERY_MARKER))
    );

    let small = debug_item(&debug_events, "small-image")?;
    assert_eq!(
        small["item"]["output"],
        serde_json::json!([image(&small_image)])
    );
    let large = debug_item(&debug_events, "large-image")?;
    assert_eq!(large["item"]["name"], "read");
    assert_eq!(large["item"]["namespace"], "tools");
    assert_eq!(
        large["item"]["output"],
        serde_json::json!([{"type":"input_text","text":"[image omitted for delivery]"}])
    );
    let aggregate = debug_item(&debug_events, "aggregate-images")?;
    assert_eq!(
        aggregate["item"]["output"],
        Value::Array(vec![
            serde_json::json!({"type":"input_text","text":"[image omitted for delivery]"}),
            owned_image(half_image),
            owned_image(small_image),
        ])
    );
    let structure = debug_item(&debug_events, "structure-output")?;
    assert_eq!(structure["item"]["name"], "read");
    assert_eq!(structure["item"]["namespace"], "tools");
    assert_eq!(
        structure["item"]["output"],
        serde_json::json!([{"type":"input_text","text":FALLBACK_MARKER},{"type":"input_text","text":"[image omitted for delivery]"}])
    );
    // Compare every byte and both EOFs without retaining two complete files.
    {
        const COMPARISON_CHUNK_BYTES: usize = 64 * 1024;
        let mut actual = std::fs::File::open(&items_path)?;
        let mut expected = std::fs::File::open(&original_items_path)?;
        let mut actual_chunk = Vec::with_capacity(COMPARISON_CHUNK_BYTES);
        let mut expected_chunk = Vec::with_capacity(COMPARISON_CHUNK_BYTES);
        loop {
            actual_chunk.clear();
            expected_chunk.clear();
            Read::by_ref(&mut actual)
                .take(COMPARISON_CHUNK_BYTES as u64)
                .read_to_end(&mut actual_chunk)?;
            Read::by_ref(&mut expected)
                .take(COMPARISON_CHUNK_BYTES as u64)
                .read_to_end(&mut expected_chunk)?;
            assert!(
                actual_chunk == expected_chunk,
                "mock delivery input changed"
            );
            if actual_chunk.is_empty() {
                break;
            }
        }
    }
    let history = common::read_codex_session_history_events_for_runtime(&runtime)?;
    let inputs = history
        .iter()
        .filter(|event| event["type"] == "mock.app_server.input")
        .collect::<Vec<_>>();
    assert_eq!(inputs.len(), 1);
    assert_eq!(inputs[0]["text"], runtime.config.prompt);
    assert!(
        !history
            .iter()
            .any(|event| common::contains_json_text(event, "for delivery"))
    );
    for original in &original_collaborations {
        let item_id = original["id"]
            .as_str()
            .ok_or("collaboration item omitted id")?;
        let item = &debug_item(&debug_events, item_id)?["item"];
        assert_eq!(item["type"], "collab_agent_tool_call");
        assert_eq!(item["tool"], "wait");
        assert_eq!(item["status"], original["status"]);
        assert_eq!(item["sender_thread_id"], original["senderThreadId"]);
        assert_eq!(item["receiver_thread_ids"], original["receiverThreadIds"]);
        assert_eq!(item["prompt"], Value::Null);
        assert_eq!(item["model"], Value::Null);
        assert_eq!(item["reasoning_effort"], Value::Null);
        let states = item["agents_states"]
            .as_object()
            .ok_or("missing child states")?;
        let original_states = original["agentsStates"]
            .as_object()
            .ok_or("missing original states")?;
        assert_eq!(states.len(), original_states.len());
        let mut reduced_messages = 0;
        for (child_id, state) in original_states {
            let actual = states.get(child_id).ok_or("child identity was lost")?;
            assert_eq!(actual["status"], state["status"]);
            if let Some(text) = state["message"].as_str().filter(|text| !text.is_empty()) {
                let actual_text = actual["message"].as_str().ok_or("child message was lost")?;
                assert!(!actual_text.contains(SECRET));
                if item_id == "fallback-collaboration" {
                    assert_eq!(actual_text, FALLBACK_MARKER);
                    reduced_messages += 1;
                } else if actual_text.contains(DELIVERY_MARKER) {
                    assert!(actual_text.starts_with("child-head-***-"));
                    assert!(actual_text.ends_with("-child-tail"));
                    reduced_messages += 1;
                } else {
                    assert_eq!(actual_text, text.replace(SECRET, "***"));
                }
            } else {
                assert_eq!(actual["message"], state["message"]);
            }
        }
        assert!(reduced_messages > 0);
    }
    drop(debug_events);

    let mut saw_local_collaborations = vec![false; original_collaborations.len()];
    let mut saw_local_agent = false;
    let mut saw_local_plan = false;
    let mut saw_local_multi_change = false;
    let mut saw_local_image = false;
    let expected_local_image = Value::Array(vec![owned_image(large_image)]);
    let mut reader = BufReader::with_capacity(
        1024 * 1024,
        std::fs::File::open(runtime.paths.agent_log_file())?,
    );
    let mut line = String::new();
    while {
        line.clear();
        reader.read_line(&mut line)? != 0
    } {
        let event: Value = serde_json::from_str(&line)?;
        let item_id = event.pointer("/item/id").and_then(Value::as_str);
        if let Some(index) = original_collaborations
            .iter()
            .position(|original| original["id"].as_str() == item_id)
            && !saw_local_collaborations[index]
        {
            assert_eq!(
                event["item"]["agents_states"],
                original_collaborations[index]["agentsStates"]
            );
            saw_local_collaborations[index] = true;
        }
        if item_id == Some("oversized-agent-message") && !saw_local_agent {
            let local_text = event["item"]["text"]
                .as_str()
                .ok_or("local agent message omitted text")?;
            assert!(local_text.len() > MAX_REQUEST_BYTES);
            assert!(local_text.contains(SECRET));
            assert!(!local_text.contains(DELIVERY_MARKER));
            saw_local_agent = true;
        }
        if event["type"] == "turn.plan.updated" && !saw_local_plan {
            assert_eq!(event["plan"].as_array().map(Vec::len), Some(75_000));
            assert!(!common::contains_json_text(&event, FALLBACK_MARKER));
            saw_local_plan = true;
        }
        if item_id == Some("oversized-multi-change") && !saw_local_multi_change {
            assert_eq!(event["item"]["changes"].as_array().map(Vec::len), Some(2));
            assert!(
                event["item"]["changes"]
                    .as_array()
                    .is_some_and(|changes| changes.iter().all(|change| {
                        change["diff"].as_str().is_some_and(|diff| {
                            diff.contains(SECRET) && !diff.contains(DELIVERY_MARKER)
                        })
                    }))
            );
            saw_local_multi_change = true;
        }
        if item_id == Some("large-image") && !saw_local_image {
            assert_eq!(event["item"]["output"], expected_local_image);
            saw_local_image = true;
        }
    }
    drop(reader);
    drop(line);
    for (seen, original) in saw_local_collaborations
        .into_iter()
        .zip(&original_collaborations)
    {
        assert!(
            seen,
            "local collaboration {} was not recorded",
            original["id"]
        );
    }
    assert!(saw_local_agent, "local agent message was not recorded");
    assert!(
        saw_local_plan,
        "local oversized plan update was not recorded"
    );
    assert!(
        saw_local_multi_change,
        "local multi-change was not recorded"
    );
    assert!(saw_local_image, "local large image was not recorded");
    let system_log = std::fs::read_to_string(runtime.paths.system_log_file())?;
    assert_eq!(
        system_log
            .matches("Codex event reduced for delivery")
            .count(),
        15
    );
    assert!(
        system_log
            .lines()
            .filter(|line| line.contains("Codex event reduced for delivery"))
            .all(|line| line.contains("[INFO]"))
    );
    assert!(system_log.contains("event_type=turn.plan.updated"));
    assert!(system_log.contains("fallback=true"));
    assert!(!system_log.contains(SECRET));
    assert!(!system_log.contains("agent-head"));
    assert!(!system_log.contains("large.txt"));

    Ok(())
}

fn collaboration_item(item_id: &str, child_count: usize, repetitions: usize) -> Value {
    let message = format!(
        "child-head-{SECRET}-{}-child-tail",
        "α\"\\\n".repeat(repetitions)
    );
    let mut states = serde_json::Map::new();
    for index in 0..child_count {
        states.insert(
            format!("child-{index:02}"),
            serde_json::json!({"status": "errored", "message": message}),
        );
    }
    states.insert(
        "null-child".into(),
        serde_json::json!({"status": "running", "message": null}),
    );
    states.insert(
        "empty-child".into(),
        serde_json::json!({"status": "completed", "message": ""}),
    );
    let receivers = states.keys().collect::<Vec<_>>();
    Value::Object(serde_json::Map::from_iter([
        ("id".into(), item_id.into()),
        ("type".into(), "collabAgentToolCall".into()),
        ("tool".into(), "wait".into()),
        ("status".into(), "completed".into()),
        ("senderThreadId".into(), "parent".into()),
        ("receiverThreadIds".into(), serde_json::json!(receivers)),
        ("prompt".into(), Value::Null),
        ("model".into(), Value::Null),
        ("reasoningEffort".into(), Value::Null),
        ("agentsStates".into(), Value::Object(states)),
    ]))
}

#[test]
fn owned_codex_collaboration_fixture_preserves_canonical_bytes() {
    for (child_count, repetitions) in [(0, 0), (1, 2), (9, 3), (10, 3), (11, 3)] {
        let message = format!(
            "child-head-{SECRET}-{}-child-tail",
            "α\"\\\n".repeat(repetitions)
        );
        let mut states = serde_json::Map::new();
        for index in 0..child_count {
            states.insert(
                format!("child-{index:02}"),
                serde_json::json!({"status":"errored", "message":message}),
            );
        }
        states.insert(
            "null-child".into(),
            serde_json::json!({"status":"running", "message":null}),
        );
        states.insert(
            "empty-child".into(),
            serde_json::json!({"status":"completed", "message":""}),
        );
        let receivers = states.keys().collect::<Vec<_>>();
        let expected = serde_json::json!({
            "id":"fixture", "type":"collabAgentToolCall", "tool":"wait", "status":"completed",
            "senderThreadId":"parent", "receiverThreadIds":receivers,
            "prompt":null, "model":null, "reasoningEffort":null, "agentsStates":states,
        });
        assert_eq!(
            collaboration_item("fixture", child_count, repetitions).to_string(),
            expected.to_string()
        );
        assert_eq!(
            serde_json::to_string(&DeliveryItem(&collaboration_item(
                "fixture",
                child_count,
                repetitions
            )))
            .unwrap(),
            expected.to_string()
        );
    }
    for item in [
        Value::Null, serde_json::json!([]), serde_json::json!({}),
        serde_json::json!({"agentsStates":{}}),
        serde_json::json!({"extra":"你好\"\\\n\0", "agentsStates":null}),
        serde_json::json!({"agentsStates":[{"message":"text"}], "extra":[null,true]}),
        serde_json::json!({"agentsStates":{"a":{"message":true},"b":{"message":true}}}),
        serde_json::from_str(r#"{"agentsStates":{"a":{"status":"x","message":"你好\"\\\n\u0000"},"b":{"message":"你好\"\\\n\u0000","status":"x"},"c":{"message":null},"d":{"message":""}}}"#).unwrap(),
        serde_json::from_str(r#"{"agentsStates":{"a":{"nested":{"z":1,"a":2}},"b":{"nested":{"a":2,"z":1}}}}"#).unwrap(),
    ] {
        assert_eq!(serde_json::to_string(&DeliveryItem(&item)).unwrap(), item.to_string());
    }
}

fn debug_item<'a>(events: &'a [Value], item_id: &str) -> Result<&'a Value, String> {
    events
        .iter()
        .find(|event| event.pointer("/item/id").and_then(Value::as_str) == Some(item_id))
        .ok_or_else(|| format!("missing item {item_id}"))
}

fn debug_items<'a>(events: &'a [Value], item_id: &str) -> Vec<&'a Value> {
    events
        .iter()
        .filter(|event| event.pointer("/item/id").and_then(Value::as_str) == Some(item_id))
        .collect()
}
