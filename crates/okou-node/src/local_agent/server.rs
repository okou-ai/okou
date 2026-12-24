use std::fs::{self, OpenOptions};
use std::io::{self, BufRead, BufReader, Read, Write};
use std::os::unix::fs::{FileTypeExt, MetadataExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader as TokioBufReader};
use tokio::net::{UnixListener, UnixStream};
use tokio::time::timeout;

use crate::config::{config_path, home_dir};
use crate::local_agent::state::spawn_stop_transcript_read;

use super::{
    ApprovalDecision, HOLD_BUDGET_SECS, Harness, Hub, RELAY_WAIT_SECS, RelayEnvelope,
    ResolutionOutcome, now_ms, socket_path, spool_path,
};

const MAX_RELAY_BYTES: usize = 512 * 1024;
const STDIN_CAP_SECS: u64 = 3;
const SPOOL_MAX_BYTES: u64 = 1024 * 1024;

fn current_uid() -> u32 {
    // SAFETY: getuid has no preconditions.
    unsafe { libc::getuid() }
}

/// Start the same-UID Unix domain socket listener for `okou-node hook-relay`,
/// drain any spooled events, and run periodic session liveness GC.
pub fn listen(base: &Path, hub: Arc<Hub>) -> io::Result<tokio::task::JoinHandle<()>> {
    let path = socket_path(base);
    if let Ok(meta) = fs::symlink_metadata(&path) {
        if meta.file_type().is_socket() && meta.uid() == current_uid() {
            let _ = fs::remove_file(&path);
        } else {
            return Err(io::Error::new(
                io::ErrorKind::AlreadyExists,
                "Refusing to replace non-socket local-agent path",
            ));
        }
    }
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let listener = UnixListener::bind(&path)?;
    fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;

    let home = home_dir().ok();
    if let Some(ref home_path) = home {
        drain_spool(&spool_path(home_path), &hub);
    }

    Ok(tokio::spawn(async move {
        let mut gc_interval = tokio::time::interval(Duration::from_secs(15));
        gc_interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        // Consume the immediate first tick so GC and hook re-inspection run after 15s.
        gc_interval.tick().await;
        loop {
            tokio::select! {
                _ = gc_interval.tick() => {
                    hub.gc(now_ms());
                    if let Some(ref home_path) = home {
                        hub.set_hooks_health(super::hooks::inspect_hooks(home_path));
                    }
                }
                accepted = listener.accept() => {
                    match accepted {
                        Ok((stream, _)) => {
                            let hub = hub.clone();
                            tokio::spawn(async move {
                                let _ = handle_client(stream, hub).await;
                            });
                        }
                        Err(err) => {
                            tracing::warn!(%err, "local-agent socket accept failed");
                            tokio::time::sleep(Duration::from_millis(50)).await;
                        }
                    }
                }
            }
        }
    }))
}

async fn handle_client(stream: UnixStream, hub: Arc<Hub>) -> io::Result<()> {
    if stream.peer_cred()?.uid() != current_uid() {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    let (reader, mut writer) = stream.into_split();
    let mut reader = TokioBufReader::new(reader);
    let mut line = String::new();
    let n = timeout(Duration::from_secs(5), reader.read_line(&mut line)).await??;
    if n == 0 || line.len() > MAX_RELAY_BYTES {
        return Ok(());
    }
    let Ok(envelope) = serde_json::from_str::<RelayEnvelope>(line.trim()) else {
        return Ok(());
    };

    if envelope.expects_decision && envelope.harness.can_approve_externally() {
        let (approval_id, rx) = hub.register_approval(&envelope);
        let mut eof_buf = [0_u8; 1];
        let decision = tokio::select! {
            res = rx => match res {
                Ok(dec) => dec,
                Err(_) => ApprovalDecision::pass(),
            },
            _ = tokio::time::sleep(Duration::from_secs(HOLD_BUDGET_SECS)) => {
                hub.cancel_approval(&approval_id, ResolutionOutcome::Timeout);
                ApprovalDecision::pass()
            }
            read_res = reader.read(&mut eof_buf) => {
                // Hook process was killed (typically user answered in local terminal).
                if matches!(read_res, Ok(0) | Err(_)) {
                    hub.cancel_approval(&approval_id, ResolutionOutcome::Terminal);
                    return Ok(());
                }
                ApprovalDecision::pass()
            }
        };
        let encoded =
            serde_json::to_string(&decision).unwrap_or_else(|_| r#"{"decision":"pass"}"#.into());
        let _ = writer.write_all(encoded.as_bytes()).await;
        let _ = writer.write_all(b"\n").await;
        let _ = writer.flush().await;
        return Ok(());
    }

    if let Some((session_key, transcript_path)) = hub.ingest_status(&envelope) {
        spawn_stop_transcript_read(hub, session_key, transcript_path);
    }
    let _ = writer.write_all(b"{\"ok\":true}\n").await;
    let _ = writer.flush().await;
    Ok(())
}

fn drain_spool(path: &Path, hub: &Hub) {
    let Ok(file) = fs::File::open(path) else {
        return;
    };
    let reader = BufReader::new(file);
    for line in reader.lines().map_while(Result::ok) {
        if let Ok(env) = serde_json::from_str::<RelayEnvelope>(&line)
            && !env.expects_decision
        {
            let _ = hub.ingest_status(&env);
        }
    }
    let _ = fs::remove_file(path);
}

fn append_spool(home: &Path, env: &RelayEnvelope) {
    let path = spool_path(home);
    if let Ok(meta) = fs::metadata(&path)
        && meta.len() >= SPOOL_MAX_BYTES
    {
        return;
    }
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if let Ok(mut file) = OpenOptions::new().create(true).append(true).open(&path)
        && let Ok(line) = serde_json::to_string(env)
    {
        let _ = writeln!(file, "{line}");
    }
}

fn candidate_socket_paths() -> Vec<PathBuf> {
    let mut paths = Vec::new();
    if let Ok(override_sock) = std::env::var("OKOU_LOCAL_AGENT_SOCKET")
        && !override_sock.is_empty()
    {
        paths.push(PathBuf::from(override_sock));
    }
    #[cfg(target_os = "macos")]
    if let Ok(home) = home_dir() {
        paths.push(socket_path(&crate::doctor::embedded_path(&home)));
    }
    if let Ok(cfg) = config_path() {
        paths.push(socket_path(&cfg));
    }
    paths
}

/// CLI entrypoint for `okou-node hook-relay --harness <claude|codex|antigravity> [--event <name>]`.
/// Always fails open with safe stdout so an offline daemon never blocks the user's terminal.
pub async fn run_hook_relay(harness: Harness, event_override: Option<String>) {
    let raw_stdin = read_bounded_json_stdin(Duration::from_secs(STDIN_CAP_SECS)).await;
    let payload: Value = serde_json::from_str(raw_stdin.trim()).unwrap_or_else(|_| json!({}));

    let event = event_override
        .or_else(|| {
            payload
                .get("hook_event_name")
                .or_else(|| payload.get("hookEventName"))
                .and_then(Value::as_str)
                .map(str::to_string)
        })
        .unwrap_or_else(|| "Unknown".to_string());

    let expects_decision = harness.can_approve_externally() && event == "PermissionRequest";
    let envelope = RelayEnvelope {
        v: 1,
        harness,
        event: event.clone(),
        expects_decision,
        pid: std::process::id(),
        ppid: parent_pid(),
        observed_at_ms: now_ms(),
        payload,
    };

    if !expects_decision {
        // Print safe no-op stdout BEFORE socket I/O so non-decision events add zero latency.
        write_noop_stdout(harness, &event);
        if send_to_daemon(&envelope, Duration::from_secs(2))
            .await
            .is_none()
            && let Ok(home) = home_dir()
        {
            append_spool(&home, &envelope);
        }
        return;
    }

    let reply = send_to_daemon(&envelope, Duration::from_secs(RELAY_WAIT_SECS)).await;
    let out = match reply {
        Some(dec) if dec.decision == "allow" => json!({
            "hookSpecificOutput": {
                "hookEventName": "PermissionRequest",
                "decision": { "behavior": "allow" }
            }
        })
        .to_string(),
        Some(dec) if dec.decision == "deny" => {
            let mut d = serde_json::Map::new();
            d.insert("behavior".to_string(), Value::String("deny".to_string()));
            if let Some(msg) = dec.message {
                d.insert("message".to_string(), Value::String(msg));
            }
            json!({
                "hookSpecificOutput": {
                    "hookEventName": "PermissionRequest",
                    "decision": Value::Object(d)
                }
            })
            .to_string()
        }
        _ => "{}".to_string(),
    };
    let _ = writeln!(io::stdout(), "{out}");
    let _ = io::stdout().flush();
}

pub fn write_noop_stdout(harness: Harness, event: &str) {
    // Antigravity PreToolUse must emit completely empty stdout to defer to agy's own reviewer.
    if harness == Harness::Antigravity {
        if event == "PreToolUse" || event == "StatusLine" {
            return;
        }
        if event == "Stop" {
            let _ = writeln!(io::stdout(), r#"{{"decision":""}}"#);
            let _ = io::stdout().flush();
            return;
        }
    }
    let _ = writeln!(io::stdout(), "{{}}");
    let _ = io::stdout().flush();
}

async fn send_to_daemon(env: &RelayEnvelope, read_timeout: Duration) -> Option<ApprovalDecision> {
    let encoded = serde_json::to_string(env).ok()?;
    for sock in candidate_socket_paths() {
        let Ok(Ok(stream)) = timeout(Duration::from_millis(500), UnixStream::connect(&sock)).await
        else {
            continue;
        };
        let (reader, mut writer) = stream.into_split();
        if writer.write_all(encoded.as_bytes()).await.is_err()
            || writer.write_all(b"\n").await.is_err()
            || writer.flush().await.is_err()
        {
            continue;
        }
        let mut reader = TokioBufReader::new(reader);
        let mut line = String::new();
        match timeout(read_timeout, reader.read_line(&mut line)).await {
            Ok(Ok(n)) if n > 0 => {
                if env.expects_decision {
                    return serde_json::from_str::<ApprovalDecision>(line.trim()).ok();
                }
                return Some(ApprovalDecision::pass());
            }
            _ => return None,
        }
    }
    None
}

/// Reads stdin until a complete top-level JSON object is received, EOF arrives,
/// or the timeout elapses — prevents hangs when `agy` keeps stdin open without EOF.
async fn read_bounded_json_stdin(cap: Duration) -> String {
    let task = tokio::task::spawn_blocking(read_complete_json_from_reader_stdin);
    match timeout(cap, task).await {
        Ok(Ok(text)) => text,
        _ => String::new(),
    }
}

fn read_complete_json_from_reader_stdin() -> String {
    let stdin = io::stdin();
    read_complete_json_from_reader(stdin.lock())
}

pub(crate) fn read_complete_json_from_reader<R: Read>(mut reader: R) -> String {
    let mut buf = Vec::with_capacity(1024);
    let mut chunk = [0_u8; 1024];
    let mut started = false;
    let mut in_string = false;
    let mut escaped = false;
    let mut depth: usize = 0;

    while buf.len() < MAX_RELAY_BYTES {
        let n = match reader.read(&mut chunk) {
            Ok(0) | Err(_) => break,
            Ok(n) => n,
        };
        let Some(slice) = chunk.get(..n) else {
            break;
        };
        let base = buf.len();
        buf.extend_from_slice(slice);
        for (offset, &b) in slice.iter().enumerate() {
            if in_string {
                if escaped {
                    escaped = false;
                } else if b == b'\\' {
                    escaped = true;
                } else if b == b'"' {
                    in_string = false;
                }
                continue;
            }
            match b {
                b'"' => in_string = true,
                b'{' | b'[' => {
                    started = true;
                    depth += 1;
                }
                b'}' | b']' => {
                    depth = depth.saturating_sub(1);
                    if started && depth == 0 {
                        buf.truncate(base + offset + 1);
                        return String::from_utf8_lossy(&buf).into_owned();
                    }
                }
                _ => {}
            }
        }
    }
    String::from_utf8_lossy(&buf).into_owned()
}

fn parent_pid() -> u32 {
    // SAFETY: getppid has no preconditions.
    let raw = unsafe { libc::getppid() };
    u32::try_from(raw).unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn stops_reading_immediately_after_complete_json_object() {
        let input = br#"{"hookEventName":"PreToolUse","cwd":"/tmp/a"}trailing-unclosed-pipe"#;
        let out = read_complete_json_from_reader(Cursor::new(input));
        assert_eq!(out, r#"{"hookEventName":"PreToolUse","cwd":"/tmp/a"}"#);
        let parsed: Value = serde_json::from_str(&out).expect("valid json");
        assert_eq!(parsed["hookEventName"], "PreToolUse");
    }
}
