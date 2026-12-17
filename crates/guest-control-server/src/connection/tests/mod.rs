use super::*;
use guest_control_proto::{MSG_PING, MSG_SHUTDOWN};

#[test]
fn retry_closed_failure_returns_connection_reset_when_exhausted() {
    let result = retry_or_fail(ReconnectFailure::Closed, MAX_RECONNECT_ATTEMPTS);

    assert!(result.is_err());
    if let Err(error) = result {
        assert_eq!(error.kind(), io::ErrorKind::ConnectionReset);
        assert_eq!(error.to_string(), "Max reconnect attempts reached");
    }
}

#[test]
fn retry_error_failure_returns_original_error_when_exhausted() {
    let result = retry_or_fail(
        ReconnectFailure::Error(io::Error::new(
            io::ErrorKind::TimedOut,
            "connection timed out",
        )),
        MAX_RECONNECT_ATTEMPTS,
    );

    assert!(result.is_err());
    if let Err(error) = result {
        assert_eq!(error.kind(), io::ErrorKind::TimedOut);
        assert_eq!(error.to_string(), "connection timed out");
    }
}

#[test]
fn connection_stability_requires_duration_or_real_work() {
    assert!(!connection_is_stable(
        STABLE_CONNECTION_MIN_DURATION - Duration::from_millis(1),
        false
    ));
    assert!(connection_is_stable(STABLE_CONNECTION_MIN_DURATION, false));
    assert!(connection_is_stable(Duration::ZERO, true));
}

#[test]
fn liveness_and_shutdown_messages_do_not_count_as_real_host_work() {
    assert!(!is_real_host_work_message(MSG_PING));
    assert!(!is_real_host_work_message(MSG_SHUTDOWN));
}

#[test]
fn operation_messages_count_as_real_host_work() {
    for msg_type in [
        MSG_EXEC_START,
        MSG_EXEC_CANCEL,
        MSG_EXEC_CONTROL,
        MSG_WRITE_FILE,
        MSG_WRITE_FILES,
        MSG_WRITE_PRIVATE_FILES,
        MSG_GUEST_DNS_READINESS,
        MSG_GUEST_STORAGE_MANIFEST,
        MSG_GUEST_STORAGE_MANIFEST_NEXT,
        MSG_GUEST_STORAGE_MANIFEST_CONCURRENT,
        guest_control_proto::MSG_GUEST_AGENT_INSTRUCTIONS,
        MSG_QUIESCE_OPERATIONS,
        MSG_RESUME_OPERATIONS,
    ] {
        assert!(is_real_host_work_message(msg_type));
    }
}

#[test]
fn stable_connection_resets_reconnect_attempt_streak_before_counting_failure() {
    assert_eq!(next_reconnect_attempts(20, true), 1);
}

#[test]
fn unstable_connection_continues_reconnect_attempt_streak() {
    assert_eq!(next_reconnect_attempts(20, false), 21);
}

#[cfg(target_os = "linux")]
#[test]
fn should_prewarm_storage_apply_only_for_production_containment_and_program() {
    assert!(should_prewarm_storage_apply(
        ProcessContainmentMode::BuildConfigured,
        &GuestStorageManifestProgram::production(),
    ));
    assert!(!should_prewarm_storage_apply(
        ProcessContainmentMode::TestNoop,
        &GuestStorageManifestProgram::production(),
    ));
    assert!(!should_prewarm_storage_apply(
        ProcessContainmentMode::BuildConfigured,
        &GuestStorageManifestProgram::for_test(std::path::PathBuf::from("/tmp/test-helper")),
    ));
}

#[cfg(target_os = "linux")]
#[test]
fn prewarm_binary_page_cache_reads_multi_chunk_and_empty_files_and_reports_missing() {
    let dir = tempfile::tempdir().unwrap();
    let multi_chunk = dir.path().join("helper-bin");
    let expected_len = READ_BUFFER_SIZE * 2 + 137;
    std::fs::write(&multi_chunk, vec![0x5Au8; expected_len]).unwrap();
    assert_eq!(
        prewarm_binary_page_cache(&multi_chunk).unwrap(),
        expected_len as u64
    );

    let empty = dir.path().join("empty");
    std::fs::write(&empty, b"").unwrap();
    assert_eq!(prewarm_binary_page_cache(&empty).unwrap(), 0);

    let missing = dir.path().join("missing");
    let err = prewarm_binary_page_cache(&missing).unwrap_err();
    assert_eq!(err.kind(), io::ErrorKind::NotFound);
}
