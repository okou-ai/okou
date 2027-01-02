use std::error::Error;
use std::fs;
use std::io;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::process::Command;

use sandbox_firecracker::PREWARM_SCRIPT;

const CLI_COMMAND: &str = r#"#!/bin/sh
{
    printf '%s' "${0##*/}"
    printf '|%s' "$@"
    if IFS= read -r line; then printf '|stdin=%s' "$line"; else printf '|stdin=EOF'; fi
    [ -z "$CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC" ] || printf '|nonessential=%s' "$CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC"
    [ -z "$AGY_CLI_DISABLE_AUTO_UPDATE" ] || printf '|agy_update=%s' "$AGY_CLI_DISABLE_AUTO_UPDATE"
    [ -z "$GROK_DISABLE_AUTOUPDATER" ] || printf '|grok_update=%s' "$GROK_DISABLE_AUTOUPDATER"
    [ -z "$GROK_REMOTE_FETCH" ] || printf '|remote_fetch=%s' "$GROK_REMOTE_FETCH"
    [ -z "$GROK_MEMORY" ] || printf '|memory=%s' "$GROK_MEMORY"
    [ -z "$DISABLE_TELEMETRY" ] || printf '|disable_telemetry=%s' "$DISABLE_TELEMETRY"
    [ -z "$DISABLE_ERROR_REPORTING" ] || printf '|disable_errors=%s' "$DISABLE_ERROR_REPORTING"
    printf '\n'
} >> "$PREWARM_TRACE"
printf 'stdout noise\n'
printf 'stderr noise\n' >&2
"#;

const WARMUPS: [(&str, &str); 5] = [
    (
        "claude",
        "--print|--verbose|--output-format|stream-json|hi|stdin=EOF|nonessential=1|disable_telemetry=1|disable_errors=1",
    ),
    (
        "codex",
        "-c|check_for_update_on_startup=false|-c|analytics.enabled=false|-c|features.plugins=false|-c|features.apps=false|-c|features.goals=false|app-server|--listen|stdio://|stdin=EOF",
    ),
    ("okou", "__agent-loop|--help|stdin=EOF"),
    (
        "agy",
        "acp|--disable-telemetry|--include-default-customizations=false|stdin=EOF|agy_update=true",
    ),
    (
        "grok",
        "agent|--no-leader|stdio|stdin=EOF|grok_update=1|remote_fetch=0|memory=0|disable_telemetry=1|disable_errors=1",
    ),
];

type TestResult<T> = Result<T, Box<dyn Error>>;

fn write_executable(path: &Path, contents: &str) -> io::Result<()> {
    fs::write(path, contents)?;
    fs::set_permissions(path, fs::Permissions::from_mode(0o700))
}

fn check_prewarm(missing: Option<&str>, failing: &[&str]) -> TestResult<()> {
    let temp = tempfile::tempdir()?;
    let trace = temp.path().join("trace");
    let mut expected = Vec::new();
    for (name, args) in WARMUPS {
        if missing == Some(name) {
            continue;
        }
        let code = if failing.contains(&name) { 7 } else { 0 };
        write_executable(
            &temp.path().join(name),
            &format!("{CLI_COMMAND}exit {code}\n"),
        )?;
        expected.push(format!("{name}|{args}"));
    }
    write_executable(
        &temp.path().join("su"),
        "#!/bin/sh\necho su >> \"$PREWARM_TRACE\"\nexit 97\n",
    )?;

    let input = temp.path().join("input");
    fs::write(&input, "outer-stdin-must-not-leak\n")?;
    let output = Command::new("/bin/sh")
        .arg("-c")
        .arg(PREWARM_SCRIPT)
        .env_clear()
        .env("PATH", temp.path())
        .env("PREWARM_TRACE", &trace)
        .stdin(fs::File::open(input)?)
        .output()?;

    assert!(
        output.status.success() && output.stdout.is_empty() && output.stderr.is_empty(),
        "expected quiet success for missing={missing:?}, failing={failing:?}: {output:?}"
    );
    let trace = fs::read_to_string(trace)?;
    assert_eq!(
        trace.lines().collect::<Vec<_>>(),
        expected,
        "missing={missing:?}, failing={failing:?}"
    );
    Ok(())
}

#[test]
fn prewarm_script_preserves_process_group_quiet_eof_and_failure_isolation() -> TestResult<()> {
    assert!(
        !PREWARM_SCRIPT.contains("su "),
        "PREWARM_SCRIPT must not switch users; the guest exec layer owns the user-shell wrapper"
    );

    check_prewarm(None, &[])?;
    for (name, _) in WARMUPS {
        check_prewarm(None, &[name])?;
    }
    check_prewarm(None, &WARMUPS.map(|(name, _)| name))
}

#[test]
fn prewarm_script_isolates_missing_framework_binaries() -> TestResult<()> {
    for (name, _) in WARMUPS {
        check_prewarm(Some(name), &[])?;
    }
    Ok(())
}
