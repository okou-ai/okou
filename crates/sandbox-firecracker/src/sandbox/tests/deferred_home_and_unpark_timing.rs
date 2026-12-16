use super::guest_rpc::acknowledge_lifecycle;
use super::*;
use guest_control_proto::{
    ExecCapturedOutput, HomeDriveOperation, MSG_HOME_DRIVE_MOUNT, MSG_HOME_DRIVE_MOUNT_RESULT,
};
use sandbox::{SandboxUnparkObserver, SandboxUnparkStage, SandboxUnparkStageOutcome};

#[derive(Default)]
struct RecordingUnparkObserver {
    stages: Vec<(
        SandboxUnparkStage,
        Duration,
        bool,
        Option<SandboxUnparkStageOutcome>,
    )>,
}

impl SandboxUnparkObserver for RecordingUnparkObserver {
    fn record_stage(
        &mut self,
        stage: SandboxUnparkStage,
        duration: Duration,
        success: bool,
        outcome: Option<SandboxUnparkStageOutcome>,
    ) {
        self.stages.push((stage, duration, success, outcome));
    }
}

async fn reply_home_drive_op(peer: &mut UnixStream, exit_code: i32) -> HomeDriveOperation {
    let request = read_vsock_message(peer).await;
    assert_eq!(request.msg_type, MSG_HOME_DRIVE_MOUNT);
    let op = guest_control_proto::decode_home_drive_mount_request(&request.payload).unwrap();
    let output = ExecCapturedOutput::Captured {
        bytes: b"",
        truncated: false,
    };
    let payload = guest_control_proto::encode_home_drive_mount_result(
        guest_control_proto::ExecTermination::Exited { exit_code },
        2,
        output,
        output,
        "",
    )
    .unwrap();
    peer.write_all(
        &guest_control_proto::encode(MSG_HOME_DRIVE_MOUNT_RESULT, request.seq, &payload).unwrap(),
    )
    .await
    .unwrap();
    op
}

fn test_snapshot_config(dir: &Path) -> crate::SnapshotConfig {
    crate::SnapshotConfig {
        snapshot_path: dir.join("snapshot.bin"),
        memory_path: dir.join("memory.bin"),
        cow_path: dir.join("cow.img"),
        drive_bind_path: dir.join("drive"),
        home_drive_bind_path: dir.join("home"),
        vsock_bind_dir: dir.join("snapshot-vsock"),
    }
}

#[test]
fn should_defer_home_mount_only_for_snapshot_blank_starts_with_home_drive() {
    let dir = tempfile::tempdir().unwrap();
    for (policy, has_snapshot, has_home_drive, expected) in [
        (StartHomeMountPolicy::MountAtStart, false, false, false),
        (StartHomeMountPolicy::MountAtStart, false, true, false),
        (StartHomeMountPolicy::MountAtStart, true, false, false),
        (StartHomeMountPolicy::MountAtStart, true, true, false),
        (StartHomeMountPolicy::DeferIfSnapshot, false, false, false),
        (StartHomeMountPolicy::DeferIfSnapshot, false, true, false),
        (StartHomeMountPolicy::DeferIfSnapshot, true, false, false),
        (StartHomeMountPolicy::DeferIfSnapshot, true, true, true),
    ] {
        let mut sandbox = test_sandbox_with_state(SandboxState::Created);
        sandbox.factory_config.snapshot = has_snapshot.then(|| test_snapshot_config(dir.path()));
        sandbox.config.home_drive = has_home_drive.then_some(sandbox::HomeDriveConfig {
            size_mb: 1,
            space_reserve: sandbox::HomeDriveSpaceReserve::default(),
            seed_image: None,
        });
        assert_eq!(
            sandbox.should_defer_home_mount(policy),
            expected,
            "policy={policy:?} snapshot={has_snapshot} home_drive={has_home_drive}"
        );
    }
}

#[tokio::test]
async fn deferred_blank_home_replacement_skips_guest_unmount_and_consumes_proof() {
    let workspace = tempfile::tempdir().unwrap();
    let sock_dir = tempfile::tempdir().unwrap();
    let mut sandbox = test_sandbox_with_state(SandboxState::Running);
    sandbox.sandbox_paths = SandboxPaths::new(workspace.path().to_owned());
    sandbox.sock_paths = SockPaths::new(sock_dir.path().to_owned());
    let mut api = MockFirecrackerApi::with_handler(|request| async move {
        assert_eq!(request.method, "PATCH");
        assert_eq!(request.path, "/drives/home");
        MockResponse::no_content()
    });
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();

    let first_seed = workspace.path().join("selected-first.ext4");
    std::fs::File::create(&first_seed)
        .unwrap()
        .set_len(1024 * 1024)
        .unwrap();
    let second_seed = workspace.path().join("selected-second.ext4");
    std::fs::File::create(&second_seed)
        .unwrap()
        .set_len(1024 * 1024)
        .unwrap();

    let first_config = sandbox::HomeDriveConfig {
        size_mb: 1,
        space_reserve: sandbox::HomeDriveSpaceReserve::default(),
        seed_image: Some(sandbox::HomeDriveSeedImage::Move(first_seed)),
    };
    sandbox.config.home_drive = Some(first_config.clone());
    sandbox.home_mount_deferred.store(true, Ordering::Release);
    let mut peer = attach_mock_shutdown_guest(&sandbox).await;

    let (first_result, first_op) = tokio::join!(
        sandbox.replace_home_drive(&first_config),
        reply_home_drive_op(&mut peer, 0),
    );
    first_result.unwrap();
    assert_eq!(first_op, HomeDriveOperation::Mount);
    assert!(!sandbox.home_mount_deferred.load(Ordering::Acquire));
    assert_eq!(api.drain_requests().len(), 1);

    // Proof is consumed, so a subsequent rebind must unmount before patching.
    let second_config = sandbox::HomeDriveConfig {
        size_mb: 1,
        space_reserve: sandbox::HomeDriveSpaceReserve::default(),
        seed_image: Some(sandbox::HomeDriveSeedImage::Move(second_seed)),
    };
    let (second_result, second_ops) =
        tokio::join!(sandbox.replace_home_drive(&second_config), async {
            let detach = reply_home_drive_op(&mut peer, 0).await;
            let mount = reply_home_drive_op(&mut peer, 0).await;
            (detach, mount)
        });
    second_result.unwrap();
    assert_eq!(
        second_ops,
        (HomeDriveOperation::Unmount, HomeDriveOperation::Mount)
    );
    assert_eq!(api.drain_requests().len(), 1);
}

#[tokio::test]
async fn mount_home_drive_clears_deferred_flag_before_rpc_even_on_failure() {
    let sandbox = test_sandbox_with_state(SandboxState::Running);
    sandbox.home_mount_deferred.store(true, Ordering::Release);
    let mut peer = attach_mock_shutdown_guest(&sandbox).await;

    let (result, op) = tokio::join!(
        sandbox.mount_home_drive(),
        reply_home_drive_op(&mut peer, 64),
    );
    let exec = result.unwrap();
    assert_eq!(exec.termination, ExecTermination::Exited { exit_code: 64 });
    assert_eq!(op, HomeDriveOperation::Mount);
    assert!(
        !sandbox.home_mount_deferred.load(Ordering::Acquire),
        "mount_home_drive must clear home_mount_deferred before RPC even on non-zero exit"
    );
}

async fn make_parked_unpark_sandbox(
    dir: &Path,
    memory_mb: u32,
    park_outcome: Option<SandboxParkOutcome>,
    fenced_running_memory_ready: Option<bool>,
) -> (FirecrackerSandbox, UnixStream) {
    let (guest, peer) = connected_mock_guest().await;
    let host = guest.lock().await.as_ref().unwrap().clone();
    let mut sandbox = test_sandbox_with_state(SandboxState::Running);
    sandbox.config.resources.memory_mb = memory_mb;
    sandbox.sock_paths = SockPaths::new(dir.to_path_buf());
    std::fs::create_dir(sandbox.sock_paths.vsock_dir()).unwrap();
    sandbox.guest = guest;
    sandbox.park_fence = Some(host.try_fence_normal_operations().unwrap());
    let coordinator = sandbox.park_coordinator.clone();
    let attempt = coordinator.begin_prepare_park().unwrap();
    coordinator
        .complete_prepare_park(&attempt, PrepareParkEvidence::AgentQuiesced)
        .unwrap();
    if let Some(memory_ready) = fenced_running_memory_ready {
        sandbox.is_parked = false;
        sandbox.park_outcome = None;
        coordinator
            .mark_fenced_running(&attempt, memory_ready)
            .unwrap();
    } else {
        sandbox.is_parked = true;
        sandbox.park_outcome = park_outcome;
        coordinator.mark_parked(&attempt).unwrap();
    }
    (sandbox, peer)
}

#[tokio::test]
async fn unpark_with_observer_reports_reusable_park_stages() {
    let dir = tempfile::tempdir().unwrap();
    let (mut sandbox, mut peer) =
        make_parked_unpark_sandbox(dir.path(), 4096, Some(SandboxParkOutcome::Reusable), None)
            .await;
    let mut api = MockFirecrackerApi::with_handler(|request| async move {
        assert_eq!(request.method, "PATCH");
        assert_eq!(request.path, "/vm");
        assert!(request.body.contains("Resumed"));
        MockResponse::no_content()
    });
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();

    let mut observer = RecordingUnparkObserver::default();
    let (result, ()) = tokio::join!(
        sandbox.unpark_with_observer(&mut observer),
        acknowledge_lifecycle(
            &mut peer,
            guest_control_proto::MSG_RESUME_OPERATIONS,
            guest_control_proto::MSG_OPERATIONS_RESUMED,
        ),
    );
    result.unwrap();
    assert_eq!(api.drain_requests().len(), 1);
    let summary: Vec<_> = observer
        .stages
        .iter()
        .map(|(stage, _, success, outcome)| (*stage, *success, *outcome))
        .collect();
    assert_eq!(
        summary,
        vec![
            (SandboxUnparkStage::GuestRpcBind, true, None),
            (SandboxUnparkStage::VmmResume, true, None),
            (
                SandboxUnparkStage::BalloonDeflate,
                true,
                Some(SandboxUnparkStageOutcome::Skipped),
            ),
            (SandboxUnparkStage::GuestResume, true, None),
        ]
    );
}

#[tokio::test]
async fn unpark_with_observer_reports_balloon_deflate_stages() {
    let dir = tempfile::tempdir().unwrap();
    let (mut sandbox, mut peer) = make_parked_unpark_sandbox(dir.path(), 4096, None, None).await;
    let mut api = MockLifecycleApi::new(
        std::collections::VecDeque::new(),
        Some(Arc::new(AtomicU32::new(0))),
    );
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();

    let mut observer = RecordingUnparkObserver::default();
    let (result, ()) = tokio::join!(
        sandbox.unpark_with_observer(&mut observer),
        acknowledge_lifecycle(
            &mut peer,
            guest_control_proto::MSG_RESUME_OPERATIONS,
            guest_control_proto::MSG_OPERATIONS_RESUMED,
        ),
    );
    result.unwrap();
    assert!(patches(&api.drain_requests()).len() >= 2);
    let summary: Vec<_> = observer
        .stages
        .iter()
        .map(|(stage, _, success, outcome)| (*stage, *success, *outcome))
        .collect();
    assert_eq!(
        summary,
        vec![
            (SandboxUnparkStage::GuestRpcBind, true, None),
            (SandboxUnparkStage::VmmResume, true, None),
            (SandboxUnparkStage::BalloonDeflate, true, None),
            (SandboxUnparkStage::GuestResume, true, None),
        ]
    );
}

#[tokio::test]
async fn unpark_with_observer_reports_fenced_running_handoff() {
    let dir = tempfile::tempdir().unwrap();
    let (mut sandbox, mut peer) =
        make_parked_unpark_sandbox(dir.path(), 4096, None, Some(true)).await;
    let mut api = MockFirecrackerApi::with_handler(|request| async move {
        panic!("fenced running memory-ready handoff must not call Firecracker API: {request:?}")
    });
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();

    let mut observer = RecordingUnparkObserver::default();
    let (result, ()) = tokio::join!(
        sandbox.unpark_with_observer(&mut observer),
        acknowledge_lifecycle(
            &mut peer,
            guest_control_proto::MSG_RESUME_OPERATIONS,
            guest_control_proto::MSG_OPERATIONS_RESUMED,
        ),
    );
    result.unwrap();
    assert!(api.drain_requests().is_empty());
    let summary: Vec<_> = observer
        .stages
        .iter()
        .map(|(stage, _, success, outcome)| (*stage, *success, *outcome))
        .collect();
    assert_eq!(
        summary,
        vec![
            (SandboxUnparkStage::GuestRpcBind, true, None),
            (
                SandboxUnparkStage::VmmResume,
                true,
                Some(SandboxUnparkStageOutcome::FencedRunning),
            ),
            (
                SandboxUnparkStage::BalloonDeflate,
                true,
                Some(SandboxUnparkStageOutcome::Skipped),
            ),
            (SandboxUnparkStage::GuestResume, true, None),
        ]
    );
}

#[tokio::test]
async fn unpark_with_observer_reports_vmm_resume_failure_without_guest_resume() {
    let dir = tempfile::tempdir().unwrap();
    let (mut sandbox, _peer) =
        make_parked_unpark_sandbox(dir.path(), 4096, Some(SandboxParkOutcome::Reusable), None)
            .await;
    let mut api = MockLifecycleApi::new(std::collections::VecDeque::from(vec![500]), None);
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();

    let mut observer = RecordingUnparkObserver::default();
    let result = sandbox.unpark_with_observer(&mut observer).await;
    assert!(result.is_err());
    assert_eq!(api.drain_requests().len(), 1);
    let summary: Vec<_> = observer
        .stages
        .iter()
        .map(|(stage, _, success, outcome)| (*stage, *success, *outcome))
        .collect();
    assert_eq!(
        summary,
        vec![
            (SandboxUnparkStage::GuestRpcBind, true, None),
            (
                SandboxUnparkStage::VmmResume,
                false,
                Some(SandboxUnparkStageOutcome::Failed),
            ),
        ]
    );
}

#[tokio::test]
async fn unpark_with_observer_reports_guest_resume_failure() {
    let dir = tempfile::tempdir().unwrap();
    let (mut sandbox, peer) =
        make_parked_unpark_sandbox(dir.path(), 4096, Some(SandboxParkOutcome::Reusable), None)
            .await;
    let mut api = MockFirecrackerApi::with_handler(|_| async move { MockResponse::no_content() });
    std::os::unix::fs::symlink(api.socket_path(), sandbox.sock_paths.api_sock()).unwrap();
    // Drop peer immediately so guest resume fails with connection closed.
    drop(peer);

    let mut observer = RecordingUnparkObserver::default();
    let result = sandbox.unpark_with_observer(&mut observer).await;
    assert!(result.is_err());
    assert_eq!(api.drain_requests().len(), 1);
    let summary: Vec<_> = observer
        .stages
        .iter()
        .map(|(stage, _, success, outcome)| (*stage, *success, *outcome))
        .collect();
    assert_eq!(
        summary,
        vec![
            (SandboxUnparkStage::GuestRpcBind, true, None),
            (SandboxUnparkStage::VmmResume, true, None),
            (
                SandboxUnparkStage::BalloonDeflate,
                true,
                Some(SandboxUnparkStageOutcome::Skipped),
            ),
            (
                SandboxUnparkStage::GuestResume,
                false,
                Some(SandboxUnparkStageOutcome::Failed),
            ),
        ]
    );
}
