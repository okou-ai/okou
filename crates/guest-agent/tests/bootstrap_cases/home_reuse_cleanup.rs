#![cfg(target_os = "linux")]

use std::path::Path;
use std::process::Output;
use std::time::Duration;

use guest_contracts::home_cache_history::{
    TerminalHomeCachePreparationReport, session_recovery_exit,
};
use guest_contracts::reuse_preparation::{ReusePreparationReport, ReusePreparationRequest};
use tokio::process::Command;

use super::reuse_preparation_helper::ContainmentFixture;
use crate::common;

type TestResult<T = ()> = Result<T, Box<dyn std::error::Error>>;

// The private mount disappears when unshare exits. Assertions run while it is
// mounted; no host-global cache or filesystem capacity is changed by the test.
const PREPARE_ON_TMPFS: &str = r#"
set -eu
umask 077
/usr/bin/mount --bind /home/user "$OKOU_ORIGINAL_HOME"
/usr/bin/mount -t tmpfs -o size=128m,nr_inodes=512 tmpfs "$OKOU_FIXTURE_HOME"
/usr/bin/mount --bind "$OKOU_FIXTURE_HOME" "$OKOU_HOME"
mkdir -p "$OKOU_GUEST_RUNTIME_DIR" \
    "$OKOU_HOME/.vm0/guest-agent/runs/retained" \
    "$OKOU_HOME/.vm0/guest-agent/runs/stale" \
    "$OKOU_HOME/.vm0/home-cache" "$OKOU_HOME/.codex/sessions" \
    "$OKOU_HOME/.claude/projects/-home-user-workspace" \
    "$OKOU_HOME/.npm/_cacache" "$OKOU_HOME/.npm/_logs" \
    "$OKOU_HOME/.npm/_npx/tool" "$OKOU_HOME/.cache/ms-playwright" \
    "$OKOU_HOME/.cache/uv/archive-v0/package" "$OKOU_HOME/workspace"
printf '%s' "$OKOU_METADATA" > "$OKOU_GUEST_RUNTIME_DIR/run-context.json"
printf reader > "$OKOU_HOME/.vm0/guest-agent/runs/retained/reader"
history=.claude/projects/-home-user-workspace/session-1.jsonl
content='{"sessionId":"session-1","body":"intact"}'
printf '%s' "$content" > "$OKOU_HOME/$history"
printf session > "$OKOU_HOME/.codex/sessions/keep.jsonl"
printf auth > "$OKOU_HOME/.codex/auth.json"
printf keep > "$OKOU_HOME/workspace/keep"
printf installed > "$OKOU_HOME/.npm/_npx/tool/index.js"
printf browser > "$OKOU_HOME/.cache/ms-playwright/browser"
printf package > "$OKOU_HOME/.cache/uv/archive-v0/package/module.py"
ln -s "$OKOU_HOME/.cache/uv/archive-v0/package" "$OKOU_HOME/workspace/installed"
printf cache > "$OKOU_HOME/.npm/_cacache/payload"
test "$(cat "$OKOU_GUEST_RUNTIME_DIR/run-context.json")" = "$OKOU_METADATA"
if [ "$OKOU_PRESSURE" = unsafe ]; then
    ln -s "$OKOU_HOME/workspace" "$OKOU_HOME/.cache/pip"
else
    mkdir -p "$OKOU_HOME/.cache/pip"
fi
mkdir -p "$OKOU_TEST_DISK_CLEANUP_ROOT/run" "$OKOU_TEST_DISK_CLEANUP_ROOT/dev"
/usr/bin/mount -t tmpfs tmpfs "$OKOU_TEST_DISK_CLEANUP_ROOT/dev"
shm="$OKOU_TEST_DISK_CLEANUP_ROOT/dev/shm"
mkdir "$shm"
if [ "$OKOU_PRESSURE" = both ]; then
    # Reclaimable Home caches must remain usable when /run has no free inode.
    /usr/bin/mount -t tmpfs -o nr_inodes=1 tmpfs "$OKOU_TEST_DISK_CLEANUP_ROOT/run"
    test "$(stat -f -c %d "$OKOU_TEST_DISK_CLEANUP_ROOT/run")" -eq 0
fi
case "$OKOU_PRESSURE" in
    shm-bind)
        # Even a bind mount on the same tmpfs must stop optional cleanup.
        mkdir "$shm/mounted" "$OKOU_TEST_DISK_CLEANUP_ROOT/dev/other"
        printf keep > "$OKOU_TEST_DISK_CLEANUP_ROOT/dev/other/file"
        /usr/bin/mount --bind "$OKOU_TEST_DISK_CLEANUP_ROOT/dev/other" "$shm/mounted"
        ;;
    bytes|both)
        if dd if=/dev/zero of="$OKOU_HOME/.npm/_cacache/payload" bs=1M count=128 2>/dev/null; then
            exit 1
        fi
        test "$(stat -f -c %a "$OKOU_HOME")" -eq 0
        ;;
    unsafe)
        dd if=/dev/zero of="$OKOU_HOME/.npm/_cacache/payload" bs=1M count=96 2>/dev/null
        ;;
    insufficient)
        dd if=/dev/zero of="$OKOU_HOME/workspace/large-output" bs=1M count=96 2>/dev/null
        dd if=/dev/zero of="$OKOU_HOME/.npm/_cacache/payload" bs=1M count=4 2>/dev/null
        ;;
    idle-then-terminal)
        # Let the real agent hand off the observed ID after the CLI fills Home.
        mkdir -p "$OKOU_GUEST_RUNTIME_DIR/run-payload"
        dd if=/dev/zero of="$shm/workload" bs=1M count=1 2>/dev/null
        payload="$OKOU_GUEST_RUNTIME_DIR/run-payload/payload.json"
        printf '%s' '{"prompt":"fill Home"}' > "$payload"
        cat > "$OKOU_HOME/cli" <<'CLI'
#!/bin/sh
read -r input
mkdir -p /home/user/.claude/projects/-home-user-workspace
printf '%s' '{"sessionId":"session-1","body":"intact"}' > /home/user/.claude/projects/-home-user-workspace/session-1.jsonl
printf '%s\n' '{"type":"system","subtype":"init","session_id":"session-1"}'
dd if=/dev/zero of=/home/user/workspace/large-output bs=1M count=128 2>/dev/null
printf '%s\n' '{"type":"result","subtype":"success","is_error":false,"result":"ok"}'
CLI
        chmod 700 "$OKOU_HOME/cli"
        HOME="$OKOU_HOME" SHELL=/bin/sh CLI_AGENT_TYPE=claude-code \
            USE_MOCK_CLAUDE=true OKOU_MOCK_CLAUDE_PATH="$OKOU_HOME/cli" \
            OKOU_API_TOKEN=test OKOU_SANDBOX_ID=00000000-0000-4000-8000-000000000abc \
            OKOU_RUN_PAYLOAD_FILE="$payload" "$OKOU_HELPER" </dev/null > "$OKOU_TEST_DISK_CLEANUP_ROOT/agent.log"
        test "$(stat -f -c %a "$OKOU_HOME")" -eq 0
        test "$(stat -c %a "$OKOU_RESULT")" = 600
        cp "$OKOU_RESULT" "$OKOU_TEST_DISK_CLEANUP_ROOT/completion"
        ;;
    runtime)
        dd if=/dev/zero of="$OKOU_HOME/.vm0/guest-agent/runs/stale/output" bs=1M count=96 2>/dev/null
        ;;
esac
case "$OKOU_PRESSURE" in
    insufficient-inodes)
        i=0
        while touch "$OKOU_HOME/workspace/entry-$i" 2>/dev/null; do
            i=$((i+1))
        done
        test "$(stat -f -c %d "$OKOU_HOME")" -eq 0
        ;;
    inodes|both)
        i=0
        while touch "$OKOU_HOME/.npm/_cacache/entry-$i" 2>/dev/null; do
            i=$((i+1))
        done
        test "$(stat -f -c %d "$OKOU_HOME")" -eq 0
        ;;
esac
if [ "$OKOU_PRESSURE" = idle-then-terminal ]; then
    cat > "$OKOU_REQUEST"
    "$OKOU_HELPER" prepare-for-reuse < "$OKOU_REQUEST" > "$OKOU_REPORT"
    test ! -e "$OKOU_RESULT"
    test ! -e "$shm/workload"
    cp "$OKOU_REPORT" "$OKOU_TEST_DISK_CLEANUP_ROOT/idle.json"
    printf terminal > "$shm/after-idle"
    test ! -e "$OKOU_HOME/.npm/_cacache/payload"
    printf second > "$OKOU_HOME/.npm/_cacache/after-idle"
    exec < "$OKOU_REQUEST"
fi
set +e
"$OKOU_HELPER" "$OKOU_PREPARATION" > "$OKOU_REPORT"
status=$?
set -e
test "$(cat "$OKOU_HOME/workspace/keep")" = keep
test "$(cat "$OKOU_HOME/.codex/sessions/keep.jsonl")" = session
test "$(cat "$OKOU_HOME/$history")" = "$content"
test "$(cat "$OKOU_HOME/.npm/_npx/tool/index.js")" = installed
test "$(cat "$OKOU_HOME/.cache/ms-playwright/browser")" = browser
test "$(cat "$OKOU_HOME/workspace/installed/module.py")" = package
if [ "$OKOU_PRESSURE" = unsafe ]; then
    test -L "$OKOU_HOME/.cache/pip"
fi
test "$status" -eq 0
if [ "$OKOU_PRESSURE" = shm-bind ]; then
    test "$(cat "$shm/mounted/file")" = keep
fi
case "$OKOU_PRESSURE" in
    healthy|runtime|shm-bind) test -f "$OKOU_HOME/.npm/_cacache/payload" ;;
    inodes) : ;; # Enough free inodes need not empty the entire cache.
    *) test ! -e "$OKOU_HOME/.npm/_cacache/payload" ;;
esac
if [ "$OKOU_PRESSURE" = idle-then-terminal ]; then
    test "$(cat "$OKOU_HOME/.npm/_cacache/after-idle")" = second
    test "$(cat "$shm/after-idle")" = terminal
fi
if [ "$OKOU_PREPARATION" = prepare-for-reuse ]; then
    test -f "$OKOU_GUEST_RUNTIME_DIR/run-context.json"
    test "$(cat "$OKOU_HOME/.vm0/guest-agent/runs/retained/reader")" = reader
else
    test ! -e "$OKOU_GUEST_RUNTIME_DIR"
    test ! -e "$OKOU_HOME/.vm0/guest-agent/runs/retained"
fi
test ! -e "$OKOU_HOME/.codex/auth.json"
if [ "$OKOU_PRESSURE" = insufficient ]; then
    test "$(stat -c %s "$OKOU_HOME/workspace/large-output")" -eq 100663296
    if [ "$OKOU_PREPARATION" = prepare-for-cache ]; then
        status=0
        output=$(printf %s "$OKOU_RUN_ID" | "$OKOU_HELPER" stage-home-session 2>&1) || status=$?
        test "$status" -eq "$OKOU_SOURCE_MISSING"
        test -z "$output"
    fi
fi
if [ "$OKOU_PRESSURE" = idle-then-terminal ]; then
    # Allow the recovery directory, but no inode for the private Session copy.
    /usr/bin/mount -t tmpfs -o nr_inodes=2 tmpfs "$OKOU_TEST_DISK_CLEANUP_ROOT/run"
    status=0
    output=$(printf %s "$OKOU_RUN_ID" | "$OKOU_HELPER" stage-home-session 2>&1) || status=$?
    test "$status" -eq "$OKOU_STORAGE_FULL"
    test -z "$output"
    /usr/bin/umount "$OKOU_TEST_DISK_CLEANUP_ROOT/run"
    stage=$(printf %s "$OKOU_RUN_ID" | "$OKOU_HELPER" stage-home-session)
    test "$stage" = '"staged"'
    /usr/bin/mount -t tmpfs -o size=128m,nr_inodes=512 tmpfs "$OKOU_HOME"
    printf %s "$OKOU_RUN_ID" | "$OKOU_HELPER" install-home-session > "$OKOU_INSTALL_REPORT"
    test "$(cat "$OKOU_HOME/$history")" = "$content"
    test ! -e "$OKOU_HOME/workspace/keep"
fi
cat "$OKOU_REPORT"
"#;

async fn run_preparation(pressure: &str, terminal: bool) -> TestResult<Output> {
    // Keep the bind mount and request files visible when TMPDIR is on Home.
    let root = tempfile::tempdir_in("/tmp")?;
    let home = Path::new("/home/user");
    std::fs::create_dir_all(home)?;
    let mounted_home = root.path().join("home/user");
    let original_home = root.path().join("original-home");
    std::fs::create_dir_all(&mounted_home)?;
    std::fs::create_dir_all(&original_home)?;
    let in_namespace = |path: &Path| match path.strip_prefix(home) {
        Ok(relative) => original_home.join(relative),
        Err(_) => path.to_owned(),
    };
    let containment = ContainmentFixture::new()?;
    let run_id = uuid::Uuid::new_v4().to_string();
    let current = guest_contracts::runtime_paths::run_dir_for_home(home, &run_id)?;
    let retained = home.join(".vm0/guest-agent/runs/retained");
    let request = ReusePreparationRequest {
        current_runtime_dir: current.to_string_lossy().into_owned(),
        retained_runtime_dir: Some(retained.to_string_lossy().into_owned()),
    };
    let request = if terminal {
        serde_json::to_vec(
            &guest_contracts::home_cache_history::TerminalHomeCachePreparationRequest {
                current_runtime_dir: request.current_runtime_dir,
                retained_runtime_dir: request.retained_runtime_dir,
            },
        )?
    } else {
        serde_json::to_vec(&request)?
    };
    let mut command = Command::new("/usr/bin/unshare");
    command
        .env_clear()
        .current_dir(root.path())
        .env("PATH", "/usr/bin:/bin")
        .env("OKOU_HOME", home)
        .env(guest_contracts::env::RUN_ID_ENV, &run_id)
        .env(
            guest_contracts::runtime_paths::CANONICAL_GUEST_RUNTIME_DIR_ENV,
            current,
        )
        .env("OKOU_FIXTURE_HOME", &mounted_home)
        .env("OKOU_ORIGINAL_HOME", &original_home)
        .env("OKOU_METADATA", "private metadata")
        .env("OKOU_PRESSURE", pressure)
        .env(
            "OKOU_SOURCE_MISSING",
            session_recovery_exit::SOURCE_MISSING.to_string(),
        )
        .env(
            "OKOU_STORAGE_FULL",
            session_recovery_exit::STORAGE_FULL.to_string(),
        )
        .env("OKOU_REPORT", root.path().join("report.json"))
        .env("OKOU_INSTALL_REPORT", root.path().join("install.json"))
        .env("OKOU_REQUEST", root.path().join("request.json"))
        .env(
            "OKOU_HELPER",
            in_namespace(Path::new(env!("CARGO_BIN_EXE_guest-agent"))),
        )
        .env(
            "OKOU_PREPARATION",
            if terminal {
                "prepare-for-cache"
            } else {
                "prepare-for-reuse"
            },
        )
        .env(
            "OKOU_TEST_PROCESS_CONTAINMENT_ROOT",
            in_namespace(&containment.root),
        )
        .env(
            "OKOU_TEST_PROCESS_CONTAINMENT_CURRENT_GROUP",
            "/vm0-exec/exec-current/workload",
        )
        .env("OKOU_TEST_CODEX_HOME_DIR", home.join(".codex"))
        .env(
            "OKOU_TEST_CACHE_RUNTIME_PARENT",
            home.join(".vm0/guest-agent/runs"),
        )
        .env("OKOU_TEST_HOME_CAPACITY_ROOT", home)
        .env("OKOU_TEST_DISK_CLEANUP_ROOT", root.path())
        .args([
            "--user",
            "--map-root-user",
            "--mount",
            "/bin/sh",
            "-c",
            PREPARE_ON_TMPFS,
        ]);
    let server = if pressure == "idle-then-terminal" {
        let server = common::RecordingServer::start(200, Duration::ZERO).await?;
        command
            .env(
                guest_contracts::deferred_completion::HOME_COMPLETION_ENV,
                "1",
            )
            .env(
                "OKOU_RESULT",
                root.path()
                    .join(guest_contracts::deferred_completion::RESULT_DIR)
                    .join(guest_contracts::deferred_completion::RESULT_FILE),
            )
            .env(
                guest_contracts::env::CANONICAL_API_URL_ENV,
                &server.base_url,
            );
        Some(server)
    } else {
        None
    };
    let output = common::command_output_with_stdin_timeout(
        &mut command,
        &request,
        Duration::from_secs(30),
        "constrained-home preparation exceeded its test budget",
    )
    .await?;
    if let Some(server) = server
        && output.status.success()
    {
        use guest_contracts::deferred_completion::DeferredCompletion;
        use guest_contracts::home_cache_history::SessionRecoveryReport;
        let idle: ReusePreparationReport =
            serde_json::from_slice(&std::fs::read(root.path().join("idle.json"))?)?;
        let shm = idle.shm_cleanup.ok_or("missing idle cleanup report")?;
        assert!(shm.complete);
        assert_eq!(shm.removed_entries, 1);
        assert_eq!(
            shm.before_used_bytes.ok_or("missing initial tmpfs usage")?,
            shm.after_used_bytes.ok_or("missing final tmpfs usage")? + 1024 * 1024
        );
        // This process has no Runner RPC service. It must leave completion
        // to its supervisor instead of releasing the thread before migration.
        assert!(
            !server
                .into_requests()?
                .iter()
                .any(|r| r.path == "/api/webhooks/run/complete")
        );
        let mut bytes = std::fs::read(root.path().join("completion"))?;
        let Some(DeferredCompletion::Guest {
            exit_code: 0,
            outputs,
            ..
        }) = DeferredCompletion::decode(&bytes, &run_id, "test")
        else {
            return Err("missing prepared Guest completion".into());
        };
        assert!(outputs.completion.is_some());
        assert!(DeferredCompletion::decode(&bytes, "previous-run", "test").is_none());
        assert!(DeferredCompletion::decode(&bytes, &run_id, "another-token").is_none());
        *bytes.last_mut().ok_or("missing completion MAC")? ^= 1;
        assert!(DeferredCompletion::decode(&bytes, &run_id, "test").is_none());
        let stdout = std::fs::read(root.path().join("agent.log"))?;
        assert!(
            stdout.ends_with(guest_contracts::stdout_framing::CompletionOwner::Runner.marker())
        );
        let report = std::fs::read(root.path().join("install.json"))?;
        assert!(matches!(
            serde_json::from_slice::<SessionRecoveryReport>(&report)?,
            SessionRecoveryReport::Installed(home) if home.home_rejection_reason().is_none()
        ));
    }
    Ok(output)
}

fn report(output: &Output, terminal: bool) -> TestResult<ReusePreparationReport> {
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    if terminal {
        let report: TerminalHomeCachePreparationReport = serde_json::from_slice(&output.stdout)?;
        Ok(report.cleanup)
    } else {
        Ok(serde_json::from_slice(&output.stdout)?)
    }
}

#[tokio::test]
#[ignore = "requires mount namespaces; selected by guest-home-cleanup-test CI"]
async fn exhausted_home_recovers_bytes_and_inodes() -> TestResult {
    for terminal in [false, true] {
        for pressure in ["bytes", "inodes", "both"] {
            let output = run_preparation(pressure, terminal).await?;
            let report = report(&output, terminal)?;
            assert!(report.home_cleanup_attempted);
            assert_eq!(
                report.home.home_rejection_reason(),
                None,
                "{pressure}, terminal={terminal}"
            );
        }
    }
    Ok(())
}

#[tokio::test]
#[ignore = "requires mount namespaces; selected by guest-home-cleanup-test CI"]
async fn healthy_or_privately_recovered_home_retains_package_caches() -> TestResult {
    for terminal in [false, true] {
        for pressure in ["healthy", "runtime"] {
            let output = run_preparation(pressure, terminal).await?;
            assert_eq!(
                report(&output, terminal)?.home.home_rejection_reason(),
                None
            );
        }
    }
    Ok(())
}

#[tokio::test]
#[ignore = "requires mount namespaces; selected by guest-home-cleanup-test CI"]
async fn nested_shm_mount_stops_only_the_optional_sweep() -> TestResult {
    let output = run_preparation("shm-bind", false).await?;
    let report = report(&output, false)?;
    assert_eq!(report.home.home_rejection_reason(), None);
    let shm = report.shm_cleanup.ok_or("missing idle cleanup report")?;
    assert!(!shm.complete);
    assert_eq!(shm.removed_entries, 0);
    assert!(shm.before_used_bytes.is_some());
    Ok(())
}

#[tokio::test]
#[ignore = "requires mount namespaces; selected by guest-home-cleanup-test CI"]
async fn insufficient_reclamation_reports_unusable_home_and_retains_outputs() -> TestResult {
    for terminal in [false, true] {
        for (pressure, reason) in [
            ("insufficient", "home_low_bytes"),
            ("insufficient-inodes", "home_low_inodes"),
        ] {
            let output = run_preparation(pressure, terminal).await?;
            let report = report(&output, terminal)?;
            assert!(report.home_cleanup_attempted);
            assert_eq!(report.home.home_rejection_reason(), Some(reason));
        }
    }
    let output = run_preparation("idle-then-terminal", true).await?;
    let terminal = report(&output, true)?;
    assert!(!terminal.home_cleanup_attempted);
    assert!(terminal.shm_cleanup.is_none());
    assert_eq!(
        terminal.home.home_rejection_reason(),
        Some("home_low_bytes")
    );
    Ok(())
}

#[tokio::test]
#[ignore = "requires mount namespaces; selected by guest-home-cleanup-test CI"]
async fn sufficient_cache_reclamation_does_not_visit_an_unsafe_later_candidate() -> TestResult {
    for terminal in [false, true] {
        let output = run_preparation("unsafe", terminal).await?;
        assert_eq!(
            report(&output, terminal)?.home.home_rejection_reason(),
            None
        );
    }
    Ok(())
}

const RECOVER_ROOTFS_ON_TMPFS: &str = r#"
set -eu
mount -t tmpfs -o size=128m,nr_inodes=4096 tmpfs "$OKOU_FIXTURE_ROOT"
root="$OKOU_FIXTURE_ROOT"
mkdir -p "$root/home/user/workspace" "$root/tmp/nested"
chmod 1777 "$root/tmp"
printf keep > "$root/home/user/workspace/keep"
printf hidden > "$root/tmp/.hidden"
ln -s "$root/home/user" "$root/tmp/home-link"
case "$OKOU_CASE" in
    caches)
        mkdir -p "$root/var/cache/apt/archives"
        dd if=/dev/zero of="$root/var/cache/apt/archives/payload" bs=1M count=96 2>/dev/null
        ;;
    unsafe-tmp)
        rm "$root/tmp/home-link" "$root/tmp/.hidden"
        rmdir "$root/tmp/nested" "$root/tmp"
        ln -s "$root/home/user/workspace" "$root/tmp"
        dd if=/dev/zero of="$root/home/user/workspace/payload" bs=1M count=96 2>/dev/null
        ;;
    *)
        dd if=/dev/zero of="$root/tmp/nested/payload" bs=1M count=96 2>/dev/null
        if [ "$OKOU_CASE" = unsafe-cache ]; then
            mkdir "$root/var"
            ln -s "$root/home/user" "$root/var/cache"
        fi
        ;;
esac
before=$(stat -c '%d:%i:%a' "$root/tmp")
"$OKOU_HELPER" recover-disk-space rootfs
test "$(stat -c '%d:%i:%a' "$root/tmp")" = "$before"
test "$(cat "$root/home/user/workspace/keep")" = keep
case "$OKOU_CASE" in
    caches)
        test ! -e "$root/var/cache/apt/archives/payload"
        test "$(cat "$root/tmp/.hidden")" = hidden
        test -L "$root/tmp/home-link"
        ;;
    unsafe-tmp) test -s "$root/tmp/payload" ;;
    *) test ! -e "$root/tmp/nested/payload" ;;
esac
"#;

#[tokio::test]
#[ignore = "requires mount namespaces; selected by guest-home-cleanup-test CI"]
async fn rootfs_recovery_stops_at_reserve_and_isolates_unsafe_candidates() -> TestResult {
    use guest_contracts::disk_cleanup::{DiskCleanupFilesystem, DiskCleanupReport};

    for case in ["tmp", "caches", "unsafe-cache", "unsafe-tmp"] {
        let root = tempfile::tempdir()?;
        let mounted = root.path().join("fs");
        std::fs::create_dir(&mounted)?;
        let containment = ContainmentFixture::new()?;
        let mut command = Command::new("/usr/bin/unshare");
        command
            .env_clear()
            .env("PATH", "/usr/bin:/bin")
            .env("OKOU_FIXTURE_ROOT", &mounted)
            .env("OKOU_TEST_DISK_CLEANUP_ROOT", &mounted)
            .env("OKOU_HELPER", env!("CARGO_BIN_EXE_guest-agent"))
            .env("OKOU_CASE", case)
            .env("OKOU_TEST_PROCESS_CONTAINMENT_ROOT", &containment.root)
            .env(
                "OKOU_TEST_PROCESS_CONTAINMENT_CURRENT_GROUP",
                "/vm0-exec/exec-current/workload",
            )
            .args([
                "--user",
                "--map-root-user",
                "--mount",
                "/bin/sh",
                "-c",
                RECOVER_ROOTFS_ON_TMPFS,
            ]);
        let output = common::command_output_with_stdin_timeout(
            &mut command,
            &[],
            Duration::from_secs(30),
            "private rootfs recovery exceeded its budget",
        )
        .await?;
        assert!(
            output.status.success(),
            "{case}: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        let report: DiskCleanupReport = serde_json::from_slice(&output.stdout)?;
        assert_eq!(report.filesystem, DiskCleanupFilesystem::Rootfs);
        assert!(report.available_bytes_before < 64 * 1024 * 1024, "{case}");
        assert_eq!(
            report.permits_retry(),
            case != "unsafe-tmp",
            "{case}: {report:?}"
        );
    }
    Ok(())
}
