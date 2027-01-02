//! Optional, turn-owned context publishers. A slow reader never blocks the agent.
use super::{CliRuntimeConfig, user_env_value};
use crate::env::Framework;
use serde_json::{Value, json};
use tokio::io::AsyncWriteExt;
use tokio::sync::{oneshot, watch};
use tokio_util::task::AbortOnDropHandle;

// The guest and its harness binaries share the image's build pins. Pi is
// embedded in the separately released Okou CLI and publishes its own identity.
fn harness_version(framework: Framework) -> Option<&'static str> {
    match framework {
        Framework::Codex => Some(env!("CODEX_CLI_VERSION")),
        Framework::ClaudeCode => Some(env!("CLAUDE_CODE_VERSION")),
        Framework::Antigravity => Some(env!("AGY_VERSION")),
        Framework::Grok => Some(env!("GROK_VERSION")),
        Framework::Pi => None,
    }
}

pub(super) fn start(
    runtime: &CliRuntimeConfig<'_>,
    containment: Option<&crate::workload_containment::WorkloadContainment>,
    args: &[&str],
    stdin: std::process::Stdio,
) -> Option<tokio::process::Child> {
    if user_env_value(runtime.user_env, "OKOU_SANDBOX_NODE") != "1" {
        return None;
    }
    let mut cmd = tokio::process::Command::new(guest_contracts::okou_cli::OKOU_CLI_LAUNCHER_PATH);
    let values = super::child_env::values_for_runtime(runtime);
    super::child_env::apply_values_to_tokio_command(&mut cmd, &values);
    cmd.env("OKOU_HARNESS_VERSION", harness_version(runtime.framework)?);
    cmd.env(
        "OKOU_ACTIVITY_SNAPSHOT",
        runtime.activity_snapshot_file.as_ref(),
    );
    cmd.arg("remote")
        .args(args)
        .current_dir(crate::paths::CANONICAL_WORKING_DIR)
        .stdin(stdin)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .kill_on_drop(true);
    // A missing or older CLI must never prevent the agent turn from running.
    if let Some(containment) = containment {
        containment.configure_command(&mut cmd).ok()?;
    }
    cmd.spawn().ok()
}

pub(super) fn progress_label(value: &Value) -> Option<String> {
    let text = value.as_str()?.trim();
    (!text.is_empty()).then(|| text.chars().filter(|c| !c.is_control()).take(48).collect())
}

pub(super) struct AcpContext {
    counts: AcpCounts,
    publisher: SnapshotPublisher,
}

pub(super) struct SnapshotPublisher {
    pub(super) tx: watch::Sender<Value>,
    _child: tokio::process::Child,
    _writer: AbortOnDropHandle<()>,
}

impl SnapshotPublisher {
    pub(super) fn new(mut child: tokio::process::Child, initial: Value) -> Option<Self> {
        let mut stdin = child.stdin.take()?;
        let (tx, mut rx) = watch::channel(initial);
        rx.mark_changed();
        let writer = AbortOnDropHandle::new(tokio::spawn(async move {
            while rx.changed().await.is_ok() {
                let mut line = rx.borrow_and_update().to_string();
                line.push('\n');
                if stdin.write_all(line.as_bytes()).await.is_err() {
                    break;
                }
            }
        }));
        Some(Self {
            tx,
            _child: child,
            _writer: writer,
        })
    }
}

#[derive(Default)]
pub(super) struct AcpCounts {
    pub(super) input: Option<u64>,
    pub(super) window: Option<u64>,
    pub(super) user: usize,
    pub(super) assistant: usize,
    calls: usize,
    results: usize,
}

impl AcpCounts {
    pub(super) fn new(user: usize, window: Option<u64>) -> Self {
        Self {
            user,
            window,
            ..Default::default()
        }
    }

    fn observe(&mut self, kind: &str, update: &serde_json::Map<String, Value>, events: &[Value]) {
        if kind == "usage_update"
            && let Some(used) = update.get("used").and_then(Value::as_u64)
            && let Some(size) = update
                .get("size")
                .and_then(Value::as_u64)
                .filter(|v| *v > 0)
        {
            self.input = Some(used);
            self.window = Some(size);
        }
        if kind == "agent_message_chunk"
            && let Some(text) = update
                .get("content")
                .and_then(|v| v.get("text"))
                .and_then(Value::as_str)
        {
            self.assistant += text.len();
        }
        self.observe_tools(events);
    }

    pub(super) fn observe_tools(&mut self, events: &[Value]) {
        for block in events
            .iter()
            .filter_map(|event| event.pointer("/message/content")?.as_array())
            .flatten()
        {
            match block.get("type").and_then(Value::as_str) {
                Some("tool_use") => {
                    self.calls += block
                        .get("input")
                        .map_or(0, |input| input.to_string().len())
                }
                Some("tool_result") => {
                    self.results += block
                        .get("content")
                        .and_then(Value::as_str)
                        .map_or(0, str::len)
                }
                _ => {}
            }
        }
    }

    pub(super) fn snapshot(&self, framework: Framework) -> Value {
        json!({
            "runtime": framework.agent_type(),
            "input": self.input,
            "window": self.window,
            "bytes": {
                "instructions": 0,
                "user": self.user,
                "assistant": self.assistant,
                "calls": self.calls,
                "results": self.results,
            }
        })
    }
}

impl AcpContext {
    pub(super) fn start(
        runtime: &CliRuntimeConfig<'_>,
        containment: Option<&crate::workload_containment::WorkloadContainment>,
        session_id: &str,
        since_ms: Option<u64>,
    ) -> Option<Self> {
        let config_dir = crate::paths::antigravity_config_dir(runtime.home_dir.as_ref());
        let config_dir_str = config_dir.to_str();
        let since_ms_str = since_ms.filter(|&ms| ms > 0).map(|ms| ms.to_string());
        let mut args = vec!["publish-acp-context"];
        if let Some(dir) = config_dir_str
            && !session_id.is_empty()
        {
            args.extend(["--home", dir, "--session", session_id]);
            if let Some(ms) = since_ms_str.as_deref() {
                args.extend(["--since-ms", ms]);
            }
        }
        let child = start(runtime, containment, &args, std::process::Stdio::piped())?;
        let counts = AcpCounts::new(runtime.prompt.len(), None);
        let publisher = SnapshotPublisher::new(child, counts.snapshot(Framework::Antigravity))?;
        Some(Self { counts, publisher })
    }

    pub(super) fn add_user(&mut self, len: usize) {
        self.counts.user += len;
        self.publish();
    }

    fn publish(&self) {
        self.publisher
            .tx
            .send_replace(self.counts.snapshot(Framework::Antigravity));
    }

    pub(super) fn observe(
        &mut self,
        kind: &str,
        update: &serde_json::Map<String, Value>,
        events: &[Value],
    ) {
        self.counts.observe(kind, update, events);
        if kind == "usage_update" || kind == "agent_message_chunk" || !events.is_empty() {
            self.publish();
        }
    }
}

/// A separate, unprivileged process for the whole Run, including all CLI backends.
/// Only the ordinary workload environment crosses this boundary. The proxy resolves
/// its Run token, never the Guest's privileged bootstrap credential.
pub(super) async fn start_node(
    runtime: &CliRuntimeConfig<'_>,
    containment: Option<&crate::workload_containment::WorkloadContainment>,
) -> Option<SandboxNode> {
    if user_env_value(runtime.user_env, "OKOU_TOKEN").is_empty()
        || user_env_value(runtime.user_env, "OKOU_SANDBOX_NODE") != "1"
    {
        return None;
    }
    let run_id = uuid::Uuid::parse_str(&runtime.run_id).ok()?;
    let mut cmd = tokio::process::Command::new(guest_contracts::guest_binary::OKOU_NODE_PATH);
    super::child_env::apply_values_to_tokio_command(
        &mut cmd,
        &super::child_env::values_for_runtime(runtime),
    );
    cmd.arg("sandbox")
        .arg(run_id.to_string())
        .current_dir(crate::paths::CANONICAL_WORKING_DIR)
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .kill_on_drop(true);
    if let Some(containment) = containment {
        containment.configure_command(&mut cmd).ok()?;
    }
    spawn_node(cmd, run_id).await
}

pub(crate) async fn spawn_node(
    mut cmd: tokio::process::Command,
    run_id: uuid::Uuid,
) -> Option<SandboxNode> {
    use std::os::unix::fs::PermissionsExt;
    use tokio::io::AsyncReadExt;

    // Outbound dials bind streams.sock in per-connection tempdirs. Keep their
    // parent in the Guest so a killed node cannot leak them across reuse.
    let scratch = tempfile::Builder::new()
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir_in("/tmp")
        .ok()?;
    let mut child = cmd.env("TMPDIR", scratch.path()).spawn().ok()?;
    let mut ready = child.stdout.take()?;
    if tokio::time::timeout(std::time::Duration::from_secs(2), ready.read_u8())
        .await
        .ok()?
        .ok()?
        != 1
    {
        return None;
    }
    let diagnostic = AbortOnDropHandle::new(tokio::spawn(async move {
        if let Some(failure) = read_host_failure(ready).await {
            guest_telemetry::log_warn!(
                super::LOG_TAG,
                "Thread host stopped: stage={} http_status={:?}",
                failure.stage,
                failure.status
            );
        }
    }));
    Some(SandboxNode {
        child,
        run_id,
        _diagnostic: diagnostic,
        _scratch: scratch,
    })
}

pub(crate) struct SandboxNode {
    pub child: tokio::process::Child,
    run_id: uuid::Uuid,
    _diagnostic: AbortOnDropHandle<()>,
    _scratch: tempfile::TempDir,
}

/// Owns the sandbox node while the Guest prepares and reports the Run result.
#[derive(Default)]
pub struct SandboxNodeShutdown {
    pending: Option<(oneshot::Sender<()>, AbortOnDropHandle<()>)>,
}

pub(crate) async fn stop_node(
    node: Option<SandboxNode>,
    shutdown: Option<&mut SandboxNodeShutdown>,
) {
    let Some(mut node) = node else { return };
    // Signal Run exit immediately, including CLI errors and cancellation.
    drop(node.child.stdin.take());
    let deadline = tokio::time::sleep(std::time::Duration::from_secs(2));
    let (finish, guest_done) = oneshot::channel();
    let reap = node.reap(deadline, guest_done);
    if let Some(shutdown) = shutdown {
        shutdown.pending = Some((finish, AbortOnDropHandle::new(tokio::spawn(reap))));
    } else {
        // Standalone CLI callers own the process until it exits.
        reap.await;
    }
}

impl SandboxNode {
    async fn reap(mut self, deadline: tokio::time::Sleep, guest_done: oneshot::Receiver<()>) {
        use std::os::unix::fs::FileTypeExt;

        let exited = tokio::select! {
            status = self.child.wait() => status.is_ok(),
            () = deadline => false,
            _ = guest_done => false,
        };
        if !exited {
            let _ = self.child.kill().await;
        }
        // A crash or forced exit can beat the node's first poll after EOF.
        let socket = format!("/tmp/okou-node-{}.sock", self.run_id);
        if std::fs::symlink_metadata(&socket).is_ok_and(|m| m.file_type().is_socket()) {
            let _ = std::fs::remove_file(socket);
        }
    }
}

impl SandboxNodeShutdown {
    /// End any remaining network drain as soon as the Run result is ready.
    /// The Runner needs Guest exit for both completion handoff and sandbox reuse.
    pub async fn reap(self) {
        if let Some((finish, task)) = self.pending {
            let _ = finish.send(());
            let _ = task.await;
        }
    }
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct HostFailure {
    stage: String,
    status: Option<u16>,
}

// The unprivileged child may send one bounded diagnostic after readiness.
// Never forward arbitrary process output into Guest logs.
async fn read_host_failure(stdout: impl tokio::io::AsyncRead + Unpin) -> Option<HostFailure> {
    use tokio::io::{AsyncBufReadExt, AsyncReadExt, BufReader};
    let mut line = String::new();
    BufReader::new(stdout.take(128))
        .read_line(&mut line)
        .await
        .ok()?;
    let failure: HostFailure = serde_json::from_str(line.strip_suffix('\n')?).ok()?;
    if !matches!(
        failure.stage.as_str(),
        "register"
            | "bind"
            | "refresh"
            | "assignment"
            | "endpoint"
            | "relay"
            | "realtime-token"
            | "exchange"
            | "presence"
    ) || failure
        .status
        .is_some_and(|status| !(400..600).contains(&status))
    {
        return None;
    }
    Some(failure)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn external_publishers_use_the_installed_harness_version() {
        assert_eq!(
            harness_version(Framework::Codex),
            Some(env!("CODEX_CLI_VERSION"))
        );
        assert_eq!(
            harness_version(Framework::ClaudeCode),
            Some(env!("CLAUDE_CODE_VERSION"))
        );
        assert_eq!(
            harness_version(Framework::Antigravity),
            Some(env!("AGY_VERSION"))
        );
        assert_eq!(harness_version(Framework::Grok), Some(env!("GROK_VERSION")));
        assert_eq!(harness_version(Framework::Pi), None);
    }

    #[tokio::test]
    async fn guest_accepts_only_bounded_thread_diagnostics() {
        let valid = b"{\"stage\":\"refresh\",\"status\":503}\n";
        let error = read_host_failure(&valid[..]).await.unwrap();
        assert_eq!(error.stage, "refresh");
        assert_eq!(error.status, Some(503));
        for invalid in [
            "{\"stage\":\"private data\",\"status\":503}\n".to_string(),
            "{\"stage\":\"bind\",\"message\":\"private data\"}\n".to_string(),
            format!("{}{{\"stage\":\"register\"}}\n", " ".repeat(128)),
        ] {
            assert!(read_host_failure(invalid.as_bytes()).await.is_none());
        }
    }

    #[test]
    fn acp_uses_current_window_and_only_visible_bytes() {
        let mut counts = AcpCounts::default();
        counts.observe(
            "agent_thought_chunk",
            json!({"content":{"text":"private"}}).as_object().unwrap(),
            &[],
        );
        assert_eq!(counts.input, None);
        assert_eq!(counts.assistant, 0);
        counts.observe(
            "usage_update",
            json!({"used":120,"size":1024}).as_object().unwrap(),
            &[],
        );
        counts.observe(
            "agent_message_chunk",
            json!({"content":{"text":"新"}}).as_object().unwrap(),
            &[],
        );
        counts.observe(
            "tool_call_update",
            &serde_json::Map::new(),
            &[json!({"message":{"content":[{"type":"tool_result","content":"private"}]}})],
        );
        counts.observe(
            "usage_update",
            json!({"used":48,"size":1024}).as_object().unwrap(),
            &[],
        );
        assert_eq!(
            counts.snapshot(Framework::Antigravity),
            json!({"runtime":"antigravity","input":48,"window":1024,"bytes":{"user":0,"assistant":3,"results":7,"calls":0,"instructions":0}})
        );
    }
}
