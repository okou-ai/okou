use super::*;
#[tokio::test]
async fn local_drain_during_final_exec_retires_guest_rpc_without_pausing() {
    let dir = tempfile::tempdir().unwrap();
    let (mut sandbox, mut peer) = running_rpc_sandbox(dir.path()).await;
    sandbox.config.resources.memory_mb = balloon::MIN_GUEST_MIB;
    let path = sandbox.sock_paths.guest_rpc();
    let mut api = MockFirecrackerApi::with_handler(|request| async move {
        panic!("terminal park must not pause or resume the VM: {request:?}")
    });
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();
    let stale = sandbox.guest_rpc("run-a").unwrap();
    let browser_path = sandbox.sock_paths.browser_cdp();
    let browser = sandbox.browser_cdp("run-a").unwrap();
    let browser_acceptor = browser.arm().unwrap();
    let mut browser_pending = Box::pin(browser_acceptor.accept());
    assert!(futures_util::poll!(browser_pending.as_mut()).is_pending());
    let mut pending = Box::pin(stale.accept());
    assert!(futures_util::poll!(pending.as_mut()).is_pending());
    let _backlog = UnixStream::connect(&path).await.unwrap();
    let admission = super::local_drain::LocalAdmission::open();
    let request = ExecRequest {
        cmd: "true",
        timeout: Duration::from_secs(1),
        env: &[],
        sudo: false,
        expected_exit_codes: &[],
        stdin_bytes: None,
        output_limits: sandbox::ExecOutputLimits::same(1024),
    };
    let mut observer = RecordingFinalExecParkObserver::default();
    let park = sandbox.final_exec_and_park_with_admission(
        &request,
        "rpc-local-drain",
        None,
        &admission,
        &mut observer,
    );
    let guest = async {
        let request = read_vsock_message(&mut peer).await;
        assert_eq!(request.msg_type, guest_control_proto::MSG_EXEC_START);
        admission.close();
        let output = guest_control_proto::ExecCapturedOutput::Captured {
            bytes: b"",
            truncated: false,
        };
        let payload = guest_control_proto::encode_exec_result(
            guest_control_proto::ExecTermination::Exited { exit_code: 0 },
            1,
            output,
            output,
            "",
        )
        .unwrap();
        peer.write_all(
            &guest_control_proto::encode(
                guest_control_proto::MSG_EXEC_RESULT,
                request.seq,
                &payload,
            )
            .unwrap(),
        )
        .await
        .unwrap();
        acknowledge_lifecycle(
            &mut peer,
            guest_control_proto::MSG_QUIESCE_OPERATIONS,
            guest_control_proto::MSG_OPERATIONS_QUIESCED,
        )
        .await;
    };
    let (outcome, ()) = tokio::join!(park, guest);
    assert!(matches!(
        outcome.unwrap(),
        SandboxFinalExecParkTransitionOutcome::Terminal { .. }
    ));
    assert!(!sandbox.is_parked);
    assert_eq!(
        sandbox.park_coordinator.state(),
        CoordinatorState::FencedRunning { memory_ready: true }
    );
    assert!(sandbox.park_fence.is_some());
    assert!(!path.exists());
    assert!(sandbox.guest_rpc("run-a").is_none());
    assert!(!browser_path.exists());
    assert!(sandbox.browser_cdp("run-a").is_none());
    assert!(browser.arm().is_err());
    assert!(
        tokio::time::timeout(Duration::from_secs(1), browser_pending)
            .await
            .unwrap()
            .is_err()
    );
    assert!(
        tokio::time::timeout(Duration::from_secs(1), pending)
            .await
            .unwrap()
            .is_err()
    );
    assert!(api.drain_requests().is_empty());
    let (ready, ()) = tokio::join!(
        sandbox.unpark_for_terminal_operations(),
        acknowledge_lifecycle(
            &mut peer,
            guest_control_proto::MSG_RESUME_OPERATIONS,
            guest_control_proto::MSG_OPERATIONS_RESUMED,
        ),
    );
    ready.unwrap();
    assert!(sandbox.park_fence.is_none());
    assert!(sandbox.browser_cdp("run-a").is_none());
    let stale_run = sandbox.guest_rpc("run-a").unwrap();
    assert!(
        tokio::time::timeout(Duration::from_secs(1), stale_run.accept())
            .await
            .unwrap()
            .is_err()
    );
    assert!(api.drain_requests().is_empty());
}
use std::path::PathBuf;

#[cfg(feature = "test-support")]
mod pause_custody;
#[cfg(feature = "test-support")]
mod request_route;
#[cfg(feature = "test-support")]
mod unpark_custody;

pub(super) fn prepare_socket_paths(sandbox: &mut FirecrackerSandbox, dir: &Path) {
    sandbox.sock_paths = SockPaths::new(dir.to_path_buf());
    std::fs::create_dir_all(sandbox.sock_paths.vsock_dir()).unwrap();
    std::fs::set_permissions(
        sandbox.sock_paths.vsock_dir(),
        std::fs::Permissions::from_mode(0o700),
    )
    .unwrap();
}

struct BindObserver {
    rpc_path: PathBuf,
    browser_path: PathBuf,
    observed: bool,
}

impl SandboxStartObserver for BindObserver {
    fn record_stage(&mut self, stage: SandboxStartStage, _duration: Duration, success: bool) {
        if stage == SandboxStartStage::BackendLaunch {
            assert!(!success);
            assert_eq!(
                std::fs::metadata(&self.rpc_path)
                    .unwrap()
                    .permissions()
                    .mode()
                    & 0o777,
                0o600
            );
            assert!(!self.browser_path.exists());
            self.observed = true;
        }
    }
}

#[tokio::test]
async fn fresh_and_restore_entrypoints_bind_before_backend_launch_and_clean_up_on_failure() {
    for restore in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        let mut sandbox = test_sandbox_with_state(SandboxState::Created);
        prepare_socket_paths(&mut sandbox, dir.path());
        sandbox.bind_run_control("run-a").unwrap();
        assert!(sandbox.browser_cdp("run-a").is_none());
        if restore {
            sandbox.factory_config.snapshot = Some(crate::SnapshotConfig {
                snapshot_path: dir.path().join("snapshot.bin"),
                memory_path: dir.path().join("memory.bin"),
                cow_path: dir.path().join("cow.img"),
                drive_bind_path: dir.path().join("drive"),
                home_drive_bind_path: dir.path().join("workspace"),
                vsock_bind_dir: dir.path().join("snapshot-vsock"),
            });
        }
        let mut observer = BindObserver {
            rpc_path: sandbox.sock_paths.guest_rpc(),
            browser_path: sandbox.sock_paths.browser_cdp(),
            observed: false,
        };
        let error = sandbox
            .start_with_observer(&mut observer)
            .await
            .unwrap_err();
        // Fail at the real backend prerequisite, after the guest RPC bind succeeded.
        assert!(
            error
                .to_string()
                .contains(if restore { "home drive" } else { "COW device" })
        );
        assert!(observer.observed);
        assert!(!observer.rpc_path.exists());
        assert!(!observer.browser_path.exists());
        assert!(sandbox.guest_rpc("run-a").is_none());
    }
}

#[tokio::test]
async fn sandbox_stop_kill_and_drop_remove_the_owned_endpoint() {
    for operation in ["stop", "kill", "drop"] {
        let dir = tempfile::tempdir().unwrap();
        let mut sandbox = test_sandbox_with_state(SandboxState::Running);
        prepare_socket_paths(&mut sandbox, dir.path());
        sandbox.park_coordinator.bind_run_control("run-a").unwrap();
        sandbox.guest_rpc_endpoint = Some(sandbox.bind_guest_rpc_endpoint().unwrap());
        let path = sandbox.sock_paths.guest_rpc();
        let stale = sandbox.guest_rpc("run-a").unwrap();
        let browser_path = sandbox.sock_paths.browser_cdp();
        let browser = sandbox.browser_cdp("run-a").unwrap();
        let browser_acceptor = browser.arm().unwrap();
        if operation == "drop" {
            drop(sandbox);
        } else {
            if operation == "stop" {
                sandbox.stop().await.unwrap();
            } else {
                sandbox.kill().await.unwrap();
            }
            assert!(sandbox.browser_cdp("run-a").is_none());
        }
        assert!(!path.exists());
        assert!(stale.accept().await.is_err());
        assert!(!browser_path.exists());
        assert!(browser.arm().is_err());
        assert!(browser_acceptor.accept().await.is_err());
    }
}

#[tokio::test]
async fn sandbox_stop_and_kill_preserve_crash_and_retire_rpc() {
    for graceful in [true, false] {
        let dir = tempfile::tempdir().unwrap();
        let mut sandbox = test_sandbox_with_state(SandboxState::Running);
        prepare_socket_paths(&mut sandbox, dir.path());
        sandbox.park_coordinator.bind_run_control("run-a").unwrap();
        sandbox.guest_rpc_endpoint = Some(sandbox.bind_guest_rpc_endpoint().unwrap());
        let path = sandbox.sock_paths.guest_rpc();
        assert!(path.exists());
        let browser_path = sandbox.sock_paths.browser_cdp();
        let browser = sandbox.browser_cdp("run-a").unwrap();
        let browser_acceptor = browser.arm().unwrap();
        let mut browser_pending = Box::pin(browser_acceptor.accept());
        assert!(futures_util::poll!(browser_pending.as_mut()).is_pending());

        let mut child = monitored_cat_process();
        let stdin = child.stdin.take().unwrap();
        let state = sandbox.state_tx.subscribe();
        sandbox.runtime.set_process(monitor_process(
            &sandbox.id,
            child,
            Arc::clone(&sandbox.state),
            Arc::clone(&sandbox.state_publish_lock),
            sandbox.state_tx.clone(),
            Arc::clone(&sandbox.guest),
            sandbox.runtime_cancel.clone(),
        ));
        drop(stdin);
        tokio::time::timeout(
            Duration::from_secs(5),
            wait_for_backend_crash(state.clone()),
        )
        .await
        .unwrap();
        assert_eq!(*state.borrow(), SandboxState::Crashed);
        assert!(sandbox.browser_cdp("run-a").is_none());
        assert!(browser.arm().is_err());
        assert!(
            tokio::time::timeout(Duration::from_secs(1), browser_pending)
                .await
                .unwrap()
                .is_err()
        );
        assert!(!browser_path.exists());

        if graceful {
            sandbox.stop().await.unwrap();
        } else {
            sandbox.kill().await.unwrap();
        }
        assert_eq!(*state.borrow(), SandboxState::Crashed);
        assert!(!path.exists());
    }
}

#[tokio::test]
async fn sandbox_park_and_final_exec_park_cannot_cross_an_accepted_guest_stream() {
    for (final_exec, blank, browser) in [
        (false, false, false),
        (true, false, false),
        (false, true, false),
        (false, false, true),
        (true, false, true),
    ] {
        let dir = tempfile::tempdir().unwrap();
        let mut sandbox = test_sandbox_with_state(SandboxState::Running);
        prepare_socket_paths(&mut sandbox, dir.path());
        let (guest, _peer) = connected_mock_guest().await;
        sandbox.guest = guest;
        sandbox.park_coordinator.bind_run_control("run-a").unwrap();
        sandbox.guest_rpc_endpoint = Some(sandbox.bind_guest_rpc_endpoint().unwrap());
        let (path, acceptor) = if browser {
            (
                sandbox.sock_paths.browser_cdp(),
                sandbox.browser_cdp("run-a").unwrap().arm().unwrap(),
            )
        } else {
            (
                sandbox.sock_paths.guest_rpc(),
                sandbox.guest_rpc("run-a").unwrap(),
            )
        };
        let _peer = UnixStream::connect(&path).await.unwrap();
        let accepted = acceptor.accept().await.unwrap();
        let result = if final_exec {
            sandbox
                .final_exec_and_park(
                    &ExecRequest {
                        cmd: "true",
                        timeout: Duration::from_secs(1),
                        env: &[],
                        sudo: false,
                        expected_exit_codes: &[],
                        stdin_bytes: None,
                        output_limits: sandbox::ExecOutputLimits::same(1024),
                    },
                    "rpc-fence-test",
                )
                .await
                .map(drop)
        } else if blank {
            sandbox.park_for_blank_pool().await.map(drop)
        } else {
            sandbox.park().await.map(drop)
        };
        assert!(result.is_err());
        assert_eq!(sandbox.park_coordinator.state(), CoordinatorState::Open);
        assert!(path.exists());
        assert!(!accepted.cancelled.is_cancelled());
        drop(accepted);
        drop(
            sandbox
                .guest
                .lock()
                .await
                .as_ref()
                .unwrap()
                .try_fence_normal_operations()
                .unwrap(),
        );
    }
}

#[tokio::test]
async fn browser_listener_arms_only_on_demand_and_old_handle_cannot_follow_reuse() {
    let dir = tempfile::tempdir().unwrap();
    let (mut sandbox, mut peer) = running_rpc_sandbox(dir.path()).await;
    let api = MockFirecrackerApi::with_handler(|_| async { MockResponse::no_content() });
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();
    let path = sandbox.sock_paths.browser_cdp();

    assert!(sandbox.browser_cdp("").is_none());
    assert!(sandbox.browser_cdp("other-run").is_none());
    let old = sandbox.browser_cdp("run-a").unwrap();
    assert!(!path.exists());
    let stale_acceptor = old.arm().unwrap();
    park_rpc_sandbox(&mut sandbox, &mut peer).await;
    assert!(sandbox.browser_cdp("run-a").is_none());
    assert!(!path.exists());
    assert!(stale_acceptor.accept().await.is_err());

    // Reuse the same label to test that the old handle is fenced by its epoch.
    sandbox.bind_run_control("run-a").unwrap();
    let (result, ()) = tokio::join!(
        sandbox.unpark(),
        acknowledge_lifecycle(
            &mut peer,
            guest_control_proto::MSG_RESUME_OPERATIONS,
            guest_control_proto::MSG_OPERATIONS_RESUMED,
        ),
    );
    result.unwrap();
    assert!(old.arm().is_err());
    let current = sandbox.browser_cdp("run-a").unwrap();
    assert!(!path.exists());
    let acceptor = current.arm().unwrap();
    old.disarm();
    assert!(path.exists());
    let _successor_peer = UnixStream::connect(&path).await.unwrap();
    drop(acceptor.accept().await.unwrap());
    current.disarm();
    park_rpc_sandbox(&mut sandbox, &mut peer).await;
    assert!(!path.exists());
}

async fn running_rpc_sandbox(dir: &Path) -> (FirecrackerSandbox, UnixStream) {
    let mut sandbox = test_sandbox_with_state(SandboxState::Created);
    prepare_socket_paths(&mut sandbox, dir);
    sandbox.config.resources.memory_mb = balloon::MIN_GUEST_MIB;
    sandbox.bind_run_control("run-a").unwrap();
    let (guest, peer) = connected_mock_guest().await;
    sandbox.guest = guest;
    sandbox.publish_state(SandboxState::Running);
    sandbox.guest_rpc_endpoint = Some(sandbox.bind_guest_rpc_endpoint().unwrap());
    (sandbox, peer)
}

pub(super) async fn acknowledge_lifecycle(
    peer: &mut UnixStream,
    request_type: u8,
    response_type: u8,
) {
    let request = read_vsock_message(peer).await;
    assert_eq!(request.msg_type, request_type);
    peer.write_all(&guest_control_proto::encode(response_type, request.seq, &[]).unwrap())
        .await
        .unwrap();
}

async fn park_rpc_sandbox(sandbox: &mut FirecrackerSandbox, peer: &mut UnixStream) {
    let (result, ()) = tokio::join!(
        sandbox.park(),
        acknowledge_lifecycle(
            peer,
            guest_control_proto::MSG_QUIESCE_OPERATIONS,
            guest_control_proto::MSG_OPERATIONS_QUIESCED,
        ),
    );
    assert_eq!(result.unwrap(), SandboxParkOutcome::Reusable);
}

#[tokio::test]
async fn successful_park_variants_replace_guest_rpc_endpoint_epochs_before_resume() {
    for (memory_mb, final_exec, handoff, blank) in [balloon::MIN_GUEST_MIB, 4096]
        .into_iter()
        .flat_map(|memory_mb| {
            [
                (false, false, false),
                (true, false, false),
                (true, true, false),
                (false, false, true),
            ]
            .map(|(final_exec, handoff, blank)| (memory_mb, final_exec, handoff, blank))
        })
    {
        let dir = tempfile::tempdir().unwrap();
        let (mut sandbox, mut peer) = running_rpc_sandbox(dir.path()).await;
        sandbox.config.resources.memory_mb = memory_mb;
        let path = sandbox.sock_paths.guest_rpc();
        let observed_path = path.clone();
        let target = Arc::new(AtomicU32::new(0));
        let paused = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let mut api = MockFirecrackerApi::with_handler(move |request| {
            let path = observed_path.clone();
            let target = Arc::clone(&target);
            let paused = Arc::clone(&paused);
            async move {
                if request.path.starts_with("/balloon") {
                    assert!(
                        !paused.load(Ordering::Relaxed),
                        "completed park must not depend on balloon I/O during reuse"
                    );
                    if request.method == "GET" {
                        let target = target.load(Ordering::Relaxed);
                        return MockResponse::ok_body(
                            MockBalloonStats::new(target, target).to_json(),
                        );
                    }
                    assert_eq!(request.method, "PATCH");
                    let amount = mock_request_body_json(&request)["amount_mib"]
                        .as_u64()
                        .unwrap();
                    target.store(u32::try_from(amount).unwrap(), Ordering::Relaxed);
                    return MockResponse::no_content();
                }
                assert_eq!(request.method, "PATCH");
                assert_eq!(request.path, "/vm");
                if mock_request_body_json(&request)["state"] == "Paused" {
                    paused.store(true, Ordering::Relaxed);
                }
                // The RPC endpoint must be bound before the original pause and
                // before the resumed Guest can attempt a new connection.
                assert_eq!(
                    std::fs::metadata(path).unwrap().permissions().mode() & 0o777,
                    0o600
                );
                MockResponse::no_content()
            }
        });
        std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();
        let stale = sandbox.guest_rpc("run-a").unwrap();
        let mut pending = Box::pin(stale.accept());
        assert!(futures_util::poll!(pending.as_mut()).is_pending());
        // Queue a connection without admitting it. It must not survive reuse.
        let _backlog = UnixStream::connect(&path).await.unwrap();
        let park = async {
            if final_exec {
                let request = ExecRequest {
                    cmd: "true",
                    timeout: Duration::from_secs(1),
                    env: &[],
                    sudo: false,
                    expected_exit_codes: &[],
                    stdin_bytes: None,
                    output_limits: sandbox::ExecOutputLimits::same(1024),
                };
                if handoff {
                    let signal = SandboxFinalExecParkHandoff::new();
                    assert!(signal.request());
                    let mut observer = RecordingFinalExecParkObserver::default();
                    let outcome = sandbox
                        .final_exec_and_park_for_handoff(
                            &request,
                            "rpc-epoch",
                            &signal,
                            &mut observer,
                        )
                        .await
                        .unwrap();
                    assert!(matches!(
                        outcome,
                        SandboxFinalExecParkTransitionOutcome::Handoff { .. }
                    ));
                } else {
                    let outcome = sandbox
                        .final_exec_and_park(&request, "rpc-epoch")
                        .await
                        .unwrap();
                    assert_eq!(outcome.park_outcome, SandboxParkOutcome::Reusable);
                }
            } else if blank {
                assert_eq!(
                    sandbox.park_for_blank_pool().await.unwrap(),
                    SandboxParkOutcome::Reusable
                );
            } else {
                assert_eq!(sandbox.park().await.unwrap(), SandboxParkOutcome::Reusable);
            }
        };
        let guest = async {
            if final_exec {
                let request = read_vsock_message(&mut peer).await;
                assert_eq!(request.msg_type, guest_control_proto::MSG_EXEC_START);
                let output = guest_control_proto::ExecCapturedOutput::Captured {
                    bytes: b"",
                    truncated: false,
                };
                let payload = guest_control_proto::encode_exec_result(
                    guest_control_proto::ExecTermination::Exited { exit_code: 0 },
                    1,
                    output,
                    output,
                    "",
                )
                .unwrap();
                peer.write_all(
                    &guest_control_proto::encode(
                        guest_control_proto::MSG_EXEC_RESULT,
                        request.seq,
                        &payload,
                    )
                    .unwrap(),
                )
                .await
                .unwrap();
            }
            acknowledge_lifecycle(
                &mut peer,
                guest_control_proto::MSG_QUIESCE_OPERATIONS,
                guest_control_proto::MSG_OPERATIONS_QUIESCED,
            )
            .await;
        };
        tokio::join!(park, guest);
        assert_eq!(sandbox.is_parked, !handoff);
        assert_eq!(
            sandbox.park_coordinator.state(),
            if handoff {
                CoordinatorState::FencedRunning {
                    memory_ready: false,
                }
            } else {
                CoordinatorState::Parked
            }
        );
        assert!(sandbox.park_fence.is_some());
        assert!(!path.exists());
        assert!(sandbox.guest_rpc("run-a").is_none());
        assert!(
            tokio::time::timeout(Duration::from_secs(1), pending)
                .await
                .unwrap()
                .is_err()
        );

        api.drain_requests();
        sandbox.bind_run_control("run-b").unwrap();
        let coordinator = sandbox.park_coordinator.clone();
        tokio::try_join!(sandbox.unpark(), async {
            let request = read_vsock_message(&mut peer).await;
            assert_eq!(request.msg_type, guest_control_proto::MSG_RESUME_OPERATIONS);
            // Running handoff has no VM resume API call at which to check this.
            // Every variant must bind its fresh private endpoint before Guest resume.
            assert_eq!(
                std::fs::metadata(&path).unwrap().permissions().mode() & 0o777,
                0o600
            );
            assert!(coordinator.ensure_operation_start_allowed().is_err());
            peer.write_all(
                &guest_control_proto::encode(
                    guest_control_proto::MSG_OPERATIONS_RESUMED,
                    request.seq,
                    &[],
                )
                .unwrap(),
            )
            .await
            .unwrap();
            Ok(())
        })
        .unwrap();
        assert!(!sandbox.is_parked);
        assert!(sandbox.park_fence.is_none());
        assert!(stale.accept().await.is_err());
        assert!(sandbox.guest_rpc("run-a").unwrap().accept().await.is_err());
        let mut new_peer = UnixStream::connect(&path).await.unwrap();
        new_peer.write_all(b"new").await.unwrap();
        let mut accepted = sandbox.guest_rpc("run-b").unwrap().accept().await.unwrap();
        let mut bytes = [0; 3];
        tokio::time::timeout(
            Duration::from_secs(1),
            accepted.stream.read_exact(&mut bytes),
        )
        .await
        .unwrap()
        .unwrap();
        assert_eq!(&bytes, b"new");
        assert!(!accepted.cancelled.is_cancelled());
        drop(stale);
        assert!(path.exists());
        let requests = api.drain_requests();
        if handoff {
            assert!(
                requests.iter().all(|request| request.path != "/vm"),
                "running handoff must not pause or resume vCPUs"
            );
        } else {
            assert_eq!(requests.len(), 1, "completed park only needs VM resume");
            assert_eq!(mock_request_body_json(&requests[0])["state"], "Resumed");
        }
    }
}

#[tokio::test]
async fn blank_park_preserves_memory_then_reclaims_on_used_sandbox_park() {
    let dir = tempfile::tempdir().unwrap();
    let (mut sandbox, mut peer) = running_rpc_sandbox(dir.path()).await;
    sandbox.config.resources.memory_mb = 4096;
    let mut api = MockLifecycleApi::with_stats(
        std::collections::VecDeque::new(),
        std::collections::VecDeque::from([
            MockBalloonStatsReply::Ok(MockBalloonStats::new(3072, 3072)),
            MockBalloonStatsReply::Ok(MockBalloonStats::new(0, 0)),
        ]),
    );
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();

    let (result, ()) = tokio::join!(
        sandbox.park_for_blank_pool(),
        acknowledge_lifecycle(
            &mut peer,
            guest_control_proto::MSG_QUIESCE_OPERATIONS,
            guest_control_proto::MSG_OPERATIONS_QUIESCED,
        ),
    );
    assert_eq!(result.unwrap(), SandboxParkOutcome::Reusable);
    assert!(sandbox.is_parked);
    assert!(sandbox.park_fence.is_some());
    assert!(!sandbox.sock_paths.guest_rpc().exists());
    let requests = api.drain_requests();
    assert_eq!(
        requests.len(),
        1,
        "blank park must not inflate or poll balloon"
    );
    assert_eq!(requests[0].path, "/vm");
    assert_eq!(mock_request_body_json(&requests[0])["state"], "Paused");

    assert_eq!(
        sandbox.park_for_blank_pool().await.unwrap(),
        SandboxParkOutcome::Reusable
    );
    assert!(api.drain_requests().is_empty(), "repeat park is a no-op");

    sandbox.bind_run_control("run-b").unwrap();
    // Blank preparation never inflated, so reuse needs no balloon I/O.
    let (result, ()) = tokio::join!(
        sandbox.unpark(),
        acknowledge_lifecycle(
            &mut peer,
            guest_control_proto::MSG_RESUME_OPERATIONS,
            guest_control_proto::MSG_OPERATIONS_RESUMED,
        ),
    );
    result.unwrap();
    assert!(!sandbox.is_parked);
    assert!(sandbox.park_fence.is_none());
    assert!(sandbox.guest_rpc("run-b").is_some());
    let requests = api.drain_requests();
    assert_eq!(requests.len(), 1);
    assert_eq!(requests[0].path, "/vm");
    assert_eq!(mock_request_body_json(&requests[0])["state"], "Resumed");

    park_rpc_sandbox(&mut sandbox, &mut peer).await;
    let requests = api.drain_requests();
    let requests = patches(&requests);
    assert_eq!(requests.len(), 3);
    assert_eq!(requests[0].path, "/balloon");
    assert_eq!(mock_request_body_json(requests[0])["amount_mib"], 3072);
    assert_eq!(requests[1].path, "/balloon");
    assert_eq!(mock_request_body_json(requests[1])["amount_mib"], 0);
    assert_eq!(requests[2].path, "/vm");
    assert_eq!(mock_request_body_json(requests[2])["state"], "Paused");
}

#[tokio::test]
async fn non_reusable_park_stays_fenced_until_physical_deflation() {
    for terminal in [false, true] {
        for outcome in ["ready", "stats-error", "cancel", "timeout"] {
            let dir = tempfile::tempdir().unwrap();
            let (mut sandbox, mut peer) = running_rpc_sandbox(dir.path()).await;
            sandbox.config.resources.memory_mb = 4096;
            let entered = Arc::new(Notify::new());
            let release = Arc::new(Notify::new());
            let api = MockLifecycleApi::with_stats(
                std::collections::VecDeque::new(),
                std::collections::VecDeque::from([
                    MockBalloonStatsReply::Ok(MockBalloonStats::new(3072, 1024)),
                    MockBalloonStatsReply::Status(500),
                    MockBalloonStatsReply::GatedOk {
                        entered: Arc::clone(&entered),
                        release: Arc::clone(&release),
                        stats: MockBalloonStats::new(0, if outcome == "ready" { 0 } else { 1 }),
                    },
                    MockBalloonStatsReply::Status(500),
                ]),
            );
            std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();
            let (park, ()) = tokio::join!(sandbox.park(), async {
                acknowledge_lifecycle(
                    &mut peer,
                    guest_control_proto::MSG_QUIESCE_OPERATIONS,
                    guest_control_proto::MSG_OPERATIONS_QUIESCED,
                )
                .await;
                let request = read_vsock_message(&mut peer).await;
                assert_eq!(request.msg_type, MSG_MEMORY_SNAPSHOT);
                peer.write_all(
                    &guest_control_proto::encode(
                        MSG_MEMORY_SNAPSHOT_RESULT,
                        request.seq,
                        &test_guest_memory_snapshot().encode_payload(),
                    )
                    .unwrap(),
                )
                .await
                .unwrap();
            });
            expect_severe_memory_retention(park.unwrap());
            sandbox.bind_run_control("run-b").unwrap();
            let coordinator = sandbox.park_coordinator.clone();
            let result = {
                let unpark = async {
                    if terminal {
                        sandbox.unpark_for_terminal_operations().await
                    } else {
                        sandbox.unpark().await
                    }
                };
                tokio::pin!(unpark);
                tokio::select! {
                    result = &mut unpark => panic!("unpark passed pending deflation: {result:?}"),
                    () = entered.notified() => {}
                }
                assert!(matches!(coordinator.state(), CoordinatorState::Parked));
                let mut byte = [0];
                assert_eq!(
                    peer.try_read(&mut byte).unwrap_err().kind(),
                    io::ErrorKind::WouldBlock
                );
                match outcome {
                    "cancel" => None,
                    "timeout" => {
                        tokio::time::pause();
                        tokio::time::advance(Duration::from_secs(5)).await;
                        let result = unpark.await;
                        tokio::time::resume();
                        Some(result)
                    }
                    "ready" => {
                        release.notify_one();
                        let (result, ()) = tokio::join!(
                            unpark,
                            acknowledge_lifecycle(
                                &mut peer,
                                guest_control_proto::MSG_RESUME_OPERATIONS,
                                guest_control_proto::MSG_OPERATIONS_RESUMED,
                            ),
                        );
                        Some(result)
                    }
                    _ => {
                        release.notify_one();
                        Some(unpark.await)
                    }
                }
            };
            if outcome == "ready" {
                result.unwrap().unwrap();
                assert!(!sandbox.is_parked);
                assert!(sandbox.park_fence.is_none());
                assert_eq!(coordinator.state(), CoordinatorState::Open);
                assert!(sandbox.guest_rpc("run-b").is_some());
            } else {
                if let Some(result) = result {
                    let error = result.unwrap_err().to_string();
                    assert!(error.contains(if outcome == "timeout" {
                        "within 5 seconds"
                    } else {
                        "balloon deflation statistics"
                    }));
                } else {
                    assert!(matches!(
                        coordinator.state(),
                        CoordinatorState::Dirty { .. }
                    ));
                }
                assert!(sandbox.is_parked);
                assert!(sandbox.park_fence.is_some());
                assert!(sandbox.guest_rpc("run-b").is_none());
                let mut byte = [0];
                assert_eq!(
                    peer.try_read(&mut byte).unwrap_err().kind(),
                    io::ErrorKind::WouldBlock
                );
            }
        }
    }
}

#[tokio::test]
async fn blank_park_requires_guest_quiescence_before_touching_memory_or_vcpus() {
    let dir = tempfile::tempdir().unwrap();
    let (mut sandbox, mut peer) = running_rpc_sandbox(dir.path()).await;
    sandbox.config.resources.memory_mb = 4096;
    let mut api = MockLifecycleApi::new(std::collections::VecDeque::new(), None);
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();

    let (result, ()) = tokio::join!(sandbox.park_for_blank_pool(), async {
        let request = read_vsock_message(&mut peer).await;
        assert_eq!(
            request.msg_type,
            guest_control_proto::MSG_QUIESCE_OPERATIONS
        );
        drop(peer);
    },);
    assert!(result.is_err());
    assert!(!sandbox.is_parked);
    assert!(sandbox.park_outcome.is_none());
    assert!(api.drain_requests().is_empty());
}

#[tokio::test]
async fn blank_park_pause_failure_does_not_publish_a_reusable_sandbox() {
    let dir = tempfile::tempdir().unwrap();
    let (mut sandbox, mut peer) = running_rpc_sandbox(dir.path()).await;
    sandbox.config.resources.memory_mb = 4096;
    let mut api = MockLifecycleApi::new(std::collections::VecDeque::from([500]), None);
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();

    let (result, ()) = tokio::join!(
        sandbox.park_for_blank_pool(),
        acknowledge_lifecycle(
            &mut peer,
            guest_control_proto::MSG_QUIESCE_OPERATIONS,
            guest_control_proto::MSG_OPERATIONS_QUIESCED,
        ),
    );
    assert!(result.unwrap_err().to_string().contains("vm pause"));
    assert!(!sandbox.is_parked);
    assert!(sandbox.park_outcome.is_none());
    assert!(
        sandbox.unpark().await.is_err(),
        "partial park is destroy-only"
    );
    let requests = api.drain_requests();
    assert_eq!(requests.len(), 1);
    assert_eq!(requests[0].path, "/vm");
    assert_eq!(mock_request_body_json(&requests[0])["state"], "Paused");
}

#[tokio::test]
async fn failed_unpark_removes_new_guest_rpc_endpoint() {
    for fail_guest_resume in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        let (mut sandbox, mut peer) = running_rpc_sandbox(dir.path()).await;
        let path = sandbox.sock_paths.guest_rpc();
        let observed_path = path.clone();
        let api = MockFirecrackerApi::with_handler(move |request| {
            let path = observed_path.clone();
            async move {
                assert!(path.exists());
                if mock_request_body_json(&request)["state"] == "Resumed" && !fail_guest_resume {
                    MockResponse::bad_request_fault("resume rejected")
                } else {
                    MockResponse::no_content()
                }
            }
        });
        std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();
        park_rpc_sandbox(&mut sandbox, &mut peer).await;
        sandbox.bind_run_control("run-b").unwrap();
        let result = if fail_guest_resume {
            let guest = async move {
                let request = read_vsock_message(&mut peer).await;
                assert_eq!(request.msg_type, guest_control_proto::MSG_RESUME_OPERATIONS);
                drop(peer);
            };
            let (result, ()) = tokio::join!(sandbox.unpark(), guest);
            result
        } else {
            sandbox.unpark().await
        };
        assert!(matches!(
            result,
            Err(SandboxError::IdleTransition {
                transition: SandboxIdleTransition::Unpark,
                ..
            })
        ));
        assert!(!path.exists());
        assert!(sandbox.guest_rpc("run-b").is_none());
        assert!(UnixStream::connect(path).await.is_err());
    }
}

#[tokio::test]
async fn cancelling_unpark_cleans_up_locally_owned_guest_rpc_endpoint() {
    let dir = tempfile::tempdir().unwrap();
    let (mut sandbox, mut peer) = running_rpc_sandbox(dir.path()).await;
    let mut api = MockFirecrackerApi::with_handler(|request| async move {
        if mock_request_body_json(&request)["state"] == "Resumed" {
            std::future::pending::<MockResponse>().await
        } else {
            MockResponse::no_content()
        }
    });
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();
    park_rpc_sandbox(&mut sandbox, &mut peer).await;
    api.drain_requests();
    sandbox.bind_run_control("run-b").unwrap();
    let path = sandbox.sock_paths.guest_rpc();
    let mut unpark = Box::pin(sandbox.unpark());
    tokio::select! {
        request = api.next_request() => assert_eq!(mock_request_body_json(&request)["state"], "Resumed"),
        result = &mut unpark => panic!("unpark completed before cancellation: {result:?}"),
    }
    assert!(path.exists());
    drop(unpark);
    assert!(!path.exists());
    assert!(sandbox.guest_rpc("run-b").is_none());
    assert!(UnixStream::connect(path).await.is_err());
}
