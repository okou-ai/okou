use crate::support::*;
use api_contracts::generated::types::runners::runs::{
    IntegrationHeartbeatConfig, IntegrationHeartbeatConfigType,
};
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

async fn wait_for_count(count: impl Fn() -> usize, expected: usize, context: &str) {
    for _ in 0..1_000 {
        if count() >= expected {
            return;
        }
        tokio::task::yield_now().await;
    }

    assert!(
        count() >= expected,
        "expected at least {expected} {context}, observed {}",
        count(),
    );
}

async fn settle_runnable_tasks() {
    for _ in 0..1_000 {
        tokio::task::yield_now().await;
    }
}

#[tokio::test]
async fn heartbeat_first_success() {
    let api = SharedApiMock::new().await;
    let server = api.server();
    let observer = MockCallObserver::default();
    let observer_for_mock = observer.clone();

    let mock = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/heartbeat");
        then.respond_with(move |_req| {
            observer_for_mock.record();
            http_status(200)
        });
    });

    let shutdown = CancellationToken::new();
    let shutdown_clone = shutdown.clone();
    let mut handle = tokio::spawn(async move {
        guest_agent::heartbeat::heartbeat_loop_for_run(
            TEST_RUN_ID.to_string(),
            http_client!(),
            shutdown_clone,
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
async fn agentphone_typing_refresh_repeats_without_making_failures_fatal() {
    const CONTROL_INTERVAL: Duration = Duration::from_secs(14);
    const TYPING_REFRESH_SECONDS: u64 = 3;

    let api = SharedApiMock::new().await;
    let server = api.server();
    let logs = tempfile::tempdir().expect("create heartbeat log directory");
    let system_log = logs.path().join("system.log");
    let _system_log_guard = SystemLogOverrideGuard::set(&system_log);
    let observer = MockCallObserver::default();
    let observer_for_mock = observer.clone();

    let mock = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/heartbeat");
        then.respond_with(move |_req| match observer_for_mock.record() {
            1 => json_http_response(
                200,
                json!({"ok": true, "typingRefreshIntervalSeconds": TYPING_REFRESH_SECONDS}),
            ),
            // Four typing failures exceed the control path's fatal threshold of three.
            2..=5 => json_http_response(401, json!({"error": {"message": "temporary"}})),
            _ => http_status(200),
        });
    });

    let shutdown = CancellationToken::new();
    let shutdown_clone = shutdown.clone();
    let heartbeat = guest_agent::heartbeat::heartbeat_loop_for_run_with_interval(
        TEST_RUN_ID.to_string(),
        http_client!(),
        shutdown_clone,
        CONTROL_INTERVAL,
    );
    tokio::pin!(heartbeat);
    let started_at = Instant::now();

    // The initial success is logged after the client consumes the opt-in
    // response and arms the typing timer. Use it only to synchronize the clock.
    tokio::select! {
        result = &mut heartbeat => panic!("heartbeat stopped before the initial response was accepted: {result:?}"),
        ready = crate::common::wait_for_file_contains(
            &system_log,
            "[sandbox:guest-agent] Heartbeat sent (initial)\n",
            MOCK_CALL_TIMEOUT,
        ) => ready.expect("initial heartbeat response should be accepted"),
    }
    advance_timer_phase(Duration::from_secs(TYPING_REFRESH_SECONDS)).await;

    tokio::select! {
        result = &mut heartbeat => panic!("heartbeat stopped before the first typing refresh: {result:?}"),
        () = observer.wait_for(2, MOCK_CALL_TIMEOUT, "first typing refresh") => {},
    }
    assert!(started_at.elapsed() < Duration::from_secs(6));

    for (scheduled_seconds, expected_calls, next_deadline_seconds, context) in [
        (6, 3, 9, "second typing refresh"),
        (9, 4, 12, "third typing refresh"),
        (12, 5, 14, "fourth typing refresh"),
        (
            14,
            6,
            15,
            "ordinary control heartbeat after four typing failures",
        ),
        (
            15,
            7,
            18,
            "typing refresh after the successful control heartbeat",
        ),
    ] {
        // This test owns the unspawned heartbeat future, so advancing time
        // cannot poll its HTTP work until the clock has been resumed.
        tokio::time::pause();
        tokio::time::advance(
            Duration::from_secs(scheduled_seconds).saturating_sub(started_at.elapsed()),
        )
        .await;
        tokio::time::resume();

        tokio::select! {
            result = &mut heartbeat => panic!("heartbeat stopped before {context}: {result:?}"),
            () = observer.wait_for(expected_calls, MOCK_CALL_TIMEOUT, context) => {},
        }
        assert!(
            started_at.elapsed() < Duration::from_secs(next_deadline_seconds),
            "{context} must arrive before the next cadence can satisfy the request count",
        );
    }

    // The last refresh can start only after the control 200 was consumed.
    shutdown.cancel();
    let result = tokio::time::timeout(Duration::from_secs(5), &mut heartbeat)
        .await
        .expect("typing refresh should stop promptly");
    mock.delete_async().await;

    assert!(
        result.is_ok(),
        "typing refresh failure must not stop the run"
    );
    assert_eq!(observer.calls(), 7);
}

#[tokio::test(start_paused = true)]
async fn heartbeat_does_not_replay_overdue_ticks_after_slow_request() {
    let _guard = lock_test_state().await;
    const INTERVAL: Duration = Duration::from_millis(20);
    const SLOW_REQUEST_DURATION: Duration = Duration::from_millis(55);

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
    let clock_guard = tokio::spawn(async {
        loop {
            tokio::task::yield_now().await;
        }
    });

    let started_at = Instant::now();
    wait_for_count(|| server.request_count(), 1, "heartbeat requests").await;
    let first_request = server
        .next_request(MOCK_CALL_TIMEOUT)
        .await
        .expect("initial heartbeat should arrive immediately");
    assert_eq!(Instant::now(), started_at);

    tokio::time::advance(SLOW_REQUEST_DURATION).await;
    first_request
        .respond(200)
        .expect("release slow initial heartbeat");

    wait_for_count(|| server.request_count(), 2, "heartbeat requests").await;
    let second_request = server
        .next_request(MOCK_CALL_TIMEOUT)
        .await
        .expect("one overdue heartbeat should run after the slow request");
    assert_eq!(
        Instant::now().duration_since(started_at),
        SLOW_REQUEST_DURATION
    );
    second_request
        .respond(200)
        .expect("complete overdue heartbeat");
    wait_for_count(
        || server.completed_response_count(),
        2,
        "completed heartbeat responses",
    )
    .await;
    settle_runnable_tasks().await;
    assert_eq!(
        server.request_count(),
        2,
        "completing the overdue heartbeat must not replay another overdue tick"
    );

    tokio::time::advance(INTERVAL - Duration::from_millis(1)).await;
    settle_runnable_tasks().await;
    assert_eq!(
        server.request_count(),
        2,
        "the next heartbeat must wait a full interval instead of replaying another overdue tick"
    );

    tokio::time::advance(Duration::from_millis(1)).await;
    wait_for_count(|| server.request_count(), 3, "heartbeat requests").await;
    let third_request = server
        .next_request(MOCK_CALL_TIMEOUT)
        .await
        .expect("heartbeat should resume after one full interval");
    assert_eq!(
        Instant::now().duration_since(started_at),
        SLOW_REQUEST_DURATION + INTERVAL
    );
    third_request
        .respond(200)
        .expect("complete resumed heartbeat");

    shutdown.cancel();
    wait_for_count(
        || usize::from(handle.is_finished()),
        1,
        "finished heartbeat tasks",
    )
    .await;
    let result = handle.await.expect("heartbeat task should not panic");
    clock_guard.abort();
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
        guest_agent::heartbeat::HeartbeatOptions {
            debug_run: Some(false),
            integration_heartbeat: Some(IntegrationHeartbeatConfig {
                type_: IntegrationHeartbeatConfigType::Telegram,
                interval_seconds: TYPING_INTERVAL.as_secs(),
            }),
        },
    );
    tokio::pin!(heartbeat);

    let (typing, next_control) = tokio::select! {
        result = &mut heartbeat => panic!("heartbeat stopped before both requests: {result:?}"),
        requests = async {
            let initial_control = server.next_request(MOCK_CALL_TIMEOUT).await.unwrap();
            assert_eq!(initial_control.request.path, CONTROL_PATH);

            advance_timer_phase(TYPING_INTERVAL).await;
            let typing = server.next_request(MOCK_CALL_TIMEOUT).await
                .expect("typing must proceed while the initial control heartbeat is waiting");
            assert_eq!(typing.request.path, TYPING_PATH);
            initial_control.respond(200).unwrap();

            advance_timer_phase(CONTROL_INTERVAL - TYPING_INTERVAL).await;
            let next_control = server.next_request(MOCK_CALL_TIMEOUT).await
                .expect("the next control heartbeat must proceed while typing is waiting");
            assert_eq!(next_control.request.path, CONTROL_PATH);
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
    const CONTROL_INTERVAL: Duration = Duration::from_secs(60);
    const INTEGRATION_INTERVAL_SECS: u64 = 3;

    let api = SharedApiMock::new().await;
    let server = api.server();
    let logs = tempfile::tempdir().expect("create heartbeat log directory");
    let system_log = logs.path().join("system.log");
    let _system_log_guard = SystemLogOverrideGuard::set(&system_log);
    let main_observer = MockCallObserver::default();
    let main_observer_for_mock = main_observer.clone();
    let integration_observer = MockCallObserver::default();
    let integration_observer_for_mock = integration_observer.clone();

    let main_mock = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/heartbeat");
        then.respond_with(move |_req| {
            main_observer_for_mock.record();
            // Even if an API returned typingRefreshIntervalSeconds, the static
            // integration heartbeat mode must ignore it on the main endpoint.
            json_http_response(200, json!({"ok": true, "typingRefreshIntervalSeconds": 3}))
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
        guest_agent::heartbeat::HeartbeatOptions {
            debug_run: Some(false),
            integration_heartbeat: Some(IntegrationHeartbeatConfig {
                type_: IntegrationHeartbeatConfigType::Telegram,
                interval_seconds: INTEGRATION_INTERVAL_SECS,
            }),
        },
    );
    tokio::pin!(heartbeat);

    tokio::select! {
        result = &mut heartbeat => panic!("heartbeat exited early: {result:?}"),
        ready = crate::common::wait_for_file_contains(
            &system_log,
            "[sandbox:guest-agent] Heartbeat sent (initial)\n",
            MOCK_CALL_TIMEOUT,
        ) => ready.expect("initial control heartbeat should succeed"),
    }

    for expected in 1..=3 {
        advance_timer_phase(Duration::from_secs(INTEGRATION_INTERVAL_SECS)).await;

        tokio::select! {
            result = &mut heartbeat => panic!("heartbeat exited during integration tick {expected}: {result:?}"),
            () = integration_observer.wait_for(expected, MOCK_CALL_TIMEOUT, "integration typing tick") => {},
        }
    }

    // Synchronize on consumption of active=false before advancing to the next
    // control tick, which must still reach the API with typing stopped.
    tokio::select! {
        result = &mut heartbeat => panic!("heartbeat exited after active=false: {result:?}"),
        ready = crate::common::wait_for_file_contains(
            &system_log,
            "Integration typing heartbeat stopped (active=false)",
            MOCK_CALL_TIMEOUT,
        ) => ready.expect("inactive typing response should be accepted"),
    }
    advance_timer_phase(CONTROL_INTERVAL).await;
    tokio::select! {
        result = &mut heartbeat => panic!("heartbeat exited before the next control tick: {result:?}"),
        () = main_observer.wait_for(2, MOCK_CALL_TIMEOUT, "control tick after typing stopped") => {},
    }

    assert_eq!(integration_observer.calls(), 3);
    assert_eq!(main_observer.calls(), 2);

    shutdown.cancel();
    let result = tokio::time::timeout(Duration::from_secs(5), &mut heartbeat)
        .await
        .expect("heartbeat should stop cleanly on cancel");
    main_mock.delete_async().await;
    integration_mock.delete_async().await;
    assert!(result.is_ok());
}
