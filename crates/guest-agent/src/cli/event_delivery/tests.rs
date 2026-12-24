use super::*;
use crate::env::Framework;
use httpmock::prelude::*;
use raw_http_test_support::clock::advance_timer_phase;
use serde_json::json;
use tokio::time::{self, Instant};

#[tokio::test]
async fn direct_debug_delivery_keeps_diagnostics_off_http() {
    let server = MockServer::start_async().await;
    let webhook = server
        .mock_async(|when, then| {
            when.method(POST).path("/api/webhooks/run/events");
            then.status(200);
        })
        .await;
    let http =
        HttpClient::with_api_config(server.base_url(), "test-token", "test-session", RETRY_DELAY)
            .unwrap();
    let mut runtime = EventDeliveryRuntime::start_with_options(
        http,
        "direct-debug",
        EventDeliveryOptions {
            debug_run: true,
            activity_snapshot_path: None,
        },
    )
    .unwrap();
    let (capture, captured) = crate::cli::debug_events::Sender::capture_event();
    runtime.sender.debug_events = Some(capture);
    runtime
        .sender()
        .try_send_for_framework(
            3,
            json!({"type": "item.completed", "item": {
                "type": "command_execution", "aggregated_output": "debug output"
            }}),
            Framework::Codex,
        )
        .unwrap();
    let captured = time::timeout(IO_TIMEOUT, captured).await.unwrap();
    let captured: serde_json::Value = serde_json::from_slice(&captured).unwrap();
    assert_eq!(captured["sequenceNumber"], 3);
    assert_eq!(runtime.pressure.pending_events(), 0);

    send(&runtime, 4);
    let report = time::timeout(IO_TIMEOUT, runtime.finish())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(report.last_acknowledged_sequence, Some(4));
    webhook.assert_calls_async(1).await;
}

#[tokio::test]
async fn diagnostic_event_can_fill_rpc_batch_without_http_envelope() {
    let server = MockServer::start_async().await;
    let webhook = server
        .mock_async(|when, then| {
            when.method(POST).path("/api/webhooks/run/events");
            then.status(200);
        })
        .await;
    let mut runtime = start(&server);
    let (capture, captured) = crate::cli::debug_events::Sender::capture_event();
    runtime.sender.debug_events = Some(capture);

    let max_event_bytes = runner_rpc_proto::debug_events::MAX_BATCH_BYTES - 1;
    let mut event = json!({
        "type": "item.completed",
        "sequenceNumber": 1,
        "item": { "type": "command_execution", "aggregated_output": "" }
    });
    let empty_bytes = serde_json::to_vec(&event).unwrap().len();
    event["item"]["aggregated_output"] = "x".repeat(max_event_bytes - empty_bytes).into();
    runtime
        .sender()
        .try_send_for_framework(1, event, Framework::Codex)
        .unwrap();

    let captured = time::timeout(IO_TIMEOUT, captured).await.unwrap();
    assert_eq!(captured.len(), max_event_bytes);
    time::timeout(IO_TIMEOUT, runtime.finish())
        .await
        .unwrap()
        .unwrap();
    webhook.assert_calls_async(0).await;
}

const RETRY_DELAY: Duration = Duration::from_secs(30);
const IO_TIMEOUT: Duration = Duration::from_secs(5);

fn send(runtime: &EventDeliveryRuntime, sequence: u32) {
    runtime
        .sender()
        .try_send_for_framework(
            sequence,
            json!({
                "type": "item.completed",
                "item": {"id": "message", "type": "agent_message", "text": "output"}
            }),
            Framework::Codex,
        )
        .unwrap();
}

fn start(server: &MockServer) -> EventDeliveryRuntime {
    let http =
        HttpClient::with_api_config(server.base_url(), "test-token", "test-session", RETRY_DELAY)
            .unwrap();
    EventDeliveryRuntime::start(http, "retry-close").unwrap()
}

async fn wait_for_completed_attempt(runtime: &EventDeliveryRuntime, attempt: u32) {
    time::timeout(IO_TIMEOUT, async {
        loop {
            let completed = {
                let progress = progress_guard(&runtime.progress);
                progress.active_batch.as_ref().is_some_and(|batch| {
                    batch.attempt_count == attempt && batch.active_attempt.is_none()
                })
            };
            if completed {
                return;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("HTTP response must be processed before advancing its retry timer");
}

async fn enter_backoff(runtime: &EventDeliveryRuntime) {
    send(runtime, 1);
    for attempt in 1..=3 {
        wait_for_completed_attempt(runtime, attempt).await;
        // On this current-thread runtime the worker cannot yield between
        // recording an HTTP 500 and arming its next timer. Attempts 1 and 2
        // arm HTTP's inner retry delay; attempt 3 arms the outer backoff.
        if attempt < 3 {
            advance_timer_phase(RETRY_DELAY).await;
        }
    }
}

fn assert_failed_batch(report: &EventDeliveryReport, acknowledged: Option<u32>) {
    assert_eq!(report.last_acknowledged_sequence, acknowledged);
    let diagnostic = report.diagnostic.as_ref().unwrap();
    assert_eq!(diagnostic.failed_batches, 1);
    assert_eq!(diagnostic.last_acknowledged_sequence, acknowledged);
    assert!(diagnostic.drain_timeout.is_none());
    let failed = diagnostic.first_failed_batch.as_ref().unwrap();
    assert_eq!((failed.first_sequence, failed.last_sequence), (1, 1));
    assert_eq!(failed.event_count, 1);
    assert_eq!(
        failed.response_state,
        EventDeliveryResponseState::AllHttpErrors
    );
    assert_eq!(failed.attempts.len(), 3);
}

#[tokio::test]
async fn singleton_event_starts_batch_without_collection_delay() {
    let server = MockServer::start_async().await;
    let delivered = server
        .mock_async(|when, then| {
            when.method(POST)
                .path("/api/webhooks/run/events")
                .json_body_includes(r#"{"events":[{"sequenceNumber":1}]}"#);
            then.status(200);
        })
        .await;
    let runtime = start(&server);

    time::pause();
    let admitted_at = Instant::now();
    send(&runtime, 1);
    tokio::task::yield_now().await;
    let elapsed = admitted_at.elapsed();
    let started_singleton = {
        let progress = progress_guard(&runtime.progress);
        progress.active_batch.as_ref().is_some_and(|batch| {
            batch.first_sequence == 1 && batch.last_sequence == 1 && batch.sequences.len() == 1
        }) || progress.total_batches == 1
    };
    time::resume();

    assert_eq!(
        elapsed,
        Duration::ZERO,
        "singleton admission must not elapse a collection timer"
    );
    assert!(
        started_singleton,
        "singleton event must start batch delivery immediately without waiting for more events or closure"
    );

    let report = time::timeout(IO_TIMEOUT, runtime.finish())
        .await
        .expect("singleton delivery should finish promptly")
        .unwrap();
    assert_eq!(report.last_acknowledged_sequence, Some(1));
    assert!(report.diagnostic.is_none());
    delivered.assert_calls_async(1).await;
}

#[tokio::test]
async fn finish_wakes_failed_batch_backoff_without_advancing_time() {
    let server = MockServer::start_async().await;
    let failed = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/events");
        then.status(500);
    });
    let runtime = start(&server);
    enter_backoff(&runtime).await;

    // All response I/O has completed. Close and join the worker while paused:
    // the original unconditional sleep would auto-advance by 30 seconds here.
    time::pause();
    let closed_at = Instant::now();
    let report = runtime.finish().await.unwrap();
    let elapsed = closed_at.elapsed();
    time::resume();

    assert_eq!(elapsed, Duration::ZERO);
    assert_failed_batch(&report, None);
    assert_eq!(report.diagnostic.as_ref().unwrap().total_batches, 1);
    failed.assert_calls_async(3).await;
}

#[tokio::test]
async fn close_during_backoff_drains_later_events_without_retrying_failed_batch() {
    let server = MockServer::start_async().await;
    let failed = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/events")
            .json_body_includes(r#"{"events":[{"sequenceNumber":1}]}"#);
        then.status(500);
    });
    let later = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/events")
            .json_body_includes(r#"{"events":[{"sequenceNumber":2}]}"#);
        then.status(200);
    });
    let runtime = start(&server);
    enter_backoff(&runtime).await;
    send(&runtime, 2);
    // Ordinary admission must not bypass backoff. Keep half the delay remaining
    // while letting any incorrectly awakened retry run on the real transport.
    advance_timer_phase(RETRY_DELAY / 2).await;
    tokio::task::yield_now().await;

    let report = time::timeout(IO_TIMEOUT, runtime.finish())
        .await
        .expect("closure must wake backoff and drain later accepted events")
        .unwrap();

    assert_failed_batch(&report, Some(2));
    let diagnostic = report.diagnostic.as_ref().unwrap();
    assert_eq!(diagnostic.total_events, 2);
    assert_eq!(diagnostic.total_batches, 2);
    failed.assert_calls_async(3).await;
    later.assert_calls_async(1).await;
}

#[tokio::test]
async fn backoff_expiry_retries_while_execution_continues() {
    let server = MockServer::start_async().await;
    let failed = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/events");
        then.status(500);
    });
    let runtime = start(&server);
    enter_backoff(&runtime).await;
    failed.assert_calls_async(3).await;
    failed.delete_async().await;
    let recovered = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/events")
            .json_body_includes(r#"{"events":[{"sequenceNumber":1}]}"#);
        then.status(200);
    });

    advance_timer_phase(RETRY_DELAY).await;
    time::timeout(IO_TIMEOUT, async {
        while recovered.calls_async().await != 1 {
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("backoff expiry must admit another HTTP cycle without closure");
    let report = time::timeout(IO_TIMEOUT, runtime.finish())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(report.last_acknowledged_sequence, Some(1));
    assert!(report.diagnostic.is_none());
    recovered.assert_calls_async(1).await;
}

#[test]
fn http_event_whitelist_admits_only_required_events() {
    assert!(should_deliver_event_over_http(&json!({
        "type": "thread.started",
        "thread_id": "thread-1"
    })));
    assert!(should_deliver_event_over_http(&json!({
        "type": "system",
        "subtype": "init",
        "session_id": "sess-1"
    })));
    assert!(!should_deliver_event_over_http(&json!({
        "type": "system",
        "subtype": "status"
    })));
    assert!(should_deliver_event_over_http(&json!({
        "type": "assistant",
        "message": { "content": [{ "type": "text", "text": "hello" }] }
    })));
    assert!(!should_deliver_event_over_http(&json!({
        "type": "assistant",
        "message": { "content": [{ "type": "text", "text": "   " }] }
    })));
    assert!(!should_deliver_event_over_http(&json!({
        "type": "assistant",
        "message": { "content": [{ "type": "tool_use", "id": "c1", "name": "bash", "input": {} }] }
    })));
    assert!(!should_deliver_event_over_http(&json!({
        "type": "user",
        "message": { "content": [{ "type": "tool_result", "tool_use_id": "c1", "content": "ok" }] }
    })));
    assert!(should_deliver_event_over_http(&json!({
        "type": "item.completed",
        "item": { "type": "agent_message", "text": "done" }
    })));
    assert!(!should_deliver_event_over_http(&json!({
        "type": "item.completed",
        "item": { "type": "command_execution", "command": "ls" }
    })));
    assert!(should_deliver_event_over_http(&json!({
        "type": "result",
        "result": "final text"
    })));
    assert!(should_deliver_event_over_http(&json!({
        "type": "result",
        "eventData": { "result": "nested final" }
    })));
    assert!(!should_deliver_event_over_http(&json!({
        "type": "result",
        "result": "   "
    })));
}

#[tokio::test]
async fn http_filters_tool_events_while_updating_local_activity() {
    let server = MockServer::start_async().await;
    let delivered = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/events");
        then.status(200);
    });
    let dir = tempfile::tempdir().unwrap();
    let snapshot_path = dir.path().join("activity-snapshot.json");
    let http =
        HttpClient::with_api_config(server.base_url(), "test-token", "test-session", RETRY_DELAY)
            .unwrap();
    let runtime = EventDeliveryRuntime::start_with_options(
        http,
        "http-tool-filter",
        EventDeliveryOptions {
            debug_run: false,
            activity_snapshot_path: Some(snapshot_path.clone()),
        },
    )
    .unwrap();

    // Filtered out from HTTP, but captured in local activity-snapshot.json.
    runtime
        .sender()
        .try_send_for_framework(
            1,
            json!({
                "type": "assistant",
                "message": {
                    "content": [{
                        "type": "tool_use",
                        "id": "call-1",
                        "name": "bash",
                        "input": { "command": "echo hi" }
                    }]
                }
            }),
            Framework::ClaudeCode,
        )
        .unwrap();
    // Delivered over HTTP AND captured in local activity-snapshot.json.
    runtime
        .sender()
        .try_send_for_framework(
            2,
            json!({
                "type": "assistant",
                "message": { "content": [{ "type": "text", "text": "visible reply" }] }
            }),
            Framework::ClaudeCode,
        )
        .unwrap();

    let report = time::timeout(IO_TIMEOUT, runtime.finish())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(report.last_acknowledged_sequence, Some(2));
    delivered.assert_calls_async(1).await;

    let snapshot: crate::activity_snapshot::ActivitySnapshot =
        serde_json::from_slice(&std::fs::read(&snapshot_path).unwrap()).unwrap();
    assert_eq!(snapshot.entries.len(), 2);
    assert_eq!(snapshot.entries[0].sequence, 1);
    assert_eq!(snapshot.entries[0].name, "bash");
    assert_eq!(snapshot.entries[1].sequence, 2);
    assert_eq!(snapshot.entries[1].excerpt, "visible reply");
}
