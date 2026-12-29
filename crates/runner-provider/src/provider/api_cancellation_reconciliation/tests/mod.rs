use super::*;
use crate::axiom_layer::{init_with_base_url, with_ingest_filter};
use crate::http::{HttpClient, HttpClientConfig};
use crate::run_cancellation::{RunCancellationRegistration, RunCancellationRegistry};
use crate::test_fixtures::raw_http::{RawHttpAction, RawHttpTestServer, read_http_request};
use crate::test_fixtures::tracing_notify::NotifyingCapturedEvents;
use httpmock::{HttpMockRequest, HttpMockResponse, MockServer};
use raw_http_test_support::clock::advance_timer_phase;
use serde_json::Value;
use std::future::Future;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, oneshot};
use tokio_util::task::AbortOnDropHandle;
use tracing::Level;
use tracing_subscriber::prelude::*;
use tracing_test_support::{CapturedEvent, CapturedEvents};

const FAILURE: &str = "cancellation reconciliation read failed; will retry";
const DEGRADED: &str = "cancellation reconciliation reads degraded; will retry";
const RECOVERED: &str = "cancellation reconciliation read recovered";

mod coalescing;
mod http_status;

struct Request {
    text: String,
    socket: TcpStream,
    at: Instant,
}

impl Request {
    fn run_id(&self) -> RunId {
        self.text
            .split_whitespace()
            .nth(1)
            .unwrap()
            .split('/')
            .nth(4)
            .unwrap()
            .parse()
            .unwrap()
    }

    async fn respond(mut self, status: &str, body: &str) {
        self.socket
            .write_all(
                format!(
                    "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len(),
                )
                .as_bytes(),
            )
            .await
            .unwrap();
        self.socket.shutdown().await.unwrap();
    }

    async fn mode(self, run_id: RunId, mode: Option<&str>) {
        self.respond(
            "200 OK",
            &serde_json::json!({
                "protocolVersion": 1, "runId": run_id, "state": "present", "mode": mode,
            })
            .to_string(),
        )
        .await;
    }

    async fn disconnected(mut self) {
        let mut byte = [0];
        assert_eq!(bounded(self.socket.read(&mut byte)).await.unwrap(), 0);
    }
}

struct Server {
    // Request abort before releasing queued requests and their sockets.
    task: AbortOnDropHandle<()>,
    url: String,
    requests: mpsc::Receiver<Request>,
}

struct FirstRequestGate {
    accepted: oneshot::Sender<Instant>,
    release: oneshot::Receiver<()>,
}

impl Server {
    async fn new() -> Self {
        Self::with_first_request_gate(None).await
    }

    async fn with_first_request_gate(mut gate: Option<FirstRequestGate>) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let (tx, requests) = mpsc::channel(128);
        let task = tokio::spawn(async move {
            loop {
                let (mut socket, _) = listener.accept().await.unwrap();
                if let Some(gate) = gate.take() {
                    gate.accepted.send(Instant::now()).unwrap();
                    gate.release.await.unwrap();
                }
                let text = read_http_request(&mut socket).await.unwrap();
                if tx
                    .send(Request {
                        text,
                        socket,
                        at: Instant::now(),
                    })
                    .await
                    .is_err()
                {
                    return;
                }
            }
        });
        Self {
            url,
            requests,
            task: AbortOnDropHandle::new(task),
        }
    }

    fn controller(&self) -> CancellationReconciliation {
        controller_for_url(self.url.clone())
    }

    async fn next(&mut self) -> Request {
        bounded(self.requests.recv()).await.unwrap()
    }
}

fn controller_for_url(api_url: String) -> CancellationReconciliation {
    CancellationReconciliation::new(
        HttpClient::new(HttpClientConfig {
            api_url,
            vercel_bypass: None,
            client_session_id: "cancellation-test".into(),
            runner_version: env!("CARGO_PKG_VERSION"),
        })
        .unwrap(),
        "test/group".into(),
        RunnerProcessIdentity::new(uuid::Uuid::from_u128(42), 7).unwrap(),
        CancellationToken::new(),
    )
}

fn events_in(entries: &[CapturedEvent], message: &str) -> Vec<CapturedEvent> {
    entries
        .iter()
        .filter(|event| event.fields.get("message").map(String::as_str) == Some(message))
        .cloned()
        .collect()
}

fn events(captured: &CapturedEvents, message: &str) -> Vec<CapturedEvent> {
    events_in(&captured.entries(), message)
}

fn notifying_events(captured: &NotifyingCapturedEvents, message: &str) -> Vec<CapturedEvent> {
    events_in(&captured.entries(), message)
}

async fn wait_for_notifying_events(
    captured: &NotifyingCapturedEvents,
    message: &str,
    count: usize,
) -> Vec<CapturedEvent> {
    captured
        .wait_for(
            Duration::from_secs(5),
            &format!("timed out waiting for {count} `{message}` event(s)"),
            |entries| {
                let matched = events_in(entries, message);
                (matched.len() >= count).then_some(matched)
            },
        )
        .await
}

fn request_context() -> ApiRequestContext {
    ApiRequestContext {
        endpoint_label: "run cancellation reconciliation",
        method: "GET".into(),
        host: "api.example.test".into(),
        path: "/api/runners/runs/test/cancellation".into(),
        client_request_id: "request-test".into(),
        client_session_id: "session-test".into(),
        client_version: "runner-test".into(),
    }
}

async fn bounded<T>(future: impl Future<Output = T>) -> T {
    tokio::time::timeout(Duration::from_secs(5), future)
        .await
        .expect("observable operation timed out")
}

async fn observe(
    controller: &CancellationReconciliation,
    registry: &RunCancellationRegistry,
    run_id: RunId,
) -> RunCancellationRegistration {
    let registration = registry.register(run_id).await.unwrap();
    assert!(controller.observe(run_id, registration.handle(), "sandbox-test-token".into()));
    registration
}

#[tokio::test]
async fn real_connection_reset_keeps_typed_safe_request_context() {
    let server = RawHttpTestServer::spawn(vec![
        RawHttpAction::ResetConnection,
        RawHttpAction::ResetConnection,
    ])
    .await;
    let controller = controller_for_url(server.url());
    let run_id = RunId::new_v4();

    let result = controller.client.read(run_id, "sandbox-test-token").await;
    let Err(ReadError::Transport(error)) = result else {
        panic!("expected a typed transport error, got {result:?}");
    };
    assert_eq!(error.failure_cause, ApiTransportCause::ConnectionReset);
    assert_eq!(
        error.request.endpoint_label,
        "run cancellation reconciliation"
    );
    assert_eq!(error.request.method, "GET");
    assert_eq!(
        error.request.path,
        format!("/api/runners/runs/{run_id}/cancellation")
    );
    assert!(!error.request.client_request_id.is_empty());
    assert_eq!(error.request.client_session_id, "cancellation-test");
    assert!(!error.request.client_version.is_empty());
    assert!(!format!("{error:?}").contains("sandbox-test-token"));

    server.assert_finished().await;
    controller.shutdown().await;
}

#[tokio::test]
async fn recovered_status_and_outer_deadline_keep_the_final_wire_attempt_identity() {
    for expire in [false, true] {
        let mut server = Server::new().await;
        let controller = server.controller();
        let read = controller
            .client
            .read(RunId::new_v4(), "sandbox-test-token");
        tokio::pin!(read);
        let mut ids = Vec::new();
        let mut final_peer = None;
        for _ in 0..2 {
            let request = tokio::select! {
                biased;
                request = server.next() => request,
                result = &mut read => panic!("read completed before the recovery request: {result:?}"),
            };
            ids.push(
                request
                    .text
                    .lines()
                    .find_map(|line| {
                        let (name, value) = line.split_once(':')?;
                        name.eq_ignore_ascii_case("x-client-request-id")
                            .then_some(value.trim().to_owned())
                    })
                    .unwrap(),
            );
            if ids.len() == 1 {
                request.socket.set_zero_linger().unwrap();
            } else {
                final_peer = Some(request);
            }
        }
        assert_ne!(ids[0], ids[1]);
        let peer = final_peer.unwrap();
        let waiting_peer = if expire {
            Some(peer)
        } else {
            peer.respond("403 Forbidden", "").await;
            None
        };
        if expire {
            tokio::time::pause();
            tokio::time::advance(REQUEST_DEADLINE + Duration::from_millis(1)).await;
        }
        let result = read.await;
        if expire {
            tokio::time::resume();
        }
        let context = match result {
            Err(ReadError::Deadline(context)) if expire => context,
            Err(ReadError::Status { status, request })
                if !expire && status == StatusCode::FORBIDDEN =>
            {
                request
            }
            other => panic!("expected final status or deadline: {other:?}"),
        };
        assert_eq!(context.client_request_id, ids[1]);
        if let Some(peer) = waiting_peer {
            peer.disconnected().await;
        }
        assert!(server.requests.try_recv().is_err());
        controller.shutdown().await;
        server.task.abort();
        assert!(server.task.await.unwrap_err().is_cancelled());
    }
}

#[tokio::test]
async fn truncated_body_keeps_typed_cause_and_secret_free_diagnostics() {
    let captured = CapturedEvents::default();
    let _subscriber =
        tracing::subscriber::set_default(tracing_subscriber::registry().with(captured.clone()));
    let server = RawHttpTestServer::spawn(vec![RawHttpAction::Respond(
        b"HTTP/1.1 200 OK\r\nContent-Length: 256\r\nConnection: close\r\n\r\nprivate-response-body"
            .to_vec(),
    )])
    .await;
    let controller = controller_for_url(server.url());
    let run_id = RunId::new_v4();

    let result = controller.client.read(run_id, "sandbox-test-token").await;
    let Err(error @ ReadError::Body(cause)) = result else {
        panic!("expected a typed response-body error, got {result:?}");
    };
    assert_eq!(cause, ApiTransportCause::UnexpectedEof);

    let mut failures = ReadFailures::default();
    failures.record(run_id, &error);
    let events = events(&captured, FAILURE);
    assert_eq!(events.len(), 1);
    assert_eq!(events[0].level, Level::WARN);
    assert_eq!(events[0].fields["status"], "200");
    assert_eq!(events[0].fields["failure_stage"], "body");
    assert_eq!(events[0].fields["failure_kind"], "body");
    assert_eq!(events[0].fields["failure_cause"], "unexpected_eof");
    let diagnostic = format!("{:?}", captured.entries());
    assert!(!diagnostic.contains("private-response-body"));
    assert!(!diagnostic.contains("sandbox-test-token"));

    server.assert_finished().await;
    controller.shutdown().await;
}

#[tokio::test(start_paused = true)]
async fn transient_episode_warns_once_after_one_interval_and_reports_recovery() {
    let captured = CapturedEvents::default();
    let _subscriber =
        tracing::subscriber::set_default(tracing_subscriber::registry().with(captured.clone()));
    let run_id = RunId::new_v4();
    let reset = ReadError::Transport(Box::new(ApiTransportError {
        request: request_context(),
        failure_kind: ApiFailureKind::Request,
        failure_cause: ApiTransportCause::ConnectionReset,
        summary: "connection reset without a URL or credential".into(),
    }));
    let mut failures = ReadFailures::default();

    failures.record(run_id, &reset);
    let first = events(&captured, FAILURE);
    assert_eq!(first.len(), 1);
    assert_eq!(first[0].level, Level::INFO);
    assert_eq!(first[0].fields["failure_kind"], "request");
    assert_eq!(first[0].fields["failure_cause"], "connection_reset");
    assert_eq!(first[0].fields["degraded"], "false");
    assert_eq!(first[0].fields["will_retry"], "true");

    tokio::time::advance(INTERVAL).await;
    failures.record(run_id, &reset);
    failures.record(run_id, &reset);
    let degraded = events(&captured, DEGRADED);
    assert_eq!(degraded.len(), 1);
    assert_eq!(degraded[0].level, Level::WARN);
    assert_eq!(degraded[0].fields["consecutive_failures"], "2");
    assert_eq!(degraded[0].fields["failure_elapsed_ms"], "30000");
    assert_eq!(degraded[0].fields["degraded"], "true");

    failures.recover(run_id);
    let recovered = events(&captured, RECOVERED);
    assert_eq!(recovered.len(), 1);
    assert_eq!(recovered[0].level, Level::INFO);
    assert_eq!(recovered[0].fields["recovered_after_failures"], "3");
    assert_eq!(recovered[0].fields["was_degraded"], "true");
    let debug = format!("{:?}", captured.entries());
    assert!(!debug.contains("sandbox-test-token"));
    assert!(!debug.contains("connection reset without a URL or credential"));
}

#[tokio::test]
async fn genuine_failure_is_the_only_axiom_ingested_event_in_an_episode() {
    let axiom = MockServer::start_async().await;
    let ingested = Arc::new(Mutex::new(Vec::<Value>::new()));
    let sink = Arc::clone(&ingested);
    let ingest = axiom
        .mock_async(move |when, then| {
            when.method(httpmock::Method::POST)
                .path("/v1/ingest/vm0-web-logs-test");
            then.respond_with(move |request: &HttpMockRequest| {
                let batch: Vec<Value> = serde_json::from_slice(request.body_ref()).unwrap();
                sink.lock().unwrap().extend(batch);
                HttpMockResponse::builder().status(200).build()
            });
        })
        .await;
    let (layer, guard) = init_with_base_url(&axiom.base_url(), "test", "test").unwrap();
    let captured = CapturedEvents::default();
    let _subscriber = tracing::subscriber::set_default(
        tracing_subscriber::registry()
            .with(captured.clone())
            .with(with_ingest_filter(layer)),
    );
    let run_id = RunId::new_v4();
    let mut failures = ReadFailures::default();

    failures.record(run_id, &ReadError::Deadline(Box::new(request_context())));
    failures.record(
        run_id,
        &ReadError::Status {
            status: StatusCode::FORBIDDEN,
            request: Box::new(request_context()),
        },
    );
    failures.record(
        run_id,
        &ReadError::Status {
            status: StatusCode::BAD_GATEWAY,
            request: Box::new(request_context()),
        },
    );
    guard.shutdown().await;

    assert_eq!(events(&captured, FAILURE).len(), 2);
    assert_eq!(events(&captured, DEGRADED).len(), 0);
    assert!(ingest.calls_async().await > 0);
    let ingested = ingested.lock().unwrap();
    assert_eq!(ingested.len(), 1);
    assert_eq!(ingested[0]["message"], FAILURE);
    assert_eq!(ingested[0]["level"], "warn");
    assert_eq!(ingested[0]["status"], 403);
    assert_eq!(ingested[0]["failure_stage"], "status");
    assert_eq!(ingested[0]["consecutive_failures"], 2);
}

#[tokio::test]
async fn retirement_does_not_claim_recovery_after_a_real_reset() {
    let captured = NotifyingCapturedEvents::default();
    let _subscriber =
        tracing::subscriber::set_default(tracing_subscriber::registry().with(captured.clone()));
    let mut server = RawHttpTestServer::spawn(vec![
        RawHttpAction::ResetConnection,
        RawHttpAction::ResetConnection,
    ])
    .await;
    let controller = controller_for_url(server.url());
    let registry = RunCancellationRegistry::new();
    let run_id = RunId::new_v4();
    let registration = observe(&controller, &registry, run_id).await;

    server
        .next_request("cancellation reconciliation read")
        .await;
    server.next_request("shared reset recovery").await;
    server.assert_finished().await;
    wait_for_notifying_events(&captured, FAILURE, 1).await;
    assert!(registration.unregister().await);
    controller.shutdown().await;

    assert_eq!(notifying_events(&captured, FAILURE).len(), 1);
    assert!(notifying_events(&captured, RECOVERED).is_empty());
}

#[tokio::test]
async fn real_reset_then_present_null_reports_local_recovery_without_cancellation() {
    let captured = NotifyingCapturedEvents::default();
    let _subscriber =
        tracing::subscriber::set_default(tracing_subscriber::registry().with(captured.clone()));
    let run_id = RunId::new_v4();
    let response = serde_json::json!({
        "protocolVersion": 1,
        "runId": run_id,
        "state": "present",
        "mode": null,
    })
    .to_string();
    let mut server = RawHttpTestServer::spawn(vec![
        RawHttpAction::ResetConnection,
        RawHttpAction::ResetConnection,
        RawHttpAction::Respond(crate::test_fixtures::raw_http::json_response(
            "200 OK", &response,
        )),
    ])
    .await;
    let controller = controller_for_url(server.url());
    let registry = RunCancellationRegistry::new();
    let registration = observe(&controller, &registry, run_id).await;

    server
        .next_request("initial cancellation reconciliation read")
        .await;
    server.next_request("shared reset recovery").await;
    wait_for_notifying_events(&captured, FAILURE, 1).await;
    advance_timer_phase(INTERVAL).await;
    server
        .next_request("cancellation reconciliation retry")
        .await;
    wait_for_notifying_events(&captured, RECOVERED, 1).await;

    assert!(!registration.is_cancelled());
    assert!(registration.unregister().await);
    controller.shutdown().await;
    server.assert_finished().await;

    let failures = notifying_events(&captured, FAILURE);
    assert_eq!(failures.len(), 1);
    assert_eq!(failures[0].level, Level::INFO);
    assert_eq!(failures[0].fields["failure_cause"], "connection_reset");
    assert!(notifying_events(&captured, DEGRADED).is_empty());
    let recoveries = notifying_events(&captured, RECOVERED);
    assert_eq!(recoveries.len(), 1);
    assert_eq!(recoveries[0].level, Level::INFO);
    assert_eq!(recoveries[0].fields["recovered_after_failures"], "1");
    assert_eq!(recoveries[0].fields["was_degraded"], "false");
}

#[tokio::test]
async fn authenticated_read_accepts_only_explicit_complete_matching_v1_results() {
    let mut server = Server::new().await;
    let controller = server.controller();
    let run_id = RunId::new_v4();
    let expected = run_id.to_string();
    let cases = [
        (
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"present","mode":"cooperative"}),
            Ok(Some(Mode::Cooperative)),
        ),
        (
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"present","mode":"hard"}),
            Ok(Some(Mode::Hard)),
        ),
        (
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"gone"}),
            Ok(Some(Mode::Hard)),
        ),
        (
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"present","mode":null}),
            Ok(None),
        ),
        (
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"unavailable"}),
            Ok(None),
        ),
        (
            serde_json::json!({"protocolVersion":2,"runId":run_id,"state":"gone"}),
            Err(ReadError::Identity),
        ),
        (
            serde_json::json!({"protocolVersion":1,"runId":RunId::new_v4(),"state":"gone"}),
            Err(ReadError::Identity),
        ),
        (
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"present"}),
            Err(ReadError::Contract),
        ),
        (
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"present","mode":"timeout"}),
            Err(ReadError::Contract),
        ),
        (
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"deleted"}),
            Err(ReadError::Contract),
        ),
        (
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"gone","mode":"hard"}),
            Err(ReadError::Contract),
        ),
        (
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"gone","extra":true}),
            Err(ReadError::Contract),
        ),
    ];
    for (body, expected_result) in cases {
        let client = controller.client.clone();
        let read = tokio::spawn(async move { client.read(run_id, "sandbox-test-token").await });
        let request = server.next().await;
        assert!(
            request
                .text
                .starts_with(&format!("GET /api/runners/runs/{expected}/cancellation?"))
        );
        assert!(request.text.contains("runnerGroup=test%2Fgroup"));
        assert!(
            request
                .text
                .contains("runnerId=00000000-0000-0000-0000-00000000002a")
        );
        assert!(request.text.contains("heartbeatGeneration=7"));
        assert!(
            request
                .text
                .contains("authorization: Bearer sandbox-test-token")
        );
        request.respond("200 OK", &body.to_string()).await;
        assert_eq!(read.await.unwrap(), expected_result);
    }
    for status in [
        "401 Unauthorized",
        "403 Forbidden",
        "404 Not Found",
        "429 Too Many Requests",
        "500 Internal Server Error",
        "503 Service Unavailable",
    ] {
        let client = controller.client.clone();
        let read = tokio::spawn(async move { client.read(run_id, "sandbox-test-token").await });
        server
            .next()
            .await
            .respond(
                status,
                &serde_json::json!({
                    "protocolVersion":1,"runId":run_id,"state":"gone"
                })
                .to_string(),
            )
            .await;
        assert!(matches!(read.await.unwrap(), Err(ReadError::Status { .. })));
    }
    for body in ["not json".into(), "x".repeat(MAX_RESPONSE_BYTES + 1)] {
        let client = controller.client.clone();
        let read = tokio::spawn(async move { client.read(run_id, "sandbox-test-token").await });
        server.next().await.respond("200 OK", &body).await;
        assert!(read.await.unwrap().is_err());
    }
    controller.shutdown().await;
}

#[tokio::test]
async fn cooperative_keeps_observing_and_dispatch_cadence_excludes_response_time() {
    let mut server = Server::new().await;
    let controller = server.controller();
    let registry = RunCancellationRegistry::new();
    let run_id = RunId::new_v4();
    let registration = observe(&controller, &registry, run_id).await;
    let first = server.next().await;
    let initial_dispatch = first.at;
    advance_timer_phase(Duration::from_secs(9)).await;
    first.mode(run_id, Some("cooperative")).await;
    bounded(
        registration
            .handle()
            .signals()
            .cooperative_user()
            .cancelled(),
    )
    .await;
    assert!(!registration.handle().is_hard_cancelled());
    let pre_tick = (initial_dispatch + INTERVAL - Duration::from_secs(5))
        .saturating_duration_since(Instant::now());
    advance_timer_phase(pre_tick).await;
    tokio::task::yield_now().await;
    assert!(server.requests.try_recv().is_err());
    advance_timer_phase(Duration::from_secs(5)).await;
    let second = server.next().await;
    let elapsed = second.at - initial_dispatch;
    assert!(
        elapsed >= INTERVAL && elapsed < INTERVAL + Duration::from_secs(5),
        "expected dispatch cadence near {INTERVAL:?}, got {elapsed:?}"
    );
    second.mode(run_id, Some("hard")).await;
    bounded(registration.handle().signals().hard().cancelled()).await;
    assert!(registration.unregister().await);
    controller.shutdown().await;
    assert!(controller.tasks.is_empty());
}

#[tokio::test]
async fn old_api_and_invalid_results_recover_on_normal_ticks_without_stopping() {
    let mut server = Server::new().await;
    let controller = server.controller();
    let registry = RunCancellationRegistry::new();
    let run_id = RunId::new_v4();
    let registration = observe(&controller, &registry, run_id).await;
    let mut request = server.next().await;
    let mut dispatched = request.at;
    for (status, body) in [
        ("404 Not Found", "missing endpoint".to_string()),
        ("401 Unauthorized", "expired credential".to_string()),
        (
            "200 OK",
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"present","mode":null})
                .to_string(),
        ),
        (
            "200 OK",
            serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"unavailable"})
                .to_string(),
        ),
        (
            "200 OK",
            serde_json::json!({"protocolVersion":2,"runId":run_id,"state":"gone"}).to_string(),
        ),
        ("200 OK", "malformed".to_string()),
    ] {
        request.respond(status, &body).await;
        advance_timer_phase(INTERVAL).await;
        request = server.next().await;
        let elapsed = request.at - dispatched;
        assert!(
            elapsed >= INTERVAL && elapsed < INTERVAL + Duration::from_secs(5),
            "expected normal tick cadence near {INTERVAL:?}, got {elapsed:?}"
        );
        dispatched = request.at;
        assert!(!registration.is_cancelled());
    }
    request
        .respond(
            "200 OK",
            &serde_json::json!({"protocolVersion":1,"runId":run_id,"state":"gone"}).to_string(),
        )
        .await;
    bounded(registration.handle().signals().hard().cancelled()).await;
    registration.unregister().await;
    controller.shutdown().await;
}

#[tokio::test]
async fn retirement_joins_an_inflight_read_and_cannot_target_replacement() {
    let mut server = Server::new().await;
    let controller = server.controller();
    let registry = RunCancellationRegistry::new();
    let run_id = RunId::new_v4();
    let old = observe(&controller, &registry, run_id).await;
    let request = server.next().await;
    assert!(bounded(old.unregister()).await);
    request.disconnected().await;
    let successor = registry.register(run_id).await.unwrap();
    assert!(!controller.observe(run_id, old.handle(), "stale-token".into()));
    assert!(
        !old.handle()
            .request_reconciled_cancellation(Mode::Hard)
            .await
    );
    assert!(!successor.is_cancelled());
    assert!(!old.unregister().await);
    assert!(registry.contains(run_id).await);
    successor.unregister().await;
    controller.shutdown().await;
    assert!(controller.tasks.is_empty());
}

#[tokio::test]
async fn retirement_and_shutdown_cancel_gate_waits_without_acquiring_the_gate() {
    let mut server = Server::new().await;
    let controller = server.controller();
    let registry = RunCancellationRegistry::new();
    let run_id = RunId::new_v4();
    let registration = registry.register(run_id).await.unwrap();
    let gate = registration.handle().transfer_guard().await;
    assert!(controller.observe(run_id, registration.handle(), "sandbox-test-token".into()));
    server.next().await.mode(run_id, Some("hard")).await;
    bounded(registration.unregister()).await;
    bounded(controller.shutdown()).await;
    assert!(controller.tasks.is_empty());
    assert!(!registration.is_cancelled());
    assert!(!controller.observe(run_id, RunCancellationHandle::new(), "late-token".into()));
    drop(gate);
}

#[tokio::test]
async fn dropping_provider_owner_cancels_reads_and_releases_tracked_credentials() {
    let mut server = Server::new().await;
    let controller = server.controller();
    let registry = RunCancellationRegistry::new();
    let registration = observe(&controller, &registry, RunId::new_v4()).await;
    let request = server.next().await;
    let tasks = controller.tasks.clone();
    drop(controller);
    bounded(tasks.wait()).await;
    request.disconnected().await;
    registration.unregister().await;
    assert!(tasks.is_empty());
}

#[tokio::test]
async fn whole_body_deadline_releases_capacity_without_an_immediate_retry() {
    let captured = CapturedEvents::default();
    let _subscriber =
        tracing::subscriber::set_default(tracing_subscriber::registry().with(captured.clone()));
    let mut server = Server::new().await;
    let controller = server.controller();
    let registry = RunCancellationRegistry::new();
    let run_id = RunId::new_v4();
    let registration = observe(&controller, &registry, run_id).await;
    let mut request = server.next().await;
    let dispatched = request.at;
    request
        .socket
        .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 200\r\n\r\n{\"state\":")
        .await
        .unwrap();
    advance_timer_phase(REQUEST_DEADLINE).await;
    request.disconnected().await;
    assert!(!registration.is_cancelled());
    assert_eq!(controller.permits.available_permits(), MAX_CONCURRENT_READS);
    let pre_tick =
        (dispatched + INTERVAL - Duration::from_secs(5)).saturating_duration_since(Instant::now());
    advance_timer_phase(pre_tick).await;
    tokio::task::yield_now().await;
    assert!(server.requests.try_recv().is_err());
    advance_timer_phase(Duration::from_secs(5)).await;
    let retry = server.next().await;
    let elapsed = retry.at - dispatched;
    assert!(
        elapsed >= INTERVAL && elapsed < INTERVAL + Duration::from_secs(5),
        "expected retry near {INTERVAL:?}, got {elapsed:?}"
    );
    retry.mode(run_id, Some("hard")).await;
    bounded(registration.handle().signals().hard().cancelled()).await;
    registration.unregister().await;
    controller.shutdown().await;

    let entries = captured.entries();
    let failures: Vec<_> = entries
        .iter()
        .enumerate()
        .filter(|(_, event)| event.fields.get("message").map(String::as_str) == Some(FAILURE))
        .collect();
    assert_eq!(failures.len(), 1);
    assert_eq!(failures[0].1.level, Level::INFO);
    assert_eq!(failures[0].1.fields["failure_stage"], "deadline");
    assert_eq!(failures[0].1.fields["failure_kind"], "timeout");
    assert_eq!(failures[0].1.fields["failure_cause"], "timeout");
    let recoveries: Vec<_> = entries
        .iter()
        .enumerate()
        .filter(|(_, event)| event.fields.get("message").map(String::as_str) == Some(RECOVERED))
        .collect();
    assert_eq!(recoveries.len(), 1);
    let observed = entries
        .iter()
        .position(|event| {
            event.fields.get("message").map(String::as_str)
                == Some("cancellation reconciliation observed stop intent")
        })
        .unwrap();
    assert!(failures[0].0 < recoveries[0].0);
    assert!(recoveries[0].0 < observed);
}

#[tokio::test]
async fn chunked_body_bound_is_enforced_without_content_length() {
    let mut server = Server::new().await;
    let controller = server.controller();
    let run_id = RunId::new_v4();
    let client = controller.client.clone();
    let read = tokio::spawn(async move { client.read(run_id, "sandbox-test-token").await });
    let mut request = server.next().await;
    let body = "x".repeat(MAX_RESPONSE_BYTES + 1);
    request
        .socket
        .write_all(
            format!(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n{:x}\r\n{body}\r\n0\r\n\r\n",
                body.len(),
            )
            .as_bytes(),
        )
        .await
        .unwrap();
    assert_eq!(bounded(read).await.unwrap(), Err(ReadError::Oversized));
    controller.shutdown().await;
}

#[tokio::test]
async fn chunked_body_bound_accumulates_small_chunks_and_accepts_exact_limit() {
    for (body_len, expected) in [
        (MAX_RESPONSE_BYTES, Ok(Some(Mode::Hard))),
        (MAX_RESPONSE_BYTES + 1, Err(ReadError::Oversized)),
    ] {
        let run_id = RunId::new_v4();
        let mut body = serde_json::json!({
            "protocolVersion": 1, "runId": run_id, "state": "present", "mode": "hard",
        })
        .to_string()
        .into_bytes();
        // Keep the decision valid so JSON validation cannot mask a missing size check.
        body.resize(body_len, b' ');
        let mut response =
            b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".to_vec();
        for chunk in body.chunks(256) {
            response.extend_from_slice(format!("{:x}\r\n", chunk.len()).as_bytes());
            response.extend_from_slice(chunk);
            response.extend_from_slice(b"\r\n");
        }
        response.extend_from_slice(b"0\r\n\r\n");

        let server = RawHttpTestServer::spawn(vec![RawHttpAction::Respond(response)]).await;
        let controller = controller_for_url(server.url());
        let result = bounded(controller.client.read(run_id, "sandbox-test-token")).await;
        server.assert_finished().await;
        controller.shutdown().await;
        assert_eq!(result, expected, "decoded body length: {body_len}");
    }
}

#[tokio::test]
async fn redirected_response_cannot_authorize_disappearance() {
    let mut server = Server::new().await;
    let mut redirect = Server::new().await;
    let controller = server.controller();
    let run_id = RunId::new_v4();
    let client = controller.client.clone();
    let read = tokio::spawn(async move { client.read(run_id, "sandbox-test-token").await });
    let mut request = server.next().await;
    request.socket.write_all(format!(
        "HTTP/1.1 302 Found\r\nLocation: {}/other\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
        redirect.url,
    ).as_bytes()).await.unwrap();
    request.socket.shutdown().await.unwrap();
    redirect
        .next()
        .await
        .respond(
            "200 OK",
            &serde_json::json!({
                "protocolVersion": 1, "runId": run_id, "state": "gone",
            })
            .to_string(),
        )
        .await;
    assert_eq!(bounded(read).await.unwrap(), Err(ReadError::Redirect));
    controller.shutdown().await;
}

#[tokio::test]
async fn eight_reads_bound_capacity_fifo_and_observation_under_continuous_arrivals() {
    let mut server = Server::new().await;
    let controller = server.controller();
    let registry = RunCancellationRegistry::new();
    let mut registrations = Vec::new();
    let mut held = Vec::new();
    for _ in 0..MAX_CONCURRENT_READS {
        let run_id = RunId::new_v4();
        registrations.push((run_id, observe(&controller, &registry, run_id).await));
        held.push(server.next().await);
    }
    let started = Instant::now();
    assert_eq!(controller.permits.available_permits(), 0);

    // Poll these real read futures once while all permits are held. This
    // establishes FIFO queue position explicitly instead of hoping spawned
    // tasks happened to run before the next arrival.
    let mut queued = Vec::new();
    let mut intents = Vec::new();
    let mut ids = Vec::new();
    for _ in 0..24 {
        let id = RunId::new_v4();
        let intent = RunCancellationHandle::new();
        let mut pending = intent.stop_intent();
        pending.borrow_and_update();
        intents.push(pending);
        ids.push(id);
        let mut reader = Box::pin(read_loop(
            controller.client.clone(),
            controller.permits.clone(),
            id,
            "queued-token".into(),
            intent,
        ));
        assert!(futures_util::poll!(&mut reader).is_pending());
        // sleep_until(now) may first yield once; explicitly poll again to
        // enqueue the acquisition before advancing the clock.
        assert!(futures_util::poll!(&mut reader).is_pending());
        queued.push(reader);
    }
    let reader_tasks = TaskTracker::new();
    let stop = CancellationToken::new();
    for reader in queued {
        let cancel = stop.clone();
        reader_tasks.spawn(async move {
            tokio::select! { () = cancel.cancelled() => {}, () = reader => {} }
        });
    }
    reader_tasks.close();

    // Each healthy response takes nine seconds. New arrivals join behind
    // already-due work, while old observers also become due again at t=30.
    let mut next_id = 0;
    for batch in 0..3 {
        advance_timer_phase(Duration::from_secs(9)).await;
        for request in held.drain(..) {
            let id = request.run_id();
            request.mode(id, Some("hard")).await;
        }
        let expected: std::collections::HashSet<_> = ids
            .iter()
            .skip(next_id)
            .take(MAX_CONCURRENT_READS)
            .copied()
            .collect();
        let mut received = std::collections::HashSet::new();
        for _ in 0..MAX_CONCURRENT_READS {
            let request = server.next().await;
            received.insert(request.run_id());
            next_id += 1;
            held.push(request);
        }
        assert_eq!(
            received, expected,
            "already-queued batch {batch} precedes later arrivals"
        );
        let newcomer = RunId::new_v4();
        registrations.push((newcomer, observe(&controller, &registry, newcomer).await));
        assert_eq!(controller.permits.available_permits(), 0);
    }
    advance_timer_phase(Duration::from_secs(9)).await;
    for request in held.drain(..) {
        let id = request.run_id();
        request.mode(id, Some("hard")).await;
    }
    for pending in &mut intents {
        bounded(pending.wait_for(|mode| *mode == Some(Mode::Hard)))
            .await
            .unwrap();
    }
    // All original 32 observers saw their explicit stop inside the conservative
    // 30 + ceil(N/8)*10 bound, including occupancy and three later arrivals.
    let peak = 32_usize + 3;
    let bound = INTERVAL + REQUEST_DEADLINE * peak.div_ceil(MAX_CONCURRENT_READS) as u32;
    assert!(Instant::now() - started <= bound);
    stop.cancel();
    bounded(reader_tasks.wait()).await;
    bounded(controller.shutdown()).await;
    for (_, registration) in registrations {
        registration.unregister().await;
    }
    assert_eq!(controller.permits.available_permits(), MAX_CONCURRENT_READS);
    assert!(controller.tasks.is_empty());
}
