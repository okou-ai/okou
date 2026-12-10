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

    let input_1 = storage_input(6); // >= 1 MiB -> streamed into sealed memfd on Linux
    let input_2 = storage_input(5); // >= 1 MiB -> streamed into sealed memfd on Linux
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

    // Stream >= 1 MiB 0x2A batch 1 while batch 0 is still active, then use a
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
