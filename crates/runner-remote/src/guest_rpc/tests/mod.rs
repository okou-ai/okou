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
        ("run.deferCompletion", "unavailable"),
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

fn completion_harness(cancellation: &runner_provider::RunCancellationHandle) -> Harness {
    use runner_network::proxy::{MitmProxy, MitmUsageHandle};
    use sandbox::Sandbox;
    let (incoming, receiver) = mpsc::channel(16);
    let run_id = runner_types::ids::RunId::new_v4();
    let cancelled = cancellation.token();
    let mut sandbox = sandbox_mock::MockSandbox::new("assigned-sandbox")
        .with_guest_rpc(Arc::new(Acceptor(Mutex::new(receiver))));
    sandbox.bind_run_control(&run_id.to_string()).unwrap();
    let mut context = crate::test_fixtures::execution_context::execution_context_for_test(run_id);
    context.sandbox_token = "current-token".into();
    context.reuse_key = Some("thread:assigned".into());
    let (proxy, _crash_rx) = MitmProxy::noop();
    let usage = crate::run_usage::Runtime::new(MitmUsageHandle::from(&proxy));
    let run = Runtime::new(Some(usage))
        .install(
            &sandbox,
            &context,
            &cancelled,
            &cancellation.signals().hard(),
        )
        .unwrap();
    Harness {
        run_id,
        run: Some(run),
        incoming,
        cancelled,
        lifecycle: CancellationToken::new(),
    }
}

#[tokio::test]
async fn cooperative_stop_keeps_only_the_assigned_completion_until_teardown() {
    for writeback in [Some(json!({})), None] {
        let cancellation = runner_provider::RunCancellationHandle::new();
        let h = completion_harness(&cancellation);
        let mut pending = h.open("assigned-sandbox").await;
        pending.write_all(&[0, 0]).await.unwrap();
        let usage = br#"{"version":1,"method":"run.usage","remaining_ms":60000,"params":{}}"#;
        let mut guest = h.open("assigned-sandbox").await;
        send(&mut guest, usage).await;
        assert_eq!(frames(guest).await[0]["type"], "result");
        assert!(cancellation.request_cooperative_user_cancellation().await);
        closed(pending).await;

        let mut guest = h.open("assigned-sandbox").await;
        send(&mut guest, usage).await;
        assert_eq!(frames(guest).await, error("unavailable"));
        let mut result = json!({"guest":{
            "exitCode":1, "failureReason":null, "outputs":{"lastEventSequence":12}
        }});
        if let Some(completion) = &writeback {
            result["guest"]["outputs"]["completion"] = completion.clone();
        }
        let mut guest = h.open("assigned-sandbox").await;
        let request = json!({"version":1,"method":"run.deferCompletion","remaining_ms":60000,
        "params":{"token":"current-token","result":result}});
        send(&mut guest, request.to_string().as_bytes()).await;
        assert_eq!(
            frames(guest).await,
            vec![json!({"type":"result","data":true})]
        );
        let captured = h.run.as_ref().unwrap().deferred_completion().unwrap();
        assert_eq!(serde_json::to_value(captured).unwrap(), result);
        if writeback.is_none() {
            assert!(cancellation.request_hard_cancellation().await);
            tokio::time::timeout(Duration::from_secs(5), h.incoming.closed())
                .await
                .expect("hard stop must close the assignment before shutdown");
        }
        tokio::time::timeout(Duration::from_secs(5), h.shutdown())
            .await
            .expect("executor teardown must not wait for hard cancellation");
    }
}

#[tokio::test]
async fn deferred_completion_accepts_only_the_current_assignment_once() {
    let result = json!({"guest":{
        "exitCode":1, "failureReason":"provider_rate_limited",
        "outputs":{"completion":{"storageOutputs":[{"name":"data","version":"v1"}]}, "lastEventSequence":7}
    }});
    let mut forged = result.clone();
    forged["guest"]["runId"] = json!("other");
    for (first, second) in [(result.clone(), json!("runner")), (json!("runner"), result)] {
        let h = completion_harness(&runner_provider::RunCancellationHandle::new());
        for (token, body, accepted) in [
            ("expired-token", first.clone(), false),
            ("current-token", forged.clone(), false),
            (
                "current-token",
                json!({"guest":{"exitCode":0, "outputs":{}}}),
                false,
            ),
            ("current-token", first.clone(), true),
            ("current-token", second, false),
        ] {
            let mut guest = h.open("assigned-sandbox").await;
            let request = json!({"version":1,"method":"run.deferCompletion","remaining_ms":60000,
                "params": {"token":token,"result":body}});
            send(&mut guest, request.to_string().as_bytes()).await;
            let response = frames(guest).await;
            if accepted {
                assert_eq!(response, vec![json!({"type":"result","data":true})]);
            } else {
                assert_eq!(response, error("unavailable"));
            }
        }
        let captured = h.run.as_ref().unwrap().deferred_completion().unwrap();
        assert_eq!(serde_json::to_value(captured).unwrap(), first);
        h.shutdown().await;
    }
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
