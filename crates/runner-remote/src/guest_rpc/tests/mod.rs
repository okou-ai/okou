mod debug_events;
use super::{Run, Runtime};
use async_trait::async_trait;
use runner_rpc_proto::ResponseReader;
use sandbox::{AcceptedGuestRpc, GuestRpcAcceptor, GuestRpcStream};
use serde_json::{Value, json};
use std::{
    io,
    pin::Pin,
    sync::Arc,
    task::{Context, Poll},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, DuplexStream, ReadBuf},
    sync::{Mutex, mpsc},
};
use tokio_util::sync::CancellationToken;

struct Stream(DuplexStream);
impl GuestRpcStream for Stream {}
impl AsyncRead for Stream {
    fn poll_read(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Pin::new(&mut self.get_mut().0).poll_read(cx, buf)
    }
}
impl AsyncWrite for Stream {
    fn poll_write(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        bytes: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.get_mut().0).poll_write(cx, bytes)
    }
    fn poll_flush(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.get_mut().0).poll_flush(cx)
    }
    fn poll_shutdown(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.get_mut().0).poll_shutdown(cx)
    }
}

struct Acceptor(Mutex<mpsc::Receiver<AcceptedGuestRpc>>);

struct FailedOwner(CancellationToken);
#[async_trait]
impl GuestRpcAcceptor for FailedOwner {
    async fn accept(&self) -> io::Result<AcceptedGuestRpc> {
        self.0.cancel();
        panic!("synthetic guest transport owner failure")
    }
}

#[tokio::test]
async fn shutdown_reports_failed_owner_without_returning_its_panic_payload() {
    let entered = CancellationToken::new();
    let runtime = Runtime::new(None);
    let run = runtime.start(
        Arc::new(FailedOwner(entered.clone())),
        "assigned-sandbox".into(),
        runner_types::ids::RunId::new_v4(),
        &CancellationToken::new(),
    );
    entered.cancelled().await;
    let failure = run.shutdown().await.unwrap_err();
    assert_eq!(failure, super::CleanupError::Owner);
    assert_eq!(
        failure.to_string(),
        "guest RPC owner failed during required cleanup"
    );
}
#[async_trait]
impl GuestRpcAcceptor for Acceptor {
    async fn accept(&self) -> io::Result<AcceptedGuestRpc> {
        self.0
            .lock()
            .await
            .recv()
            .await
            .ok_or_else(|| io::Error::other("test input closed"))
    }
}

struct Harness {
    run_id: runner_types::ids::RunId,
    run: Option<Run>,
    incoming: mpsc::Sender<AcceptedGuestRpc>,
    cancelled: CancellationToken,
    lifecycle: CancellationToken,
}

impl Harness {
    fn new() -> Self {
        Self::start(false)
    }

    fn with_usage() -> Self {
        Self::start(true)
    }

    fn start(with_usage: bool) -> Self {
        let (incoming, receiver) = mpsc::channel(16);
        let cancelled = CancellationToken::new();
        let run_id = runner_types::ids::RunId::new_v4();
        let runtime = Runtime::new(None);
        let run = runtime.start_with_usage(
            Arc::new(Acceptor(Mutex::new(receiver))),
            "assigned-sandbox".into(),
            run_id,
            &cancelled,
            with_usage.then(|| crate::run_usage::test_run(run_id)),
        );
        Self {
            run_id,
            run: Some(run),
            incoming,
            cancelled,
            lifecycle: CancellationToken::new(),
        }
    }

    async fn open(&self, sandbox: &str) -> DuplexStream {
        let (guest, host) = tokio::io::duplex(64 * 1024);
        self.incoming
            .send(AcceptedGuestRpc {
                sandbox_id: sandbox.into(),
                stream: Box::new(Stream(host)),
                cancelled: self.lifecycle.clone(),
            })
            .await
            .unwrap();
        guest
    }

    async fn shutdown(mut self) {
        if let Some(run) = self.run.take() {
            run.shutdown().await.unwrap();
        }
    }
}

async fn frames(guest: DuplexStream) -> Vec<Value> {
    tokio::time::timeout(Duration::from_secs(5), async {
        let mut reader = ResponseReader::new(guest);
        let mut frames = Vec::new();
        while let Some(frame) = reader.next().await.unwrap() {
            frames.push(serde_json::to_value(frame).unwrap());
        }
        frames
    })
    .await
    .unwrap()
}

async fn send(guest: &mut DuplexStream, request: &[u8]) {
    guest.write_u32(request.len() as u32).await.unwrap();
    guest.write_all(request).await.unwrap();
    // Deliberately do not half-close: Firecracker does not forward guest EOF.
}

fn error(code: &str) -> Vec<Value> {
    vec![json!({"type":"error","code":code,"delivery":"not_dispatched"})]
}

async fn closed(mut guest: DuplexStream) {
    let mut bytes = Vec::new();
    tokio::time::timeout(Duration::from_secs(5), guest.read_to_end(&mut bytes))
        .await
        .unwrap()
        .unwrap();
    assert!(bytes.is_empty());
}

#[tokio::test]
async fn dispatch_without_consumers_rejects_known_unavailable_and_unknown_methods() {
    let h = Harness::new();
    for (method, code) in [
        ("run.usage", "unavailable"),
        ("run.provider_auth_failure", "unavailable"),
        (runner_rpc_proto::debug_events::METHOD, "unavailable"),
        ("connector.account.sync", "unavailable"),
        ("run.usage.extra", "unknown_method"),
        ("unrelated.query", "unknown_method"),
    ] {
        let mut guest = h.open("assigned-sandbox").await;
        send(
            &mut guest,
            json!({"version":1,"method":method,"params":{}})
                .to_string()
                .as_bytes(),
        )
        .await;
        assert_eq!(frames(guest).await, error(code));
    }
    h.shutdown().await;
}

#[tokio::test]
async fn usage_dispatches_and_rejects_guest_selected_params() {
    let h = Harness::with_usage();
    let mut guest = h.open("assigned-sandbox").await;
    send(
        &mut guest,
        br#"{"version":1,"method":"run.usage","remaining_ms":60000,"params":{}}"#,
    )
    .await;
    let result = frames(guest).await;
    assert_eq!(result.len(), 1);
    assert_eq!(result[0]["type"], "result");
    assert_eq!(result[0]["data"]["schemaVersion"], 1);
    assert_eq!(result[0]["data"]["runId"], h.run_id.to_string());
    assert_eq!(
        result[0]["data"]["combined"],
        json!({"state":"unavailable","reason":"no-observation"})
    );
    assert_eq!(
        result[0]["data"]["sources"],
        json!({"sandboxProxy":{"state":"unavailable","reason":"launch-unavailable"}})
    );

    for params in [
        json!({"runId":"guest-authority"}),
        json!({"generation":"guest-generation"}),
        json!({"totals":{"input":1}}),
    ] {
        let mut guest = h.open("assigned-sandbox").await;
        send(
            &mut guest,
            json!({"version":1,"method":"run.usage","remaining_ms":60000,"params":params})
                .to_string()
                .as_bytes(),
        )
        .await;
        assert_eq!(frames(guest).await, error("invalid_request"));
    }
    h.shutdown().await;
}

#[tokio::test]
async fn usage_rejects_missing_or_insufficient_remaining_budget() {
    let h = Harness::with_usage();
    for remaining in [None, Some(0), Some(1000)] {
        let mut request = json!({"version":1,"method":"run.usage","params":{}});
        if let Some(remaining) = remaining {
            request["remaining_ms"] = json!(remaining);
        }
        let mut guest = h.open("assigned-sandbox").await;
        send(&mut guest, request.to_string().as_bytes()).await;
        assert_eq!(frames(guest).await, error("invalid_request"));
    }
    h.shutdown().await;
}

#[tokio::test]
async fn malformed_requests_are_rejected_before_consumer_availability() {
    let h = Harness::new();
    for request in [
        br#"{"version":1,"method":"run.usage","params":null}"#.as_slice(),
        br#"{"version":1,"method":"run.usage","params":{}}{}"#,
        br#"{"version":1,"method":"run.usage","params":{},"runId":"guest-authority"}"#,
    ] {
        let mut guest = h.open("assigned-sandbox").await;
        send(&mut guest, request).await;
        assert_eq!(frames(guest).await, error("invalid_request"));
    }
    h.shutdown().await;
}

#[tokio::test]
async fn wrong_assignment_closes_only_that_stream() {
    let h = Harness::new();
    closed(h.open("other-sandbox").await).await;
    let mut guest = h.open("assigned-sandbox").await;
    send(&mut guest, br#"{"version":1,"method":"query","params":{}}"#).await;
    assert_eq!(frames(guest).await, error("unknown_method"));
    h.shutdown().await;
}

#[tokio::test]
async fn missing_consumer_still_bounds_admission_and_releases_completed_requests() {
    let h = Harness::new();
    let mut pending = Vec::new();
    for _ in 0..8 {
        pending.push(h.open("assigned-sandbox").await);
    }
    // Receiving the ninth rejection also proves the first eight were admitted.
    assert_eq!(
        frames(h.open("assigned-sandbox").await).await,
        error("resource_exhausted")
    );
    let mut guest = pending.pop().unwrap();
    send(
        &mut guest,
        br#"{"version":1,"method":"browser.use","params":{}}"#,
    )
    .await;
    assert_eq!(frames(guest).await, error("unavailable"));
    let mut guest = h.open("assigned-sandbox").await;
    send(&mut guest, br#"{"version":1,"method":"query","params":{}}"#).await;
    assert_eq!(frames(guest).await, error("unknown_method"));
    h.shutdown().await;
    for guest in pending {
        closed(guest).await;
    }
}

#[tokio::test]
async fn run_shutdown_drop_and_lifecycle_cancel_close_admitted_partial_requests() {
    enum Stop {
        Shutdown,
        Drop,
        ParentCancel,
        SandboxCancel,
    }
    for stop in [
        Stop::Shutdown,
        Stop::Drop,
        Stop::ParentCancel,
        Stop::SandboxCancel,
    ] {
        let mut h = Harness::new();
        let mut pending = Vec::new();
        for _ in 0..8 {
            let mut guest = h.open("assigned-sandbox").await;
            guest.write_all(&[0, 0]).await.unwrap();
            pending.push(guest);
        }
        assert_eq!(
            frames(h.open("assigned-sandbox").await).await,
            error("resource_exhausted")
        );
        match stop {
            Stop::Shutdown => h.run.take().unwrap().shutdown().await.unwrap(),
            Stop::Drop => drop(h.run.take()),
            Stop::ParentCancel => h.cancelled.cancel(),
            Stop::SandboxCancel => h.lifecycle.cancel(),
        }
        for guest in pending {
            closed(guest).await;
        }
        h.shutdown().await;
    }
}

#[tokio::test]
async fn incomplete_requests_expire_and_release_admission() {
    let h = Harness::new();
    let mut pending = Vec::new();
    for _ in 0..8 {
        let mut guest = h.open("assigned-sandbox").await;
        guest.write_all(&[0, 0]).await.unwrap();
        pending.push(guest);
    }
    assert_eq!(
        frames(h.open("assigned-sandbox").await).await,
        error("resource_exhausted")
    );
    // All setup deadlines exist before advancing the clock; no sleeps are
    // needed to race request admission or parsing.
    tokio::time::pause();
    tokio::time::advance(Duration::from_secs(61)).await;
    tokio::time::resume();
    for guest in pending {
        closed(guest).await;
    }
    let mut guest = h.open("assigned-sandbox").await;
    send(&mut guest, br#"{"version":1,"method":"query","params":{}}"#).await;
    assert_eq!(frames(guest).await, error("unknown_method"));
    h.shutdown().await;
}

struct TestTempDir(std::path::PathBuf);

impl TestTempDir {
    fn new(prefix: &str) -> Self {
        let path = std::env::temp_dir().join(format!("{prefix}-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&path).unwrap();
        Self(path)
    }

    fn path(&self) -> &std::path::Path {
        &self.0
    }
}

impl Drop for TestTempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn provider_auth_harness(
    run_id: runner_types::ids::RunId,
    cli_agent_type: &str,
    log_paths: runner_host::paths::LogPaths,
    mitm_jsonl_flush: Option<runner_network::proxy::MitmJsonlFlushHandle>,
) -> Harness {
    use sandbox::Sandbox;
    use sandbox_mock::MockSandbox;

    let (incoming, receiver) = mpsc::channel(16);
    let cancelled = CancellationToken::new();
    let mut sandbox = MockSandbox::new("assigned-sandbox")
        .with_guest_rpc(Arc::new(Acceptor(Mutex::new(receiver))));
    sandbox.bind_run_control(&run_id.to_string()).unwrap();
    let mut context = crate::test_fixtures::execution_context::execution_context_for_test(run_id);
    context.cli_agent_type = cli_agent_type.to_owned();
    let runtime = Runtime::new(None).with_provider_auth_diagnostics(log_paths, mitm_jsonl_flush);
    let run = runtime.install(&sandbox, &context, &cancelled).unwrap();
    Harness {
        run_id,
        run: Some(run),
        incoming,
        cancelled,
        lifecycle: CancellationToken::new(),
    }
}

#[tokio::test]
async fn provider_auth_failure_dispatches_and_enforces_host_authority() {
    let dir = TestTempDir::new("runner-remote-provider-auth");
    let log_paths = runner_host::paths::LogPaths::new(dir.path().to_path_buf());

    for (cli_agent_type, entry, expected) in [
        (
            "antigravity",
            Some(json!({
                "type": "http",
                "action": "ALLOW",
                "method": "POST",
                "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
                "status": 502,
                "firewall_name": "model-provider:antigravity",
                "firewall_error": "auth_failed",
            })),
            json!("firewall_auth_failed"),
        ),
        // Missing log for a distinct run_id must not read a previous run's log in the same dir.
        ("antigravity", None, Value::Null),
        (
            "antigravity",
            Some(json!({
                "type": "http",
                "action": "ALLOW",
                "method": "POST",
                "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
                "status": 502,
                "firewall_name": "model-provider:antigravity",
                "firewall_error": "antigravity_oauth_reconnect_required",
            })),
            json!("reconnect_required"),
        ),
        (
            "antigravity",
            Some(json!({
                "type": "http",
                "action": "ALLOW",
                "method": "POST",
                "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
                "status": 200,
                "firewall_name": "model-provider:antigravity",
            })),
            Value::Null,
        ),
        (
            "codex",
            Some(json!({
                "type": "http",
                "action": "ALLOW",
                "method": "GET",
                "url": "https://chatgpt.com/backend-api/wham/accounts/check",
                "status": 502,
                "firewall_name": "model-provider:codex-oauth-token",
                "firewall_error": "auth_failed",
            })),
            json!("firewall_auth_failed"),
        ),
        // Non-target framework (e.g. claude-code / pi) always returns null.
        (
            "claude-code",
            Some(json!({
                "type": "http",
                "action": "ALLOW",
                "method": "POST",
                "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
                "status": 502,
                "firewall_name": "model-provider:antigravity",
                "firewall_error": "auth_failed",
            })),
            Value::Null,
        ),
    ] {
        let run_id = runner_types::ids::RunId::new_v4();
        if let Some(entry) = entry {
            let mut bytes = serde_json::to_vec(&entry).unwrap();
            bytes.push(b'\n');
            tokio::fs::write(log_paths.network_log(run_id), bytes)
                .await
                .unwrap();
        }
        let h = provider_auth_harness(run_id, cli_agent_type, log_paths.clone(), None);

        let mut guest = h.open("assigned-sandbox").await;
        send(
            &mut guest,
            br#"{"version":1,"method":"run.provider_auth_failure","remaining_ms":60000,"params":{}}"#,
        )
        .await;
        let result = frames(guest).await;
        assert_eq!(result.len(), 1);
        assert_eq!(result[0]["type"], "result");
        assert_eq!(result[0]["data"]["failureReason"], expected);

        for params in [
            json!({"runId": "guest-authority"}),
            json!({"framework": "antigravity"}),
            json!({"path": "/etc/passwd"}),
        ] {
            let mut guest = h.open("assigned-sandbox").await;
            send(
                &mut guest,
                json!({
                    "version": 1,
                    "method": "run.provider_auth_failure",
                    "remaining_ms": 60000,
                    "params": params,
                })
                .to_string()
                .as_bytes(),
            )
            .await;
            assert_eq!(frames(guest).await, error("invalid_request"));
        }

        for remaining in [None, Some(0), Some(1000)] {
            let mut request = json!({
                "version": 1,
                "method": "run.provider_auth_failure",
                "params": {},
            });
            if let Some(remaining) = remaining {
                request["remaining_ms"] = json!(remaining);
            }
            let mut guest = h.open("assigned-sandbox").await;
            send(&mut guest, request.to_string().as_bytes()).await;
            assert_eq!(frames(guest).await, error("invalid_request"));
        }

        h.shutdown().await;
    }
}

#[tokio::test]
async fn provider_auth_failure_flushes_mitm_and_handles_unconfigured_runtime() {
    use runner_network::proxy::MitmJsonlFlushHandle;
    use std::os::fd::AsRawFd;
    use std::os::unix::fs::PermissionsExt;

    // Without provider_auth wired on Runtime, the RPC returns unavailable.
    let unconfigured = Harness::new();
    let mut guest = unconfigured.open("assigned-sandbox").await;
    send(
        &mut guest,
        br#"{"version":1,"method":"run.provider_auth_failure","remaining_ms":60000,"params":{}}"#,
    )
    .await;
    assert_eq!(frames(guest).await, error("unavailable"));
    unconfigured.shutdown().await;

    // With MITM flush wired through Runtime::with_provider_auth_diagnostics +
    // install(), `logs.flush` completes against the generation frozen at
    // install time before `network.jsonl` is read.
    let logs_dir = TestTempDir::new("runner-remote-provider-auth-logs");
    let control_dir = TestTempDir::new("runner-remote-provider-auth-control");
    std::fs::set_permissions(control_dir.path(), std::fs::Permissions::from_mode(0o700)).unwrap();
    let log_paths = runner_host::paths::LogPaths::new(logs_dir.path().to_path_buf());
    let run_id = runner_types::ids::RunId::new_v4();
    let log_path = log_paths.network_log(run_id);
    let dir_fd = std::fs::File::open(control_dir.path()).unwrap();
    let listener = tokio::net::UnixListener::bind(format!(
        "/proc/self/fd/{}/control.sock",
        dir_fd.as_raw_fd()
    ))
    .unwrap();
    let write_path = log_path.clone();
    let server = tokio::spawn(async move {
        let (mut stream, _) = listener.accept().await.unwrap();
        let size = stream.read_u32().await.unwrap() as usize;
        let mut bytes = vec![0; size];
        stream.read_exact(&mut bytes).await.unwrap();
        let request: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(request["method"], "logs.flush");
        assert_eq!(request["generation"], "gen-1");
        assert_eq!(request["params"]["runId"], json!(run_id));
        assert_eq!(request["params"]["path"], json!(write_path));

        let mut row = serde_json::to_vec(&json!({
            "type": "http",
            "action": "ALLOW",
            "method": "POST",
            "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
            "status": 502,
            "firewall_name": "model-provider:antigravity",
            "firewall_error": "auth_failed",
        }))
        .unwrap();
        row.push(b'\n');
        tokio::fs::write(&write_path, row).await.unwrap();

        let response = serde_json::to_vec(&json!({
            "requestId": request["requestId"],
            "generation": request["generation"],
            "type": "result",
            "data": {
                "runId": run_id,
                "path": write_path,
                "boundary": 1,
                "pending": 0,
                "state": "processed",
            }
        }))
        .unwrap();
        stream.write_u32(response.len() as u32).await.unwrap();
        stream.write_all(&response).await.unwrap();
    });

    let flush_handle =
        MitmJsonlFlushHandle::for_test_control(control_dir.path().to_path_buf(), "gen-1");
    let h = provider_auth_harness(run_id, "antigravity", log_paths, Some(flush_handle.clone()));
    // Mutating the handle after install() must not retarget this run's frozen flush handle.
    flush_handle.set_test_control(None);

    let mut guest = h.open("assigned-sandbox").await;
    send(
        &mut guest,
        br#"{"version":1,"method":"run.provider_auth_failure","remaining_ms":60000,"params":{}}"#,
    )
    .await;
    let result = frames(guest).await;
    server.await.unwrap();
    assert_eq!(result.len(), 1);
    assert_eq!(result[0]["type"], "result");
    assert_eq!(
        result[0]["data"]["failureReason"],
        json!("firewall_auth_failed")
    );
    h.shutdown().await;
}
