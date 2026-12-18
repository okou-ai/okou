use std::error::Error;
use std::fs;
use std::io::{self, Write};
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::process::{Command, Output, Stdio};

use sandbox_firecracker::PREWARM_SCRIPT;

const CLAUDE_COMMAND: &str = r#"#!/bin/sh
stdin_line=""
if IFS= read -r stdin_line; then stdin_state="DATA:$stdin_line"; else stdin_state="EOF"; fi
printf 'CLAUDE|args=%s|stdin=%s|agy_env=%s|disable_telemetry=%s|disable_errors=%s|disable_nonessential=%s\n' \
    "$*" "$stdin_state" "${AGY_CLI_DISABLE_AUTO_UPDATE:-}" \
    "${DISABLE_TELEMETRY:-}" "${DISABLE_ERROR_REPORTING:-}" "${CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC:-}" >> "$PREWARM_TRACE"
printf 'claude stdout noise\n'
printf 'claude stderr noise\n' >&2
exit "$CLAUDE_EXIT"
"#;

const CODEX_COMMAND: &str = r#"#!/bin/sh
stdin_line=""
if IFS= read -r stdin_line; then stdin_state="DATA:$stdin_line"; else stdin_state="EOF"; fi
printf 'CODEX|args=%s|stdin=%s|agy_env=%s\n' "$*" "$stdin_state" "${AGY_CLI_DISABLE_AUTO_UPDATE:-}" >> "$PREWARM_TRACE"
printf 'codex stdout noise\n'
printf 'codex stderr noise\n' >&2
exit "$CODEX_EXIT"
"#;

const OKOU_COMMAND: &str = r#"#!/bin/sh
stdin_line=""
if IFS= read -r stdin_line; then stdin_state="DATA:$stdin_line"; else stdin_state="EOF"; fi
printf 'OKOU|args=%s|stdin=%s|agy_env=%s\n' "$*" "$stdin_state" "${AGY_CLI_DISABLE_AUTO_UPDATE:-}" >> "$PREWARM_TRACE"
printf 'okou stdout noise\n'
printf 'okou stderr noise\n' >&2
exit "$OKOU_EXIT"
"#;

const AGY_COMMAND: &str = r#"#!/bin/sh
stdin_line=""
if IFS= read -r stdin_line; then stdin_state="DATA:$stdin_line"; else stdin_state="EOF"; fi
printf 'AGY|args=%s|stdin=%s|agy_env=%s\n' "$*" "$stdin_state" "${AGY_CLI_DISABLE_AUTO_UPDATE:-}" >> "$PREWARM_TRACE"
printf 'agy stdout noise\n'
printf 'agy stderr noise\n' >&2
exit "$AGY_EXIT"
"#;

const SU_COMMAND: &str = r#"#!/bin/sh
printf '%s\n' su >> "$PREWARM_TRACE"
exit 97
"#;

type TestResult<T> = Result<T, Box<dyn Error>>;

#[derive(Clone, Copy)]
struct FrameworkSetup {
    claude_exit: Option<u8>,
    codex_exit: Option<u8>,
    okou_exit: Option<u8>,
    agy_exit: Option<u8>,
}

fn write_executable(path: &Path, contents: &str) -> io::Result<()> {
    fs::write(path, contents)?;
    fs::set_permissions(path, fs::Permissions::from_mode(0o700))
}

fn run_prewarm(setup: FrameworkSetup) -> TestResult<(Output, String)> {
    let temp = tempfile::tempdir()?;
    let trace = temp.path().join("trace");
    if setup.claude_exit.is_some() {
        write_executable(&temp.path().join("claude"), CLAUDE_COMMAND)?;
    }
    if setup.codex_exit.is_some() {
        write_executable(&temp.path().join("codex"), CODEX_COMMAND)?;
    }
    if setup.okou_exit.is_some() {
        write_executable(&temp.path().join("okou"), OKOU_COMMAND)?;
    }
    if setup.agy_exit.is_some() {
        write_executable(&temp.path().join("agy"), AGY_COMMAND)?;
    }
    write_executable(&temp.path().join("su"), SU_COMMAND)?;

    let mut command = Command::new("/bin/sh");
    command
        .arg("-c")
        .arg(PREWARM_SCRIPT)
        .env_clear()
        .env("PATH", temp.path())
        .env("PREWARM_TRACE", &trace)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    if let Some(code) = setup.claude_exit {
        command.env("CLAUDE_EXIT", code.to_string());
    }
    if let Some(code) = setup.codex_exit {
        command.env("CODEX_EXIT", code.to_string());
    }
    if let Some(code) = setup.okou_exit {
        command.env("OKOU_EXIT", code.to_string());
    }
    if let Some(code) = setup.agy_exit {
        command.env("AGY_EXIT", code.to_string());
    }

    let mut child = command.spawn()?;
    if let Some(mut stdin) = child.stdin.take() {
        let _ = stdin.write_all(b"outer-stdin-must-not-leak\n");
    }
    let output = child.wait_with_output()?;
    let trace = if trace.exists() {
        fs::read_to_string(trace)?
    } else {
        String::new()
    };

    Ok((output, trace))
}

const EXPECTED_CLAUDE_LINE: &str = "CLAUDE|args=--print --verbose --output-format stream-json hi|stdin=EOF|agy_env=|disable_telemetry=1|disable_errors=1|disable_nonessential=1";
const EXPECTED_CODEX_LINE: &str = "CODEX|args=-c check_for_update_on_startup=false -c analytics.enabled=false -c features.plugins=false -c features.apps=false -c features.goals=false app-server --listen stdio://|stdin=EOF|agy_env=";
const EXPECTED_OKOU_LINE: &str = "OKOU|args=__agent-loop --help|stdin=EOF|agy_env=";
const EXPECTED_AGY_LINE: &str = "AGY|args=acp --disable-telemetry --include-default-customizations=false|stdin=EOF|agy_env=true";

#[test]
fn prewarm_script_preserves_process_group_quiet_eof_and_failure_isolation() -> TestResult<()> {
    assert!(
        !PREWARM_SCRIPT.contains("su "),
        "PREWARM_SCRIPT must not switch users; the guest exec layer owns the user-shell wrapper"
    );

    let expected_all = format!(
        "{EXPECTED_CLAUDE_LINE}\n{EXPECTED_CODEX_LINE}\n{EXPECTED_OKOU_LINE}\n{EXPECTED_AGY_LINE}\n"
    );

    for (claude_exit, codex_exit, okou_exit, agy_exit) in [
        (0, 0, 0, 0),
        (7, 0, 0, 0),
        (0, 9, 0, 0),
        (0, 0, 11, 0),
        (0, 0, 0, 13),
        (7, 9, 11, 13),
    ] {
        let (output, trace) = run_prewarm(FrameworkSetup {
            claude_exit: Some(claude_exit),
            codex_exit: Some(codex_exit),
            okou_exit: Some(okou_exit),
            agy_exit: Some(agy_exit),
        })?;

        assert!(
            output.status.success(),
            "prewarm failed for exits=({claude_exit}, {codex_exit}, {okou_exit}, {agy_exit}): {}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert!(
            output.stdout.is_empty(),
            "prewarm stdout must stay quiet, got: {}",
            String::from_utf8_lossy(&output.stdout)
        );
        assert!(
            output.stderr.is_empty(),
            "prewarm stderr must stay quiet, got: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert_eq!(
            trace, expected_all,
            "all four framework warmups must run with EOF stdin, isolated env, and no nested user wrapper"
        );
    }

    Ok(())
}

#[test]
fn prewarm_script_isolates_missing_framework_binaries() -> TestResult<()> {
    let cases = [
        (
            FrameworkSetup {
                claude_exit: None,
                codex_exit: Some(0),
                okou_exit: Some(0),
                agy_exit: Some(0),
            },
            format!("{EXPECTED_CODEX_LINE}\n{EXPECTED_OKOU_LINE}\n{EXPECTED_AGY_LINE}\n"),
        ),
        (
            FrameworkSetup {
                claude_exit: Some(0),
                codex_exit: None,
                okou_exit: Some(0),
                agy_exit: Some(0),
            },
            format!("{EXPECTED_CLAUDE_LINE}\n{EXPECTED_OKOU_LINE}\n{EXPECTED_AGY_LINE}\n"),
        ),
        (
            FrameworkSetup {
                claude_exit: Some(0),
                codex_exit: Some(0),
                okou_exit: None,
                agy_exit: Some(0),
            },
            format!("{EXPECTED_CLAUDE_LINE}\n{EXPECTED_CODEX_LINE}\n{EXPECTED_AGY_LINE}\n"),
        ),
        (
            FrameworkSetup {
                claude_exit: Some(0),
                codex_exit: Some(0),
                okou_exit: Some(0),
                agy_exit: None,
            },
            format!("{EXPECTED_CLAUDE_LINE}\n{EXPECTED_CODEX_LINE}\n{EXPECTED_OKOU_LINE}\n"),
        ),
    ];

    for (setup, expected_trace) in cases {
        let (output, trace) = run_prewarm(setup)?;
        assert!(
            output.status.success(),
            "missing optional binary must not fail prewarm: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert!(output.stdout.is_empty());
        assert!(output.stderr.is_empty());
        assert_eq!(trace, expected_trace);
    }

    Ok(())
}
