//! Real RPC stdout -> projection -> canonical
//! sequencing/masking -> bounded sender/HTTP. The official session is immutable.
use common::delivery_image;
use guest_agent_tests as common;

use base64::Engine as _;
use guest_agent::env::{GuestConfig, GuestConfigRaw};
use guest_agent::masker::SecretMasker;
use guest_agent::paths::GuestPaths;
use guest_agent::run_context::GuestRuntime;
use serde_json::{Value, json};
use std::io::{BufRead, BufReader, BufWriter, Read, Write};
use std::os::unix::fs::PermissionsExt;
use std::time::Duration;

const LIMIT: usize = 4 * 1024 * 1024;
const SECRET: &str = "delivery-secret-value";
const NOTICE: &str = "[event content truncated for delivery]";

fn message_end(message: serde_json::Map<String, Value>) -> Value {
    Value::Object(serde_json::Map::from_iter([
        ("type".into(), "message_end".into()),
        ("message".into(), Value::Object(message)),
    ]))
}

fn assistant(id: &str, content: Value, failed: bool) -> Value {
    let mut message = serde_json::Map::from_iter([
        ("role".into(), "assistant".into()),
        ("responseId".into(), id.into()),
        ("content".into(), content),
        ("model".into(), "test-model".into()),
        (
            "usage".into(),
            json!({"input":11,"output":7,"cacheRead":3,"cacheWrite":2}),
        ),
        (
            "stopReason".into(),
            if failed { "error" } else { "stop" }.into(),
        ),
        ("timestamp".into(), 1.into()),
    ]);
    if failed {
        message.insert("errorMessage".into(), "API Error: Overloaded".into());
    }
    message_end(message)
}

fn tool_result(id: &str, content: Value, failed: bool) -> Value {
    message_end(serde_json::Map::from_iter([
        ("role".into(), "toolResult".into()),
        ("toolCallId".into(), id.into()),
        ("toolName".into(), "read".into()),
        ("isError".into(), failed.into()),
        ("content".into(), content),
        ("timestamp".into(), 2.into()),
    ]))
}

fn text_content(text: String) -> Value {
    Value::Array(vec![Value::Object(serde_json::Map::from_iter([
        ("type".into(), "text".into()),
        ("text".into(), Value::String(text)),
    ]))])
}

#[test]
fn owned_pi_message_fixtures_preserve_canonical_bytes() {
    for content in [
        json!([]),
        json!([{"type":"text","text":"你好\"\\\n\0"}]),
        json!([
            {"type":"toolCall","id":"nested","arguments":{"values":[null,true,19]}},
            {"type":"image","mimeType":"image/png","data":"synthetic"}
        ]),
    ] {
        for failed in [false, true] {
            let mut original_message = json!({
                "role":"assistant", "responseId":"message", "content":content,
                "model":"test-model", "usage":{"input":11,"output":7,"cacheRead":3,"cacheWrite":2},
                "stopReason":if failed {"error"} else {"stop"}, "timestamp":1
            });
            if failed {
                original_message["errorMessage"] = json!("API Error: Overloaded");
            }
            let expected = json!({"type":"message_end", "message":original_message});
            assert_eq!(
                assistant("message", content.clone(), failed).to_string(),
                expected.to_string()
            );
            let expected = json!({"type":"message_end", "message":{
                "role":"toolResult", "toolCallId":"tool", "toolName":"read", "isError":failed,
                "content":content, "timestamp":2
            }});
            assert_eq!(
                tool_result("tool", content.clone(), failed).to_string(),
                expected.to_string()
            );
        }
    }
}

fn image(data: impl Into<String>) -> Value {
    Value::Object(serde_json::Map::from_iter([
        ("type".into(), "image".into()),
        ("mimeType".into(), "image/png".into()),
        ("data".into(), Value::String(data.into())),
    ]))
}

#[test]
fn borrowed_pi_image_fixture_preserves_canonical_bytes() {
    for data in ["", "AA==", "你好\"\\\n\0"] {
        assert_eq!(
            Value::Array(vec![image(data), image(data.to_owned())]).to_string(),
            json!([
                {"type":"image", "mimeType":"image/png", "data":data},
                {"type":"image", "mimeType":"image/png", "data":data}
            ])
            .to_string()
        );
    }
}

fn tool_call_content(id: &str, arguments: Value) -> Value {
    Value::Array(vec![Value::Object(serde_json::Map::from_iter([
        ("type".into(), "toolCall".into()),
        ("id".into(), id.into()),
        ("name".into(), "read".into()),
        ("arguments".into(), arguments),
    ]))])
}

#[test]
fn owned_pi_tool_call_fixture_preserves_canonical_bytes() {
    for arguments in [
        Value::Null,
        json!({}),
        json!({"path":"你好\"\\\n\0", "values":[0, "", null]}),
        json!({"z-field":"last", "a-field":{"nested":[true, 7]}}),
    ] {
        for id in ["", "tool-input-id", "你好\"\\\n\0"] {
            let expected = json!([{
                "type":"toolCall", "id":id, "name":"read", "arguments":arguments
            }]);
            assert_eq!(
                tool_call_content(id, arguments.clone()).to_string(),
                expected.to_string()
            );
        }
    }
}

#[tokio::test]
async fn pi_rpc_bounds_delivery_and_preserves_truth_and_originals()
-> Result<(), Box<dyn std::error::Error>> {
    let small_image = delivery_image::png_base64(1, 1)?;
    let half_image = delivery_image::png_base64(1024, 512)?;
    let large_image = delivery_image::png_base64(1024, 1024)?;
    assert!(large_image.len() > LIMIT);
    assert!(half_image.len() < LIMIT && half_image.len() * 2 > LIMIT);
    let text = format!(
        "text-head-{SECRET}-{}-text-tail",
        "你好\"\\\n".repeat(450_000)
    );
    let input = format!("input-head-{SECRET}-{}-input-tail", "x".repeat(LIMIT));
    // Numeric values reach the traversal bound without becoming reduction
    // candidates. The final string makes the event oversized after that bound.
    let mut structure_values = vec![json!(0); 4_100];
    structure_values.push(Value::String("x".repeat(LIMIT)));
    let messages = vec![
        assistant(
            "small",
            json!([{"type":"text","text":"unchanged small event"}]),
            false,
        ),
        assistant("large", json!([{"type":"text","text":text}]), false),
        assistant(
            "split-text",
            json!([
                {"type":"text","text":"first block"}, {"type":"text","text":"last block"}
            ]),
            false,
        ),
        assistant(
            "tool-input",
            tool_call_content("tool-input-id", json!({"path":input})),
            false,
        ),
        assistant(
            "aggregate",
            tool_call_content(
                "aggregate-id",
                Value::Object(
                    (0..32)
                        .map(|i| (format!("field-{i:02}"), Value::String("a".repeat(140_000))))
                        .collect(),
                ),
            ),
            false,
        ),
        assistant(
            "structure",
            tool_call_content(
                "structure-id",
                Value::Object(serde_json::Map::from_iter([(
                    "values".into(),
                    Value::Array(structure_values),
                )])),
            ),
            false,
        ),
        tool_result("tool-input-id", text_content(text), true),
        tool_result(
            "small-image",
            Value::Array(vec![image(small_image.as_str())]),
            false,
        ),
        tool_result("large-image", Value::Array(vec![image(large_image)]), true),
        tool_result(
            "aggregate-images",
            Value::Array(vec![
                image(half_image.as_str()),
                image(half_image.as_str()),
                image(small_image.as_str()),
            ]),
            false,
        ),
        assistant("terminal", json!([{"type":"text","text":input}]), false),
    ];
    let failed = [assistant(
        "failed",
        json!([{"type":"text","text":input}]),
        true,
    )];
    let mut failed_terminal = assistant("failed-terminal", text_content(input), true);
    failed_terminal["message"]
        .as_object_mut()
        .unwrap()
        .remove("errorMessage");
    let failed_terminal = [failed_terminal];
    for (messages, failed) in [
        (messages.as_slice(), false),
        (failed.as_slice(), true),
        (failed_terminal.as_slice(), true),
    ] {
        let PiDelivery {
            result,
            config,
            delivered,
            log,
        } = deliver_pi_rpc(messages, &[SECRET]).await?;
        assert!(result.control_error.is_none(), "{:?}", result.control_error);
        assert_eq!(result.exit_code, if failed { 1 } else { 0 });
        let terminal = delivered.last().ok_or("missing terminal")?;
        assert_eq!(terminal["type"], "result");
        assert_eq!(terminal["is_error"], failed);
        assert!(
            !delivered
                .iter()
                .any(|event| common::contains_json_text(event, SECRET))
        );
        let reductions = log
            .lines()
            .filter(|line| line.contains("Pi event reduced for delivery"))
            .collect::<Vec<_>>();
        assert_eq!(
            reductions.len(),
            delivered
                .iter()
                .filter(|event| common::contains_json_text(event, "for delivery"))
                .count()
        );
        assert!(reductions.iter().all(|line| line.contains("[INFO]")
            && !line.contains("[WARN]")
            && !line.contains("[ERROR]")));
        for sentinel in [SECRET, "text-head", "input-head", "base64", "image/png"] {
            assert!(reductions.iter().all(|line| !line.contains(sentinel)));
        }
        if failed {
            assert!(log.contains("[WARN]") && log.contains("Pi JSONL failure result"));
            let failure = guest_agent::failure_diagnostics::cli_nonzero_failure_for_config(
                &config, None, &result,
            );
            assert_eq!(
                failure.diagnostic.failure_detail_source,
                Some(guest_contracts::diagnostics::FailureDetailSource::PiResult)
            );
            if messages[0]["message"].get("errorMessage").is_some() {
                assert_eq!(terminal["result"], "API Error: Overloaded");
            } else {
                assert!(
                    terminal["result"]
                        .as_str()
                        .is_some_and(|text| text.contains("bytes truncated for delivery"))
                );
            }
            continue;
        }
        let find_message = |id: &str| {
            delivered
                .iter()
                .find(|e| e["message"]["id"] == id)
                .expect("message delivered")
        };
        let small = find_message("small");
        assert_eq!(
            small["message"],
            json!({"id":"small","role":"assistant","model":"test-model","usage":{"input_tokens":11,"output_tokens":7,"cache_read_input_tokens":3,"cache_creation_input_tokens":2},"content":[{"type":"text","text":"unchanged small event"}]})
        );
        let large = find_message("large");
        assert_eq!(large["message"]["usage"], small["message"]["usage"]);
        let large_text = large["message"]["content"][0]["text"]
            .as_str()
            .ok_or("missing text")?;
        assert!(
            large_text.starts_with("text-head-***-")
                && large_text.ends_with("-text-tail")
                && large_text.contains("bytes truncated for delivery")
        );
        let split = delivered
            .iter()
            .filter(|e| e["message"]["id"] == "split-text")
            .collect::<Vec<_>>();
        assert_eq!(split.len(), 2);
        assert_eq!(split[0]["message"]["content"][0]["text"], "first block");
        assert_eq!(split[1]["message"]["content"][0]["text"], "last block");
        let structure = &find_message("structure")["message"]["content"][0];
        assert_eq!(structure["id"], "structure-id");
        assert_eq!(structure["name"], "read");
        assert_eq!(structure["input"], json!({"_delivery_notice":NOTICE}));
        let tool = |id: &str| {
            &delivered
                .iter()
                .find(|e| e["message"]["content"][0]["tool_use_id"] == id)
                .expect("tool delivered")["message"]["content"][0]
        };
        assert_eq!(tool("tool-input-id")["is_error"], true);
        assert_eq!(
            tool("small-image")["content"][0]["source"]["data"],
            small_image
        );
        assert_eq!(tool("large-image")["is_error"], true);
        assert_eq!(
            tool("large-image")["content"],
            json!([{"type":"text","text":"[image omitted for delivery]"}])
        );
        assert_eq!(
            tool("aggregate-images")["content"][0],
            json!({"type":"text","text":"[image omitted for delivery]"})
        );
        assert_eq!(
            tool("aggregate-images")["content"][1]["source"]["data"],
            half_image
        );
        assert_eq!(
            tool("aggregate-images")["content"][2]["source"]["data"],
            small_image
        );
        assert!(
            terminal["result"]
                .as_str()
                .is_some_and(|s| s.contains("bytes truncated for delivery"))
        );
    }
    Ok(())
}

#[tokio::test]
async fn pi_rpc_skips_irreducible_events_and_delivers_later_output()
-> Result<(), Box<dyn std::error::Error>> {
    let messages = [
        assistant(
            "large",
            json!([{"type":"text","text":"x".repeat(LIMIT)}]),
            false,
        ),
        assistant(
            "later",
            json!([{"type":"text","text":"later output"}]),
            false,
        ),
    ];
    let delivery = deliver_pi_rpc_with_skips(&messages, &["message"], &[2]).await?;
    assert_eq!(delivery.result.exit_code, common::CLEAN_EXIT);
    assert!(delivery.result.control_error.is_none());
    assert_eq!(
        delivery.delivered[1]["***"]["content"][0]["text"],
        "later output"
    );
    assert_eq!(delivery.result.last_event_sequence, Some(4));
    assert!(
        delivery
            .log
            .contains("Discarding oversized Pi event at sequence 2")
    );
    Ok(())
}

struct PiDelivery {
    result: guest_agent::cli::CliExecutionResult,
    config: GuestConfig,
    delivered: Vec<Value>,
    log: String,
}

// Follow each envelope's map order, including preserve_order builds, while
// borrowing the complete canonical message instead of escaping it again.
struct MessageRecord<'a> {
    fields: &'a serde_json::Map<String, Value>,
    message: &'a serde_json::value::RawValue,
}

impl serde::Serialize for MessageRecord<'_> {
    fn serialize<S: serde::Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        use serde::ser::SerializeMap as _;
        let mut map = serializer.serialize_map(Some(self.fields.len()))?;
        for (name, value) in self.fields {
            if name == "message" {
                map.serialize_entry(name, self.message)?;
            } else {
                map.serialize_entry(name, value)?;
            }
        }
        map.end()
    }
}

fn write_session_record(
    output: impl Write,
    index: usize,
    message: &serde_json::value::RawValue,
) -> serde_json::Result<()> {
    let mut fields = serde_json::Map::new();
    fields.insert("type".into(), json!("message"));
    fields.insert("id".into(), json!(format!("message-{index}")));
    fields.insert(
        "parentId".into(),
        json!((index > 0).then(|| format!("message-{}", index - 1))),
    );
    fields.insert("timestamp".into(), json!("2026-09-11T00:00:00Z"));
    fields.insert("message".into(), Value::Null);
    serde_json::to_writer(
        output,
        &MessageRecord {
            fields: &fields,
            message,
        },
    )
}

#[test]
fn borrowed_session_record_preserves_canonical_bytes() -> Result<(), serde_json::Error> {
    let message = json!({"role":"assistant", "content":[{"text":"你好\"\\\n"}]});
    for index in [0, 1] {
        let original = json!({"type":"message","id":format!("message-{index}"),"parentId":if index == 0 {None} else {Some(format!("message-{}",index-1))},"timestamp":"2026-09-11T00:00:00Z","message":message});
        let mut actual = Vec::new();
        write_session_record(
            &mut actual,
            index,
            &serde_json::value::to_raw_value(&message)?,
        )?;
        assert_eq!(actual, original.to_string().as_bytes());
    }
    Ok(())
}

// Reuse the complete canonical message in both independent source streams.
// RawValue is produced by serde_json, never by hand-built JSON fragments.
fn write_delivery_records(
    rpc: &mut impl Write,
    session: &mut impl Write,
    messages: &[Value],
) -> Result<(), Box<dyn std::error::Error>> {
    for (index, event) in messages.iter().enumerate() {
        let fields = event.as_object().ok_or("RPC fixture must be an object")?;
        let message = serde_json::value::to_raw_value(&event["message"])?;
        serde_json::to_writer(
            &mut *rpc,
            &MessageRecord {
                fields,
                message: &message,
            },
        )?;
        rpc.write_all(b"\n")?;
        write_session_record(&mut *session, index, &message)?;
        session.write_all(b"\n")?;
    }
    Ok(())
}

#[test]
fn streamed_session_records_preserve_every_canonical_line() -> Result<(), Box<dyn std::error::Error>>
{
    for messages in [
        vec![],
        vec![Value::Null],
        vec![
            json!({}),
            json!({"role":"assistant", "content":[{"text":"你好\"\\\n\0"}]}),
        ],
        (0..12)
            .map(|index| json!({"index":index, "z-field":"last", "a-field":[true, null]}))
            .collect(),
    ] {
        let events = messages.iter().map(|message| json!({
            "type":"message_end", "message":message, "z-extra":"你好\"\\\n\0", "a-extra":[null, true]
        })).collect::<Vec<_>>();
        let mut rpc = b"existing-rpc-header\n".to_vec();
        let mut session = b"existing-session-header\n".to_vec();
        write_delivery_records(&mut rpc, &mut session, &events)?;
        let mut expected_rpc = String::from("existing-rpc-header\n");
        let mut expected_session = String::from("existing-session-header\n");
        for (index, event) in events.iter().enumerate() {
            expected_rpc.push_str(&event.to_string());
            expected_rpc.push('\n');
            let message = &event["message"];
            let original = json!({"type":"message","id":format!("message-{index}"),"parentId":if index == 0 {None} else {Some(format!("message-{}",index-1))},"timestamp":"2026-09-11T00:00:00Z","message":message});
            expected_session.push_str(&original.to_string());
            expected_session.push('\n');
        }
        assert_eq!(rpc, expected_rpc.as_bytes());
        assert_eq!(session, expected_session.as_bytes());
    }
    Ok(())
}

// The guest system-log override is process-global Rust state.
static DELIVERY_FIXTURE_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

async fn deliver_pi_rpc(
    messages: &[Value],
    secrets: &[&str],
) -> Result<PiDelivery, Box<dyn std::error::Error>> {
    deliver_pi_rpc_with_skips(messages, secrets, &[]).await
}

async fn deliver_pi_rpc_with_skips(
    messages: &[Value],
    secrets: &[&str],
    skipped: &[u32],
) -> Result<PiDelivery, Box<dyn std::error::Error>> {
    let _fixture_lock = DELIVERY_FIXTURE_LOCK.lock().await;
    let tmp = tempfile::tempdir()?;
    let mut server = common::ControlledHttpServer::start_without_recording().await?;
    let gate_path = tmp.path().join("delivery.sock");
    let gate = tokio::net::UnixListener::bind(&gate_path)?;
    let bin = tmp.path().join("bin");
    std::fs::create_dir_all(&bin)?;
    let events_path = tmp.path().join("rpc-events.jsonl");
    let session_id = uuid::Uuid::new_v4().to_string();
    let session_dir = api_contracts::generated::constants::runners::paths::CANONICAL_PI_SESSION_DIR;
    std::fs::create_dir_all(session_dir)?;
    let session_file = tempfile::Builder::new()
        .prefix("delivery-")
        .suffix(&format!("_{session_id}.jsonl"))
        .tempfile_in(session_dir)?;
    let session_path = session_file.path();
    let mut original = BufWriter::new(Vec::new());
    let mut session = BufWriter::new(serde_json::to_vec(
        &json!({"type":"session","version":3,"id":session_id,"timestamp":"2026-09-11T00:00:00Z","cwd":"/home/user/workspace"}),
    )?);
    session.write_all(b"\n")?;
    write_delivery_records(&mut original, &mut session, messages)?;
    let original = String::from_utf8(original.into_inner()?)?;
    assert!(original.lines().all(
        |line| line.len() < guest_contracts::stdout_framing::ORDINARY_CLI_STDOUT_MAX_LINE_BYTES
    ));
    std::fs::write(&events_path, &original)?;
    let session = String::from_utf8(session.into_inner()?)?;
    std::fs::write(session_path, &session)?;
    let commands_path = tmp.path().join("commands.jsonl");
    let okou = bin.join("okou");
    std::fs::write(&okou, include_str!("fixtures/pi_rpc_delivery.py"))?;
    std::fs::set_permissions(&okou, std::fs::Permissions::from_mode(0o700))?;
    let run_id = "00000000-0000-4000-8000-000000000124";
    let paths = GuestPaths::from_home(tmp.path(), run_id)?;
    let payload_path = common::write_run_payload_file_for_test(
        paths.runtime_dir(),
        &guest_contracts::env::RunPayload {
            prompt: "test bounded Pi delivery".into(),
            pi_launch_config: r#"{"schemaVersion":2}"#.into(),
            pi_model_config: "{}".into(),
            pi_session_id: session_id.clone(),
            secret_values: secrets
                .iter()
                .map(|secret| base64::engine::general_purpose::STANDARD.encode(secret))
                .collect::<Vec<_>>()
                .join(","),
            ..Default::default()
        },
    )?;
    let mut config = GuestConfig::from_raw(GuestConfigRaw {
        run_id: run_id.into(),
        api_url: server.base_url.clone(),
        api_token: "test-token".into(),
        cli_agent_type: "pi".into(),
        test_pi_cli_path: Some(okou.to_string_lossy().into_owned()),
        home: Some(tmp.path().to_string_lossy().into_owned()),
        run_payload_file: payload_path.to_string_lossy().into_owned(),
        guest_runtime_dir: Some(paths.runtime_dir().into()),
        ..Default::default()
    })?;
    config.user_env.extend([
        ("PATH".into(), format!("{}:/usr/bin:/bin", bin.display())),
        (
            "PI_EVENTS_PATH".into(),
            events_path.to_string_lossy().into_owned(),
        ),
        ("PI_SESSION_ID".into(), session_id),
        (
            "PI_DELIVERY_GATE".into(),
            gate_path.to_string_lossy().into_owned(),
        ),
        (
            "PI_SESSION_PATH".into(),
            session_path.to_string_lossy().into_owned(),
        ),
        (
            "PI_COMMANDS_PATH".into(),
            commands_path.to_string_lossy().into_owned(),
        ),
    ]);
    let runtime = GuestRuntime {
        http: guest_agent::http::HttpClient::with_api_config(
            &server.base_url,
            "test-token",
            run_id,
            Duration::ZERO,
        )?,
        config,
        paths,
        workload_containment: None,
        process_control_endpoint: None,
    };
    let _system_log = common::SystemLogOverrideGuard::set(runtime.paths.system_log_file());
    common::ensure_canonical_workspace_for_test()?;
    let masker = SecretMasker::from_config(&runtime.config);
    let mut sequence = 1u32;
    let ends = messages
        .iter()
        .map(|event| {
            sequence +=
                if event.pointer("/message/role").and_then(Value::as_str) == Some("assistant") {
                    event
                        .pointer("/message/content")
                        .and_then(Value::as_array)
                        .map_or(0, Vec::len) as u32
                } else {
                    1
                };
            sequence
        })
        .collect::<Vec<_>>();
    let mut request_bodies = Vec::new();
    let serving = async {
        use tokio::io::AsyncWriteExt;
        let (mut gate, _) = gate.accept().await?;
        let mut next = 0;
        loop {
            while let Some(end) = ends.get(next).filter(|end| skipped.contains(end)) {
                // A deliberate size skip has no HTTP response to release this
                // producer gate. Its warning is the documented loss receipt.
                common::wait_for_file_contains(
                    std::path::Path::new(runtime.paths.system_log_file()),
                    &format!("Discarding oversized Pi event at sequence {end}"),
                    Duration::from_secs(5),
                )
                .await?;
                gate.write_all(b"x").await?;
                next += 1;
            }
            let mut request = server.next_request(Duration::from_secs(10)).await?;
            let last = common::event_request_sequences(&request.request)?
                .into_iter()
                .max()
                .ok_or("empty event request")?;
            // Drop spare socket-read capacity before retaining the body.
            let body = std::mem::take(&mut request.request.body).into_boxed_str();
            request_bodies.push(body);
            request.respond(200)?;
            if ends.get(next).is_some_and(|end| last >= *end) {
                gate.write_all(b"x").await?;
                next += 1;
            }
            if last == sequence + 1 {
                break;
            }
        }
        Ok::<_, Box<dyn std::error::Error>>(())
    };
    let result = {
        let execution = common::execute_cli_for_runtime(&runtime, &masker, None);
        tokio::pin!(execution);
        tokio::time::timeout(Duration::from_secs(30), async {
            tokio::select! {
                result = &mut execution => Ok::<_,Box<dyn std::error::Error>>(result?),
                served = serving => { served?; Ok(execution.await?) }
            }
        })
        .await??
    };
    // The receipt count also includes complete requests left at the gate.
    assert_eq!(
        request_bodies.len(),
        server.request_count(),
        "every received Pi request must be observed"
    );
    let mut delivered = Vec::new();
    for body in request_bodies {
        assert!(body.len() <= LIMIT);
        let mut payload: Value = serde_json::from_str(&body)?;
        delivered.append(
            payload
                .get_mut("events")
                .and_then(Value::as_array_mut)
                .ok_or("missing events")?,
        );
    }
    assert_eq!(
        delivered
            .iter()
            .map(|e| e["sequenceNumber"].as_u64())
            .collect::<Vec<_>>(),
        (1..=sequence + 1)
            .filter(|sequence| !skipped.contains(sequence))
            .map(|sequence| Some(u64::from(sequence)))
            .collect::<Vec<_>>()
    );
    if result.control_error.is_none() {
        assert_eq!(
            result.last_event_sequence,
            delivered
                .last()
                .and_then(|event| event["sequenceNumber"].as_u64())
                .map(|sequence| sequence as u32)
        );
    } else {
        // Abort can win after HTTP receipt but before its response is observed.
        assert!(
            result.last_event_sequence
                <= delivered
                    .last()
                    .and_then(|event| event["sequenceNumber"].as_u64())
                    .map(|sequence| sequence as u32)
        );
    }
    // Compare each complete canonical file without allocating an observed copy.
    let mut buffer = vec![0; 64 * 1024];
    for (path, expected) in [
        (events_path.as_path(), original.as_bytes()),
        (session_path, session.as_bytes()),
    ] {
        let mut file = std::fs::File::open(path)?;
        for expected in expected.chunks(buffer.len()) {
            let actual = buffer
                .get_mut(..expected.len())
                .ok_or("canonical chunk exceeds comparison buffer")?;
            file.read_exact(actual)?;
            assert!(actual == expected, "{} changed", path.display());
        }
        assert_eq!(file.read(&mut [0])?, 0, "{}: extra bytes", path.display());
    }
    {
        let mut original_lines = original
            .lines()
            .map(|line| (line, false))
            .collect::<Vec<_>>();
        let capacity = original_lines
            .iter()
            .map(|(line, _)| line.len())
            .max()
            .unwrap_or(0);
        let mut line = String::with_capacity(capacity + 1);
        let mut local = BufReader::new(std::fs::File::open(runtime.paths.agent_log_file())?);
        while local.read_line(&mut line)? != 0 {
            let actual = line.lines().next().ok_or("missing Pi log line")?;
            assert!(
                !actual.contains("for delivery"),
                "delivery marker in local Pi log"
            );
            for (expected, found) in &mut original_lines {
                if actual == *expected {
                    *found = true;
                }
            }
            line.clear();
        }
        assert!(
            original_lines.iter().all(|(_, found)| *found),
            "original Pi message was not recorded"
        );
    }
    let commands = std::fs::read_to_string(commands_path)?;
    assert_eq!(commands.lines().count(), 2);
    assert!(!commands.contains("for delivery"));
    let log = std::fs::read_to_string(runtime.paths.system_log_file())?;
    Ok(PiDelivery {
        result,
        config: runtime.config,
        delivered,
        log,
    })
}
