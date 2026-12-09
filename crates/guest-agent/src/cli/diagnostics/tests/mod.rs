use super::*;
use tokio::io::AsyncWriteExt;

#[tokio::test(start_paused = true)]
async fn cancelled_native_stderr_drain_can_be_retried() {
    let (stderr, mut writer) = tokio::io::duplex(64);
    let mut tail = NativeStderrTail::spawn(&Handle::current(), stderr);
    {
        let drain = tail.drain();
        tokio::pin!(drain);
        // Poll past the initial scheduler yield with the writer still open.
        assert!(futures_util::poll!(&mut drain).is_pending());
        assert!(futures_util::poll!(&mut drain).is_pending());
    }

    writer.write_all(b"final diagnostic\n").await.unwrap();
    drop(writer);
    tail.drain().await;
    assert_eq!(tail.lines(), ["final diagnostic"]);
    tail.drain().await;
    assert_eq!(tail.lines(), ["final diagnostic"]);
}

#[tokio::test(start_paused = true)]
async fn timed_out_native_stderr_drain_retires_the_reader() {
    let (stderr, mut writer) = tokio::io::duplex(64);
    let mut tail = NativeStderrTail::spawn(&Handle::current(), stderr);

    tail.drain().await;

    assert!(tail.lines().is_empty());
    assert_eq!(
        writer.write_all(b"diagnostic").await.unwrap_err().kind(),
        std::io::ErrorKind::BrokenPipe
    );
}

#[tokio::test]
async fn terminal_error_lines_survive_stderr_collection() {
    let fixtures: Vec<String> = serde_json::from_str(include_str!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../fixtures/cli-terminal-stderr.json"
    )))
    .unwrap();
    for fixture in fixtures {
        let stderr = fixture.as_str();
        assert!(stderr.len() < CLI_STDERR_RESULT_MAX_LINE_BYTES);
        for suffix in ["\n", ""] {
            let wire = format!("{stderr}{suffix}");
            assert_eq!(collect_stderr_result_tail(wire.as_bytes()).await, [stderr]);
        }
    }
}
