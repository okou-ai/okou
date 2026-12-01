//! Oversized upload copies must preserve successful execution and native history.

use crate::common;

use base64::Engine as _;
use serde::Serialize as _;
use serde_json::{Value, json};
use std::io::{BufRead, BufReader, BufWriter, Read, Seek, Write};
use std::time::Duration;
use tokio::process::Command;

const LIMIT: usize = 4 * 1024 * 1024;
const SESSION_ID: &str = "00000000-0000-4000-8000-000000000042";
const SECRET: &str = "oversized-delivery-secret";
const REPEATED_TEXT_UNIT: &str = "你\"\\\n";
const REPEATED_TEXT_MARKER: &str = "@CLAUDE_OVERSIZED_TEXT_BODY@";

fn large_text_template(label: &str) -> Value {
    Value::String(format!(
        "head-{label}-{SECRET}-{REPEATED_TEXT_MARKER}-tail-{label}"
    ))
}

struct RepeatedText<'a>(&'a str);

impl serde_json::ser::Formatter for RepeatedText<'_> {
    fn write_string_fragment<W: ?Sized + Write>(
        &mut self,
        writer: &mut W,
        fragment: &str,
    ) -> std::io::Result<()> {
        if let Some((prefix, suffix)) = fragment.split_once(REPEATED_TEXT_MARKER) {
            write!(writer, "{prefix}{}{suffix}", self.0)
        } else {
            writer.write_all(fragment.as_bytes())
        }
    }
}

#[tokio::test]
async fn oversized_claude_events_are_reduced_or_skipped_while_run_completes()
-> Result<(), Box<dyn std::error::Error>> {
    common::ensure_canonical_workspace_for_test()?;
    let mock = common::build_and_locate_mock()?;
    let tmp = tempfile::tempdir()?;
    let home = tmp.path().join("home");
    let runtime_dir = tmp.path().join("runtime");
    std::fs::create_dir_all(&home)?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let mut text = json!({"type":"assistant","message":{"id":"text","role":"assistant","usage":{"input_tokens":7},"content":[{"type":"text","text":null}]}});
    text["message"]["content"][0]["text"] = large_text_template("text");
    let mut input = json!({"type":"assistant","message":{"id":"input","role":"assistant","content":[{"type":"tool_use","id":"tool-1","name":"Read","input":{"path":null}}]}});
    input["message"]["content"][0]["input"]["path"] = large_text_template("input");
    let mut output = json!({"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tool-1","is_error":true,"content":null}]}});
    output["message"]["content"][0]["content"] = large_text_template("output");
    let mut image = json!({"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tool-2","content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":null}}]}]}});
    image["message"]["content"][0]["content"][0]["source"]["data"] =
        Value::String(common::delivery_image::png_base64(1024, 1024)?);
    let mut irreducible = json!({"type":"assistant","message":{"id":null,"role":"assistant","content":[{"type":"text","text":"protected identity cannot be truncated"}]}});
    irreducible["message"]["id"] = Value::String("protected-identity-".repeat(LIMIT / 16));
    let mut result = json!({"type":"result","subtype":"success","session_id":SESSION_ID,"is_error":false,"usage":{"input_tokens":7,"output_tokens":9},"result":null});
    result["result"] = large_text_template("result");
    let mut tail = json!({"type":"result","subtype":"success","session_id":SESSION_ID,"is_error":false,"result":"final native result","protectedMetadata":null});
    tail["protectedMetadata"] = Value::String("protected-tail-".repeat(LIMIT / 12));
    // Keep the complete output fixture out of the unrelated input prompt.
    let source_path = tmp.path().join("original.jsonl");
    {
        let mut events = BufWriter::with_capacity(64 * 1024, std::fs::File::create(&source_path)?);
        // Escape one repetition with Serde. The formatter inserts its repeated
        // contents inside the four template strings, so omit the outer quotes.
        let unit = serde_json::to_string(REPEATED_TEXT_UNIT)?;
        let repeated_text = unit[1..unit.len() - 1].repeat(LIMIT / REPEATED_TEXT_UNIT.len());
        for event in [
            json!({"type":"system","subtype":"init","session_id":SESSION_ID,"model":"mock-claude"}),
            json!({"type":"assistant","message":{"id":"ordinary","role":"assistant","content":[{"type":"text","text":"ordinary text"}]}}),
            text,
            input,
            output,
            image,
            irreducible,
            json!({"type":"assistant","message":{"id":"latest","role":"assistant","content":[{"type":"text","text":"later output survives the gap"}]}}),
            result,
            tail,
        ] {
            event.serialize(&mut serde_json::Serializer::with_formatter(
                &mut events,
                RepeatedText(&repeated_text),
            ))?;
            events.write_all(b"\n")?;
        }
        events.flush()?;
    }
    let input_path = tmp.path().join("mock-output.jsonl");
    std::fs::copy(&source_path, &input_path)?;
    let payload = common::write_run_payload_file_for_test(
        &runtime_dir,
        &guest_contracts::env::RunPayload {
            prompt: format!(
                "@ECHO-FILE@\n{}",
                input_path.to_str().ok_or("mock input path is not UTF-8")?
            ),
            secret_values: base64::engine::general_purpose::STANDARD.encode(SECRET),
            ..Default::default()
        },
    )?;
    let run_id = "claude-oversized-success";
    let paths = guest_agent::paths::GuestPaths::from_runtime_dir(runtime_dir.clone());
    let output = common::command_output_with_timeout(
        Command::new(env!("CARGO_BIN_EXE_guest-agent"))
            .env_clear()
            .env("PATH", "/usr/local/bin:/usr/bin:/bin")
            .env("SHELL", "/bin/sh")
            .env("HOME", &home)
            .env("OKOU_TEST_CLAUDE_CONFIG_DIR", home.join(".claude"))
            .env(guest_contracts::env::CLI_AGENT_TYPE_ENV, "claude-code")
            .env(guest_contracts::env::USE_MOCK_CLAUDE_ENV, "true")
            .env(guest_contracts::env::CANONICAL_MOCK_CLAUDE_PATH_ENV, mock)
            .env(guest_contracts::env::RUN_ID_ENV, run_id)
            .env(
                guest_contracts::env::CANONICAL_API_URL_ENV,
                &server.base_url,
            )
            .env(guest_contracts::env::CANONICAL_API_TOKEN_ENV, "test-token")
            .env(guest_contracts::env::CANONICAL_DEBUG_RUN_ENV, "1")
            .env(
                guest_contracts::env::CANONICAL_SANDBOX_ID_ENV,
                "00000000-0000-4000-8000-000000000abc",
            )
            .env(
                guest_contracts::env::CANONICAL_RUN_PAYLOAD_FILE_ENV,
                payload,
            )
            .env(
                guest_contracts::runtime_paths::CANONICAL_GUEST_RUNTIME_DIR_ENV,
                runtime_dir,
            ),
        Duration::from_secs(30),
        "oversized event delivery prevented successful completion",
    )
    .await?;
    let stderr = String::from_utf8(output.stderr)?;
    assert_eq!(output.status.code(), Some(0), "{stderr}");
    for sequence in [6, 9] {
        assert!(
            stderr.contains(&format!(
                "Discarding oversized Claude Code event at sequence {sequence}"
            )),
            "{stderr}"
        );
    }
    assert!(!stderr.contains(SECRET));
    assert!(!stderr.contains("protected-identity-"));
    assert!(!stderr.contains("protected-tail-"));

    // The process has exited after delivery drained; requests precede responses.
    let requests = server.into_requests()?;
    let mut delivered = Vec::new();
    let mut completions = Vec::new();
    for request in requests {
        if request.path == "/api/webhooks/run/events" {
            assert!(request.body.len() <= LIMIT);
            assert!(!request.body.contains(SECRET));
            let mut body: Value = serde_json::from_str(&request.body)?;
            delivered.append(body["events"].as_array_mut().ok_or("missing events")?);
        } else if request.path == "/api/webhooks/run/complete" {
            completions.push(serde_json::from_str::<Value>(&request.body)?);
        }
    }
    assert_eq!(
        delivered
            .iter()
            .map(|event| event["sequenceNumber"].as_u64())
            .collect::<Vec<_>>(),
        [0, 1, 2, 3, 4, 5, 7, 8].map(Some)
    );
    assert_eq!(
        delivered[1]["message"]["content"][0]["text"],
        "ordinary text"
    );
    for (index, path, label) in [
        (2, "/message/content/0/text", "text"),
        (3, "/message/content/0/input/path", "input"),
        (4, "/message/content/0/content", "output"),
        (7, "/result", "result"),
    ] {
        let text = delivered[index]
            .pointer(path)
            .and_then(Value::as_str)
            .ok_or("reduced content missing")?;
        assert!(text.starts_with(&format!("head-{label}-***-")));
        assert!(text.ends_with(&format!("-tail-{label}")));
        assert!(text.contains("bytes truncated for delivery"));
    }
    assert_eq!(delivered[3]["message"]["content"][0]["id"], "tool-1");
    assert_eq!(delivered[3]["message"]["content"][0]["name"], "Read");
    assert_eq!(
        delivered[4]["message"]["content"][0]["tool_use_id"],
        "tool-1"
    );
    assert_eq!(delivered[4]["message"]["content"][0]["is_error"], true);
    assert_eq!(
        delivered[5]["message"]["content"][0]["tool_use_id"],
        "tool-2"
    );
    assert_eq!(
        delivered[5]["message"]["content"][0]["content"][0],
        json!({"type":"text","text":"[image omitted for delivery]"})
    );
    assert_eq!(
        delivered[6]["message"]["content"][0]["text"],
        "later output survives the gap"
    );
    assert_eq!(delivered[7]["is_error"], false);
    assert_eq!(
        delivered[7]["usage"],
        json!({"input_tokens":7,"output_tokens":9})
    );
    assert_eq!(completions.len(), 1);
    assert_eq!(completions[0]["exitCode"], 0);
    assert_eq!(completions[0]["lastEventSequence"], 8);
    assert_eq!(
        completions[0]["completion"]["cliAgentSessionId"],
        SESSION_ID
    );
    let native = home
        .join(".claude/projects/-home-user-workspace")
        .join(format!("{SESSION_ID}.jsonl"));
    // Compare every original byte and both EOFs with bounded reusable buffers.
    const CHUNK_BYTES: usize = 64 * 1024;
    let mut actual_chunk = Vec::with_capacity(CHUNK_BYTES);
    let mut expected_chunk = Vec::with_capacity(CHUNK_BYTES);
    let mut expected = std::fs::File::open(&source_path)?;
    let mut files = [
        (&input_path, std::fs::File::open(&input_path)?),
        (&native, std::fs::File::open(&native)?),
    ];
    loop {
        expected_chunk.clear();
        Read::by_ref(&mut expected)
            .take(CHUNK_BYTES as u64)
            .read_to_end(&mut expected_chunk)?;
        for (path, actual) in &mut files {
            actual_chunk.clear();
            Read::by_ref(actual)
                .take(CHUNK_BYTES as u64)
                .read_to_end(&mut actual_chunk)?;
            assert!(actual_chunk == expected_chunk, "{} changed", path.display());
        }
        if expected_chunk.is_empty() {
            break;
        }
    }
    // Index complete UTF-8 log lines without retaining the complete log.
    // Membership remains independent of log order and duplicate source lines.
    let mut log = BufReader::new(std::fs::File::open(paths.agent_log_file())?);
    let mut spans = Vec::new();
    let mut offset = 0;
    let mut line = String::new();
    loop {
        let bytes = log.read_line(&mut line)?;
        if bytes == 0 {
            break;
        }
        spans.push((offset, line.lines().next().ok_or("missing log line")?.len()));
        offset += bytes as u64;
        line.clear();
    }
    let mut log = log.into_inner();
    let mut source = BufReader::new(std::fs::File::open(source_path)?);
    actual_chunk.resize(CHUNK_BYTES, 0);
    while source.read_line(&mut line)? != 0 {
        let expected = line.lines().next().ok_or("missing source line")?;
        let mut found = false;
        for &(offset, length) in &spans {
            if length != expected.len() {
                continue;
            }
            log.seek(std::io::SeekFrom::Start(offset))?;
            let mut equal = true;
            for expected in expected.as_bytes().chunks(actual_chunk.len()) {
                let actual = &mut actual_chunk[..expected.len()];
                log.read_exact(actual)?;
                if actual != expected {
                    equal = false;
                    break;
                }
            }
            if equal {
                found = true;
                break;
            }
        }
        assert!(found, "original Claude message was not recorded");
        line.clear();
    }
    Ok(())
}
