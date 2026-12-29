use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use guest_contracts::active_input::{ACTIVE_INPUT_CLOSED_DIAGNOSTIC, encode_active_input};
use raw_http_test_support::clock::advance_timer_phase;
use serde_json::{Value, json};
use tokio::time::Instant;
use tokio_util::{sync::CancellationToken, task::AbortOnDropHandle};
use tracing::Level;
use tracing_subscriber::prelude::*;

use crate::error::RunnerResult;
use crate::executor::agent_run::{AgentExecutionResult, RunControls, RunStart, run_in_sandbox};
use crate::executor::tests::support::{
    CapturedEvent, CapturedEvents, RUN_IN_SANDBOX_TEST_TIMEOUT, create_overridden_sandbox,
    minimal_context, test_executor_config, test_telemetry,
};
use crate::test_fixtures::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
use runner_provider::ApiClient;
use runner_provider::http::{HttpClient, HttpClientConfig};
use runner_provider::local_queue::{self, ActiveInputEntry, LocalQueue};
use runner_provider::{
    ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES, ActiveInputReaders, ActiveInputSource,
    identified_active_input_payload_len, local_active_input_event_id,
};
use runner_types::ids::RunId;
use runner_types::types::SandboxReuseResult;

const EVENT_ID: &str = "e6bc287d-8c08-464e-831a-cad771610157";
const READ_FAILED: &str = "active-input source read failed; waiting for the next wakeup";
// Long enough for an unwanted automatic read or forward to reach the fixture.
const NO_WAKEUP_WINDOW: Duration = Duration::from_millis(300);

fn input_response(input: Value) -> RawHttpAction {
    RawHttpAction::Respond(json_response(
        "200 OK",
        &json!({ "input": input }).to_string(),
    ))
}

fn next_input(prompt: &str) -> RawHttpAction {
    input_response(json!({ "eventId": EVENT_ID, "prompt": prompt }))
}

fn next_request_path(run_id: RunId) -> String {
    format!("GET /api/runners/runs/{run_id}/steerable-inputs/next ")
}

/// An API-sourced run whose Guest process stays alive until `finish`.
struct ApiRun {
    run_id: RunId,
    server: RawHttpTestServer,
    readers: ActiveInputReaders,
    cancel: CancellationToken,
    overrides: Arc<sandbox_mock::MockSandboxOverrides>,
    wait_gate: Arc<tokio::sync::Notify>,
    task: AbortOnDropHandle<RunnerResult<AgentExecutionResult>>,
}

impl ApiRun {
    async fn start(
        actions: Vec<RawHttpAction>,
        control_outcomes: Vec<sandbox::ProcessControlOutcome>,
    ) -> Self {
        let server = RawHttpTestServer::spawn(actions).await;
        let readers = ActiveInputReaders::default();
        let cancel = CancellationToken::new();
        let dir = tempfile::tempdir().unwrap();
        let config = test_executor_config(dir.path()).await;
        let wait_gate = Arc::new(tokio::sync::Notify::new());
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::with_wait_process_gate(
            Arc::clone(&wait_gate),
        ));
        for outcome in control_outcomes {
            overrides.push_process_control_outcome(outcome);
        }
        let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
        let ctx = minimal_context();
        let run_id = ctx.run_id;
        let source = api_active_input_source(server.url(), run_id, &readers);
        let controls = RunControls::new(cancel.clone(), Some(source));
        let task = tokio::spawn(async move {
            let _dir = dir;
            let mut telemetry = test_telemetry(&config, &ctx);
            run_in_sandbox(
                &*sandbox,
                &ctx,
                &config,
                RunStart {
                    sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
                    restore_guest_state: false,
                    reuse_result: SandboxReuseResult::PoolMiss,
                    home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
                    prev_storage: None,
                },
                &mut telemetry,
                controls,
            )
            .await
        });
        Self {
            run_id,
            server,
            readers,
            cancel,
            overrides,
            wait_gate,
            task: AbortOnDropHandle::new(task),
        }
    }

    async fn expect_read(&mut self) {
        let request = self.server.next_request("next steerable input").await;
        assert!(
            request.starts_with(&next_request_path(self.run_id)),
            "{request}"
        );
    }

    async fn wake(&mut self) {
        self.readers.wake(&[self.run_id]);
        self.expect_read().await;
    }

    async fn expect_control_calls(&self, count: usize) {
        assert!(
            self.overrides
                .wait_for_process_control_calls(count, RUN_IN_SANDBOX_TEST_TIMEOUT)
                .await,
            "expected {count} process-control calls"
        );
    }

    async fn expect_idle(&mut self) {
        let count = self.overrides.process_control_calls().len();
        tokio::time::sleep(NO_WAKEUP_WINDOW).await;
        if let Ok(request) = self.server.try_next_request() {
            panic!("unexpected read without a wake: {request}");
        }
        assert_eq!(self.overrides.process_control_calls().len(), count);
    }

    async fn finish(self) -> Vec<sandbox_mock::ProcessControlCall> {
        self.wait_gate.notify_one();
        let result = tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, self.task)
            .await
            .unwrap()
            .unwrap()
            .unwrap();
        assert!(result.failure.is_none());
        self.server.assert_finished().await;
        self.overrides.process_control_calls()
    }

    async fn expect_deliveries(self, expected: &[(&str, &str)]) {
        self.expect_control_calls(expected.len()).await;
        let calls = self.finish().await;
        assert_eq!(calls.len(), expected.len());
        for (call, &(id, text)) in calls.iter().zip(expected) {
            assert_eq!(call.message_id, id);
            let frame = guest_contracts::active_input::decode_active_input(&call.payload).unwrap();
            assert_eq!(frame.into_parts(), (id.into(), text.into()));
        }
    }
}

fn read_failures(captured: &CapturedEvents) -> Vec<CapturedEvent> {
    captured
        .entries()
        .into_iter()
        .filter(|event| event.fields.get("message").map(String::as_str) == Some(READ_FAILED))
        .collect()
}

fn local_queue_with_job(group_dir: &Path, run_id: RunId) -> LocalQueue {
    let profile = runner_types::profile_name::DEFAULT_PROFILE;
    local_queue::ensure_profile_jobs_dir(group_dir, profile).unwrap();
    local_queue::write_private_file(
        &local_queue::job_path(group_dir, profile, run_id).unwrap(),
        b"{}",
        "test local job",
    )
    .unwrap();
    LocalQueue::new(group_dir.to_path_buf())
}

fn api_active_input_source(
    api_url: String,
    run_id: RunId,
    readers: &ActiveInputReaders,
) -> ActiveInputSource {
    ActiveInputSource::api(
        ApiClient::new(
            HttpClient::new(HttpClientConfig {
                api_url,
                vercel_bypass: None,
                client_session_id: "api-run-test".into(),
                runner_version: env!("CARGO_PKG_VERSION"),
            })
            .unwrap(),
            "runner-token".to_string(),
        ),
        run_id,
        "sandbox-token".to_string(),
        readers,
    )
}

async fn run_local_active_input_rejection(diagnostic: &str) -> Vec<CapturedEvent> {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let wait_gate = Arc::new(tokio::sync::Notify::new());
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::with_wait_process_gate(
        Arc::clone(&wait_gate),
    ));
    overrides.push_process_control_outcome(sandbox::ProcessControlOutcome::GuestStatus {
        status: sandbox::ProcessControlGuestStatus::Rejected,
        diagnostic: diagnostic.to_string(),
    });
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let ctx = minimal_context();
    let group_dir = dir.path().join("active-inputs");
    local_queue_with_job(&group_dir, ctx.run_id)
        .write_active_input_sync(&ActiveInputEntry {
            run_id: ctx.run_id,
            sequence: 1,
            text: "late follow-up".to_string(),
        })
        .unwrap();
    let source = ActiveInputSource::local_queue(LocalQueue::new(group_dir), ctx.run_id);
    let cancel = tokio_util::sync::CancellationToken::new();
    let mut telemetry = test_telemetry(&config, &ctx);

    let release_overrides = Arc::clone(&overrides);
    let release_task = tokio::spawn(async move {
        assert!(
            release_overrides
                .wait_for_process_control_calls(1, RUN_IN_SANDBOX_TEST_TIMEOUT)
                .await
        );
        wait_gate.notify_one();
    });

    let captured = CapturedEvents::default();
    let subscriber = tracing_subscriber::registry().with(captured.clone());
    let guard = tracing::subscriber::set_default(subscriber);
    tracing::callsite::rebuild_interest_cache();
    let result = tokio::time::timeout(
        RUN_IN_SANDBOX_TEST_TIMEOUT,
        run_in_sandbox(
            &*sandbox,
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::PoolMiss,
                home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
                prev_storage: None,
            },
            &mut telemetry,
            RunControls::new(cancel, Some(source)),
        ),
    )
    .await
    .unwrap()
    .unwrap();
    drop(guard);
    release_task.await.unwrap();

    assert!(result.failure.is_none());
    assert_eq!(overrides.process_control_calls().len(), 1);
    captured.entries()
}

fn active_input_stop_event(events: &[CapturedEvent]) -> &CapturedEvent {
    let mut matching = events.iter().filter(|event| {
        event
            .fields
            .get("message")
            .is_some_and(|message| message == "active-input control stopped")
    });
    let event = matching
        .next()
        .unwrap_or_else(|| panic!("missing active-input stop event; captured={events:#?}"));
    assert!(
        matching.next().is_none(),
        "expected one active-input stop event; captured={events:#?}"
    );
    event
}

fn assert_event_field(event: &CapturedEvent, field: &str, expected: &str) {
    assert_eq!(
        event.fields.get(field).map(String::as_str),
        Some(expected),
        "field {field} mismatch; event={event:#?}"
    );
}

#[tokio::test]
async fn run_in_sandbox_classifies_active_input_rejection_logs() {
    let closed_events = run_local_active_input_rejection(ACTIVE_INPUT_CLOSED_DIAGNOSTIC).await;
    let closed = active_input_stop_event(&closed_events);
    assert_eq!(closed.level, Level::INFO);
    assert_event_field(closed, "run_id", "00000000-0000-0000-0000-000000000000");
    assert_event_field(closed, "outcome", "closed");
    assert_event_field(closed, "diagnostic", ACTIVE_INPUT_CLOSED_DIAGNOSTIC);

    let rejected_events = run_local_active_input_rejection("unexpected rejection").await;
    let rejected = active_input_stop_event(&rejected_events);
    assert_eq!(rejected.level, Level::WARN);
    assert_event_field(rejected, "run_id", "00000000-0000-0000-0000-000000000000");
    assert_event_field(rejected, "outcome", "rejected");
    assert_event_field(rejected, "diagnostic", "unexpected rejection");
}

#[tokio::test]
async fn run_in_sandbox_forwards_local_active_inputs_in_order() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let wait_gate = Arc::new(tokio::sync::Notify::new());
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::with_wait_process_gate(
        Arc::clone(&wait_gate),
    ));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let ctx = minimal_context();
    let group_dir = dir.path().join("active-inputs");
    let queue = local_queue_with_job(&group_dir, ctx.run_id);
    for entry in [
        ActiveInputEntry {
            run_id: ctx.run_id,
            sequence: 1,
            text: "first".to_string(),
        },
        ActiveInputEntry {
            run_id: ctx.run_id,
            sequence: 2,
            text: "duplicate".to_string(),
        },
        ActiveInputEntry {
            run_id: ctx.run_id,
            sequence: 3,
            text: "third".to_string(),
        },
    ] {
        queue.write_active_input_sync(&entry).unwrap();
    }
    let source = ActiveInputSource::local_queue(LocalQueue::new(group_dir), ctx.run_id);
    let run_id = ctx.run_id;
    let cancel = tokio_util::sync::CancellationToken::new();
    let mut telemetry = test_telemetry(&config, &ctx);

    let run_task = tokio::spawn(async move {
        run_in_sandbox(
            &*sandbox,
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::PoolMiss,
                home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
                prev_storage: None,
            },
            &mut telemetry,
            RunControls::new(cancel, Some(source)),
        )
        .await
    });

    assert!(
        overrides
            .wait_for_process_control_calls(3, RUN_IN_SANDBOX_TEST_TIMEOUT)
            .await
    );
    wait_gate.notify_one();
    let result = tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, run_task)
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert!(result.failure.is_none());
    let calls = overrides.process_control_calls();
    assert_eq!(
        calls
            .iter()
            .map(|call| call.message_id.as_str())
            .collect::<Vec<_>>(),
        vec![
            local_active_input_event_id(run_id, 1),
            local_active_input_event_id(run_id, 2),
            local_active_input_event_id(run_id, 3),
        ]
    );
    let payloads = calls
        .iter()
        .map(|call| serde_json::from_slice::<Value>(&call.payload).unwrap())
        .collect::<Vec<_>>();
    assert_eq!(payloads[0]["text"], "first");
    assert_eq!(payloads[1]["text"], "duplicate");
    assert_eq!(payloads[2]["text"], "third");
    assert_eq!(
        payloads[0]["eventId"],
        local_active_input_event_id(run_id, 1)
    );
    assert_eq!(
        payloads[1]["eventId"],
        local_active_input_event_id(run_id, 2)
    );
    assert_eq!(
        payloads[2]["eventId"],
        local_active_input_event_id(run_id, 3)
    );
}

#[tokio::test]
async fn run_in_sandbox_does_not_reread_after_read_failure_until_a_wakeup() {
    let captured = CapturedEvents::default();
    let _subscriber =
        tracing::subscriber::set_default(tracing_subscriber::registry().with(captured.clone()));
    let mut run = ApiRun::start(
        vec![
            input_response(Value::Null),
            RawHttpAction::Respond(json_response(
                "503 Service Unavailable",
                r#"{"error":"transient"}"#,
            )),
            next_input("delivered after wakeup"),
        ],
        vec![],
    )
    .await;
    run.expect_read().await;
    run.wake().await;
    run.expect_idle().await;
    let failures = read_failures(&captured);
    assert_eq!(failures.len(), 1);
    assert_eq!(failures[0].level, Level::ERROR);

    run.wake().await;
    run.expect_deliveries(&[(EVENT_ID, "delivered after wakeup")])
        .await;
    assert_eq!(read_failures(&captured).len(), 1);
}

#[tokio::test]
async fn run_in_sandbox_recovers_a_missed_input_wake_on_the_next_targeted_wake() {
    let first_id = uuid::Uuid::new_v4().to_string();
    let mut run = ApiRun::start(
        vec![
            input_response(json!({ "eventId": first_id, "prompt": "initial" })),
            next_input("delivered after missed wake"),
        ],
        vec![],
    )
    .await;
    run.expect_read().await;
    // Guest delivery confirms the first HTTP read finished before the clock advances.
    run.expect_control_calls(1).await;

    // Neither elapsed time nor a hint for another Run triggers a read.
    advance_timer_phase(Duration::from_secs(10 * 60)).await;
    run.readers.wake(&[RunId::new_v4()]);
    run.expect_idle().await;

    run.wake().await;
    run.expect_deliveries(&[
        (&first_id, "initial"),
        (EVENT_ID, "delivered after missed wake"),
    ])
    .await;
}

#[tokio::test]
async fn run_in_sandbox_retries_local_active_input_with_same_id_after_uncertain_error() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let wait_gate = Arc::new(tokio::sync::Notify::new());
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::with_wait_process_gate(
        Arc::clone(&wait_gate),
    ));
    overrides.push_process_control_io_error(
        std::io::ErrorKind::TimedOut,
        "simulated transient control error",
    );
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let ctx = minimal_context();
    let group_dir = dir.path().join("active-inputs");
    let queue = local_queue_with_job(&group_dir, ctx.run_id);
    queue
        .write_active_input_sync(&ActiveInputEntry {
            run_id: ctx.run_id,
            sequence: 1,
            text: "first".to_string(),
        })
        .unwrap();
    queue
        .write_active_input_sync(&ActiveInputEntry {
            run_id: ctx.run_id,
            sequence: 2,
            text: "second".to_string(),
        })
        .unwrap();
    let source = ActiveInputSource::local_queue(LocalQueue::new(group_dir), ctx.run_id);
    let run_id = ctx.run_id;
    let cancel = tokio_util::sync::CancellationToken::new();
    let mut telemetry = test_telemetry(&config, &ctx);

    let run_task = tokio::spawn(async move {
        run_in_sandbox(
            &*sandbox,
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::PoolMiss,
                home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
                prev_storage: None,
            },
            &mut telemetry,
            RunControls::new(cancel, Some(source)),
        )
        .await
    });

    assert!(
        overrides
            .wait_for_process_control_calls(3, RUN_IN_SANDBOX_TEST_TIMEOUT)
            .await
    );
    wait_gate.notify_one();
    let result = tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, run_task)
        .await
        .unwrap()
        .unwrap()
        .unwrap();

    assert!(result.failure.is_none());
    assert_eq!(
        overrides
            .process_control_calls()
            .iter()
            .map(|call| call.message_id.as_str())
            .collect::<Vec<_>>(),
        vec![
            local_active_input_event_id(run_id, 1),
            local_active_input_event_id(run_id, 1),
            local_active_input_event_id(run_id, 2),
        ]
    );
}

#[tokio::test]
async fn run_in_sandbox_rereads_after_consecutive_failures_only_on_wakeup() {
    let missing =
        || RawHttpAction::Respond(json_response("404 Not Found", r#"{"error":"not found"}"#));
    let mut run = ApiRun::start(
        vec![
            missing(),
            RawHttpAction::Respond(json_response(
                "503 Service Unavailable",
                r#"{"error":"transient"}"#,
            )),
            missing(),
            next_input("next delivered"),
        ],
        vec![],
    )
    .await;
    run.expect_read().await;
    run.expect_idle().await;
    run.wake().await;
    run.wake().await;
    run.expect_idle().await;
    assert!(run.overrides.process_control_calls().is_empty());

    run.wake().await;
    run.expect_deliveries(&[(EVENT_ID, "next delivered")]).await;
}

#[tokio::test]
async fn run_in_sandbox_logs_lost_next_response_and_rereads_on_wakeup() {
    let captured = CapturedEvents::default();
    let _subscriber =
        tracing::subscriber::set_default(tracing_subscriber::registry().with(captured.clone()));
    tracing::callsite::rebuild_interest_cache();
    let mut run = ApiRun::start(
        vec![RawHttpAction::Disconnect, next_input("retrieved delivery")],
        vec![],
    )
    .await;
    let api_url = run.server.url();
    run.expect_read().await;
    run.expect_idle().await;
    run.wake().await;
    run.expect_deliveries(&[(EVENT_ID, "retrieved delivery")])
        .await;
    let failures = read_failures(&captured);
    assert_eq!(failures.len(), 1);
    let event = &failures[0];
    assert_eq!(event.level, Level::ERROR);
    assert_eq!(event.fields["endpoint"], "read next steerable input");
    assert!(event.fields["error"].starts_with("api error: "));
    assert_eq!(event.fields["failure_kind"], "request");
    assert_eq!(event.fields["failure_cause"], "http_incomplete_message");
    let event_debug = format!("{event:#?}");
    assert!(!event_debug.contains("runner-token"));
    assert!(!event_debug.contains(&api_url));
}

#[tokio::test]
async fn run_in_sandbox_reforwards_not_written_delivery_only_after_a_wakeup() {
    let mut run = ApiRun::start(
        vec![next_input("exact delivery"), next_input("exact delivery")],
        vec![sandbox::ProcessControlOutcome::Failed {
            kind: sandbox::ProcessControlFailureKind::Operation,
            write_state: sandbox::ProcessControlWriteState::NotWritten,
            error: std::io::Error::new(std::io::ErrorKind::BrokenPipe, "not written"),
        }],
    )
    .await;
    run.expect_read().await;
    run.expect_control_calls(1).await;
    run.expect_idle().await;

    // The unforwarded input is not recorded as forwarded, so the next read
    // offers it again with the same identity.
    run.wake().await;
    run.expect_control_calls(2).await;
    let calls = run.finish().await;
    assert_eq!(calls.len(), 2);
    assert!(calls.iter().all(|call| call.message_id == EVENT_ID));
    assert_eq!(calls[0].payload, calls[1].payload);
}

#[tokio::test]
async fn run_in_sandbox_forwards_guest_backpressured_input_once_per_read() {
    let payload_overhead = identified_active_input_payload_len("").unwrap();
    let prompt = "x".repeat(ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES - payload_overhead);
    let expected_payload = encode_active_input(EVENT_ID, &prompt).unwrap();
    assert_eq!(
        expected_payload.len(),
        ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES
    );
    let mut run = ApiRun::start(
        vec![
            next_input(&prompt),
            next_input(&prompt),
            next_input(&prompt),
        ],
        [
            sandbox::ProcessControlGuestStatus::QueueFull,
            sandbox::ProcessControlGuestStatus::SinkUnavailable,
        ]
        .into_iter()
        .map(|status| sandbox::ProcessControlOutcome::GuestStatus {
            status,
            diagnostic: "guest backpressure".to_string(),
        })
        .collect(),
    )
    .await;

    run.expect_read().await;
    for attempt in 1..=2 {
        run.expect_control_calls(attempt).await;
        run.expect_idle().await;
        run.wake().await;
    }
    run.expect_control_calls(3).await;
    let calls = run.finish().await;
    assert_eq!(calls.len(), 3);
    assert!(calls.iter().all(|call| call.message_id == EVENT_ID));
    assert!(
        calls
            .iter()
            .all(|call| call.payload.as_slice() == expected_payload)
    );
}

#[tokio::test]
async fn run_in_sandbox_suppresses_possibly_written_delivery() {
    assert_uncertain_delivery_is_suppressed(sandbox::ProcessControlOutcome::Failed {
        kind: sandbox::ProcessControlFailureKind::Operation,
        write_state: sandbox::ProcessControlWriteState::PossiblyWritten,
        error: std::io::Error::new(
            std::io::ErrorKind::TimedOut,
            "delivery acknowledgement timed out",
        ),
    })
    .await;
}

#[tokio::test]
async fn run_in_sandbox_suppresses_delivery_when_control_sink_closed() {
    assert_uncertain_delivery_is_suppressed(sandbox::ProcessControlOutcome::GuestStatus {
        status: sandbox::ProcessControlGuestStatus::SinkClosed,
        diagnostic: "control sink closed".into(),
    })
    .await;
}

async fn assert_uncertain_delivery_is_suppressed(outcome: sandbox::ProcessControlOutcome) {
    let mut run = ApiRun::start(
        vec![
            next_input("uncertain delivery"),
            next_input("uncertain delivery"),
            input_response(Value::Null),
        ],
        vec![outcome],
    )
    .await;

    // The third read proves the duplicate was processed before shutdown.
    let deadline = Instant::now() + RUN_IN_SANDBOX_TEST_TIMEOUT;
    let scenario = async {
        if !run
            .overrides
            .wait_for_process_control_calls(1, RUN_IN_SANDBOX_TEST_TIMEOUT)
            .await
        {
            return Err("timed out waiting for the first delivery".to_string());
        }
        run.server
            .next_request_before(deadline, "initial read")
            .await?;
        for description in ["duplicate", "empty queue"] {
            run.readers.wake(&[run.run_id]);
            run.server
                .next_request_before(deadline, description)
                .await?;
        }
        run.wait_gate.notify_one();
        tokio::time::timeout_at(deadline, &mut run.task)
            .await
            .map_err(|_| "timed out waiting for the runner".to_string())
    }
    .await;
    let result = match scenario {
        Ok(result) => result,
        Err(error) => {
            run.cancel.cancel();
            run.wait_gate.notify_one();
            run.server.cancel_and_reap().await;
            if tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, &mut run.task)
                .await
                .is_err()
            {
                run.task.abort();
                let _ = tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, run.task)
                    .await
                    .expect("reap runner task");
            }
            panic!("{error}");
        }
    };
    run.server.assert_finished().await;
    assert!(result.unwrap().unwrap().failure.is_none());
    let calls = run.overrides.process_control_calls();
    assert_eq!(calls.len(), 1);
    assert_eq!(calls[0].message_id, EVENT_ID);
}

#[tokio::test]
async fn active_input_forwards_ordered_voice_metadata_to_guest_control() {
    let voice = json!({
        "fileIds": ["eaad4257-5fc9-46b3-af2d-b88ef97abd21","889aaa05-9ac1-4ea5-b1ff-7f0b81117e1f"],
        "transcribePrompt": "transcribe"
    });
    let input = json!({
        "eventId": EVENT_ID,
        "prompt": "transcribe and summarize",
        "voice": voice
    });
    let mut run = ApiRun::start(vec![input_response(input)], vec![]).await;
    run.expect_read().await;
    run.expect_control_calls(1).await;
    let calls = run.finish().await;
    let mut frame = guest_contracts::active_input::decode_active_input(&calls[0].payload).unwrap();
    assert!(!frame.is_inner_voice());
    assert_eq!(serde_json::to_value(frame.take_voice()).unwrap(), voice);
    assert_eq!(
        frame.into_parts(),
        (EVENT_ID.into(), "transcribe and summarize".into())
    );
}

#[tokio::test]
async fn active_input_preserves_the_identity_of_a_tracked_whisper() {
    let input = json!({
        "eventId": EVENT_ID,
        "prompt": "Wrap up",
        "innerVoice": true
    });
    let mut run = ApiRun::start(vec![input_response(input)], vec![]).await;
    run.expect_read().await;
    run.expect_control_calls(1).await;
    let calls = run.finish().await;
    let frame = guest_contracts::active_input::decode_active_input(&calls[0].payload).unwrap();
    assert!(frame.is_inner_voice());
    assert_eq!(frame.into_parts(), (EVENT_ID.into(), "Wrap up".into()));
}
