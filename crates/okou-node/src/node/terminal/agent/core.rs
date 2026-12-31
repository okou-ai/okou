//! Herdr Core owns the live PTYs. Its terminal history expires after a day or
//! 500 exits, so keep the small, resumable launch records in a Core document.
use super::{Agent, Entry, Tools, local_address};
use crate::node::process_group::{DropPolicy, ManagedProcessGroup, SessionSetup};
use futures_util::StreamExt;
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::{collections::BTreeMap, io, path::PathBuf, process::Stdio, time::Duration};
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
        struct Reply<T> {
            id: u64,
            jsonrpc: String,
            result: Option<T>,
        }
        let reply: Reply<T> = serde_json::from_str(&line)?;
        if reply.id != self.id || reply.jsonrpc != "2.0" {
            return Err(io::ErrorKind::InvalidData.into());
        }
        reply
            .result
            .ok_or_else(|| io::Error::other(format!("Herdr Core rejected {method}")))
    }

    async fn target(&mut self, name: &str) -> io::Result<String> {
        check_name(name)?;
        let term: Terminal = self.call("terminal.get", json!({"terminal": name})).await?;
        term.agent()
            .filter(|_| term.name.as_deref() == Some(name))
            .ok_or(io::ErrorKind::NotFound)?;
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
    keep: bool,
    argv: Vec<String>,
    cwd: PathBuf,
    labels: BTreeMap<String, String>,
    status: Option<Status>,
}

#[derive(Deserialize)]
struct Status {
    state: String,
}

fn check_name(name: &str) -> io::Result<()> {
    if name.len() <= 32
        && name.starts_with(|c: char| c.is_ascii_lowercase())
        && name
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'_' | b'-'))
        && !local_address(name)
    {
        Ok(())
    } else {
        Err(io::ErrorKind::InvalidInput.into())
    }
}

impl Terminal {
    // Only expose local coding agents. A kept terminal can turn into a shell.
    fn agent(&self) -> Option<Agent> {
        let name = self.name.as_deref()?;
        check_name(name).ok()?;
        if self.state != "live" || self.keep || !local_address(&self.address) {
            return None;
        }
        let owned = match self.labels.get("okou") {
            Some(label) => label == name,
            None => self
                .labels
                .get("kantutani")
                .is_some_and(|id| id == name || Uuid::parse_str(id).is_ok()),
        };
        let agent = match self.labels.get("agent")?.as_str() {
            "codex" => Agent::Codex,
            "claude" => Agent::Claude,
            "antigravity" => Agent::Antigravity,
            _ => return None,
        };
        let binary = std::path::Path::new(self.argv.first()?);
        (owned && binary.is_absolute() && binary.ends_with(agent.binary())).then_some(agent)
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
            let Some(name) = terminal.name else { continue };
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

    pub(super) async fn read(&self, address: &str) -> io::Result<String> {
        #[derive(Deserialize)]
        struct Screen {
            text: String,
        }
        let screen: Screen = Core::connect(self)?
            .call("terminal.read", json!({"terminal":address}))
            .await?;
        Ok(screen.text)
    }

    pub(super) async fn launch(
        &self,
        name: &str,
        new: Option<(Agent, PathBuf)>,
    ) -> io::Result<String> {
        check_name(name)?;
        let mut core = Core::connect(self)?;
        let history = core.history(self).await?;
        let mut launches = history.value.unwrap_or_default();
        let resume = new.is_none();
        if let Some((agent, cwd)) = new {
            if launches.contains_key(name) {
                return Err(io::ErrorKind::AlreadyExists.into());
            }
            launches.insert(
                name.to_owned(),
                Launch {
                    agent,
                    cwd,
                    native_id: (agent == Agent::Claude).then(Uuid::new_v4),
                },
            );
        }
        let launch = launches.get(name).ok_or(io::ErrorKind::NotFound)?;
        let argv = launch.argv(self, resume)?;
        // Reserve the name across Desktop and standalone hosts before starting
        // the PTY. Core also rejects a launch when this name is already live.
        if !resume || history.version == 0 {
            core.call::<Value>(
                "doc.set",
                json!({"name":HISTORY,"version":history.version,"value":launches}),
            )
            .await?;
        }
        let started: Terminal = core
            .call(
                "terminal.run",
                json!({
                    "name":name, "cwd":launch.cwd, "argv":argv, "env":{"PATH":self.agent_path()},
                    "keep":false, "no_parent":true, "no_notify":true, "wait":false,
                    "labels":{"okou":name, "agent":launch.agent}
                }),
            )
            .await?;
        if started.name.as_deref() != Some(name) || started.agent() != Some(launch.agent) {
            return Err(io::ErrorKind::InvalidData.into());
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
            && check_name(&record.name).is_ok()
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
