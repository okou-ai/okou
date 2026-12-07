//! Byte pressure drops the oldest pending event while preserving recent output.

use guest_agent_tests as common;

use common::json_fixture::JsonFieldTemplate;
use guest_agent::masker::SecretMasker;
use serde_json::json;
use std::io::{BufWriter, Write};
use std::time::Duration;

const EVENT_BYTES: usize = 2 * 1024 * 1024;
const EVENT_COUNT: usize = 16;

#[tokio::test]
async fn claude_code_event_delivery_byte_overload_keeps_recent_events()
-> Result<(), Box<dyn std::error::Error>> {
    let mock_cli = common::build_and_locate_mock()?;
    let tmp = tempfile::tempdir()?;
    let mut server = common::ControlledHttpServer::start_without_recording().await?;
    // One in-flight payload plus fifteen queued payloads crosses the byte budget;
    // fifteen queued payloads alone do not. This distinguishes queued-plus-in-flight
    // accounting from a queue-only implementation.
    let mut event = common::claude_text_event("x".repeat(EVENT_BYTES));
    event["index"] = json!(0);
    let event = JsonFieldTemplate::new(&event, "index")?;
    let input_path = tmp.path().join("mock-output.jsonl");
    {
        let mut events = BufWriter::new(std::fs::File::create(&input_path)?);
        for index in 0..EVENT_COUNT {
            event.write(&mut events, &index)?;
            events.write_all(b"\n")?;
        }
        serde_json::to_writer(
            &mut events,
            &json!({"type":"result","result":"byte-overload-finished"}),
        )?;
        events.flush()?;
    }
    let prompt = format!(
        "@ECHO-FILE@\n{}",
        input_path.to_str().ok_or("mock input path is not UTF-8")?
    );

    unsafe {
        common::setup_env_with_owned_prompt(&mock_cli, tmp.path(), prompt, 1, 1)?;
        std::env::set_var(
            guest_contracts::env::CANONICAL_API_URL_ENV,
            &server.base_url,
        );
        std::env::set_var(guest_contracts::env::CANONICAL_API_TOKEN_ENV, "test-token");
    }
    let runtime = common::guest_runtime_from_process_env()?;
    let _run_files = common::RunFilesGuard::new_for_paths(&runtime.paths);
    let system_log_file = tmp.path().join("system.log");
    let _system_log = common::SystemLogOverrideGuard::set(&system_log_file);

    let execution = tokio::spawn(async move {
        tokio::time::timeout(
            Duration::from_secs(10),
            common::execute_cli_for_runtime(
                &runtime,
                &SecretMasker::from_raw(""),
                common::spawn_dummy_heartbeat(),
            ),
        )
        .await
    });
    let first = server.next_request(Duration::from_secs(5)).await?;
    // Drain starts only after the CLI exits and its stdout is fully ingested.
    common::wait_for_file_contains(
        &system_log_file,
        "Event delivery drain started:",
        Duration::from_secs(5),
    )
    .await?;
    let mut delivered = common::event_request_sequences(&first.request)?;
    first.respond(200)?;
    while delivered.last() != Some(&(EVENT_COUNT as u32)) {
        let request = server.next_request(Duration::from_secs(5)).await?;
        delivered.extend(common::event_request_sequences(&request.request)?);
        request.respond(200)?;
    }
    assert_eq!(
        delivered.len(),
        EVENT_COUNT,
        "exactly the oldest pending event should be evicted"
    );
    assert_eq!(
        delivered
            .iter()
            .copied()
            .filter(|sequence| *sequence >= 2)
            .collect::<Vec<_>>(),
        (2..=EVENT_COUNT as u32).collect::<Vec<_>>()
    );
    let result = tokio::time::timeout(Duration::from_secs(5), execution).await???;
    let result = result?;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    assert!(result.control_error.is_none());
    assert_eq!(result.last_event_sequence, Some(EVENT_COUNT as u32));

    Ok(())
}
