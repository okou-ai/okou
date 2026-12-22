use super::*;
#[cfg(target_os = "linux")]
use runner_host::process::{ProcessStatRead, read_process_stat_checked};
#[cfg(target_os = "linux")]
use runner_host::test_fixtures::child_reaping::assert_child_reaped;

#[test]
fn dnsmasq_args_use_wildcard_sockets_with_sandbox_interface_access_control() {
    let args = dnsmasq_args(5353, "vm0-ve-0a-*");

    assert!(args.contains(&"--interface=vm0-ve-0a-*".to_string()));
    assert!(!args.contains(&"--bind-dynamic".to_string()));
    assert!(!args.contains(&"--bind-interfaces".to_string()));
}

#[test]
fn dnsmasq_args_preserve_port_upstream_and_logging_config() {
    let args = dnsmasq_args(5353, "vm0-ve-0a-*");

    assert_eq!(
        args,
        vec![
            "--pid",
            "--fork",
            "--kill-child",
            "--",
            "dnsmasq",
            "--keep-in-foreground",
            "--conf-file=/dev/null",
            "--pid-file=",
            "--user=",
            "--group=",
            "--no-resolv",
            "--port",
            "5353",
            "--interface=vm0-ve-0a-*",
            "--address=/vm0-readiness.invalid/192.0.2.1",
            "--local=/vm0-readiness.invalid/",
            "--server",
            "8.8.8.8",
            "--server",
            "8.8.4.4",
            "--log-queries=extra",
            "--log-facility=-",
        ]
    );
}

#[test]
fn dnsmasq_immediate_exit_error_kind_detects_port_race() {
    let stderr = "dnsmasq: failed to create listening socket for 127.0.0.1: Address already in use";

    assert_eq!(
        dnsmasq_immediate_exit_error_kind(stderr),
        std::io::ErrorKind::AddrInUse
    );
}

#[test]
fn dnsmasq_immediate_exit_error_kind_keeps_non_port_errors_fatal() {
    let stderr = "dnsmasq: failed to create listening socket for 10.200.52.97: Too many open files";

    assert_eq!(
        dnsmasq_immediate_exit_error_kind(stderr),
        std::io::ErrorKind::Other
    );
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn early_child_failure_is_reaped_before_returning() {
    let mut command = tokio::process::Command::new("sh");
    command
        .args([
            "-c",
            "printf 'dnsmasq: Address already in use\\n' >&2; exit 1",
        ])
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    let mut observed_child = None;
    let observation_slot = &mut observed_child;

    let error =
        match try_start_with_grace(command, 5353, NetworkLogManager::new(), |pid| async move {
            let pid = pid.expect("test child should have a process id");
            let starttime = tokio::time::timeout(std::time::Duration::from_secs(2), async {
                loop {
                    match read_process_stat_checked(pid).await {
                        ProcessStatRead::Found(stat) if stat.state == 'Z' => break stat.starttime,
                        ProcessStatRead::Found(_) => tokio::task::yield_now().await,
                        observation => {
                            panic!("cannot observe DNS startup child pid {pid}: {observation:?}")
                        }
                    }
                }
            })
            .await
            .expect("test child should exit before the startup probe");
            *observation_slot = Some((pid, starttime));
        })
        .await
        {
            Ok(_) => panic!("early child failure should not produce a DNS proxy"),
            Err(error) => error,
        };

    assert_eq!(error.kind(), std::io::ErrorKind::AddrInUse);
    assert!(error.to_string().contains("Address already in use"));
    let (pid, starttime) = observed_child.expect("test child identity should be recorded");
    assert_child_reaped("failed DNS startup", pid, starttime).await;
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn missing_namespace_init_fails_startup_and_reaps_the_waiter() {
    let mut command = tokio::process::Command::new("sleep");
    command.arg("60").stderr(Stdio::piped()).kill_on_drop(true);
    let mut waiter = None;
    let slot = &mut waiter;
    let result = try_start_with_grace(command, 5353, NetworkLogManager::new(), |pid| async move {
        let pid = pid.unwrap();
        let stat = runner_host::process::read_process_stat(pid).await.unwrap();
        *slot = Some((pid, stat.starttime));
    })
    .await;

    let error = result.err().expect("an untracked listener must not start");
    assert!(error.to_string().contains("expected one unshare child"));
    let (pid, starttime) = waiter.unwrap();
    assert_child_reaped("failed DNS waiter", pid, starttime).await;
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn stop_waits_for_namespace_init_after_reaping_the_waiter() {
    use std::time::Duration;

    // Model unshare and its single child without requiring CAP_SYS_ADMIN.
    // Hold the child open independently of its parent until we close the pipe.
    let (input, writer) = std::io::pipe().unwrap();
    let mut command = tokio::process::Command::new("sh");
    command
        .args(["-c", "cat >&2; :"])
        .stdin(input)
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    let mut observed_pid = None;
    let slot = &mut observed_pid;
    let proxy = try_start_with_grace(command, 5353, NetworkLogManager::new(), |pid| async move {
        let pid = pid.unwrap();
        let children = format!("/proc/{pid}/task/{pid}/children");
        tokio::time::timeout(Duration::from_secs(2), async {
            while tokio::fs::read_to_string(&children)
                .await
                .unwrap()
                .is_empty()
            {
                tokio::task::yield_now().await;
            }
        })
        .await
        .expect("waiter should fork");
        *slot = Some(pid);
    })
    .await
    .expect("running child should produce a DNS proxy");
    let pid = observed_pid.unwrap();
    let starttime = runner_host::process::read_process_stat(pid)
        .await
        .unwrap()
        .starttime;
    assert_eq!(proxy.port(), 5353);

    let stop = proxy.stop();
    tokio::pin!(stop);
    tokio::time::timeout(Duration::from_secs(2), async {
        loop {
            assert!(futures_util::poll!(&mut stop).is_pending());
            if matches!(
                read_process_stat_checked(pid).await,
                ProcessStatRead::Missing
            ) {
                break;
            }
        }
    })
    .await
    .expect("stop should reap the waiter");
    assert!(futures_util::poll!(&mut stop).is_pending());
    drop(writer);
    tokio::time::timeout(Duration::from_secs(2), stop)
        .await
        .expect("stop should finish once namespace init exits")
        .unwrap();
    assert_child_reaped("stopped DNS proxy", pid, starttime).await;
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn repeated_child_cleanup_start_keeps_stop_joining_the_original_reaper() {
    use runner_host::process::read_process_stat;
    use std::time::Duration;

    let child = tokio::process::Command::new("sleep")
        .arg("60")
        .stderr(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let pid = child.id().unwrap();
    let starttime = read_process_stat(pid).await.unwrap().starttime;
    let mut proxy = DnsProxy::from_test_child(child, NetworkLogManager::new())
        .await
        .unwrap();
    let gate = crate::test_fixtures::ReapGate::new();
    proxy.set_reap_gate(gate.clone());

    proxy.start_child_cleanup();
    proxy.start_child_cleanup();
    tokio::time::timeout(Duration::from_secs(2), gate.entered.notified())
        .await
        .expect("child cleanup should enter its reap gate");
    assert!(matches!(
        tokio::time::timeout(Duration::from_secs(2), proxy.wait())
            .await
            .expect("killed child's monitor should reach EOF")
            .unwrap(),
        DrainableLineReaderExit::Eof {
            during_drain: false,
        },
    ));
    proxy.start_child_cleanup();

    let stop = proxy.stop();
    tokio::pin!(stop);
    assert!(
        futures_util::poll!(&mut stop).is_pending(),
        "stop must still join the original gated reaper after repeated starts",
    );
    gate.release.add_permits(1);
    tokio::time::timeout(Duration::from_secs(2), stop)
        .await
        .expect("stop should finish after releasing the original reaper")
        .unwrap();
    assert_child_reaped("stopped DNS proxy", pid, starttime).await;
}
