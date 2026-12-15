//! Optional, turn-owned context publishers. A slow reader never blocks the agent.
use super::{CliRuntimeConfig, user_env_value};
use serde_json::{Value, json};
use tokio::io::AsyncWriteExt;
use tokio::sync::watch;
use tokio_util::task::AbortOnDropHandle;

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

/// Bound a whole-plan replacement for the live channel. Each item carries its
/// step text under `text` and a `pending`, `in_progress` or `completed` status.
pub(super) fn plan_snapshot(items: &[Value], text: &str) -> Value {
    const MAX_STEPS: usize = 64;
    const MAX_CHARS: usize = 256;
    let mut truncated = items.len() > MAX_STEPS;
    let steps: Vec<_> = items
        .iter()
        .take(MAX_STEPS)
        .map(|item| {
            let mut step = item[text].clone();
            if let Value::String(text) = &mut step
                && let Some((end, _)) = text.char_indices().nth(MAX_CHARS)
            {
                text.truncate(end);
                truncated = true;
            }
            let status = &item["status"];
            let status = if status == "in_progress" {
                json!("inProgress")
            } else {
                status.clone()
            };
            json!({"step": step, "status": status})
        })
        .collect();
    json!({"steps": steps, "truncated": truncated})
}

// ACP exposes live window usage, but no provider-side prompt history.
// Only aggregate visible bytes observed in this Run, never the ACP payloads.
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
struct AcpCounts {
    usage: Option<(u64, u64)>,
    user: usize,
    assistant: usize,
    calls: usize,
    results: usize,
}

impl AcpCounts {
    fn observe(&mut self, kind: &str, update: &serde_json::Map<String, Value>, events: &[Value]) {
        if kind == "usage_update"
            && let Some(used) = update.get("used").and_then(Value::as_u64)
            && let Some(size) = update
                .get("size")
                .and_then(Value::as_u64)
                .filter(|v| *v > 0)
        {
            self.usage = Some((used, size));
        }
        if kind == "agent_message_chunk"
            && let Some(text) = update
                .get("content")
                .and_then(|v| v.get("text"))
                .and_then(Value::as_str)
        {
            self.assistant += text.len();
        }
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

    fn snapshot(&self) -> Value {
        json!({
            "runtime": "antigravity",
            "input": self.usage.map(|(used, _)| used),
            "window": self.usage.map(|(_, size)| size),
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
    ) -> Option<Self> {
        let child = start(
            runtime,
            containment,
            &["publish-acp-context"],
            std::process::Stdio::piped(),
        )?;
        let counts = AcpCounts {
            user: runtime.prompt.len(),
            ..Default::default()
        };
        let publisher = SnapshotPublisher::new(child, counts.snapshot())?;
        Some(Self { counts, publisher })
    }

    pub(super) fn add_user(&mut self, len: usize) {
        self.counts.user += len;
        self.publisher.tx.send_replace(self.counts.snapshot());
    }
    pub(super) fn observe(
        &mut self,
        kind: &str,
        update: &serde_json::Map<String, Value>,
        events: &[Value],
    ) {
        self.counts.observe(kind, update, events);
        if kind == "usage_update" || kind == "agent_message_chunk" || !events.is_empty() {
            self.publisher.tx.send_replace(self.counts.snapshot());
        }
    }
}

/// A separate, unprivileged process for the whole Run, including all CLI backends.
/// Only the ordinary workload environment crosses this boundary. The proxy resolves
/// its Run token, never the Guest's privileged bootstrap credential.
pub(super) async fn start_node(
    runtime: &CliRuntimeConfig<'_>,
    containment: Option<&crate::workload_containment::WorkloadContainment>,
) -> Option<tokio::process::Child> {
    use tokio::io::AsyncReadExt;
    if user_env_value(runtime.user_env, "OKOU_TOKEN").is_empty()
        || user_env_value(runtime.user_env, "OKOU_SANDBOX_NODE") != "1"
    {
        return None;
    }
    let mut cmd = tokio::process::Command::new(guest_contracts::guest_binary::OKOU_NODE_PATH);
    super::child_env::apply_values_to_tokio_command(
        &mut cmd,
        &super::child_env::values_for_runtime(runtime),
    );
    cmd.arg("sandbox")
        .arg(runtime.run_id.as_ref())
        .current_dir(crate::paths::CANONICAL_WORKING_DIR)
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .kill_on_drop(true);
    if let Some(containment) = containment {
        containment.configure_command(&mut cmd).ok()?;
    }
    let mut child = cmd.spawn().ok()?;
    let mut ready = child.stdout.take()?;
    if tokio::time::timeout(std::time::Duration::from_secs(2), ready.read_u8())
        .await
        .ok()?
        .ok()?
        != 1
    {
        return None;
    }
    Some(child)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn acp_uses_current_window_and_only_visible_bytes() {
        let mut counts = AcpCounts::default();
        counts.observe(
            "agent_thought_chunk",
            json!({"content":{"text":"private"}}).as_object().unwrap(),
            &[],
        );
        assert_eq!(counts.snapshot()["input"], Value::Null);
        assert_eq!(counts.snapshot()["bytes"]["assistant"], 0);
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
            counts.snapshot(),
            json!({"runtime":"antigravity","input":48,"window":1024,"bytes":{"user":0,"assistant":3,"results":7,"calls":0,"instructions":0}})
        );
    }
}
