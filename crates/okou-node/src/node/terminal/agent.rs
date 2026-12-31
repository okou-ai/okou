//! One kantutani writer per local session. Each authorized stream gets its
//! own subscription and input id, even when joining an existing writer.
pub(crate) mod presence;
use super::{Event, Session, View, output, read_json, write_json};
use crate::node::{
    agent_tools,
    context::NodeContext,
    frame::MAX_HEADER_BYTES,
    process_group::{DropPolicy, ManagedProcessGroup, SessionSetup},
    shell::ShellEnv,
};
use futures_util::{StreamExt, stream::FuturesUnordered};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    io,
    path::PathBuf,
    process::{Command, Stdio},
    sync::{Arc, Weak},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite},
    sync::{Mutex, OnceCell, broadcast, watch},
    task::JoinHandle,
    time::timeout,
};
use tokio_util::{
    codec::{FramedRead, LinesCodec},
    task::AbortOnDropHandle,
};
use uuid::Uuid;

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
enum Agent {
    Codex,
    Claude,
    Antigravity,
}
impl Agent {
    fn program(&self) -> &'static str {
        match self {
            Self::Codex => "codex",
            Self::Claude => "claude",
            Self::Antigravity => "antigravity",
        }
    }
}

pub(in crate::node) enum Client {
    Web,
    Cli,
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum Request {
    List,
    Install {
        agent: Agent,
    },
    Start {
        agent: Agent,
        name: String,
        cwd: String,
    },
    Attach {
        name: String,
        #[serde(rename = "instanceId")]
        instance_id: Option<Uuid>,
    },
    Resume {
        name: String,
    },
    Stop {
        name: String,
    },
    Input {
        id: Uuid,
        data: String,
        #[serde(default)]
        ack: bool,
    },
    Resize {
        id: Uuid,
        cols: u16,
        rows: u16,
    },
}

struct Tools {
    dir: PathBuf,
    shell: Arc<ShellEnv>,
}

impl Tools {
    fn command(&self, action: &str) -> Command {
        let mut cmd = self.helper("kantutani");
        cmd.arg(action);
        cmd
    }

    fn helper(&self, name: &str) -> Command {
        let mut cmd = Command::new(self.dir.join(name));
        self.environment(&mut cmd);
        cmd.env("KANTUTANI_HC", self.dir.join("herdr-core"));
        cmd
    }

    fn environment(&self, cmd: &mut Command) {
        if let Some(vars) = &self.shell.vars {
            cmd.envs(vars);
            // The node caches its login environment. Find freshly installed CLIs
            // without restarting it or overriding an existing PATH preference.
            if let (Some(home), Some(path)) = (vars.get("HOME"), vars.get("PATH"))
                && home.starts_with('/')
                && !home.contains(':')
            {
                let bin = format!("{home}/.local/bin");
                if !path.split(':').any(|dir| dir == bin) {
                    cmd.env("PATH", format!("{path}:{bin}"));
                }
            }
        }
    }

    async fn install(&self, agent: Agent, agents: &Agents) -> io::Result<bool> {
        let _guard = agents
            .install
            .try_lock()
            .map_err(|_| io::ErrorKind::WouldBlock)?;
        let installed = self.installed().await?;
        if installed.iter().any(|id| id == agent.program()) {
            return Ok(true);
        }
        let url = match agent {
            Agent::Codex => "https://chatgpt.com/codex/install.sh",
            Agent::Claude => "https://claude.ai/install.sh",
            Agent::Antigravity => "https://antigravity.google/cli/install.sh",
        };
        // Finish the HTTPS transfer before executing any installer code.
        let mut cmd = Command::new("/bin/sh");
        cmd.args([
            "-c",
            r#"script=$(curl -qfsSL --proto '=https' "$1") && exec /bin/bash -c "$script""#,
            "install",
            url,
        ]);
        // Let the installer see the original PATH so it can configure
        // the user's shell for future sessions.
        if let Some(vars) = &self.shell.vars {
            cmd.envs(vars);
        }
        if matches!(agent, Agent::Codex) {
            cmd.env("CODEX_NON_INTERACTIVE", "1");
        }
        if let Some(home) = self.shell.vars.as_ref().and_then(|vars| vars.get("HOME")) {
            cmd.current_dir(home);
        }
        // Keep installer output on the host. The CLI handles authentication in its session.
        cmd.stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        let mut group =
            ManagedProcessGroup::spawn(cmd, SessionSetup::NewSession, DropPolicy::KillGroup)?;
        Ok(group.wait().await?.success())
    }

    async fn installed(&self) -> io::Result<Vec<Value>> {
        let installed = run(self.command("agents")).await?;
        Ok(rows(&installed)?
            .iter()
            .filter(|agent| agent["executable"].is_string())
            .map(|agent| agent["agent"].clone())
            .collect())
    }

    // Use the same private store and environment as the pinned kantutani
    // executable. The helper verifies terminal ownership in its list call.
    fn store(&self, name: &str) -> io::Result<PathBuf> {
        if name.is_empty()
            || name.len() > 32
            || !name
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
        {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let read = |key: &str| {
            self.shell
                .vars
                .as_ref()
                .and_then(|vars| vars.get(key))
                .map(PathBuf::from)
                .or_else(|| std::env::var_os(key).map(PathBuf::from))
        };
        let root = if let Some(p) = read("KANTUTANI_HOME") {
            p
        } else if let Some(p) = read("XDG_STATE_HOME") {
            p.join("kantutani")
        } else {
            read("HOME")
                .ok_or(io::ErrorKind::NotFound)?
                .join(".local/state/kantutani")
        };
        if !root.is_absolute() {
            return Err(io::ErrorKind::InvalidData.into());
        }
        Ok(root.join(name))
    }

    fn instance(&self, row: &Entry) -> io::Result<Uuid> {
        #[derive(Deserialize)]
        struct Identity {
            instance: Uuid,
            address: String,
        }
        let path = self.store(row.name.as_str().ok_or(io::ErrorKind::InvalidData)?)?;
        let stored: Identity =
            serde_json::from_reader(std::fs::File::open(path.join("session.json"))?)?;
        if Some(&stored.address) != row.address.as_ref() {
            return Err(io::ErrorKind::InvalidData.into());
        }
        Ok(stored.instance)
    }

    async fn target(&self, name: &str) -> io::Result<(Uuid, String)> {
        let row = self
            .sessions()
            .await?
            .into_iter()
            .find(|r| r.state != "ended" && r.name == name)
            .ok_or(io::ErrorKind::NotFound)?;
        let instance = row.instance_id.ok_or(io::ErrorKind::InvalidData)?;
        let address = row
            .address
            .filter(|a| {
                a.strip_prefix('t')
                    .is_some_and(|s| s.parse::<u64>().is_ok())
            })
            .ok_or(io::ErrorKind::InvalidData)?;
        Ok((instance, address))
    }

    async fn sessions(&self) -> io::Result<Vec<Entry>> {
        let list = run(self.command("list")).await?;
        Ok(rows(&list)?
            .iter()
            .map(|s| {
                let state = if s["state"] != "live" {
                    "ended"
                } else {
                    s["status"]
                        .get("state")
                        .and_then(Value::as_str)
                        .unwrap_or("unknown")
                };
                let mut row = Entry {
                    instance_id: None,
                    address: s["address"].as_str().map(str::to_owned),
                    name: s["name"].clone(),
                    agent: s["agent"].clone(),
                    cwd: s["cwd"].clone(),
                    state: state.to_owned(),
                    // Interactive Codex and Antigravity can open native history without an ID.
                    resumable: s["native_id"].is_string()
                        || matches!(s["agent"].as_str(), Some("codex" | "antigravity")),
                };
                // A session can exit or be replaced between list and the store read.
                // Only publish an exact link when both refer to the same terminal.
                if state != "ended" {
                    row.instance_id = self.instance(&row).ok();
                }
                row
            })
            .collect())
    }
}

#[derive(Clone, PartialEq, Serialize)]
struct Entry {
    #[serde(rename = "instanceId", skip_serializing_if = "Option::is_none")]
    instance_id: Option<Uuid>,
    #[serde(skip)]
    address: Option<String>,
    name: Value,
    agent: Value,
    cwd: Value,
    state: String,
    resumable: bool,
}

#[derive(Default)]
struct Catalog {
    can_install: bool,
    agents: Vec<Value>,
    sessions: Vec<Entry>,
}

#[derive(Serialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum CatalogFrame<'a> {
    AgentSessions {
        sessions: &'a [Entry],
    },
    Agents {
        #[serde(rename = "canInstall")]
        can_install: bool,
        agents: &'a [Value],
        sessions: &'a [Entry],
    },
}

impl Catalog {
    async fn send(&self, out: &mut (impl AsyncWrite + Unpin)) -> io::Result<()> {
        // Reserve the larger, final envelope on every frame. Measure encoded
        // bytes so escaped paths and multi-byte characters count correctly.
        let last = |sessions| CatalogFrame::Agents {
            can_install: self.can_install,
            agents: &self.agents,
            sessions,
        };
        let overhead = serde_json::to_vec(&last(&[]))?.len();
        let mut remaining = self.sessions.as_slice();
        let mut count = 0;
        let mut size = overhead;
        let mut row = Vec::new();
        for entry in &self.sessions {
            row.clear();
            serde_json::to_writer(&mut row, entry)?;
            if count > 0 && size + 1 + row.len() > MAX_HEADER_BYTES {
                let (sessions, rest) = remaining.split_at(count);
                write_json(out, &CatalogFrame::AgentSessions { sessions }).await?;
                remaining = rest;
                count = 0;
                size = overhead;
            }
            size += row.len() + usize::from(count > 0);
            count += 1;
        }
        write_json(out, &last(remaining)).await
    }

    async fn apply(
        &mut self,
        change: &Change,
        tools: &Tools,
        out: &mut (impl AsyncWrite + Unpin),
    ) -> io::Result<()> {
        match change {
            Change::Status { address, state } => {
                let Some(entry) = self
                    .sessions
                    .iter_mut()
                    .find(|s| s.address.as_ref() == Some(address) && s.state != "ended")
                else {
                    return Ok(());
                };
                if entry.state == *state {
                    return Ok(());
                }
                entry.state.clone_from(state);
                write_json(
                    out,
                    &json!({"type":"agentStatus","name":entry.name,"state":state}),
                )
                .await
            }
            Change::Reload(cell) => {
                let sessions = cell.get_or_try_init(|| tools.sessions()).await?;
                if self.sessions == *sessions {
                    return Ok(());
                }
                self.sessions.clone_from(sessions);
                self.send(out).await
            }
        }
    }
}

fn rows(data: &Value) -> io::Result<&Vec<Value>> {
    data.as_array().ok_or(io::ErrorKind::InvalidData.into())
}

async fn run(mut cmd: Command) -> io::Result<Value> {
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    let mut group =
        ManagedProcessGroup::spawn(cmd, SessionSetup::NewSession, DropPolicy::KillGroup)?;
    timeout(Duration::from_secs(20), async {
        let mut bytes = Vec::new();
        let mut stdout = group.take_stdout().ok_or(io::ErrorKind::BrokenPipe)?;
        let len = (&mut stdout)
            .take(4_194_305)
            .read_to_end(&mut bytes)
            .await?;
        if len > 4_194_304 || !group.wait().await?.success() {
            return Err(io::Error::other("Agent command failed"));
        }
        Ok(serde_json::from_slice(&bytes)?)
    })
    .await?
}

// Core addresses stay local. Only kantutani can establish session identity.
// Share a single read for structural changes, never launch a CLI for status.
enum Change {
    Status { address: String, state: String },
    Reload(OnceCell<Vec<Entry>>),
}

impl Change {
    fn parse(event: &Value) -> Option<Self> {
        let params = &event["params"];
        if event.get("terminals").is_some()
            || event["method"] == "missed"
            || matches!(
                params["type"].as_str(),
                Some("created" | "finished" | "lost" | "restarted" | "removed" | "labels")
            )
        {
            return Some(Self::Reload(OnceCell::new()));
        }
        if params["type"] != "status" {
            return None;
        }
        Some(Self::Status {
            address: params["terminal"].as_str()?.to_owned(),
            state: params
                .pointer("/data/status/state")
                .and_then(Value::as_str)
                .unwrap_or("unknown")
                .to_owned(),
        })
    }
}

struct Monitor {
    changes: broadcast::WeakSender<Arc<Change>>,
    task: AbortOnDropHandle<()>,
}

impl Monitor {
    fn start(tools: &Tools) -> io::Result<Self> {
        let mut cmd = tools.helper("herdr-core");
        cmd.args(["events", "--json"])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        let mut group =
            ManagedProcessGroup::spawn(cmd, SessionSetup::NewSession, DropPolicy::KillGroup)?;
        let stdout = group.take_stdout().ok_or(io::ErrorKind::BrokenPipe)?;
        let mut lines = FramedRead::new(stdout, LinesCodec::new_with_max_length(32 * 1024 * 1024));
        let (tx, _) = broadcast::channel(32);
        let changes = tx.downgrade();
        let task = tokio::spawn(async move {
            let _group = group;
            while let Some(Ok(line)) = lines.next().await {
                let Ok(event) = serde_json::from_str::<Value>(&line) else {
                    break;
                };
                if let Some(change) = Change::parse(&event) {
                    let _ = tx.send(Arc::new(change));
                }
            }
        });
        Ok(Self {
            changes,
            task: AbortOnDropHandle::new(task),
        })
    }
}

// This id stays inside the host. A stream must still present its own fresh
// snapshot id before it can enqueue bytes or resize the shared attachment.
const SHARED_WRITER: Uuid = Uuid::nil();

struct Writer {
    instance: Uuid,
    session: Weak<Session>,
    task: JoinHandle<()>,
}

#[derive(Default)]
pub(super) struct Agents {
    install: Mutex<()>,
    writers: Mutex<BTreeMap<String, Writer>>,
    monitor: std::sync::Mutex<Weak<Monitor>>,
}

impl Agents {
    fn subscribe(&self, tools: &Tools) -> io::Result<Arc<Monitor>> {
        let mut slot = self.monitor.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(monitor) = slot.upgrade()
            && !monitor.task.is_finished()
        {
            return Ok(monitor);
        }
        let monitor = Arc::new(Monitor::start(tools)?);
        *slot = Arc::downgrade(&monitor);
        Ok(monitor)
    }

    async fn attach(
        &self,
        tools: &Tools,
        name: &str,
        expected: Option<Uuid>,
    ) -> io::Result<Arc<Session>> {
        let mut writers = self.writers.lock().await;
        writers.retain(|_, w| !w.task.is_finished());
        if let Some(writer) = writers.get_mut(name) {
            if let Some(session) = writer.session.upgrade()
                && !session.stop.is_cancelled()
            {
                if expected.is_some_and(|id| id != writer.instance) {
                    return Err(io::ErrorKind::NotFound.into());
                }
                return Ok(session);
            }
            // A concurrent last detach may still be releasing input.lock.
            (&mut writer.task).await?;
        }
        // Both entry points resolve the same immutable instance while holding
        // kantutani's input lease. Never resolve the name again at spawn.
        use std::os::unix::fs::OpenOptionsExt;
        let lease = std::fs::File::options()
            .create(true)
            .append(true)
            .mode(0o600)
            .open(tools.store(name)?.join("input.lock"))?;
        lease.try_lock().map_err(io::Error::other)?;
        let (instance, address) = tools.target(name).await?;
        if expected.is_some_and(|id| id != instance) {
            return Err(io::ErrorKind::NotFound.into());
        }
        let mut cmd = tools.helper("herdr-core");
        cmd.args(["attach", &address, "--history", "0"]);
        let (session, task) =
            Session::spawn(cmd, SHARED_WRITER, watch::channel(()).0, None, move || {
                drop(lease)
            })?;
        let session = Arc::new(session);
        writers.insert(
            name.to_owned(),
            Writer {
                instance,
                session: Arc::downgrade(&session),
                task,
            },
        );
        Ok(session)
    }

    async fn stop(&self, tools: &Tools, name: &str) -> io::Result<()> {
        let mut writers = self.writers.lock().await;
        if let Some(writer) = writers.get_mut(name) {
            if let Some(session) = writer.session.upgrade() {
                session.stop.cancel();
            }
            (&mut writer.task).await?;
            writers.remove(name);
        }
        let mut cmd = tools.command("stop");
        cmd.arg("--").arg(name);
        run(cmd).await?;
        Ok(())
    }
}

struct Viewer {
    session: Arc<Session>,
    name: String,
    view: View,
}

async fn snapshot(
    out: &mut (impl AsyncWrite + Unpin),
    session: Arc<Session>,
    name: String,
) -> io::Result<Viewer> {
    let id = Uuid::new_v4();
    let (view, bytes, cols, rows, _) = session.snapshot(id, SHARED_WRITER);
    write_json(
        out,
        &json!({"type":"snapshot","name":name,"id":id,"bytes":bytes.len(),"cols":cols,"rows":rows}),
    )
    .await?;
    output(out, &bytes).await?;
    Ok(Viewer {
        session,
        name,
        view,
    })
}

async fn next_event(viewer: &mut Option<Viewer>) -> Option<Event> {
    let Some(current) = viewer else {
        return std::future::pending().await;
    };
    current.view.next().await
}

async fn change_session(
    tools: &Tools,
    directories: &crate::directories::DirectoryBrowser,
    agents: &Agents,
    request: Request,
) -> io::Result<Option<(String, Arc<Session>)>> {
    let (name, mut cmd) = match request {
        Request::Start { name, agent, cwd } => {
            let dir = directories
                .resolve_path(&cwd)
                .ok_or(io::ErrorKind::InvalidInput)?;
            let mut cmd = tools.command("start");
            cmd.arg(agent.program())
                .arg("--interactive")
                .arg("--cwd")
                .arg(dir)
                .arg("--name");
            (name, cmd)
        }
        Request::Resume { name } => {
            let mut cmd = tools.command("resume");
            cmd.args(["--interactive", "--"]);
            (name, cmd)
        }
        Request::Attach { name, instance_id } => {
            let session = agents.attach(tools, &name, instance_id).await?;
            return Ok(Some((name, session)));
        }
        Request::Stop { name } => {
            agents.stop(tools, &name).await?;
            return Ok(None);
        }
        _ => return Err(io::ErrorKind::InvalidInput.into()),
    };
    cmd.arg(&name);
    run(cmd).await?;
    let session = agents.attach(tools, &name, None).await?;
    Ok(Some((name, session)))
}

pub(in crate::node) async fn serve(
    io: impl AsyncRead + AsyncWrite + Unpin,
    ctx: &NodeContext,
    client: Client,
) -> io::Result<()> {
    let _activity = ctx
        .updates
        .enter()
        .ok_or(io::ErrorKind::ConnectionAborted)?;
    let tools = Tools {
        dir: agent_tools::tools().ok_or(io::ErrorKind::Unsupported)?,
        shell: ctx.shell_env().await,
    };
    serve_tools(io, tools, &ctx.directories, &ctx.terminals.agents, client).await
}

async fn serve_tools(
    io: impl AsyncRead + AsyncWrite + Unpin,
    tools: Tools,
    directories: &crate::directories::DirectoryBrowser,
    agents: &Agents,
    client: Client,
) -> io::Result<()> {
    let (mut reader, mut out) = tokio::io::split(io);
    let mut viewer: Option<Viewer> = None;
    let monitor = agents.subscribe(&tools)?;
    let mut changes = monitor
        .changes
        .upgrade()
        .ok_or(io::ErrorKind::BrokenPipe)?
        .subscribe();
    let mut catalog = Catalog {
        can_install: matches!(client, Client::Web),
        ..Catalog::default()
    };
    // Poll the command with the stream so a disconnect drops its process group.
    let mut install = FuturesUnordered::new();
    let mut watching = false;
    loop {
        // Keep a partially received frame alive while forwarding native output.
        let request = read_json::<Request>(&mut reader);
        tokio::pin!(request);
        let action = loop {
            tokio::select! {
                request = &mut request => break request?,
                Some(result) = install.next() => {
                    catalog.agents = tools.installed().await?;
                    write_json(&mut out, &json!({
                        "type": "installResult", "success": matches!(result, Ok(true)),
                        "agents": catalog.agents,
                    })).await?;
                }
                changed = changes.recv(), if watching => {
                    match changed {
                        Ok(change) => catalog.apply(&change, &tools, &mut out).await?,
                        Err(broadcast::error::RecvError::Lagged(_)) => {
                            changes = changes.resubscribe();
                            catalog.sessions = tools.sessions().await?;
                            catalog.send(&mut out).await?;
                        }
                        Err(broadcast::error::RecvError::Closed) => return Err(io::ErrorKind::BrokenPipe.into()),
                    }
                }
                event = next_event(&mut viewer) => match event {
                    Some(Event::Output { bytes, alternate }) => {
                        if !alternate && viewer.as_ref().is_some_and(|v| v.view.needs_primary)
                            && let Some(v) = viewer.take() {
                            viewer = Some(snapshot(&mut out, v.session, v.name).await?);
                        } else {
                            output(&mut out, &bytes).await?;
                        }
                    }
                    Some(Event::Size(cols, rows)) => write_json(&mut out, &json!({"type":"size","cols":cols,"rows":rows})).await?,
                    Some(Event::Control(_)) => {}
                    None => {
                        viewer = None;
                        write_json(&mut out, &json!({"type":"detached"})).await?;
                    }
                }
            }
        };
        match action {
            Request::Input { id, data, ack } => {
                if let Some(current) = &viewer
                    && current.view.id == id
                {
                    // All viewers feed the same FIFO, without a control handoff.
                    timeout(
                        Duration::from_secs(5),
                        current
                            .session
                            .input
                            .send((SHARED_WRITER, data.into_bytes())),
                    )
                    .await?
                    .map_err(|_| io::ErrorKind::BrokenPipe)?;
                    if ack {
                        write_json(&mut out, &json!({"type":"inputQueued","accepted":true}))
                            .await?;
                    }
                }
            }
            Request::Resize { id, cols, rows } => {
                if let Some(current) = &viewer
                    && current.view.id == id
                {
                    current.session.resize(SHARED_WRITER, cols, rows);
                }
            }
            Request::Install { agent } => {
                if !catalog.can_install {
                    return Err(io::ErrorKind::PermissionDenied.into());
                }
                if !install.is_empty() {
                    return Err(io::ErrorKind::InvalidInput.into());
                }
                install.push(tools.install(agent, agents));
            }
            Request::List => {
                watching = true;
                changes = changes.resubscribe();
                catalog.agents = tools.installed().await?;
                catalog.sessions = tools.sessions().await?;
                catalog.send(&mut out).await?;
            }
            other => {
                let attach = matches!(other, Request::Attach { .. });
                viewer = None;
                match change_session(&tools, directories, agents, other).await {
                    Ok(Some((name, session))) => {
                        viewer = Some(snapshot(&mut out, session, name).await?);
                    }
                    Ok(None) => write_json(&mut out, &json!({"type":"stopped"})).await?,
                    Err(err) => {
                        tracing::warn!(%err, "Local agent operation unavailable");
                        write_json(&mut out, &json!({"type":"unavailable"})).await?;
                    }
                }
                if !attach || viewer.is_none() {
                    changes = changes.resubscribe();
                    catalog.sessions = tools.sessions().await?;
                    catalog.send(&mut out).await?;
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::{Engine, engine::general_purpose::STANDARD};
    use std::{fs, io::Write, os::unix::fs::PermissionsExt, path::Path};
    use tokio::io::{AsyncWriteExt, DuplexStream};

    fn executable(path: &Path, script: &str) {
        fs::write(path, script).unwrap();
        fs::set_permissions(path, fs::Permissions::from_mode(0o700)).unwrap();
    }

    async fn receive(client: &mut DuplexStream, kind: &str) -> Value {
        loop {
            let message: Value = read_json(client).await.unwrap();
            if message["type"] == kind {
                return message;
            }
            assert_ne!(message["type"], "unavailable", "{message}");
            assert_ne!(message["type"], "detached", "{message}");
        }
    }

    async fn displayed(client: &mut DuplexStream, expected: &str) -> String {
        let mut bytes = Vec::new();
        loop {
            let message = receive(client, "output").await;
            bytes.extend(STANDARD.decode(message["data"].as_str().unwrap()).unwrap());
            let text = String::from_utf8_lossy(&bytes);
            if text.contains(expected) {
                return text.into_owned();
            }
        }
    }

    fn install_tools(home: &Path) -> Tools {
        executable(
            &home.join("herdr-core"),
            "#!/bin/sh\nexec /bin/cat \"$HOME/events\"\n",
        );
        nix::unistd::mkfifo(&home.join("events"), nix::sys::stat::Mode::S_IRWXU).unwrap();
        executable(
            &home.join("kantutani"),
            r#"#!/bin/sh
if [ "$1" = agents ] && command -v claude >/dev/null; then
  echo '[{"agent":"claude","executable":"claude"}]'
else
  echo '[]'
fi
"#,
        );
        // Isolate PATH so the fixture cannot download a real installer.
        let path = home.to_str().unwrap();
        Tools {
            dir: home.to_owned(),
            shell: Arc::new(ShellEnv {
                program: "/bin/sh".into(),
                vars: Some(std::collections::HashMap::from([
                    ("HOME".into(), path.into()),
                    ("PATH".into(), path.into()),
                ])),
            }),
        }
    }

    #[tokio::test]
    async fn discovery_tracks_only_nonempty_transitions_without_a_viewer() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        let tools = install_tools(dir);
        executable(
            &dir.join("kantutani"),
            "#!/bin/sh\n/bin/cat \"$HOME/rows\"\n",
        );
        let rows = dir.join("rows");
        fs::write(&rows, r#"[{"state":"finished"}]"#).unwrap();
        let agents = Agents::default();
        let (send, mut receive) = tokio::sync::mpsc::unbounded_channel();
        let observe = presence::observe_tools(&agents, &tools, |value| send.send(value).unwrap());
        let verify = async {
            assert_eq!(receive.recv().await, Some(false));
            let mut events = tokio::fs::OpenOptions::new()
                .write(true)
                .open(dir.join("events"))
                .await
                .unwrap();
            fs::write(&rows, r#"[{"state":"live","status":{"state":"idle"}}]"#).unwrap();
            events
                .write_all(b"{\"params\":{\"type\":\"created\"}}\n")
                .await
                .unwrap();
            assert_eq!(receive.recv().await, Some(true));
            events.write_all(b"{\"params\":{\"type\":\"status\",\"terminal\":\"t1\",\"data\":{\"status\":{\"state\":\"working\"}}}}\n").await.unwrap();
            fs::write(rows, "[]").unwrap();
            events
                .write_all(b"{\"params\":{\"type\":\"finished\"}}\n")
                .await
                .unwrap();
            assert_eq!(receive.recv().await, Some(false));
        };
        tokio::select! {
            result = observe => panic!("monitor stopped: {result:?}"),
            result = timeout(Duration::from_secs(5),verify) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn install_runs_without_a_terminal_and_rediscovers_the_local_binary() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path();
        let tools = install_tools(home);
        executable(
            &home.join("curl"),
            r#"#!/bin/sh
for url do :; done
case "$url" in
  https://claude.ai/install.sh) /bin/cat "$HOME/installer" ;;
  *) echo ': > "$HOME/partial"'; exit 22 ;;
esac
"#,
        );
        fs::write(
            home.join("installer"),
            r#"set -e
[ "$PATH" = "$HOME" ] && [ ! -f "$HOME/.local/bin/claude" ] || exit 1
[ ! -t 0 ] && [ ! -t 1 ] && [ ! -t 2 ] || exit 1
/bin/mkdir -p "$HOME/.local/bin"
if read -r input; then exit 1; fi
/bin/cat > "$HOME/.local/bin/claude" <<'CLI'
#!/bin/sh
: > "$HOME/cli-invoked"
CLI
/bin/chmod +x "$HOME/.local/bin/claude"
"#,
        )
        .unwrap();
        let directories = crate::directories::DirectoryBrowser::new(home.to_owned());
        let agents = Agents::default();
        let (mut client, server) = tokio::io::duplex(65536);
        let verify = async {
            write_json(&mut client, &json!({"type":"list"}))
                .await
                .unwrap();
            let initial = receive(&mut client, "agents").await;
            assert_eq!(initial["canInstall"], true);
            assert_eq!(initial["agents"], json!([]));
            write_json(&mut client, &json!({"type":"install","agent":"codex"}))
                .await
                .unwrap();
            assert_eq!(
                receive(&mut client, "installResult").await["success"],
                false
            );
            assert!(!home.join("partial").exists());
            for _ in 0..2 {
                write_json(&mut client, &json!({"type":"install","agent":"claude"}))
                    .await
                    .unwrap();
                let result: Value = read_json(&mut client).await.unwrap();
                assert_eq!(
                    result,
                    json!({"type":"installResult","success":true,"agents":["claude"]})
                );
                assert!(!home.join("cli-invoked").exists());
            }
        };
        tokio::select! {
            result = serve_tools(server, tools, &directories, &agents, Client::Web) => panic!("stream exited: {result:?}"),
            result = timeout(Duration::from_secs(5),verify) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn cli_session_access_does_not_grant_agent_install() {
        let temp = tempfile::tempdir().unwrap();
        let tools = install_tools(temp.path());
        let directories = crate::directories::DirectoryBrowser::new(temp.path().to_owned());
        let agents = Agents::default();
        let (mut client, server) = tokio::io::duplex(65536);
        write_json(&mut client, &json!({"type":"install","agent":"codex"}))
            .await
            .unwrap();
        let err = serve_tools(server, tools, &directories, &agents, Client::Cli)
            .await
            .unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::PermissionDenied);
    }

    #[tokio::test]
    async fn exact_attach_does_not_follow_a_reused_name() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        let root = dir.join("sessions");
        fs::create_dir_all(root.join("fix-login")).unwrap();
        let tools = Tools {
            dir: dir.to_owned(),
            shell: Arc::new(ShellEnv {
                program: "/bin/sh".into(),
                vars: Some([("KANTUTANI_HOME".to_owned(), root.display().to_string())].into()),
            }),
        };
        executable(
            &dir.join("kantutani"),
            r#"#!/bin/sh
test "$1" = list || exit 1
echo '[{"name":"fix-login","agent":"codex","cwd":"/code/site","state":"live","address":"t7"}]'
"#,
        );
        let old = Uuid::new_v4();
        let current = Uuid::new_v4();
        let record = root.join("fix-login/session.json");
        fs::write(
            &record,
            json!({"instance":current,"address":"t7"}).to_string(),
        )
        .unwrap();
        let agents = Agents::default();
        assert!(matches!(agents.attach(&tools,"fix-login",Some(old)).await,
            Err(error) if error.kind()==io::ErrorKind::NotFound));
        assert_eq!(
            tools.target("fix-login").await.unwrap(),
            (current, "t7".to_string())
        );
        // A replacement between the list and the record read must fail closed.
        fs::write(
            &record,
            json!({"instance":current,"address":"t8"}).to_string(),
        )
        .unwrap();
        assert!(tools.target("fix-login").await.is_err());
    }

    #[tokio::test]
    async fn large_catalog_keeps_history_and_the_live_session_in_order() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        let history = (0..500).map(|i| {
            json!({
                "name":format!("build-{i}"), "state":"finished", "agent":"claude",
                "cwd":"/Users/dev/项目/一个很长的工作目录/remote-agent", "native_id": "saved"
            })
        });
        let live = json!({"name":"live", "agent":"codex", "cwd":"/project", "state":"live", "status":{"state":"idle"}});
        let picker = json!({"name":"pick", "agent":"codex", "cwd":"/project", "state":"finished"});
        let agy =
            json!({"name":"agy", "agent":"antigravity", "cwd":"/project", "state":"finished"});
        let rows: Vec<_> = history.chain([picker, agy, live]).collect();
        fs::write(dir.join("sessions"), serde_json::to_vec(&rows).unwrap()).unwrap();
        executable(
            &dir.join("kantutani"),
            r#"#!/bin/sh
case "$1" in
    agents) echo '[{"agent":"codex","executable":"/bin/codex"}]' ;;
    list) cat "$(dirname "$0")/sessions" ;;
    *) exit 1 ;;
esac"#,
        );
        executable(
            &dir.join("herdr-core"),
            "#!/bin/sh\nexec cat \"$KANTUTANI_HC.events\"\n",
        );
        nix::unistd::mkfifo(
            &dir.join("herdr-core.events"),
            nix::sys::stat::Mode::S_IRWXU,
        )
        .unwrap();
        let agents = Agents::default();
        let tools = Tools {
            dir: dir.to_owned(),
            shell: Arc::new(ShellEnv {
                program: "/bin/sh".into(),
                vars: None,
            }),
        };
        let directories = crate::directories::DirectoryBrowser::new(dir.to_owned());
        let (mut client, server) = tokio::io::duplex(65536);
        let verify = async {
            write_json(&mut client, &json!({"type":"list"}))
                .await
                .unwrap();
            let mut sessions = vec![];
            loop {
                let frame: Value = read_json(&mut client).await.unwrap();
                sessions.extend(frame["sessions"].as_array().unwrap().iter().cloned());
                if frame["type"] == "agents" {
                    assert_eq!(frame["agents"], json!(["codex"]));
                    break;
                }
                assert_eq!(frame["type"], "agentSessions");
            }
            assert_eq!(sessions.len(), rows.len());
            for (session, row) in sessions.iter().zip(rows) {
                assert_eq!(session["name"], row["name"]);
                assert_eq!(session["cwd"], row["cwd"]);
            }
            assert_eq!(sessions[0]["resumable"], true);
            assert_eq!(sessions[500]["resumable"], true);
            assert_eq!(sessions[501]["resumable"], true);
            assert_eq!(sessions[502]["state"], "idle");
        };
        tokio::select! {
            result = serve_tools(server, tools, &directories, &agents, Client::Web) => panic!("stream exited: {result:?}"),
            result = timeout(Duration::from_secs(5),verify) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn switching_viewers_rejects_stale_keyboard_input() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        executable(
            &dir.join("kantutani"),
            r#"#!/bin/sh
case "$1" in
    agents) echo '[{"agent":"claude","executable":"/bin/claude"}]' ;;
    list) echo '[{"address":"t1","name":"one","agent":"claude","cwd":"/","state":"live","status":{"state":"blocked"}}]' ;;
    *) exit 1 ;;
esac"#,
        );
        fs::create_dir(dir.join("one")).unwrap();
        fs::write(
            dir.join("one/session.json"),
            json!({"instance":Uuid::new_v4(),"address":"t1"}).to_string(),
        )
        .unwrap();
        let fifo = dir.join("herdr-core.events");
        nix::unistd::mkfifo(&fifo, nix::sys::stat::Mode::S_IRWXU).unwrap();
        let mut events = fs::OpenOptions::new()
            .read(true)
            .write(true)
            .open(fifo)
            .unwrap();
        executable(
            &dir.join("herdr-core"),
            r#"#!/bin/sh
if [ "$1" = attach ]; then
    stty -echo; echo "attached $2"; read -r line; echo "received $line"; read -r more
    exit
fi
exec cat "$KANTUTANI_HC.events"
"#,
        );
        let agents = Agents::default();
        let tools = Tools {
            dir: dir.to_owned(),
            shell: Arc::new(ShellEnv {
                program: "/bin/sh".into(),
                vars: Some([("KANTUTANI_HOME".to_owned(), dir.display().to_string())].into()),
            }),
        };
        let directories = crate::directories::DirectoryBrowser::new(dir.to_owned());
        let (mut client, server) = tokio::io::duplex(65536);
        let verify = async {
            write_json(&mut client, &json!({"type":"list"}))
                .await
                .unwrap();
            let list = receive(&mut client, "agents").await;
            assert_eq!(list["sessions"][0]["state"], "blocked");
            assert!(list["sessions"][0].get("address").is_none());
            let instance = list["sessions"][0]["instanceId"].as_str().unwrap();
            let attach = json!({"type":"attach","name":"one","instanceId":instance});
            write_json(&mut client, &attach).await.unwrap();
            let first = receive(&mut client, "snapshot").await;
            displayed(&mut client, "attached t1").await;
            write_json(&mut client, &attach).await.unwrap();
            let next = receive(&mut client, "snapshot").await;
            displayed(&mut client, "attached t1").await;
            for (view, data) in [(first, "stale\n"), (next, "fresh\n")] {
                write_json(
                    &mut client,
                    &json!({"type":"input","id":view["id"],"data":data}),
                )
                .await
                .unwrap();
            }
            let screen = displayed(&mut client, "received fresh").await;
            assert!(screen.contains("received fresh"), "{screen}");

            // A redundant list on attach or status would return the old blocked state.
            for (terminal, state) in [("other", "done"), ("t1", "blocked"), ("t1", "done")] {
                let event = json!({"method":"event","params":{
                    "type":"status","terminal":terminal,
                    "data":{"status":{"state":state,"kind":"private"}}
                }});
                writeln!(events, "{event}").unwrap();
            }
            let update = receive(&mut client, "agentStatus").await;
            assert_eq!(
                update,
                json!({"type":"agentStatus","name":"one","state":"done"})
            );
        };
        tokio::select! {
            result = serve_tools(server, tools, &directories, &agents, Client::Web) => panic!("stream exited: {result:?}"),
            result = timeout(Duration::from_secs(5),verify) => result.unwrap(),
        }
    }

    #[cfg(bundled_agent_tools)]
    async fn send(client: &mut DuplexStream, view: &Value, text: &str) {
        write_json(client, &json!({"type":"input","id":view["id"],"data":text}))
            .await
            .unwrap();
    }

    #[cfg(bundled_agent_tools)]
    async fn wait_state(client: &mut DuplexStream, expected: &str) {
        loop {
            let update = receive(client, "agentStatus").await;
            if update["name"] == "pair" && update["state"] == expected {
                return;
            }
        }
    }

    #[cfg(bundled_agent_tools)]
    #[tokio::test]
    async fn two_viewers_share_output_input_and_status_without_requesting_refresh() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path();
        let dir = PathBuf::from(env!("OKOU_AGENT_TOOLS"));
        executable(
            &home.join("claude"),
            r#"#!/bin/sh
stty -echo
echo "shared-ready"
while read -r line; do
    case "$line" in
        block) printf '\033]7501;app=claude-code:state=blocked:kind=permission\007' ;;
        allow) printf '\033]7501;app=claude-code:state=done\007' ;;
        *) printf 'seen-%s\n' "$line" ;;
    esac
done
"#,
        );
        let vars = std::collections::HashMap::from([
            ("HOME".into(), home.to_string_lossy().into_owned()),
            ("PATH".into(), format!("{}:/usr/bin:/bin", home.display())),
            ("HC_SESSION".into(), "two-viewers".into()),
            (
                "KANTUTANI_HOME".into(),
                home.join("data").to_string_lossy().into_owned(),
            ),
        ]);
        let shell = Arc::new(ShellEnv {
            program: "/bin/sh".into(),
            vars: Some(vars.clone()),
        });
        let directories = crate::directories::DirectoryBrowser::new(home.to_owned());
        let agents = Agents::default();
        let serve_client = |stream| {
            serve_tools(
                stream,
                Tools {
                    dir: dir.clone(),
                    shell: shell.clone(),
                },
                &directories,
                &agents,
                Client::Web,
            )
        };
        let (mut a, server_a) = tokio::io::duplex(65536);
        let (mut b, server_b) = tokio::io::duplex(65536);
        let (left, detached) = tokio::sync::oneshot::channel();
        let verify = async {
            write_json(&mut a, &json!({"type":"list"})).await.unwrap();
            receive(&mut a, "agents").await;
            write_json(
                &mut a,
                &json!({"type":"start","name":"pair","agent":"claude","cwd":"~"}),
            )
            .await
            .unwrap();
            let first = receive(&mut a, "snapshot").await;
            displayed(&mut a, "shared-ready").await;
            // Devices opened by name. Home must join this same live instance.
            let tools = Tools {
                dir: dir.clone(),
                shell: shell.clone(),
            };
            let (instance, _) = tools.target("pair").await.unwrap();
            let exact = agents.attach(&tools, "pair", Some(instance)).await.unwrap();
            assert!(
                matches!(agents.attach(&tools,"pair",Some(Uuid::new_v4())).await,
                Err(error) if error.kind()==io::ErrorKind::NotFound)
            );
            drop(exact);
            send(&mut a, &first, "early\r").await;
            displayed(&mut a, "seen-early").await;
            write_json(&mut b, &json!({"type":"list"})).await.unwrap();
            receive(&mut b, "agents").await;
            write_json(&mut b, &json!({"type":"attach","name":"pair"}))
                .await
                .unwrap();
            let second = receive(&mut b, "snapshot").await;
            assert_ne!(first["id"], second["id"]);
            displayed(&mut b, "seen-early").await;
            send(&mut a, &first, "left\r").await;
            displayed(&mut b, "seen-left").await;
            send(&mut b, &second, "right\r").await;
            displayed(&mut a, "seen-right").await;
            send(&mut a, &first, "block\r").await;
            wait_state(&mut b, "blocked").await;
            send(&mut b, &second, "allow\r").await;
            wait_state(&mut a, "done").await;
            drop(a);
            detached.await.unwrap();
            send(&mut b, &second, "alone\r").await;
            displayed(&mut b, "seen-alone").await;
            write_json(&mut b, &json!({"type":"stop","name":"pair"}))
                .await
                .unwrap();
            receive(&mut b, "stopped").await;
        };
        let exercise = async {
            tokio::select! {
                result = serve_client(server_b) => panic!("second stream exited: {result:?}"),
                _ = async {
                    tokio::join!(async {
                        let result = serve_client(server_a).await;
                        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::UnexpectedEof);
                        left.send(()).unwrap();
                    }, verify);
                } => {}
            }
        };
        let result = timeout(Duration::from_secs(15), exercise).await;
        Command::new(dir.join("herdr-core"))
            .envs(vars)
            .args(["server", "stop"])
            .output()
            .unwrap();
        result.unwrap();
    }

    // Exercise both release binaries without a vendor login or a user's Core.
    #[cfg(bundled_agent_tools)]
    #[tokio::test]
    async fn packaged_agents_survive_a_stream_disconnect() {
        exercise_packaged_agent("claude", "claude", "conversation-resumed").await;
        exercise_packaged_agent("codex", "codex", "history-picker").await;
        exercise_packaged_agent("antigravity", "agy", "history-picker").await;
    }

    #[cfg(bundled_agent_tools)]
    async fn exercise_packaged_agent(agent: &str, binary: &str, expected: &str) {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path();
        let dir = PathBuf::from(env!("OKOU_AGENT_TOOLS"));
        executable(
            &home.join(binary),
            r#"#!/bin/sh
stty -echo
case "${0##*/} $*" in
    "codex --no-daemon"|"claude --session-id "*|"agy --no-server") echo "agent-started" ;;
    "codex --no-daemon resume"|"agy --no-server --prompt-interactive /resume") echo "history-picker" ;;
    "claude --resume "*) echo "conversation-resumed" ;;
    *) exit 1 ;;
esac
while read -r line; do printf 'reply-%s\n' "$line"; done
"#,
        );
        let vars = std::collections::HashMap::from([
            ("HOME".into(), home.to_string_lossy().into_owned()),
            ("PATH".into(), format!("{}:/usr/bin:/bin", home.display())),
            ("HC_SESSION".into(), "test".into()),
            (
                "KANTUTANI_HOME".into(),
                home.join("data").to_string_lossy().into_owned(),
            ),
        ]);
        let shell = Arc::new(ShellEnv {
            program: "/bin/sh".into(),
            vars: Some(vars.clone()),
        });
        let directories = crate::directories::DirectoryBrowser::new(home.to_owned());
        let agents = Agents::default();
        let exercise = async {
            for first in [true, false] {
                let (mut client, server) = tokio::io::duplex(65536);
                let tools = Tools {
                    dir: dir.clone(),
                    shell: shell.clone(),
                };
                let verify = async {
                    write_json(&mut client, &json!({"type":"list"}))
                        .await
                        .unwrap();
                    let list = receive(&mut client, "agents").await;
                    let request = if first {
                        assert!(list["sessions"].as_array().unwrap().is_empty());
                        json!({"type":"start","agent":agent,"name":"demo","cwd":"~"})
                    } else {
                        assert_eq!(list["sessions"][0]["name"], "demo");
                        let instance = list["sessions"][0]["instanceId"].as_str().unwrap();
                        json!({"type":"attach","name":"demo","instanceId":instance})
                    };
                    write_json(&mut client, &request).await.unwrap();
                    let view = receive(&mut client, "snapshot").await;
                    displayed(
                        &mut client,
                        if first {
                            "agent-started"
                        } else {
                            "reply-first"
                        },
                    )
                    .await;
                    let data = if first { "first\r" } else { "second\r" };
                    write_json(
                        &mut client,
                        &json!({"type":"input","id":view["id"],"data":data}),
                    )
                    .await
                    .unwrap();
                    displayed(
                        &mut client,
                        if first { "reply-first" } else { "reply-second" },
                    )
                    .await;
                    if !first {
                        write_json(&mut client, &json!({"type":"stop","name":"demo"}))
                            .await
                            .unwrap();
                        receive(&mut client, "stopped").await;
                        let list = receive(&mut client, "agents").await;
                        assert!(list["agents"].as_array().unwrap().contains(&json!(agent)));
                        assert_eq!(list["sessions"][0]["state"], "ended");
                        assert_eq!(list["sessions"][0]["resumable"], true);
                        write_json(&mut client, &json!({"type":"resume","name":"demo"}))
                            .await
                            .unwrap();
                        receive(&mut client, "snapshot").await;
                        displayed(&mut client, expected).await;
                    }
                };
                tokio::select! {
                    result = serve_tools(server, tools, &directories, &agents, Client::Web)=>panic!("stream exited: {result:?}"),
                    ()=verify=>{},
                }
            }
        };
        let result = timeout(Duration::from_secs(15), exercise).await;
        Command::new(dir.join("herdr-core"))
            .envs(vars)
            .args(["server", "stop"])
            .output()
            .unwrap();
        result.unwrap();
    }
}
