//! Local coding agent (Claude Code, Codex CLI, Antigravity) hook ingestion,
//! state normalization, permission approval holds, and `svc:local-agent` HTTP/SSE.

#[cfg(any(target_os = "linux", target_os = "macos"))]
pub mod hooks;
pub mod http;
#[cfg(any(target_os = "linux", target_os = "macos"))]
pub mod server;
pub mod state;

use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

pub use state::{
    Hub, ResolveError, SessionLookupError, SessionTranscriptTarget, read_session_messages,
};

pub const HOLD_BUDGET_SECS: u64 = 122;
/// Hold budget while the terminal prompt stays hidden until the hook returns; a
/// longer hold would lock the user out of approving locally.
pub const BLOCKING_HOLD_BUDGET_SECS: u64 = 30;
pub const RELAY_WAIT_SECS: u64 = 126;
pub const HOOK_TIMEOUT_SECS: u64 = 130;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Harness {
    Claude,
    Codex,
    Antigravity,
}

impl Harness {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Claude => "claude",
            Self::Codex => "codex",
            Self::Antigravity => "antigravity",
        }
    }

    pub fn can_approve_externally(self) -> bool {
        matches!(self, Self::Claude | Self::Codex)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SessionStatus {
    WaitingApproval,
    Running,
    Done,
    Idle,
    Error,
}

impl SessionStatus {
    pub fn priority(self) -> u8 {
        match self {
            Self::WaitingApproval => 0,
            Self::Running => 1,
            Self::Error => 2,
            Self::Done => 3,
            Self::Idle => 4,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum HookInstallStatus {
    Ready,
    Missing,
    Outdated,
    Untrusted,
    CliNotFound,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HooksHealth {
    pub claude: HookInstallStatus,
    pub codex: HookInstallStatus,
    pub antigravity: HookInstallStatus,
}

impl Default for HooksHealth {
    fn default() -> Self {
        Self {
            claude: HookInstallStatus::Missing,
            codex: HookInstallStatus::Missing,
            antigravity: HookInstallStatus::Missing,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ApprovalVerdict {
    Allow,
    Deny,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ApprovalDecision {
    pub decision: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
}

impl ApprovalDecision {
    pub fn allow() -> Self {
        Self {
            decision: "allow".to_string(),
            message: None,
        }
    }

    pub fn deny(message: Option<String>) -> Self {
        Self {
            decision: "deny".to_string(),
            message: message.filter(|m| !m.trim().is_empty()),
        }
    }

    pub fn pass() -> Self {
        Self {
            decision: "pass".to_string(),
            message: None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ResolutionOutcome {
    Allowed,
    Denied,
    Terminal,
    Timeout,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ApprovalResolution {
    pub approval_id: String,
    pub harness: Harness,
    pub outcome: ResolutionOutcome,
    pub at_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PendingApprovalSnapshot {
    pub id: String,
    pub harness: Harness,
    pub session_id: String,
    pub tool_name: String,
    pub command: String,
    pub created_at_ms: u64,
    pub expires_at_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubagentSnapshot {
    pub id: String,
    pub name: String,
    pub status: SessionStatus,
    pub started_at_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionSnapshot {
    pub key: String,
    pub harness: Harness,
    pub session_id: String,
    pub cwd: String,
    pub status: SessionStatus,
    pub started_at_ms: u64,
    pub updated_at_ms: u64,
    pub activity: String,
    pub can_approve: bool,
    pub subagents: Vec<SubagentSnapshot>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CwdSummary {
    pub cwd: String,
    pub waiting: usize,
    pub running: usize,
    pub total: usize,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SummarySnapshot {
    pub revision: u64,
    pub hooks: HooksHealth,
    pub by_cwd: Vec<CwdSummary>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionsSnapshot {
    pub revision: u64,
    pub path: String,
    pub hooks: HooksHealth,
    pub approvals: Vec<PendingApprovalSnapshot>,
    pub sessions: Vec<SessionSnapshot>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_resolution: Option<ApprovalResolution>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum TranscriptRole {
    User,
    Assistant,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TranscriptMessage {
    pub role: TranscriptRole,
    pub text: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub timestamp: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionMessagesSnapshot {
    pub session: SessionSnapshot,
    pub transcript_available: bool,
    pub truncated: bool,
    pub messages: Vec<TranscriptMessage>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RelayEnvelope {
    pub v: u8,
    pub harness: Harness,
    pub event: String,
    pub expects_decision: bool,
    pub pid: u32,
    pub ppid: u32,
    pub observed_at_ms: u64,
    pub payload: serde_json::Value,
}

/// Whether a `PermissionRequest` can be answered with allow/deny from Okou.
/// `AskUserQuestion` needs the user to pick an option in the terminal.
pub fn accepts_external_decision(payload: &serde_json::Value) -> bool {
    payload.get("tool_name").and_then(serde_json::Value::as_str) != Some("AskUserQuestion")
}

impl RelayEnvelope {
    /// Whether the CLI hides its own prompt until this `PermissionRequest` hook
    /// returns: always for Codex, and for Claude Code's subagents.
    pub fn blocks_terminal_prompt(&self) -> bool {
        self.harness == Harness::Codex
            || self
                .payload
                .get("agent_id")
                .is_some_and(serde_json::Value::is_string)
    }

    pub fn hold_budget_secs(&self) -> u64 {
        if self.blocks_terminal_prompt() {
            BLOCKING_HOLD_BUDGET_SECS
        } else {
            HOLD_BUDGET_SECS
        }
    }
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| u64::try_from(d.as_millis()).unwrap_or(u64::MAX))
}

pub fn canonicalize_dir(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let path = Path::new(trimmed);
    let resolved = std::fs::canonicalize(path).unwrap_or_else(|_| PathBuf::from(trimmed));
    let mut s = resolved.to_string_lossy().into_owned();
    while s.len() > 1 && s.ends_with('/') {
        s.pop();
    }
    s
}

pub fn path_matches_prefix(session_cwd: &str, target_path: &str) -> bool {
    if session_cwd.is_empty() || target_path.is_empty() {
        return false;
    }
    if session_cwd == target_path {
        return true;
    }
    if target_path == "/" {
        return session_cwd.starts_with('/');
    }
    session_cwd
        .strip_prefix(target_path)
        .is_some_and(|rest| rest.starts_with('/'))
}

#[cfg(any(target_os = "linux", target_os = "macos"))]
pub fn socket_path(base: &Path) -> PathBuf {
    base.with_added_extension("local-agent")
}

#[cfg(any(target_os = "linux", target_os = "macos"))]
pub fn spool_path(home: &Path) -> PathBuf {
    home.join(".okou").join("local-agent-spool.jsonl")
}
