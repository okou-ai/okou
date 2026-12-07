//! CLI stderr logging must preserve bounded diagnostics.
//!
//! This test lives in its own binary to isolate process env, working directory,
//! and guest runtime path overrides used during setup.

use guest_agent_tests as common;

use guest_contracts::cli_stderr_diagnostics::{
    CLI_STDERR_OMITTED_LONG_LINE, CLI_STDERR_RESULT_MAX_LINE_BYTES, CLI_STDERR_RESULT_MAX_LINES,
};
use std::time::Duration;

#[tokio::test]
async fn cli_failure_stderr_is_bounded_in_result() -> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock()?;
    let tmp = tempfile::tempdir()?;
    let mut stderr_payload = (0..(CLI_STDERR_RESULT_MAX_LINES + 1))
        .map(|i| match i {
            42 => String::new(),
            _ => format!("line-{i}"),
        })
        .collect::<Vec<_>>()
        .join("\n");
    let exact_limit_line = format!(
        "exact-limit-{}",
        "x".repeat(CLI_STDERR_RESULT_MAX_LINE_BYTES - "exact-limit-".len())
    );
    let exact_limit_crlf_line = format!(
        "exact-crlf-{}",
        "x".repeat(CLI_STDERR_RESULT_MAX_LINE_BYTES - "exact-crlf-".len())
    );
    let overlong_line = format!(
        "overlong-prefix-{}",
        "x".repeat(CLI_STDERR_RESULT_MAX_LINE_BYTES)
    );
    assert_eq!(exact_limit_line.len(), CLI_STDERR_RESULT_MAX_LINE_BYTES);
    assert_eq!(
        exact_limit_crlf_line.len(),
        CLI_STDERR_RESULT_MAX_LINE_BYTES
    );

    stderr_payload.push_str(&format!("\n{exact_limit_crlf_line}\r"));
    stderr_payload.push_str(&format!("\n{exact_limit_line}"));
    stderr_payload.push_str("\ncodex stderr diagnostic");
    stderr_payload.push_str(&format!("\n{overlong_line}"));
    stderr_payload.push_str("\nafter-overlong-line");

    unsafe {
        common::setup_env(&mock, tmp.path(), &format!("@fail:{stderr_payload}"), 3, 1)?;
    }

    let runtime = common::guest_runtime_from_process_env()?;

    let cli_result = tokio::time::timeout(
        Duration::from_secs(5),
        common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
    )
    .await
    .expect("execute_cli should return promptly")?;

    assert_eq!(cli_result.exit_code, 1);
    assert_eq!(cli_result.stderr_lines.len(), CLI_STDERR_RESULT_MAX_LINES);
    let stderr = cli_result.stderr_lines.join("\n");
    assert!(
        !cli_result.stderr_lines.iter().any(|line| line == "line-5"),
        "stderr result should drop old lines from the bounded tail, got: {stderr}"
    );
    assert!(
        cli_result.stderr_lines.iter().any(String::is_empty),
        "stderr result should preserve empty stderr lines, got: {stderr}"
    );
    assert!(
        cli_result
            .stderr_lines
            .iter()
            .any(|line| line == &exact_limit_crlf_line),
        "stderr result should strip trailing carriage returns, got: {stderr}"
    );
    assert!(
        !cli_result
            .stderr_lines
            .iter()
            .any(|line| line == &format!("{exact_limit_crlf_line}\r")),
        "stderr result should not keep trailing carriage returns, got: {stderr}"
    );
    assert!(
        stderr.contains("codex stderr diagnostic"),
        "stderr result should keep the diagnostic, got: {stderr}"
    );
    assert!(
        cli_result
            .stderr_lines
            .iter()
            .any(|line| line == &exact_limit_line),
        "stderr result should keep lines at the exact size limit, got: {stderr}"
    );
    assert!(
        stderr.contains(CLI_STDERR_OMITTED_LONG_LINE),
        "stderr result should omit overlong lines, got: {stderr}"
    );
    assert!(
        !stderr.contains("overlong-prefix"),
        "stderr result should not expose omitted overlong line content, got: {stderr}"
    );
    assert!(
        stderr.contains("after-overlong-line"),
        "stderr result should recover after overlong lines, got: {stderr}"
    );

    Ok(())
}
