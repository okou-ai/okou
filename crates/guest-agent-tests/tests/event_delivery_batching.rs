//! Healthy CLI backlog above 16 MiB should drain in ordered count- and byte-bounded batches.

use guest_agent_tests as common;

use common::json_fixture::JsonFieldTemplate;
use guest_agent::masker::SecretMasker;
use serde_json::{json, value::RawValue};
use std::collections::BTreeMap;
use std::io::{self, BufWriter, Write};
use std::time::Duration;

const SMALL_EVENT_COUNT: usize = 70;
const LARGE_EVENT_BYTES: usize = 2 * 1024 * 1024;
const LARGE_EVENT_COUNT: usize = 10;
const MAX_BATCH_EVENTS: usize = 32;
const MAX_BATCH_BYTES: usize = 4 * 1024 * 1024;

struct CapturedBatch {
    sequences: Vec<u32>,
    body_bytes: usize,
}

fn capture_batch(
    request: &common::RecordedRequest,
    run_id: &str,
) -> Result<CapturedBatch, Box<dyn std::error::Error>> {
    if request.path != "/api/webhooks/run/events" {
        return Err(io::Error::other(format!("unexpected request path: {}", request.path)).into());
    }
    if request.authorization.as_deref() != Some("Bearer test-token") {
        return Err(io::Error::other("event request omitted bearer authorization").into());
    }
    #[derive(serde::Deserialize)]
    struct ObservedBatch<'a> {
        #[serde(rename = "runId")]
        run_id: String,
        #[serde(borrow)]
        events: Vec<BTreeMap<String, &'a RawValue>>,
    }
    // Inspect metadata without owning the multi-MiB event content. Serde structs
    // also accept positional arrays, but the HTTP boundary requires an object.
    if !request.body.trim_start().starts_with('{') {
        return Err(io::Error::other("event request omitted events array").into());
    }
    let body: ObservedBatch<'_> = serde_json::from_str(&request.body)?;
    if body.run_id != run_id {
        return Err(io::Error::other("event request used the wrong run ID").into());
    }
    let sequences = body
        .events
        .iter()
        .map(|event| {
            let invalid = || io::Error::other("event omitted a u32 sequenceNumber");
            let sequence = event.get("sequenceNumber").ok_or_else(invalid)?;
            serde_json::from_str::<u32>(sequence.get()).map_err(|_| invalid())
        })
        .collect::<Result<Vec<_>, _>>()?;
    Ok(CapturedBatch {
        sequences,
        body_bytes: request.body.len(),
    })
}

#[tokio::test]
async fn claude_code_drains_healthy_backlog_in_bounded_fifo_batches()
-> Result<(), Box<dyn std::error::Error>> {
    let mock_cli = common::build_and_locate_mock()?;
    let tmp = tempfile::tempdir()?;
    let mut server = common::ControlledHttpServer::start_without_recording().await?;
    // Hold more than 16 MiB, but less than 32 MiB, behind the first HTTP response.
    let event = JsonFieldTemplate::new(
        &json!({
            "type": "assistant",
            "marker": "large-0",
            "content": "x".repeat(LARGE_EVENT_BYTES),
        }),
        "marker",
    )?;
    let input_path = tmp.path().join("mock-output.jsonl");
    {
        let mut events = BufWriter::new(std::fs::File::create(&input_path)?);
        for index in 0..SMALL_EVENT_COUNT {
            serde_json::to_writer(
                &mut events,
                &json!({ "type": "assistant", "index": index, "content": "small" }),
            )?;
            events.write_all(b"\n")?;
        }
        for index in 0..LARGE_EVENT_COUNT {
            event.write(&mut events, &format!("large-{index}"))?;
            events.write_all(b"\n")?;
        }
        serde_json::to_writer(
            &mut events,
            &json!({ "type": "result", "marker": "batching-sentinel" }),
        )?;
        events.flush()?;
    }
    let prompt = format!(
        "@ECHO-FILE@\n{}",
        input_path.to_str().ok_or("mock input path is not UTF-8")?
    );
    let total_events = SMALL_EVENT_COUNT + LARGE_EVENT_COUNT + 1;

    unsafe {
        common::setup_env_with_owned_prompt(&mock_cli, tmp.path(), prompt, 3, 1)?;
        std::env::set_var(
            guest_contracts::env::CANONICAL_API_URL_ENV,
            &server.base_url,
        );
        std::env::set_var(guest_contracts::env::CANONICAL_API_TOKEN_ENV, "test-token");
        std::env::set_var(guest_contracts::env::CANONICAL_DEBUG_RUN_ENV, "1");
    }
    let mut runtime = common::guest_runtime_from_process_env()?;
    let run_id = runtime.config.run_id.clone();
    runtime.http = guest_agent::http::HttpClient::with_api_config(
        &server.base_url,
        "test-token",
        &run_id,
        Duration::ZERO,
    )?;
    let agent_log_file = runtime.paths.agent_log_file().to_string();
    let _run_files = common::RunFilesGuard::new_for_paths(&runtime.paths);
    let system_log_file = tmp.path().join("system.log");
    let _system_log = common::SystemLogOverrideGuard::set(&system_log_file);

    let execution = tokio::spawn(async move {
        common::execute_cli_for_runtime(
            &runtime,
            &SecretMasker::from_raw(""),
            common::spawn_dummy_heartbeat(),
        )
        .await
    });

    let first_request = server.next_request(Duration::from_secs(5)).await?;
    cli_test_support::readiness::wait_for_appended_file_contains(
        std::path::Path::new(&agent_log_file),
        "batching-sentinel",
        Duration::from_secs(5),
    )
    .await?;
    let mut batches = vec![capture_batch(&first_request.request, &run_id)?];
    let mut delivered_events = batches[0].sequences.len();
    first_request.respond(200)?;

    while delivered_events < total_events {
        let request = server.next_request(Duration::from_secs(5)).await?;
        let batch = capture_batch(&request.request, &run_id)?;
        delivered_events += batch.sequences.len();
        batches.push(batch);
        request.respond(200)?;
    }

    let result = tokio::time::timeout(Duration::from_secs(5), execution)
        .await
        .expect("CLI should finish after all batches are acknowledged")??;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    assert_eq!(result.last_event_sequence, Some((total_events - 1) as u32));

    let sequences = batches
        .iter()
        .flat_map(|batch| batch.sequences.iter().copied())
        .collect::<Vec<_>>();
    assert_eq!(sequences, (0..total_events as u32).collect::<Vec<_>>());
    assert!(
        batches
            .iter()
            .any(|batch| batch.sequences.len() == MAX_BATCH_EVENTS),
        "the queued small-event burst should exercise the count boundary"
    );
    for batch in &batches {
        assert!(batch.sequences.len() <= MAX_BATCH_EVENTS);
        assert!(batch.body_bytes <= MAX_BATCH_BYTES);
        assert!(
            batch
                .sequences
                .iter()
                .filter(|&&sequence| {
                    (SMALL_EVENT_COUNT as u32..(SMALL_EVENT_COUNT + LARGE_EVENT_COUNT) as u32)
                        .contains(&sequence)
                })
                .count()
                <= 1,
            "each 2 MiB event should be delivered in a separate batch"
        );
    }

    let system_log = std::fs::read_to_string(system_log_file)?;
    assert!(system_log.contains("Event delivery request:"));
    assert!(system_log.contains("Event delivery complete:"));
    assert!(system_log.contains(&format!("events={total_events}")));
    assert!(system_log.contains("failed_requests=0"));
    assert!(system_log.contains("max_batch_events=32"));
    assert!(system_log.contains("max_pending_events="));
    assert!(system_log.contains("max_buffered_bytes="));

    Ok(())
}
