use crate::support::*;
use api_contracts::generated::types::runners::runs::{
    IntegrationHeartbeatConfig, IntegrationHeartbeatConfigType,
};
use guest_agent::env::Framework;
use guest_agent::heartbeat::HeartbeatOptions;
use guest_contracts::diagnostics::HttpAttemptFailureKind;
use httpmock::prelude::*;
use raw_http_test_support::clock::advance_timer_phase;
use serde_json::json;
use std::time::Duration;
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;

// =========================================================================
// Heartbeat
// =========================================================================

#[tokio::test]
async fn heartbeat_first_success() {
    let api = SharedApiMock::new().await;
    let server = api.server();
    let observer = MockCallObserver::default();
    let observer_for_mock = observer.clone();

    let mock = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/heartbeat")
            .json_body(json!({"runId": TEST_RUN_ID, "checkSubscriptionUsage": true}));
        then.respond_with(move |_req| {
            observer_for_mock.record();
            http_status(200)
        });
    });

    let shutdown = CancellationToken::new();
    let shutdown_clone = shutdown.clone();
    let mut handle = tokio::spawn(async move {
        guest_agent::heartbeat::heartbeat_loop_for_run_with_config(
            TEST_RUN_ID.to_string(),
            http_client!(),
            shutdown_clone,
            HeartbeatOptions::new(Framework::ClaudeCode, true, None),
        )
        .await
    });

    // Wait for the first heartbeat to land, then shut down.
    observer
        .wait_for(
            1,
            MOCK_CALL_TIMEOUT,
            "heartbeat_first_success initial heartbeat",
        )
        .await;
    shutdown.cancel();

    let join_result = tokio::time::timeout(Duration::from_secs(30), &mut handle).await;
    if join_result.is_err() {
        handle.abort();
        let _ = handle.await;
    }
    mock.delete_async().await;

    let result = join_result
        .expect("initial-success heartbeat loop should stop after cancellation within 30 seconds")
        .expect("initial-success heartbeat task should not panic");
    assert!(result.is_ok());
}

#[tokio::test]
async fn heartbeat_does_not_replay_overdue_ticks_after_slow_request() {
    let _guard = lock_test_state().await;
    const INTERVAL: Duration = Duration::from_secs(10);
    const SLOW_REQUEST_DURATION: Duration = Duration::from_secs(25);

    let mut server = crate::common::ControlledHttpServer::start()
        .await
        .expect("start controlled heartbeat server");
    let http = guest_agent::http::HttpClient::with_api_config(
        server.base_url.clone(),
        "test-token-abc123",
        TEST_RUN_ID,
        Duration::ZERO,
    )
    .expect("build heartbeat HTTP client");
    let shutdown = CancellationToken::new();
    let shutdown_clone = shutdown.clone();
    let handle = tokio::spawn(async move {
        guest_agent::heartbeat::heartbeat_loop_for_run_with_interval(
            TEST_RUN_ID.to_string(),
            http,
            shutdown_clone,
            INTERVAL,
        )
        .await
    });

    let started_at = Instant::now();
    let first_request = server
        .next_request(MOCK_CALL_TIMEOUT)
        .await
        .expect("initial heartbeat should arrive immediately");
    assert!(started_at.elapsed() < INTERVAL);

    advance_timer_phase(SLOW_REQUEST_DURATION).await;
    first_request
        .respond(200)
        .expect("release slow initial heartbeat");

    let second_request = server
        .next_request(MOCK_CALL_TIMEOUT)
        .await
        .expect("one overdue heartbeat should run after the slow request");
    let second_at = Instant::now();
    let second_elapsed = second_at.duration_since(started_at);
    assert!(
        second_elapsed >= SLOW_REQUEST_DURATION
            && second_elapsed < SLOW_REQUEST_DURATION + Duration::from_secs(5),
        "expected overdue heartbeat near {SLOW_REQUEST_DURATION:?}, got {second_elapsed:?}"
    );
    second_request
        .respond(200)
        .expect("complete overdue heartbeat");
    server
        .wait_for_completed_responses(2, MOCK_CALL_TIMEOUT)
        .await
        .expect("overdue heartbeat response should finish");
    tokio::task::yield_now().await;
    assert_eq!(
        server.request_count(),
        2,
        "completing the overdue heartbeat must not replay another overdue tick"
    );

    let pre_tick =
        (second_at + INTERVAL - Duration::from_secs(3)).saturating_duration_since(Instant::now());
    advance_timer_phase(pre_tick).await;
    tokio::task::yield_now().await;
    assert_eq!(
        server.request_count(),
        2,
        "the next heartbeat must wait a full interval instead of replaying another overdue tick"
    );

    advance_timer_phase(Duration::from_secs(3)).await;
    let third_request = server
        .next_request(MOCK_CALL_TIMEOUT)
        .await
        .expect("heartbeat should resume after one full interval");
    let third_elapsed = Instant::now().duration_since(started_at);
    assert!(
        third_elapsed >= SLOW_REQUEST_DURATION + INTERVAL
            && third_elapsed < SLOW_REQUEST_DURATION + INTERVAL + Duration::from_secs(5),
        "expected resumed heartbeat near {:?}, got {third_elapsed:?}",
        SLOW_REQUEST_DURATION + INTERVAL
    );
    third_request
        .respond(200)
        .expect("complete resumed heartbeat");

    shutdown.cancel();
    let result = tokio::time::timeout(MOCK_CALL_TIMEOUT, handle)
        .await
        .expect("heartbeat task should finish promptly after cancellation")
        .expect("heartbeat task should not panic");
    assert!(result.is_ok(), "heartbeat should stop cleanly: {result:?}");
}

#[tokio::test]
async fn heartbeat_first_failure_fatal() {
    let api = SharedApiMock::new().await;
    let server = api.server();

    let mock = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/heartbeat");
        then.status(500);
    });

    let shutdown = CancellationToken::new();
    let result = tokio::time::timeout(
        Duration::from_secs(30),
        guest_agent::heartbeat::heartbeat_loop_for_run(
            TEST_RUN_ID.to_string(),
            http_client!(),
            shutdown,
        ),
    )
    .await;
    let heartbeat_calls = mock.calls_async().await;
    mock.delete_async().await;

    let failure = result
        .expect("initial-failure heartbeat loop should stop within 30 seconds")
        .expect_err("initial heartbeat failure should be terminal");
    assert_eq!(heartbeat_calls, 3);
    assert_eq!(failure.diagnostic.failed_cycles.len(), 1);
    let cycle = &failure.diagnostic.failed_cycles[0];
    assert_eq!(cycle.attempts.len(), 3);
    for (index, attempt) in cycle.attempts.iter().enumerate() {
        assert_eq!(attempt.attempt, u32::try_from(index + 1).unwrap());
        assert!(!attempt.client_request_id.is_empty());
        assert_eq!(attempt.failure_kind, HttpAttemptFailureKind::HttpStatus);
        assert_eq!(attempt.http_status, Some(500));
        assert_eq!(attempt.timeout_observed, None);
        assert_eq!(attempt.connect_observed, None);
    }
    assert_ne!(
        cycle.attempts[0].client_request_id,
        cycle.attempts[1].client_request_id
    );
}

#[tokio::test]
async fn initial_heartbeat_exhausts_connect_retries_in_one_cycle() {
    // Reserve a loopback port without listening so every connect is refused.
    let socket = tokio::net::TcpSocket::new_v4().unwrap();
    socket.bind(([127, 0, 0, 1], 0).into()).unwrap();
    let http = guest_agent::http::HttpClient::with_api_config(
        format!("http://{}", socket.local_addr().unwrap()),
        "test-token",
        TEST_RUN_ID,
        Duration::ZERO,
    )
    .unwrap();
    let failure = tokio::time::timeout(
        Duration::from_secs(5),
        guest_agent::heartbeat::heartbeat_loop_for_run(
            TEST_RUN_ID.to_owned(),
            http,
            CancellationToken::new(),
        ),
    )
    .await
    .expect("the first failed cycle should terminate the loop")
    .expect_err("a refused connection cannot pass the initial heartbeat");

    assert_eq!(failure.diagnostic.failed_cycles.len(), 1);
    let attempts = &failure.diagnostic.failed_cycles[0].attempts;
    assert_eq!(attempts.len(), 3);
    for attempt in attempts {
        assert_eq!(attempt.failure_kind, HttpAttemptFailureKind::Connect);
        assert_eq!(attempt.http_status, None);
        assert_eq!(attempt.timeout_observed, Some(false));
    }
}

#[tokio::test]
async fn heartbeat_consecutive_failures_fatal() {
    let api = SharedApiMock::new().await;
    let server = api.server();
    let observer = MockCallObserver::default();
    let observer_for_mock = observer.clone();

    let mock = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/heartbeat");
        then.respond_with(move |_req| {
            if observer_for_mock.record() == 1 {
                return http_status(200);
            }

            json_http_response(401, json!({"error": {"message": "Run expired"}}))
        });
    });

    let shutdown = CancellationToken::new();
    let shutdown_clone = shutdown.clone();
    let handle = tokio::spawn(async move {
        guest_agent::heartbeat::heartbeat_loop_for_run_with_interval(
            TEST_RUN_ID.to_string(),
            http_client!(),
            shutdown_clone,
            TEST_HEARTBEAT_INTERVAL,
        )
        .await
    });

    // heartbeat_loop should exit after MAX_CONSECUTIVE_HEARTBEAT_FAILURES.
    let result = tokio::time::timeout(Duration::from_secs(30), handle)
        .await
        .expect("heartbeat_loop should exit within timeout")
        .expect("task should not panic");

    // Clean up mocks before assertions to avoid leaks on panic.
    let heartbeat_calls = observer.calls();
    mock.delete_async().await;
    shutdown.cancel();

    let failure = result.expect_err("consecutive heartbeat failures should be terminal");
    let err = failure.to_string();
    assert!(
        err.contains("consecutive"),
        "error should mention consecutive failures: {err}"
    );

    // 401 is a 4xx error -> post_json returns immediately (no internal retries),
    // so the sequence is one success followed by the fatal failure window.
    assert_eq!(heartbeat_calls, 4);
    assert_eq!(failure.diagnostic.failed_cycles.len(), 3);
    assert!(
        failure
            .diagnostic
            .failed_cycles
            .iter()
            .all(|cycle| cycle.attempts.len() == 1)
    );
}

#[tokio::test]
async fn heartbeat_recovery_resets_counter() {
    let api = SharedApiMock::new().await;
    let server = api.server();
    let observer = MockCallObserver::default();
    let observer_for_mock = observer.clone();

    let mock = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/heartbeat");
        then.respond_with(move |_req| match observer_for_mock.record() {
            2 | 3 | 5 | 6 | 7 => {
                json_http_response(401, json!({"error": {"message": "Run expired"}}))
            }
            _ => http_status(200),
        });
    });

    let shutdown = CancellationToken::new();
    let shutdown_clone = shutdown.clone();
    let handle = tokio::spawn(async move {
        guest_agent::heartbeat::heartbeat_loop_for_run_with_interval(
            TEST_RUN_ID.to_string(),
            http_client!(),
            shutdown_clone,
            TEST_HEARTBEAT_INTERVAL,
        )
        .await
    });

    // Sequence: success -> 2 failures -> recovery -> 3 failures. The terminal
    // diagnostic must retain only the failures after recovery.
    let result = tokio::time::timeout(Duration::from_secs(30), handle)
        .await
        .expect("heartbeat_loop should exit within timeout")
        .expect("task should not panic");
    let heartbeat_calls = observer.calls();
    mock.delete_async().await;
    shutdown.cancel();

    let failure = result.expect_err("three failures after recovery should be terminal");
    assert_eq!(heartbeat_calls, 7);
    assert_eq!(failure.diagnostic.failed_cycles.len(), 3);
    assert!(
        failure
            .diagnostic
            .failed_cycles
            .iter()
            .all(|cycle| cycle.attempts.len() == 1)
    );
}

#[tokio::test]
async fn integration_and_control_heartbeats_progress_while_the_other_request_is_in_flight() {
    const TYPING_INTERVAL: Duration = Duration::from_secs(3);
    const CONTROL_INTERVAL: Duration = Duration::from_secs(10);
    const CONTROL_PATH: &str = "/api/webhooks/run/heartbeat";
    const TYPING_PATH: &str = "/api/integrations/telegram/heartbeat";

    let mut server = crate::common::ControlledHttpServer::start().await.unwrap();
    let http = guest_agent::http::HttpClient::with_api_config(
        server.base_url.clone(),
        "test-token-abc123",
        TEST_RUN_ID,
        Duration::ZERO,
    )
    .unwrap();
    let shutdown = CancellationToken::new();
    let heartbeat = guest_agent::heartbeat::heartbeat_loop_for_run_with_options(
        TEST_RUN_ID.to_string(),
        http,
        shutdown.clone(),
        CONTROL_INTERVAL,
        HeartbeatOptions::new(
            Framework::Antigravity,
            false,
            Some(IntegrationHeartbeatConfig {
                type_: IntegrationHeartbeatConfigType::Telegram,
                interval_seconds: TYPING_INTERVAL.as_secs(),
            }),
        ),
    );
    tokio::pin!(heartbeat);

    let (typing, next_control) = tokio::select! {
        result = &mut heartbeat => panic!("heartbeat stopped before both requests: {result:?}"),
        requests = async {
            let initial_control = server.next_request(MOCK_CALL_TIMEOUT).await.unwrap();
            assert_eq!(initial_control.request.path, CONTROL_PATH);
            assert_eq!(
                serde_json::from_str::<serde_json::Value>(&initial_control.request.body).unwrap(),
                json!({"runId": TEST_RUN_ID}),
            );

            advance_timer_phase(TYPING_INTERVAL).await;
            let typing = server.next_request(MOCK_CALL_TIMEOUT).await
                .expect("typing must proceed while the initial control heartbeat is waiting");
            assert_eq!(typing.request.path, TYPING_PATH);
            initial_control.respond(200).unwrap();

            advance_timer_phase(CONTROL_INTERVAL - TYPING_INTERVAL).await;
            let next_control = server.next_request(MOCK_CALL_TIMEOUT).await
                .expect("the next control heartbeat must proceed while typing is waiting");
            assert_eq!(next_control.request.path, CONTROL_PATH);
            assert_eq!(
                serde_json::from_str::<serde_json::Value>(&next_control.request.body).unwrap(),
                json!({"runId": TEST_RUN_ID, "checkSubscriptionUsage": true}),
            );
            (typing, next_control)
        } => requests,
    };

    shutdown.cancel();
    tokio::time::timeout(MOCK_CALL_TIMEOUT, &mut heartbeat)
        .await
        .expect("shutdown must stop both stalled requests")
        .unwrap();
    drop((typing, next_control));
}

#[tokio::test]
async fn integration_heartbeat_uses_dedicated_endpoint_and_stops_when_inactive() {
    assert_codex_heartbeats(
        false,
        json!({"runId": TEST_RUN_ID, "checkSubscriptionUsage": true}),
    )
    .await
    .expect("real Codex should keep its subscription checks");
}

#[tokio::test]
async fn mock_codex_keeps_control_and_typing_heartbeats_without_subscription_checks() {
    assert_codex_heartbeats(true, json!({"runId": TEST_RUN_ID}))
        .await
        .expect("mock Codex should send only control and typing heartbeats");
}

async fn assert_codex_heartbeats(
    use_mock_codex: bool,
    expected_control_body: serde_json::Value,
) -> Result<(), Box<dyn std::error::Error>> {
    const CONTROL_INTERVAL: Duration = Duration::from_secs(60);
    const INTEGRATION_INTERVAL_SECS: u64 = 3;

    let api = SharedApiMock::new().await;
    let server = api.server();
    let logs = tempfile::tempdir()?;
    let system_log = logs.path().join("system.log");
    let _system_log_guard = SystemLogOverrideGuard::set(&system_log);
    let main_observer = MockCallObserver::default();
    let main_observer_for_mock = main_observer.clone();
    let integration_observer = MockCallObserver::default();
    let integration_observer_for_mock = integration_observer.clone();

    let main_mock = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/heartbeat")
            .json_body(expected_control_body);
        then.respond_with(move |_req| {
            main_observer_for_mock.record();
            json_http_response(200, json!({"ok": true}))
        });
    });
    let integration_mock = server.mock(|when, then| {
        when.method(POST)
            .path("/api/integrations/telegram/heartbeat")
            .json_body(json!({"runId": TEST_RUN_ID}));
        then.respond_with(move |_req| match integration_observer_for_mock.record() {
            1 => json_http_response(500, json!({"error": {"message": "transient"}})),
            2 => json_http_response(200, json!({"ok": true, "active": true})),
            _ => json_http_response(200, json!({"ok": true, "active": false})),
        });
    });

    let shutdown = CancellationToken::new();
    let shutdown_clone = shutdown.clone();
    let heartbeat = guest_agent::heartbeat::heartbeat_loop_for_run_with_options(
        TEST_RUN_ID.to_string(),
        http_client!(),
        shutdown_clone,
        CONTROL_INTERVAL,
        HeartbeatOptions::new(
            Framework::Codex,
            use_mock_codex,
            Some(IntegrationHeartbeatConfig {
                type_: IntegrationHeartbeatConfigType::Telegram,
                interval_seconds: INTEGRATION_INTERVAL_SECS,
            }),
        ),
    );
    tokio::pin!(heartbeat);

    tokio::select! {
        result = &mut heartbeat => return Err(format!("heartbeat exited early: {result:?}").into()),
        ready = crate::common::wait_for_file_contains(
            &system_log,
            "[sandbox:guest-agent] Heartbeat sent (initial)\n",
            MOCK_CALL_TIMEOUT,
        ) => ready?,
    }

    for expected in 1..=3 {
        advance_timer_phase(Duration::from_secs(INTEGRATION_INTERVAL_SECS)).await;

        tokio::select! {
            result = &mut heartbeat => return Err(format!("heartbeat exited during integration tick {expected}: {result:?}").into()),
            () = integration_observer.wait_for(expected, MOCK_CALL_TIMEOUT, "integration typing tick") => {},
        }
    }

    // Synchronize on consumption of active=false before advancing to the next
    // control tick, which must still reach the API with typing stopped.
    tokio::select! {
        result = &mut heartbeat => return Err(format!("heartbeat exited after active=false: {result:?}").into()),
        ready = crate::common::wait_for_file_contains(
            &system_log,
            "Integration typing heartbeat stopped (active=false)",
            MOCK_CALL_TIMEOUT,
        ) => ready?,
    }
    advance_timer_phase(CONTROL_INTERVAL).await;
    tokio::select! {
        result = &mut heartbeat => return Err(format!("heartbeat exited before the next control tick: {result:?}").into()),
        () = main_observer.wait_for(2, MOCK_CALL_TIMEOUT, "control tick after typing stopped") => {},
    }

    assert_eq!(integration_observer.calls(), 3);
    assert_eq!(main_observer.calls(), 2);

    shutdown.cancel();
    let result = tokio::time::timeout(Duration::from_secs(5), &mut heartbeat).await?;
    main_mock.delete_async().await;
    integration_mock.delete_async().await;
    assert!(result.is_ok());
    Ok(())
}
