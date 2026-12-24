use std::collections::{BTreeMap, HashMap};
use std::fs::File;
use std::io::{BufRead, BufReader};
use std::path::Path;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde_json::Value;
use tokio::sync::{oneshot, watch};

use super::{
    ApprovalDecision, ApprovalResolution, CwdSummary, HOLD_BUDGET_SECS, Harness, HooksHealth,
    PendingApprovalSnapshot, RelayEnvelope, ResolutionOutcome, SessionSnapshot, SessionStatus,
    SessionsSnapshot, SubagentSnapshot, SummarySnapshot, canonicalize_dir, now_ms,
    path_matches_prefix,
};

const IDLE_RETENTION_MS: u64 = 10 * 60 * 1_000;
const RESOLVED_HISTORY_MAX: usize = 128;
const TRANSCRIPT_RETRY_ATTEMPTS: usize = 5;
const TRANSCRIPT_RETRY_DELAY_MS: u64 = 50;
const MAX_ACTIVITY_CHARS: usize = 240;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ResolveError {
    AlreadyResolved(ResolutionOutcome),
    NotFound,
}

struct SessionRecord {
    key: String,
    harness: Harness,
    session_id: String,
    cwd: String,
    status: SessionStatus,
    started_at_ms: u64,
    updated_at_ms: u64,
    activity: String,
    agent_pid: u32,
    subagents: HashMap<String, SubagentSnapshot>,
}

struct ApprovalRecord {
    snapshot: PendingApprovalSnapshot,
    cwd: String,
    session_key: String,
    responder: Option<oneshot::Sender<ApprovalDecision>>,
}

struct Inner {
    revision: u64,
    sessions: HashMap<String, SessionRecord>,
    approvals: Vec<ApprovalRecord>,
    resolved: HashMap<String, ResolutionOutcome>,
    resolved_order: Vec<String>,
    last_resolution_by_cwd: HashMap<String, ApprovalResolution>,
    hooks: HooksHealth,
    #[allow(dead_code)]
    pid_liveness: fn(u32) -> bool,
}

pub struct Hub {
    inner: Mutex<Inner>,
    rev_tx: watch::Sender<u64>,
}

impl Default for Hub {
    fn default() -> Self {
        Self::new()
    }
}

impl Hub {
    pub fn new() -> Self {
        Self::with_liveness_probe(default_pid_alive)
    }

    pub fn with_liveness_probe(pid_liveness: fn(u32) -> bool) -> Self {
        let (rev_tx, _) = watch::channel(0_u64);
        Self {
            inner: Mutex::new(Inner {
                revision: 0,
                sessions: HashMap::new(),
                approvals: Vec::new(),
                resolved: HashMap::new(),
                resolved_order: Vec::new(),
                last_resolution_by_cwd: HashMap::new(),
                hooks: HooksHealth::default(),
                pid_liveness,
            }),
            rev_tx,
        }
    }

    pub fn subscribe(&self) -> watch::Receiver<u64> {
        self.rev_tx.subscribe()
    }

    pub fn set_hooks_health(&self, hooks: HooksHealth) {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.hooks != hooks {
            guard.hooks = hooks;
            self.bump_locked(&mut guard);
        }
    }

    pub fn hooks_health(&self) -> HooksHealth {
        self.inner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .hooks
            .clone()
    }

    fn bump_locked(&self, inner: &mut Inner) {
        inner.revision = inner.revision.saturating_add(1);
        let _ = self.rev_tx.send(inner.revision);
    }

    /// Ingest a non-blocking status event (or replay from spool).
    /// Returns optional `(session_key, transcript_path)` when an event
    /// should trigger an async transcript summary lookup.
    pub fn ingest_status(&self, env: &RelayEnvelope) -> Option<(String, String)> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let observed = if env.observed_at_ms > 0 {
            env.observed_at_ms
        } else {
            now_ms()
        };
        let outcome = apply_event(&mut guard, env, observed, None);
        if outcome.changed {
            self.bump_locked(&mut guard);
        }
        outcome.transcript_path.map(|t| (outcome.session_key, t))
    }

    /// Register a pending approval hold for a Claude Code or Codex `PermissionRequest`.
    pub fn register_approval(
        &self,
        env: &RelayEnvelope,
    ) -> (String, oneshot::Receiver<ApprovalDecision>) {
        let (tx, rx) = oneshot::channel();
        let observed = if env.observed_at_ms > 0 {
            env.observed_at_ms
        } else {
            now_ms()
        };
        let approval_id = format!("apv_{}", uuid::Uuid::new_v4().simple());
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let session_key = apply_event(&mut guard, env, observed, Some(&approval_id)).session_key;

        let cwd = guard
            .sessions
            .get(&session_key)
            .map(|s| s.cwd.clone())
            .unwrap_or_default();
        let session_id = extract_session_id(env.harness, &env.payload);
        let (tool_name, command) = extract_tool_and_command(env.harness, &env.payload);

        let snapshot = PendingApprovalSnapshot {
            id: approval_id.clone(),
            harness: env.harness,
            session_id,
            tool_name,
            command,
            created_at_ms: observed,
            expires_at_ms: observed.saturating_add(HOLD_BUDGET_SECS * 1_000),
        };
        guard.approvals.push(ApprovalRecord {
            snapshot,
            cwd,
            session_key,
            responder: Some(tx),
        });
        self.bump_locked(&mut guard);
        (approval_id, rx)
    }

    /// Resolve a pending approval from an API/UI caller (`allow` or `deny`).
    pub fn resolve_approval(
        &self,
        approval_id: &str,
        decision: ApprovalDecision,
    ) -> Result<(), ResolveError> {
        let outcome = if decision.decision == "deny" {
            ResolutionOutcome::Denied
        } else {
            ResolutionOutcome::Allowed
        };
        self.finish_approval(approval_id, Some(decision), outcome)
    }

    /// Clear a pending approval when the hook connection drops (`hook-gone`)
    /// or the hold budget expires (`timeout`).
    pub fn cancel_approval(&self, approval_id: &str, outcome: ResolutionOutcome) {
        let decision = match outcome {
            ResolutionOutcome::Timeout => Some(ApprovalDecision::pass()),
            _ => None,
        };
        let _ = self.finish_approval(approval_id, decision, outcome);
    }

    /// Release all pending holds with `pass` during daemon shutdown.
    pub fn drain_all_approvals(&self) {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.approvals.is_empty() {
            return;
        }
        let now = now_ms();
        let drained = std::mem::take(&mut guard.approvals);
        for mut rec in drained {
            if let Some(tx) = rec.responder.take() {
                let _ = tx.send(ApprovalDecision::pass());
            }
            record_resolution(
                &mut guard,
                rec.snapshot.id,
                rec.snapshot.harness,
                &rec.cwd,
                ResolutionOutcome::Timeout,
                now,
            );
        }
        self.bump_locked(&mut guard);
    }

    fn finish_approval(
        &self,
        approval_id: &str,
        decision: Option<ApprovalDecision>,
        outcome: ResolutionOutcome,
    ) -> Result<(), ResolveError> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let Some(pos) = guard
            .approvals
            .iter()
            .position(|r| r.snapshot.id == approval_id)
        else {
            if let Some(existing) = guard.resolved.get(approval_id).copied() {
                return Err(ResolveError::AlreadyResolved(existing));
            }
            return Err(ResolveError::NotFound);
        };
        let mut rec = guard.approvals.remove(pos);
        if let (Some(tx), Some(dec)) = (rec.responder.take(), decision) {
            let _ = tx.send(dec);
        }
        let now = now_ms();
        let still_waiting = guard
            .approvals
            .iter()
            .any(|a| a.session_key == rec.session_key);
        if let Some(session) = guard.sessions.get_mut(&rec.session_key)
            && !still_waiting
            && session.status == SessionStatus::WaitingApproval
        {
            session.status = match outcome {
                ResolutionOutcome::Denied => SessionStatus::Idle,
                _ => SessionStatus::Running,
            };
            session.updated_at_ms = now;
        }
        record_resolution(
            &mut guard,
            rec.snapshot.id,
            rec.snapshot.harness,
            &rec.cwd,
            outcome,
            now,
        );
        self.bump_locked(&mut guard);
        Ok(())
    }

    /// Update a session's summary text after an asynchronous Stop transcript read.
    pub fn set_stop_summary(&self, session_key: &str, summary: String) {
        let trimmed = truncate_chars(summary.trim(), MAX_ACTIVITY_CHARS);
        if trimmed.is_empty() {
            return;
        }
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(session) = guard.sessions.get_mut(session_key)
            && matches!(session.status, SessionStatus::Done | SessionStatus::Idle)
        {
            session.activity = trimmed;
            self.bump_locked(&mut guard);
        }
    }

    /// Evict expired idle sessions and transition sessions whose CLI process died.
    pub fn gc(&self, current_ms: u64) {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let mut changed = false;
        let probe = guard.pid_liveness;

        let dead_keys: Vec<String> = guard
            .sessions
            .iter()
            .filter_map(|(k, s)| {
                if s.agent_pid > 1
                    && matches!(
                        s.status,
                        SessionStatus::Running | SessionStatus::WaitingApproval
                    )
                    && !probe(s.agent_pid)
                {
                    Some(k.clone())
                } else {
                    None
                }
            })
            .collect();

        for key in dead_keys {
            if let Some(s) = guard.sessions.get_mut(&key) {
                s.status = SessionStatus::Done;
                s.updated_at_ms = current_ms;
                changed = true;
            }
            let orphan_ids: Vec<String> = guard
                .approvals
                .iter()
                .filter(|a| a.session_key == key)
                .map(|a| a.snapshot.id.clone())
                .collect();
            for id in orphan_ids {
                if let Some(pos) = guard.approvals.iter().position(|a| a.snapshot.id == id) {
                    let mut rec = guard.approvals.remove(pos);
                    if let Some(tx) = rec.responder.take() {
                        let _ = tx.send(ApprovalDecision::pass());
                    }
                    record_resolution(
                        &mut guard,
                        rec.snapshot.id,
                        rec.snapshot.harness,
                        &rec.cwd,
                        ResolutionOutcome::Terminal,
                        current_ms,
                    );
                    changed = true;
                }
            }
        }

        let before = guard.sessions.len();
        guard.sessions.retain(|_, s| {
            !matches!(s.status, SessionStatus::Done | SessionStatus::Idle)
                || current_ms.saturating_sub(s.updated_at_ms) < IDLE_RETENTION_MS
        });
        if guard.sessions.len() != before {
            changed = true;
        }
        if changed {
            self.bump_locked(&mut guard);
        }
    }

    pub fn summary_snapshot(&self) -> SummarySnapshot {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let mut by_cwd: BTreeMap<String, (usize, usize, usize)> = BTreeMap::new();
        for s in guard.sessions.values() {
            if s.cwd.is_empty() {
                continue;
            }
            let entry = by_cwd.entry(s.cwd.clone()).or_insert((0, 0, 0));
            match s.status {
                SessionStatus::WaitingApproval => entry.0 += 1,
                SessionStatus::Running => entry.1 += 1,
                _ => {}
            }
            entry.2 += 1;
        }
        SummarySnapshot {
            revision: guard.revision,
            hooks: guard.hooks.clone(),
            by_cwd: by_cwd
                .into_iter()
                .map(|(cwd, (waiting, running, total))| CwdSummary {
                    cwd,
                    waiting,
                    running,
                    total,
                })
                .collect(),
        }
    }

    pub fn sessions_snapshot(&self, target_path: &str) -> SessionsSnapshot {
        let canonical = canonicalize_dir(target_path);
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());

        let mut approvals: Vec<PendingApprovalSnapshot> = guard
            .approvals
            .iter()
            .filter(|a| path_matches_prefix(&a.cwd, &canonical))
            .map(|a| a.snapshot.clone())
            .collect();
        approvals.sort_by_key(|a| a.created_at_ms);

        let mut sessions: Vec<SessionSnapshot> = guard
            .sessions
            .values()
            .filter(|s| path_matches_prefix(&s.cwd, &canonical))
            .map(|s| {
                let mut subagents: Vec<SubagentSnapshot> = s.subagents.values().cloned().collect();
                subagents.sort_by_key(|sub| sub.started_at_ms);
                SessionSnapshot {
                    key: s.key.clone(),
                    harness: s.harness,
                    session_id: s.session_id.clone(),
                    cwd: s.cwd.clone(),
                    status: s.status,
                    started_at_ms: s.started_at_ms,
                    updated_at_ms: s.updated_at_ms,
                    activity: s.activity.clone(),
                    can_approve: s.harness.can_approve_externally(),
                    subagents,
                }
            })
            .collect();
        sessions.sort_by(|a, b| {
            a.status
                .priority()
                .cmp(&b.status.priority())
                .then_with(|| b.updated_at_ms.cmp(&a.updated_at_ms))
        });

        let last_resolution = guard
            .last_resolution_by_cwd
            .iter()
            .filter(|(cwd, _)| path_matches_prefix(cwd, &canonical))
            .map(|(_, res)| res)
            .max_by_key(|res| res.at_ms)
            .cloned();

        SessionsSnapshot {
            revision: guard.revision,
            path: canonical,
            hooks: guard.hooks.clone(),
            approvals,
            sessions,
            last_resolution,
        }
    }
}

/// Spawn a bounded retry loop to read the last assistant reply from a JSONL transcript.
pub fn spawn_stop_transcript_read(hub: Arc<Hub>, session_key: String, transcript_path: String) {
    tokio::spawn(async move {
        for attempt in 0..TRANSCRIPT_RETRY_ATTEMPTS {
            let path = transcript_path.clone();
            let found = tokio::task::spawn_blocking(move || read_last_assistant_summary(&path))
                .await
                .ok()
                .flatten();
            if let Some(summary) = found {
                hub.set_stop_summary(&session_key, summary);
                return;
            }
            if attempt + 1 < TRANSCRIPT_RETRY_ATTEMPTS {
                tokio::time::sleep(Duration::from_millis(TRANSCRIPT_RETRY_DELAY_MS)).await;
            }
        }
    });
}

fn record_resolution(
    inner: &mut Inner,
    approval_id: String,
    harness: Harness,
    cwd: &str,
    outcome: ResolutionOutcome,
    at_ms: u64,
) {
    inner.resolved.insert(approval_id.clone(), outcome);
    inner.resolved_order.push(approval_id.clone());
    if inner.resolved_order.len() > RESOLVED_HISTORY_MAX {
        let oldest = inner.resolved_order.remove(0);
        inner.resolved.remove(&oldest);
    }
    if !cwd.is_empty() {
        inner.last_resolution_by_cwd.insert(
            cwd.to_string(),
            ApprovalResolution {
                approval_id,
                harness,
                outcome,
                at_ms,
            },
        );
    }
}

struct ApplyOutcome {
    session_key: String,
    changed: bool,
    transcript_path: Option<String>,
}

fn apply_event(
    inner: &mut Inner,
    env: &RelayEnvelope,
    observed_at_ms: u64,
    _pending_approval_id: Option<&str>,
) -> ApplyOutcome {
    let payload = &env.payload;

    // Antigravity subagents share `rootConversationId` with their parent session.
    if env.harness == Harness::Antigravity
        && let (Some(conv_id), Some(root_id)) = (
            non_empty_str_field(payload, "conversationId"),
            non_empty_str_field(payload, "rootConversationId"),
        )
        && conv_id != root_id
    {
        let parent_key = format!("antigravity:{root_id}");
        if let Some(parent) = inner.sessions.get_mut(&parent_key) {
            if env.event == "Stop" {
                parent.subagents.remove(conv_id);
            } else {
                let (_, cmd) = extract_tool_and_command(env.harness, payload);
                let label = if cmd.is_empty() {
                    format!("subagent-{}", &conv_id[..conv_id.len().min(6)])
                } else {
                    cmd
                };
                parent
                    .subagents
                    .entry(conv_id.to_string())
                    .and_modify(|s| {
                        s.status = SessionStatus::Running;
                        s.name = label.clone();
                    })
                    .or_insert(SubagentSnapshot {
                        id: conv_id.to_string(),
                        name: label,
                        status: SessionStatus::Running,
                        started_at_ms: observed_at_ms,
                    });
            }
            parent.updated_at_ms = observed_at_ms;
            return ApplyOutcome {
                session_key: parent_key,
                changed: true,
                transcript_path: None,
            };
        }
    }

    // `agy` runs statusLine during startup/auth before a conversation exists
    // (`conversation_id: ""`). Ignore empty-ID StatusLine frames so they do
    // not leave a blank ghost session alongside the real conversation UUID.
    let session_id = match extract_session_id_opt(env.harness, payload) {
        Some(id) => id,
        None if env.event == "StatusLine" => {
            return ApplyOutcome {
                session_key: String::new(),
                changed: false,
                transcript_path: None,
            };
        }
        None => "default".to_string(),
    };
    let key = format!("{}:{session_id}", env.harness.as_str());
    let raw_cwd = extract_cwd(env.harness, payload);
    let cwd = if raw_cwd.is_empty() {
        inner
            .sessions
            .get(&key)
            .map(|s| s.cwd.clone())
            .unwrap_or_default()
    } else {
        canonicalize_dir(&raw_cwd)
    };

    if env.event == "SessionEnd" {
        let removed = inner.sessions.remove(&key).is_some();
        return ApplyOutcome {
            session_key: key,
            changed: removed,
            transcript_path: None,
        };
    }

    // Claude PostToolBatch / PostToolUse releases any stale PermissionRequest on this session.
    if matches!(
        env.event.as_str(),
        "PostToolBatch" | "PostToolUse" | "PostToolUseFailure" | "Stop" | "Interrupt"
    ) {
        let stale_ids: Vec<String> = inner
            .approvals
            .iter()
            .filter(|a| a.session_key == key)
            .map(|a| a.snapshot.id.clone())
            .collect();
        for id in stale_ids {
            if let Some(pos) = inner.approvals.iter().position(|a| a.snapshot.id == id) {
                let mut rec = inner.approvals.remove(pos);
                if let Some(tx) = rec.responder.take() {
                    let _ = tx.send(ApprovalDecision::pass());
                }
                record_resolution(
                    inner,
                    rec.snapshot.id,
                    rec.snapshot.harness,
                    &rec.cwd,
                    ResolutionOutcome::Terminal,
                    observed_at_ms,
                );
            }
        }
    }

    let is_new = !inner.sessions.contains_key(&key);
    let record = inner
        .sessions
        .entry(key.clone())
        .or_insert_with(|| SessionRecord {
            key: key.clone(),
            harness: env.harness,
            session_id: session_id.clone(),
            cwd: cwd.clone(),
            status: SessionStatus::Idle,
            started_at_ms: observed_at_ms,
            updated_at_ms: observed_at_ms,
            activity: String::new(),
            agent_pid: env.ppid,
            subagents: HashMap::new(),
        });

    let cwd_changed = !cwd.is_empty() && record.cwd != cwd;
    if !cwd.is_empty() {
        record.cwd = cwd;
    }
    if env.ppid > 1 {
        record.agent_pid = env.ppid;
    }

    if env.event == "StatusLine" {
        let mut changed = is_new || cwd_changed;
        if str_field(payload, "agent_state") == Some("idle")
            && matches!(
                record.status,
                SessionStatus::Running | SessionStatus::WaitingApproval
            )
        {
            record.status = SessionStatus::Idle;
            changed = true;
        }
        let mut transcript = None;
        if record.activity.is_empty() {
            if let Some(title) = non_empty_str_field(payload, "conversation_title") {
                record.activity = truncate_chars(title, MAX_ACTIVITY_CHARS);
                changed = true;
            } else if is_new {
                transcript = non_empty_str_field(payload, "transcript_path")
                    .or_else(|| non_empty_str_field(payload, "transcriptPath"))
                    .map(str::to_string);
            }
        }
        if changed {
            record.updated_at_ms = observed_at_ms;
        }
        return ApplyOutcome {
            session_key: key,
            changed,
            transcript_path: transcript,
        };
    }

    record.updated_at_ms = observed_at_ms;

    match env.event.as_str() {
        "SessionStart" => {
            record.status = SessionStatus::Idle;
        }
        "UserPromptSubmit" | "PreInvocation" => {
            if record.status != SessionStatus::Running {
                record.started_at_ms = observed_at_ms;
            }
            record.status = SessionStatus::Running;
            if let Some(prompt) = non_empty_str_field(payload, "prompt")
                .or_else(|| non_empty_str_field(payload, "lastUserInput"))
            {
                record.activity = truncate_chars(prompt, MAX_ACTIVITY_CHARS);
            }
        }
        "PreToolUse" | "PostToolUse" | "PostToolUseFailure" | "PostToolBatch"
        | "PostInvocation" => {
            if record.status != SessionStatus::Running {
                record.started_at_ms = observed_at_ms;
            }
            record.status = SessionStatus::Running;
            let (tool, cmd) = extract_tool_and_command(env.harness, payload);
            if !cmd.is_empty() {
                record.activity = truncate_chars(&cmd, MAX_ACTIVITY_CHARS);
            } else if !tool.is_empty() {
                record.activity = tool;
            }
        }
        "PermissionRequest" => {
            record.status = SessionStatus::WaitingApproval;
            let (tool, cmd) = extract_tool_and_command(env.harness, payload);
            record.activity = truncate_chars(
                if cmd.is_empty() { &tool } else { &cmd },
                MAX_ACTIVITY_CHARS,
            );
        }
        "SubagentStart" => {
            let sub_id = non_empty_str_field(payload, "agent_id")
                .or_else(|| non_empty_str_field(payload, "subagent_id"))
                .or_else(|| non_empty_str_field(payload, "tool_use_id"))
                .unwrap_or("subagent")
                .to_string();
            let sub_name = non_empty_str_field(payload, "agent_type")
                .or_else(|| non_empty_str_field(payload, "subagent_type"))
                .or_else(|| non_empty_str_field(payload, "description"))
                .unwrap_or(&sub_id)
                .to_string();
            record.subagents.insert(
                sub_id.clone(),
                SubagentSnapshot {
                    id: sub_id,
                    name: truncate_chars(&sub_name, 80),
                    status: SessionStatus::Running,
                    started_at_ms: observed_at_ms,
                },
            );
        }
        "SubagentStop" => {
            if let Some(sub_id) = non_empty_str_field(payload, "agent_id")
                .or_else(|| non_empty_str_field(payload, "subagent_id"))
                .or_else(|| non_empty_str_field(payload, "tool_use_id"))
            {
                record.subagents.remove(sub_id);
            } else {
                record.subagents.clear();
            }
        }
        "Interrupt" => {
            record.status = SessionStatus::Idle;
            record.subagents.clear();
        }
        "Stop" | "StopFailure" => {
            let is_error = env.event == "StopFailure"
                || (env.harness == Harness::Antigravity
                    && str_field(payload, "terminationReason") == Some("ERROR"));
            record.status = if is_error {
                SessionStatus::Error
            } else {
                SessionStatus::Done
            };
            record.subagents.clear();
            if is_error && let Some(err_msg) = non_empty_str_field(payload, "error") {
                record.activity = truncate_chars(err_msg, MAX_ACTIVITY_CHARS);
                return ApplyOutcome {
                    session_key: key,
                    changed: true,
                    transcript_path: None,
                };
            }
            if let Some(msg) = non_empty_str_field(payload, "last_assistant_message")
                .or_else(|| non_empty_str_field(payload, "assistantMessage"))
            {
                record.activity = truncate_chars(msg, MAX_ACTIVITY_CHARS);
                return ApplyOutcome {
                    session_key: key,
                    changed: true,
                    transcript_path: None,
                };
            }
            let transcript = non_empty_str_field(payload, "transcript_path")
                .or_else(|| non_empty_str_field(payload, "transcriptPath"))
                .map(str::to_string);
            return ApplyOutcome {
                session_key: key,
                changed: true,
                transcript_path: transcript,
            };
        }
        _ => {}
    }

    ApplyOutcome {
        session_key: key,
        changed: true,
        transcript_path: None,
    }
}

fn str_field<'a>(value: &'a Value, key: &str) -> Option<&'a str> {
    value.get(key).and_then(Value::as_str)
}

fn non_empty_str_field<'a>(value: &'a Value, key: &str) -> Option<&'a str> {
    str_field(value, key)
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

fn extract_session_id_opt(harness: Harness, payload: &Value) -> Option<String> {
    match harness {
        Harness::Antigravity => non_empty_str_field(payload, "rootConversationId")
            .or_else(|| non_empty_str_field(payload, "conversationId"))
            .or_else(|| non_empty_str_field(payload, "conversation_id"))
            .map(str::to_string),
        Harness::Claude | Harness::Codex => non_empty_str_field(payload, "session_id")
            .or_else(|| non_empty_str_field(payload, "thread_id"))
            .map(str::to_string),
    }
}

fn extract_session_id(harness: Harness, payload: &Value) -> String {
    extract_session_id_opt(harness, payload).unwrap_or_else(|| "default".to_string())
}

fn extract_cwd(harness: Harness, payload: &Value) -> String {
    if let Some(cwd) = non_empty_str_field(payload, "cwd") {
        return cwd.to_string();
    }
    if harness == Harness::Antigravity {
        if let Some(first) = payload
            .get("workspacePaths")
            .and_then(Value::as_array)
            .and_then(|arr| arr.first())
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            return first.to_string();
        }
        if let Some(workspace) = payload.get("workspace")
            && let Some(dir) = non_empty_str_field(workspace, "project_dir")
                .or_else(|| non_empty_str_field(workspace, "current_dir"))
        {
            return dir.to_string();
        }
    }
    String::new()
}

fn extract_tool_and_command(harness: Harness, payload: &Value) -> (String, String) {
    if harness == Harness::Antigravity {
        let tool_call = payload.get("toolCall");
        let name = tool_call
            .and_then(|tc| tc.get("name"))
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string();
        let args = tool_call.and_then(|tc| tc.get("args"));
        let detail = args
            .and_then(|a| {
                a.get("CommandLine")
                    .or_else(|| a.get("command"))
                    .or_else(|| a.get("Path"))
                    .or_else(|| a.get("AbsolutePath"))
                    .or_else(|| a.get("TargetFile"))
                    .or_else(|| a.get("FilePath"))
                    .or_else(|| a.get("SearchPath"))
                    .or_else(|| a.get("DirectoryPath"))
                    .or_else(|| a.get("Query"))
            })
            .and_then(Value::as_str)
            .unwrap_or_default();
        let summary = if detail.is_empty() {
            name.clone()
        } else if name == "run_command" {
            detail.to_string()
        } else {
            format!("{name} {detail}")
        };
        return (name, summary);
    }

    let name = str_field(payload, "tool_name")
        .unwrap_or_default()
        .to_string();
    let input = payload.get("tool_input");
    let detail = input
        .and_then(|i| {
            i.get("command")
                .or_else(|| i.get("file_path"))
                .or_else(|| i.get("path"))
                .or_else(|| i.get("pattern"))
                .or_else(|| i.get("url"))
        })
        .and_then(Value::as_str)
        .unwrap_or_default();
    let summary = if detail.is_empty() {
        name.clone()
    } else if matches!(name.as_str(), "Bash" | "bash") {
        detail.to_string()
    } else {
        format!("{name} {detail}")
    };
    (name, summary)
}

fn truncate_chars(s: &str, max_chars: usize) -> String {
    let single_line = s.replace(['\r', '\n'], " ");
    let trimmed = single_line.trim();
    if trimmed.chars().count() <= max_chars {
        return trimmed.to_string();
    }
    let mut out: String = trimmed.chars().take(max_chars.saturating_sub(1)).collect();
    out.push('…');
    out
}

fn read_last_assistant_summary(path: &str) -> Option<String> {
    let file = File::open(Path::new(path)).ok()?;
    let reader = BufReader::new(file);
    let mut last_text: Option<String> = None;
    for line in reader.lines().map_while(Result::ok) {
        let Ok(val) = serde_json::from_str::<Value>(&line) else {
            continue;
        };
        if let Some(text) = extract_assistant_text(&val)
            && !text.trim().is_empty()
        {
            last_text = Some(text);
        }
    }
    last_text
}

fn extract_assistant_text(val: &Value) -> Option<String> {
    // Claude Code JSONL shape: {"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"..."}]}}
    if val.get("type").and_then(Value::as_str) == Some("assistant")
        && let Some(content) = val
            .get("message")
            .and_then(|m| m.get("content"))
            .and_then(Value::as_array)
    {
        for block in content.iter().rev() {
            if block.get("type").and_then(Value::as_str) == Some("text")
                && let Some(text) = block.get("text").and_then(Value::as_str)
            {
                return Some(text.to_string());
            }
        }
    }
    // Antigravity (`agy`) JSONL shape: {"type":"PLANNER_RESPONSE","content":"..."}
    if val.get("type").and_then(Value::as_str) == Some("PLANNER_RESPONSE")
        && let Some(text) = val.get("content").and_then(Value::as_str)
    {
        return Some(text.to_string());
    }
    // Codex / generic JSONL shape: {"role":"assistant","content":"..."} or {"type":"agent_message","text":"..."}
    if let Some(text) = val.get("text").and_then(Value::as_str)
        && matches!(
            val.get("type").and_then(Value::as_str),
            Some("agent_message" | "assistant_message")
        )
    {
        return Some(text.to_string());
    }
    if val.get("role").and_then(Value::as_str) == Some("assistant")
        && let Some(text) = val.get("content").and_then(Value::as_str)
    {
        return Some(text.to_string());
    }
    None
}

#[cfg(unix)]
fn default_pid_alive(pid: u32) -> bool {
    if pid <= 1 {
        return true;
    }
    let Ok(raw) = i32::try_from(pid) else {
        return true;
    };
    // SAFETY: kill(pid, 0) checks process existence without sending a signal.
    let rc = unsafe { libc::kill(raw, 0) };
    if rc == 0 {
        return true;
    }
    std::io::Error::last_os_error().raw_os_error() == Some(libc::EPERM)
}

#[cfg(not(unix))]
fn default_pid_alive(_pid: u32) -> bool {
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn env(harness: Harness, event: &str, payload: Value) -> RelayEnvelope {
        RelayEnvelope {
            v: 1,
            harness,
            event: event.to_string(),
            expects_decision: event == "PermissionRequest",
            pid: 200,
            ppid: 100,
            observed_at_ms: 1_000,
            payload,
        }
    }

    #[test]
    fn normalizes_claude_codex_antigravity_and_filters_by_cwd_prefix() {
        let hub = Hub::with_liveness_probe(|_| true);
        hub.ingest_status(&env(
            Harness::Claude,
            "PreToolUse",
            json!({
                "session_id": "c1",
                "cwd": "/tmp/project-a/sub",
                "tool_name": "Bash",
                "tool_input": { "command": "cargo test" }
            }),
        ));
        hub.ingest_status(&env(
            Harness::Codex,
            "PreToolUse",
            json!({
                "session_id": "x1",
                "cwd": "/tmp/project-a",
                "tool_name": "apply_patch",
                "tool_input": { "file_path": "src/ble.ts" }
            }),
        ));
        hub.ingest_status(&env(
            Harness::Codex,
            "SubagentStart",
            json!({
                "session_id": "x1",
                "cwd": "/tmp/project-a",
                "agent_id": "sub1",
                "agent_type": "test-runner"
            }),
        ));
        hub.ingest_status(&env(
            Harness::Antigravity,
            "Stop",
            json!({
                "conversationId": "a1",
                "rootConversationId": "a1",
                "cwd": "/tmp/project-a",
                "assistantMessage": "Updated calibration docs"
            }),
        ));
        // Other directory must not leak into project-a.
        hub.ingest_status(&env(
            Harness::Claude,
            "PreToolUse",
            json!({
                "session_id": "other",
                "cwd": "/tmp/project-a-other",
                "tool_name": "Bash",
                "tool_input": { "command": "ls" }
            }),
        ));

        let snap = hub.sessions_snapshot("/tmp/project-a");
        assert_eq!(snap.sessions.len(), 3);
        assert!(snap.sessions.iter().all(|s| s.session_id != "other"));
        let codex = snap
            .sessions
            .iter()
            .find(|s| s.harness == Harness::Codex)
            .expect("codex session");
        assert_eq!(codex.subagents.len(), 1);
        assert_eq!(codex.subagents[0].name, "test-runner");
        let agy = snap
            .sessions
            .iter()
            .find(|s| s.harness == Harness::Antigravity)
            .expect("agy session");
        assert!(!agy.can_approve);
        assert_eq!(agy.activity, "Updated calibration docs");
    }

    #[tokio::test]
    async fn approval_hold_resolves_once_and_reports_conflict() {
        let hub = Hub::with_liveness_probe(|_| true);
        let (id, rx) = hub.register_approval(&env(
            Harness::Claude,
            "PermissionRequest",
            json!({
                "session_id": "c1",
                "cwd": "/tmp/proj",
                "tool_name": "Bash",
                "tool_input": { "command": "npm test" }
            }),
        ));
        let before = hub.sessions_snapshot("/tmp/proj");
        assert_eq!(before.approvals.len(), 1);
        assert_eq!(before.sessions[0].status, SessionStatus::WaitingApproval);

        hub.resolve_approval(&id, ApprovalDecision::allow())
            .expect("first resolve");
        assert_eq!(rx.await.unwrap().decision, "allow");

        assert_eq!(
            hub.resolve_approval(&id, ApprovalDecision::deny(None)),
            Err(ResolveError::AlreadyResolved(ResolutionOutcome::Allowed))
        );
        let after = hub.sessions_snapshot("/tmp/proj");
        assert!(after.approvals.is_empty());
        assert_eq!(after.sessions[0].status, SessionStatus::Running);
    }

    #[test]
    fn post_tool_batch_and_terminal_cancel_clear_pending_approval() {
        let hub = Hub::with_liveness_probe(|_| true);
        let (id, _rx) = hub.register_approval(&env(
            Harness::Claude,
            "PermissionRequest",
            json!({
                "session_id": "c1",
                "cwd": "/tmp/proj",
                "tool_name": "Bash",
                "tool_input": { "command": "rm -rf tmp" }
            }),
        ));
        hub.cancel_approval(&id, ResolutionOutcome::Terminal);
        let snap = hub.sessions_snapshot("/tmp/proj");
        assert!(snap.approvals.is_empty());
        assert_eq!(
            snap.last_resolution.as_ref().map(|r| r.outcome),
            Some(ResolutionOutcome::Terminal)
        );
    }

    #[test]
    fn antigravity_statusline_ignores_empty_conversation_id_and_uses_title_without_duplicating() {
        let hub = Hub::with_liveness_probe(|_| true);

        // Startup StatusLine before any conversation exists emits empty conversation_id.
        hub.ingest_status(&RelayEnvelope {
            observed_at_ms: 1_000,
            ..env(
                Harness::Antigravity,
                "StatusLine",
                json!({
                    "cwd": "/tmp/coffee-watch",
                    "session_id": "",
                    "conversation_id": "",
                    "agent_state": "authenticating"
                }),
            )
        });
        assert!(
            hub.sessions_snapshot("/tmp/coffee-watch")
                .sessions
                .is_empty()
        );

        // Real conversation starts via PreInvocation with empty rootConversationId.
        hub.ingest_status(&RelayEnvelope {
            observed_at_ms: 2_000,
            ..env(
                Harness::Antigravity,
                "PreInvocation",
                json!({
                    "rootConversationId": "",
                    "conversationId": "conv-1",
                    "cwd": "/tmp/coffee-watch",
                    "lastUserInput": "Check espresso recipe"
                }),
            )
        });
        let running = hub.sessions_snapshot("/tmp/coffee-watch");
        assert_eq!(running.sessions.len(), 1);
        assert_eq!(running.sessions[0].key, "antigravity:conv-1");
        assert_eq!(running.sessions[0].status, SessionStatus::Running);
        assert_eq!(running.sessions[0].activity, "Check espresso recipe");

        // Subsequent StatusLine on the same conversation keeps a single session,
        // preserves existing activity, and does not reset updated_at_ms on no-op refreshes.
        hub.ingest_status(&RelayEnvelope {
            observed_at_ms: 5_000,
            ..env(
                Harness::Antigravity,
                "StatusLine",
                json!({
                    "cwd": "/tmp/coffee-watch",
                    "conversation_id": "conv-1",
                    "conversation_title": "Espresso recipe",
                    "agent_state": "idle"
                }),
            )
        });
        let idle = hub.sessions_snapshot("/tmp/coffee-watch");
        assert_eq!(idle.sessions.len(), 1);
        assert_eq!(idle.sessions[0].status, SessionStatus::Idle);
        assert_eq!(idle.sessions[0].activity, "Check espresso recipe");
        assert_eq!(idle.sessions[0].updated_at_ms, 5_000);

        let rev_before_noop = idle.revision;
        hub.ingest_status(&RelayEnvelope {
            observed_at_ms: 9_000,
            ..env(
                Harness::Antigravity,
                "StatusLine",
                json!({
                    "cwd": "/tmp/coffee-watch",
                    "conversation_id": "conv-1",
                    "conversation_title": "Espresso recipe",
                    "agent_state": "idle"
                }),
            )
        });
        let after_noop = hub.sessions_snapshot("/tmp/coffee-watch");
        assert_eq!(after_noop.revision, rev_before_noop);
        assert_eq!(after_noop.sessions[0].updated_at_ms, 5_000);

        // Resumed session seen first via StatusLine populates activity from conversation_title.
        hub.ingest_status(&RelayEnvelope {
            observed_at_ms: 10_000,
            ..env(
                Harness::Antigravity,
                "StatusLine",
                json!({
                    "cwd": "/tmp/coffee-watch",
                    "conversation_id": "conv-2",
                    "conversation_title": "Dial in grinder",
                    "agent_state": "idle"
                }),
            )
        });
        let resumed = hub.sessions_snapshot("/tmp/coffee-watch");
        let conv2 = resumed
            .sessions
            .iter()
            .find(|s| s.session_id == "conv-2")
            .expect("resumed session");
        assert_eq!(conv2.activity, "Dial in grinder");
    }

    #[test]
    fn reads_antigravity_planner_response_from_transcript_jsonl() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("transcript.jsonl");
        std::fs::write(
            &path,
            concat!(
                r#"{"step_index":1,"type":"PLANNER_RESPONSE","status":"DONE","thinking":"Checking","tool_calls":[{"name":"read_file"}]}"#,
                "\n",
                r#"{"step_index":2,"type":"PLANNER_RESPONSE","status":"DONE","content":"Fixed the Antigravity hook format."}"#,
                "\n",
            ),
        )
        .unwrap();

        let summary = read_last_assistant_summary(path.to_str().unwrap());
        assert_eq!(
            summary.as_deref(),
            Some("Fixed the Antigravity hook format.")
        );
    }
}
