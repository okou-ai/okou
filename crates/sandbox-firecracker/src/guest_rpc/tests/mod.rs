use super::*;

use std::os::unix::fs::PermissionsExt;
use std::sync::atomic::AtomicU8;
use std::time::Duration;

use guest_control_client::GuestControlClient;
use runner_rpc_proto::{Delivery, ErrorCode, Response, ResponseReader, ResponseWriter};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::UnixStream;
use tokio::time::timeout;

use crate::guest_control_test_support::mock_vsock_handshake;
use crate::park_coordinator::{DirtyReason, ParkCoordinator, PrepareParkEvidence};

struct Fixture {
    _dir: tempfile::TempDir,
    path: PathBuf,
    host: Arc<GuestControlClient>,
    _guest_peer: UnixStream,
    endpoint: Option<GuestRpcEndpoint>,
    state: Arc<AtomicU8>,
    guest: Arc<tokio::sync::Mutex<Option<Arc<GuestControlClient>>>>,
    coordinator: ParkCoordinator,
    runtime_cancel: CancellationToken,
}

impl Fixture {
    async fn new() -> Self {
        let dir = tempfile::tempdir().unwrap();
        std::fs::set_permissions(dir.path(), std::fs::Permissions::from_mode(0o700)).unwrap();
        let control = dir.path().join("control");
        let control_string = control.to_str().unwrap().to_owned();
        let mut connection = Box::pin(GuestControlClient::wait_for_connection(
            &control_string,
            Duration::from_secs(5),
        ));
        // Poll the real listener to its accept boundary before connecting.
        assert!(futures_util::poll!(connection.as_mut()).is_pending());
        let mut peer = UnixStream::connect(format!(
            "{}_{}",
            control.display(),
            guest_control_proto::VSOCK_PORT
        ))
        .await
        .unwrap();
        let handshake = mock_vsock_handshake(&mut peer, Default::default());
        let (host, ()) = tokio::join!(connection, handshake);
        let host = Arc::new(host.unwrap());
        let guest = Arc::new(tokio::sync::Mutex::new(Some(Arc::clone(&host))));
        let coordinator = ParkCoordinator::new();
        coordinator.bind_run_control("run-a").unwrap();
        let state = Arc::new(AtomicU8::new(SandboxState::Running as u8));
        let mut fixture = Self {
            path: dir.path().join("runner-rpc-client.sock"),
            _dir: dir,
            host,
            _guest_peer: peer,
            endpoint: None,
            state,
            guest,
            coordinator,
            runtime_cancel: CancellationToken::new(),
        };
        fixture.bind();
        fixture
    }

    fn context(&self) -> GuestEndpointContext {
        GuestEndpointContext {
            sandbox_id: "sandbox-a".into(),
            state: Arc::clone(&self.state),
            guest: Arc::clone(&self.guest),
            coordinator: self.coordinator.clone(),
        }
    }

    fn bind(&mut self) {
        self.endpoint = Some(
            GuestRpcEndpoint::bind(
                self.path.clone(),
                self.context(),
                self.runtime_cancel.clone(),
            )
            .unwrap(),
        );
    }

    fn acceptor(&self, run: &str) -> Arc<dyn GuestRpcAcceptor> {
        self.endpoint.as_ref().unwrap().acceptor(run)
    }

    fn browser_handle(
        &self,
        slot: &LazyBrowserCdpSlot,
        path: &std::path::Path,
    ) -> Arc<dyn LazyGuestRpcEndpoint> {
        slot.handle(
            "run-a",
            path.to_owned(),
            self.context(),
            self.runtime_cancel.clone(),
        )
    }
}

#[tokio::test]
async fn browser_listener_binds_once_and_disarm_retires_only_its_streams() {
    let fixture = Fixture::new().await;
    let slot = LazyBrowserCdpSlot::default();
    let path = fixture.path.with_file_name("vsock.sock_52002");
    let handle = fixture.browser_handle(&slot, &path);
    let other_run = slot.handle(
        "other-run",
        path.clone(),
        fixture.context(),
        fixture.runtime_cancel.clone(),
    );
    assert!(other_run.arm().is_err());
    assert!(!path.exists());

    let closing = fixture.coordinator.begin_prepare_park().unwrap();
    assert!(handle.arm().is_err());
    assert!(!path.exists());
    fixture.coordinator.abort_prepare_park(&closing).unwrap();

    let first = handle.arm().unwrap();
    other_run.disarm();
    assert!(path.exists());
    assert_eq!(
        std::fs::metadata(&path).unwrap().permissions().mode() & 0o777,
        0o600
    );
    let second = handle.arm().unwrap();
    let mut peer = UnixStream::connect(&path).await.unwrap();
    let mut accepted = timeout(Duration::from_secs(1), first.accept())
        .await
        .unwrap()
        .unwrap();
    peer.write_all(b"cdp").await.unwrap();
    let mut bytes = [0; 3];
    accepted.stream.read_exact(&mut bytes).await.unwrap();
    assert_eq!(&bytes, b"cdp");
    assert_eq!(
        fixture.host.try_fence_normal_operations().err(),
        Some(guest_control_client::NormalOperationFenceRejection::Busy)
    );

    let mut pending = Box::pin(second.accept());
    assert!(futures_util::poll!(pending.as_mut()).is_pending());
    handle.disarm();
    assert!(!path.exists());
    assert!(accepted.cancelled.is_cancelled());
    assert!(accepted.stream.write_all(b"ignored").await.is_err());
    assert!(
        timeout(Duration::from_secs(1), pending)
            .await
            .unwrap()
            .is_err()
    );
    drop(accepted);
    drop(fixture.host.try_fence_normal_operations().unwrap());

    let _rpc_peer = UnixStream::connect(&fixture.path).await.unwrap();
    drop(fixture.acceptor("run-a").accept().await.unwrap());
    let rearmed = handle.arm().unwrap();
    let _browser_peer = UnixStream::connect(&path).await.unwrap();
    assert!(first.accept().await.is_err());
    drop(rearmed.accept().await.unwrap());
    handle.disarm();
    assert!(!path.exists());
}

#[tokio::test]
async fn browser_listener_leaves_a_foreign_socket_owned_by_its_listener() {
    let fixture = Fixture::new().await;
    let slot = LazyBrowserCdpSlot::default();
    let path = fixture.path.with_file_name("vsock.sock_52002");
    let handle = fixture.browser_handle(&slot, &path);
    let foreign = UnixListener::bind(&path).unwrap();
    assert_eq!(handle.arm().err().unwrap().kind(), io::ErrorKind::AddrInUse);
    handle.disarm();
    let _peer = UnixStream::connect(&path).await.unwrap();
    drop(foreign);
    std::fs::remove_file(&path).unwrap();
    assert!(handle.arm().is_ok());
    assert!(path.exists());
}

#[tokio::test]
async fn browser_listener_unlinks_when_assignment_or_runtime_ends() {
    #[derive(Debug)]
    enum Cancellation {
        Park,
        Dirty,
        Terminate,
        Runtime,
    }

    for reason in [
        Cancellation::Park,
        Cancellation::Dirty,
        Cancellation::Terminate,
        Cancellation::Runtime,
    ] {
        let fixture = Fixture::new().await;
        let slot = LazyBrowserCdpSlot::default();
        let path = fixture.path.with_file_name("vsock.sock_52002");
        let handle = fixture.browser_handle(&slot, &path);
        let acceptor = handle.arm().unwrap();
        let closed = lock_browser_cdp_slot(slot.inner.get().unwrap())
            .bound
            .as_ref()
            .unwrap()
            .endpoint
            .shared
            .closed
            .clone();
        let mut active = if matches!(reason, Cancellation::Park) {
            None
        } else {
            let peer = UnixStream::connect(&path).await.unwrap();
            let accepted = timeout(Duration::from_secs(1), acceptor.accept())
                .await
                .unwrap()
                .unwrap();
            Some((peer, accepted))
        };
        let mut pending = Box::pin(acceptor.accept());
        assert!(futures_util::poll!(pending.as_mut()).is_pending());
        match reason {
            Cancellation::Park => {
                let attempt = fixture.coordinator.begin_prepare_park().unwrap();
                fixture
                    .coordinator
                    .complete_prepare_park(&attempt, PrepareParkEvidence::AgentQuiesced)
                    .unwrap();
                fixture.coordinator.mark_parked(&attempt).unwrap();
            }
            Cancellation::Dirty => fixture.coordinator.mark_dirty(DirtyReason::new("test")),
            Cancellation::Terminate => {
                fixture.coordinator.begin_terminate(Some("run-a"));
            }
            Cancellation::Runtime => fixture.runtime_cancel.cancel(),
        }
        timeout(Duration::from_secs(1), closed.cancelled())
            .await
            .unwrap();
        assert!(!path.exists(), "listener survived {reason:?}");
        if let Some((_peer, accepted)) = active.as_mut() {
            assert!(accepted.cancelled.is_cancelled());
            assert_eq!(
                accepted
                    .stream
                    .write_all(b"ignored")
                    .await
                    .unwrap_err()
                    .kind(),
                io::ErrorKind::NotConnected
            );
        }
        assert!(
            timeout(Duration::from_secs(1), pending)
                .await
                .unwrap()
                .is_err()
        );
        assert!(handle.arm().is_err());
    }
}

#[tokio::test]
async fn repeated_fake_handler_requests_hold_the_real_park_reservation() {
    let fixture = Fixture::new().await;
    assert_eq!(
        std::fs::metadata(&fixture.path)
            .unwrap()
            .permissions()
            .mode()
            & 0o777,
        0o600
    );
    for _ in 0..3 {
        let peer = UnixStream::connect(&fixture.path).await.unwrap();
        let accepted = fixture.acceptor("run-a").accept().await.unwrap();
        assert_eq!(accepted.sandbox_id, "sandbox-a");
        assert_eq!(
            fixture.host.try_fence_normal_operations().err(),
            Some(guest_control_client::NormalOperationFenceRejection::Busy)
        );
        let mut writer = ResponseWriter::new(accepted.stream);
        writer
            .send(&Response::error(
                ErrorCode::Unavailable,
                Delivery::NotDispatched,
            ))
            .await
            .unwrap();
        let mut reader = ResponseReader::new(peer);
        assert!(matches!(
            reader.next().await.unwrap(),
            Some(Response::Error { .. })
        ));
        assert!(reader.next().await.unwrap().is_none());
        // Terminal I/O alone must not release the handler's reservation.
        assert_eq!(
            fixture.host.try_fence_normal_operations().err(),
            Some(guest_control_client::NormalOperationFenceRejection::Busy)
        );
        drop(writer);
        drop(fixture.host.try_fence_normal_operations().unwrap());
    }
}

#[tokio::test]
async fn rpc_request_remains_byte_for_byte_on_its_dedicated_port() {
    let fixture = Fixture::new().await;
    let mut peer = UnixStream::connect(&fixture.path).await.unwrap();
    let body = br#"{"version":1,"method":"run.usage","params":{}}"#;
    peer.write_all(&(body.len() as u32).to_be_bytes())
        .await
        .unwrap();
    peer.write_all(body).await.unwrap();
    let mut accepted = fixture.acceptor("run-a").accept().await.unwrap();
    let parsed = runner_rpc_proto::read_request(&mut accepted.stream)
        .await
        .unwrap();
    assert_eq!(parsed.method, "run.usage");
    assert_eq!(parsed.params.get(), "{}");
    assert!(fixture.host.try_fence_normal_operations().is_err());
}

#[tokio::test]
async fn stale_assignment_park_first_and_existing_tracker_fence_fail_closed() {
    let fixture = Fixture::new().await;
    assert!(fixture.acceptor("run-other").accept().await.is_err());
    let attempt = fixture.coordinator.begin_prepare_park().unwrap();
    assert!(fixture.acceptor("run-a").accept().await.is_err());
    fixture.coordinator.abort_prepare_park(&attempt).unwrap();
    let _fence = fixture.host.try_fence_normal_operations().unwrap();
    let _peer = UnixStream::connect(&fixture.path).await.unwrap();
    assert!(fixture.acceptor("run-a").accept().await.is_err());
}

#[tokio::test]
async fn admission_rechecks_assignment_after_waiting_for_the_live_guest() {
    let fixture = Fixture::new().await;
    let locked_guest = fixture.guest.lock().await;
    let _peer = UnixStream::connect(&fixture.path).await.unwrap();
    let acceptor = fixture.acceptor("run-a");
    let mut accept = Box::pin(acceptor.accept());
    assert!(futures_util::poll!(accept.as_mut()).is_pending());
    let _attempt = fixture.coordinator.begin_prepare_park().unwrap();
    drop(locked_guest);
    assert!(accept.await.is_err());
    drop(fixture.host.try_fence_normal_operations().unwrap());
}

#[tokio::test]
async fn close_cancels_pending_accept_and_old_handles_cannot_follow_reassignment() {
    let mut fixture = Fixture::new().await;
    let old = fixture.acceptor("run-a");
    let mut pending = Box::pin(old.accept());
    assert!(futures_util::poll!(pending.as_mut()).is_pending());
    let attempt = fixture.coordinator.begin_prepare_park().unwrap();
    let fence = fixture.host.try_fence_normal_operations().unwrap();
    fixture
        .coordinator
        .complete_prepare_park(
            &attempt,
            crate::park_coordinator::PrepareParkEvidence::AgentQuiesced,
        )
        .unwrap();
    fixture.coordinator.mark_parked(&attempt).unwrap();
    drop(fixture.endpoint.take());
    assert!(!fixture.path.exists());
    assert!(
        timeout(Duration::from_secs(1), pending)
            .await
            .unwrap()
            .is_err()
    );
    assert!(UnixStream::connect(&fixture.path).await.is_err());
    fixture.coordinator.bind_run_control("run-b").unwrap();
    fixture.bind();
    fixture.coordinator.reopen_after_unpark().unwrap();
    drop(fence);
    assert!(old.accept().await.is_err());
    let _peer = UnixStream::connect(&fixture.path).await.unwrap();
    drop(fixture.acceptor("run-b").accept().await.unwrap());
    drop(old);
    assert!(fixture.path.exists());
}

#[tokio::test]
async fn termination_cancels_inflight_io_and_pending_accept_without_waiting_for_external_work() {
    let fixture = Fixture::new().await;
    let _peer = UnixStream::connect(&fixture.path).await.unwrap();
    let mut accepted = fixture.acceptor("run-a").accept().await.unwrap();
    let acceptor = fixture.acceptor("run-a");
    let mut pending = Box::pin(acceptor.accept());
    assert!(futures_util::poll!(pending.as_mut()).is_pending());
    let mut byte = [0];
    let mut read = Box::pin(accepted.stream.read(&mut byte));
    assert!(futures_util::poll!(read.as_mut()).is_pending());
    fixture.coordinator.begin_terminate(Some("run-a"));
    assert!(
        timeout(Duration::from_secs(1), accepted.cancelled.cancelled())
            .await
            .is_ok()
    );
    assert!(
        timeout(Duration::from_secs(1), read)
            .await
            .unwrap()
            .is_err()
    );
    assert!(
        timeout(Duration::from_secs(1), pending)
            .await
            .unwrap()
            .is_err()
    );
}

#[tokio::test]
async fn runtime_exit_unlinks_socket_and_bind_failure_preserves_the_other_owner() {
    let fixture = Fixture::new().await;
    assert!(
        GuestRpcEndpoint::bind(
            fixture.path.clone(),
            fixture.context(),
            CancellationToken::new()
        )
        .is_err()
    );
    assert!(fixture.path.exists());
    let _peer = UnixStream::connect(&fixture.path).await.unwrap();
    let accepted = fixture.acceptor("run-a").accept().await.unwrap();
    fixture.runtime_cancel.cancel();
    timeout(Duration::from_secs(1), accepted.cancelled.cancelled())
        .await
        .unwrap();
    assert!(!fixture.path.exists());
    assert!(fixture.acceptor("run-a").accept().await.is_err());
}
