//! Herdr Core owns the live PTYs. Its terminal history expires after a day or
//! 500 exits, so keep the small, resumable launch records in a Core document.
use super::{Agent, Entry, Tools};
use crate::node::process_group::{DropPolicy, ManagedProcessGroup, SessionSetup};
use futures_util::StreamExt;
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    io,
    path::{Path, PathBuf},
    process::Stdio,
    time::Duration,
};
use tokio::{
    io::AsyncWriteExt,
    process::{ChildStdin, ChildStdout},
    time::timeout,
};
use tokio_util::codec::{FramedRead, LinesCodec};
use uuid::Uuid;

const HISTORY: &str = "okou-agents";

struct Core {
    _bridge: ManagedProcessGroup,
    input: ChildStdin,
    output: FramedRead<ChildStdout, LinesCodec>,
    id: u64,
}

impl Core {
    fn connect(tools: &Tools) -> io::Result<Self> {
        let mut command = tools.core();
        command
            .arg("connect")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        let mut bridge =
            ManagedProcessGroup::spawn(command, SessionSetup::NewSession, DropPolicy::KillGroup)?;
        let input = bridge.take_stdin().ok_or(io::ErrorKind::BrokenPipe)?;
        let stdout = bridge.take_stdout().ok_or(io::ErrorKind::BrokenPipe)?;
        Ok(Self {
            _bridge: bridge,
            input,
            output: FramedRead::new(stdout, LinesCodec::new_with_max_length(32 * 1024 * 1024)),
            id: 0,
        })
    }

    async fn call<T: DeserializeOwned>(&mut self, method: &str, params: Value) -> io::Result<T> {
        self.id += 1;
        let mut request = serde_json::to_vec(
            &json!({"jsonrpc":"2.0","id":self.id,"method":method,"params":params}),
        )?;
        request.push(b'\n');
        let line = timeout(Duration::from_secs(20), async {
            self.input.write_all(&request).await?;
            self.output
                .next()
                .await
                .ok_or(io::ErrorKind::BrokenPipe)?
                .map_err(io::Error::other)
        })
        .await??;
        #[derive(Deserialize)]
        struct RpcError {
            code: Option<i64>,
            message: Option<String>,
        }
        #[derive(Deserialize)]
        struct Reply<T> {
            id: u64,
            jsonrpc: String,
            result: Option<T>,
            error: Option<RpcError>,
        }
        let reply: Reply<T> = serde_json::from_str(&line)?;
        if reply.id != self.id || reply.jsonrpc != "2.0" {
            return Err(io::ErrorKind::InvalidData.into());
        }
        reply.result.ok_or_else(|| {
            let detail =
                reply
                    .error
                    .as_ref()
                    .and_then(|err| match (err.code, err.message.as_deref()) {
                        (Some(code), Some(message)) => Some(format!("{message} (code {code})")),
                        (None, Some(message)) => Some(message.to_owned()),
                        (Some(code), None) => Some(format!("code {code}")),
                        (None, None) => None,
                    });
            match detail {
                Some(detail) => io::Error::other(format!("Herdr Core rejected {method}: {detail}")),
                None => io::Error::other(format!("Herdr Core rejected {method}")),
            }
        })
    }

    async fn target(&mut self, name: &str) -> io::Result<String> {
        if name.is_empty() {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let term: Terminal = self.call("terminal.get", json!({"terminal": name})).await?;
        if term.state != "live" {
            return Err(io::ErrorKind::NotFound.into());
        }
        Ok(term.address)
    }

    async fn history(&mut self, tools: &Tools) -> io::Result<History> {
        let mut doc: History = self.call("doc.get", json!({"name": HISTORY})).await?;
        if doc.version == 0
            && let Some(dir) = tools.previous_sessions()
            && dir.is_dir()
        {
            let hello: Value = self.call("hello", json!({})).await?;
            let id = hello
                .pointer("/core/id")
                .and_then(Value::as_str)
                .ok_or(io::ErrorKind::InvalidData)?
                .to_owned();
            doc.value =
                Some(tokio::task::spawn_blocking(move || previous_launches(dir, &id)).await??);
        }
        Ok(doc)
    }
}

#[derive(Deserialize)]
struct Terminal {
    address: String,
    name: Option<String>,
    state: String,
    #[serde(default)]
    argv: Vec<String>,
    cwd: PathBuf,
    #[serde(default)]
    labels: BTreeMap<String, String>,
    status: Option<Status>,
}

#[derive(Deserialize)]
struct Status {
    state: String,
}

impl Terminal {
    fn agent(&self) -> Option<Agent> {
        if self.state != "live" {
            return None;
        }
        if let Some(label) = self.labels.get("agent") {
            return match label.as_str() {
                "codex" => Some(Agent::Codex),
                "claude" => Some(Agent::Claude),
                "antigravity" => Some(Agent::Antigravity),
                _ => None,
            };
        }
        let binary = std::path::Path::new(self.argv.first()?)
            .file_name()?
            .to_str()?;
        match binary {
            "codex" => Some(Agent::Codex),
            "claude" => Some(Agent::Claude),
            "agy" => Some(Agent::Antigravity),
            _ => None,
        }
    }
}

#[derive(Deserialize)]
struct History {
    version: u64,
    value: Option<BTreeMap<String, Launch>>,
}

#[derive(Deserialize, Serialize)]
struct Launch {
    agent: Agent,
    cwd: PathBuf,
    native_id: Option<Uuid>,
}

impl Launch {
    fn argv(&self, tools: &Tools, resume: bool) -> io::Result<Vec<String>> {
        let binary = tools
            .executable(self.agent)
            .and_then(|p| p.into_os_string().into_string().ok())
            .ok_or(io::ErrorKind::NotFound)?;
        let mut argv = vec![binary];
        match self.agent {
            Agent::Codex => {
                argv.push("--no-daemon".into());
                if resume {
                    argv.push("resume".into());
                    argv.extend(self.native_id.map(|id| id.to_string()));
                }
            }
            Agent::Claude => {
                let id = self.native_id.ok_or(io::ErrorKind::InvalidData)?;
                argv.push(if resume { "--resume" } else { "--session-id" }.into());
                argv.push(id.to_string());
            }
            Agent::Antigravity => {
                argv.push("--no-server".into());
                if resume {
                    if let Some(id) = self.native_id {
                        argv.extend(["--conversation".into(), id.to_string()]);
                    } else {
                        argv.extend(["--prompt-interactive".into(), "/resume".into()]);
                    }
                }
            }
        }
        Ok(argv)
    }
}

impl Tools {
    pub(super) async fn sessions(&self) -> io::Result<Vec<Entry>> {
        #[derive(Deserialize)]
        struct List {
            terminals: Vec<Terminal>,
        }
        let mut core = Core::connect(self)?;
        let history = core.history(self).await?;
        let mut entries = BTreeMap::new();
        for (name, launch) in history.value.unwrap_or_default() {
            entries.insert(
                name.clone(),
                Entry {
                    address: None,
                    name,
                    agent: launch.agent,
                    cwd: launch.cwd,
                    state: "ended".into(),
                    resumable: launch.agent != Agent::Claude || launch.native_id.is_some(),
                },
            );
        }
        let list: List = core.call("terminal.list", json!({})).await?;
        for terminal in list.terminals {
            let Some(agent) = terminal.agent() else {
                continue;
            };
            let name = terminal.name.unwrap_or_else(|| terminal.address.clone());
            let resumable = agent != Agent::Claude
                || entries
                    .get(&name)
                    .is_some_and(|e| e.agent == agent && e.resumable);
            entries.insert(
                name.clone(),
                Entry {
                    address: Some(terminal.address),
                    name,
                    agent,
                    cwd: terminal.cwd,
                    state: terminal
                        .status
                        .map(|s| s.state)
                        .unwrap_or_else(|| "unknown".into()),
                    resumable,
                },
            );
        }
        Ok(entries.into_values().collect())
    }

    pub(super) async fn target(&self, name: &str) -> io::Result<String> {
        Core::connect(self)?.target(name).await
    }

    pub(super) async fn stop(&self, name: &str) -> io::Result<()> {
        let mut core = Core::connect(self)?;
        let address = core.target(name).await?;
        let result: Terminal = core
            .call("terminal.kill", json!({"terminal":address}))
            .await?;
        if result.address != address || result.state != "finished" {
            return Err(io::ErrorKind::InvalidData.into());
        }
        Ok(())
    }

    pub(super) async fn ensure_current_core(&self) -> io::Result<()> {
        #[derive(Deserialize)]
        struct Status {
            pid: u32,
        }
        let mut core = Core::connect(self)?;
        let status: Status = core.call("server.status", json!({})).await?;
        drop(core);
        let expected = self.dir.join("herdr-core");
        let Some(running) = process_executable(status.pid) else {
            return Ok(());
        };
        if !core_executable_needs_restart(&running, &expected) {
            return Ok(());
        }
        tracing::info!(
            pid = status.pid,
            running = %running.display(),
            expected = %expected.display(),
            "Restarting herdr-core daemon running from replaced executable"
        );
        let mut cmd = self.core();
        cmd.args(["server", "restart"])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        let mut group =
            ManagedProcessGroup::spawn(cmd, SessionSetup::NewSession, DropPolicy::KillGroup)?;
        let exit = timeout(Duration::from_secs(20), group.wait()).await??;
        if !exit.success() {
            return Err(io::Error::other(format!(
                "herdr-core server restart exited with {exit}"
            )));
        }
        Ok(())
    }

    pub(super) async fn launch(
        &self,
        name: &str,
        new: Option<(Agent, PathBuf)>,
    ) -> io::Result<String> {
        if name.is_empty() {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let mut core = Core::connect(self)?;
        let history = core.history(self).await?;
        let mut launches = history.value.unwrap_or_default();
        let resume = new.is_none();
        let launch = if let Some((agent, cwd)) = new {
            if launches.contains_key(name) {
                return Err(io::ErrorKind::AlreadyExists.into());
            }
            Launch {
                agent,
                cwd,
                native_id: (agent == Agent::Claude).then(Uuid::new_v4),
            }
        } else {
            launches.remove(name).ok_or(io::ErrorKind::NotFound)?
        };
        let argv = launch.argv(self, resume)?;
        // Start the PTY before recording history so a failed launch never
        // leaves an ended ghost entry squatting the requested session name.
        let started: Terminal = match core
            .call(
                "terminal.run",
                json!({
                    "name":name, "cwd":launch.cwd, "argv":argv, "env":{"PATH":self.agent_path()},
                    "keep":false, "no_parent":true, "no_notify":true, "wait":false,
                    "labels":{"okou":name, "agent":launch.agent}
                }),
            )
            .await
        {
            Ok(started) => started,
            Err(err) => {
                if !resume && core.target(name).await.is_ok() {
                    return Err(io::ErrorKind::AlreadyExists.into());
                }
                return Err(err);
            }
        };
        if !resume || history.version == 0 {
            let (version, mut updated) = if history.version == 0 {
                (0, launches)
            } else {
                let latest = core.history(self).await?;
                (latest.version, latest.value.unwrap_or_default())
            };
            updated.insert(name.to_owned(), launch);
            core.call::<Value>(
                "doc.set",
                json!({"name":HISTORY,"version":version,"value":updated}),
            )
            .await?;
        }
        Ok(started.address)
    }

    // Old Desktop and standalone installations saved interactive sessions on
    // the host. Import only launch facts for this Core, never hooks or argv.
    fn previous_sessions(&self) -> Option<PathBuf> {
        let path = self
            .variable("KANTUTANI_HOME")
            .map(PathBuf::from)
            .or_else(|| {
                let state = self
                    .variable("XDG_STATE_HOME")
                    .map(PathBuf::from)
                    .or_else(|| {
                        self.variable("HOME")
                            .map(|h| PathBuf::from(h).join(".local/state"))
                    })?;
                Some(state.join("kantutani"))
            })?;
        path.is_absolute().then_some(path)
    }
}

fn previous_launches(root: PathBuf, core: &str) -> io::Result<BTreeMap<String, Launch>> {
    #[derive(Deserialize)]
    struct Record {
        name: String,
        core_id: String,
        launch: Previous,
        native_id: Option<Uuid>,
    }
    #[derive(Deserialize)]
    struct Previous {
        agent: Agent,
        cwd: PathBuf,
        #[serde(default)]
        interactive: bool,
    }
    let mut result = BTreeMap::new();
    for item in std::fs::read_dir(root)? {
        let item = item?;
        if !item.file_type()?.is_dir() {
            continue;
        }
        let file = item.path().join("session.json");
        if !file.is_file() || file.is_symlink() {
            continue;
        }
        let Ok(record) = serde_json::from_reader::<_, Record>(std::fs::File::open(file)?) else {
            continue;
        };
        if record.launch.interactive
            && record.core_id == core
            && record.launch.cwd.is_absolute()
            && item.file_name() == record.name.as_str()
            && !record.name.is_empty()
        {
            result.insert(
                record.name,
                Launch {
                    agent: record.launch.agent,
                    cwd: record.launch.cwd,
                    native_id: record.native_id,
                },
            );
        }
    }
    Ok(result)
}

#[cfg(target_os = "linux")]
fn process_executable(pid: u32) -> Option<PathBuf> {
    std::fs::read_link(format!("/proc/{pid}/exe")).ok()
}

#[cfg(target_os = "macos")]
fn process_executable(pid: u32) -> Option<PathBuf> {
    use std::os::unix::ffi::OsStringExt;
    let pid = libc::c_int::try_from(pid).ok()?;
    let size = usize::try_from(libc::PROC_PIDPATHINFO_MAXSIZE).ok()?;
    let mut buf = vec![0u8; size];
    let capacity = u32::try_from(buf.len()).ok()?;
    // SAFETY: `buf` is a writable buffer of `capacity` bytes for Darwin's `proc_pidpath`.
    let len = unsafe { libc::proc_pidpath(pid, buf.as_mut_ptr().cast::<libc::c_void>(), capacity) };
    let len = usize::try_from(len).ok().filter(|&n| n > 0)?;
    buf.truncate(len);
    Some(PathBuf::from(std::ffi::OsString::from_vec(buf)))
}

#[cfg(not(any(target_os = "linux", target_os = "macos")))]
fn process_executable(_pid: u32) -> Option<PathBuf> {
    None
}

fn is_okou_bundled_core(path: &Path) -> bool {
    let parts: Vec<_> = path.iter().filter_map(|p| p.to_str()).collect();
    parts.ends_with(&["Okou Node.app", "Contents", "Helpers", "herdr-core"])
        || parts.ends_with(&["Okou.app", "Contents", "Helpers", "herdr-core"])
        || parts.ends_with(&["okou", "agent-tools", "herdr-core"])
}

fn same_file(a: &Path, b: &Path) -> bool {
    use std::os::unix::fs::MetadataExt;
    let (Ok(ma), Ok(mb)) = (std::fs::metadata(a), std::fs::metadata(b)) else {
        return false;
    };
    ma.dev() == mb.dev() && ma.ino() == mb.ino()
}

fn core_executable_needs_restart(running: &Path, expected: &Path) -> bool {
    if same_file(running, expected) {
        return false;
    }
    if !running.exists() {
        return true;
    }
    is_okou_bundled_core(running) && is_okou_bundled_core(expected)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn core_executable_needs_restart_detects_deleted_and_replaced_bundles() {
        let temp = tempfile::tempdir().unwrap();
        let active = temp
            .path()
            .join("Okou Node.app/Contents/Helpers/herdr-core");
        fs::create_dir_all(active.parent().unwrap()).unwrap();
        fs::write(&active, "new").unwrap();

        assert!(!core_executable_needs_restart(&active, &active));

        let deleted = temp
            .path()
            .join(".tmpwfk5o8/Okou Node.app/Contents/Helpers/herdr-core");
        assert!(core_executable_needs_restart(&deleted, &active));

        let trashed = temp
            .path()
            .join(".Trash/Okou.app/Contents/Helpers/herdr-core");
        fs::create_dir_all(trashed.parent().unwrap()).unwrap();
        fs::write(&trashed, "old").unwrap();
        assert!(core_executable_needs_restart(&trashed, &active));

        let homebrew = temp.path().join("homebrew/bin/herdr-core");
        fs::create_dir_all(homebrew.parent().unwrap()).unwrap();
        fs::write(&homebrew, "external").unwrap();
        assert!(!core_executable_needs_restart(&homebrew, &active));
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn ensure_current_core_restarts_daemon_running_from_unlinked_binary() {
        use crate::node::shell::ShellEnv;
        use std::{os::unix::fs::PermissionsExt, sync::Arc};

        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();

        let sleep_copy = dir.join("stale-core");
        fs::copy("/bin/sleep", &sleep_copy).unwrap();
        let mut stale_child = std::process::Command::new(&sleep_copy)
            .arg("30")
            .spawn()
            .unwrap();
        fs::remove_file(&sleep_copy).unwrap();

        let restart_log = dir.join("restarted");
        let pid_file = dir.join("pid");
        let script = dir.join("herdr-core");
        fs::write(
            &script,
            r#"#!/bin/sh
case "$1" in
    server)
        if [ "$2" = "restart" ]; then
            echo restarted > "$HOME/restarted"
            exit 0
        fi
        exit 1
        ;;
    connect)
        while IFS= read -r request; do
            printf '{"jsonrpc":"2.0","id":1,"result":{"pid":%s}}\n' "$(/bin/cat "$HOME/pid")"
        done
        ;;
    *) exit 1 ;;
esac
"#,
        )
        .unwrap();
        fs::set_permissions(&script, fs::Permissions::from_mode(0o700)).unwrap();

        let tools = Tools {
            dir: dir.to_owned(),
            shell: Arc::new(ShellEnv {
                program: "/bin/sh".into(),
                vars: Some(std::collections::HashMap::from([
                    ("HOME".into(), dir.display().to_string()),
                    ("PATH".into(), dir.display().to_string()),
                ])),
            }),
        };

        // Running from a live external binary (our test binary) should not restart.
        fs::write(&pid_file, std::process::id().to_string()).unwrap();
        tools.ensure_current_core().await.unwrap();
        assert!(!restart_log.exists());

        // Running from an unlinked binary must trigger `herdr-core server restart`.
        fs::write(&pid_file, stale_child.id().to_string()).unwrap();
        let result = tools.ensure_current_core().await;
        let _ = stale_child.kill();
        let _ = stale_child.wait();
        result.unwrap();
        assert!(restart_log.exists());
    }
}
