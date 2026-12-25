//! `svc:exec` scripts, which `okou remote exec` sends. A script runs like one
//! command typed into a terminal: in the user's login shell with the
//! terminal's environment, in its own session, with stdout and stderr written
//! to files on the computer. Clients request either a bounded preview at
//! exit or a live byte stream. Closing the stream only
//! stops the relay and the command keeps running, as the legacy remote exec
//! did; a SIGNAL message is the way to stop it.

use std::ffi::CString;
use std::fs::{self, File, OpenOptions};
use std::io;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::process::ChildStdin;
use tokio::sync::{Notify, mpsc, watch};

use crate::activity_log::{
    ActivityLabels, MAX_INLINE_PREVIEW_BYTES, PipeActivityRecord, append_activity_record,
    now_iso8601, read_bounded_preview,
};
use crate::config::ensure_private_dir;
use crate::directories::DirectoryBrowser;
use crate::node::exec::{ExecRequest, KILL_GRACE, STDIN_BUFFER_BYTES, signal_name, write_stdin};
use crate::node::exec_codec::{
    self, Decoder, ErrorPayload, ExitPayload, StartedPayload, TruncatedPayload,
};
use crate::node::process_group::{
    DropPolicy, ManagedProcessGroup, ProcessGroupHandle, ProcessSignal, SessionSetup,
};
use crate::node::shell::ShellEnv;

mod output_watch;

const READ_CHUNK_BYTES: usize = 32 * 1024;
/// Alternate bounded reads so a noisy stdout cannot starve stderr or EXIT.
const READS_PER_BATCH: usize = 8;
/// Output directories older than this are removed before a new script starts.
const JOB_TTL: Duration = Duration::from_secs(60 * 60);

/// Per-user directory for script output, shared with the legacy remote exec.
fn jobs_root() -> PathBuf {
    // SAFETY: getuid() has no failure modes or side effects.
    let uid = unsafe { libc::getuid() };
    std::env::temp_dir().join(format!("okou-remote-host-{uid}"))
}

fn open_job_dir(path: &Path) -> io::Result<File> {
    OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
        .open(path)
}

fn lock_job_dir(path: &Path) -> io::Result<File> {
    let lease = open_job_dir(path)?;
    lease.lock_shared()?;
    Ok(lease)
}

fn dir_expired(dir: &File, now: SystemTime) -> bool {
    dir.metadata()
        .ok()
        .and_then(|meta| meta.modified().ok())
        .and_then(|modified| now.duration_since(modified).ok())
        .is_some_and(|age| age >= JOB_TTL)
}

fn remove_expired_jobs(root: &Path) {
    let Ok(entries) = fs::read_dir(root) else {
        return;
    };
    let now = SystemTime::now();
    for entry in entries.flatten() {
        let path = entry.path();
        // Check TTL before taking an exclusive lock so concurrent jobs' fresh
        // directories are never locked, then re-check under the lock in case a
        // long-running job just refreshed its mtime on completion.
        if let Ok(dir) = open_job_dir(&path)
            && dir_expired(&dir, now)
            && dir.try_lock().is_ok()
            && dir_expired(&dir, now)
        {
            let _ = fs::remove_dir_all(&path);
        }
    }
}

/// The output directory of one script. It is removed once the command has
/// exited and the relay has ended, unless some output never reached the
/// client or is longer than the activity log preview; those directories stay
/// for the client and Desktop Logs and expire after `JOB_TTL`.
struct JobFiles {
    _lease: File,
    _activity: super::context::Activity,
    dir: PathBuf,
    state: Mutex<JobFilesState>,
}

struct JobFilesState {
    exited: bool,
    relaying: bool,
    keep: bool,
}

impl JobFiles {
    fn from_lease(dir: PathBuf, lease: File, activity: super::context::Activity) -> Arc<Self> {
        Arc::new(Self {
            _lease: lease,
            _activity: activity,
            dir,
            state: Mutex::new(JobFilesState {
                exited: false,
                relaying: true,
                keep: false,
            }),
        })
    }

    #[cfg(test)]
    fn new(dir: PathBuf, activity: super::context::Activity) -> io::Result<Arc<Self>> {
        let lease = lock_job_dir(&dir)?;
        Ok(Self::from_lease(dir, lease, activity))
    }

    fn relay_ended(&self, delivered_all: bool) {
        self.update(|state| {
            state.relaying = false;
            state.keep |= !delivered_all;
        });
    }

    fn command_exited(&self, keep: bool) {
        self.update(|state| {
            state.exited = true;
            state.keep |= keep;
        });
    }

    fn update(&self, change: impl FnOnce(&mut JobFilesState)) {
        let Ok(mut state) = self.state.lock() else {
            return;
        };
        change(&mut state);
        if state.exited && !state.relaying {
            if state.keep {
                touch_dir_mtime(&self.dir);
            } else {
                let _ = fs::remove_dir_all(&self.dir);
            }
        }
    }
}

fn touch_dir_mtime(path: &Path) {
    let Ok(c_path) = CString::new(path.as_os_str().as_bytes()) else {
        return;
    };
    // SAFETY: `c_path` is a valid NUL-terminated path; passing a null `times`
    // pointer sets atime and mtime to the current time per POSIX `utimensat(2)`.
    unsafe {
        libc::utimensat(libc::AT_FDCWD, c_path.as_ptr(), std::ptr::null(), 0);
    }
}

/// Ends the relay's claim on the output files, also when the session aborts
/// the service before it returns.
struct RelayEnd {
    files: Arc<JobFiles>,
    delivered_all: bool,
}

impl Drop for RelayEnd {
    fn drop(&mut self) {
        self.files.relay_ended(self.delivered_all);
    }
}

/// Relays one output file to the stream.
struct Tail {
    message: u8,
    name: &'static str,
    path: PathBuf,
    file: tokio::fs::File,
    sent: u64,
    truncated: bool,
}

impl Tail {
    /// Sends what the file has gained, up to `limit` bytes in total and
    /// `reads` chunks in this call. Returns whether it reached the end.
    async fn pump<W: AsyncWrite + Unpin>(
        &mut self,
        io: &mut W,
        limit: u64,
        reads: usize,
    ) -> io::Result<bool> {
        let mut buf = vec![0u8; READ_CHUNK_BYTES];
        for _ in 0..reads {
            if self.truncated {
                return Ok(true);
            }
            let read = self.file.read(&mut buf).await?;
            if read == 0 {
                return Ok(true);
            }
            let room = usize::try_from(limit.saturating_sub(self.sent)).unwrap_or(usize::MAX);
            let send = read.min(room);
            if send > 0 {
                let chunk = buf.get(..send).unwrap_or_default();
                io.write_all(&exec_codec::encode(self.message, chunk))
                    .await?;
                self.sent += send as u64;
            }
            if send < read {
                self.mark_truncated(io).await?;
            }
        }
        Ok(self.truncated)
    }

    async fn mark_truncated<W: AsyncWrite + Unpin>(&mut self, io: &mut W) -> io::Result<()> {
        self.truncated = true;
        let payload = TruncatedPayload {
            stream: self.name.to_string(),
            bytes_sent: self.sent,
            path: self.path.display().to_string(),
        };
        io.write_all(&exec_codec::encode_json(exec_codec::TRUNCATED, &payload))
            .await
    }

    async fn pump_to_end<W: AsyncWrite + Unpin>(
        &mut self,
        io: &mut W,
        limit: u64,
    ) -> io::Result<()> {
        while !self.pump(io, limit, READS_PER_BATCH).await? {}
        Ok(())
    }
}

fn create_output(path: &Path) -> io::Result<(File, tokio::fs::File)> {
    let writer = OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .mode(0o600)
        .open(path)?;
    let reader = File::open(path)?;
    Ok((writer, tokio::fs::File::from_std(reader)))
}

/// Removes a prepared job directory if the HTTP upgrade is aborted before
/// `run` hands the directory lifecycle to [`JobFiles`].
struct PendingDir(Option<PathBuf>);

impl PendingDir {
    fn disarm(&mut self) -> PathBuf {
        self.0.take().unwrap_or_default()
    }
}

impl Drop for PendingDir {
    fn drop(&mut self) {
        if let Some(dir) = self.0.take() {
            let _ = fs::remove_dir_all(&dir);
        }
    }
}

pub(crate) struct PreparedJob {
    job_id: String,
    // Field order is load-bearing: dropping an aborted PreparedJob deletes the
    // output directory before releasing its shared flock lease.
    dir: PendingDir,
    lease: File,
    tails: [Tail; 2],
    changes: Option<output_watch::Changes>,
    cwd: PathBuf,
    command: std::process::Command,
    request: ExecRequest,
    script: String,
    labels: ActivityLabels,
}

pub(crate) fn prepare(
    request: ExecRequest,
    script: String,
    labels: ActivityLabels,
    shell: Arc<ShellEnv>,
    directories: &DirectoryBrowser,
) -> Result<PreparedJob, String> {
    prepare_in(&jobs_root(), request, script, labels, shell, directories)
}

fn prepare_in(
    root: &Path,
    request: ExecRequest,
    script: String,
    labels: ActivityLabels,
    shell: Arc<ShellEnv>,
    directories: &DirectoryBrowser,
) -> Result<PreparedJob, String> {
    let job_id = uuid::Uuid::new_v4().to_string();
    let dir_path = root.join(&job_id);
    let stdout_path = dir_path.join("stdout");
    let stderr_path = dir_path.join("stderr");
    let lease = ensure_private_dir(root)
        .and_then(|()| {
            remove_expired_jobs(root);
            ensure_private_dir(&dir_path)
        })
        .and_then(|()| lock_job_dir(&dir_path))
        .map_err(|err| {
            let _ = fs::remove_dir_all(&dir_path);
            format!("Could not prepare the command output files: {err}")
        })?;
    // Declared after `lease` so an early error below removes `dir_path` before
    // dropping `lease` (reverse local drop order).
    let dir = PendingDir(Some(dir_path));
    let ((stdout_writer, stdout_reader), (stderr_writer, stderr_reader)) =
        create_output(&stdout_path)
            .and_then(|stdout| Ok((stdout, create_output(&stderr_path)?)))
            .map_err(|err| format!("Could not prepare the command output files: {err}"))?;

    let tails = [
        Tail {
            message: exec_codec::STDOUT,
            name: "stdout",
            path: stdout_path,
            file: stdout_reader,
            sent: 0,
            truncated: false,
        },
        Tail {
            message: exec_codec::STDERR,
            name: "stderr",
            path: stderr_path,
            file: stderr_reader,
            sent: 0,
            truncated: false,
        },
    ];

    // Establish live delivery before accepting the upgrade or starting a command.
    let changes = request
        .preview_bytes
        .is_none()
        .then(|| output_watch::Changes::new(&tails))
        .transpose()
        .map_err(|err| format!("Could not watch the command output files: {err}"))?;
    let cwd = request.cwd(directories);
    let mut command = std::process::Command::new(&shell.program);
    command.arg("-c").arg(&script).current_dir(&cwd);
    if let Some(vars) = &shell.vars {
        command.env_clear().envs(vars);
    }
    command
        .envs(request.env.clone().unwrap_or_default())
        .stdin(Stdio::piped())
        .stdout(Stdio::from(stdout_writer))
        .stderr(Stdio::from(stderr_writer));

    Ok(PreparedJob {
        job_id,
        dir,
        lease,
        tails,
        changes,
        cwd,
        command,
        request,
        script,
        labels,
    })
}

impl PreparedJob {
    pub(super) async fn run<S>(
        self,
        mut io: S,
        activity: super::context::Activity,
    ) -> io::Result<()>
    where
        S: AsyncRead + AsyncWrite + Unpin + Send,
    {
        let Self {
            job_id,
            lease,
            mut dir,
            mut tails,
            changes,
            cwd,
            command,
            request,
            script,
            labels,
        } = self;

        let ActivityLabels {
            reason,
            thread_id,
            thread_title,
        } = labels;
        let record = PipeActivityRecord {
            id: job_id,
            kind: "exec",
            status: "running",
            reason,
            thread_id,
            thread_title,
            command: Some(script),
            cwd: Some(cwd.display().to_string()),
            started_at: now_iso8601(),
            ..Default::default()
        };
        // The new session keeps the command out of the node's process group and
        // terminal, and `DropPolicy::Detach` lets it outlive the stream and node.
        let mut group =
            match ManagedProcessGroup::spawn(command, SessionSetup::NewSession, DropPolicy::Detach)
            {
                Ok(group) => group,
                Err(err) => {
                    drop(dir);
                    let message = format!("Could not start command: {err}");
                    append_activity_record(&PipeActivityRecord {
                        status: "failed",
                        finished_at: Some(now_iso8601()),
                        error: Some(message.clone()),
                        ..record
                    });
                    let payload = ErrorPayload {
                        code: "spawn_failed".to_string(),
                        message,
                    };
                    io.write_all(&exec_codec::encode_json(exec_codec::ERROR, &payload))
                        .await?;
                    io.flush().await?;
                    return io.shutdown().await;
                }
            };
        let [stdout, stderr] = &tails;
        let pid = group.id().unwrap_or_default();
        let group_handle = group.handle();
        let record = PipeActivityRecord {
            pid: Some(pid),
            remote_stdout_path: Some(stdout.path.display().to_string()),
            remote_stderr_path: Some(stderr.path.display().to_string()),
            ..record
        };
        append_activity_record(&record);

        let files = JobFiles::from_lease(dir.disarm(), lease, activity);
        let mut relay_end = RelayEnd {
            files: files.clone(),
            delivered_all: false,
        };
        let stdin = group.take_stdin();
        let (exit_tx, exit_rx) = watch::channel(None);
        tokio::spawn(supervise(
            group,
            request.timeout_ms.map(Duration::from_millis),
            record,
            files,
            exit_tx,
        ));

        let started = StartedPayload {
            pid,
            stdout_path: stdout.path.display().to_string(),
            stderr_path: stderr.path.display().to_string(),
        };
        let (mut reader, mut writer) = tokio::io::split(io);
        // Client messages are read independently of output, so a SIGNAL reaches
        // the command even while the client is slow to read its output.
        let delivered = tokio::select! {
            biased;
            sent = send_output(&mut writer, &started, &mut tails, changes, &request, exit_rx) => sent.is_ok(),
            () = receive_input(&mut reader, stdin, group_handle) => false,
        };
        if delivered {
            relay_end.delivered_all = tails.iter().all(|tail| !tail.truncated);
            let _ = writer.shutdown().await;
        }
        Ok(())
    }
}

/// Both delivery modes send STARTED immediately and EXIT after all output.
async fn send_output<W: AsyncWrite + Unpin>(
    io: &mut W,
    started: &StartedPayload,
    tails: &mut [Tail; 2],
    changes: Option<output_watch::Changes>,
    request: &ExecRequest,
    mut exit_rx: watch::Receiver<Option<ExitPayload>>,
) -> io::Result<()> {
    io.write_all(&exec_codec::encode_json(exec_codec::STARTED, started))
        .await?;
    let limit = request.max_transfer_bytes.unwrap_or(u64::MAX);
    io.flush().await?;
    if let Some(changes) = changes {
        while exit_rx.borrow_and_update().is_none() {
            let mut caught_up = true;
            for tail in tails.iter_mut() {
                caught_up &= tail.pump(io, limit, READS_PER_BATCH).await?;
            }
            io.flush().await?;
            if tails.iter().all(|tail| tail.truncated) {
                break;
            }
            if caught_up {
                tokio::select! {
                    _ = exit_rx.changed() => break,
                    result = changes.wait() => if let Err(error) = result {
                        let payload = ErrorPayload {
                            code: "output_watch_failed".into(),
                            message: format!("Lost the output watch for the running command: {error}"),
                        };
                        io.write_all(&exec_codec::encode_json(exec_codec::ERROR, &payload)).await?;
                        io.shutdown().await?;
                        return Err(error);
                    }
                }
            }
        }
    }
    let exit = exit_rx
        .wait_for(Option::is_some)
        .await
        .ok()
        .and_then(|value| value.clone())
        .ok_or_else(|| io::Error::other("The command supervisor stopped"))?;

    if let Some(budget) = request.preview_bytes {
        let (Some(stdout), Some(stderr)) = (exit.stdout_bytes, exit.stderr_bytes) else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Script exit missing output byte counts",
            ));
        };
        let budgets = super::exec_preview::budgets(budget.min(limit), stdout, stderr);
        for ((tail, size), bytes) in tails.iter_mut().zip([stdout, stderr]).zip(budgets) {
            let (output, truncated) =
                super::exec_preview::read(&mut tail.file, size, bytes).await?;
            if !output.is_empty() {
                io.write_all(&exec_codec::encode(tail.message, &output))
                    .await?;
                tail.sent = output.len() as u64;
            }
            if truncated {
                tail.mark_truncated(io).await?;
            }
        }
    } else {
        for tail in tails {
            tail.pump_to_end(io, limit).await?;
        }
    }
    io.write_all(&exec_codec::encode_json(exec_codec::EXIT, &exit))
        .await?;
    io.flush().await
}

/// Handles STDIN, STDIN_EOF, and SIGNAL until the client closes the stream.
async fn receive_input<R: AsyncRead + Unpin>(
    io: &mut R,
    stdin: Option<ChildStdin>,
    group: ProcessGroupHandle,
) {
    // stdin is written by its own task; reading pauses while more than
    // STDIN_BUFFER_BYTES are queued, which holds back the tunnel window.
    let pending = Arc::new(AtomicUsize::new(0));
    let drained = Arc::new(Notify::new());
    let (stdin_tx, stdin_rx) = mpsc::unbounded_channel::<Option<Vec<u8>>>();
    let _stdin_writer = stdin.map(|stdin| {
        tokio_util::task::AbortOnDropHandle::new(tokio::spawn(write_stdin(
            stdin,
            stdin_rx,
            pending.clone(),
            drained.clone(),
        )))
    });
    let mut stdin_open = true;
    let mut decoder = Decoder::default();
    let mut buf = vec![0u8; exec_codec::MAX_PAYLOAD_BYTES];
    loop {
        loop {
            let notified = drained.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            if pending.load(Ordering::Acquire) < STDIN_BUFFER_BYTES {
                break;
            }
            notified.await;
        }
        let read = match io.read(&mut buf).await {
            Ok(0) | Err(_) => return,
            Ok(n) => n,
        };
        decoder.push(buf.get(..read).unwrap_or_default());
        loop {
            match decoder.next_message() {
                Ok(Some((exec_codec::STDIN, payload))) => {
                    let len = payload.len();
                    pending.fetch_add(len, Ordering::AcqRel);
                    if !stdin_open || stdin_tx.send(Some(payload)).is_err() {
                        pending.fetch_sub(len, Ordering::AcqRel);
                    }
                }
                Ok(Some((exec_codec::STDIN_EOF, _))) => {
                    if stdin_open {
                        stdin_open = false;
                        let _ = stdin_tx.send(None);
                    }
                }
                Ok(Some((exec_codec::SIGNAL, payload))) => {
                    if let Some(signal) =
                        ProcessSignal::parse_exec(&String::from_utf8_lossy(&payload))
                    {
                        group.signal(signal);
                    }
                }
                Ok(Some(_)) => {}
                Ok(None) => break,
                Err(_) => return,
            }
        }
    }
}

/// Waits for the command independently of any stream, then writes its final
/// activity record and reports the exit to a relay that is still attached.
async fn supervise(
    mut group: ManagedProcessGroup,
    timeout: Option<Duration>,
    record: PipeActivityRecord,
    files: Arc<JobFiles>,
    exit_tx: watch::Sender<Option<ExitPayload>>,
) {
    let mut timed_out = false;
    let status = match timeout {
        Some(limit) => match tokio::time::timeout(limit, group.wait()).await {
            Ok(status) => status,
            Err(_) => {
                timed_out = true;
                group.terminate(KILL_GRACE).await
            }
        },
        None => group.wait().await,
    };
    let status = status.ok();
    let code = status.and_then(|status| status.code());
    let signal = status.as_ref().and_then(signal_name);

    let output = |path: &Option<String>| {
        let path = PathBuf::from(path.clone().unwrap_or_default());
        let bytes = fs::metadata(&path).map_or(0, |meta| meta.len());
        let long = bytes > MAX_INLINE_PREVIEW_BYTES as u64;
        (
            bytes,
            long,
            read_bounded_preview(&path, MAX_INLINE_PREVIEW_BYTES),
        )
    };
    let (stdout_bytes, stdout_long, stdout) = output(&record.remote_stdout_path);
    let (stderr_bytes, stderr_long, stderr) = output(&record.remote_stderr_path);
    append_activity_record(&PipeActivityRecord {
        status: if code == Some(0) {
            "succeeded"
        } else {
            "failed"
        },
        exit_code: code,
        signal: signal.clone(),
        finished_at: Some(now_iso8601()),
        stdout,
        stderr,
        stdout_truncated: Some(stdout_long),
        stderr_truncated: Some(stderr_long),
        remote_stdout_path: record.remote_stdout_path.clone().filter(|_| stdout_long),
        remote_stderr_path: record.remote_stderr_path.clone().filter(|_| stderr_long),
        ..record
    });
    files.command_exited(stdout_long || stderr_long);
    exit_tx.send_replace(Some(ExitPayload {
        code,
        signal,
        timed_out,
        stdout_bytes: Some(stdout_bytes),
        stderr_bytes: Some(stderr_bytes),
    }));
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::UNIX_EPOCH;

    fn set_dir_mtime(path: &Path, time: SystemTime) {
        let c_path = CString::new(path.as_os_str().as_bytes()).unwrap();
        let secs = time.duration_since(UNIX_EPOCH).unwrap().as_secs() as libc::time_t;
        let times = [
            libc::timespec {
                tv_sec: secs,
                tv_nsec: 0,
            },
            libc::timespec {
                tv_sec: secs,
                tv_nsec: 0,
            },
        ];
        // SAFETY: `c_path` is a valid NUL-terminated path and `times` has 2 entries.
        let rc = unsafe { libc::utimensat(libc::AT_FDCWD, c_path.as_ptr(), times.as_ptr(), 0) };
        assert_eq!(rc, 0, "utimensat failed: {}", io::Error::last_os_error());
    }

    #[test]
    fn remove_expired_jobs_skips_active_job_directories() {
        let root = tempfile::tempdir().unwrap();
        let active_dir = root.path().join("job-active");
        let stale_dir = root.path().join("job-stale");
        fs::create_dir(&active_dir).unwrap();
        fs::create_dir(&stale_dir).unwrap();

        let two_hours_ago = SystemTime::now() - Duration::from_secs(2 * 60 * 60);
        set_dir_mtime(&active_dir, two_hours_ago);
        set_dir_mtime(&stale_dir, two_hours_ago);

        let active = JobFiles::new(
            active_dir.clone(),
            Arc::new(crate::node::context::UpdateWindow::default())
                .enter()
                .unwrap(),
        )
        .unwrap();
        remove_expired_jobs(root.path());
        assert!(active_dir.exists(), "active job dir must not be deleted");
        assert!(!stale_dir.exists(), "stale job dir should be deleted");

        drop(active);
        remove_expired_jobs(root.path());
        assert!(
            !active_dir.exists(),
            "expired job dir should be deleted after JobFiles is dropped"
        );
    }

    #[test]
    fn kept_job_refreshes_mtime_on_completion_so_long_runs_keep_their_ttl() {
        let root = tempfile::tempdir().unwrap();
        let kept_dir = root.path().join("job-long-kept");
        fs::create_dir(&kept_dir).unwrap();

        let two_hours_ago = SystemTime::now() - Duration::from_secs(2 * 60 * 60);
        set_dir_mtime(&kept_dir, two_hours_ago);

        let files = JobFiles::new(
            kept_dir.clone(),
            Arc::new(crate::node::context::UpdateWindow::default())
                .enter()
                .unwrap(),
        )
        .unwrap();
        files.command_exited(true);
        files.relay_ended(false);
        drop(files);

        remove_expired_jobs(root.path());
        assert!(
            kept_dir.exists(),
            "kept output dir from a >1h script must retain its post-completion TTL"
        );
    }
    #[test]
    fn pending_dir_cleans_up_until_disarmed() {
        let root = tempfile::tempdir().unwrap();
        let aborted = root.path().join("aborted");
        fs::create_dir(&aborted).unwrap();
        {
            let _guard = PendingDir(Some(aborted.clone()));
            assert!(aborted.exists());
        }
        assert!(!aborted.exists(), "undisarmed PendingDir must clean up");

        let handed_off = root.path().join("handed-off");
        fs::create_dir(&handed_off).unwrap();
        let disarmed_path = {
            let mut guard = PendingDir(Some(handed_off.clone()));
            guard.disarm()
        };
        assert_eq!(disarmed_path, handed_off);
        assert!(handed_off.exists(), "disarmed PendingDir must not clean up");
    }

    #[tokio::test]
    async fn prepare_in_holds_shared_lease_before_run_and_cleans_up_on_drop() {
        let root = tempfile::tempdir().unwrap();
        let fresh_dir = root.path().join("job-fresh");
        let stale_dir = root.path().join("job-stale");
        fs::create_dir(&fresh_dir).unwrap();
        fs::create_dir(&stale_dir).unwrap();
        set_dir_mtime(
            &stale_dir,
            SystemTime::now() - Duration::from_secs(2 * 60 * 60),
        );

        let request = ExecRequest {
            argv: None,
            script: None,
            cwd: None,
            env: None,
            timeout_ms: None,
            max_transfer_bytes: None,
            preview_bytes: None,
        };
        let shell = Arc::new(ShellEnv {
            program: PathBuf::from("/bin/sh"),
            vars: None,
        });
        let directories = DirectoryBrowser::new(root.path().to_path_buf());
        let job = prepare_in(
            root.path(),
            request,
            "printf ok".to_string(),
            ActivityLabels::default(),
            shell,
            &directories,
        )
        .unwrap();

        assert!(fresh_dir.exists(), "fresh unlocked dir must stay intact");
        assert!(!stale_dir.exists(), "expired unlocked dir must be removed");

        let job_dir = root.path().join(&job.job_id);
        assert!(job_dir.exists());
        let probe = open_job_dir(&job_dir).unwrap();
        assert!(
            matches!(probe.try_lock(), Err(fs::TryLockError::WouldBlock)),
            "PreparedJob must hold its shared directory lease before run()"
        );

        // Dropping an unrun PreparedJob (aborted upgrade) removes its directory.
        drop(job);
        assert!(
            !job_dir.exists(),
            "aborted PreparedJob must clean up its dir"
        );
    }

    #[test]
    fn lock_job_dir_waits_for_transient_exclusive_lock() {
        let root = tempfile::tempdir().unwrap();
        let job_dir = root.path().join("job-contended");
        fs::create_dir(&job_dir).unwrap();

        let exclusive = open_job_dir(&job_dir).unwrap();
        exclusive.try_lock().unwrap();

        let nonblocking = open_job_dir(&job_dir).unwrap();
        assert!(matches!(
            nonblocking.try_lock_shared(),
            Err(fs::TryLockError::WouldBlock)
        ));

        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let (done_tx, done_rx) = std::sync::mpsc::channel();
        let dir_for_thread = job_dir.clone();
        let waiter = std::thread::spawn(move || {
            started_tx.send(()).unwrap();
            let lease = lock_job_dir(&dir_for_thread).unwrap();
            done_tx.send(()).unwrap();
            lease
        });

        started_rx.recv().unwrap();
        drop(exclusive);
        done_rx
            .recv_timeout(Duration::from_secs(5))
            .expect("lock_job_dir should acquire shared lease once exclusive lock drops");
        let lease = waiter.join().unwrap();
        assert!(matches!(
            open_job_dir(&job_dir).unwrap().try_lock(),
            Err(fs::TryLockError::WouldBlock)
        ));
        drop(lease);
    }
}
