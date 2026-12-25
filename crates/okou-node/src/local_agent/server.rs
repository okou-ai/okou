use std::fs;
use std::io::{self, Read, Write};
use std::os::unix::fs::{FileTypeExt, MetadataExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader as TokioBufReader};
use tokio::net::{UnixListener, UnixStream};
use tokio::time::timeout;
use tokio_util::task::AbortOnDropHandle;

use crate::config::config_path;
#[cfg(target_os = "macos")]
use crate::config::home_dir;

use super::{Harness, Hub, RelayEnvelope, now_ms, socket_path};

const MAX_RELAY_BYTES: usize = 512 * 1024;
const STDIN_CAP_SECS: u64 = 3;
const GC_INTERVAL_SECS: u64 = 30;

fn current_uid() -> u32 {
    // SAFETY: getuid has no preconditions.
    unsafe { libc::getuid() }
}

/// Start the same-UID Unix domain socket listener for `okou-node hook-relay`
/// and expire idle sessions after retention.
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

    Ok(tokio::spawn(async move {
        let gc_hub = hub.clone();
        let _gc = AbortOnDropHandle::new(tokio::spawn(async move {
            let mut interval = tokio::time::interval(Duration::from_secs(GC_INTERVAL_SECS));
            interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            interval.tick().await;
            loop {
                interval.tick().await;
                if gc_hub.has_sessions() {
                    gc_hub.gc(now_ms());
                }
            }
        }));
        loop {
            match listener.accept().await {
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
    hub.ingest_status(&envelope);
    let _ = writer.write_all(b"{\"ok\":true}\n").await;
    let _ = writer.flush().await;
    Ok(())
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
/// Always non-blocking and fails open when the daemon is unavailable.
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

    // Print safe no-op stdout BEFORE socket I/O so hooks never block the terminal.
    write_noop_stdout(harness, &event);

    let envelope = RelayEnvelope {
        v: 1,
        harness,
        event,
        observed_at_ms: now_ms(),
        payload,
    };
    send_to_daemon(&envelope, Duration::from_secs(2)).await;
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

async fn send_to_daemon(env: &RelayEnvelope, read_timeout: Duration) {
    let Ok(encoded) = serde_json::to_string(env) else {
        return;
    };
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
        let _ = timeout(read_timeout, reader.read_line(&mut line)).await;
        return;
    }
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

    #[tokio::test]
    async fn listener_ingests_non_blocking_events_and_acknowledges_promptly() {
        use super::super::{SessionStatus, canonicalize_dir};

        let temp = tempfile::tempdir().unwrap();
        let base = temp.path().join("node.json");
        let hub = Arc::new(Hub::new());
        let mut rev_rx = hub.subscribe();

        let _server = AbortOnDropHandle::new(listen(&base, hub.clone()).unwrap());

        let repo = temp.path().join("repo");
        fs::create_dir(&repo).unwrap();
        let repo_str = canonicalize_dir(&repo.to_string_lossy());
        let stream = UnixStream::connect(socket_path(&base)).await.unwrap();
        let (reader, mut writer) = stream.into_split();
        let envelope = RelayEnvelope {
            v: 1,
            harness: Harness::Claude,
            event: "PermissionRequest".to_string(),
            observed_at_ms: 1_700_000_000_000,
            payload: json!({
                "session_id": "s-1",
                "cwd": repo_str,
                "tool_name": "Bash",
                "tool_input": { "command": "echo ok" }
            }),
        };
        writer
            .write_all(format!("{}\n", serde_json::to_string(&envelope).unwrap()).as_bytes())
            .await
            .unwrap();
        writer.flush().await.unwrap();

        let mut reader = TokioBufReader::new(reader);
        let mut reply = String::new();
        timeout(Duration::from_secs(1), reader.read_line(&mut reply))
            .await
            .expect("relay should acknowledge immediately without blocking")
            .unwrap();
        assert_eq!(reply.trim(), r#"{"ok":true}"#);

        timeout(Duration::from_secs(1), rev_rx.changed())
            .await
            .expect("status should update promptly")
            .unwrap();
        let snap = hub.sessions_snapshot(&repo_str);
        assert_eq!(snap.sessions.len(), 1);
        assert_eq!(snap.sessions[0].status, SessionStatus::WaitingApproval);
        assert_eq!(snap.sessions[0].activity, "echo ok");
    }
}
