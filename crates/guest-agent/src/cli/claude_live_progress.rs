//! Live diagnostics only. Claude Code reports each subagent as a `local_agent`
//! task through `system/task_*` frames on its stream-json output, and the main
//! thread's TodoWrite calls carry the whole plan. Read only labels, lifecycle
//! and todo text, never prompts or other tool input and output.
use super::live_context::{SnapshotPublisher, plan_snapshot};
use serde_json::{Value, json};
use std::time::Instant;

/// Runner feature flag that loads TodoWrite into Claude Code.
pub(super) const LIVE_PROGRESS_FEATURE_FLAG: &str = "agentLiveProgress";
const MAX_AGENTS: usize = 32;

pub(super) struct ClaudeLiveProgress {
    agents: Vec<Agent>,
    // The latest main-thread TodoWrite call, applied once its result succeeds.
    todo: Option<(String, Value)>,
    plan: Option<Value>,
    publisher: SnapshotPublisher,
}

struct Agent {
    task: String,
    run: Option<String>,
    tool_use: Option<String>,
    background: bool,
    name: Option<String>,
    kind: Option<String>,
    started: Instant,
    finished: Option<(&'static str, u64)>,
    activity: Option<&'static str>,
}

fn label(value: &Value) -> Option<String> {
    let text = value.as_str()?.trim();
    (!text.is_empty()).then(|| text.chars().filter(|c| !c.is_control()).take(48).collect())
}

impl ClaudeLiveProgress {
    pub(super) fn new(child: tokio::process::Child) -> Option<Self> {
        Some(Self {
            agents: Vec::new(),
            todo: None,
            plan: None,
            publisher: SnapshotPublisher::new(child, json!({"subagents":[]}))?,
        })
    }

    // A fresh frame also resets the CLI's elapsed-time baseline for running agents.
    pub(super) fn observe(&mut self, event: &Value) {
        if self.update(event).is_some() {
            let mut frame = serde_json::Map::from_iter([("subagents".to_owned(), self.snapshot())]);
            if let Some(plan) = &self.plan {
                frame.insert("plan".to_owned(), plan.clone());
            }
            self.publisher.tx.send_replace(Value::Object(frame));
        }
    }

    // A late frame from an earlier run of a resumed task must not touch the
    // current run.
    fn current(&mut self, event: &Value) -> Option<&mut Agent> {
        let task = event["task_id"].as_str()?;
        let run = event["run_id"].as_str();
        self.agents
            .iter_mut()
            .find(|a| a.task == task && a.run.as_deref() == run)
    }

    fn update(&mut self, event: &Value) -> Option<()> {
        match (event["type"].as_str()?, event["subtype"].as_str()) {
            ("system", Some("task_started")) => {
                if event["task_type"] != "local_agent" || event["ambient"] == true {
                    return None;
                }
                let task = event["task_id"].as_str()?;
                let index = match self.agents.iter().position(|a| a.task == task) {
                    Some(index) => index,
                    None if self.agents.len() < MAX_AGENTS => {
                        self.agents.push(Agent::new(task.to_owned()));
                        self.agents.len() - 1
                    }
                    None => return None,
                };
                self.agents.get_mut(index)?.start(event);
            }
            ("system", Some("task_updated")) => {
                let background = event.pointer("/patch/is_backgrounded")?.as_bool()?;
                self.current(event)?.background = background;
                return None;
            }
            ("system", Some("task_progress")) => {
                let agent = self.current(event)?;
                if agent.finished.is_some() {
                    return None;
                }
                agent.activity = Some(activity(event["last_tool_name"].as_str()?));
            }
            ("system", Some("task_notification")) => {
                let agent = self.current(event)?;
                if agent.finished.is_some() {
                    return None;
                }
                agent.finish(match event["status"].as_str()? {
                    "completed" => "completed",
                    "failed" => "failed",
                    "stopped" => "interrupted",
                    _ => return None,
                });
            }
            // Subagents keep their own todo lists. Only the main plan is shown.
            ("assistant", _) if event["parent_tool_use_id"].is_null() => {
                for block in event.pointer("/message/content")?.as_array()? {
                    if block["type"] == "tool_use"
                        && block["name"] == "TodoWrite"
                        && let (Some(id), Some(todos)) =
                            (block["id"].as_str(), block.pointer("/input/todos"))
                    {
                        self.todo = Some((id.to_owned(), todos.clone()));
                    }
                }
                return None;
            }
            // A foreground spawn always answers its tool call on the main
            // thread, whether or not a task notification follows.
            ("user", _) if event["parent_tool_use_id"].is_null() => {
                let mut changed = false;
                for block in event.pointer("/message/content")?.as_array()? {
                    let Some(id) = block["tool_use_id"].as_str() else {
                        continue;
                    };
                    if self.todo.as_ref().is_some_and(|(todo, _)| todo == id)
                        && let Some((_, todos)) = self.todo.take()
                        && block["is_error"] != true
                        && let Some(todos) = todos.as_array()
                    {
                        self.plan = Some(plan_snapshot(todos, "content"));
                        changed = true;
                    }
                    if let Some(agent) = self
                        .agents
                        .iter_mut()
                        .find(|a| a.finished.is_none() && a.tool_use.as_deref() == Some(id))
                    {
                        if block["is_error"] == true {
                            agent.finish("failed");
                        } else if agent.background {
                            // The tool acknowledged launch. A task notification ends the run.
                            continue;
                        } else {
                            agent.finish("completed");
                        }
                        changed = true;
                    }
                }
                return changed.then_some(());
            }
            _ => return None,
        }
        Some(())
    }

    fn snapshot(&self) -> Value {
        Value::Array(
            self.agents
                .iter()
                .enumerate()
                .map(|(id, a)| {
                    let (status, elapsed) = a
                        .finished
                        .unwrap_or_else(|| ("running", a.started.elapsed().as_secs()));
                    json!({
                        "id": id,
                        "name": a.name,
                        "task": a.kind,
                        "status": status,
                        "activity": a.activity,
                        "elapsed": elapsed,
                    })
                })
                .collect(),
        )
    }
}

fn activity(tool: &str) -> &'static str {
    match tool {
        "Bash" | "PowerShell" | "Monitor" => "command",
        "Edit" | "Write" | "NotebookEdit" => "editing",
        "Grep" | "Glob" | "WebSearch" | "WebFetch" => "search",
        _ => "tool",
    }
}

impl Agent {
    fn new(task: String) -> Self {
        Self {
            task,
            run: None,
            tool_use: None,
            background: false,
            name: None,
            kind: None,
            started: Instant::now(),
            finished: None,
            activity: None,
        }
    }

    // A resumed subagent keeps its task ID and starts a new run.
    fn start(&mut self, event: &Value) {
        self.run = event["run_id"].as_str().map(str::to_owned);
        self.tool_use = event["tool_use_id"].as_str().map(str::to_owned);
        self.background = event["is_backgrounded"] == true;
        if let Some(name) = label(&event["description"]) {
            self.name = Some(name);
        }
        if let Some(kind) = label(&event["subagent_type"]) {
            self.kind = Some(kind);
        }
        self.started = Instant::now();
        self.finished = None;
        self.activity = None;
    }

    fn finish(&mut self, status: &'static str) {
        self.activity = None;
        self.finished = Some((status, self.started.elapsed().as_secs()));
    }
}

#[cfg(test)]
mod tests;
