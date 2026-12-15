use std::path::PathBuf;

use guest_control_proto::{MSG_EXEC_OUTPUT, RawMessage};

use super::*;

fn run_agent_stdio_probe(
    stdout: ExecOutputPolicy,
    stderr: ExecOutputPolicy,
    drain_deadline: Duration,
) -> (Vec<u8>, bool, RawMessage) {
    let (guest, mut host) = UnixStream::pair().unwrap();
    host.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
    let mut request = request(1, "");
    request.process = ExecOperationProcess::Agent;
    request.lifecycle = ExecOperationLifecycle::Supervised;
    request.guest_agent_program = GuestAgentProgram::for_test(PathBuf::from(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/tests/fixtures/agent-stdio-probe.sh"
    )));
    request.process_containment_mode = ProcessContainmentMode::TestNoop;
    request.stdout = stdout;
    request.stderr = stderr;
    request.drain_deadline = drain_deadline;
    request
        .env
        .push(("OKOU_TEST_VALUE".to_owned(), "merged".to_owned()));

    // A launch with merged output must succeed even if a separate stderr
    // reader cannot be started.
    start_exec_operation_with_spawner(
        request,
        operation_guard(),
        GuestWriter::new(guest),
        Arc::new(AtomicBool::new(false)),
        ExecOperationRegistry::default(),
        FailingThreadSpawner::fail_once(THREAD_EXEC_OPERATION_STDERR),
    )
    .unwrap();
    assert_eq!(read_message(&mut host).msg_type, MSG_EXEC_STARTED);

    let mut bytes = Vec::new();
    let mut truncated = false;
    loop {
        let message = read_message(&mut host);
        match message.msg_type {
            MSG_EXEC_AGENT_READY => {}
            MSG_EXEC_OUTPUT => {
                let output = guest_control_proto::decode_exec_output(&message.payload).unwrap();
                assert_eq!(output.stream, ExecOutputStream::Stdout);
                assert!(!truncated, "output followed its truncation marker");
                bytes.extend_from_slice(output.chunk);
                truncated = output.truncated;
            }
            MSG_EXEC_RESULT => return (bytes, truncated, message),
            other => panic!("unexpected Agent message {other}"),
        }
    }
}

#[test]
fn agent_streams_merged_output_with_discarded_stderr() {
    for (limit_bytes, expected, truncated) in [
        (1024, b"stdout:merged\nstderr\n".as_slice(), false),
        (17, b"stdout:merged\nstd".as_slice(), true),
    ] {
        let (bytes, stream_truncated, message) = run_agent_stdio_probe(
            ExecOutputPolicy::Stream {
                limit_bytes,
                chunk_limit_bytes: 4,
            },
            ExecOutputPolicy::Discard,
            EXEC_OUTPUT_DRAIN_DEADLINE,
        );
        let result = guest_control_proto::decode_exec_result(&message.payload).unwrap();
        assert_eq!(result.termination, ExecTermination::Exited { exit_code: 0 });
        assert_eq!(bytes, expected);
        assert_eq!(stream_truncated, truncated);
        assert_eq!(result.stdout, ExecCapturedOutput::Discarded);
        assert_eq!(result.stderr, ExecCapturedOutput::Discarded);
    }
}

#[test]
fn agent_streams_merged_output_with_empty_terminal_stderr_capture() {
    let (bytes, truncated, message) = run_agent_stdio_probe(
        ExecOutputPolicy::Stream {
            limit_bytes: 1024,
            chunk_limit_bytes: 4,
        },
        ExecOutputPolicy::Capture { limit_bytes: 1024 },
        EXEC_OUTPUT_DRAIN_DEADLINE,
    );
    let result = guest_control_proto::decode_exec_result(&message.payload).unwrap();
    assert_eq!(result.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(bytes, b"stdout:merged\nstderr\n");
    assert!(!truncated);
    assert_eq!(result.stdout, ExecCapturedOutput::Discarded);
    assert_eq!(
        result.stderr,
        ExecCapturedOutput::Captured {
            bytes: b"",
            truncated: false,
        }
    );
}

#[test]
fn agent_limits_capture_and_stream_on_the_merged_pipe() {
    let (bytes, truncated, message) = run_agent_stdio_probe(
        ExecOutputPolicy::CaptureAndStream {
            capture_limit_bytes: 6,
            stream_limit_bytes: 8,
            chunk_limit_bytes: 4,
        },
        ExecOutputPolicy::Discard,
        EXEC_OUTPUT_DRAIN_DEADLINE,
    );
    let result = guest_control_proto::decode_exec_result(&message.payload).unwrap();
    assert_eq!(result.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(bytes, b"stdout:m");
    assert!(truncated);
    assert_eq!(
        result.stdout,
        ExecCapturedOutput::Captured {
            bytes: b"stdout",
            truncated: true,
        }
    );
    assert_eq!(result.stderr, ExecCapturedOutput::Discarded);
}

#[test]
fn agent_drain_deadline_marks_only_the_merged_output_incomplete() {
    let output = ExecOutputPolicy::CaptureAndStream {
        capture_limit_bytes: 1024,
        stream_limit_bytes: 1024,
        chunk_limit_bytes: 1024,
    };
    let (_, truncated, message) = run_agent_stdio_probe(output, output, Duration::ZERO);
    let result = guest_control_proto::decode_exec_result(&message.payload).unwrap();
    assert_eq!(result.termination, ExecTermination::Exited { exit_code: 0 });
    assert!(truncated);
    assert!(matches!(
        result.stdout,
        ExecCapturedOutput::Captured {
            truncated: true,
            ..
        }
    ));
    assert_eq!(
        result.stderr,
        ExecCapturedOutput::Captured {
            bytes: b"",
            truncated: false,
        }
    );
}
