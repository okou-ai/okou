mod provider;
mod upstream;

use std::{
    future::Future,
    io,
    pin::Pin,
    sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    },
    task::{Context, Poll},
    time::Duration,
};

use async_trait::async_trait;
use futures_util::{SinkExt, StreamExt};
use httpmock::MockServer;
use runner_provider::AblySideMessageHandler;
use runner_rpc_proto::{ResponseReader, write_request};
use sandbox::{AcceptedGuestRpc, GuestRpcAcceptor, GuestRpcStream, LazyGuestRpcEndpoint, Sandbox};
use sandbox_mock::MockSandbox;
use serde_json::{Value, json};
use tokio::{
    io::{AsyncRead, AsyncWrite, AsyncWriteExt, DuplexStream, ReadBuf},
    sync::{Mutex, Notify, mpsc, oneshot},
};
use tokio_tungstenite::{WebSocketStream, client_async, tungstenite::Message};

use self::provider::{Provider, ProviderConnection};
use super::*;
use crate::{
    guest_rpc,
    test_fixtures::{
        execution_context::execution_context_for_test,
        http::{HttpClientConfig, http_client},
        raw_http::{RawHttpAction, RawHttpTestServer, json_response},
    },
};

const TOKEN: &str = "vm0_official_runner_browser-test-token-canary";
const RUNTIME: &str = "abcdefghijklmnopabcdefghijklmnop";
const UPSTREAM_URL: &str = "wss://test.browser-use.com/cdp?key=upstream-secret-canary";
const INSTANCE: &str = "01931d43-f754-79d7-900f-bf21f9c9e49c";
const SANDBOX: &str = "browser-rpc-test";

async fn within<T>(future: impl Future<Output = T>) -> T {
    tokio::time::timeout(Duration::from_secs(8), future)
        .await
        .unwrap()
}

struct Stream {
    io: DuplexStream,
    reservations: Arc<AtomicUsize>,
}

impl GuestRpcStream for Stream {}

impl Drop for Stream {
    fn drop(&mut self) {
        self.reservations.fetch_sub(1, Ordering::SeqCst);
    }
}

impl AsyncRead for Stream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        read: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Pin::new(&mut self.io).poll_read(cx, read)
    }
}

impl AsyncWrite for Stream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        bytes: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.io).poll_write(cx, bytes)
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.io).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.io).poll_shutdown(cx)
    }
}

struct Acceptor {
    input: Mutex<mpsc::Receiver<AcceptedGuestRpc>>,
    reservations: Arc<AtomicUsize>,
    connected: Notify,
    guest: Mutex<()>,
}

impl Acceptor {
    fn channel() -> (mpsc::Sender<AcceptedGuestRpc>, Arc<Self>) {
        let (output, input) = mpsc::channel(4);
        (
            output,
            Arc::new(Self {
                input: Mutex::new(input),
                reservations: Arc::default(),
                connected: Notify::new(),
                guest: Mutex::new(()),
            }),
        )
    }

    async fn connect(&self, output: &mpsc::Sender<AcceptedGuestRpc>, id: &str) -> DuplexStream {
        let (guest, io) = tokio::io::duplex(64 * 1024);
        self.reservations.fetch_add(1, Ordering::SeqCst);
        output
            .send(AcceptedGuestRpc {
                sandbox_id: id.to_owned(),
                stream: Box::new(Stream {
                    io,
                    reservations: Arc::clone(&self.reservations),
                }),
                cancelled: CancellationToken::new(),
            })
            .await
            .unwrap();
        guest
    }
}

#[async_trait]
impl GuestRpcAcceptor for Acceptor {
    async fn accept(&self) -> io::Result<AcceptedGuestRpc> {
        let connection = self
            .input
            .lock()
            .await
            .recv()
            .await
            .ok_or_else(|| io::Error::from(io::ErrorKind::BrokenPipe))?;
        // Firecracker accepts the socket before locking the live Guest for admission.
        self.connected.notify_one();
        let _guest = self.guest.lock().await;
        Ok(connection)
    }
}

struct Endpoint {
    acceptor: Arc<Acceptor>,
    arms: AtomicUsize,
    disarms: AtomicUsize,
}

impl LazyGuestRpcEndpoint for Endpoint {
    fn arm(&self) -> io::Result<Arc<dyn GuestRpcAcceptor>> {
        self.arms.fetch_add(1, Ordering::SeqCst);
        Ok(self.acceptor.clone())
    }
    fn disarm(&self) {
        self.disarms.fetch_add(1, Ordering::SeqCst);
    }
}

struct Harness {
    api: MockServer,
    identity: RunnerProcessIdentity,
    run_id: RunId,
    runtime: guest_rpc::Runtime,
    owner: Arc<BrowserRuntime>,
    sandbox: MockSandbox,
    cancel: CancellationToken,
    run: guest_rpc::Run,
    rpc: Arc<Acceptor>,
    rpc_input: mpsc::Sender<AcceptedGuestRpc>,
    endpoint: Arc<Endpoint>,
    data_input: mpsc::Sender<AcceptedGuestRpc>,
    provider: Arc<Provider>,
    connections: Mutex<mpsc::Receiver<ProviderConnection>>,
}

impl Harness {
    async fn new() -> Self {
        Self::with_authority_url(None).await
    }

    async fn with_authority_url(url: Option<String>) -> Self {
        let api = MockServer::start_async().await;
        let identity = RunnerProcessIdentity::new(Uuid::new_v4(), 7).unwrap();
        let run_id = RunId::new_v4();
        let (rpc_input, rpc) = Acceptor::channel();
        let (data_input, acceptor) = Acceptor::channel();
        let endpoint = Arc::new(Endpoint {
            acceptor,
            arms: 0.into(),
            disarms: 0.into(),
        });
        let (provider, connections) = Provider::new();
        let owner = Arc::new(BrowserRuntime {
            authority: Authority::new(
                client(url.unwrap_or_else(|| api.base_url())),
                TOKEN,
                identity,
            )
            .unwrap(),
            upstream: provider.clone(),
            runs: std::sync::Mutex::default(),
        });
        let runtime = guest_rpc::Runtime::new(None).with_browser(owner.clone());
        let mut sandbox = MockSandbox::new(SANDBOX)
            .with_guest_rpc(rpc.clone())
            .with_browser_cdp(endpoint.clone());
        sandbox.bind_run_control(&run_id.to_string()).unwrap();
        let cancel = CancellationToken::new();
        let run = runtime
            .install(
                &sandbox,
                &execution_context_for_test(run_id),
                &cancel,
                &CancellationToken::new(),
            )
            .unwrap();
        Self {
            api,
            identity,
            run_id,
            owner,
            runtime,
            sandbox,
            cancel,
            run,
            rpc,
            rpc_input,
            endpoint,
            data_input,
            provider,
            connections: Mutex::new(connections),
        }
    }

    async fn request(&self, method: &str, params: Value, timeout_ms: u64) -> DuplexStream {
        let mut guest = self.rpc.connect(&self.rpc_input, SANDBOX).await;
        let request = json!({
            "version": 1, "method": method, "params": params, "remaining_ms": timeout_ms,
        })
        .to_string();
        guest
            .write_u32(u32::try_from(request.len()).unwrap())
            .await
            .unwrap();
        guest.write_all(request.as_bytes()).await.unwrap();
        guest
    }

    async fn call(&self, method: &str, params: Value) -> Value {
        response(self.request(method, params, 6_000).await).await
    }

    async fn use_browser(&self) -> Value {
        self.call("browser.use", json!({})).await
    }

    async fn dial(&self) -> WebSocketStream<DuplexStream> {
        let io = self
            .endpoint
            .acceptor
            .connect(&self.data_input, SANDBOX)
            .await;
        within(client_async("ws://localhost/devtools/browser", io))
            .await
            .unwrap()
            .0
    }

    async fn connection(&self) -> ProviderConnection {
        within(self.connections.lock().await.recv()).await.unwrap()
    }

    fn event(&self, data: Value) {
        assert!(self.runtime.handle(&ably_subscriber::Message {
            name: Some("browser-authority-invalidated".into()),
            data,
            id: None,
            client_id: None,
            timestamp: None,
        }));
    }

    async fn finish(mut self) {
        within(self.run.shutdown()).await.unwrap();
        assert_eq!(
            self.endpoint.acceptor.reservations.load(Ordering::SeqCst),
            0
        );
        assert!(self.owner.runs.lock().unwrap().is_empty());
        self.sandbox.park().await.unwrap();
    }

    fn route(&self, verb: &str) -> String {
        format!("/api/runners/runs/{}/browser/{verb}", self.run_id)
    }

    fn identity(&self) -> Value {
        json!({"runnerId": self.identity.runner_id(), "heartbeatGeneration": 7})
    }

    async fn open_response(
        &self,
        method: &str,
        status: u16,
        body: Value,
        request: Value,
    ) -> httpmock::Mock<'_> {
        self.api
            .mock_async(|when, then| {
                when.method("POST")
                    .path(self.route(method))
                    .header("authorization", format!("Bearer {TOKEN}"))
                    .json_body(request);
                then.status(status).json_body(body);
            })
            .await
    }
}

fn client(api_url: String) -> HttpClient {
    http_client(HttpClientConfig {
        api_url,
        vercel_bypass: None,
        client_session_id: "browser-test".into(),
    })
}

async fn response(stream: DuplexStream) -> Value {
    within(async {
        let mut reader = ResponseReader::new(stream);
        let frame = reader.next().await.unwrap().unwrap();
        assert!(reader.next().await.unwrap().is_none());
        serde_json::to_value(frame).unwrap()
    })
    .await
}

fn browser() -> Value {
    json!({
        "browser": {
            "threadId": "01931d43-f754-79d7-900f-bf21f9c9e49d", "name": "Browser", "status": "active",
            "viewerUrl": "https://app.okou.ai/browsers/example", "liveUrl": "https://live-secret-canary.invalid",
            "screenshotUrl": null, "timeoutMinutes": 20, "idleExpiresAt": "2026-12-10T00:20:00Z",
            "suspendedAt": null, "suspensionReason": null,
            "createdAt": "2026-12-10T00:00:00Z", "updatedAt": "2026-12-10T00:00:00Z",
            "window": {"primaryWindowId": 91, "instanceId": INSTANCE}
        },
        "cdpUrl": UPSTREAM_URL,
        "extension": {"id": "extension-upload-canary", "runtimeId": RUNTIME, "version": "1.0.0"}
    })
}

fn sanitized() -> Value {
    let mut data = browser()["browser"].clone();
    let fields = data.as_object_mut().unwrap();
    fields.remove("liveUrl");
    fields.remove("window");
    json!({"type":"result", "data":{"ok":true, "browser":data}})
}

fn assert_no_secrets(value: &Value) {
    assert_redacted(&value.to_string());
}

fn assert_redacted(text: &str) {
    for secret in [
        TOKEN,
        UPSTREAM_URL,
        "upstream-secret-canary",
        "live-secret-canary",
        "extension-upload-canary",
        RUNTIME,
    ] {
        assert!(!text.contains(secret), "Browser exposed a private field");
    }
}

#[test]
fn credentials_and_provider_error_detail_stay_out_of_runner_diagnostics() {
    use tracing_subscriber::prelude::*;

    let captured = tracing_test_support::CapturedEvents::default();
    let subscriber = tracing_subscriber::registry()
        .with(tracing_subscriber::filter::filter_fn(
            crate::safe_log_metadata,
        ))
        .with(captured.clone());
    tracing::subscriber::with_default(subscriber, || {
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(async {
                let h = Harness::new().await;
                let open = h
                    .open_response(
                        "use",
                        200,
                        browser(),
                        json!({"runnerIdentity": h.identity()}),
                    )
                    .await;
                h.provider.bridge_missing_next.store(true, Ordering::SeqCst);
                let failed = h.use_browser().await;
                assert_eq!(failed["data"]["error"]["status"], 502);
                assert_eq!(failed["data"]["error"]["code"], "BROWSER_PROXY_UNAVAILABLE");
                assert_no_secrets(&failed);
                within(h.connection().await.closed).await.unwrap();
                assert_eq!(h.endpoint.arms.load(Ordering::SeqCst), 0);

                // Retry attaches cleanly once the extension bridge is ready.
                let retried = h.use_browser().await;
                assert_no_secrets(&retried);
                assert_eq!(retried, sanitized());
                open.assert_calls_async(2).await;
                open.delete_async().await;
                let failure = h
                    .open_response(
                        "create",
                        502,
                        json!({"error":{"code":"BROWSER_USE_ERROR","message":format!("Managed browser provider failed: {} {UPSTREAM_URL}", "x".repeat(2100))}}),
                        json!({"runnerIdentity":h.identity()}),
                    )
                    .await;
                let result = h.call("browser.create", json!({})).await;
                assert_eq!(result["data"]["error"]["status"], 502);
                assert_eq!(result["data"]["error"]["code"], "BROWSER_USE_ERROR");
                assert_eq!(
                    result["data"]["error"]["message"],
                    "Managed browser provider request failed"
                );
                assert_no_secrets(&result);
                failure.assert_async().await;
                let unexpected = h
                    .open_response(
                        "use",
                        500,
                        json!(UPSTREAM_URL),
                        json!({"runnerIdentity":h.identity()}),
                    )
                    .await;
                let result = h.use_browser().await;
                assert_eq!(
                    result["data"]["error"]["code"],
                    "BROWSER_AUTHORITY_UNAVAILABLE"
                );
                assert_no_secrets(&result);
                unexpected.assert_async().await;
                h.finish().await;
                tracing::info!("Browser diagnostic fixture complete");
            });
    });
    let events = captured.entries();
    let logs = format!("{events:?}");
    assert!(logs.contains("Browser diagnostic fixture complete"));
    let startup_warn =
        tracing_test_support::find_captured_event(&events, "Browser proxy startup failed")
            .expect("missing Browser proxy startup failed warning");
    assert_eq!(startup_warn.level, tracing::Level::WARN);
    assert_eq!(
        startup_warn.fields.get("reason").map(String::as_str),
        Some("ExtensionUnavailable")
    );
    assert_eq!(
        startup_warn.fields.get("stage").map(String::as_str),
        Some("hello")
    );
    assert_eq!(
        startup_warn.fields.get("detail").map(String::as_str),
        Some("bridge-missing")
    );
    assert!(startup_warn.fields.contains_key("elapsed_ms"));
    assert!(!startup_warn.fields.contains_key("cdp_code"));
    assert!(logs.contains("Browser authority request failed"));
    assert!(logs.contains("unexpected_status"));
    assert_redacted(&logs);
}

#[tokio::test]
async fn ordinary_run_leaves_listener_unarmed_and_unofficial_runner_is_disabled() {
    let h = Harness::new().await;
    assert!(
        BrowserRuntime::official(client(h.api.base_url()), "pat-example", h.identity)
            .unwrap()
            .is_none()
    );
    assert_eq!(
        h.call("unrelated.query", json!({})).await["code"],
        "unknown_method"
    );
    assert_eq!(
        h.call("browser.diagnose", json!({})).await["data"],
        json!({"ok":true, "lastProxyExit":null})
    );
    assert_eq!(h.endpoint.arms.load(Ordering::SeqCst), 0);
    assert_eq!(h.endpoint.disarms.load(Ordering::SeqCst), 0);
    assert_eq!(h.provider.attempts.load(Ordering::SeqCst), 0);
    h.finish().await;
}

async fn send_version(peer: &mut WebSocketStream<DuplexStream>, id: i64) {
    within(
        peer.send(Message::Text(
            json!({"id":id, "method":"Browser.getVersion"})
                .to_string()
                .into(),
        )),
    )
    .await
    .unwrap();
    let frame = within(peer.next())
        .await
        .unwrap()
        .unwrap()
        .into_text()
        .unwrap();
    assert_eq!(
        serde_json::from_str::<Value>(&frame).unwrap(),
        json!({"id":id, "result":{"product":"fixture-browser"}})
    );
}

#[tokio::test]
async fn use_and_create_reuse_one_proxy_and_restart_closes_its_peers_before_api_call_returns() {
    let h = Harness::new().await;
    let use_api = h
        .open_response(
            "use",
            200,
            browser(),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    let result = h.use_browser().await;
    assert_no_secrets(&result);
    assert_eq!(result, sanitized());
    use_api.assert_async().await;
    let provider = h.connection().await;
    let mut first = h.dial().await;
    let mut other = h.dial().await;
    send_version(&mut first, 15).await;
    send_version(&mut other, 16).await;
    // Reserve a reconnect window before the remaining peer disconnects.
    let create_api = h
        .open_response(
            "create",
            201,
            browser(),
            json!({"runnerIdentity":h.identity(),"name":"Research"}),
        )
        .await;
    assert_eq!(
        h.call("browser.create", json!({"name":"  Research  "}))
            .await,
        sanitized()
    );
    create_api.assert_async().await;
    drop(first);
    drop(other);
    let mut reconnected = h.dial().await;
    send_version(&mut reconnected, 21).await;
    assert_eq!(h.endpoint.arms.load(Ordering::SeqCst), 1);
    assert_eq!(h.provider.attempts.load(Ordering::SeqCst), 1);

    let restart = h
        .open_response(
            "restart",
            200,
            json!({"ok":true}),
            json!({"runnerIdentity":h.identity(),"instanceId":INSTANCE}),
        )
        .await;
    assert_eq!(
        h.call("browser.restart", json!({"instanceId":INSTANCE}))
            .await["data"],
        json!({"ok":true})
    );
    restart.assert_async().await;
    within(provider.closed).await.unwrap();
    assert!(
        within(reconnected.next())
            .await
            .is_none_or(|message| message.is_err() || message.unwrap().is_close())
    );
    let exit = &h.call("browser.diagnose", json!({})).await["data"]["lastProxyExit"];
    assert_eq!(exit["instanceId"], INSTANCE);
    assert_eq!(exit["reason"], "closed");
    assert!(chrono::DateTime::parse_from_rfc3339(exit["closedAt"].as_str().unwrap()).is_ok());
    assert_eq!(h.endpoint.disarms.load(Ordering::SeqCst), 1);

    // Reopening after restart re-arms the lazy listener and serves a fresh proxy.
    use_api.delete_async().await;
    let reopen = h
        .open_response(
            "use",
            200,
            browser(),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    assert_eq!(h.use_browser().await, sanitized());
    reopen.assert_async().await;
    let reopened_provider = h.connection().await;
    assert_eq!(h.endpoint.arms.load(Ordering::SeqCst), 2);
    assert_eq!(h.provider.attempts.load(Ordering::SeqCst), 2);
    let mut reopened_peer = h.dial().await;
    send_version(&mut reopened_peer, 22).await;
    h.finish().await;
    within(reopened_provider.closed).await.unwrap();
}

#[tokio::test]
async fn cooperative_cancel_keeps_the_pending_rpc_connection() {
    let h = Harness::new().await;
    let guest = h.rpc.guest.lock().await;
    let pending = h.request("browser.use", json!({}), 6_000).await;
    within(h.rpc.connected.notified()).await;
    h.cancel.cancel();
    drop(guest);
    assert_eq!(
        response(pending).await,
        json!({"type":"error","code":"unavailable","delivery":"not_dispatched"})
    );
    h.finish().await;
}

#[tokio::test]
async fn changed_binding_replaces_proxy_and_run_cancellation_releases_peer_reservation() {
    let h = Harness::new().await;
    let old = h
        .open_response(
            "use",
            200,
            browser(),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    assert_eq!(h.use_browser().await["data"]["ok"], true);
    old.delete_async().await;
    let first = h.connection().await;
    let mut changed = browser();
    changed["cdpUrl"] = json!("wss://test.browser-use.com/replacement");
    let next = h
        .open_response("use", 200, changed, json!({"runnerIdentity":h.identity()}))
        .await;
    assert_eq!(h.use_browser().await["data"]["ok"], true);
    next.assert_async().await;
    let second = h.connection().await;
    within(first.closed).await.unwrap();
    assert_eq!(h.endpoint.arms.load(Ordering::SeqCst), 1);
    let mut peer = h.dial().await;
    send_version(&mut peer, 29).await;
    assert_eq!(h.endpoint.acceptor.reservations.load(Ordering::SeqCst), 1);
    h.cancel.cancel();
    assert_eq!(
        h.use_browser().await,
        json!({"type":"error","code":"unavailable","delivery":"not_dispatched"})
    );
    within(second.closed).await.unwrap();
    assert_eq!(h.endpoint.disarms.load(Ordering::SeqCst), 1);
    h.finish().await;
    assert!(
        within(peer.next())
            .await
            .is_none_or(|message| message.is_err() || message.unwrap().is_close())
    );
}

#[tokio::test]
async fn authority_denial_retires_an_existing_proxy_and_transient_failure_preserves_it() {
    let h = Harness::new().await;
    let old = h
        .open_response(
            "use",
            200,
            browser(),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    assert_eq!(h.use_browser().await["data"]["ok"], true);
    old.delete_async().await;
    let provider = h.connection().await;
    let mut peer = h.dial().await;
    let transient = h
        .open_response(
            "use",
            503,
            json!({"error":{"code":"BROWSER_USE_CAPACITY","message":"Try again"}}),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    assert_eq!(h.use_browser().await["data"]["error"]["status"], 503);
    send_version(&mut peer, 40).await;
    transient.delete_async().await;

    let denial = h
        .open_response(
            "use",
            404,
            json!({"error":{"code":"BROWSER_NOT_FOUND","message":"Browser unavailable"}}),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    assert_eq!(h.use_browser().await["data"]["error"]["status"], 404);
    denial.assert_async().await;
    within(provider.closed).await.unwrap();
    assert_eq!(h.endpoint.disarms.load(Ordering::SeqCst), 1);
    assert_eq!(
        h.call("browser.diagnose", json!({})).await["data"]["lastProxyExit"]["reason"],
        "owner-cancelled"
    );
    h.finish().await;
}

#[tokio::test]
async fn malformed_params_and_upstream_authority_errors_do_not_arm_listener() {
    let h = Harness::new().await;
    for (method, args) in [
        ("browser.use", json!([])),
        ("browser.diagnose", json!({"unexpected": true})),
        ("browser.create", json!({"name":"  "})),
        ("browser.create", json!({"name": null})),
        ("browser.create", json!({"name":"A".repeat(65)})),
        ("browser.restart", json!({"instanceId": "not-a-uuid"})),
    ] {
        let error = h.call(method, args).await;
        assert_eq!(
            error,
            json!({"type":"error","code":"invalid_request","delivery":"not_dispatched"})
        );
    }
    for status in [400, 401, 403, 404, 409, 502, 503] {
        let body = if status == 502 {
            json!({"error":{"code":"BROWSER_USE_ERROR","message":UPSTREAM_URL}})
        } else {
            json!({"error":{"code":"BROWSER_NOT_FOUND","message":"Browser not available"}})
        };
        let handler = h
            .open_response("use", status, body, json!({"runnerIdentity":h.identity()}))
            .await;
        let result = h.use_browser().await;
        assert_eq!(result["data"]["ok"], false);
        assert_eq!(result["data"]["error"]["status"], status);
        assert_no_secrets(&result);
        handler.delete_async().await;
    }
    for (key, value) in [
        ("status", json!("suspended")),
        (
            "window",
            json!({"primaryWindowId": u64::MAX, "instanceId":INSTANCE}),
        ),
    ] {
        let mut body = browser();
        body["browser"][key] = value;
        let handler = h
            .open_response("use", 200, body, json!({"runnerIdentity":h.identity()}))
            .await;
        assert_eq!(
            h.use_browser().await["data"]["error"]["code"],
            "BROWSER_AUTHORITY_UNAVAILABLE"
        );
        handler.delete_async().await;
    }
    let mut invalid_extension = browser();
    invalid_extension["extension"]["runtimeId"] = json!("invalid-runtime");
    let handler = h
        .open_response(
            "use",
            200,
            invalid_extension,
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    assert_eq!(
        h.use_browser().await["data"]["error"]["code"],
        "BROWSER_AUTHORITY_UNAVAILABLE"
    );
    handler.delete_async().await;
    let handler = h
        .open_response(
            "use",
            500,
            json!(UPSTREAM_URL),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    assert_eq!(
        h.use_browser().await["data"]["error"]["code"],
        "BROWSER_AUTHORITY_UNAVAILABLE"
    );
    handler.assert_async().await;
    let handler = h
        .open_response(
            "restart",
            200,
            json!({"ok":false}),
            json!({"runnerIdentity":h.identity(),"instanceId":INSTANCE}),
        )
        .await;
    assert_eq!(
        h.call("browser.restart", json!({"instanceId":INSTANCE}))
            .await["data"]["error"]["code"],
        "BROWSER_AUTHORITY_UNAVAILABLE"
    );
    handler.assert_async().await;
    assert_eq!(h.endpoint.arms.load(Ordering::SeqCst), 0);
    h.finish().await;
}

#[tokio::test]
async fn invalidation_is_bound_to_run_and_instance_and_fences_inflight_startup() {
    let h = Harness::new().await;
    let api = h
        .open_response(
            "use",
            200,
            browser(),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    h.provider.hold.cancel();
    let pending = h.request("browser.use", json!({}), 6_000).await;
    let provider = h.connection().await;
    assert_eq!(
        h.call("browser.diagnose", json!({})).await["data"]["lastProxyExit"],
        Value::Null
    );
    for event in [
        json!({"runId": Uuid::new_v4(), "instanceId": INSTANCE}),
        json!({"runId": h.run_id, "instanceId": Uuid::new_v4()}),
        json!({"runId": h.run_id, "connectionId": null}),
        json!({"runId": h.run_id}),
        json!({"runId": h.run_id, "instanceId": "invalid"}),
        json!({"runId": h.run_id, "instanceId": null, "extra": true}),
    ] {
        h.event(event);
    }
    provider.release();
    assert_eq!(response(pending).await, sanitized());
    let mut peer = h.dial().await;
    send_version(&mut peer, 32).await;
    h.event(json!({"runId": h.run_id, "instanceId": null}));
    within(provider.closed).await.unwrap();
    within(async {
        loop {
            let exit = h.call("browser.diagnose", json!({})).await["data"]["lastProxyExit"].clone();
            if !exit.is_null() {
                assert_eq!(exit["reason"], "owner-cancelled");
                break;
            }
            tokio::task::yield_now().await;
        }
    })
    .await;
    assert_eq!(h.endpoint.disarms.load(Ordering::SeqCst), 1);

    let pending = h.request("browser.use", json!({}), 6_000).await;
    let provider = h.connection().await;
    h.event(json!({"runId": h.run_id, "instanceId": INSTANCE}));
    assert_eq!(
        response(pending).await["data"]["error"]["code"],
        "BROWSER_AUTHORITY_INVALIDATED"
    );
    within(provider.closed).await.unwrap();
    api.assert_calls_async(2).await;
    h.finish().await;
}

#[tokio::test]
async fn startup_timeout_joins_provider_and_does_not_publish_listener() {
    let h = Harness::new().await;
    let api = h
        .open_response(
            "use",
            200,
            browser(),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    h.provider.hold.cancel();
    let pending = h.request("browser.use", json!({}), 2_000).await;
    let provider = h.connection().await;
    assert_eq!(
        response(pending).await,
        json!({"type":"error","code":"timed_out","delivery":"unknown"})
    );
    within(provider.closed).await.unwrap();
    assert_eq!(h.endpoint.arms.load(Ordering::SeqCst), 0);
    api.assert_async().await;
    h.finish().await;
}

#[tokio::test]
async fn invalidation_before_the_api_returns_is_checked_against_the_resolved_instance() {
    let (release_old, old) = oneshot::channel();
    let (release_new, new) = oneshot::channel();
    let fixture = || json_response("200 OK", &browser().to_string());
    let mut server = RawHttpTestServer::spawn(vec![
        RawHttpAction::WaitThenRespond {
            release: old,
            response: fixture(),
        },
        RawHttpAction::WaitThenRespond {
            release: new,
            response: fixture(),
        },
    ])
    .await;
    let h = Harness::with_authority_url(Some(server.url())).await;
    let old = h.request("browser.use", json!({}), 6_000).await;
    server.next_request("old Browser authority lookup").await;
    h.event(json!({"runId": h.run_id, "instanceId": INSTANCE}));
    release_old.send(()).unwrap();
    assert_eq!(
        response(old).await["data"]["error"]["code"],
        "BROWSER_AUTHORITY_INVALIDATED"
    );
    assert_eq!(h.endpoint.arms.load(Ordering::SeqCst), 0);

    let new = h.request("browser.use", json!({}), 6_000).await;
    server.next_request("new Browser authority lookup").await;
    h.event(json!({"runId": h.run_id, "instanceId": Uuid::new_v4()}));
    release_new.send(()).unwrap();
    assert_eq!(response(new).await, sanitized());
    let provider = h.connection().await;
    h.finish().await;
    within(provider.closed).await.unwrap();
    server.assert_finished().await;
}

#[tokio::test]
async fn window_fences_survive_lookup_and_saturation_without_revoking_a_replacement() {
    let (release_old, old) = oneshot::channel();
    let (release_new, new) = oneshot::channel();
    let mut server = RawHttpTestServer::spawn(
        [old, new]
            .into_iter()
            .map(|release| RawHttpAction::WaitThenRespond {
                release,
                response: json_response("200 OK", &browser().to_string()),
            })
            .collect(),
    )
    .await;
    let h = Harness::with_authority_url(Some(server.url())).await;
    let instance = INSTANCE.parse().unwrap();
    let invalidate = |window| {
        h.runtime
            .invalidate(h.run_id, BrowserInvalidation::Window(instance, window))
    };
    let old = h.request("browser.use", json!({}), 6_000).await;
    server.next_request("old window lookup").await;
    assert!(invalidate(91));
    release_old.send(()).unwrap();
    assert_eq!(
        response(old).await["data"]["error"]["code"],
        "BROWSER_AUTHORITY_INVALIDATED"
    );

    h.provider.hold.cancel();
    let new = h.request("browser.use", json!({}), 6_000).await;
    server.next_request("replacement window lookup").await;
    for window in 0..MAX_UNBOUND_INVALIDATIONS {
        assert!(invalidate(window as i64));
    }
    assert!(invalidate(0));
    assert!(!invalidate(90));
    release_new.send(()).unwrap();
    let provider = h.connection().await;
    assert!(invalidate(90));
    provider.release();
    assert_eq!(response(new).await, sanitized());
    assert!(invalidate(90));
    let mut peer = h.dial().await;
    send_version(&mut peer, 42).await;
    assert!(invalidate(91));
    within(provider.closed).await.unwrap();
    h.finish().await;
    server.assert_finished().await;
}

#[tokio::test]
async fn unaffiliated_transport_is_rejected_without_an_api_request() {
    let h = Harness::new().await;
    let id = RunId::new_v4();
    let (output, acceptor) = Acceptor::channel();
    let mut sandbox = MockSandbox::new(SANDBOX).with_guest_rpc(acceptor.clone());
    sandbox.bind_run_control(&id.to_string()).unwrap();
    let run = h
        .runtime
        .install(
            &sandbox,
            &execution_context_for_test(id),
            &h.cancel,
            &h.cancel,
        )
        .unwrap();
    let mut stream = acceptor.connect(&output, SANDBOX).await;
    let request = serde_json::from_str(
        r#"{"version":1,"method":"browser.use","params":{},"remaining_ms":3000}"#,
    )
    .unwrap();
    write_request(&mut stream, &request).await.unwrap();
    assert_eq!(
        response(stream).await,
        json!({"type":"error","code":"unavailable","delivery":"not_dispatched"})
    );
    within(run.shutdown()).await.unwrap();
    drop(output);
    h.finish().await;
}

#[tokio::test]
async fn proxy_exit_and_failed_replacement_disarm_listener_until_reopened() {
    let h = Harness::new().await;
    let first_api = h
        .open_response(
            "use",
            200,
            browser(),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    assert_eq!(h.use_browser().await, sanitized());
    first_api.delete_async().await;
    let first_provider = h.connection().await;
    assert_eq!(h.endpoint.arms.load(Ordering::SeqCst), 1);
    assert_eq!(h.endpoint.disarms.load(Ordering::SeqCst), 0);

    // Dropping the last client exits the proxy and disarms the lazy listener.
    let mut peer = h.dial().await;
    send_version(&mut peer, 50).await;
    drop(peer);
    within(first_provider.closed).await.unwrap();
    within(async {
        loop {
            let exit = h.call("browser.diagnose", json!({})).await["data"]["lastProxyExit"].clone();
            if exit["reason"] == "last-client-disconnected" {
                break;
            }
            tokio::task::yield_now().await;
        }
    })
    .await;
    assert_eq!(h.endpoint.disarms.load(Ordering::SeqCst), 1);

    // Reopening re-arms the lazy listener and serves a fresh proxy.
    let reopen_api = h
        .open_response(
            "use",
            200,
            browser(),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    assert_eq!(h.use_browser().await, sanitized());
    reopen_api.delete_async().await;
    let second_provider = h.connection().await;
    assert_eq!(h.endpoint.arms.load(Ordering::SeqCst), 2);
    let mut second_peer = h.dial().await;
    send_version(&mut second_peer, 51).await;

    // A failed binding replacement retires the old proxy and disarms the listener.
    let mut replacement = browser();
    replacement["cdpUrl"] = json!("wss://test.browser-use.com/failed-replacement");
    let failed_api = h
        .open_response(
            "use",
            200,
            replacement,
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    h.provider.fail_next.store(true, Ordering::SeqCst);
    assert_eq!(
        h.use_browser().await["data"]["error"]["code"],
        "BROWSER_PROXY_UNAVAILABLE"
    );
    failed_api.delete_async().await;
    within(second_provider.closed).await.unwrap();
    assert_eq!(h.endpoint.disarms.load(Ordering::SeqCst), 2);

    // A subsequent healthy open re-arms cleanly.
    let third_api = h
        .open_response(
            "use",
            200,
            browser(),
            json!({"runnerIdentity":h.identity()}),
        )
        .await;
    assert_eq!(h.use_browser().await, sanitized());
    third_api.assert_async().await;
    let third_provider = h.connection().await;
    assert_eq!(h.endpoint.arms.load(Ordering::SeqCst), 3);
    let mut third_peer = h.dial().await;
    send_version(&mut third_peer, 52).await;
    let endpoint = Arc::clone(&h.endpoint);
    h.finish().await;
    within(third_provider.closed).await.unwrap();
    assert_eq!(endpoint.disarms.load(Ordering::SeqCst), 3);
}
