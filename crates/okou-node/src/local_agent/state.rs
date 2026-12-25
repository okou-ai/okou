use std::collections::{BTreeMap, HashMap};
use std::fs::File;
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde_json::Value;
use tokio::sync::{oneshot, watch};

use super::{
    ApprovalDecision, ApprovalResolution, CwdSummary, Harness, HooksHealth,
    PendingApprovalSnapshot, RelayEnvelope, ResolutionOutcome, SessionMessagesSnapshot,
    SessionSnapshot, SessionStatus, SessionsSnapshot, SubagentSnapshot, SummarySnapshot,
    TranscriptMessage, TranscriptRole, canonicalize_dir, now_ms, path_matches_prefix,
};

const IDLE_RETENTION_MS: u64 = 10 * 60 * 1_000;
const RESOLVED_HISTORY_MAX: usize = 128;
const TRANSCRIPT_RETRY_ATTEMPTS: usize = 5;
const TRANSCRIPT_RETRY_DELAY_MS: u64 = 50;
const MAX_ACTIVITY_CHARS: usize = 240;
const MAX_MESSAGE_CHARS: usize = 16_000;
const MAX_TRANSCRIPT_TAIL_BYTES: u64 = 256 * 1024;
const MAX_TRANSCRIPT_READ_BYTES: u64 = 512 * 1024;
const ROLLOUT_TAIL_BYTES: u64 = 256 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ResolveError {
    AlreadyResolved(ResolutionOutcome),
    NotFound,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionLookupError {
    NotFound,
    Ambiguous,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionTranscriptTarget {
    pub session: SessionSnapshot,
    pub transcript_path: Option<String>,
}

/// The tool call a permission prompt is about. Subagents run concurrently in one
/// session, so their events must not settle each other's prompts.
#[derive(Debug, Clone, PartialEq)]
struct ToolRequest {
    agent_id: Option<String>,
    tool_name: String,
    input: Value,
}

impl ToolRequest {
    fn from_payload(payload: &Value) -> Self {
        Self {
            agent_id: non_empty_str_field(payload, "agent_id").map(str::to_string),
            tool_name: str_field(payload, "tool_name")
                .unwrap_or_default()
                .to_string(),
            input: payload.get("tool_input").cloned().unwrap_or(Value::Null),
        }
    }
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
    /// Prompts only the terminal can answer: questions, and approvals Okou
    /// passed back.
    terminal_prompts: Vec<ToolRequest>,
    /// The main agent finished its turn; background subagents may still run.
    turn_ended: bool,
    turn_id: Option<String>,
    transcript_path: Option<String>,
}

struct ApprovalRecord {
    request: ToolRequest,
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
    /// Directories whose session list is currently open in an Okou client.
    viewers: Vec<String>,
    pid_liveness: fn(u32) -> bool,
}

/// Running Codex processes: shared daemons, and the directory of each terminal.
#[derive(Debug, Default)]
pub struct CodexTerminals {
    pub daemons: Vec<u32>,
    pub dirs: Vec<String>,
}

/// Marks a directory's session list as open until dropped.
pub struct Viewer {
    hub: Arc<Hub>,
    path: String,
}

impl Drop for Viewer {
    fn drop(&mut self) {
        let mut guard = self.hub.inner.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(pos) = guard.viewers.iter().position(|p| *p == self.path) {
            guard.viewers.swap_remove(pos);
        }
    }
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
                viewers: Vec::new(),
                pid_liveness,
            }),
            rev_tx,
        }
    }

    pub fn subscribe(&self) -> watch::Receiver<u64> {
        self.rev_tx.subscribe()
    }

    pub fn watch(self: &Arc<Self>, target_path: &str) -> Viewer {
        let path = canonicalize_dir(target_path);
        self.inner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .viewers
            .push(path.clone());
        Viewer {
            hub: self.clone(),
            path,
        }
    }

    /// Whether to hold a `PermissionRequest` for an Okou decision. When the hold
    /// hides the terminal prompt, only do so while somebody has the session open
    /// in Okou.
    pub fn can_hold_approval(&self, env: &RelayEnvelope) -> bool {
        if !env.harness.can_approve_externally() {
            return false;
        }
        if !env.blocks_terminal_prompt() {
            return true;
        }
        let cwd = canonicalize_dir(&extract_cwd(env.harness, &env.payload));
        self.inner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .viewers
            .iter()
            .any(|path| path_matches_prefix(&cwd, path))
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
        let outcome = apply_event(&mut guard, env, observed, false);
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
        let session_key = apply_event(&mut guard, env, observed, true).session_key;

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
            expires_at_ms: observed.saturating_add(env.hold_budget_secs() * 1_000),
        };
        guard.approvals.push(ApprovalRecord {
            request: ToolRequest::from_payload(&env.payload),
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
            && session.status == SessionStatus::WaitingApproval
        {
            if outcome == ResolutionOutcome::Timeout {
                // Handed back to the terminal, which is still asking.
                session.terminal_prompts.push(rec.request);
            } else if !still_waiting && session.terminal_prompts.is_empty() {
                session.status = SessionStatus::Running;
            }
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

    /// Drop sessions whose CLI process exited and finished sessions past retention.
    pub fn gc(&self, current_ms: u64) {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let mut changed = false;
        let probe = guard.pid_liveness;

        let dead_keys: Vec<String> = guard
            .sessions
            .values()
            .filter(|s| s.agent_pid > 1 && !probe(s.agent_pid))
            .map(|s| s.key.clone())
            .collect();
        for key in dead_keys {
            guard.sessions.remove(&key);
            release_approvals(&mut guard, &key, current_ms, |_| true);
            changed = true;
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

    pub fn has_sessions(&self) -> bool {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        !guard.sessions.is_empty()
    }

    pub fn has_codex_sessions(&self) -> bool {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.sessions.values().any(|s| s.harness == Harness::Codex)
    }

    /// Codex sessions run in a shared daemon that outlives the terminal, and no
    /// hook fires when the terminal closes. Keep at most as many sessions per
    /// directory as there are terminals open in it, dropping the finished ones.
    pub fn prune_closed_codex_sessions(&self, terminals: &CodexTerminals) {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let mut hosted: Vec<(&str, bool, u64, &str)> = guard
            .sessions
            .values()
            .filter(|s| s.harness == Harness::Codex && terminals.daemons.contains(&s.agent_pid))
            .map(|s| {
                (
                    s.cwd.as_str(),
                    s.is_active(),
                    s.updated_at_ms,
                    s.key.as_str(),
                )
            })
            .collect();
        // Active sessions take the open terminals first, then the most recent.
        hosted.sort_by(|a, b| b.cmp(a));
        let mut seen: HashMap<&str, usize> = HashMap::new();
        let mut closed = Vec::new();
        for (cwd, active, _, key) in hosted {
            let position = seen.entry(cwd).or_insert(0);
            *position += 1;
            let open = terminals.dirs.iter().filter(|dir| *dir == cwd).count();
            if !active && *position > open {
                closed.push(key.to_string());
            }
        }
        if closed.is_empty() {
            return;
        }
        for key in closed {
            guard.sessions.remove(&key);
        }
        self.bump_locked(&mut guard);
    }

    /// Codex runs no hook when a turn fails (for example on an API error), so
    /// read how the active turn ended from its rollout file.
    pub fn sync_codex_turns(&self) {
        let active: Vec<(String, String, String)> = {
            let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard
                .sessions
                .values()
                .filter(|s| s.harness == Harness::Codex && s.is_active())
                .filter_map(|s| {
                    Some((
                        s.key.clone(),
                        s.turn_id.clone()?,
                        s.transcript_path.clone()?,
                    ))
                })
                .collect()
        };
        for (key, turn_id, path) in active {
            let Some(end) = read_codex_turn_end(Path::new(&path), &turn_id) else {
                continue;
            };
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            let Some(session) = guard.sessions.get_mut(&key) else {
                continue;
            };
            // A hook may have moved the session on while the file was read.
            if !session.is_active() || session.turn_id.as_deref() != Some(turn_id.as_str()) {
                continue;
            }
            session.status = end.status;
            if let Some(message) = end.message {
                session.activity = truncate_chars(&message, MAX_ACTIVITY_CHARS);
            }
            session.turn_ended = true;
            session.terminal_prompts.clear();
            session.subagents.clear();
            let now = now_ms();
            session.updated_at_ms = now;
            release_approvals(&mut guard, &key, now, |_| true);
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
            .map(snapshot_session)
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

    /// Resolve a session by exact key (`<harness>:<sessionId>`) or by a unique
    /// raw `sessionId`.
    pub fn lookup_session(
        &self,
        query: &str,
    ) -> Result<SessionTranscriptTarget, SessionLookupError> {
        let trimmed = query.trim();
        if trimmed.is_empty() {
            return Err(SessionLookupError::NotFound);
        }
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(record) = guard.sessions.get(trimmed) {
            return Ok(SessionTranscriptTarget {
                session: snapshot_session(record),
                transcript_path: record.transcript_path.clone(),
            });
        }
        let mut matches = guard
            .sessions
            .values()
            .filter(|record| record.session_id == trimmed);
        let Some(first) = matches.next() else {
            return Err(SessionLookupError::NotFound);
        };
        if matches.next().is_some() {
            return Err(SessionLookupError::Ambiguous);
        }
        Ok(SessionTranscriptTarget {
            session: snapshot_session(first),
            transcript_path: first.transcript_path.clone(),
        })
    }
}

fn snapshot_session(s: &SessionRecord) -> SessionSnapshot {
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

/// Drop the session's pending approvals that `settled` says were answered in the
/// terminal, letting their hooks exit without a decision.
fn release_approvals(
    inner: &mut Inner,
    session_key: &str,
    at_ms: u64,
    settled: impl Fn(&ToolRequest) -> bool,
) {
    let (released, kept) = std::mem::take(&mut inner.approvals)
        .into_iter()
        .partition(|a| a.session_key == session_key && settled(&a.request));
    inner.approvals = kept;
    let released: Vec<ApprovalRecord> = released;
    for mut rec in released {
        if let Some(tx) = rec.responder.take() {
            let _ = tx.send(ApprovalDecision::pass());
        }
        record_resolution(
            inner,
            rec.snapshot.id,
            rec.snapshot.harness,
            &rec.cwd,
            ResolutionOutcome::Terminal,
            at_ms,
        );
    }
}

/// Clear the prompts an event proves are no longer waiting.
fn settle_prompts(inner: &mut Inner, key: &str, event: &str, payload: &Value, at_ms: u64) {
    let source = ToolRequest::from_payload(payload);
    let background = running_background_subagents(payload);
    let settled = |request: &ToolRequest, exact: bool| match event {
        "PostToolUse" | "PostToolUseFailure" => {
            request.agent_id == source.agent_id
                && request.tool_name == source.tool_name
                && (!exact || request.input == source.input)
        }
        "PostToolBatch" | "SubagentStop" => request.agent_id == source.agent_id,
        "UserPromptSubmit" | "StopFailure" => request.agent_id.is_none(),
        "Stop" => request
            .agent_id
            .as_ref()
            .is_none_or(|id| !background.iter().any(|sub| sub.id == *id)),
        "Interrupt" => true,
        _ => false,
    };
    release_approvals(inner, key, at_ms, |request| settled(request, true));
    if let Some(session) = inner.sessions.get_mut(key) {
        // Answering a question changes its input, so match prompts by tool.
        session
            .terminal_prompts
            .retain(|request| !settled(request, false));
    }
}

/// Subagents Claude Code reports as still running when it ends a turn. Background
/// shells are excluded: a dev server would keep the session running forever.
fn running_background_subagents(payload: &Value) -> Vec<SubagentSnapshot> {
    payload
        .get("background_tasks")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter(|task| {
            str_field(task, "type") == Some("subagent")
                && str_field(task, "status") == Some("running")
        })
        .filter_map(|task| {
            let id = non_empty_str_field(task, "id")?;
            Some(SubagentSnapshot {
                id: id.to_string(),
                name: truncate_chars(non_empty_str_field(task, "agent_type").unwrap_or(id), 80),
                status: SessionStatus::Running,
                started_at_ms: 0,
            })
        })
        .collect()
}

struct CodexTurnEnd {
    status: SessionStatus,
    message: Option<String>,
}

fn read_codex_turn_end(path: &Path, turn_id: &str) -> Option<CodexTurnEnd> {
    let mut file = File::open(path).ok()?;
    let len = file.metadata().ok()?.len();
    file.seek(SeekFrom::Start(len.saturating_sub(ROLLOUT_TAIL_BYTES)))
        .ok()?;
    let mut tail = Vec::new();
    file.read_to_end(&mut tail).ok()?;
    String::from_utf8_lossy(&tail)
        .lines()
        .rev()
        .filter_map(|line| serde_json::from_str::<Value>(line).ok())
        .filter(|entry| str_field(entry, "type") == Some("event_msg"))
        .find_map(|entry| {
            let event = entry.get("payload")?;
            if str_field(event, "turn_id") != Some(turn_id) {
                return None;
            }
            match str_field(event, "type")? {
                "task_complete" => {
                    let error = event
                        .get("error")
                        .and_then(|e| non_empty_str_field(e, "message"));
                    Some(match error {
                        Some(raw) => CodexTurnEnd {
                            status: SessionStatus::Error,
                            message: Some(api_error_message(raw)),
                        },
                        None => CodexTurnEnd {
                            status: SessionStatus::Done,
                            message: non_empty_str_field(event, "last_agent_message")
                                .map(str::to_string),
                        },
                    })
                }
                "turn_aborted" => Some(CodexTurnEnd {
                    status: SessionStatus::Idle,
                    message: None,
                }),
                _ => None,
            }
        })
}

/// Codex records the raw API response body; show just its message when present.
fn api_error_message(raw: &str) -> String {
    serde_json::from_str::<Value>(raw)
        .ok()
        .and_then(|body| {
            body.get("error")
                .and_then(|e| non_empty_str_field(e, "message"))
                .map(str::to_string)
        })
        .unwrap_or_else(|| raw.to_string())
}

impl SessionRecord {
    fn is_active(&self) -> bool {
        matches!(
            self.status,
            SessionStatus::Running | SessionStatus::WaitingApproval
        )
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
    held_for_okou: bool,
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
                    let short: String = conv_id.chars().take(6).collect();
                    format!("subagent-{short}")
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
        let cleared = clear_session_approvals(inner, &key, observed_at_ms);
        let removed = inner.sessions.remove(&key).is_some();
        return ApplyOutcome {
            session_key: key,
            changed: removed || cleared,
            transcript_path: None,
        };
    }

    settle_prompts(inner, &key, &env.event, payload, observed_at_ms);
    let held_approval = held_for_okou || inner.approvals.iter().any(|a| a.session_key == key);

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
            terminal_prompts: Vec::new(),
            turn_ended: false,
            turn_id: None,
            transcript_path: None,
        });

    let cwd_changed = !cwd.is_empty() && record.cwd != cwd;
    if !cwd.is_empty() {
        record.cwd = cwd;
    }
    if env.ppid > 1 {
        record.agent_pid = env.ppid;
    }
    if let Some(tp) = non_empty_str_field(payload, "transcript_path")
        .or_else(|| non_empty_str_field(payload, "transcriptPath"))
    {
        record.transcript_path = Some(tp.to_string());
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
    if env.harness == Harness::Codex
        && let Some(turn_id) = non_empty_str_field(payload, "turn_id")
    {
        record.turn_id = Some(turn_id.to_string());
    }
    let from_main_agent = non_empty_str_field(payload, "agent_id").is_none();
    let waiting = held_approval || !record.terminal_prompts.is_empty();

    match env.event.as_str() {
        "SessionStart" => {
            record.status = SessionStatus::Idle;
        }
        "UserPromptSubmit" | "PreInvocation" => {
            if record.status != SessionStatus::Running {
                record.started_at_ms = observed_at_ms;
            }
            record.status = SessionStatus::Running;
            record.turn_ended = false;
            // Claude Code resumes itself with this prompt when a background task ends.
            if let Some(prompt) = non_empty_str_field(payload, "prompt")
                .or_else(|| non_empty_str_field(payload, "lastUserInput"))
                .filter(|prompt| !prompt.starts_with("<task-notification>"))
            {
                record.activity = truncate_chars(prompt, MAX_ACTIVITY_CHARS);
            }
        }
        "PreToolUse" | "PostToolUse" | "PostToolUseFailure" | "PostToolBatch"
        | "PostInvocation" => {
            if env.event == "PreToolUse" && from_main_agent {
                record.turn_ended = false;
            }
            // Hooks are asynchronous: a tool result can arrive after `Stop`.
            if !record.turn_ended || !record.subagents.is_empty() {
                if !record.is_active() {
                    record.started_at_ms = observed_at_ms;
                }
                record.status = SessionStatus::Running;
            }
            let (tool, cmd) = extract_tool_and_command(env.harness, payload);
            if waiting || (record.turn_ended && record.subagents.is_empty()) {
                // Keep showing the prompt, or the final reply.
            } else if !cmd.is_empty() {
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
            if !held_for_okou {
                record
                    .terminal_prompts
                    .push(ToolRequest::from_payload(payload));
            }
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
            if record.turn_ended && record.subagents.is_empty() && record.is_active() {
                record.status = SessionStatus::Done;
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
            record.turn_ended = true;
            if is_error {
                record.status = SessionStatus::Error;
            } else {
                let mut running = HashMap::new();
                for mut sub in running_background_subagents(payload) {
                    sub.started_at_ms = observed_at_ms;
                    let known = record.subagents.remove(&sub.id).unwrap_or(sub);
                    running.insert(known.id.clone(), known);
                }
                record.status = if waiting {
                    SessionStatus::WaitingApproval
                } else if running.is_empty() {
                    SessionStatus::Done
                } else {
                    SessionStatus::Running
                };
                record.subagents = running;
                if waiting {
                    return ApplyOutcome {
                        session_key: key,
                        changed: true,
                        transcript_path: None,
                    };
                }
            }
            // Claude Code's `error` is only a category such as `unknown`; the text
            // shown in the terminal is the last message. `agy` puts the text in `error`.
            let error_text = is_error
                .then(|| non_empty_str_field(payload, "error"))
                .flatten();
            let message = non_empty_str_field(payload, "last_assistant_message")
                .or_else(|| non_empty_str_field(payload, "assistantMessage"));
            let summary = if env.harness == Harness::Antigravity {
                error_text.or(message)
            } else {
                message.or(error_text)
            };
            if let Some(msg) = summary {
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
    match record.status {
        SessionStatus::Running if waiting => record.status = SessionStatus::WaitingApproval,
        SessionStatus::WaitingApproval if !waiting && env.event != "PermissionRequest" => {
            record.status = SessionStatus::Running;
        }
        _ => {}
    }

    ApplyOutcome {
        session_key: key,
        changed: true,
        transcript_path: None,
    }
}

fn clear_session_approvals(inner: &mut Inner, session_key: &str, observed_at_ms: u64) -> bool {
    let stale_ids: Vec<String> = inner
        .approvals
        .iter()
        .filter(|a| a.session_key == session_key)
        .map(|a| a.snapshot.id.clone())
        .collect();
    let cleared = !stale_ids.is_empty();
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
    cleared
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
    if let Some(question) = input
        .and_then(|i| i.get("questions"))
        .and_then(|questions| questions.get(0))
        .and_then(|first| non_empty_str_field(first, "question"))
    {
        return (name, question.to_string());
    }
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

fn truncate_multiline_chars(s: &str, max_chars: usize) -> String {
    let trimmed = s.trim();
    if trimmed.chars().count() <= max_chars {
        return trimmed.to_string();
    }
    let mut out: String = trimmed.chars().take(max_chars.saturating_sub(1)).collect();
    out.push('…');
    out
}

fn is_safe_session_segment(raw: &str) -> bool {
    !raw.is_empty()
        && raw.len() <= 128
        && raw
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}

fn resolve_transcript_path(
    target: &SessionTranscriptTarget,
    home_dir: Option<&Path>,
) -> Option<PathBuf> {
    if let Some(path) = target.transcript_path.as_deref()
        && !path.is_empty()
    {
        return Some(PathBuf::from(path));
    }
    if target.session.harness == Harness::Antigravity
        && is_safe_session_segment(&target.session.session_id)
        && let Some(home) = home_dir
    {
        return Some(
            home.join(".gemini")
                .join("antigravity-cli")
                .join("brain")
                .join(&target.session.session_id)
                .join(".system_generated")
                .join("logs")
                .join("transcript.jsonl"),
        );
    }
    None
}

/// Read the most recent `limit` user/assistant messages from a session's
/// JSONL transcript file (bounded to the trailing 512 KiB window).
pub fn read_session_messages(
    target: &SessionTranscriptTarget,
    limit: usize,
    home_dir: Option<&Path>,
) -> SessionMessagesSnapshot {
    let Some(path) = resolve_transcript_path(target, home_dir) else {
        return SessionMessagesSnapshot {
            session: target.session.clone(),
            transcript_available: false,
            truncated: false,
            messages: Vec::new(),
        };
    };
    let Ok(mut file) = File::open(&path) else {
        return SessionMessagesSnapshot {
            session: target.session.clone(),
            transcript_available: false,
            truncated: false,
            messages: Vec::new(),
        };
    };
    let Some(meta) = file.metadata().ok().filter(std::fs::Metadata::is_file) else {
        return SessionMessagesSnapshot {
            session: target.session.clone(),
            transcript_available: false,
            truncated: false,
            messages: Vec::new(),
        };
    };
    let len = meta.len();
    let seeked = len > MAX_TRANSCRIPT_READ_BYTES;
    if seeked {
        let _ = file.seek(SeekFrom::Start(len - MAX_TRANSCRIPT_READ_BYTES));
    }
    let mut reader = BufReader::new(file.take(MAX_TRANSCRIPT_READ_BYTES));
    if seeked {
        let mut discard = String::new();
        let _ = reader.read_line(&mut discard);
    }
    let mut messages = Vec::new();
    for line in reader.lines().map_while(Result::ok) {
        let Ok(val) = serde_json::from_str::<Value>(&line) else {
            continue;
        };
        if let Some(mut msg) = extract_transcript_message(target.session.harness, &val) {
            msg.text = truncate_multiline_chars(&msg.text, MAX_MESSAGE_CHARS);
            if !msg.text.is_empty() {
                messages.push(msg);
            }
        }
    }
    let dropped = messages.len() > limit;
    if dropped {
        let excess = messages.len() - limit;
        messages.drain(..excess);
    }
    SessionMessagesSnapshot {
        session: target.session.clone(),
        transcript_available: true,
        truncated: seeked || dropped,
        messages,
    }
}

fn extract_content_text(content: &Value, block_types: &[&str]) -> Option<String> {
    if let Some(text) = content.as_str() {
        let trimmed = text.trim();
        return (!trimmed.is_empty()).then(|| trimmed.to_string());
    }
    let arr = content.as_array()?;
    let mut parts = Vec::new();
    for block in arr {
        let Some(kind) = block.get("type").and_then(Value::as_str) else {
            continue;
        };
        if block_types.contains(&kind)
            && let Some(text) = block.get("text").and_then(Value::as_str)
            && !text.trim().is_empty()
        {
            parts.push(text.trim());
        }
    }
    (!parts.is_empty()).then(|| parts.join("\n"))
}

fn extract_transcript_message(harness: Harness, val: &Value) -> Option<TranscriptMessage> {
    match harness {
        Harness::Claude => {
            if val.get("isSidechain").and_then(Value::as_bool) == Some(true)
                || val.get("isMeta").and_then(Value::as_bool) == Some(true)
            {
                return None;
            }
            let role = match val.get("type").and_then(Value::as_str)? {
                "user" => TranscriptRole::User,
                "assistant" => TranscriptRole::Assistant,
                _ => return None,
            };
            let content = val.get("message")?.get("content")?;
            let text = extract_content_text(content, &["text"])?;
            let timestamp = non_empty_str_field(val, "timestamp").map(str::to_string);
            Some(TranscriptMessage {
                role,
                text,
                timestamp,
            })
        }
        Harness::Codex => {
            if val.get("type").and_then(Value::as_str) == Some("response_item") {
                let payload = val.get("payload")?;
                if payload.get("type").and_then(Value::as_str) != Some("message") {
                    return None;
                }
                let role = match payload.get("role").and_then(Value::as_str)? {
                    "user" => TranscriptRole::User,
                    "assistant" => TranscriptRole::Assistant,
                    _ => return None,
                };
                let content = payload.get("content")?;
                let text = extract_content_text(content, &["input_text", "output_text", "text"])?;
                let timestamp = non_empty_str_field(val, "timestamp").map(str::to_string);
                return Some(TranscriptMessage {
                    role,
                    text,
                    timestamp,
                });
            }
            if let Some(role_str) = val.get("role").and_then(Value::as_str)
                && let Some(text) = non_empty_str_field(val, "content")
            {
                let role = match role_str {
                    "user" => TranscriptRole::User,
                    "assistant" => TranscriptRole::Assistant,
                    _ => return None,
                };
                let timestamp = non_empty_str_field(val, "timestamp").map(str::to_string);
                return Some(TranscriptMessage {
                    role,
                    text: text.to_string(),
                    timestamp,
                });
            }
            if matches!(
                val.get("type").and_then(Value::as_str),
                Some("agent_message" | "assistant_message")
            ) && let Some(text) = non_empty_str_field(val, "text")
            {
                let timestamp = non_empty_str_field(val, "timestamp").map(str::to_string);
                return Some(TranscriptMessage {
                    role: TranscriptRole::Assistant,
                    text: text.to_string(),
                    timestamp,
                });
            }
            None
        }
        Harness::Antigravity => {
            let role = match val.get("type").and_then(Value::as_str)? {
                "USER_INPUT" => TranscriptRole::User,
                "PLANNER_RESPONSE" => TranscriptRole::Assistant,
                _ => return None,
            };
            let text = non_empty_str_field(val, "content")?.to_string();
            let timestamp = non_empty_str_field(val, "created_at").map(str::to_string);
            Some(TranscriptMessage {
                role,
                text,
                timestamp,
            })
        }
    }
}

fn read_last_assistant_summary(path: &str) -> Option<String> {
    let mut file = File::open(Path::new(path)).ok()?;
    let len = file.metadata().ok().map_or(0, |m| m.len());
    let seeked = len > MAX_TRANSCRIPT_TAIL_BYTES;
    if seeked {
        let _ = file.seek(SeekFrom::Start(len - MAX_TRANSCRIPT_TAIL_BYTES));
    }
    let mut reader = BufReader::new(file);
    if seeked {
        // Discard the partial first line after seeking into the tail window.
        let mut discard = String::new();
        let _ = reader.read_line(&mut discard);
    }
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

    #[tokio::test]
    async fn session_end_releases_pending_approvals_and_handles_non_ascii_subagent_id() {
        let hub = Hub::with_liveness_probe(|_| true);
        let (_id, rx) = hub.register_approval(&env(
            Harness::Claude,
            "PermissionRequest",
            json!({
                "session_id": "c-end",
                "cwd": "/tmp/proj",
                "tool_name": "Bash",
                "tool_input": { "command": "echo hi" }
            }),
        ));
        hub.ingest_status(&env(
            Harness::Claude,
            "SessionEnd",
            json!({
                "session_id": "c-end",
                "cwd": "/tmp/proj"
            }),
        ));
        assert_eq!(rx.await.unwrap().decision, "pass");
        let snap = hub.sessions_snapshot("/tmp/proj");
        assert!(snap.approvals.is_empty());
        assert!(snap.sessions.is_empty());

        // Non-ASCII Antigravity subagent conversationId must not panic on UTF-8 slicing.
        hub.ingest_status(&env(
            Harness::Antigravity,
            "PreInvocation",
            json!({
                "conversationId": "root-1",
                "rootConversationId": "root-1",
                "cwd": "/tmp/proj"
            }),
        ));
        hub.ingest_status(&env(
            Harness::Antigravity,
            "PreToolUse",
            json!({
                "conversationId": "中文会话标识很长",
                "rootConversationId": "root-1",
                "cwd": "/tmp/proj"
            }),
        ));
        let agy_snap = hub.sessions_snapshot("/tmp/proj");
        assert_eq!(agy_snap.sessions.len(), 1);
        assert_eq!(agy_snap.sessions[0].subagents.len(), 1);
        assert_eq!(
            agy_snap.sessions[0].subagents[0].name,
            "subagent-中文会话标识"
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

    fn claude(hub: &Hub, event: &str, mut payload: Value) {
        payload["session_id"] = json!("c1");
        payload["cwd"] = json!("/tmp/proj");
        hub.ingest_status(&env(Harness::Claude, event, payload));
    }

    fn only_session(hub: &Hub) -> SessionSnapshot {
        let mut sessions = hub.sessions_snapshot("/tmp/proj").sessions;
        assert_eq!(sessions.len(), 1);
        sessions.remove(0)
    }

    #[test]
    fn claude_api_failure_shows_the_terminal_message_not_its_category() {
        let hub = Hub::with_liveness_probe(|_| true);
        claude(
            &hub,
            "StopFailure",
            json!({
                "error": "unknown",
                "last_assistant_message": "API Error: 400 bad request"
            }),
        );
        let session = only_session(&hub);
        assert_eq!(session.status, SessionStatus::Error);
        assert_eq!(session.activity, "API Error: 400 bad request");
    }

    #[tokio::test]
    async fn parallel_subagent_does_not_settle_another_subagents_approval() {
        let hub = Hub::with_liveness_probe(|_| true);
        let write = json!({ "file_path": "/tmp/proj/out.txt" });
        for id in ["reader", "writer"] {
            claude(&hub, "SubagentStart", json!({ "agent_id": id }));
        }
        let (approval, rx) = hub.register_approval(&env(
            Harness::Claude,
            "PermissionRequest",
            json!({
                "session_id": "c1", "cwd": "/tmp/proj", "agent_id": "writer",
                "tool_name": "Write", "tool_input": write
            }),
        ));

        let read = json!({
            "agent_id": "reader", "tool_name": "Read", "tool_input": { "file_path": "a.txt" }
        });
        for event in ["PreToolUse", "PostToolUse", "PostToolBatch", "SubagentStop"] {
            claude(&hub, event, read.clone());
        }
        claude(
            &hub,
            "Stop",
            json!({ "background_tasks": [
                { "id": "writer", "type": "subagent", "status": "running", "agent_type": "general" }
            ]}),
        );
        assert_eq!(hub.sessions_snapshot("/tmp/proj").approvals.len(), 1);
        let waiting = only_session(&hub);
        assert_eq!(waiting.status, SessionStatus::WaitingApproval);
        assert_eq!(waiting.activity, "Write /tmp/proj/out.txt");

        // The writer finishing that same call means the terminal answered it.
        claude(
            &hub,
            "PostToolUse",
            json!({ "agent_id": "writer", "tool_name": "Write", "tool_input": write }),
        );
        assert!(hub.sessions_snapshot("/tmp/proj").approvals.is_empty());
        assert_eq!(rx.await.unwrap().decision, "pass");
        assert_eq!(only_session(&hub).status, SessionStatus::Running);
        assert_eq!(
            hub.resolve_approval(&approval, ApprovalDecision::allow()),
            Err(ResolveError::AlreadyResolved(ResolutionOutcome::Terminal))
        );
    }

    #[test]
    fn background_subagents_keep_the_session_running_after_the_turn_ends() {
        let hub = Hub::with_liveness_probe(|_| true);
        claude(&hub, "UserPromptSubmit", json!({ "prompt": "Audit it" }));
        claude(
            &hub,
            "SubagentStart",
            json!({ "agent_id": "bg", "agent_type": "auditor" }),
        );
        claude(
            &hub,
            "Stop",
            json!({
                "last_assistant_message": "Started an audit",
                "background_tasks": [
                    { "id": "bg", "type": "subagent", "status": "running", "agent_type": "auditor" },
                    { "id": "sh", "type": "shell", "status": "running", "description": "dev server" }
                ]
            }),
        );
        let running = only_session(&hub);
        assert_eq!(running.status, SessionStatus::Running);
        assert_eq!(running.activity, "Started an audit");
        assert_eq!(running.subagents.len(), 1);
        assert_eq!(running.subagents[0].name, "auditor");

        claude(&hub, "SubagentStop", json!({ "agent_id": "bg" }));
        assert_eq!(only_session(&hub).status, SessionStatus::Done);

        claude(
            &hub,
            "UserPromptSubmit",
            json!({ "prompt": "<task-notification>\n<task-id>bg</task-id>" }),
        );
        assert_eq!(only_session(&hub).activity, "Started an audit");

        // A lone background shell does not count as the agent working.
        claude(
            &hub,
            "Stop",
            json!({
                "last_assistant_message": "Audit passed",
                "background_tasks": [{ "id": "sh", "type": "shell", "status": "running" }]
            }),
        );
        // Asynchronous hooks may deliver a tool result after `Stop`.
        claude(&hub, "PostToolUse", json!({ "tool_name": "Read" }));
        let done = only_session(&hub);
        assert_eq!(done.status, SessionStatus::Done);
        assert_eq!(done.activity, "Audit passed");
    }

    #[test]
    fn question_waits_for_the_terminal_without_an_approval() {
        let hub = Hub::with_liveness_probe(|_| true);
        let ask = json!({
            "tool_name": "AskUserQuestion",
            "tool_input": { "questions": [{ "question": "Which color?" }] }
        });
        assert!(!super::super::accepts_external_decision(&ask));
        claude(&hub, "PermissionRequest", ask.clone());
        // The asynchronous PreToolUse hook can land after the prompt opened.
        claude(&hub, "PreToolUse", ask);
        let waiting = only_session(&hub);
        assert_eq!(waiting.status, SessionStatus::WaitingApproval);
        assert_eq!(waiting.activity, "Which color?");
        assert!(hub.sessions_snapshot("/tmp/proj").approvals.is_empty());

        claude(
            &hub,
            "PostToolUse",
            json!({
                "tool_name": "AskUserQuestion",
                "tool_input": { "questions": [], "answers": { "Which color?": "Red" } }
            }),
        );
        assert_eq!(only_session(&hub).status, SessionStatus::Running);
    }

    #[test]
    fn blocking_approval_is_held_only_while_its_folder_is_open_in_okou() {
        let hub = Arc::new(Hub::with_liveness_probe(|_| true));
        let request = env(
            Harness::Codex,
            "PermissionRequest",
            json!({
                "session_id": "x1", "cwd": "/tmp/proj/sub",
                "tool_name": "Bash", "tool_input": { "command": "npm test" }
            }),
        );
        assert!(!hub.can_hold_approval(&request));
        let other = hub.watch("/tmp/other");
        assert!(!hub.can_hold_approval(&request));
        let viewer = hub.watch("/tmp/proj");
        assert!(hub.can_hold_approval(&request));

        // An unanswered hold goes back to the terminal, which is still asking.
        let (approval, _rx) = hub.register_approval(&request);
        let held = hub.sessions_snapshot("/tmp/proj").approvals.remove(0);
        assert_eq!(
            held.expires_at_ms - held.created_at_ms,
            super::super::BLOCKING_HOLD_BUDGET_SECS * 1_000
        );
        // The same applies to Claude Code subagents, but not to its main agent.
        let mut subagent = request.clone();
        subagent.harness = Harness::Claude;
        subagent.payload["cwd"] = json!("/tmp/closed");
        assert!(hub.can_hold_approval(&subagent));
        subagent.payload["agent_id"] = json!("sub");
        assert!(!hub.can_hold_approval(&subagent));

        hub.cancel_approval(&approval, ResolutionOutcome::Timeout);
        assert_eq!(only_session(&hub).status, SessionStatus::WaitingApproval);
        assert!(hub.sessions_snapshot("/tmp/proj").approvals.is_empty());

        drop((viewer, other));
        assert!(!hub.can_hold_approval(&request));
    }

    #[test]
    fn codex_turn_outcome_is_read_from_the_rollout_when_no_hook_fires() {
        let dir = tempfile::tempdir().unwrap();
        let rollout = dir.path().join("rollout.jsonl");
        let hub = Hub::with_liveness_probe(|_| true);
        let finish = |turn: &str, event: Value| {
            hub.ingest_status(&env(
                Harness::Codex,
                "UserPromptSubmit",
                json!({
                    "session_id": "x1", "cwd": "/tmp/proj", "turn_id": turn,
                    "transcript_path": rollout, "prompt": "Fix it"
                }),
            ));
            // The file still ends with the previous turn.
            hub.sync_codex_turns();
            assert_eq!(only_session(&hub).status, SessionStatus::Running);
            std::fs::write(
                &rollout,
                format!("{}\n", json!({ "type": "event_msg", "payload": event })),
            )
            .unwrap();
            hub.sync_codex_turns();
            only_session(&hub)
        };

        let failed = finish(
            "t1",
            json!({
                "type": "task_complete", "turn_id": "t1",
                "error": { "message": "{\"error\":{\"message\":\"Model not found\"}}" }
            }),
        );
        assert_eq!(failed.status, SessionStatus::Error);
        assert_eq!(failed.activity, "Model not found");

        let aborted = finish("t2", json!({ "type": "turn_aborted", "turn_id": "t2" }));
        assert_eq!(aborted.status, SessionStatus::Idle);
    }

    #[test]
    fn closing_a_codex_terminal_removes_its_finished_session() {
        let hub = Hub::with_liveness_probe(|_| true);
        let codex = |id: &str, event: &str, at: u64| {
            hub.ingest_status(&RelayEnvelope {
                observed_at_ms: at,
                ..env(
                    Harness::Codex,
                    event,
                    json!({ "session_id": id, "cwd": "/tmp/proj" }),
                )
            });
        };
        let ids = || -> Vec<String> {
            hub.sessions_snapshot("/tmp/proj")
                .sessions
                .into_iter()
                .map(|s| s.session_id)
                .collect()
        };
        let terminals = |dirs: &[&str]| CodexTerminals {
            daemons: vec![100],
            dirs: dirs.iter().map(ToString::to_string).collect(),
        };
        codex("old", "Stop", 1_000);
        codex("new", "Stop", 2_000);

        hub.prune_closed_codex_sessions(&terminals(&["/tmp/proj", "/tmp/proj"]));
        assert_eq!(ids(), ["new", "old"]);
        hub.prune_closed_codex_sessions(&terminals(&["/tmp/proj", "/tmp/other"]));
        assert_eq!(ids(), ["new"]);

        // Work still running in the daemon stays visible without a terminal.
        codex("new", "UserPromptSubmit", 3_000);
        hub.prune_closed_codex_sessions(&terminals(&[]));
        assert_eq!(ids(), ["new"]);
        codex("new", "Stop", 4_000);
        hub.prune_closed_codex_sessions(&terminals(&[]));
        assert!(ids().is_empty());
    }

    #[tokio::test]
    async fn exited_agent_process_removes_its_session_and_approvals() {
        let hub = Hub::with_liveness_probe(|pid| pid != 100);
        let (_, rx) = hub.register_approval(&env(
            Harness::Claude,
            "PermissionRequest",
            json!({ "session_id": "c1", "cwd": "/tmp/proj", "tool_name": "Bash" }),
        ));
        hub.ingest_status(&RelayEnvelope {
            ppid: 101,
            ..env(
                Harness::Codex,
                "Stop",
                json!({ "session_id": "x1", "cwd": "/tmp/proj" }),
            )
        });
        hub.gc(2_000);
        assert_eq!(only_session(&hub).harness, Harness::Codex);
        assert!(hub.sessions_snapshot("/tmp/proj").approvals.is_empty());
        assert_eq!(rx.await.unwrap().decision, "pass");
    }

    #[test]
    fn looks_up_sessions_by_key_or_unique_id_and_reads_transcript_messages() {
        let dir = tempfile::tempdir().unwrap();
        let claude_transcript = dir.path().join("claude.jsonl");
        std::fs::write(
            &claude_transcript,
            concat!(
                r#"{"type":"user","timestamp":"2026-12-25T02:00:00Z","message":{"role":"user","content":"First prompt"}}"#,
                "\n",
                r#"{"type":"user","isSidechain":true,"message":{"role":"user","content":"Sidechain prompt"}}"#,
                "\n",
                r#"{"type":"assistant","timestamp":"2026-12-25T02:00:02Z","message":{"role":"assistant","content":[{"type":"tool_use","name":"Bash","input":{}},{"type":"text","text":"Running tests"}]}}"#,
                "\n",
                r#"{"type":"user","message":{"role":"user","content":[{"type":"tool_result","content":"ok"}]}}"#,
                "\n",
                r#"{"type":"assistant","timestamp":"2026-12-25T02:00:05Z","message":{"role":"assistant","content":[{"type":"text","text":"All green!"}]}}"#,
                "\n",
            ),
        )
        .unwrap();

        let codex_rollout = dir.path().join("rollout.jsonl");
        std::fs::write(
            &codex_rollout,
            concat!(
                r#"{"type":"response_item","timestamp":"2026-12-25T02:01:00Z","payload":{"type":"message","role":"developer","content":[{"type":"input_text","text":"sys"}]}}"#,
                "\n",
                r#"{"type":"response_item","timestamp":"2026-12-25T02:01:01Z","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"Hi Codex"}]}}"#,
                "\n",
                r#"{"type":"response_item","timestamp":"2026-12-25T02:01:02Z","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Hey Okou!"}]}}"#,
                "\n",
            ),
        )
        .unwrap();

        let agy_logs = dir
            .path()
            .join(".gemini/antigravity-cli/brain/agy-conv-1/.system_generated/logs");
        std::fs::create_dir_all(&agy_logs).unwrap();
        std::fs::write(
            agy_logs.join("transcript.jsonl"),
            concat!(
                r#"{"type":"USER_INPUT","created_at":"2026-12-25T02:02:00Z","content":"Say hi"}"#,
                "\n",
                r#"{"type":"SYSTEM_MESSAGE","created_at":"2026-12-25T02:02:00Z","content":"system"}"#,
                "\n",
                r#"{"type":"PLANNER_RESPONSE","created_at":"2026-12-25T02:02:01Z","tool_calls":[{"name":"read_file"}]}"#,
                "\n",
                r#"{"type":"PLANNER_RESPONSE","created_at":"2026-12-25T02:02:02Z","content":"Hi Okou!"}"#,
                "\n",
            ),
        )
        .unwrap();

        let hub = Hub::with_liveness_probe(|_| true);
        hub.ingest_status(&env(
            Harness::Claude,
            "UserPromptSubmit",
            json!({
                "session_id": "shared-id",
                "cwd": "/tmp/proj",
                "transcript_path": claude_transcript,
                "prompt": "First prompt"
            }),
        ));
        hub.ingest_status(&env(
            Harness::Codex,
            "UserPromptSubmit",
            json!({
                "session_id": "shared-id",
                "cwd": "/tmp/proj",
                "transcript_path": codex_rollout,
                "prompt": "Hi Codex"
            }),
        ));
        hub.ingest_status(&env(
            Harness::Antigravity,
            "StatusLine",
            json!({
                "conversation_id": "agy-conv-1",
                "cwd": "/tmp/proj",
                "agent_state": "idle"
            }),
        ));

        assert_eq!(
            hub.lookup_session("shared-id"),
            Err(SessionLookupError::Ambiguous)
        );
        assert_eq!(
            hub.lookup_session("missing"),
            Err(SessionLookupError::NotFound)
        );

        let claude_target = hub.lookup_session("claude:shared-id").unwrap();
        let claude_msgs = read_session_messages(&claude_target, 2, Some(dir.path()));
        assert!(claude_msgs.transcript_available);
        assert!(claude_msgs.truncated);
        assert_eq!(claude_msgs.messages.len(), 2);
        assert_eq!(claude_msgs.messages[0].role, TranscriptRole::Assistant);
        assert_eq!(claude_msgs.messages[0].text, "Running tests");
        assert_eq!(claude_msgs.messages[1].text, "All green!");

        let codex_target = hub.lookup_session("codex:shared-id").unwrap();
        let codex_msgs = read_session_messages(&codex_target, 10, Some(dir.path()));
        assert!(codex_msgs.transcript_available);
        assert!(!codex_msgs.truncated);
        assert_eq!(codex_msgs.messages.len(), 2);
        assert_eq!(codex_msgs.messages[0].role, TranscriptRole::User);
        assert_eq!(codex_msgs.messages[0].text, "Hi Codex");
        assert_eq!(codex_msgs.messages[1].role, TranscriptRole::Assistant);
        assert_eq!(codex_msgs.messages[1].text, "Hey Okou!");

        // Antigravity resolves by unique session_id and falls back to its brain transcript path.
        let agy_target = hub.lookup_session("agy-conv-1").unwrap();
        let agy_msgs = read_session_messages(&agy_target, 10, Some(dir.path()));
        assert!(agy_msgs.transcript_available);
        assert!(!agy_msgs.truncated);
        assert_eq!(agy_msgs.messages.len(), 2);
        assert_eq!(agy_msgs.messages[0].role, TranscriptRole::User);
        assert_eq!(agy_msgs.messages[0].text, "Say hi");
        assert_eq!(agy_msgs.messages[1].role, TranscriptRole::Assistant);
        assert_eq!(agy_msgs.messages[1].text, "Hi Okou!");
    }
}
