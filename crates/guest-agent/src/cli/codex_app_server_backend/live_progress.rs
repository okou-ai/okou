//! Live diagnostics only. Never feed child events to the run's event sink.
use super::super::live_context::SnapshotPublisher;
use super::ServerNotification;
use guest_contracts::codex_thread_id::canonical_codex_thread_id;
use serde_json::{Value, json};
use std::time::Instant;

const MAX_AGENTS: usize = 32;

pub(super) struct LiveProgress {
    agents: Agents,
    publisher: SnapshotPublisher,
}

impl LiveProgress {
    pub(super) fn new(child: tokio::process::Child) -> Option<Self> {
        Some(Self {
            agents: Agents::default(),
            publisher: SnapshotPublisher::new(child, json!({"subagents":[]}))?,
        })
    }

    // Called only after the main thread and active turn have passed validation.
    // Replace the entire plan, including an explicit empty list. Do not copy
    // explanations or other event fields into the live channel.
    pub(super) fn replace_plan(&self, event: &Value) {
        const MAX_STEPS: usize = 64;
        const MAX_CHARS: usize = 256;
        let Some(plan) = event.get("plan").and_then(Value::as_array) else {
            return;
        };
        let mut truncated = plan.len() > MAX_STEPS;
        let steps: Vec<_> = plan
            .iter()
            .take(MAX_STEPS)
            .map(|item| {
                let mut step = item["step"].clone();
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
        // A fresh frame resets the CLI's elapsed-time baseline for running agents.
        let agents = self.agents.snapshot();
        let plan = json!({"steps": steps, "truncated": truncated});
        self.publisher.tx.send_modify(|snapshot| {
            snapshot["subagents"] = agents;
            snapshot["plan"] = plan;
        });
    }

    pub(super) fn observe(&mut self, notification: &ServerNotification, thread: &str, root: &str) {
        if let Some(params) = notification.params.as_ref()
            && self
                .agents
                .update(&notification.method, params, thread, root)
                .is_some()
        {
            let agents = self.agents.snapshot();
            self.publisher
                .tx
                .send_modify(|snapshot| snapshot["subagents"] = agents);
        }
    }
}

#[derive(Default)]
struct Agents {
    active: Vec<Agent>,
    // The child can start before its parent announces it. Keep only bounded
    // state, never publish it until the parent relationship is known.
    pending: Vec<Agent>,
}

struct Agent {
    thread: String,
    name: Option<String>,
    task: Option<String>,
    turn: Option<String>,
    started: Instant,
    finished: Option<(&'static str, u64)>,
    activity: Option<(String, &'static str)>,
}

fn label(value: &Value) -> Option<String> {
    let text = value.as_str()?.trim().rsplit('/').next()?;
    (!text.is_empty()).then(|| text.chars().filter(|c| !c.is_control()).take(48).collect())
}

impl Agents {
    fn get_or_add(&mut self, thread: String, root: &str) -> Option<&mut Agent> {
        if thread == root {
            return None;
        }
        if let Some(index) = self.active.iter().position(|a| a.thread == thread) {
            return self.active.get_mut(index);
        }
        if self.active.len() >= MAX_AGENTS {
            return None;
        }
        let agent = self
            .pending
            .iter()
            .position(|a| a.thread == thread)
            .map(|i| self.pending.swap_remove(i))
            .unwrap_or_else(|| Agent::new(thread));
        self.active.push(agent);
        self.active.last_mut()
    }

    // An unrelated thread can share the connection. Only a parent link or a
    // subAgentActivity from the known tree establishes membership.
    fn update(&mut self, method: &str, p: &Value, thread: &str, root: &str) -> Option<()> {
        if method == "thread/started" {
            let meta = &p["thread"];
            let parent = canonical_codex_thread_id(meta["parentThreadId"].as_str()?)?;
            if parent != root && !self.active.iter().any(|a| a.thread == parent) {
                return None;
            }
            let agent = self.get_or_add(thread.to_owned(), root)?;
            agent.name = label(&meta["agentNickname"]);
            if agent.task.is_none() {
                agent.task = meta
                    .pointer("/source/subAgent/thread_spawn/agent_path")
                    .and_then(label)
                    .or_else(|| label(&meta["agentRole"]));
            }
            return Some(());
        }
        let item = &p["item"];
        if method == "item/completed" && item["type"] == "subAgentActivity" {
            if thread != root && !self.active.iter().any(|a| a.thread == thread) {
                return None;
            }
            let child = canonical_codex_thread_id(item["agentThreadId"].as_str()?)?;
            let kind = item["kind"].as_str()?;
            let agent = self.get_or_add(child, root)?;
            // Codex attaches the completed child turn ID to this parent item.
            // A follow-up turn may have started before the parent reports it.
            if kind == "completed"
                && let Some(turn) = agent.turn.as_deref()
                && item["id"].as_str()?.strip_prefix("subagent-completed-") != Some(turn)
            {
                return None;
            }
            if let Some(task) = label(&item["agentPath"]) {
                agent.task = Some(task);
            }
            if agent.finished.is_none() {
                match kind {
                    "interrupted" => agent.finish("interrupted"),
                    "completed" => agent.finish("completed"),
                    _ => {}
                }
            }
            return Some(());
        }
        if let Some(agent) = self.active.iter_mut().find(|a| a.thread == thread) {
            return agent.observe(method, p);
        }
        if let Some(agent) = self.pending.iter_mut().find(|a| a.thread == thread) {
            agent.observe(method, p);
        } else if method == "turn/started" && self.pending.len() < MAX_AGENTS {
            let mut agent = Agent::new(thread.to_owned());
            agent.observe(method, p)?;
            self.pending.push(agent);
        }
        None
    }

    fn snapshot(&self) -> Value {
        Value::Array(
            self.active
                .iter()
                .enumerate()
                .map(|(id, a)| {
                    let (status, elapsed) = a
                        .finished
                        .unwrap_or_else(|| ("running", a.started.elapsed().as_secs()));
                    json!({
                        "id": id,
                        "name": a.name,
                        "task": a.task,
                        "status": status,
                        "activity": a.activity.as_ref().map(|(_,kind)|kind),
                        "elapsed": elapsed,
                    })
                })
                .collect(),
        )
    }
}

impl Agent {
    fn new(thread: String) -> Self {
        Self {
            thread,
            name: None,
            task: None,
            turn: None,
            started: Instant::now(),
            finished: None,
            activity: None,
        }
    }

    fn observe(&mut self, method: &str, p: &Value) -> Option<()> {
        let item = &p["item"];
        match method {
            "turn/started" => {
                let turn = p.pointer("/turn/id")?.as_str()?;
                if self.turn.as_deref() == Some(turn) {
                    return None;
                }
                self.turn = Some(turn.to_owned());
                self.started = Instant::now();
                self.finished = None;
                self.activity = None;
            }
            "turn/completed" => {
                let turn = &p["turn"];
                let id = turn["id"].as_str()?;
                if self.turn.as_deref().is_some_and(|t| t != id) {
                    return None;
                }
                self.turn = Some(id.to_owned());
                self.finish(match turn["status"].as_str()? {
                    "completed" => "completed",
                    "failed" => "failed",
                    "interrupted" => "interrupted",
                    _ => return None,
                });
            }
            "item/started" | "item/completed" if self.finished.is_none() => {
                if self.turn.as_deref()? != p["turnId"].as_str()? {
                    return None;
                }
                let id = item["id"].as_str()?;
                if method == "item/started" {
                    let activity = match item["type"].as_str()? {
                        "commandExecution" => "command",
                        "fileChange" => "editing",
                        "webSearch" => "search",
                        "mcpToolCall" | "dynamicToolCall" | "collabAgentToolCall" => "tool",
                        "agentMessage" => "writing",
                        "reasoning" => "thinking",
                        _ => return None,
                    };
                    self.activity = Some((id.to_owned(), activity));
                } else if self.activity.as_ref()?.0 == id {
                    self.activity = None;
                } else {
                    return None;
                }
            }
            _ => return None,
        }
        Some(())
    }

    fn finish(&mut self, status: &'static str) {
        self.activity = None;
        self.finished = Some((status, self.started.elapsed().as_secs()));
    }
}
