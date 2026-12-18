//! Optional, turn-owned context publishers. A slow reader never blocks the agent.
use super::{CliRuntimeConfig, user_env_value};
use serde_json::{Value, json};
use std::collections::HashMap;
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

const MAX_PLAN_STEPS: usize = 64;
const MAX_PLAN_CHARS: usize = 256;
const MAX_PENDING_PLANS: usize = 32;

/// Bound a whole-plan replacement for the live channel. Each item carries its
/// step text under `text` and a `pending`, `in_progress` or `completed` status.
pub(super) fn plan_snapshot(items: &[Value], text: &str) -> Value {
    let mut truncated = items.len() > MAX_PLAN_STEPS;
    let steps: Vec<_> = items
        .iter()
        .take(MAX_PLAN_STEPS)
        .map(|item| {
            let mut step = item[text].clone();
            if let Value::String(text) = &mut step
                && let Some((end, _)) = text.char_indices().nth(MAX_PLAN_CHARS)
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

/// Bound an Antigravity `update_steps` list for the live channel, mapping its
/// five tool statuses (`pending`, `in_progress`, `done`, `skipped`, `failed`)
/// onto the live plan schema's three statuses (`pending`, `inProgress`, `completed`).
pub(super) fn antigravity_plan_snapshot(items: &[Value]) -> Value {
    let mut truncated = items.len() > MAX_PLAN_STEPS;
    let steps: Vec<_> = items
        .iter()
        .take(MAX_PLAN_STEPS)
        .filter_map(|item| {
            let title = item.get("title").and_then(Value::as_str)?;
            let step = match title.char_indices().nth(MAX_PLAN_CHARS) {
                Some((end, _)) => {
                    truncated = true;
                    &title[..end]
                }
                None => title,
            };
            let status = match item.get("status").and_then(Value::as_str) {
                Some("done" | "completed" | "skipped") => "completed",
                Some("in_progress" | "inProgress") => "inProgress",
                // Map `pending`, `failed`, or any unknown future status to `pending`.
                _ => "pending",
            };
            Some(json!({"step": step, "status": status}))
        })
        .collect();
    json!({"steps": steps, "truncated": truncated})
}

// ACP exposes live window usage and main-thread `update_steps` plan calls,
// but no provider-side prompt history. Only aggregate visible bytes and
// bounded plan steps observed in this Run cross this pipe, never raw payloads.
pub(super) struct AcpContext {
    counts: AcpCounts,
    plan: AcpPlan,
    tx: watch::Sender<AcpFrameState>,
    _child: tokio::process::Child,
    _writer: AbortOnDropHandle<()>,
}

struct AcpFrameState {
    context: Value,
    context_seq: u64,
    plan: Option<Value>,
    plan_seq: u64,
}

#[derive(Default)]
struct AcpPlan {
    pending: HashMap<String, Value>,
    plan: Option<Value>,
}

impl AcpPlan {
    fn observe(&mut self, events: &[Value]) -> bool {
        let mut changed = false;
        for block in events
            .iter()
            .filter_map(|event| event.pointer("/message/content")?.as_array())
            .flatten()
        {
            match block.get("type").and_then(Value::as_str) {
                Some("tool_use")
                    if block.get("name").and_then(Value::as_str) == Some("update_steps") =>
                {
                    if let (Some(id), Some(steps)) = (
                        block.get("id").and_then(Value::as_str),
                        block.pointer("/input/steps"),
                    ) && steps.is_array()
                    {
                        if self.pending.len() >= MAX_PENDING_PLANS && !self.pending.contains_key(id)
                        {
                            self.pending.clear();
                        }
                        self.pending.insert(id.to_owned(), steps.clone());
                    }
                }
                Some("tool_result") => {
                    if let Some(id) = block.get("tool_use_id").and_then(Value::as_str)
                        && let Some(steps) = self.pending.remove(id)
                        && block.get("is_error") != Some(&Value::Bool(true))
                        && let Some(items) = steps.as_array()
                    {
                        self.plan = Some(antigravity_plan_snapshot(items));
                        changed = true;
                    }
                }
                _ => {}
            }
        }
        changed
    }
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
        Self::with_child(child, runtime.prompt.len())
    }

    fn with_child(mut child: tokio::process::Child, initial_user_len: usize) -> Option<Self> {
        let mut stdin = child.stdin.take()?;
        let counts = AcpCounts {
            user: initial_user_len,
            ..Default::default()
        };
        let (tx, mut rx) = watch::channel(AcpFrameState {
            context: counts.snapshot(),
            context_seq: 1,
            plan: None,
            plan_seq: 0,
        });
        rx.mark_changed();
        let writer = AbortOnDropHandle::new(tokio::spawn(async move {
            let mut last_context_seq = 0;
            let mut last_plan_seq = 0;
            while rx.changed().await.is_ok() {
                let (next_context, next_plan) = {
                    let state = rx.borrow_and_update();
                    let next_context = (state.context_seq != last_context_seq).then(|| {
                        last_context_seq = state.context_seq;
                        state.context.to_string()
                    });
                    let next_plan = (state.plan_seq != last_plan_seq)
                        .then(|| {
                            last_plan_seq = state.plan_seq;
                            state
                                .plan
                                .as_ref()
                                .map(|plan| json!({"plan": plan}).to_string())
                        })
                        .flatten();
                    (next_context, next_plan)
                };
                if let Some(mut line) = next_context {
                    line.push('\n');
                    if stdin.write_all(line.as_bytes()).await.is_err() {
                        break;
                    }
                }
                if let Some(mut line) = next_plan {
                    line.push('\n');
                    if stdin.write_all(line.as_bytes()).await.is_err() {
                        break;
                    }
                }
            }
        }));
        Some(Self {
            counts,
            plan: AcpPlan::default(),
            tx,
            _child: child,
            _writer: writer,
        })
    }

    pub(super) fn add_user(&mut self, len: usize) {
        self.counts.user += len;
        let snapshot = self.counts.snapshot();
        self.tx.send_modify(|state| {
            state.context = snapshot;
            state.context_seq = state.context_seq.wrapping_add(1);
        });
    }

    pub(super) fn observe(
        &mut self,
        kind: &str,
        update: &serde_json::Map<String, Value>,
        events: &[Value],
    ) {
        self.counts.observe(kind, update, events);
        let context_changed =
            kind == "usage_update" || kind == "agent_message_chunk" || !events.is_empty();
        let plan_changed = self.plan.observe(events);
        if context_changed || plan_changed {
            let next_context = context_changed.then(|| self.counts.snapshot());
            let next_plan = plan_changed.then(|| self.plan.plan.clone()).flatten();
            self.tx.send_modify(|state| {
                if let Some(context) = next_context {
                    state.context = context;
                    state.context_seq = state.context_seq.wrapping_add(1);
                }
                if let Some(plan) = next_plan {
                    state.plan = Some(plan);
                    state.plan_seq = state.plan_seq.wrapping_add(1);
                }
            });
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

    #[test]
    fn antigravity_plan_snapshot_maps_statuses_and_bounds_steps() {
        let long_title = "测".repeat(300);
        let mapped = antigravity_plan_snapshot(&[
            json!({"title": "Inspect", "status": "done"}),
            json!({"title": "Implement", "status": "in_progress"}),
            json!({"title": "Verify", "status": "pending"}),
            json!({"title": "Optional", "status": "skipped"}),
            json!({"title": "Retry", "status": "failed"}),
            json!({"title": long_title, "status": "unknown_future_status"}),
            json!({"status": "done"}),
        ]);
        assert_eq!(mapped["truncated"], true);
        let steps = mapped["steps"].as_array().unwrap();
        assert_eq!(steps.len(), 6);
        assert_eq!(steps[0], json!({"step": "Inspect", "status": "completed"}));
        assert_eq!(
            steps[1],
            json!({"step": "Implement", "status": "inProgress"})
        );
        assert_eq!(steps[2], json!({"step": "Verify", "status": "pending"}));
        assert_eq!(steps[3], json!({"step": "Optional", "status": "completed"}));
        assert_eq!(steps[4], json!({"step": "Retry", "status": "pending"}));
        assert_eq!(steps[5]["step"].as_str().unwrap().chars().count(), 256);
        assert_eq!(steps[5]["status"], "pending");

        let many: Vec<Value> = (0..70)
            .map(|i| json!({"title": format!("Step {i}"), "status": "pending"}))
            .collect();
        let capped = antigravity_plan_snapshot(&many);
        assert_eq!(capped["truncated"], true);
        assert_eq!(capped["steps"].as_array().unwrap().len(), 64);

        let cleared = antigravity_plan_snapshot(&[]);
        assert_eq!(cleared, json!({"steps": [], "truncated": false}));
    }

    #[tokio::test]
    async fn acp_context_publishes_accepted_update_steps_without_dropping_context() {
        use std::process::Stdio;
        use std::time::Duration;
        use tokio::io::{AsyncBufReadExt, BufReader};

        let mut echo = tokio::process::Command::new("cat")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .kill_on_drop(true)
            .spawn()
            .unwrap();
        let mut lines = BufReader::new(echo.stdout.take().unwrap()).lines();
        let mut ctx = AcpContext::with_child(echo, 5).unwrap();

        let next = async |lines: &mut tokio::io::Lines<BufReader<tokio::process::ChildStdout>>| {
            let line = tokio::time::timeout(Duration::from_secs(3), lines.next_line())
                .await
                .unwrap()
                .unwrap()
                .unwrap();
            serde_json::from_str::<Value>(&line).unwrap()
        };

        let initial = next(&mut lines).await;
        assert_eq!(initial["runtime"], "antigravity");
        assert_eq!(initial["bytes"]["user"], 5);

        // Non-update_steps tool must not emit a plan.
        ctx.observe(
            "tool_call",
            &serde_json::Map::new(),
            &[json!({"message":{"content":[
                {"type":"tool_use","id":"tc-other","name":"run_command","input":{"CommandLine":"secret"}},
                {"type":"tool_result","tool_use_id":"tc-other","content":"secret","is_error":false}
            ]}})],
        );
        let after_other = next(&mut lines).await;
        assert_eq!(after_other["runtime"], "antigravity");
        assert!(after_other.get("plan").is_none());

        // Failed update_steps must not publish a plan.
        ctx.observe(
            "tool_call",
            &serde_json::Map::new(),
            &[json!({"message":{"content":[
                {"type":"tool_use","id":"tc-fail","name":"update_steps","input":{"steps":[{"title":"Bad","status":"pending"}]}},
                {"type":"tool_result","tool_use_id":"tc-fail","content":"error","is_error":true}
            ]}})],
        );
        let after_fail = next(&mut lines).await;
        assert_eq!(after_fail["runtime"], "antigravity");
        assert!(after_fail.get("plan").is_none());

        // Accepted update_steps emits both updated context and plan without dropping either.
        ctx.observe(
            "tool_call",
            &serde_json::Map::new(),
            &[json!({"message":{"content":[
                {"type":"tool_use","id":"tc-plan","name":"update_steps","input":{"steps":[
                    {"title":"Read code","status":"done"},
                    {"title":"Ship feature","status":"in_progress"}
                ]}}
            ]}})],
        );
        let _call_ctx = next(&mut lines).await;
        ctx.observe(
            "tool_call_update",
            &serde_json::Map::new(),
            &[json!({"message":{"content":[
                {"type":"tool_result","tool_use_id":"tc-plan","content":"ok","is_error":false}
            ]}})],
        );
        let frame_a = next(&mut lines).await;
        let frame_b = next(&mut lines).await;
        assert_eq!(frame_a["runtime"], "antigravity");
        assert_eq!(
            frame_b,
            json!({"plan":{"steps":[
                {"step":"Read code","status":"completed"},
                {"step":"Ship feature","status":"inProgress"}
            ],"truncated":false}})
        );
        assert!(!frame_b.to_string().contains("secret"));
    }
}
