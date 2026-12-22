use std::future::Future;
use std::os::fd::OwnedFd;
use std::process::Stdio;

use rustix::process::{Pid, PidfdFlags, pidfd_open};
use tokio::io::AsyncReadExt;
use tokio::io::unix::AsyncFd;
use tokio_util::sync::CancellationToken;
use tracing::info;

use guest_contracts::dns_readiness::{DNS_READINESS_HOSTNAME, DNS_READINESS_IPV4};

use super::log::tail_stderr;
use super::port::DnsPortReservation;
use crate::network_log_drain::{DrainableLineReaderExit, NetworkLogDrainProducer};
use crate::network_log_manager::NetworkLogManager;
use crate::network_log_process::NetworkLogProcess;

/// Handle to the dnsmasq process and its log monitor.
pub struct DnsProxy {
    process: NetworkLogProcess,
    // Only test proxies run without a private PID namespace.
    init_exit: Option<AsyncFd<OwnedFd>>,
    port: u16,
}

impl DnsProxy {
    /// Await the log monitor task, or pend forever after its completion has
    /// already been consumed.
    pub async fn wait(&mut self) -> Result<DrainableLineReaderExit, tokio::task::JoinError> {
        self.process.wait().await
    }

    /// Start owned child cleanup without waiting for its completion.
    pub fn start_child_cleanup(&mut self) {
        self.process.start_child_cleanup();
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn set_reap_gate(&mut self, gate: crate::test_fixtures::ReapGate) {
        self.process.set_reap_gate(gate);
    }

    /// Stop the DNS proxy and wait for cleanup.
    pub async fn stop(self) -> crate::error::RunnerResult<()> {
        let result = self.process.stop().await;
        // The waiter and stderr can both disappear before the last listener
        // closes. Namespace init exits only after the kernel reaps its workers.
        if let Some(exit) = self.init_exit {
            let _ready = exit.readable().await?;
        }
        result?;
        info!("dns proxy stopped");
        Ok(())
    }

    /// Return the port dnsmasq is listening on.
    pub fn port(&self) -> u16 {
        self.port
    }

    /// Return a clone of the DNS network-log drain producer.
    ///
    /// `NetworkLogDrainCoordinator` uses this to ask the dnsmasq stderr reader
    /// task to drain complete log rows already visible to that task.
    pub fn drain_producer(&self) -> NetworkLogDrainProducer {
        self.process.drain_producer()
    }

    /// Create a noop handle for testing. No `dnsmasq` process is spawned.
    #[cfg(any(test, feature = "test-support"))]
    pub fn noop() -> Self {
        Self::noop_on_port(0)
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn noop_on_port(port: u16) -> Self {
        Self {
            process: NetworkLogProcess::noop("dnsmasq", "dns"),
            init_exit: None,
            port,
        }
    }

    async fn from_started_child(
        mut child: tokio::process::Child,
        init_exit: Option<AsyncFd<OwnedFd>>,
        port: u16,
        network_log_manager: NetworkLogManager,
    ) -> std::io::Result<Self> {
        let Some(stderr) = child.stderr.take() else {
            let _ = child.start_kill();
            let _ = child.wait().await;
            return Err(std::io::Error::other("failed to capture dnsmasq stderr"));
        };

        Ok(Self {
            process: NetworkLogProcess::spawn(
                "dnsmasq",
                "dns",
                Some(child),
                CancellationToken::new(),
                |cancel, drain_rx| tail_stderr(stderr, network_log_manager, cancel, drain_rx),
            ),
            init_exit,
            port,
        })
    }

    #[cfg(any(test, feature = "test-support"))]
    pub async fn from_test_child(
        child: tokio::process::Child,
        network_log_manager: NetworkLogManager,
    ) -> std::io::Result<Self> {
        Self::from_started_child(child, None, 0, network_log_manager).await
    }

    /// Replace the stderr monitor with a task that panics when triggered.
    #[cfg(any(test, feature = "test-support"))]
    pub async fn replace_monitor_with_panic_trigger_for_test(
        &mut self,
    ) -> std::sync::Arc<tokio::sync::Notify> {
        self.process
            .replace_monitor_with_panic_trigger_for_test("dns")
            .await
    }
}

/// Start dnsmasq and spawn a background task to parse its query log.
///
/// dnsmasq listens on a dynamically allocated port and forwards to upstream DNS.
/// The port is reserved before netns setup so iptables can redirect to a stable
/// value, then released immediately before spawning dnsmasq.
pub async fn start_on_reserved_port(
    reservation: DnsPortReservation,
    interface_pattern: String,
    network_log_manager: NetworkLogManager,
) -> std::io::Result<DnsProxy> {
    let port = reservation.port();
    drop(reservation);
    try_start(port, &interface_pattern, network_log_manager).await
}

/// Try to start dnsmasq on the given port. Returns the proxy handle on success.
async fn try_start(
    port: u16,
    interface_pattern: &str,
    network_log_manager: NetworkLogManager,
) -> std::io::Result<DnsProxy> {
    // TCP workers inherit the wildcard listeners. Make dnsmasq PID 1 in a
    // private PID namespace so killing the waiter tears down every worker,
    // including when Runner dies. Keep the host network namespace.
    let mut command = tokio::process::Command::new("unshare");
    command
        .args(dnsmasq_args(port, interface_pattern))
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .kill_on_drop(true);

    // Prevent dnsmasq from creating an unowned wildcard listener if the runner
    // exits during spawn.
    runner_host::parent_death::configure_parent_death_signal(&mut command);

    // Give dnsmasq a moment to bind, then verify it's still running.
    // The waiter propagates dnsmasq startup failures and shares its stderr.
    try_start_with_grace(command, port, network_log_manager, |_| async {
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    })
    .await
}

async fn try_start_with_grace<F, Fut>(
    mut command: tokio::process::Command,
    port: u16,
    network_log_manager: NetworkLogManager,
    startup_grace: F,
) -> std::io::Result<DnsProxy>
where
    F: FnOnce(Option<u32>) -> Fut,
    Fut: Future<Output = ()>,
{
    let mut child = command.spawn()?;

    startup_grace(child.id()).await;
    match child.try_wait() {
        Ok(Some(status)) => {
            let stderr = read_child_stderr(&mut child).await;
            return Err(dnsmasq_immediate_exit_error(status, &stderr));
        }
        Err(e) => {
            let _ = child.kill().await;
            return Err(std::io::Error::other(format!(
                "dnsmasq process check failed: {e}"
            )));
        }
        Ok(None) => {} // still running — good
    }

    let init_exit = match watch_namespace_init(&child).await {
        Ok(exit) => exit,
        Err(error) => {
            let _ = child.kill().await;
            return Err(std::io::Error::other(format!(
                "failed to track dnsmasq namespace init: {error}"
            )));
        }
    };
    let proxy =
        DnsProxy::from_started_child(child, Some(init_exit), port, network_log_manager).await?;
    info!(port, "dns proxy started");
    Ok(proxy)
}

async fn watch_namespace_init(waiter: &tokio::process::Child) -> std::io::Result<AsyncFd<OwnedFd>> {
    let waiter_pid = waiter
        .id()
        .ok_or_else(|| std::io::Error::other("unshare has exited"))?;
    // unshare --fork waits for exactly one child. Pin it before validating
    // its parent so PID reuse cannot make shutdown wait for another process.
    let children =
        tokio::fs::read_to_string(format!("/proc/{waiter_pid}/task/{waiter_pid}/children")).await?;
    let child = children
        .trim()
        .parse::<u32>()
        .map_err(|_| std::io::Error::other("expected one unshare child"))?;
    let pid = i32::try_from(child)
        .ok()
        .and_then(Pid::from_raw)
        .ok_or_else(|| std::io::Error::other("invalid dnsmasq pid"))?;
    let pidfd = pidfd_open(pid, PidfdFlags::empty())?;
    if runner_host::process::read_process_stat(child)
        .await
        .is_none_or(|stat| stat.ppid != waiter_pid)
    {
        return Err(std::io::Error::other("dnsmasq parent changed"));
    }
    // SAFETY: AsyncFd owns the pidfd and it stays fixed until deregistration.
    unsafe { AsyncFd::register(pidfd) }.map_err(std::io::Error::from)
}

fn dnsmasq_immediate_exit_error(status: std::process::ExitStatus, stderr: &str) -> std::io::Error {
    let trimmed = stderr.trim();
    let message = if trimmed.is_empty() {
        format!("dnsmasq exited immediately with {status}")
    } else {
        format!("dnsmasq exited immediately with {status}: {trimmed}")
    };
    std::io::Error::new(dnsmasq_immediate_exit_error_kind(trimmed), message)
}

fn dnsmasq_immediate_exit_error_kind(stderr: &str) -> std::io::ErrorKind {
    if stderr
        .to_ascii_lowercase()
        .contains("address already in use")
    {
        std::io::ErrorKind::AddrInUse
    } else {
        std::io::ErrorKind::Other
    }
}

async fn read_child_stderr(child: &mut tokio::process::Child) -> String {
    let Some(mut stderr) = child.stderr.take() else {
        return String::new();
    };
    let mut output = String::new();
    if stderr.read_to_string(&mut output).await.is_err() {
        return String::new();
    }
    output
}

fn dnsmasq_args(port: u16, interface_pattern: &str) -> Vec<String> {
    vec![
        "--pid".into(),
        "--fork".into(),
        "--kill-child".into(),
        "--".into(),
        "dnsmasq".into(),
        // Debug mode handles TCP inline, blocking UDP until the client closes.
        "--keep-in-foreground".into(),
        // The host config can override even explicit user/group options.
        // dnsmasq 2.91 still reads it with an empty --conf-file=.
        "--conf-file=/dev/null".into(),
        "--pid-file=".into(),
        // Preserve the previous credentials. Changing uid/gid would clear
        // the parent-death signal installed by unshare --kill-child.
        "--user=".into(),
        "--group=".into(),
        "--no-resolv".into(),
        "--port".into(),
        port.to_string(),
        // Keep dnsmasq's default wildcard sockets so VM host-side veth churn
        // cannot rebuild a per-address listener set in its query event loop.
        // --interface still validates the arrival interface for every request.
        format!("--interface={interface_pattern}"),
        format!("--address=/{DNS_READINESS_HOSTNAME}/{DNS_READINESS_IPV4}"),
        format!("--local=/{DNS_READINESS_HOSTNAME}/"),
        "--server".into(),
        "8.8.8.8".into(),
        "--server".into(),
        "8.8.4.4".into(),
        "--log-queries=extra".into(),
        "--log-facility=-".into(),
    ]
}

#[cfg(test)]
mod tests;
