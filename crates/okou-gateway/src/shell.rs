use std::collections::{HashMap, HashSet};
use std::fs::{self, DirBuilder};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::fs::DirBuilderExt;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use base64::Engine as _;
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::sync::Mutex;
use uuid::Uuid;

use crate::api::CommandErrorPayload;
use crate::config::write_private_file_new;
use crate::shell_pty::{
    DEFAULT_SHELL_COLS, DEFAULT_SHELL_ROWS, ShellExitStatus, poll_shell_exit, read_nonblocking,
    spawn_pty_shell, stop_shell_session, write_nonblocking,
};

pub const SHELL_CAPABILITIES: &[&str] = &["shell.cmd", "shell.list", "shell.status", "shell.close"];

const MAX_LIVE_SESSIONS: usize = 64;
const MAX_RETAINED_CLOSED: usize = 16;
const CLOSED_RETENTION: Duration = Duration::from_secs(1200);
const MAX_OUTPUT_BUFFER: usize = 1024 * 1024;
const MAX_READ_CHUNK: usize = 32 * 1024;
const MAX_METADATA_BUFFER: usize = 64 * 1024;

#[cfg(target_os = "macos")]
const TARGET_OPEN_FILES: libc::rlim_t = 10_240;
#[cfg(not(target_os = "macos"))]
const TARGET_OPEN_FILES: libc::rlim_t = 65_536;

/// Raise this process's `RLIMIT_NOFILE` soft limit up to `min(rlim_max, cap)`
/// (`OPEN_MAX` = 10,240 on macOS, 65,536 on other Unix platforms) so launching
/// many PTY sessions does not exhaust a low default soft descriptor limit.
pub fn raise_open_file_limit() -> Option<libc::rlim_t> {
    let mut rl = libc::rlimit {
        rlim_cur: 0,
        rlim_max: 0,
    };
    // SAFETY: `rl` is a valid writable `libc::rlimit`.
    if unsafe { libc::getrlimit(libc::RLIMIT_NOFILE, &mut rl) } != 0 {
        return None;
    }
    let target = rl.rlim_max.min(TARGET_OPEN_FILES);
    if rl.rlim_cur >= target {
        return Some(rl.rlim_cur);
    }
    rl.rlim_cur = target;
    // SAFETY: `rl` is a valid initialized `libc::rlimit` with `rlim_cur <= rlim_max`.
    if unsafe { libc::setrlimit(libc::RLIMIT_NOFILE, &rl) } != 0 {
        return None;
    }
    Some(rl.rlim_cur)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ShellFlavor {
    Zsh,
    Bash,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ShellCommandPayload {
    #[serde(default)]
    pub session_id: Option<String>,
    #[serde(default)]
    pub command: Option<String>,
    #[serde(default)]
    pub input: Option<String>,
    #[serde(default)]
    pub key: Option<String>,
    #[serde(default)]
    pub new_session: Option<bool>,
    #[serde(default)]
    pub cwd: Option<String>,
    #[serde(default)]
    pub cursor: Option<usize>,
    #[serde(default)]
    pub wait_ms: Option<u64>,
    #[serde(default)]
    pub all: Option<bool>,
    #[serde(default)]
    pub shell_permission_id: Option<String>,
}

struct Session {
    id: String,
    pid: libc::pid_t,
    terminal: Option<OwnedFd>,
    metadata: Option<OwnedFd>,
    directory: PathBuf,
    flavor: ShellFlavor,
    initial_cwd: String,
    cwd: String,
    phase: String,
    command_state: String,
    exit_code: Option<i32>,
    shell_exit_code: Option<i32>,
    shell_exit_signal: Option<i32>,
    close_reason: Option<String>,
    output: Vec<u8>,
    end_cursor: usize,
    events: Vec<u8>,
    closed_at: Option<Instant>,
    last_output: Instant,
    last_activity: Instant,
    activity_seq: u64,
    finished: Option<Instant>,
    observing: bool,
    reaped: bool,
    terminal_ended_at: Option<Instant>,
}

impl Session {
    fn is_live(&self) -> bool {
        self.close_reason.is_none()
    }

    fn is_evictable(&self) -> bool {
        self.is_live()
            && !self.observing
            && self.phase == "ready"
            && self.command_state == "completed"
    }

    fn stop_process(&mut self) {
        stop_shell_session(
            self.pid,
            self.terminal.as_ref().map(AsRawFd::as_raw_fd),
            self.reaped,
        );
        self.reaped = true;
    }

    fn release_resources(&mut self) {
        drop(self.terminal.take());
        drop(self.metadata.take());
        let _ = fs::remove_dir_all(&self.directory);
    }

    fn oldest_cursor(&self) -> usize {
        self.end_cursor.saturating_sub(self.output.len())
    }

    fn info_json(&self) -> Value {
        json!({
            "id": self.id,
            "state": if self.is_live() { "open" } else { "closed" },
            "initialCwd": self.initial_cwd,
            "cwd": self.cwd,
            "commandState": self.command_state,
            "exitCode": self.exit_code,
            "shellExitCode": self.shell_exit_code,
            "shellExitSignal": self.shell_exit_signal,
            "closeReason": self.close_reason,
            "oldestCursor": self.oldest_cursor(),
            "endCursor": self.end_cursor,
            "cols": DEFAULT_SHELL_COLS,
            "rows": DEFAULT_SHELL_ROWS,
        })
    }

    fn reply_json(
        &self,
        requested_cursor: usize,
        reason: &str,
    ) -> Result<Value, CommandErrorPayload> {
        let oldest = self.oldest_cursor();
        if requested_cursor > self.end_cursor {
            return Err(CommandErrorPayload {
                code: "invalid_arguments".to_string(),
                message: "Invalid output cursor".to_string(),
            });
        }
        let start = oldest.max(requested_cursor);
        let end = self.end_cursor.min(start.saturating_add(MAX_READ_CHUNK));
        let rel_start = start.saturating_sub(oldest);
        let rel_end = end.saturating_sub(oldest);
        let slice = self.output.get(rel_start..rel_end).unwrap_or(&[]);
        let output_b64 = base64::engine::general_purpose::STANDARD.encode(slice);
        let more_available = end < self.end_cursor;
        let final_reason = if more_available {
            "output_limit"
        } else {
            reason
        };
        Ok(json!({
            "session": self.info_json(),
            "outputBase64": output_b64,
            "nextCursor": end,
            "lostBytes": oldest.saturating_sub(requested_cursor),
            "moreAvailable": more_available,
            "reason": final_reason,
        }))
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        if self.is_live() {
            self.stop_process();
        }
        self.release_resources();
    }
}

struct ShellSessionsInner {
    home: PathBuf,
    gateway_bin: Option<PathBuf>,
    permission_id: Option<String>,
    sessions: HashMap<String, Session>,
    max_live_sessions: usize,
    activity_seq: u64,
}

impl ShellSessionsInner {
    fn next_activity_seq(&mut self) -> u64 {
        self.activity_seq = self.activity_seq.wrapping_add(1);
        self.activity_seq
    }

    fn touch(&mut self, session_id: &str) {
        let seq = self.next_activity_seq();
        if let Some(session) = self.sessions.get_mut(session_id) {
            session.last_activity = Instant::now();
            session.activity_seq = seq;
        }
    }
}

#[derive(Clone)]
pub struct ShellSessions {
    inner: Arc<Mutex<ShellSessionsInner>>,
}

impl ShellSessions {
    pub fn new(home: PathBuf, gateway_bin: Option<PathBuf>, permission_id: Option<String>) -> Self {
        Self::with_max_sessions(home, gateway_bin, permission_id, MAX_LIVE_SESSIONS)
    }

    fn with_max_sessions(
        home: PathBuf,
        gateway_bin: Option<PathBuf>,
        permission_id: Option<String>,
        max_live_sessions: usize,
    ) -> Self {
        Self {
            inner: Arc::new(Mutex::new(ShellSessionsInner {
                home,
                gateway_bin,
                permission_id,
                sessions: HashMap::new(),
                max_live_sessions: max_live_sessions.max(1),
                activity_seq: 0,
            })),
        }
    }

    pub async fn permission_id(&self) -> Option<String> {
        self.inner.lock().await.permission_id.clone()
    }

    pub async fn retire_all(&self, reason: &str) {
        let mut inner = self.inner.lock().await;
        let ids: Vec<String> = inner
            .sessions
            .values()
            .filter(|s| s.is_live())
            .map(|s| s.id.clone())
            .collect();
        for id in ids {
            close_session(&mut inner.sessions, &id, reason);
        }
        inner.sessions.clear();
        inner.permission_id = None;
    }

    /// Kill all live PTY sessions immediately (e.g. on server access revocation)
    /// and rotate `shell_permission_id` so stale queued commands cannot reuse
    /// the previous permission while keeping the daemon ready for future grants.
    pub async fn retire_active_sessions(&self, reason: &str) -> Option<String> {
        let mut inner = self.inner.lock().await;
        let ids: Vec<String> = inner
            .sessions
            .values()
            .filter(|s| s.is_live())
            .map(|s| s.id.clone())
            .collect();
        for id in ids {
            close_session(&mut inner.sessions, &id, reason);
        }
        inner.sessions.clear();
        if inner.permission_id.is_some() {
            let rotated = Uuid::new_v4().to_string();
            inner.permission_id = Some(rotated.clone());
            Some(rotated)
        } else {
            None
        }
    }

    pub async fn execute(
        &self,
        kind: &str,
        raw_payload: Value,
        budget: Duration,
    ) -> Result<Value, CommandErrorPayload> {
        let payload: ShellCommandPayload =
            serde_json::from_value(raw_payload).map_err(|err| CommandErrorPayload {
                code: "invalid_arguments".to_string(),
                message: format!("Invalid shell command payload: {err}"),
            })?;

        {
            let mut inner = self.inner.lock().await;
            let Some(expected_perm) = inner.permission_id.as_deref() else {
                return Err(CommandErrorPayload {
                    code: "permission_denied".to_string(),
                    message: "Shell is unavailable or its permission changed".to_string(),
                });
            };
            if payload.shell_permission_id.as_deref() != Some(expected_perm) {
                return Err(CommandErrorPayload {
                    code: "permission_denied".to_string(),
                    message: "Shell is unavailable or its permission changed".to_string(),
                });
            }
            reap_sessions(&mut inner.sessions);

            match kind {
                "shell.list" => {
                    let mut live: Vec<&Session> =
                        inner.sessions.values().filter(|s| s.is_live()).collect();
                    live.sort_by(|a, b| a.id.cmp(&b.id));
                    let items: Vec<Value> = live.into_iter().map(Session::info_json).collect();
                    return Ok(json!({ "sessions": items }));
                }
                "shell.status" => {
                    let session = select_session(&inner.sessions, payload.session_id.as_deref())?;
                    return Ok(json!({ "session": session.info_json() }));
                }
                "shell.close" => {
                    if payload.all == Some(true) {
                        let ids: Vec<String> = inner
                            .sessions
                            .values()
                            .filter(|s| s.is_live())
                            .map(|s| s.id.clone())
                            .collect();
                        for id in ids {
                            close_session(&mut inner.sessions, &id, "closed");
                        }
                        return Ok(json!({ "closed": true }));
                    }
                    let id = select_session(&inner.sessions, payload.session_id.as_deref())?
                        .id
                        .clone();
                    close_session(&mut inner.sessions, &id, "closed");
                    let info = inner
                        .sessions
                        .get(&id)
                        .map(Session::info_json)
                        .unwrap_or(Value::Null);
                    return Ok(json!({ "session": info }));
                }
                "shell.cmd" => {}
                _ => {
                    return Err(CommandErrorPayload {
                        code: "unsupported_command".to_string(),
                        message: format!("Unsupported Shell operation: {kind}"),
                    });
                }
            }
        }

        self.interact(payload, budget).await
    }

    async fn interact(
        &self,
        payload: ShellCommandPayload,
        budget: Duration,
    ) -> Result<Value, CommandErrorPayload> {
        let started = Instant::now();
        let action_count = usize::from(payload.command.is_some())
            + usize::from(payload.input.is_some())
            + usize::from(payload.key.is_some());
        if action_count > 1 {
            return Err(CommandErrorPayload {
                code: "invalid_arguments".to_string(),
                message: "Command, input and key are mutually exclusive".to_string(),
            });
        }

        // Select or create the target session under the lock, and mark `observing = true`.
        let session_id = {
            let mut inner = self.inner.lock().await;
            let live_ids: Vec<String> = inner
                .sessions
                .values()
                .filter(|s| s.is_live())
                .map(|s| s.id.clone())
                .collect();

            let target_id = if let Some(ref requested) = payload.session_id {
                if payload.new_session == Some(true) || payload.cwd.is_some() {
                    return Err(CommandErrorPayload {
                        code: "invalid_arguments".to_string(),
                        message: "Use cwd only when creating a session".to_string(),
                    });
                }
                select_session(&inner.sessions, Some(requested))?.id.clone()
            } else if payload.new_session == Some(true) || live_ids.is_empty() {
                if payload.command.is_none() {
                    return Err(CommandErrorPayload {
                        code: "invalid_arguments".to_string(),
                        message: "Creating a session requires a command".to_string(),
                    });
                }
                create_session(&mut inner, payload.cwd.as_deref())?
            } else {
                if live_ids.len() != 1 {
                    return Err(CommandErrorPayload {
                        code: "invalid_arguments".to_string(),
                        message: "Multiple sessions; select an exact ID with --session".to_string(),
                    });
                }
                if payload.cwd.is_some() {
                    return Err(CommandErrorPayload {
                        code: "invalid_arguments".to_string(),
                        message: "Use --new with --cwd, or cd in the existing session".to_string(),
                    });
                }
                live_ids
                    .first()
                    .cloned()
                    .ok_or_else(|| CommandErrorPayload {
                        code: "shell_unavailable".to_string(),
                        message: "Session unavailable".to_string(),
                    })?
            };

            let Some(session) = inner.sessions.get_mut(&target_id) else {
                return Err(CommandErrorPayload {
                    code: "shell_unavailable".to_string(),
                    message: "Session unavailable".to_string(),
                });
            };
            if !session.is_live() {
                return session.reply_json(payload.cursor.unwrap_or(0), "session_closed");
            }
            if session.observing {
                return Err(CommandErrorPayload {
                    code: "shell_busy".to_string(),
                    message: "Another interaction is observing this session; retry observation after it returns".to_string(),
                });
            }
            if payload.command.is_some() && session.phase != "ready" && session.phase != "starting"
            {
                return Err(CommandErrorPayload {
                    code: "shell_busy".to_string(),
                    message:
                        "A command is active; send --input/--key or observe without a new command"
                            .to_string(),
                });
            }
            session.observing = true;
            inner.touch(&target_id);
            target_id
        };

        let result = self
            .interact_observed(&session_id, payload, budget, started)
            .await;

        let mut inner = self.inner.lock().await;
        inner.touch(&session_id);
        if let Some(session) = inner.sessions.get_mut(&session_id) {
            session.observing = false;
        }
        result
    }

    async fn interact_observed(
        &self,
        session_id: &str,
        payload: ShellCommandPayload,
        budget: Duration,
        started: Instant,
    ) -> Result<Value, CommandErrorPayload> {
        let requested_wait = Duration::from_millis(payload.wait_ms.unwrap_or(10_000).min(30_000));
        let capped_budget = budget.saturating_sub(Duration::from_millis(250));
        let wait = requested_wait.min(capped_budget);
        let deadline = started + wait;

        // Wait for shell initialization to emit its first `ready` hook.
        loop {
            let still_starting = {
                let mut inner = self.inner.lock().await;
                drain_session(&mut inner.sessions, session_id);
                match inner.sessions.get(session_id) {
                    Some(session) if session.is_live() && session.phase == "starting" => true,
                    Some(session) if session.is_live() => false,
                    _ => {
                        return Err(CommandErrorPayload {
                            code: "shell_unavailable".to_string(),
                            message:
                                "Shell initialization failed; command input was not delivered."
                                    .to_string(),
                        });
                    }
                }
            };
            if !still_starting {
                break;
            }
            if Instant::now() >= deadline {
                let mut inner = self.inner.lock().await;
                close_session(
                    &mut inner.sessions,
                    session_id,
                    "shell_initialization_failed",
                );
                return Err(CommandErrorPayload {
                    code: "shell_unavailable".to_string(),
                    message: "Shell initialization failed; command input was not delivered."
                        .to_string(),
                });
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }

        // Resolve cursor and prepare bytes to write into PTY.
        let has_write =
            payload.command.is_some() || payload.input.is_some() || payload.key.is_some();
        let (cursor, bytes_to_send) = {
            let mut inner = self.inner.lock().await;
            let Some(session) = inner.sessions.get_mut(session_id) else {
                return Err(CommandErrorPayload {
                    code: "shell_unavailable".to_string(),
                    message: "Session unavailable".to_string(),
                });
            };
            let cursor = payload
                .cursor
                .unwrap_or(if has_write { session.end_cursor } else { 0 });
            if cursor > session.end_cursor {
                return Err(CommandErrorPayload {
                    code: "invalid_arguments".to_string(),
                    message: "Invalid output cursor; no input was delivered".to_string(),
                });
            }

            let data = if let Some(ref command) = payload.command {
                if session.phase != "ready" {
                    return Err(CommandErrorPayload {
                        code: "shell_busy".to_string(),
                        message:
                            "A command is active; send --input/--key or observe without a new command"
                                .to_string(),
                    });
                }
                let ext = match session.flavor {
                    ShellFlavor::Zsh => "zsh",
                    ShellFlavor::Bash => "bash",
                };
                let cmd_file = session
                    .directory
                    .join(format!("command-{}.{ext}", Uuid::new_v4()));
                write_private_file_new(&cmd_file, command.as_bytes()).map_err(|err| {
                    CommandErrorPayload {
                        code: "shell_unavailable".to_string(),
                        message: format!("Failed to write shell command file: {err}"),
                    }
                })?;
                session.phase = "running".to_string();
                session.command_state = "running".to_string();
                session.exit_code = None;
                session.finished = None;
                let escaped_path = cmd_file.to_string_lossy().replace('\'', "'\\''");
                let source_line = format!("builtin source '{escaped_path}'\n");
                Some(source_line.into_bytes())
            } else if let Some(ref input) = payload.input {
                prepare_input(session);
                Some(input.as_bytes().to_vec())
            } else if let Some(ref key) = payload.key {
                let byte = match key.as_str() {
                    "Ctrl+C" => 3u8,
                    "Ctrl+D" => 4u8,
                    "Ctrl+Z" => 26u8,
                    "Enter" => 13u8,
                    "Escape" => 27u8,
                    "Tab" => 9u8,
                    _ => {
                        return Err(CommandErrorPayload {
                            code: "invalid_arguments".to_string(),
                            message: "Unsupported terminal key".to_string(),
                        });
                    }
                };
                prepare_input(session);
                Some(vec![byte])
            } else {
                None
            };
            (cursor, data)
        };

        if let Some(data) = bytes_to_send {
            self.write_pty(session_id, &data, deadline).await?;
        }

        loop {
            {
                let mut inner = self.inner.lock().await;
                drain_session(&mut inner.sessions, session_id);
                let Some(session) = inner.sessions.get(session_id) else {
                    return Err(CommandErrorPayload {
                        code: "shell_unavailable".to_string(),
                        message: "Session unavailable".to_string(),
                    });
                };
                if !session.is_live() {
                    return session.reply_json(cursor, "session_closed");
                }
                let now = Instant::now();
                if let Some(finished) = session.finished
                    && now.saturating_duration_since(finished) >= Duration::from_millis(50)
                {
                    return session.reply_json(cursor, "command_completed");
                }
                if session.end_cursor > cursor
                    && session.command_state != "completed"
                    && now.saturating_duration_since(session.last_output)
                        >= Duration::from_millis(300)
                {
                    return session.reply_json(cursor, "output_idle");
                }
                if now >= deadline {
                    return session.reply_json(cursor, "wait_elapsed");
                }
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    }

    async fn write_pty(
        &self,
        session_id: &str,
        data: &[u8],
        deadline: Instant,
    ) -> Result<(), CommandErrorPayload> {
        let mut offset = 0usize;
        while offset < data.len() {
            let chunk = data.get(offset..).unwrap_or(&[]);
            let write_attempt = {
                let inner = self.inner.lock().await;
                if inner.permission_id.is_none() {
                    return Err(CommandErrorPayload {
                        code: "permission_denied".to_string(),
                        message: "Session authority retired; input may have been delivered"
                            .to_string(),
                    });
                }
                let Some(session) = inner.sessions.get(session_id) else {
                    return Err(CommandErrorPayload {
                        code: "shell_unavailable".to_string(),
                        message: "PTY closed; input may have been delivered. Do not replay it."
                            .to_string(),
                    });
                };
                let Some(terminal) = session.terminal.as_ref().filter(|_| session.is_live()) else {
                    return Err(CommandErrorPayload {
                        code: "shell_unavailable".to_string(),
                        message: "PTY closed; input may have been delivered. Do not replay it."
                            .to_string(),
                    });
                };
                write_nonblocking(terminal.as_raw_fd(), chunk)
            };
            match write_attempt {
                Ok(n) if n > 0 => {
                    offset = offset.saturating_add(n);
                }
                Ok(_) => {}
                Err(err) if matches!(err.raw_os_error(), Some(libc::EAGAIN | libc::EINTR)) => {}
                Err(_) => {
                    return Err(CommandErrorPayload {
                        code: "shell_unavailable".to_string(),
                        message:
                            "PTY write failed; input may have been delivered. Do not replay it."
                                .to_string(),
                    });
                }
            }
            if offset < data.len() {
                if Instant::now() >= deadline {
                    return Err(CommandErrorPayload {
                        code: "command_timeout".to_string(),
                        message: "Input delivery timed out; do not replay partial input"
                            .to_string(),
                    });
                }
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        }
        Ok(())
    }
}

fn prepare_input(session: &mut Session) {
    session.finished = None;
    if session.phase == "ready" {
        session.phase = "input".to_string();
        session.command_state = "unknown".to_string();
        session.exit_code = None;
    }
}

fn select_session<'a>(
    sessions: &'a HashMap<String, Session>,
    session_id: Option<&str>,
) -> Result<&'a Session, CommandErrorPayload> {
    let Some(id) = session_id else {
        return Err(CommandErrorPayload {
            code: "shell_unavailable".to_string(),
            message: "Session unavailable; use shell list to inspect this computer".to_string(),
        });
    };
    sessions.get(id).ok_or_else(|| CommandErrorPayload {
        code: "shell_unavailable".to_string(),
        message: "Session unavailable; use shell list to inspect this computer".to_string(),
    })
}

fn create_session(
    inner: &mut ShellSessionsInner,
    cwd: Option<&str>,
) -> Result<String, CommandErrorPayload> {
    if let Some(dir) = cwd
        && !dir.starts_with('/')
    {
        return Err(CommandErrorPayload {
            code: "invalid_arguments".to_string(),
            message: "Initial working directory must be absolute".to_string(),
        });
    }

    let working = cwd.map(PathBuf::from).unwrap_or_else(|| inner.home.clone());
    if !working.is_absolute() || !working.is_dir() {
        return Err(CommandErrorPayload {
            code: "invalid_arguments".to_string(),
            message: "Initial working directory must be an existing absolute directory".to_string(),
        });
    }

    let live_count = inner.sessions.values().filter(|s| s.is_live()).count();
    if live_count >= inner.max_live_sessions {
        let victim_id = inner
            .sessions
            .values()
            .filter(|s| s.is_evictable())
            .min_by_key(|s| (s.last_activity, s.activity_seq))
            .map(|s| s.id.clone());
        match victim_id {
            Some(id) => close_session(&mut inner.sessions, &id, "evicted"),
            None => {
                return Err(CommandErrorPayload {
                    code: "shell_unavailable".to_string(),
                    message: "Session limit reached; close an unused session".to_string(),
                });
            }
        }
    }
    let working_str = working.to_string_lossy().to_string();

    let (shell_path, flavor) = detect_shell();
    let directory = std::env::temp_dir().join(format!("okou-shell-{}", Uuid::new_v4()));
    DirBuilder::new()
        .mode(0o700)
        .create(&directory)
        .map_err(|err| CommandErrorPayload {
            code: "shell_unavailable".to_string(),
            message: format!("Failed to create shell temp dir: {err}"),
        })?;

    let (args, extra_env) = match flavor {
        ShellFlavor::Zsh => {
            let rc_path = directory.join(".zshrc");
            if let Err(err) = write_private_file_new(&rc_path, ZSH_RC.as_bytes()) {
                let _ = fs::remove_dir_all(&directory);
                return Err(CommandErrorPayload {
                    code: "shell_unavailable".to_string(),
                    message: format!("Failed to write zsh rc: {err}"),
                });
            }
            (
                vec!["-i".to_string()],
                vec![format!("ZDOTDIR={}", directory.display())],
            )
        }
        ShellFlavor::Bash => {
            let rc_path = directory.join(".bashrc");
            if let Err(err) = write_private_file_new(&rc_path, BASH_RC.as_bytes()) {
                let _ = fs::remove_dir_all(&directory);
                return Err(CommandErrorPayload {
                    code: "shell_unavailable".to_string(),
                    message: format!("Failed to write bash rc: {err}"),
                });
            }
            (
                vec![
                    "--rcfile".to_string(),
                    rc_path.to_string_lossy().to_string(),
                    "-i".to_string(),
                ],
                Vec::new(),
            )
        }
    };

    let mut env = build_shell_env(&inner.home, &shell_path, inner.gateway_bin.as_deref());
    env.extend(extra_env);

    let arg_refs: Vec<&str> = args.iter().map(String::as_str).collect();
    let spawned = match spawn_pty_shell(&shell_path, &arg_refs, &working_str, &env) {
        Ok(spawned) => spawned,
        Err(err) => {
            let _ = fs::remove_dir_all(&directory);
            return Err(CommandErrorPayload {
                code: "shell_unavailable".to_string(),
                message: format!("Unable to create a PTY: {err}"),
            });
        }
    };
    // SAFETY: A successful spawn transfers ownership of two distinct open parent descriptors.
    let (terminal, metadata) = unsafe {
        (
            OwnedFd::from_raw_fd(spawned.terminal),
            OwnedFd::from_raw_fd(spawned.metadata),
        )
    };

    let id = Uuid::new_v4().to_string();
    let now = Instant::now();
    let activity_seq = inner.next_activity_seq();
    let session = Session {
        id: id.clone(),
        pid: spawned.pid,
        terminal: Some(terminal),
        metadata: Some(metadata),
        directory,
        flavor,
        initial_cwd: working_str.clone(),
        cwd: working_str,
        phase: "starting".to_string(),
        command_state: "unknown".to_string(),
        exit_code: None,
        shell_exit_code: None,
        shell_exit_signal: None,
        close_reason: None,
        output: Vec::new(),
        end_cursor: 0,
        events: Vec::new(),
        closed_at: None,
        last_output: now,
        last_activity: now,
        activity_seq,
        finished: None,
        observing: false,
        reaped: false,
        terminal_ended_at: None,
    };
    inner.sessions.insert(id.clone(), session);
    Ok(id)
}

fn detect_shell() -> (String, ShellFlavor) {
    if let Ok(shell_env) = std::env::var("SHELL") {
        let trimmed = shell_env.trim();
        let path = Path::new(trimmed);
        if path.is_absolute() && path.is_file() {
            if trimmed.ends_with("/zsh") {
                return (trimmed.to_string(), ShellFlavor::Zsh);
            }
            if trimmed.ends_with("/bash") {
                return (trimmed.to_string(), ShellFlavor::Bash);
            }
        }
    }
    for candidate in ["/bin/bash", "/usr/bin/bash", "/bin/zsh", "/usr/bin/zsh"] {
        let path = Path::new(candidate);
        if path.is_file() {
            let flavor = if candidate.ends_with("/zsh") {
                ShellFlavor::Zsh
            } else {
                ShellFlavor::Bash
            };
            return (candidate.to_string(), flavor);
        }
    }
    ("/bin/bash".to_string(), ShellFlavor::Bash)
}

fn build_shell_env(home: &Path, shell_path: &str, gateway_bin: Option<&Path>) -> Vec<String> {
    let default_path = std::env::var("PATH").unwrap_or_else(|_| {
        "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin".to_string()
    });
    let user = std::env::var("USER")
        .or_else(|_| std::env::var("LOGNAME"))
        .unwrap_or_else(|_| "user".to_string());
    let home_str = home.to_string_lossy().to_string();
    let mut env = vec![
        format!("HOME={home_str}"),
        format!("OKOU_SHELL_HOME={home_str}"),
        format!("PATH={default_path}"),
        "TERM=xterm-256color".to_string(),
        "LANG=en_US.UTF-8".to_string(),
        format!("SHELL={shell_path}"),
        format!("USER={user}"),
        format!("LOGNAME={user}"),
    ];
    if let Some(bin) = gateway_bin {
        env.push(format!("OKOU_GATEWAY_BIN={}", bin.display()));
    }
    env
}

fn drain_terminal(session: &mut Session) {
    let Some(terminal) = session.terminal.as_ref() else {
        return;
    };
    let mut buf = [0u8; 8192];
    let (count, ended) = read_nonblocking(terminal.as_raw_fd(), &mut buf);
    if count > 0 {
        let chunk = buf.get(..count).unwrap_or(&[]);
        session.output.extend_from_slice(chunk);
        session.end_cursor = session.end_cursor.saturating_add(count);
        session.last_output = Instant::now();
        if session.output.len() > MAX_OUTPUT_BUFFER {
            let excess = session.output.len().saturating_sub(MAX_OUTPUT_BUFFER);
            session.output.drain(..excess);
        }
    }
    if ended {
        session.terminal_ended_at = Some(Instant::now());
        drop(session.terminal.take());
    }
}

fn drain_session(sessions: &mut HashMap<String, Session>, session_id: &str) {
    let close_reason = {
        let Some(session) = sessions.get_mut(session_id) else {
            return;
        };
        if !session.is_live() {
            return;
        }
        drain_terminal(session);
        if let Some(metadata) = session.metadata.as_ref() {
            let mut buf = [0u8; 8192];
            let (count, ended) = read_nonblocking(metadata.as_raw_fd(), &mut buf);
            if count > 0 {
                let chunk = buf.get(..count).unwrap_or(&[]);
                session.events.extend_from_slice(chunk);
            }
            if ended {
                drop(session.metadata.take());
            }
        }

        // Parse NUL-delimited 3-tuples: phase\0code\0cwd\0
        while let Some(first) = session.events.iter().position(|&b| b == 0) {
            let Some(second_rel) = session
                .events
                .get(first + 1..)
                .and_then(|s| s.iter().position(|&b| b == 0))
            else {
                break;
            };
            let second = first + 1 + second_rel;
            let Some(third_rel) = session
                .events
                .get(second + 1..)
                .and_then(|s| s.iter().position(|&b| b == 0))
            else {
                break;
            };
            let third = second + 1 + third_rel;

            let phase =
                String::from_utf8_lossy(session.events.get(..first).unwrap_or(&[])).into_owned();
            let code =
                String::from_utf8_lossy(session.events.get(first + 1..second).unwrap_or(&[]))
                    .into_owned();
            let cwd = String::from_utf8_lossy(session.events.get(second + 1..third).unwrap_or(&[]))
                .into_owned();
            session.events.drain(..=third);

            if matches!(phase.as_str(), "ready" | "ready_unknown")
                && let Ok(exit) = code.parse::<i32>()
                && cwd.starts_with('/')
            {
                let was_starting = session.phase == "starting";
                session.phase = "ready".to_string();
                session.cwd = cwd;
                if !was_starting {
                    session.command_state = if phase == "ready" {
                        "completed".to_string()
                    } else {
                        "unknown".to_string()
                    };
                    session.exit_code = if phase == "ready" { Some(exit) } else { None };
                    session.finished = if phase == "ready" {
                        Some(Instant::now())
                    } else {
                        None
                    };
                }
                cleanup_command_files(&session.directory);
            } else if phase == "start" {
                session.phase = "running".to_string();
                session.command_state = "running".to_string();
                session.exit_code = None;
                session.finished = None;
            } else {
                session.command_state = "unknown".to_string();
            }
        }

        if session.events.len() > MAX_METADATA_BUFFER {
            Some("invalid_shell_metadata")
        } else if session.metadata.is_none() && session.phase == "starting" {
            Some("shell_initialization_failed")
        } else {
            if session.metadata.is_none() {
                session.phase = "unavailable".to_string();
                session.command_state = "unknown".to_string();
                session.exit_code = None;
                session.finished = None;
            }
            match poll_shell_exit(session.pid) {
                ShellExitStatus::Exited { code, signal } => {
                    drain_terminal(session);
                    session.reaped = true;
                    session.shell_exit_code = code;
                    session.shell_exit_signal = signal;
                    Some("shell_exited")
                }
                ShellExitStatus::Running => {
                    if let Some(ended_at) = session.terminal_ended_at
                        && ended_at.elapsed() >= Duration::from_millis(100)
                    {
                        Some("terminal_closed")
                    } else {
                        None
                    }
                }
            }
        }
    };

    if let Some(reason) = close_reason {
        close_session(sessions, session_id, reason);
    }
}

fn cleanup_command_files(dir: &Path) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        if let Some(name_str) = name.to_str()
            && name_str.starts_with("command-")
        {
            let _ = fs::remove_file(entry.path());
        }
    }
}

fn close_session(sessions: &mut HashMap<String, Session>, session_id: &str, reason: &str) {
    let Some(session) = sessions.get_mut(session_id) else {
        return;
    };
    if !session.is_live() {
        return;
    }
    session.close_reason = Some(reason.to_string());
    session.closed_at = Some(Instant::now());
    session.phase = "closed".to_string();
    if session.command_state == "running" {
        session.command_state = "unknown".to_string();
    }
    session.stop_process();
    session.release_resources();
}

fn reap_sessions(sessions: &mut HashMap<String, Session>) {
    let live_ids: Vec<String> = sessions
        .values()
        .filter(|s| s.is_live())
        .map(|s| s.id.clone())
        .collect();
    for id in live_ids {
        drain_session(sessions, &id);
    }

    let now = Instant::now();
    let mut closed: Vec<(String, Instant)> = sessions
        .values()
        .filter_map(|s| s.closed_at.map(|at| (s.id.clone(), at)))
        .filter(|(_, at)| now.saturating_duration_since(*at) < CLOSED_RETENTION)
        .collect();
    closed.sort_by_key(|a| std::cmp::Reverse(a.1));
    let retained: HashSet<String> = closed
        .into_iter()
        .take(MAX_RETAINED_CLOSED)
        .map(|(id, _)| id)
        .collect();
    sessions.retain(|id, session| session.is_live() || retained.contains(id));
}

const ZSH_RC: &str = r#"
zmodload zsh/system || return 1
sysopen -w -o cloexec -u _okou_shell_events /dev/fd/3 || return 1
exec 3>&-
if [[ -r "$OKOU_SHELL_HOME/.zshrc" ]]; then
  ZDOTDIR="$OKOU_SHELL_HOME" source "$OKOU_SHELL_HOME/.zshrc"
fi
unset HISTFILE ZDOTDIR OKOU_SHELL_HOME
unsetopt ZLE
stty -echo 2>/dev/null || true
zmodload zsh/parameter
function _okou_shell_ready() {
  local code=$?
  local phase=ready
  if (( code > 128 )) && [[ "${(j: :)jobstates}" == *suspended* ]]; then
    phase=ready_unknown
  fi
  builtin printf '%s\0%s\0%s\0' "$phase" "$code" "$PWD" >&$_okou_shell_events
}
function _okou_shell_start() {
  builtin printf '%s\0%s\0%s\0' start 0 "$PWD" >&$_okou_shell_events
}
precmd_functions=(_okou_shell_ready ${precmd_functions:#_okou_shell_ready})
preexec_functions=(_okou_shell_start ${preexec_functions:#_okou_shell_start})
PROMPT='%# '
RPROMPT=''
"#;

// Compatible with both GNU bash 5.x (Linux) and bash 3.2 (macOS).
const BASH_RC: &str = r#"
exec 9>&3
exec 3>&-
if [[ -r "$OKOU_SHELL_HOME/.bashrc" ]]; then
  source "$OKOU_SHELL_HOME/.bashrc"
fi
unset HISTFILE OKOU_SHELL_HOME
stty -echo 2>/dev/null || true
_okou_in_prompt=1
_okou_shell_ready() {
  local code=$?
  _okou_in_prompt=1
  builtin printf '%s\0%s\0%s\0' ready "$code" "$PWD" >&9
}
_okou_shell_start() {
  if [[ "$_okou_in_prompt" == "1" && "$BASH_COMMAND" != "_okou_shell_ready"* ]]; then
    _okou_in_prompt=0
    builtin printf '%s\0%s\0%s\0' start 0 "$PWD" >&9
  fi
}
PROMPT_COMMAND="_okou_shell_ready"
trap '_okou_shell_start' DEBUG
PS1='$ '
PS2=''
"#;

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn executes_command_tracks_cwd_and_exit_code_and_closes() {
        let dir = tempfile::tempdir().unwrap();
        let sub = dir.path().join("workspace");
        fs::create_dir(&sub).unwrap();
        let perm = Uuid::new_v4().to_string();
        let shells = ShellSessions::new(
            dir.path().to_path_buf(),
            Some(PathBuf::from("/usr/local/bin/okou-gateway")),
            Some(perm.clone()),
        );

        let first = shells
            .execute(
                "shell.cmd",
                json!({
                    "command": format!("cd '{}' && echo hello-okou && echo $OKOU_GATEWAY_BIN", sub.display()),
                    "waitMs": 5000,
                    "shellPermissionId": perm,
                }),
                Duration::from_secs(10),
            )
            .await
            .unwrap();

        assert_eq!(
            first.get("reason").and_then(Value::as_str),
            Some("command_completed")
        );
        let output_b64 = first.get("outputBase64").and_then(Value::as_str).unwrap();
        let output = String::from_utf8(
            base64::engine::general_purpose::STANDARD
                .decode(output_b64)
                .unwrap(),
        )
        .unwrap();
        assert!(output.contains("hello-okou"), "output was: {output:?}");
        assert!(
            output.contains("/usr/local/bin/okou-gateway"),
            "output was: {output:?}"
        );

        let session = first.get("session").unwrap();
        let session_id = session
            .get("id")
            .and_then(Value::as_str)
            .unwrap()
            .to_string();
        assert_eq!(session.get("exitCode").and_then(Value::as_i64), Some(0));
        assert_eq!(
            session.get("cwd").and_then(Value::as_str),
            Some(sub.to_string_lossy().as_ref())
        );

        // Non-zero exit code is preserved in the same session.
        let second = shells
            .execute(
                "shell.cmd",
                json!({
                    "sessionId": session_id,
                    "command": "(exit 7)",
                    "waitMs": 5000,
                    "shellPermissionId": perm,
                }),
                Duration::from_secs(10),
            )
            .await
            .unwrap();
        assert_eq!(
            second
                .get("session")
                .and_then(|s| s.get("exitCode"))
                .and_then(Value::as_i64),
            Some(7)
        );

        // Close session and verify list is empty.
        let closed = shells
            .execute(
                "shell.close",
                json!({
                    "sessionId": session_id,
                    "shellPermissionId": perm,
                }),
                Duration::from_secs(5),
            )
            .await
            .unwrap();
        assert_eq!(
            closed
                .get("session")
                .and_then(|s| s.get("state"))
                .and_then(Value::as_str),
            Some("closed")
        );

        let listed = shells
            .execute(
                "shell.list",
                json!({ "shellPermissionId": perm }),
                Duration::from_secs(5),
            )
            .await
            .unwrap();
        assert_eq!(
            listed
                .get("sessions")
                .and_then(Value::as_array)
                .map(Vec::len),
            Some(0)
        );
    }

    #[tokio::test]
    async fn rejects_mismatched_shell_permission() {
        let dir = tempfile::tempdir().unwrap();
        let shells = ShellSessions::new(
            dir.path().to_path_buf(),
            None,
            Some(Uuid::new_v4().to_string()),
        );
        let err = shells
            .execute(
                "shell.list",
                json!({ "shellPermissionId": Uuid::new_v4().to_string() }),
                Duration::from_secs(5),
            )
            .await
            .unwrap_err();
        assert_eq!(err.code, "permission_denied");
    }

    #[test]
    fn raise_open_file_limit_meets_target_cap() {
        let raised = raise_open_file_limit().expect("expected getrlimit/setrlimit to succeed");
        let mut rl = libc::rlimit {
            rlim_cur: 0,
            rlim_max: 0,
        };
        assert_eq!(unsafe { libc::getrlimit(libc::RLIMIT_NOFILE, &mut rl) }, 0);
        let expected = rl.rlim_max.min(TARGET_OPEN_FILES);
        assert!(raised >= expected, "raised={raised} expected>={expected}");
        assert_eq!(rl.rlim_cur, raised);
    }

    #[tokio::test]
    async fn evicts_lru_idle_session_at_limit_and_protects_running_sessions() {
        let dir = tempfile::tempdir().unwrap();
        let perm = Uuid::new_v4().to_string();
        let shells =
            ShellSessions::with_max_sessions(dir.path().to_path_buf(), None, Some(perm.clone()), 2);

        let first = shells
            .execute(
                "shell.cmd",
                json!({
                    "command": "echo first",
                    "newSession": true,
                    "waitMs": 5000,
                    "shellPermissionId": perm,
                }),
                Duration::from_secs(10),
            )
            .await
            .unwrap();
        let first_id = first["session"]["id"].as_str().unwrap().to_string();

        let second = shells
            .execute(
                "shell.cmd",
                json!({
                    "command": "echo second",
                    "newSession": true,
                    "waitMs": 5000,
                    "shellPermissionId": perm,
                }),
                Duration::from_secs(10),
            )
            .await
            .unwrap();
        let second_id = second["session"]["id"].as_str().unwrap().to_string();

        // Invalid cwd at capacity fails without evicting an idle session.
        let bad_cwd = shells
            .execute(
                "shell.cmd",
                json!({
                    "command": "echo nope",
                    "newSession": true,
                    "cwd": "/nonexistent-okou-gateway-dir",
                    "waitMs": 2000,
                    "shellPermissionId": perm,
                }),
                Duration::from_secs(5),
            )
            .await
            .unwrap_err();
        assert_eq!(bad_cwd.code, "invalid_arguments");
        let listed = shells
            .execute(
                "shell.list",
                json!({ "shellPermissionId": perm }),
                Duration::from_secs(5),
            )
            .await
            .unwrap();
        assert_eq!(listed["sessions"].as_array().map(Vec::len), Some(2));

        // Touch the first session so the second becomes least recently used.
        shells
            .execute(
                "shell.cmd",
                json!({
                    "sessionId": first_id,
                    "command": "echo touch",
                    "waitMs": 5000,
                    "shellPermissionId": perm,
                }),
                Duration::from_secs(10),
            )
            .await
            .unwrap();

        // Creating a third session evicts the least recently used idle session (second).
        let third = shells
            .execute(
                "shell.cmd",
                json!({
                    "command": "echo third",
                    "newSession": true,
                    "waitMs": 5000,
                    "shellPermissionId": perm,
                }),
                Duration::from_secs(10),
            )
            .await
            .unwrap();
        let third_id = third["session"]["id"].as_str().unwrap().to_string();

        let second_status = shells
            .execute(
                "shell.status",
                json!({ "sessionId": second_id, "shellPermissionId": perm }),
                Duration::from_secs(5),
            )
            .await
            .unwrap();
        assert_eq!(second_status["session"]["state"].as_str(), Some("closed"));
        assert_eq!(
            second_status["session"]["closeReason"].as_str(),
            Some("evicted")
        );

        let first_status = shells
            .execute(
                "shell.status",
                json!({ "sessionId": first_id, "shellPermissionId": perm }),
                Duration::from_secs(5),
            )
            .await
            .unwrap();
        assert_eq!(first_status["session"]["state"].as_str(), Some("open"));

        // When all live sessions are actively running foreground commands, none are evicted.
        shells
            .execute(
                "shell.cmd",
                json!({
                    "sessionId": first_id,
                    "command": "sleep 60",
                    "waitMs": 1000,
                    "shellPermissionId": perm,
                }),
                Duration::from_secs(5),
            )
            .await
            .unwrap();
        shells
            .execute(
                "shell.cmd",
                json!({
                    "sessionId": third_id,
                    "command": "sleep 60",
                    "waitMs": 1000,
                    "shellPermissionId": perm,
                }),
                Duration::from_secs(5),
            )
            .await
            .unwrap();

        let blocked = shells
            .execute(
                "shell.cmd",
                json!({
                    "command": "echo fourth",
                    "newSession": true,
                    "waitMs": 2000,
                    "shellPermissionId": perm,
                }),
                Duration::from_secs(5),
            )
            .await
            .unwrap_err();
        assert_eq!(blocked.code, "shell_unavailable");

        shells.retire_all("test_cleanup").await;
    }
}
