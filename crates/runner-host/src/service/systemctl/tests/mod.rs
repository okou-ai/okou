use std::collections::VecDeque;
use std::os::unix::fs::PermissionsExt;
use std::os::unix::process::ExitStatusExt;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use super::*;
use crate::service::read_unit_config_path_bounded;
use crate::test_support::{ignored_child_test_env_guard_enabled, run_ignored_child_test};

const RETRY_SCENARIO_ENV: &str = "OKOU_RUNNER_HOST_SYSTEMCTL_RETRY_SCENARIO";
const RETRY_MODE_PATH_ENV: &str = "OKOU_RUNNER_HOST_SYSTEMCTL_RETRY_MODE_PATH";
const RETRY_COUNT_PATH_ENV: &str = "OKOU_RUNNER_HOST_SYSTEMCTL_RETRY_COUNT_PATH";
const RETRY_CHILD_TEST: &str = "service::systemctl::tests::systemctl_retry_subprocess_child";

const FAKE_RETRY_SYSTEMCTL: &str = r#"#!/bin/sh
count=0
if [ -r "$OKOU_RUNNER_HOST_SYSTEMCTL_RETRY_COUNT_PATH" ]; then
  IFS= read -r count < "$OKOU_RUNNER_HOST_SYSTEMCTL_RETRY_COUNT_PATH"
fi
count=$((count + 1))
printf '%s\n' "$count" > "$OKOU_RUNNER_HOST_SYSTEMCTL_RETRY_COUNT_PATH.tmp"
mv "$OKOU_RUNNER_HOST_SYSTEMCTL_RETRY_COUNT_PATH.tmp" "$OKOU_RUNNER_HOST_SYSTEMCTL_RETRY_COUNT_PATH"

IFS= read -r mode < "$OKOU_RUNNER_HOST_SYSTEMCTL_RETRY_MODE_PATH"
case "$mode" in
  show-recover)
    if [ "$count" -eq 1 ]; then
      printf '%s\n' 'Failed to get properties: Message recipient disconnected from message bus without replying' >&2
      exit 1
    fi
    printf '%s\n' 'LoadState=loaded' 'ActiveState=active'
    exit 0
    ;;
  cat-recover)
    if [ "$count" -eq 1 ]; then
      printf '%s\n' 'Failed to cat vm0-runner-test.service: Transport endpoint is not connected' >&2
      exit 1
    fi
    printf '%s\n' '[Service]' 'ExecStart=/usr/local/bin/runner start --config /data/runner.yaml'
    exit 0
    ;;
  is-enabled-recover)
    if [ "$count" -eq 1 ]; then
      printf '%s\n' 'Failed to get unit file state for vm0-runner-test.service: Connection reset by peer' >&2
      exit 1
    fi
    printf '%s\n' 'enabled'
    exit 0
    ;;
  always-disconnect)
    printf '%s\n' 'Failed to get properties: Message recipient disconnected from message bus without replying' >&2
    exit 1
    ;;
  nontransient)
    printf '%s\n' 'Failed to get properties: Access denied' >&2
    exit 1
    ;;
  *)
    printf '%s\n' "unexpected mode: $mode" >&2
    exit 2
    ;;
esac
"#;

fn make_output(raw_status: i32, stdout: &[u8], stderr: &[u8]) -> Output {
    Output {
        status: ExitStatus::from_raw(raw_status),
        stdout: stdout.to_vec(),
        stderr: stderr.to_vec(),
    }
}

fn disconnect_output() -> Output {
    make_output(
        0x100,
        b"",
        b"Failed to get properties: Message recipient disconnected from message bus without replying\n",
    )
}

fn active_output() -> Output {
    make_output(0, b"LoadState=loaded\nActiveState=active\n", b"")
}

fn read_count(path: &Path) -> usize {
    std::fs::read_to_string(path)
        .expect("read invocation count")
        .trim()
        .parse()
        .expect("parse invocation count")
}

fn write_fake_systemctl(dir: &Path) -> String {
    let fake_systemctl = dir.join("systemctl");
    std::fs::write(&fake_systemctl, FAKE_RETRY_SYSTEMCTL).expect("write fake systemctl");
    let mut permissions = std::fs::metadata(&fake_systemctl)
        .expect("stat fake systemctl")
        .permissions();
    permissions.set_mode(0o755);
    std::fs::set_permissions(&fake_systemctl, permissions).expect("chmod fake systemctl");
    format!(
        "{}:{}",
        dir.display(),
        std::env::var("PATH").expect("test process PATH must be set")
    )
}

#[test]
fn journalctl_logs_status_allows_successful_exit() {
    let status = ExitStatus::from_raw(0);

    assert!(journalctl_logs_status("vm0-runner-test.service", status).is_ok());
}

#[test]
fn journalctl_logs_status_rejects_failed_exit() {
    let status = ExitStatus::from_raw(0x100);
    let err = journalctl_logs_status("vm0-runner-test.service", status).unwrap_err();

    assert!(
        matches!(err, HostError::Internal(message) if message.contains("journalctl for vm0-runner-test.service exited with"))
    );
}

#[test]
fn journalctl_logs_status_allows_sigpipe() {
    let status = ExitStatus::from_raw(libc::SIGPIPE);

    assert!(journalctl_logs_status("vm0-runner-test.service", status).is_ok());
}

#[tokio::test(start_paused = true)]
async fn readonly_query_retries_transient_disconnect_with_backoff() {
    let start = Instant::now();
    let recorded_offsets = Arc::new(Mutex::new(Vec::new()));
    let mut responses = VecDeque::from([
        disconnect_output(),
        disconnect_output(),
        disconnect_output(),
        active_output(),
    ]);

    let offsets_ref = Arc::clone(&recorded_offsets);
    let output =
        run_readonly_systemctl_query_with_exec(&["show", "vm0-runner-test.service"], || {
            offsets_ref.lock().unwrap().push(start.elapsed());
            let next = responses.pop_front().expect("response queued");
            async move { Ok(next) }
        })
        .await
        .unwrap();

    assert!(output.status.success());
    assert_eq!(
        *recorded_offsets.lock().unwrap(),
        vec![
            Duration::ZERO,
            Duration::from_millis(200),
            Duration::from_millis(700),
            Duration::from_millis(1_700),
        ]
    );
}

#[tokio::test(start_paused = true)]
async fn readonly_query_exhausts_retries_and_returns_last_disconnect_output() {
    let start = Instant::now();
    let mut attempts = 0usize;

    let output =
        run_readonly_systemctl_query_with_exec(&["show", "vm0-runner-test.service"], || {
            attempts += 1;
            async { Ok(disconnect_output()) }
        })
        .await
        .unwrap();

    assert_eq!(attempts, 4);
    assert_eq!(start.elapsed(), Duration::from_millis(1_700));
    assert!(!output.status.success());
    assert!(
        String::from_utf8_lossy(&output.stderr)
            .contains("Message recipient disconnected from message bus without replying")
    );
}

#[tokio::test(start_paused = true)]
async fn readonly_query_fails_immediately_on_nontransient_error() {
    let start = Instant::now();
    let mut attempts = 0usize;

    let output =
        run_readonly_systemctl_query_with_exec(&["show", "vm0-runner-test.service"], || {
            attempts += 1;
            async { Ok(make_output(0x100, b"", b"Access denied\n")) }
        })
        .await
        .unwrap();

    assert_eq!(attempts, 1);
    assert_eq!(start.elapsed(), Duration::ZERO);
    assert!(!output.status.success());
}

#[tokio::test(start_paused = true)]
async fn readonly_bounded_query_stops_retrying_when_remaining_budget_cannot_cover_backoff() {
    let start = Instant::now();
    let recorded_timeouts = Arc::new(Mutex::new(Vec::new()));
    let timeouts_ref = Arc::clone(&recorded_timeouts);

    let outcome = run_readonly_systemctl_query_bounded_with_exec(
        &["show", "vm0-runner-test.service"],
        Duration::from_millis(350),
        |attempt_timeout| {
            let attempt_index = {
                let mut guard = timeouts_ref.lock().unwrap();
                guard.push(attempt_timeout);
                guard.len()
            };
            async move {
                let work = if attempt_index == 1 {
                    Duration::from_millis(20)
                } else {
                    Duration::from_millis(10)
                };
                tokio::time::sleep(work).await;
                Ok(BoundedSystemctlQuery::Completed(disconnect_output()))
            }
        },
    )
    .await
    .unwrap();

    let BoundedSystemctlQuery::Completed(output) = outcome else {
        panic!("expected disconnect output instead of timeout");
    };
    assert!(!output.status.success());
    assert_eq!(
        *recorded_timeouts.lock().unwrap(),
        vec![Duration::from_millis(350), Duration::from_millis(130)]
    );
    assert_eq!(start.elapsed(), Duration::from_millis(230));
}

#[tokio::test(start_paused = true)]
async fn readonly_bounded_query_returns_timeout_without_retrying() {
    let start = Instant::now();
    let mut attempts = 0usize;

    let outcome = run_readonly_systemctl_query_bounded_with_exec(
        &["show", "vm0-runner-test.service"],
        Duration::from_millis(350),
        |attempt_timeout| {
            attempts += 1;
            let current_attempt = attempts;
            async move {
                if current_attempt == 1 {
                    Ok(BoundedSystemctlQuery::Completed(disconnect_output()))
                } else {
                    assert_eq!(attempt_timeout, Duration::from_millis(150));
                    tokio::time::sleep(attempt_timeout).await;
                    Ok(BoundedSystemctlQuery::TimedOut)
                }
            }
        },
    )
    .await
    .unwrap();

    assert!(matches!(outcome, BoundedSystemctlQuery::TimedOut));
    assert_eq!(attempts, 2);
    assert_eq!(start.elapsed(), Duration::from_millis(350));
}

#[tokio::test]
async fn readonly_systemctl_primitives_recover_and_keep_mutating_helper_single_attempt() {
    let dir = tempfile::tempdir().unwrap();
    let path = write_fake_systemctl(dir.path());
    let mode_path = dir.path().join("mode");
    let count_path = dir.path().join("count");

    run_ignored_child_test(
        RETRY_CHILD_TEST,
        (RETRY_SCENARIO_ENV, "suite"),
        &[
            ("PATH", Some(&path)),
            (
                RETRY_MODE_PATH_ENV,
                Some(mode_path.to_str().expect("utf-8 path")),
            ),
            (
                RETRY_COUNT_PATH_ENV,
                Some(count_path.to_str().expect("utf-8 path")),
            ),
        ],
        Duration::from_secs(15),
    )
    .await;
}

#[tokio::test]
#[ignore = "spawned by systemctl retry subprocess test"]
async fn systemctl_retry_subprocess_child() {
    if !ignored_child_test_env_guard_enabled((RETRY_SCENARIO_ENV, "suite")) {
        return;
    }

    let unit = RunnerServiceUnit::from_suffix("test").unwrap();
    let mode_path = PathBuf::from(std::env::var(RETRY_MODE_PATH_ENV).unwrap());
    let count_path = PathBuf::from(std::env::var(RETRY_COUNT_PATH_ENV).unwrap());

    let prepare = |mode: &str| {
        let _ = std::fs::remove_file(&count_path);
        std::fs::write(&mode_path, format!("{mode}\n")).expect("write fake systemctl mode");
    };

    // 1. Unbounded show (`is_unit_active`) recovers on attempt 2.
    prepare("show-recover");
    assert!(is_unit_active(&unit).await.unwrap());
    assert_eq!(read_count(&count_path), 2);

    // 2. Bounded show (`is_unit_active_bounded_query`) recovers on attempt 2.
    prepare("show-recover");
    assert!(matches!(
        is_unit_active_bounded_query(&unit, Duration::from_secs(5))
            .await
            .unwrap(),
        BoundedSystemctlQuery::Completed(true)
    ));
    assert_eq!(read_count(&count_path), 2);

    // 3. Bounded cat (`read_unit_config_path_bounded`) recovers on attempt 2.
    prepare("cat-recover");
    let config = read_unit_config_path_bounded(&unit, Duration::from_secs(5))
        .await
        .unwrap();
    assert!(matches!(
        config,
        BoundedSystemctlQuery::Completed(Some(path)) if path == Path::new("/data/runner.yaml")
    ));
    assert_eq!(read_count(&count_path), 2);

    // 4. Enablement query (`read_unit_enablement`) recovers on attempt 2.
    prepare("is-enabled-recover");
    assert_eq!(
        read_unit_enablement(&unit).await.unwrap(),
        SystemdUnitEnablement::Enabled
    );
    assert_eq!(read_count(&count_path), 2);

    // 5. Non-transient failure fails immediately on attempt 1.
    prepare("nontransient");
    let err = is_unit_active_bounded_query(&unit, Duration::from_secs(5))
        .await
        .unwrap_err()
        .to_string();
    assert!(err.contains("Access denied"), "unexpected error: {err}");
    assert_eq!(read_count(&count_path), 1);

    // 6. Public `run_systemctl_output_bounded` (used by `signal.rs` for `systemctl kill`) never retries.
    prepare("always-disconnect");
    let kill_output = run_systemctl_output_bounded(
        &[
            "kill",
            "--kill-whom=main",
            "--signal=SIGUSR1",
            unit.service_name(),
        ],
        Duration::from_secs(5),
    )
    .await
    .unwrap();
    assert!(!kill_output.status.success());
    assert_eq!(read_count(&count_path), 1);

    // 7. Persistent transient disconnect exhausts 4 attempts and preserves stderr.
    prepare("always-disconnect");
    let err = is_unit_active_bounded_query(&unit, Duration::from_secs(5))
        .await
        .unwrap_err()
        .to_string();
    assert!(
        err.contains("Message recipient disconnected from message bus without replying"),
        "unexpected error: {err}"
    );
    assert_eq!(read_count(&count_path), 4);
}
