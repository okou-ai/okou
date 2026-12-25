mod attribution;

use std::sync::Arc;

use guest_control_client::test_support::ConnectionScope;
use guest_control_proto::{
    GuestDnsReadinessTermination, MSG_GUEST_DNS_READINESS, MSG_GUEST_DNS_READINESS_RESULT,
    RawMessage,
};
use tokio::io::AsyncWriteExt;
use tokio::net::UnixStream;

use super::*;
use crate::guest_control_test_support::{
    GuestFrameTimeouts, mock_vsock_handshake, read_vsock_message_with_timeouts,
};

#[derive(Default)]
struct RecordingObserver {
    attempts: Vec<SandboxDnsReadinessAttempt>,
}

impl SandboxStartObserver for RecordingObserver {
    fn record_stage(&mut self, _: sandbox::SandboxStartStage, _: Duration, _: bool) {
        panic!("attempt observations must not synthesize a parent stage");
    }

    fn record_dns_readiness_attempt(&mut self, attempt: SandboxDnsReadinessAttempt) {
        self.attempts.push(attempt);
    }
}

const TEST_POLICY: ReadinessPolicy = ReadinessPolicy {
    total_timeout: Duration::from_secs(1),
    attempt_timeout: Duration::from_millis(250),
    max_attempts: 3,
};

const FRAME_TIMEOUTS: GuestFrameTimeouts = GuestFrameTimeouts {
    header: Some(Duration::from_secs(1)),
    body: None,
};

async fn read_message(stream: &mut UnixStream) -> RawMessage {
    read_vsock_message_with_timeouts(stream, FRAME_TIMEOUTS)
        .await
        .expect("read DNS readiness request")
}

async fn setup_host_and_guest() -> (Arc<GuestControlClient>, UnixStream) {
    const SANDBOX_ID: &str = "guest-dns-readiness";
    let temp_dir = tempfile::tempdir().unwrap();
    let vsock_path = temp_dir
        .path()
        .join(SANDBOX_ID)
        .to_string_lossy()
        .into_owned();
    let scope = ConnectionScope::new(SANDBOX_ID.to_string(), Ok).unwrap();
    let host_scope = scope.clone();
    let wait_path = vsock_path.clone();
    let host_task = tokio::spawn(async move {
        host_scope
            .scope(GuestControlClient::wait_for_connection_for_sandbox(
                &wait_path,
                Duration::from_secs(1),
                SANDBOX_ID,
            ))
            .await
            .unwrap()
    });
    tokio::time::timeout(Duration::from_secs(1), scope.wait_for_listener())
        .await
        .expect("timed out waiting for mock guest listener bind");
    let listener_path = format!("{vsock_path}_{}", guest_control_proto::VSOCK_PORT);
    let mut guest = UnixStream::connect(&listener_path)
        .await
        .expect("connect mock guest");
    mock_vsock_handshake(&mut guest, FRAME_TIMEOUTS).await;
    (Arc::new(host_task.await.unwrap()), guest)
}

fn assert_readiness_request(message: &RawMessage) {
    assert_eq!(message.msg_type, MSG_GUEST_DNS_READINESS);
    let request =
        guest_control_proto::decode_guest_dns_readiness_request(&message.payload).unwrap();
    assert_eq!(request.timeout_ms, PROCESS_TIMEOUT_MS);
    assert_eq!(request.hostname, DNS_READINESS_HOSTNAME);
}

async fn send_result(
    guest: &mut UnixStream,
    request: &RawMessage,
    termination: GuestDnsReadinessTermination,
    answer: &[u8],
    output_truncated: bool,
) {
    let payload = guest_control_proto::encode_guest_dns_readiness_result(
        termination,
        1,
        answer,
        output_truncated,
        "",
    )
    .unwrap();
    guest
        .write_all(
            &guest_control_proto::encode(MSG_GUEST_DNS_READINESS_RESULT, request.seq, &payload)
                .unwrap(),
        )
        .await
        .unwrap();
}

#[tokio::test]
async fn guest_dns_readiness_uses_fixed_guest_resolver_request() {
    let (host, mut guest) = setup_host_and_guest().await;
    let task = tokio::spawn(async move {
        wait_for_guest_dns_readiness_with_policy(
            &host,
            TEST_POLICY,
            &mut RecordingObserver::default(),
        )
        .await
    });
    let request = read_message(&mut guest).await;
    assert_readiness_request(&request);
    send_result(
        &mut guest,
        &request,
        GuestDnsReadinessTermination::Exited { exit_code: 0 },
        b"192.0.2.1 STREAM vm0-readiness.invalid\n",
        false,
    )
    .await;

    task.await.unwrap().unwrap();
}

#[tokio::test]
async fn guest_dns_readiness_recovers_after_transient_failure() {
    let (host, mut guest) = setup_host_and_guest().await;
    let task = tokio::spawn(async move {
        wait_for_guest_dns_readiness_with_policy(
            &host,
            TEST_POLICY,
            &mut RecordingObserver::default(),
        )
        .await
    });
    let first = read_message(&mut guest).await;
    send_result(
        &mut guest,
        &first,
        GuestDnsReadinessTermination::Exited { exit_code: 2 },
        b"",
        false,
    )
    .await;
    let second = read_message(&mut guest).await;
    send_result(
        &mut guest,
        &second,
        GuestDnsReadinessTermination::Exited { exit_code: 0 },
        b"192.0.2.1 DGRAM vm0-readiness.invalid\n",
        false,
    )
    .await;

    task.await.unwrap().unwrap();
}

#[tokio::test]
async fn guest_dns_readiness_retries_late_guest_process_timeout() {
    let (host, mut guest) = setup_host_and_guest().await;
    let task = tokio::spawn(async move {
        wait_for_guest_dns_readiness_with_policy(
            &host,
            PRODUCTION_POLICY,
            &mut RecordingObserver::default(),
        )
        .await
    });
    let first = read_message(&mut guest).await;

    tokio::time::pause();
    tokio::time::advance(Duration::from_millis(1_600)).await;
    send_result(
        &mut guest,
        &first,
        GuestDnsReadinessTermination::TimedOut,
        b"",
        false,
    )
    .await;

    let second = read_message(&mut guest).await;
    send_result(
        &mut guest,
        &second,
        GuestDnsReadinessTermination::Exited { exit_code: 0 },
        b"192.0.2.1 STREAM vm0-readiness.invalid\n",
        false,
    )
    .await;

    task.await.unwrap().unwrap();
}

#[tokio::test]
async fn guest_dns_readiness_does_not_start_shortened_retry() {
    let (host, mut guest) = setup_host_and_guest().await;
    let policy = ReadinessPolicy {
        total_timeout: Duration::from_millis(500),
        attempt_timeout: Duration::from_millis(300),
        max_attempts: 3,
    };
    let task = tokio::spawn(async move {
        wait_for_guest_dns_readiness_with_policy(&host, policy, &mut RecordingObserver::default())
            .await
    });
    let first = read_message(&mut guest).await;

    tokio::time::pause();
    tokio::time::advance(Duration::from_millis(250)).await;
    send_result(
        &mut guest,
        &first,
        GuestDnsReadinessTermination::Exited { exit_code: 2 },
        b"",
        false,
    )
    .await;

    let error = task.await.unwrap().unwrap_err();
    assert_eq!(error.attempts, 1);
    assert_eq!(error.last_failure, GuestDnsReadinessFailure::ExitNonZero(2));
    assert!(error.elapsed < policy.total_timeout);
}

#[tokio::test]
async fn guest_dns_readiness_stops_at_attempt_limit() {
    let (host, mut guest) = setup_host_and_guest().await;
    let task = tokio::spawn(async move {
        wait_for_guest_dns_readiness_with_policy(
            &host,
            TEST_POLICY,
            &mut RecordingObserver::default(),
        )
        .await
    });
    for _ in 0..TEST_POLICY.max_attempts {
        let request = read_message(&mut guest).await;
        send_result(
            &mut guest,
            &request,
            GuestDnsReadinessTermination::Exited { exit_code: 0 },
            b"203.0.113.1 STREAM vm0-readiness.invalid\n",
            false,
        )
        .await;
    }

    let error = task.await.unwrap().unwrap_err();
    assert_eq!(error.attempts, TEST_POLICY.max_attempts);
    assert_eq!(
        error.last_failure,
        GuestDnsReadinessFailure::UnexpectedAnswer
    );
}

#[tokio::test]
async fn guest_dns_readiness_classifies_terminal_expiry_as_deadline() {
    let (host, mut guest) = setup_host_and_guest().await;
    tokio::time::pause();
    let policy = ReadinessPolicy {
        total_timeout: Duration::from_millis(50),
        attempt_timeout: Duration::from_millis(50),
        max_attempts: 3,
    };
    let readiness = async move {
        wait_for_guest_dns_readiness_with_policy(&host, policy, &mut RecordingObserver::default())
            .await
    };
    let task = tokio::spawn(readiness);
    let request = read_message(&mut guest).await;
    assert_readiness_request(&request);

    let error = task.await.unwrap().unwrap_err();

    assert_eq!(error.attempts, 1);
    assert_eq!(error.last_failure, GuestDnsReadinessFailure::Deadline);
    assert!(error.elapsed >= policy.total_timeout);
    assert!(error.elapsed < OPERATION_WAIT_TIMEOUT);
}

#[test]
fn guest_dns_readiness_maps_every_failure_policy() {
    use GuestDnsReadinessFailure as Failure;
    use SandboxGuestDnsReadinessReason as Reason;

    for (failure, expected_retryable, expected_reason) in [
        (Failure::Deadline, false, Reason::Deadline),
        (
            Failure::Transport(io::ErrorKind::TimedOut),
            false,
            Reason::Other,
        ),
        (Failure::TimedOut, true, Reason::ProcessTimeout),
        (Failure::Cancelled, false, Reason::Other),
        (Failure::StartFailed, false, Reason::Other),
        (Failure::WaitFailed, false, Reason::Other),
        (Failure::ExitNonZero(2), true, Reason::DnsPath),
        (Failure::ExitNonZero(1), false, Reason::Other),
        (Failure::OutputTruncated, false, Reason::Other),
        (Failure::UnexpectedAnswer, true, Reason::DnsPath),
    ] {
        assert_eq!(
            failure.retryable(),
            expected_retryable,
            "unexpected retry policy for {failure:?}",
        );
        assert_eq!(
            failure.sandbox_reason(),
            expected_reason,
            "unexpected sandbox reason for {failure:?}",
        );
    }
}

#[tokio::test]
async fn guest_dns_readiness_rejects_truncated_output() {
    let (host, mut guest) = setup_host_and_guest().await;
    let task = tokio::spawn(async move {
        wait_for_guest_dns_readiness_with_policy(
            &host,
            TEST_POLICY,
            &mut RecordingObserver::default(),
        )
        .await
    });
    let request = read_message(&mut guest).await;
    send_result(
        &mut guest,
        &request,
        GuestDnsReadinessTermination::Exited { exit_code: 0 },
        b"192.0.2.1 STREAM vm0-readiness.invalid\n",
        true,
    )
    .await;

    let error = task.await.unwrap().unwrap_err();
    assert_eq!(
        error.last_failure,
        GuestDnsReadinessFailure::OutputTruncated
    );
    assert_eq!(error.attempts, 1);
}

#[tokio::test]
async fn guest_dns_readiness_rejects_malformed_dedicated_result() {
    let (host, mut guest) = setup_host_and_guest().await;
    let task = tokio::spawn(async move {
        wait_for_guest_dns_readiness_with_policy(
            &host,
            TEST_POLICY,
            &mut RecordingObserver::default(),
        )
        .await
    });
    let request = read_message(&mut guest).await;
    guest
        .write_all(
            &guest_control_proto::encode(MSG_GUEST_DNS_READINESS_RESULT, request.seq, &[0xFF])
                .unwrap(),
        )
        .await
        .unwrap();

    let error = task.await.unwrap().unwrap_err();
    assert_eq!(
        error.last_failure,
        GuestDnsReadinessFailure::Transport(io::ErrorKind::InvalidData)
    );
    assert_eq!(error.attempts, 1);
}
