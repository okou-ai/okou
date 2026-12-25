use std::sync::{Arc, Mutex};

use httpmock::{HttpMockRequest, HttpMockResponse, MockServer};
use serde_json::Value;
use tokio::sync::oneshot;

use super::*;
use crate::axiom_layer::{init_with_base_url, with_ingest_filter};
use crate::test_fixtures::tracing_notify::NotifyingCapturedEvents;

#[derive(Clone, Copy)]
enum SendFailure {
    Timeout,
    ConnectionReset,
}

// A catalog-owned failure episode begins only after shared recovery is exhausted.
fn exhaust_resets(actions: Vec<RawHttpAction>) -> Vec<RawHttpAction> {
    let mut exhausted = Vec::new();
    for action in actions {
        if matches!(action, RawHttpAction::ResetConnection) {
            exhausted.push(RawHttpAction::ResetConnection);
        }
        exhausted.push(action);
    }
    exhausted
}

async fn final_attempt_request(
    server: &mut RawHttpTestServer,
    captured: &NotifyingCapturedEvents,
    first: String,
) -> String {
    let recoveries = captured
        .entries()
        .iter()
        .filter(|event| {
            event.fields.get("message").map(String::as_str) == Some("API request recovery attempt")
        })
        .count();
    assert!(recoveries <= 1, "one shared retry per catalog request");
    let request = if recoveries == 1 {
        server.next_request("catalog shared reset recovery").await
    } else {
        first
    };
    assert!(
        server.try_next_request().is_err(),
        "no additional catalog attempts"
    );
    request
}

impl SendFailure {
    fn action(self) -> (RawHttpAction, Option<oneshot::Sender<()>>) {
        match self {
            Self::Timeout => {
                let (action, release) = timeout_action();
                (action, Some(release))
            }
            Self::ConnectionReset => (RawHttpAction::ResetConnection, None),
        }
    }

    fn cause(self) -> &'static str {
        match self {
            Self::Timeout => "timeout",
            Self::ConnectionReset => "connection_reset",
        }
    }

    fn kind(self) -> &'static str {
        match self {
            Self::Timeout => "timeout",
            Self::ConnectionReset => "request",
        }
    }
}

struct Refresh {
    handle: BuiltinFirewallCatalogRefreshHandle,
    cache_path: PathBuf,
    _dir: tempfile::TempDir,
}

impl Refresh {
    async fn start(server: &mut RawHttpTestServer) -> Self {
        let dir = tempfile::tempdir().unwrap();
        let cache_path = dir.path().join("builtin-firewall-catalog-cache.json");
        let api = ApiClient::new(
            HttpClient::new(HttpClientConfig {
                api_url: server.url(),
                vercel_bypass: None,
                client_session_id: "catalog-send-transport-test".to_string(),
                runner_version: env!("CARGO_PKG_VERSION"),
            })
            .unwrap(),
            "private-runner-token".to_string(),
        );
        let handle = BuiltinFirewallCatalogRefreshHandle::start(
            api,
            cache_path.clone(),
            dir.path().join("catalog.lock"),
            CancellationToken::new(),
        )
        .await
        .unwrap();
        server.next_request("initial catalog publication").await;
        // Let the spawned production task register its first periodic sleep.
        tokio::task::yield_now().await;
        Self {
            handle,
            cache_path,
            _dir: dir,
        }
    }
}

fn timeout_action() -> (RawHttpAction, oneshot::Sender<()>) {
    let (release, receiver) = oneshot::channel();
    (
        RawHttpAction::WaitThenRespond {
            release: receiver,
            // Release the timed-out connection without sending response bytes.
            response: Vec::new(),
        },
        release,
    )
}

async fn advance_interval(captured: &NotifyingCapturedEvents) {
    captured.clear();
    tokio::time::pause();
    tokio::time::advance(BUILTIN_FIREWALL_CATALOG_REFRESH_INTERVAL).await;
    tokio::time::resume();
}

async fn outcome(captured: &NotifyingCapturedEvents) -> CapturedEvent {
    captured
        .wait_for(
            Duration::from_secs(5),
            "missing refresh outcome",
            |entries| {
                let events: Vec<_> = entries
                    .iter()
                    .filter(|event| {
                        event.fields.get("message").is_some_and(|message| {
                            message.starts_with("periodic builtin firewall catalog refresh")
                                || message.starts_with("builtin firewall catalog refresh ")
                        })
                    })
                    .cloned()
                    .collect();
                if events.is_empty() {
                    None
                } else {
                    assert_eq!(events.len(), 1, "one refresh outcome: {events:?}");
                    Some(events.into_iter().next().unwrap())
                }
            },
        )
        .await
}

async fn next_send_failure(
    server: &mut RawHttpTestServer,
    captured: &NotifyingCapturedEvents,
    release: Option<oneshot::Sender<()>>,
) -> (CapturedEvent, String) {
    advance_interval(captured).await;
    let request = server.next_request("periodic catalog send failure").await;
    if release.is_some() {
        // No response headers have been sent. Expire the production request's
        // sixty-second budget only after the external server has received the request.
        tokio::time::pause();
        tokio::time::advance(Duration::from_secs(60) + Duration::from_millis(1)).await;
        tokio::time::resume();
    }
    let event = outcome(captured).await;
    let request = final_attempt_request(server, captured, request).await;
    if let Some(release) = release {
        release.send(()).unwrap();
    }
    (event, request)
}

async fn next_response(
    server: &mut RawHttpTestServer,
    captured: &NotifyingCapturedEvents,
) -> CapturedEvent {
    advance_interval(captured).await;
    let request = server.next_request("next periodic catalog refresh").await;
    let event = outcome(captured).await;
    final_attempt_request(server, captured, request).await;
    event
}

#[tokio::test]
async fn send_timeout_recovers_unchanged_cache_without_axiom_warning() {
    assert_send_failure_recovers_unchanged_cache_without_axiom_warning(SendFailure::Timeout).await;
}

#[tokio::test]
async fn send_connection_reset_recovers_unchanged_cache_without_axiom_warning() {
    assert_send_failure_recovers_unchanged_cache_without_axiom_warning(
        SendFailure::ConnectionReset,
    )
    .await;
}

async fn assert_send_failure_recovers_unchanged_cache_without_axiom_warning(
    send_failure: SendFailure,
) {
    let axiom = MockServer::start_async().await;
    let ingest = axiom
        .mock_async(|when, then| {
            when.method(httpmock::Method::POST)
                .path("/v1/datasets/vm0-web-logs-test/ingest");
            then.status(200);
        })
        .await;
    let (layer, guard) = init_with_base_url(&axiom.base_url(), "test", "test").unwrap();
    let captured = NotifyingCapturedEvents::default();
    let _subscriber = tracing::subscriber::set_default(
        tracing_subscriber::registry()
            .with(captured.clone())
            .with(with_ingest_filter(layer)),
    );
    let (action, release) = send_failure.action();
    let mut server = RawHttpTestServer::spawn(exhaust_resets(vec![
        RawHttpAction::Respond(catalog_response()),
        action,
        RawHttpAction::Respond(catalog_response()),
    ]))
    .await;
    let refresh = Refresh::start(&mut server).await;
    let original = tokio::fs::read(&refresh.cache_path).await.unwrap();
    #[cfg(unix)]
    let inode = {
        use std::os::unix::fs::MetadataExt;
        tokio::fs::metadata(&refresh.cache_path)
            .await
            .unwrap()
            .ino()
    };

    let (failure, request) = next_send_failure(&mut server, &captured, release).await;
    assert_eq!(failure.level, Level::INFO, "{failure:?}");
    assert_eq!(failure.fields["failure_stage"], "send");
    assert_eq!(failure.fields["failure_cause"], send_failure.cause());
    assert_eq!(failure.fields["failure_kind"], send_failure.kind());
    assert_eq!(failure.fields["consecutive_failures"], "1");
    assert_eq!(failure.fields["degraded"], "false");
    assert_eq!(failure.fields["endpoint"], "builtin firewall catalog GET");
    assert_eq!(failure.fields["method"], "GET");
    assert_eq!(failure.fields["path"], "/api/runners/builtin-firewalls");
    assert_eq!(
        failure.fields["client_session_id"],
        "catalog-send-transport-test"
    );
    assert!(request.contains(&format!(
        "x-client-request-id: {}",
        failure.fields["client_request_id"]
    )));
    for absent in ["status", "content_type", "received_bytes", "summary"] {
        assert!(!failure.fields.contains_key(absent), "{failure:?}");
    }
    assert!(!format!("{failure:?}").contains("private-runner-token"));
    assert_eq!(
        tokio::fs::read(&refresh.cache_path).await.unwrap(),
        original
    );

    let recovery = next_response(&mut server, &captured).await;
    assert_eq!(recovery.level, Level::INFO);
    assert_eq!(
        recovery.fields["message"],
        "builtin firewall catalog refresh recovered"
    );
    assert_eq!(recovery.fields["recovered_after_failures"], "1");
    assert_eq!(recovery.fields["was_degraded"], "false");
    assert_eq!(
        tokio::fs::read(&refresh.cache_path).await.unwrap(),
        original
    );
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        assert_eq!(
            tokio::fs::metadata(&refresh.cache_path)
                .await
                .unwrap()
                .ino(),
            inode
        );
    }
    refresh.handle.shutdown().await;
    server.assert_finished().await;
    guard.shutdown().await;
    ingest.assert_calls_async(0).await;
}

#[tokio::test]
async fn send_failures_share_degradation_with_body_reads_and_preserve_genuine_warnings() {
    let axiom = MockServer::start_async().await;
    let ingested = Arc::new(Mutex::new(Vec::<Value>::new()));
    let sink = Arc::clone(&ingested);
    let ingest = axiom
        .mock_async(move |when, then| {
            when.method(httpmock::Method::POST)
                .path("/v1/datasets/vm0-web-logs-test/ingest");
            then.respond_with(move |request: &HttpMockRequest| {
                let events: Vec<Value> = serde_json::from_slice(request.body_ref()).unwrap();
                sink.lock().unwrap().extend(events);
                HttpMockResponse::builder().status(200).build()
            });
        })
        .await;
    // Queue through the provider's test-only Axiom harness, then drive its
    // HTTP dispatcher on an independent clock after all catalog time jumps.
    // Advancing the catalog clock must not expire a loopback ingest in flight.
    let axiom_runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    let (layer, guard) = {
        let _entered = axiom_runtime.enter();
        init_with_base_url(&axiom.base_url(), "test", "test").unwrap()
    };
    let (finish_export, finished) = oneshot::channel::<()>();
    let exporter = tokio::task::spawn_blocking(move || {
        // Dropping the sender on a test failure also releases the owned runtime.
        let _ = finished.blocking_recv();
        axiom_runtime.block_on(guard.shutdown());
    });
    let captured = NotifyingCapturedEvents::default();
    let _subscriber = tracing::subscriber::set_default(
        tracing_subscriber::registry()
            .with(captured.clone())
            .with(with_ingest_filter(layer)),
    );
    let (first, first_release) = timeout_action();
    let (second, second_release) = timeout_action();
    let (reset_episode, reset_release) = timeout_action();
    let mut server = RawHttpTestServer::spawn(exhaust_resets(vec![
        RawHttpAction::Respond(catalog_response()),
        first,
        second,
        RawHttpAction::Respond(truncated_response("application/json")),
        RawHttpAction::ResetConnection,
        RawHttpAction::Disconnect,
        RawHttpAction::Respond(json_response(
            "401 Unauthorized",
            r#"{"error":"unauthorized"}"#,
        )),
        RawHttpAction::Respond(json_response(
            "503 Service Unavailable",
            r#"{"error":"unavailable"}"#,
        )),
        RawHttpAction::Respond(json_response("200 OK", "not JSON")),
        RawHttpAction::Respond(catalog_response()),
        RawHttpAction::Respond(truncated_response("application/json")),
        reset_episode,
        RawHttpAction::Respond(catalog_response()),
        RawHttpAction::ResetConnection,
        RawHttpAction::ResetConnection,
        RawHttpAction::ResetConnection,
        RawHttpAction::Respond(catalog_response()),
    ]))
    .await;
    let refresh = Refresh::start(&mut server).await;
    let (first, _) = next_send_failure(&mut server, &captured, Some(first_release)).await;
    assert_eq!(first.level, Level::INFO);
    let (second, _) = next_send_failure(&mut server, &captured, Some(second_release)).await;
    assert_eq!(second.level, Level::WARN);
    assert_eq!(
        second.fields["message"],
        "builtin firewall catalog refresh degraded"
    );
    assert_eq!(second.fields["consecutive_failures"], "2");
    assert!(second.fields["failure_elapsed_ms"].parse::<u64>().unwrap() >= 300_000);
    let body = next_response(&mut server, &captured).await;
    assert_eq!(body.level, Level::INFO);
    assert_eq!(body.fields["consecutive_failures"], "3");
    assert_eq!(body.fields["degraded"], "true");
    assert_eq!(body.fields["status"], "200");
    let reset = next_response(&mut server, &captured).await;
    assert_eq!(reset.level, Level::INFO);
    assert_eq!(reset.fields["failure_cause"], "connection_reset");
    assert_eq!(reset.fields["consecutive_failures"], "4");
    assert_eq!(reset.fields["degraded"], "true");
    for _ in 0..4 {
        let genuine = next_response(&mut server, &captured).await;
        assert_eq!(genuine.level, Level::WARN, "{genuine:?}");
        assert_eq!(
            genuine.fields["message"],
            "periodic builtin firewall catalog refresh failed"
        );
    }
    let recovery = next_response(&mut server, &captured).await;
    assert_eq!(recovery.fields["recovered_after_failures"], "4");
    assert_eq!(recovery.fields["was_degraded"], "true");
    let body = next_response(&mut server, &captured).await;
    assert_eq!(body.level, Level::INFO);
    assert_eq!(body.fields["consecutive_failures"], "1");
    assert_eq!(body.fields["degraded"], "false");
    let (timeout, _) = next_send_failure(&mut server, &captured, Some(reset_release)).await;
    assert_eq!(timeout.level, Level::WARN);
    assert_eq!(timeout.fields["consecutive_failures"], "2");
    let recovery = next_response(&mut server, &captured).await;
    assert_eq!(recovery.fields["recovered_after_failures"], "2");
    for (index, expected_level) in [Level::INFO, Level::WARN, Level::INFO]
        .into_iter()
        .enumerate()
    {
        let reset = next_response(&mut server, &captured).await;
        assert_eq!(reset.level, expected_level, "{reset:?}");
        assert_eq!(reset.fields["failure_cause"], "connection_reset");
        assert_eq!(
            reset.fields["consecutive_failures"],
            (index + 1).to_string()
        );
        assert_eq!(reset.fields["degraded"], (index > 0).to_string());
        if index == 1 {
            assert_eq!(
                reset.fields["message"],
                "builtin firewall catalog refresh degraded"
            );
            assert!(reset.fields["failure_elapsed_ms"].parse::<u64>().unwrap() >= 300_000);
        }
    }
    let recovery = next_response(&mut server, &captured).await;
    assert_eq!(recovery.fields["recovered_after_failures"], "3");
    assert_eq!(recovery.fields["was_degraded"], "true");
    refresh.handle.shutdown().await;
    server.assert_finished().await;
    finish_export.send(()).unwrap();
    exporter.await.unwrap();
    assert!(ingest.calls_async().await > 0);
    let ingested = ingested.lock().unwrap();
    assert_eq!(ingested.len(), 7, "{ingested:?}");
    assert!(ingested.iter().all(|event| event["level"] == "warn"));
    assert_eq!(
        ingested
            .iter()
            .filter(|event| event["message"] == "builtin firewall catalog refresh degraded")
            .count(),
        3
    );
}

#[tokio::test]
async fn send_timeout_warns_immediately_when_published_cache_is_no_longer_usable() {
    assert_send_failure_warns_immediately_when_published_cache_is_no_longer_usable(
        SendFailure::Timeout,
    )
    .await;
}

#[tokio::test]
async fn send_connection_reset_warns_immediately_when_published_cache_is_no_longer_usable() {
    assert_send_failure_warns_immediately_when_published_cache_is_no_longer_usable(
        SendFailure::ConnectionReset,
    )
    .await;
}

async fn assert_send_failure_warns_immediately_when_published_cache_is_no_longer_usable(
    send_failure: SendFailure,
) {
    #[derive(Debug)]
    enum CacheDamage {
        Missing,
        Corrupt,
        Untrusted,
    }
    for damage in [
        CacheDamage::Missing,
        CacheDamage::Corrupt,
        CacheDamage::Untrusted,
    ] {
        let captured = NotifyingCapturedEvents::default();
        let _subscriber =
            tracing::subscriber::set_default(tracing_subscriber::registry().with(captured.clone()));
        let (action, release) = send_failure.action();
        let mut server = RawHttpTestServer::spawn(exhaust_resets(vec![
            RawHttpAction::Respond(catalog_response()),
            action,
            RawHttpAction::Respond(catalog_response()),
        ]))
        .await;
        let refresh = Refresh::start(&mut server).await;
        // Only host filesystem interference can damage an already published
        // cache; no catalog API response can construct these conditions.
        match damage {
            CacheDamage::Missing => tokio::fs::remove_file(&refresh.cache_path).await.unwrap(),
            CacheDamage::Corrupt => tokio::fs::write(&refresh.cache_path, "{}").await.unwrap(),
            CacheDamage::Untrusted => {
                use std::os::unix::fs::PermissionsExt;
                tokio::fs::set_permissions(
                    &refresh.cache_path,
                    std::fs::Permissions::from_mode(0o666),
                )
                .await
                .unwrap();
            }
        }
        let (failure, _) = next_send_failure(&mut server, &captured, release).await;
        assert_eq!(failure.level, Level::WARN, "{damage:?}: {failure:?}");
        assert_eq!(
            failure.fields["message"],
            if matches!(damage, CacheDamage::Missing) {
                "periodic builtin firewall catalog refresh failed; cache is missing"
            } else {
                "periodic builtin firewall catalog refresh failed; cache is unusable"
            }
        );
        // Successful publication must still repair the unusable cache.
        advance_interval(&captured).await;
        server.next_request("catalog repair").await;
        captured
            .wait_for(
                Duration::from_secs(5),
                "cache repair did not finish",
                |entries| {
                    entries
                        .iter()
                        .any(|event| {
                            event.fields.get("message").is_some_and(|message| {
                                message == "builtin firewall catalog cache refreshed"
                            })
                        })
                        .then_some(())
                },
            )
            .await;
        let cache: BuiltinFirewallCatalogCache =
            serde_json::from_slice(&tokio::fs::read(&refresh.cache_path).await.unwrap()).unwrap();
        assert_eq!(cache.firewalls, catalog("github").firewalls);
        refresh.handle.shutdown().await;
        server.assert_finished().await;
    }
}

#[tokio::test]
async fn cancellation_after_send_timeout_does_not_fabricate_recovery() {
    assert_cancellation_after_send_failure_does_not_fabricate_recovery(SendFailure::Timeout).await;
}

#[tokio::test]
async fn cancellation_after_send_connection_reset_does_not_fabricate_recovery() {
    assert_cancellation_after_send_failure_does_not_fabricate_recovery(
        SendFailure::ConnectionReset,
    )
    .await;
}

async fn assert_cancellation_after_send_failure_does_not_fabricate_recovery(
    send_failure: SendFailure,
) {
    let captured = NotifyingCapturedEvents::default();
    let _subscriber =
        tracing::subscriber::set_default(tracing_subscriber::registry().with(captured.clone()));
    let (action, release) = send_failure.action();
    let mut server = RawHttpTestServer::spawn(exhaust_resets(vec![
        RawHttpAction::Respond(catalog_response()),
        action,
        RawHttpAction::WaitForDisconnect,
    ]))
    .await;
    let refresh = Refresh::start(&mut server).await;
    let original = tokio::fs::read(&refresh.cache_path).await.unwrap();
    assert_eq!(
        next_send_failure(&mut server, &captured, release)
            .await
            .0
            .level,
        Level::INFO
    );
    advance_interval(&captured).await;
    server
        .next_request("refresh cancelled before response")
        .await;
    refresh.handle.shutdown().await;
    server.assert_finished().await;
    assert!(!captured.entries().iter().any(|event| {
        event
            .fields
            .get("message")
            .is_some_and(|message| message.contains("builtin firewall catalog refresh"))
    }));
    assert_eq!(
        tokio::fs::read(&refresh.cache_path).await.unwrap(),
        original
    );
}
