//! Parent-session ACP diagnostics. The spawn tool can return before its child.
use super::super::live_context::{self, AcpCounts, SnapshotPublisher, progress_label};
use crate::cli::CliRuntimeConfig;
use crate::env::Framework;
use crate::workload_containment::WorkloadContainment;
use serde_json::{Map, Value, json};
use std::process::Stdio;
use std::time::Instant;

const MAX_AGENTS: usize = 32;
const MAX_SAFE_INTEGER: u64 = (1 << 53) - 1;

pub(super) struct LiveContext {
    counts: AcpCounts,
    agents: Vec<Agent>,
    publisher: SnapshotPublisher,
}

struct Agent {
    child: String,
    attempt: String,
    session: Option<String>,
    name: Option<String>,
    task: Option<String>,
    activity: Option<&'static str>,
    started: Instant,
    finished: Option<(&'static str, u64)>,
}

fn window(session: &Value) -> Option<u64> {
    let models = &session["models"];
    let current = models["currentModelId"].as_str()?;
    models["availableModels"]
        .as_array()?
        .iter()
        .find(|model| model["modelId"] == current)?
        .pointer("/_meta/totalContextTokens")?
        .as_u64()
        .filter(|size| (1..=MAX_SAFE_INTEGER).contains(size))
}

// Grok splits the latest request's input into three disjoint counters.
// turn_completed.usage also includes earlier calls and child sessions.
fn response_input(usage: &Value) -> Option<u64> {
    usage["input_tokens"]
        .as_u64()?
        .checked_add(usage["cache_read_input_tokens"].as_u64()?)?
        .checked_add(usage["cache_creation_input_tokens"].as_u64()?)
        .filter(|input| *input <= MAX_SAFE_INTEGER)
}

impl LiveContext {
    pub(super) fn start(
        runtime: &CliRuntimeConfig<'_>,
        containment: Option<&WorkloadContainment>,
        session: &Value,
    ) -> Option<Self> {
        let child = live_context::start(
            runtime,
            containment,
            &["publish-acp-context", "--grok"],
            Stdio::piped(),
        )?;
        Self::new(child, runtime.prompt.len(), session)
    }

    fn new(child: tokio::process::Child, user: usize, session: &Value) -> Option<Self> {
        let counts = AcpCounts::new(user, window(session));
        let publisher = SnapshotPublisher::new(child, snapshot(&counts, &[]))?;
        Some(Self {
            counts,
            agents: Vec::new(),
            publisher,
        })
    }

    fn publish(&self) {
        self.publisher
            .tx
            .send_replace(snapshot(&self.counts, &self.agents));
    }

    pub(super) fn add_user(&mut self, bytes: usize) {
        self.counts.user += bytes;
        self.publish();
    }

    // Publish text counts with response_completed, without rebuilding the
    // subagent list on every token.
    pub(super) fn add_text(&mut self, bytes: usize) {
        self.counts.assistant += bytes;
    }

    pub(super) fn discard_text(&mut self, bytes: usize) {
        self.counts.assistant -= bytes;
    }

    pub(super) fn observe_tools(&mut self, events: &[Value]) {
        self.counts.observe_tools(events);
        self.publish();
    }

    pub(super) fn observe_child_tool(&mut self, session: &str, update: &Map<String, Value>) {
        let Some(agent) = self
            .agents
            .iter_mut()
            .find(|agent| agent.finished.is_none() && agent.session.as_deref() == Some(session))
        else {
            return;
        };
        let activity = match update
            .get("_meta")
            .and_then(|m| m.get("x.ai/tool")?.get("kind")?.as_str())
        {
            Some("read" | "search" | "list" | "web_search") => "search",
            Some("execute" | "monitor") => "command",
            Some("edit" | "write") => "editing",
            _ => "tool",
        };
        if agent.activity != Some(activity) {
            agent.activity = Some(activity);
            self.publish();
        }
    }

    pub(super) fn observe(&mut self, session: &str, kind: &str, update: &Map<String, Value>) {
        match kind {
            "response_completed" => {
                self.counts.input = update.get("usage").and_then(response_input)
            }
            "subagent_spawned" | "subagent_finished" => {
                if self.update_agent(session, kind, update).is_none() {
                    return;
                }
            }
            _ => return,
        }
        self.publish();
    }

    fn update_agent(
        &mut self,
        session: &str,
        kind: &str,
        update: &Map<String, Value>,
    ) -> Option<()> {
        let id = |key: &str| {
            update
                .get(key)?
                .as_str()
                .filter(|id| !id.is_empty() && id.len() <= 128)
        };
        let child = id("subagent_id")?;
        let attempt = id("attempt_id")?;
        let existing = self
            .agents
            .iter_mut()
            .find(|agent| agent.child == child && agent.attempt == attempt);
        if kind == "subagent_spawned" {
            if existing.is_some()
                || self.agents.len() >= MAX_AGENTS
                || update.get("parent_session_id")?.as_str()? != session
            {
                return None;
            }
            self.agents.push(Agent {
                child: child.into(),
                attempt: attempt.into(),
                session: id("child_session_id").map(str::to_owned),
                name: update.get("description").and_then(progress_label),
                task: update.get("subagent_type").and_then(progress_label),
                activity: None,
                started: Instant::now(),
                finished: None,
            });
        } else {
            let agent = existing?;
            if agent.finished.is_some() {
                return None;
            }
            let status = match update.get("status")?.as_str()? {
                "completed" => "completed",
                "failed" => "failed",
                "cancelled" => "interrupted",
                _ => return None,
            };
            agent.activity = None;
            agent.finished = Some((status, agent.started.elapsed().as_secs()));
        }
        Some(())
    }
}

fn snapshot(counts: &AcpCounts, agents: &[Agent]) -> Value {
    let subagents: Vec<_> = agents
        .iter()
        .enumerate()
        .map(|(id, agent)| {
            let (status, elapsed) = agent
                .finished
                .unwrap_or_else(|| ("running", agent.started.elapsed().as_secs()));
            json!({
                "id": id, "name": agent.name, "task": agent.task, "status": status,
                "activity": agent.activity, "elapsed": elapsed
            })
        })
        .collect();
    json!({"context": counts.snapshot(Framework::Grok), "subagents": subagents})
}

#[cfg(test)]
mod tests;
