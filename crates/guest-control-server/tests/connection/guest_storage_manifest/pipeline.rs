use std::fs;
use std::io::Write;
use std::path::Path;
use std::time::{Duration, Instant};

use guest_contracts::agent_instructions::InstructionOperation;
use guest_contracts::storage_resources::StorageControlTimingMetadata;
use guest_control_proto::{
    ExecTermination, MSG_GUEST_AGENT_INSTRUCTIONS_RESULT, MSG_OPERATIONS_QUIESCED,
};

use super::*;

fn next_request_frame(
    seq: u32,
    after_seq: u32,
    timeout_ms: u32,
    run_id: &str,
    runtime_dir: &str,
    manifest_json: &[u8],
) -> Vec<u8> {
    let mut frame = Vec::new();
    guest_control_proto::encode_guest_storage_manifest_next_request_frame_into(
        &mut frame,
        seq,
        after_seq,
        timeout_ms,
        run_id,
        runtime_dir,
        manifest_json,
    )
    .unwrap();
    frame
}

fn send_next_request(
    stream: &mut impl Write,
    seq: u32,
    after_seq: u32,
    timeout_ms: u32,
    run_id: &str,
    runtime_dir: &str,
    manifest_json: &[u8],
) {
    stream
        .write_all(&next_request_frame(
            seq,
            after_seq,
            timeout_ms,
            run_id,
            runtime_dir,
            manifest_json,
        ))
        .unwrap();
}

fn wait_for_file(path: &Path, description: &str) {
    let deadline = Instant::now() + Duration::from_secs(3);
    while !path.exists() {
        assert!(
            Instant::now() < deadline,
            "timed out waiting for {description} ({})",
            path.display()
        );
        std::thread::sleep(Duration::from_millis(5));
    }
}

fn worker_wait_us(result: &TestResult) -> u64 {
    serde_json::from_slice::<StorageControlTimingMetadata>(&result.resources)
        .unwrap()
        .storage_control_timing
        .unwrap()
        .worker_wait_us
        .unwrap()
}

#[test]
fn pipeline_three_batches_streamed_overlap_and_immediate_handoff() {
    let dir = tempfile::tempdir().unwrap();
    let b0_started = dir.path().join("b0.started");
    let b0_release = dir.path().join("b0.release");
    let b1_started = dir.path().join("b1.started");
    let b1_release = dir.path().join("b1.release");
    let order_log = dir.path().join("order.log");
    let expected_1 = dir.path().join("batch1.expected");
    let expected_2 = dir.path().join("batch2.expected");

    let input_1 = storage_input(6); // >= 256 KiB -> streamed into sealed memfd on Linux
    let input_2 = storage_input(5); // >= 256 KiB -> streamed into sealed memfd on Linux
    fs::write(&expected_1, &input_1).unwrap();
    fs::write(&expected_2, &input_2).unwrap();

    #[cfg(target_os = "linux")]
    let expected_binary_arg = storage_files::SEALED_STDIN_ARGUMENT;
    #[cfg(not(target_os = "linux"))]
    let expected_binary_arg = storage_files::STDIN_ARGUMENT;

    let (_program_dir, program) = create_program(&format!(
        r#"
printf '%s\n' "$OKOU_RUN_ID" >> '{order_log}'
case "$OKOU_RUN_ID" in
  batch-0)
    cat >/dev/null
    touch '{b0_started}'
    while [ ! -f '{b0_release}' ]; do sleep 0.01; done
    printf 'ok-0'
    ;;
  batch-1)
    [ "$1" = '{expected_binary_arg}' ]
    cmp - '{expected_1}'
    touch '{b1_started}'
    while [ ! -f '{b1_release}' ]; do sleep 0.01; done
    printf 'ok-1'
    ;;
  batch-2)
    [ "$1" = '{expected_binary_arg}' ]
    cmp - '{expected_2}'
    printf 'ok-2'
    ;;
  *)
    exit 99
    ;;
esac
"#,
        order_log = order_log.display(),
        b0_started = b0_started.display(),
        b0_release = b0_release.display(),
        b1_started = b1_started.display(),
        b1_release = b1_release.display(),
        expected_1 = expected_1.display(),
        expected_2 = expected_2.display(),
    ));
    let (handle, mut host) = start_guest_connection_with_storage_manifest_program(program);

    send_request(&mut host, 501, 5_000, "batch-0", "/run", b"{}");
    wait_for_file(&b0_started, "batch 0 started");

    // Stream >= 256 KiB 0x2A batch 1 while batch 0 is still active, then use a
    // FIFO MSG_PING/MSG_PONG round-trip to causally guarantee batch 1 is
    // streamed into its sealed memfd and queued before checking/releasing b0.
    send_next_request(&mut host, 502, 501, 5_000, "batch-1", "/run", &input_1);
    assert_ping_pong(&mut host, 901);
    assert!(
        !b1_started.exists(),
        "batch 1 must not start before batch 0 exits"
    );

    fs::write(&b0_release, b"go").unwrap();
    let res0 = read_result(&mut host, 501);
    assert_eq!(res0.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(res0.stdout, b"ok-0");

    // Immediately admit 0x2A batch 2 on batch 0's reply while batch 1 is running.
    wait_for_file(&b1_started, "batch 1 started");
    send_next_request(&mut host, 503, 502, 5_000, "batch-2", "/run", &input_2);
    assert_ping_pong(&mut host, 902);
    fs::write(&b1_release, b"go").unwrap();

    let res1 = read_result(&mut host, 502);
    assert_eq!(res1.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(res1.stdout, b"ok-1");
    assert!(
        worker_wait_us(&res1) > 0,
        "pre-queued batch 1 must report positive guest worker_wait_us"
    );

    let res2 = read_result(&mut host, 503);
    assert_eq!(res2.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(res2.stdout, b"ok-2");
    assert!(
        worker_wait_us(&res2) > 0,
        "pre-queued batch 2 must report positive guest worker_wait_us"
    );

    assert_eq!(
        fs::read_to_string(&order_log).unwrap(),
        "batch-0\nbatch-1\nbatch-2\n"
    );
    finish_guest_connection(handle, host);
}

#[test]
fn pipeline_predecessor_failure_aborts_queued_and_fast_failed_successor_without_spawning() {
    let dir = tempfile::tempdir().unwrap();
    let b0_started = dir.path().join("b0.started");
    let b0_release = dir.path().join("b0.release");
    let never_ran = dir.path().join("never.ran");

    let (_program_dir, program) = create_program(&format!(
        r#"
cat >/dev/null
case "$OKOU_RUN_ID" in
  fail-queued)
    touch '{b0_started}'
    while [ ! -f '{b0_release}' ]; do sleep 0.01; done
    exit 9
    ;;
  fail-fast)
    exit 11
    ;;
  *)
    touch '{never_ran}'
    exit 0
    ;;
esac
"#,
        b0_started = b0_started.display(),
        b0_release = b0_release.display(),
        never_ran = never_ran.display(),
    ));
    let (handle, mut host) = start_guest_connection_with_storage_manifest_program(program);

    // 1. Queued successor aborted when active predecessor exits non-zero.
    send_request(&mut host, 511, 5_000, "fail-queued", "/run", b"{}");
    wait_for_file(&b0_started, "fail-queued started");
    send_next_request(
        &mut host,
        512,
        511,
        5_000,
        "should-not-run-1",
        "/run",
        &storage_input(5),
    );
    fs::write(&b0_release, b"go").unwrap();

    let res0 = read_result(&mut host, 511);
    assert_eq!(res0.termination, ExecTermination::Exited { exit_code: 9 });
    let err1 = read_error_response(&mut host, 512);
    assert_eq!(err1, "predecessor storage manifest failed");

    // OperationGuard for both active and aborted queued batch must be released.
    send_quiesce_operations(&mut host, 513);
    assert_eq!(read_message(&mut host).msg_type, MSG_OPERATIONS_QUIESCED);
    send_resume_operations(&mut host, 514);
    read_message(&mut host);

    // 2. Fast-failure race: predecessor already exited non-zero before 0x2A arrives.
    send_request(&mut host, 515, 5_000, "fail-fast", "/run", b"{}");
    let res_fast = read_result(&mut host, 515);
    assert_eq!(
        res_fast.termination,
        ExecTermination::Exited { exit_code: 11 }
    );
    send_next_request(
        &mut host,
        516,
        515,
        5_000,
        "should-not-run-2",
        "/run",
        b"{}",
    );
    let err_fast = read_error_response(&mut host, 516);
    assert_eq!(err_fast, "predecessor storage manifest failed");

    send_quiesce_operations(&mut host, 517);
    assert_eq!(read_message(&mut host).msg_type, MSG_OPERATIONS_QUIESCED);
    assert!(
        !never_ran.exists(),
        "aborted successor must never spawn storage helper"
    );
    finish_guest_connection(handle, host);
}

#[test]
fn pipeline_fast_completion_race_runs_next_via_last_completed() {
    let (_program_dir, program) = create_program(
        r#"
cat >/dev/null
printf '%s' "$OKOU_RUN_ID"
"#,
    );
    let (handle, mut host) = start_guest_connection_with_storage_manifest_program(program);

    send_request(&mut host, 521, 5_000, "first", "/run", b"{}");
    let res0 = read_result(&mut host, 521);
    assert_eq!(res0.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(res0.stdout, b"first");

    // Predecessor already completed before 0x2A is sent.
    send_next_request(&mut host, 522, 521, 5_000, "second", "/run", b"{}");
    let res1 = read_result(&mut host, 522);
    assert_eq!(res1.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(res1.stdout, b"second");

    // Chained fast completion works again via updated last_completed.
    send_next_request(&mut host, 523, 522, 5_000, "third", "/run", b"{}");
    let res2 = read_result(&mut host, 523);
    assert_eq!(res2.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(res2.stdout, b"third");

    finish_guest_connection(handle, host);
}

#[test]
fn pipeline_enforces_depth_one_and_rejects_invalid_or_instruction_predecessors() {
    let dir = tempfile::tempdir().unwrap();
    let started = dir.path().join("active.started");
    let release = dir.path().join("active.release");
    let (_program_dir, program) = create_program(&format!(
        r#"
cat >/dev/null
if [ "$OKOU_RUN_ID" = "hold" ]; then
  touch '{started}'
  while [ ! -f '{release}' ]; do sleep 0.01; done
fi
printf '%s' "$OKOU_RUN_ID"
"#,
        started = started.display(),
        release = release.display(),
    ));
    let (handle, mut host) = start_guest_connection_with_storage_manifest_program(program);

    // 0x2A with no prior 0x18 is rejected.
    send_next_request(&mut host, 530, 529, 1_000, "orphan", "/run", b"{}");
    assert!(read_error_response(&mut host, 530).contains("does not match"));

    // Start active 0x18 (seq 531).
    send_request(&mut host, 531, 5_000, "hold", "/run", b"{}");
    wait_for_file(&started, "active hold started");

    // Wrong after_seq while active is rejected.
    send_next_request(&mut host, 532, 999, 1_000, "wrong-pred", "/run", b"{}");
    assert!(read_error_response(&mut host, 532).contains("does not match"));

    // seq == after_seq is rejected.
    send_next_request(&mut host, 531, 531, 1_000, "same-seq", "/run", b"{}");
    assert!(read_error_response(&mut host, 531).contains("does not match"));

    // Concurrent 0x18 while active is rejected as busy.
    send_request(&mut host, 533, 1_000, "dup-primary", "/run", b"{}");
    assert!(read_error_response(&mut host, 533).contains("already active"));

    // Concurrent 0x26 while active is rejected as busy.
    let mut inst_frame = Vec::new();
    guest_control_proto::encode_guest_agent_instructions_request_frame_into(
        &mut inst_frame,
        534,
        InstructionOperation::Check,
        1_000,
        "inst",
        "/run",
        b"{}",
    )
    .unwrap();
    host.write_all(&inst_frame).unwrap();
    assert!(read_error_response(&mut host, 534).contains("already active"));

    // Queue depth 1 succeeds; a second 0x2A while queued is busy.
    send_next_request(&mut host, 535, 531, 5_000, "queued-1", "/run", b"{}");
    send_next_request(&mut host, 536, 535, 5_000, "queued-2", "/run", b"{}");
    assert!(read_error_response(&mut host, 536).contains("already active"));

    fs::write(&release, b"go").unwrap();
    assert_eq!(
        read_result(&mut host, 531).termination,
        ExecTermination::Exited { exit_code: 0 }
    );
    assert_eq!(
        read_result(&mut host, 535).termination,
        ExecTermination::Exited { exit_code: 0 }
    );

    // 0x26 cannot serve as a 0x2A predecessor (neither while completed nor active).
    let mut inst_ok = Vec::new();
    guest_control_proto::encode_guest_agent_instructions_request_frame_into(
        &mut inst_ok,
        537,
        InstructionOperation::Check,
        5_000,
        "inst-ok",
        "/run",
        b"{}",
    )
    .unwrap();
    host.write_all(&inst_ok).unwrap();
    let inst_reply = read_message(&mut host);
    assert_eq!(inst_reply.msg_type, MSG_GUEST_AGENT_INSTRUCTIONS_RESULT);
    assert_eq!(inst_reply.seq, 537);

    send_next_request(&mut host, 538, 537, 1_000, "after-inst", "/run", b"{}");
    assert!(read_error_response(&mut host, 538).contains("does not match"));

    finish_guest_connection(handle, host);
}

#[test]
fn pipeline_quiesce_counts_active_plus_queued_and_fences_next() {
    let dir = tempfile::tempdir().unwrap();
    let started = dir.path().join("q.started");
    let release = dir.path().join("q.release");
    let (_program_dir, program) = create_program(&format!(
        r#"
cat >/dev/null
if [ "$OKOU_RUN_ID" = "q-active" ]; then
  touch '{started}'
  while [ ! -f '{release}' ]; do sleep 0.01; done
fi
printf '%s' "$OKOU_RUN_ID"
"#,
        started = started.display(),
        release = release.display(),
    ));
    let (handle, mut host) = start_guest_connection_with_storage_manifest_program(program);

    send_request(&mut host, 541, 5_000, "q-active", "/run", b"{}");
    wait_for_file(&started, "q-active started");
    send_next_request(&mut host, 542, 541, 5_000, "q-queued", "/run", b"{}");

    // Quiesce sees pending == 2 (active + queued) and latches quiescing fence.
    send_quiesce_operations(&mut host, 543);
    assert_eq!(
        read_error_response(&mut host, 543),
        "guest operations still pending: 2"
    );

    // New 0x2A is fenced while quiescing.
    send_next_request(&mut host, 544, 542, 1_000, "q-fenced", "/run", b"{}");
    assert!(read_error_response(&mut host, 544).contains("operations are quiescing"));

    // Release active; both already-admitted batches finish cleanly.
    fs::write(&release, b"go").unwrap();
    assert_eq!(read_result(&mut host, 541).stdout, b"q-active");
    assert_eq!(read_result(&mut host, 542).stdout, b"q-queued");

    // Retrying quiesce now reaches MSG_OPERATIONS_QUIESCED.
    send_quiesce_operations(&mut host, 545);
    assert_eq!(read_message(&mut host).msg_type, MSG_OPERATIONS_QUIESCED);
    finish_guest_connection(handle, host);
}

#[test]
fn pipeline_connection_close_reaps_active_child_and_drops_queued_without_running() {
    let dir = tempfile::tempdir().unwrap();
    let pid_path = unique_pid_path("storage-manifest-pipeline-close");
    let mut process_guard = ProcessGroupFileGuard::new(pid_path.as_str());
    let queued_marker = dir.path().join("queued.ran");
    let (_program_dir, program) = create_program(&format!(
        r#"
if [ "$OKOU_RUN_ID" = "active-close" ]; then
  cat >/dev/null
  sleep 60 & printf '%s' "$$" > '{pid_path}'
  wait
else
  touch '{queued_marker}'
fi
"#,
        pid_path = pid_path.as_str(),
        queued_marker = queued_marker.display(),
    ));
    let (handle, mut host) = start_guest_connection_with_storage_manifest_program(program);

    send_request(&mut host, 551, 60_000, "active-close", "/run", b"{}");
    let pid = process_guard.read_pid();
    send_next_request(
        &mut host,
        552,
        551,
        5_000,
        "queued-drop",
        "/run",
        &storage_input(5),
    );
    // Give dispatcher time to enqueue the streamed 0x2A before closing.
    send_quiesce_operations(&mut host, 553);
    assert_eq!(
        read_error_response(&mut host, 553),
        "guest operations still pending: 2"
    );

    drop(host);
    join_guest_connection(handle);
    wait_for_pid_exit(pid, "pipelined storage manifest connection close");
    process_guard.disarm();
    assert!(
        !queued_marker.exists(),
        "queued batch must be dropped without spawning on connection close"
    );
}

fn concurrent_request_frame(
    seq: u32,
    after_seq: u32,
    timeout_ms: u32,
    run_id: &str,
    runtime_dir: &str,
    manifest_json: &[u8],
) -> Vec<u8> {
    let mut frame = Vec::new();
    guest_control_proto::encode_guest_storage_manifest_concurrent_request_frame_into(
        &mut frame,
        seq,
        after_seq,
        timeout_ms,
        run_id,
        runtime_dir,
        manifest_json,
    )
    .unwrap();
    frame
}

fn send_concurrent_request(
    stream: &mut impl Write,
    seq: u32,
    after_seq: u32,
    timeout_ms: u32,
    run_id: &str,
    runtime_dir: &str,
    manifest_json: &[u8],
) {
    stream
        .write_all(&concurrent_request_frame(
            seq,
            after_seq,
            timeout_ms,
            run_id,
            runtime_dir,
            manifest_json,
        ))
        .unwrap();
}

fn manifest_json_for_mounts(mounts: &[&str], cleanup_paths: &[&str]) -> Vec<u8> {
    let storage_mounts: Vec<_> = mounts
        .iter()
        .enumerate()
        .map(|(idx, mount)| {
            serde_json::json!({
                "mountPath": mount,
                "archiveUrl": format!("https://example.invalid/storage-{idx}.tar.gz"),
                "name": format!("storage-{idx}"),
            })
        })
        .collect();
    serde_json::to_vec(&serde_json::json!({
        "storageMounts": storage_mounts,
        "cleanupPaths": cleanup_paths,
    }))
    .unwrap()
}

fn decoded_storage_input_for_mount(mount: &str, file_count: u8) -> Vec<u8> {
    let manifest = manifest_json_for_mounts(&[mount], &[]);
    if file_count == 0 {
        let files = [StorageFile {
            path: "hello.txt".into(),
            mode: 0o644,
            mtime: 1,
            content: b"ok".to_vec(),
        }];
        storage_files::encode_input(&manifest, &[(mount, &files)]).unwrap()
    } else {
        storage_files::encode_input(&manifest, &[(mount, &storage_input_files(file_count))])
            .unwrap()
    }
}

#[cfg(target_os = "linux")]
#[test]
fn concurrent_0x2b_overlaps_disjoint_batches_and_handles_both_completion_orders() {
    let dir = tempfile::tempdir().unwrap();
    let mount_a = dir.path().join("mount-a");
    let mount_b = dir.path().join("mount-b");
    fs::create_dir_all(&mount_a).unwrap();
    fs::create_dir_all(&mount_b).unwrap();
    let mount_a_str = mount_a.to_str().unwrap();
    let mount_b_str = mount_b.to_str().unwrap();

    // Order A: follow-up (0x2B, >= 256 KiB sealed-memfd) finishes while primary (0x18) is held.
    // Order B: primary (0x18) finishes while follow-up (0x2B) is held.
    let a0_started = dir.path().join("a0.started");
    let a0_release = dir.path().join("a0.release");
    let a1_started = dir.path().join("a1.started");
    let b0_started = dir.path().join("b0.started");
    let b1_started = dir.path().join("b1.started");
    let b1_release = dir.path().join("b1.release");
    let expected_a1 = dir.path().join("a1.expected");

    let primary_manifest = manifest_json_for_mounts(&[mount_a_str], &[]);
    // Exercise the 256 KiB..1 MiB sealed-memfd streaming band on a concurrent 0x2B follow-up.
    let streamed_followup = decoded_storage_input_for_mount(mount_b_str, 2);
    assert!((256 * 1024..1024 * 1024).contains(&streamed_followup.len()));
    let small_followup = decoded_storage_input_for_mount(mount_b_str, 0);
    fs::write(&expected_a1, &streamed_followup).unwrap();

    let (_program_dir, program) = create_program(&format!(
        r#"
case "$OKOU_RUN_ID" in
  conc-a0)
    cat >/dev/null
    touch '{a0_started}'
    while [ ! -f '{a0_release}' ]; do sleep 0.01; done
    ;;
  conc-a1)
    [ "$1" = '{sealed_arg}' ]
    [ -f /proc/self/fd/0 ]
    [ "$(stat -Lc %s /proc/self/fd/0)" -gt '{expected_a1_len}' ]
    cmp - '{expected_a1}'
    touch '{a1_started}'
    ;;
  conc-b0)
    cat >/dev/null
    touch '{b0_started}'
    while [ ! -f '{b1_started}' ]; do sleep 0.01; done
    ;;
  conc-b1)
    cat >/dev/null
    touch '{b1_started}'
    while [ ! -f '{b1_release}' ]; do sleep 0.01; done
    ;;
esac
printf '%s' "$OKOU_RUN_ID"
"#,
        a0_started = a0_started.display(),
        a0_release = a0_release.display(),
        a1_started = a1_started.display(),
        b0_started = b0_started.display(),
        b1_started = b1_started.display(),
        b1_release = b1_release.display(),
        expected_a1 = expected_a1.display(),
        expected_a1_len = streamed_followup.len(),
        sealed_arg = storage_files::SEALED_STDIN_ARGUMENT,
    ));
    let (handle, mut host) = start_guest_connection_with_storage_manifest_program(program);

    // Order A: b1 completes before b0 releases.
    send_request(&mut host, 601, 5_000, "conc-a0", "/run", &primary_manifest);
    wait_for_file(&a0_started, "conc-a0 started");

    send_concurrent_request(
        &mut host,
        602,
        601,
        5_000,
        "conc-a1",
        "/run",
        &streamed_followup,
    );
    // conc-a1 must start and finish while conc-a0 is still held.
    wait_for_file(&a1_started, "conc-a1 started concurrently with conc-a0");
    let res_a1 = read_result(&mut host, 602);
    assert_eq!(res_a1.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(res_a1.stdout, b"conc-a1");

    // While conc-a0 is still running (even after conc-a1 finished), a 3rd request is Busy.
    send_request(
        &mut host,
        603,
        1_000,
        "busy-half",
        "/run",
        &primary_manifest,
    );
    assert!(read_error_response(&mut host, 603).contains("already active"));
    send_concurrent_request(
        &mut host,
        604,
        601,
        1_000,
        "busy-half-2b",
        "/run",
        &small_followup,
    );
    assert!(read_error_response(&mut host, 604).contains("already active"));

    fs::write(&a0_release, b"go").unwrap();
    let res_a0 = read_result(&mut host, 601);
    assert_eq!(res_a0.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(res_a0.stdout, b"conc-a0");

    // Order B: b0 finishes while b1 is still held.
    send_request(&mut host, 611, 5_000, "conc-b0", "/run", &primary_manifest);
    wait_for_file(&b0_started, "conc-b0 started");
    send_concurrent_request(
        &mut host,
        612,
        611,
        5_000,
        "conc-b1",
        "/run",
        &small_followup,
    );
    // conc-b0 only exits after conc-b1 touches b1.started, proving real overlap.
    let res_b0 = read_result(&mut host, 611);
    assert_eq!(res_b0.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(res_b0.stdout, b"conc-b0");

    // While conc-b1 is still held (after conc-b0 finished), a 3rd request is Busy.
    send_request(&mut host, 613, 1_000, "busy-b1", "/run", &primary_manifest);
    assert!(read_error_response(&mut host, 613).contains("already active"));

    fs::write(&b1_release, b"go").unwrap();
    let res_b1 = read_result(&mut host, 612);
    assert_eq!(res_b1.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(res_b1.stdout, b"conc-b1");

    send_quiesce_operations(&mut host, 614);
    assert_eq!(read_message(&mut host).msg_type, MSG_OPERATIONS_QUIESCED);
    finish_guest_connection(handle, host);
}

#[cfg(target_os = "linux")]
#[test]
fn concurrent_0x2b_falls_back_to_serial_on_symlink_overlap_or_cleanup() {
    use std::os::unix::fs::symlink;

    let dir = tempfile::tempdir().unwrap();
    let mount_a = dir.path().join("mount-a");
    let mount_b = dir.path().join("mount-b");
    let link_b = dir.path().join("link-b");
    fs::create_dir_all(&mount_a).unwrap();
    fs::create_dir_all(&mount_b).unwrap();
    symlink(&mount_b, &link_b).unwrap();

    let mount_a_str = mount_a.to_str().unwrap();
    let mount_b_str = mount_b.to_str().unwrap();
    let link_b_str = link_b.to_str().unwrap();

    let order_log = dir.path().join("order.log");
    let p_started = dir.path().join("p.started");
    let p_release = dir.path().join("p.release");
    let f_started = dir.path().join("f.started");

    let (_program_dir, program) = create_program(&format!(
        r#"
cat >/dev/null
printf 'start:%s\n' "$OKOU_RUN_ID" >> '{order_log}'
case "$OKOU_RUN_ID" in
  primary-fail)
    touch '{p_started}'
    while [ ! -f '{p_release}' ]; do sleep 0.01; done
    printf 'end:%s\n' "$OKOU_RUN_ID" >> '{order_log}'
    exit 7
    ;;
  primary-*)
    touch '{p_started}'
    while [ ! -f '{p_release}' ]; do sleep 0.01; done
    ;;
  followup-*)
    touch '{f_started}'
    ;;
esac
printf 'end:%s\n' "$OKOU_RUN_ID" >> '{order_log}'
printf '%s' "$OKOU_RUN_ID"
"#,
        order_log = order_log.display(),
        p_started = p_started.display(),
        p_release = p_release.display(),
        f_started = f_started.display(),
    ));
    let (handle, mut host) = start_guest_connection_with_storage_manifest_program(program);

    let cases: [(&str, Vec<u8>, Vec<u8>); 3] = [
        // 1. Symlinked follow-up target falls back to serial.
        (
            "symlink",
            manifest_json_for_mounts(&[mount_a_str], &[]),
            decoded_storage_input_for_mount(link_b_str, 0),
        ),
        // 2. Logical overlap (same mount path) falls back to serial.
        (
            "overlap",
            manifest_json_for_mounts(&[mount_a_str], &[]),
            decoded_storage_input_for_mount(mount_a_str, 0),
        ),
        // 3. Primary with cleanupPaths falls back to serial.
        (
            "cleanup",
            manifest_json_for_mounts(&[mount_a_str], &[mount_b_str]),
            decoded_storage_input_for_mount(mount_b_str, 0),
        ),
    ];

    for (idx, (label, primary_input, followup_input)) in cases.iter().enumerate() {
        let _ = fs::remove_file(&p_started);
        let _ = fs::remove_file(&p_release);
        let _ = fs::remove_file(&f_started);
        let _ = fs::remove_file(&order_log);

        let seq_p = 620 + (idx as u32) * 10;
        let seq_f = seq_p + 1;
        let p_id = format!("primary-{label}");
        let f_id = format!("followup-{label}");

        send_request(&mut host, seq_p, 5_000, &p_id, "/run", primary_input);
        wait_for_file(&p_started, &format!("{label} primary started"));
        send_concurrent_request(
            &mut host,
            seq_f,
            seq_p,
            5_000,
            &f_id,
            "/run",
            followup_input,
        );

        // FIFO MSG_PING/MSG_PONG guarantees the connection reader has processed
        // the 0x2B request and placed it into the serial queue without starting it.
        assert_ping_pong(&mut host, seq_p + 2);
        assert!(
            !f_started.exists(),
            "case {label}: unsafe 0x2B must fall back to serial queuing behind primary"
        );

        fs::write(&p_release, b"go").unwrap();
        let res_p = read_result(&mut host, seq_p);
        let res_f = read_result(&mut host, seq_f);
        assert_eq!(res_p.termination, ExecTermination::Exited { exit_code: 0 });
        assert_eq!(res_f.termination, ExecTermination::Exited { exit_code: 0 });
        assert!(
            worker_wait_us(&res_f) > 0,
            "case {label}: serial fallback should report positive guest worker_wait_us"
        );
        let log = fs::read_to_string(&order_log).unwrap();
        assert_eq!(
            log,
            format!("start:{p_id}\nend:{p_id}\nstart:{f_id}\nend:{f_id}\n"),
            "case {label}: execution must remain strictly serialized"
        );
    }

    // 4. Primary failure aborts a serially-queued unsafe 0x2B without spawning it.
    let _ = fs::remove_file(&p_started);
    let _ = fs::remove_file(&p_release);
    let _ = fs::remove_file(&f_started);
    let _ = fs::remove_file(&order_log);
    let overlap_primary = manifest_json_for_mounts(&[mount_a_str], &[]);
    let overlap_followup = decoded_storage_input_for_mount(mount_a_str, 0);
    send_request(
        &mut host,
        650,
        5_000,
        "primary-fail",
        "/run",
        &overlap_primary,
    );
    wait_for_file(&p_started, "primary-fail started");
    send_concurrent_request(
        &mut host,
        651,
        650,
        5_000,
        "followup-overlap-abort",
        "/run",
        &overlap_followup,
    );
    assert_ping_pong(&mut host, 652);
    assert!(
        !f_started.exists(),
        "overlapping 0x2B must remain queued behind failing primary"
    );
    fs::write(&p_release, b"go").unwrap();
    let res_fail = read_result(&mut host, 650);
    assert_eq!(
        res_fail.termination,
        ExecTermination::Exited { exit_code: 7 }
    );
    assert!(read_error_response(&mut host, 651).contains("predecessor"));
    assert!(
        !f_started.exists(),
        "aborted serial-fallback 0x2B must never spawn"
    );
    assert_eq!(
        fs::read_to_string(&order_log).unwrap(),
        "start:primary-fail\nend:primary-fail\n"
    );

    finish_guest_connection(handle, host);
}

#[cfg(target_os = "linux")]
#[test]
fn concurrent_0x2b_fast_complete_fast_fail_primary_failure_quiesce_and_disconnect() {
    let dir = tempfile::tempdir().unwrap();
    let mount_a = dir.path().join("mount-a");
    let mount_b = dir.path().join("mount-b");
    fs::create_dir_all(&mount_a).unwrap();
    fs::create_dir_all(&mount_b).unwrap();
    let mount_a_str = mount_a.to_str().unwrap();
    let mount_b_str = mount_b.to_str().unwrap();
    let primary_manifest = manifest_json_for_mounts(&[mount_a_str], &[]);
    let followup_input = decoded_storage_input_for_mount(mount_b_str, 0);

    // Part 1: Fast-complete, fast-fail, primary failure while concurrent running, and quiesce count == 2.
    {
        let p_started = dir.path().join("pf.started");
        let f_started = dir.path().join("ff.started");
        let f_release = dir.path().join("ff.release");
        let q_a_started = dir.path().join("qa.started");
        let q_b_started = dir.path().join("qb.started");
        let q_release = dir.path().join("q.release");
        let (_program_dir, program) = create_program(&format!(
            r#"
cat >/dev/null
case "$OKOU_RUN_ID" in
  fast-ok-0|fast-ok-1) ;;
  fast-fail-0) exit 4 ;;
  fail-while-conc-0)
    touch '{p_started}'
    while [ ! -f '{f_started}' ]; do sleep 0.01; done
    exit 9
    ;;
  fail-while-conc-1)
    touch '{f_started}'
    while [ ! -f '{f_release}' ]; do sleep 0.01; done
    ;;
  quiesce-0)
    touch '{q_a_started}'
    while [ ! -f '{q_release}' ]; do sleep 0.01; done
    ;;
  quiesce-1)
    touch '{q_b_started}'
    while [ ! -f '{q_release}' ]; do sleep 0.01; done
    ;;
esac
printf '%s' "$OKOU_RUN_ID"
"#,
            p_started = p_started.display(),
            f_started = f_started.display(),
            f_release = f_release.display(),
            q_a_started = q_a_started.display(),
            q_b_started = q_b_started.display(),
            q_release = q_release.display(),
        ));
        let (handle, mut host) = start_guest_connection_with_storage_manifest_program(program);

        // 1a. Fast-complete: primary exits 0 before 0x2B arrives -> 0x2B starts normally.
        send_request(
            &mut host,
            651,
            5_000,
            "fast-ok-0",
            "/run",
            &primary_manifest,
        );
        assert_eq!(
            read_result(&mut host, 651).termination,
            ExecTermination::Exited { exit_code: 0 }
        );
        send_concurrent_request(
            &mut host,
            652,
            651,
            5_000,
            "fast-ok-1",
            "/run",
            &followup_input,
        );
        let res = read_result(&mut host, 652);
        assert_eq!(res.termination, ExecTermination::Exited { exit_code: 0 });
        assert_eq!(res.stdout, b"fast-ok-1");

        // 1b. Fast-fail: primary exits non-zero before 0x2B arrives -> immediate MSG_ERROR.
        send_request(
            &mut host,
            653,
            5_000,
            "fast-fail-0",
            "/run",
            &primary_manifest,
        );
        assert_eq!(
            read_result(&mut host, 653).termination,
            ExecTermination::Exited { exit_code: 4 }
        );
        send_concurrent_request(
            &mut host,
            654,
            653,
            5_000,
            "fast-fail-1",
            "/run",
            &followup_input,
        );
        assert!(read_error_response(&mut host, 654).contains("predecessor"));

        // 1c. Primary exits non-zero while 0x2B is already running -> both emit terminal frames.
        send_request(
            &mut host,
            655,
            5_000,
            "fail-while-conc-0",
            "/run",
            &primary_manifest,
        );
        wait_for_file(&p_started, "fail-while-conc-0 started");
        send_concurrent_request(
            &mut host,
            656,
            655,
            5_000,
            "fail-while-conc-1",
            "/run",
            &followup_input,
        );
        // Primary waits until follow-up starts, then exits 9 while follow-up is still held.
        assert_eq!(
            read_result(&mut host, 655).termination,
            ExecTermination::Exited { exit_code: 9 }
        );
        fs::write(&f_release, b"go").unwrap();
        let res_conc = read_result(&mut host, 656);
        assert_eq!(
            res_conc.termination,
            ExecTermination::Exited { exit_code: 0 }
        );
        assert_eq!(res_conc.stdout, b"fail-while-conc-1");

        // 1d. Quiesce sees pending == 2 when both helpers are active, then succeeds after both finish.
        send_request(
            &mut host,
            661,
            5_000,
            "quiesce-0",
            "/run",
            &primary_manifest,
        );
        wait_for_file(&q_a_started, "quiesce-0 started");
        send_concurrent_request(
            &mut host,
            662,
            661,
            5_000,
            "quiesce-1",
            "/run",
            &followup_input,
        );
        wait_for_file(&q_b_started, "quiesce-1 started");

        // A 3rd pipelined request while both concurrent slots are active is rejected as Busy.
        send_concurrent_request(
            &mut host,
            663,
            662,
            1_000,
            "busy-3rd",
            "/run",
            &followup_input,
        );
        assert!(read_error_response(&mut host, 663).contains("already active"));

        send_quiesce_operations(&mut host, 664);
        assert_eq!(
            read_error_response(&mut host, 664),
            "guest operations still pending: 2"
        );
        // New 0x2B is fenced while quiescing.
        send_concurrent_request(
            &mut host,
            665,
            662,
            1_000,
            "quiesce-fenced",
            "/run",
            &followup_input,
        );
        assert_eq!(
            read_error_response(&mut host, 665),
            "guest operations are quiescing"
        );

        fs::write(&q_release, b"go").unwrap();
        let m1 = read_message(&mut host);
        let m2 = read_message(&mut host);
        assert_eq!(m1.msg_type, MSG_GUEST_STORAGE_MANIFEST_RESULT);
        assert_eq!(m2.msg_type, MSG_GUEST_STORAGE_MANIFEST_RESULT);
        let mut seqs = [m1.seq, m2.seq];
        seqs.sort_unstable();
        assert_eq!(seqs, [661, 662]);

        send_quiesce_operations(&mut host, 666);
        assert_eq!(read_message(&mut host).msg_type, MSG_OPERATIONS_QUIESCED);
        finish_guest_connection(handle, host);
    }

    // Part 2: Connection close while both helpers are running kills and reaps BOTH process groups.
    {
        let pid_a_path = unique_pid_path("storage-manifest-conc-close-a");
        let pid_b_path = unique_pid_path("storage-manifest-conc-close-b");
        let mut guard_a = ProcessGroupFileGuard::new(pid_a_path.as_str());
        let mut guard_b = ProcessGroupFileGuard::new(pid_b_path.as_str());
        let (_program_dir, program) = create_program(&format!(
            r#"
cat >/dev/null
if [ "$OKOU_RUN_ID" = "close-a" ]; then
  sleep 60 & printf '%s' "$$" > '{pid_a}'
  wait
else
  sleep 60 & printf '%s' "$$" > '{pid_b}'
  wait
fi
"#,
            pid_a = pid_a_path.as_str(),
            pid_b = pid_b_path.as_str(),
        ));
        let (handle, mut host) = start_guest_connection_with_storage_manifest_program(program);

        send_request(&mut host, 671, 60_000, "close-a", "/run", &primary_manifest);
        let pid_a = guard_a.read_pid();
        send_concurrent_request(
            &mut host,
            672,
            671,
            60_000,
            "close-b",
            "/run",
            &followup_input,
        );
        let pid_b = guard_b.read_pid();

        drop(host);
        join_guest_connection(handle);
        wait_for_pid_exit(pid_a, "concurrent storage primary connection close");
        wait_for_pid_exit(pid_b, "concurrent storage followup connection close");
        guard_a.disarm();
        guard_b.disarm();
    }
}
