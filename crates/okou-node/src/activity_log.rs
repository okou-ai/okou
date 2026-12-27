use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::Path;
use std::sync::{Mutex, OnceLock, PoisonError};

use chrono::{SecondsFormat, Utc};
use serde::Serialize;

use crate::config::{ensure_private_dir, home_dir};

static LOG_OPTIONS: OnceLock<(bool, bool)> = OnceLock::new();

pub fn configure(enabled: bool, shareable: bool) {
    let _ = LOG_OPTIONS.set((enabled, shareable));
}

const MAX_ACTIVITY_LOG_BYTES: u64 = 1024 * 1024;
const COMPACT_RETAIN_LINES: usize = 200;
pub(crate) const MAX_INLINE_PREVIEW_BYTES: usize = 64 * 1024;

/// Caller-supplied labels that link an activity record to its chat thread.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub(crate) struct ActivityLabels {
    pub reason: Option<String>,
    pub thread_id: Option<String>,
    pub thread_title: Option<String>,
}

impl ActivityLabels {
    /// Trims each label and drops empty ones.
    pub fn new(reason: Option<&str>, thread_id: Option<&str>, thread_title: Option<&str>) -> Self {
        if matches!(LOG_OPTIONS.get(), Some((_, true))) {
            return Self::default();
        }
        let clean = |value: Option<&str>| {
            value
                .map(str::trim)
                .filter(|value| !value.is_empty())
                .map(ToOwned::to_owned)
        };
        Self {
            reason: clean(reason),
            thread_id: clean(thread_id),
            thread_title: clean(thread_title),
        }
    }
}

#[derive(Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PipeActivityRecord {
    pub id: String,
    pub kind: &'static str,
    pub status: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub thread_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub thread_title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub command: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cwd: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub source: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub destination: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bytes_transferred: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub host: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub port: Option<u16>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub pid: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub exit_code: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub signal: Option<String>,
    pub started_at: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub finished_at: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub stdout: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub stderr: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub remote_stdout_path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub remote_stderr_path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub stdout_truncated: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub stderr_truncated: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

pub(crate) fn now_iso8601() -> String {
    Utc::now().to_rfc3339_opts(SecondsFormat::Millis, true)
}

pub(crate) fn append_activity_record(record: &PipeActivityRecord) {
    if matches!(LOG_OPTIONS.get(), Some((false, _))) {
        return;
    }
    if let Ok(home) = home_dir() {
        // Activity logging is best effort, even after a successful transfer.
        let _ = append_activity_record_to(&home.join(".okou"), record);
    }
}

/// Serializes appends with compaction in this process. Compaction rewrites the
/// file and renames it into place, which would drop a record appended by
/// another task in between.
static LOG_WRITE: Mutex<()> = Mutex::new(());

fn append_activity_record_to(root: &Path, record: &PipeActivityRecord) -> io::Result<()> {
    let _write = LOG_WRITE.lock().unwrap_or_else(PoisonError::into_inner);
    // Recursive creation under a restrictive umask can leave a new .okou
    // unwritable before the OS gets to create pipe.
    if !root.try_exists()? {
        ensure_private_dir(root)?;
    }
    let dir = root.join("pipe");
    ensure_private_dir(&dir)?;
    let path = dir.join("activity.jsonl");
    let mut line = serde_json::to_vec(record)?;
    line.push(b'\n');
    let (mut file, previous_len) = open_log(&path)?;
    file.write_all(&line)?;
    if previous_len + line.len() as u64 > MAX_ACTIVITY_LOG_BYTES {
        compact(&dir, &path)?;
    }
    Ok(())
}

fn open_log(path: &Path) -> io::Result<(File, u64)> {
    let flags = libc::O_NOFOLLOW | libc::O_NONBLOCK;
    let mut options = OpenOptions::new();
    options
        .create(true)
        .append(true)
        .mode(0o600)
        .custom_flags(flags);
    let file = match options.open(path) {
        // A previous node may have left a 0400 log after compaction.
        Err(err) if err.kind() == io::ErrorKind::PermissionDenied => {
            let old = File::options().read(true).custom_flags(flags).open(path)?;
            ensure_log_permissions(&old)?;
            options.open(path)?
        }
        result => result?,
    };
    let len = ensure_log_permissions(&file)?.len();
    Ok((file, len))
}

fn ensure_log_permissions(file: &File) -> io::Result<fs::Metadata> {
    let meta = file.metadata()?;
    if !meta.is_file() || meta.nlink() != 1 || meta.uid() != nix::unistd::geteuid().as_raw() {
        return Err(io::Error::other("Expected a private activity log"));
    }
    if meta.mode() & 0o7777 != 0o600 {
        file.set_permissions(fs::Permissions::from_mode(0o600))?;
    }
    Ok(meta)
}

fn compact(dir: &Path, path: &Path) -> io::Result<()> {
    let content = fs::read_to_string(path)?;
    let lines: Vec<&str> = content.lines().filter(|l| !l.is_empty()).collect();
    let start = lines.len().saturating_sub(COMPACT_RETAIN_LINES);
    let mut kept = lines.get(start..).unwrap_or(&[]).join("\n");
    kept.push('\n');
    let mut tmp = tempfile::NamedTempFile::new_in(dir)?;
    tmp.as_file()
        .set_permissions(fs::Permissions::from_mode(0o600))?;
    tmp.write_all(kept.as_bytes())?;
    tmp.persist(path)?;
    Ok(())
}

pub(crate) fn read_bounded_preview(path: &Path, max_bytes: usize) -> Option<String> {
    let file = File::open(path).ok()?;
    let mut buf = Vec::new();
    file.take(max_bytes as u64).read_to_end(&mut buf).ok()?;
    if buf.is_empty() {
        return None;
    }
    Some(String::from_utf8_lossy(&buf).into_owned())
}

pub(crate) fn parse_rsync_activity_meta(args: &[String]) -> (&'static str, Option<String>) {
    let kind = if args.iter().any(|a| a == "--sender") {
        "download"
    } else {
        "upload"
    };
    if let Some(dot_idx) = args.iter().position(|a| a == ".")
        && let Some(candidate) = args.get(dot_idx + 1)
        && !candidate.starts_with('-')
    {
        return (kind, Some(candidate.clone()));
    }
    if let Some(last) = args.last()
        && last != "."
        && !last.starts_with('-')
    {
        return (kind, Some(last.clone()));
    }
    (kind, None)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_rsync_direction_and_target() {
        let up = vec![
            "--server".to_string(),
            "-logDtpre.iLsfx".to_string(),
            ".".to_string(),
            "/tmp/dir/".to_string(),
        ];
        assert_eq!(
            parse_rsync_activity_meta(&up),
            ("upload", Some("/tmp/dir/".to_string()))
        );

        let down = vec![
            "--server".to_string(),
            "--sender".to_string(),
            "-logDtpre.iLsfx".to_string(),
            ".".to_string(),
            "/tmp/file.bin".to_string(),
        ];
        assert_eq!(
            parse_rsync_activity_meta(&down),
            ("download", Some("/tmp/file.bin".to_string()))
        );
    }

    #[test]
    fn writes_and_reads_activity_jsonl() {
        let dir = tempfile::tempdir().expect("tempdir");
        let log_path = dir.path().join("pipe").join("activity.jsonl");
        append_activity_record_to(
            dir.path(),
            &PipeActivityRecord {
                id: "job-1".to_string(),
                kind: "exec",
                status: "exited",
                thread_id: Some("thread-123".to_string()),
                thread_title: Some("Desktop Logs".to_string()),
                command: Some("echo hi".to_string()),
                exit_code: Some(0),
                started_at: now_iso8601(),
                finished_at: Some(now_iso8601()),
                stdout: Some("hi\n".to_string()),
                ..Default::default()
            },
        )
        .unwrap();
        let content = fs::read_to_string(&log_path).expect("read activity");
        let val: serde_json::Value = serde_json::from_str(content.trim()).expect("valid json");
        assert_eq!(val["id"], "job-1");
        assert_eq!(val["kind"], "exec");
        assert_eq!(val["threadId"], "thread-123");
        assert_eq!(val["threadTitle"], "Desktop Logs");
        assert_eq!(val["exitCode"], 0);
        assert_eq!(val["stdout"], "hi\n");
    }

    #[test]
    fn leaves_linked_log_targets_untouched() {
        let root = tempfile::tempdir().unwrap();
        let dir = root.path().join("pipe");
        fs::create_dir(&dir).unwrap();
        let log = dir.join("activity.jsonl");
        let target = root.path().join("other");
        fs::write(&target, "original").unwrap();
        fs::set_permissions(&target, fs::Permissions::from_mode(0o400)).unwrap();

        for link in [std::os::unix::fs::symlink, fs::hard_link] {
            link(&target, &log).unwrap();
            assert!(
                append_activity_record_to(root.path(), &PipeActivityRecord::default()).is_err()
            );
            assert_eq!(fs::metadata(&target).unwrap().mode() & 0o777, 0o400);
            assert_eq!(fs::read_to_string(&target).unwrap(), "original");
            fs::remove_file(&log).unwrap();
        }
    }

    #[test]
    fn read_bounded_preview_handles_empty_short_and_truncated_files() {
        let dir = tempfile::tempdir().expect("tempdir");
        let empty = dir.path().join("empty.log");
        fs::write(&empty, b"").expect("write empty");
        assert_eq!(read_bounded_preview(&empty, 64), None);

        let short = dir.path().join("short.log");
        fs::write(&short, b"hello world").expect("write short");
        assert_eq!(
            read_bounded_preview(&short, 64),
            Some("hello world".to_string())
        );

        let long = dir.path().join("long.log");
        fs::write(&long, "a".repeat(200)).expect("write long");
        assert_eq!(read_bounded_preview(&long, 50), Some("a".repeat(50)));
    }
}
