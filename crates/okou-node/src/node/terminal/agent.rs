//! Each viewer owns a Core attachment. The Node broadcasts catalog changes.
pub(crate) mod presence;
use super::{output, read_json, resize_pty, spawn_pty, write_json};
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
    fs::File,
    io::{self, Read, Write},
    path::PathBuf,
    process::{Command, Stdio},
    sync::Arc,
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, Interest, unix::AsyncFd},
    sync::{Notify, broadcast},
    time::timeout,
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

    async fn install(&self, agent: Agent) -> io::Result<bool> {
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
        out: &mut (impl AsyncWrite + Unpin),
    ) -> io::Result<()> {
        match change {
            Change::Stopped => Err(io::ErrorKind::BrokenPipe.into()),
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
            Change::Reload(sessions) => {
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

pub(in crate::node) struct Events {
    changes: broadcast::Sender<Arc<Change>>,
    subscribed: Notify,
}

impl Default for Events {
    fn default() -> Self {
        Self {
            changes: broadcast::channel(32).0,
            subscribed: Notify::new(),
        }
    }
}

impl Events {
    fn subscribe(&self) -> broadcast::Receiver<Arc<Change>> {
        let changes = self.changes.subscribe();
        self.subscribed.notify_waiters();
        changes
    }
}

enum Change {
    Stopped,
    Status { address: String, state: String },
    Reload(Vec<Entry>),
}

struct Viewer {
    id: Uuid,
    master: AsyncFd<File>,
    attachment: ManagedProcessGroup,
    drain_on_close: bool,
    address: String,
}

impl Tools {
    async fn attach(&self, name: &str, expected: Option<Uuid>) -> io::Result<Viewer> {
        let (instance, address) = self.target(name).await?;
        if expected.is_some_and(|id| id != instance) {
            return Err(io::ErrorKind::NotFound.into());
        }
        let mut cmd = self.helper("herdr-core");
        cmd.args(["attach", &address, "--history", "0"]);
        let (master, attachment) = spawn_pty(
            cmd,
            vt100::Parser::DEFAULT_COLS,
            vt100::Parser::DEFAULT_ROWS,
        )?;
        Ok(Viewer {
            id: Uuid::new_v4(),
            master,
            attachment,
            drain_on_close: false,
            address,
        })
    }
}

impl Viewer {
    async fn snapshot(
        &self,
        tools: &Tools,
        client: &Client,
        name: &str,
        out: &mut (impl AsyncWrite + Unpin),
    ) -> io::Result<()> {
        // Core repaints the browser directly. A one-shot CLI read stops at
        // the byte boundary, before the interactive attach finishes probing.
        let screen = match client {
            Client::Web => String::new(),
            Client::Cli => {
                let mut cmd = tools.helper("herdr-core");
                cmd.args(["read", &self.address, "--json"]);
                #[derive(Deserialize)]
                struct Screen {
                    text: String,
                }
                serde_json::from_value::<Screen>(run(cmd).await?)?.text
            }
        };
        write_json(
            out,
            &json!({
                "type":"snapshot", "id":self.id, "name":name, "bytes":screen.len(),
                "cols":vt100::Parser::DEFAULT_COLS, "rows":vt100::Parser::DEFAULT_ROWS,
            }),
        )
        .await?;
        output(out, screen.as_bytes()).await
    }

    async fn write(
        &self,
        mut data: &[u8],
        buffer: &mut [u8],
        out: &mut (impl AsyncWrite + Unpin),
    ) -> io::Result<()> {
        while !data.is_empty() {
            // A paste can fill both PTY buffers. Keep draining output while
            // the helper is waiting for room to finish its own write.
            let n = tokio::select! {
                biased;
                n = self.master.async_io(Interest::WRITABLE, |mut fd| fd.write(data)) => n?,
                bytes = read_output(Some(self), buffer) => {
                    let bytes = bytes?;
                    if bytes.is_empty() {
                        return Err(io::ErrorKind::BrokenPipe.into());
                    }
                    output(out, bytes).await?;
                    continue;
                }
            };
            if n == 0 {
                return Err(io::ErrorKind::WriteZero.into());
            }
            data = data.get(n..).ok_or(io::ErrorKind::InvalidData)?;
        }
        Ok(())
    }

    // A one-shot client closes immediately after inputQueued. Put Core's
    // documented detach key behind the accepted bytes and drain the PTY so
    // the helper can deliver them before its process group is dropped.
    async fn detach(mut self, buffer: &mut [u8]) -> io::Result<()> {
        self.write(b"\x1c", buffer, &mut tokio::io::sink()).await?;
        while !read_output(Some(&self), buffer).await?.is_empty() {}
        self.attachment.wait().await?;
        Ok(())
    }
}

async fn read_output<'a>(viewer: Option<&Viewer>, buf: &'a mut [u8]) -> io::Result<&'a [u8]> {
    let Some(viewer) = viewer else {
        return std::future::pending().await;
    };
    match viewer
        .master
        .async_io(Interest::READABLE, |mut fd| fd.read(buf))
        .await
    {
        // Linux signals the last PTY slave closing with EIO.
        Err(err) if err.raw_os_error() == Some(libc::EIO) => Ok(&[]),
        result => buf
            .get(..result?)
            .ok_or_else(|| io::ErrorKind::InvalidData.into()),
    }
}

async fn change_session(
    tools: &Tools,
    directories: &crate::directories::DirectoryBrowser,
    request: Request,
) -> io::Result<Option<(String, Viewer)>> {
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
            let viewer = tools.attach(&name, instance_id).await?;
            return Ok(Some((name, viewer)));
        }
        Request::Stop { name } => {
            let mut cmd = tools.command("stop");
            cmd.arg("--").arg(name);
            run(cmd).await?;
            return Ok(None);
        }
        _ => return Err(io::ErrorKind::InvalidInput.into()),
    };
    cmd.arg(&name);
    run(cmd).await?;
    let viewer = tools.attach(&name, None).await?;
    Ok(Some((name, viewer)))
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
    serve_tools(io, &tools, &ctx.directories, &ctx.agent_events, client).await
}

async fn serve_tools(
    io: impl AsyncRead + AsyncWrite + Unpin,
    tools: &Tools,
    directories: &crate::directories::DirectoryBrowser,
    events: &Events,
    client: Client,
) -> io::Result<()> {
    let (mut reader, mut out) = tokio::io::split(io);
    let mut viewer: Option<Viewer> = None;
    let mut changes = events.subscribe();
    let mut buffer = [0u8; 8192];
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
                request = &mut request => match request {
                    Ok(action) => break action,
                    Err(error) => {
                        if error.kind() == io::ErrorKind::UnexpectedEof
                            && let Some(current) = viewer.take()
                            && current.drain_on_close
                        {
                            timeout(Duration::from_secs(5), current.detach(&mut buffer)).await??;
                        }
                        return Err(error);
                    }
                },
                Some(result) = install.next() => {
                    catalog.agents = tools.installed().await?;
                    write_json(&mut out, &json!({
                        "type": "installResult", "success": matches!(result, Ok(true)),
                        "agents": catalog.agents,
                    })).await?;
                }
                changed = changes.recv(), if watching => {
                    match changed {
                        Ok(change) => catalog.apply(&change, &mut out).await?,
                        Err(broadcast::error::RecvError::Lagged(_)) => {
                            changes = events.subscribe();
                            catalog.sessions = tools.sessions().await?;
                            catalog.send(&mut out).await?;
                        }
                        Err(broadcast::error::RecvError::Closed) => return Err(io::ErrorKind::BrokenPipe.into()),
                    }
                }
                read = read_output(viewer.as_ref(), &mut buffer) => match read? {
                    [] => {
                        viewer = None;
                        write_json(&mut out, &json!({"type":"detached"})).await?;
                    }
                    bytes => output(&mut out, bytes).await?,
                }
            }
        };
        match action {
            Request::Input { id, data, ack } => {
                if let Some(current) = &mut viewer
                    && current.id == id
                {
                    timeout(
                        Duration::from_secs(5),
                        current.write(data.as_bytes(), &mut buffer, &mut out),
                    )
                    .await??;
                    current.drain_on_close |= ack;
                    if ack {
                        write_json(&mut out, &json!({"type":"inputQueued","accepted":true}))
                            .await?;
                    }
                }
            }
            Request::Resize { id, cols, rows } => {
                if let Some(current) = &viewer
                    && current.id == id
                {
                    let (cols, rows) = resize_pty(&current.master, cols, rows)?;
                    write_json(&mut out, &json!({"type":"size","cols":cols,"rows":rows})).await?;
                }
            }
            Request::Install { agent } => {
                if !catalog.can_install {
                    return Err(io::ErrorKind::PermissionDenied.into());
                }
                // An installResult has no request id. Other streams run independently.
                if !install.is_empty() {
                    return Err(io::ErrorKind::InvalidInput.into());
                }
                install.push(tools.install(agent));
            }
            Request::List => {
                watching = true;
                changes = events.subscribe();
                catalog.agents = tools.installed().await?;
                catalog.sessions = tools.sessions().await?;
                catalog.send(&mut out).await?;
            }
            other => {
                let attach = matches!(other, Request::Attach { .. });
                viewer = None;
                match change_session(tools, directories, other).await {
                    Ok(Some((name, next))) => {
                        next.snapshot(tools, &client, &name, &mut out).await?;
                        viewer = Some(next);
                    }
                    Ok(None) => write_json(&mut out, &json!({"type":"stopped"})).await?,
                    Err(err) => {
                        tracing::warn!(%err, "Local agent operation unavailable");
                        write_json(&mut out, &json!({"type":"unavailable"})).await?;
                    }
                }
                if !attach || viewer.is_none() {
                    changes = events.subscribe();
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
        let agents = Events::default();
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
    async fn catalog_subscribers_can_reconnect_after_core_exits() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path();
        let tools = install_tools(home);
        executable(
            &home.join("kantutani"),
            r#"#!/bin/sh
if [ "$1" = list ]; then
  echo '[{"name":"one","state":"live","address":"t1"}]'
else
  echo '[]'
fi
"#,
        );
        let directories = crate::directories::DirectoryBrowser::new(home.to_owned());
        let events = Events::default();
        let verify = async {
            for state in ["working", "idle"] {
                let mut writer = fs::OpenOptions::new()
                    .read(true)
                    .write(true)
                    .open(home.join("events"))
                    .unwrap();
                let (mut client, server) = tokio::io::duplex(65536);
                let watch = async move {
                    write_json(&mut client, &json!({"type":"list"}))
                        .await
                        .unwrap();
                    receive(&mut client, "agents").await;
                    let event = json!({"params":{"type":"status","terminal":"t1","data":{"status":{"state":state}}}});
                    writeln!(writer, "{event}").unwrap();
                    assert_eq!(receive(&mut client, "agentStatus").await["state"], state);
                    // A Core restart closes the event pipe without a final event.
                    drop(writer);
                    assert_eq!(client.read(&mut [0]).await.unwrap(), 0);
                };
                let (result, ()) = tokio::join!(
                    serve_tools(server, &tools, &directories, &events, Client::Web),
                    watch
                );
                assert_eq!(result.unwrap_err().kind(), io::ErrorKind::BrokenPipe);
            }
        };
        tokio::select! {
            result = presence::observe_tools(&events, &tools, |_| {}) => panic!("monitor stopped: {result:?}"),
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
        let agents = Events::default();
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
            result = serve_tools(server, &tools, &directories, &agents, Client::Web) => panic!("stream exited: {result:?}"),
            result = timeout(Duration::from_secs(5),verify) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn web_viewers_can_run_installers_concurrently() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path();
        let tools = install_tools(home);
        // Neither installer can finish unless both run at the same time.
        nix::unistd::mkfifo(&home.join("pipe"), nix::sys::stat::Mode::S_IRWXU).unwrap();
        executable(
            &home.join("curl"),
            r#"#!/bin/sh
for url do :; done
case "$url" in
  https://claude.ai/install.sh) echo 'echo ready > "$HOME/pipe"' ;;
  https://chatgpt.com/codex/install.sh) echo 'read -r msg < "$HOME/pipe" && test "$msg" = ready' ;;
  *) exit 22 ;;
esac
"#,
        );
        let directories = crate::directories::DirectoryBrowser::new(home.to_owned());
        let events = Events::default();
        let install = async |agent: &str| {
            let (mut client, server) = tokio::io::duplex(65536);
            let verify = async {
                write_json(&mut client, &json!({"type":"install","agent":agent}))
                    .await
                    .unwrap();
                assert_eq!(receive(&mut client, "installResult").await["success"], true);
            };
            tokio::select! {
                result = serve_tools(server, &tools, &directories, &events, Client::Web) => panic!("stream exited: {result:?}"),
                () = verify => {}
            }
        };
        timeout(Duration::from_secs(5), async {
            tokio::join!(install("claude"), install("codex"));
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn cli_session_access_does_not_grant_agent_install() {
        let temp = tempfile::tempdir().unwrap();
        let tools = install_tools(temp.path());
        let directories = crate::directories::DirectoryBrowser::new(temp.path().to_owned());
        let agents = Events::default();
        let (mut client, server) = tokio::io::duplex(65536);
        write_json(&mut client, &json!({"type":"install","agent":"codex"}))
            .await
            .unwrap();
        let err = serve_tools(server, &tools, &directories, &agents, Client::Cli)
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
        assert!(matches!(tools.attach("fix-login",Some(old)).await,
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
        let agents = Events::default();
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
            result = serve_tools(server, &tools, &directories, &agents, Client::Web) => panic!("stream exited: {result:?}"),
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
    stty -echo; echo "attached $2"; read -r line
    stty raw -echo; echo "received $line"
    dd bs=1 count=1 of=/dev/null 2>/dev/null
    dd if=/dev/zero bs=4096 count=16 2>/dev/null
    head -c 49151 >/dev/null
    echo paste-done
    read -r more
    exit
fi
exec cat "$KANTUTANI_HC.events"
"#,
        );
        let agents = Events::default();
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
            for (view, data) in [(&first, "stale\n"), (&next, "fresh\n")] {
                write_json(
                    &mut client,
                    &json!({"type":"input","id":view["id"],"data":data}),
                )
                .await
                .unwrap();
            }
            let screen = displayed(&mut client, "received fresh").await;
            assert!(screen.contains("received fresh"), "{screen}");

            // The helper fills its output before reading the rest of the paste.
            write_json(
                &mut client,
                &json!({"type":"input","id":next["id"],"data":"x".repeat(49152)}),
            )
            .await
            .unwrap();
            displayed(&mut client, "paste-done").await;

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
            result = presence::observe_tools(&agents, &tools, |_| {}) => panic!("monitor exited: {result:?}"),
            result = serve_tools(server, &tools, &directories, &agents, Client::Web) => panic!("stream exited: {result:?}"),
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
    async fn web_and_cli_viewers_share_input_output_and_status_across_independent_hosts() {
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
        let agents = Events::default();
        let tools = Tools {
            dir: dir.clone(),
            shell: shell.clone(),
        };
        let serve_client = |stream| serve_tools(stream, &tools, &directories, &agents, Client::Web);
        let (mut a, server_a) = tokio::io::duplex(65536);
        let (mut b, server_b) = tokio::io::duplex(65536);
        let (mut peer, peer_stream) = tokio::io::duplex(65536);
        let peer_host = Events::default();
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
            let (instance, _) = tools.target("pair").await.unwrap();
            let exact = tools.attach("pair", Some(instance)).await.unwrap();
            assert!(matches!(tools.attach("pair",Some(Uuid::new_v4())).await,
                Err(error) if error.kind()==io::ErrorKind::NotFound));
            drop(exact);
            // A separate Node can attach to the same Core terminal.
            write_json(
                &mut peer,
                &json!({"type":"attach","name":"pair","instanceId":instance}),
            )
            .await
            .unwrap();
            let external = receive(&mut peer, "snapshot").await;
            let initial = displayed(&mut peer, "shared-ready").await;
            assert_eq!(external["bytes"], initial.len());
            send(&mut peer, &external, "peer\r").await;
            displayed(&mut a, "seen-peer").await;
            send(&mut a, &first, "early\r").await;
            displayed(&mut a, "seen-early").await;
            displayed(&mut peer, "seen-early").await;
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
            // Core's detach shortcut ends only this viewer's attachment.
            send(&mut a, &first, "\x1c").await;
            receive(&mut a, "detached").await;
            drop(a);
            detached.await.unwrap();
            write_json(
                &mut b,
                &json!({"type":"resize","id":second["id"],"cols":112,"rows":30}),
            )
            .await
            .unwrap();
            let size = receive(&mut b, "size").await;
            assert_eq!(
                (size["cols"].as_u64(), size["rows"].as_u64()),
                (Some(112), Some(30))
            );
            send(&mut b, &second, "alone\r").await;
            displayed(&mut b, "seen-alone").await;
            // The one-shot CLI exits as soon as the host acknowledges input.
            let (mut once, stream) = tokio::io::duplex(65536);
            let send_once = async {
                write_json(
                    &mut once,
                    &json!({"type":"attach","name":"pair","instanceId":instance}),
                )
                .await
                .unwrap();
                let view = receive(&mut once, "snapshot").await;
                displayed(&mut once, "seen-alone").await;
                write_json(
                    &mut once,
                    &json!({"type":"input","id":view["id"],"data":"quick\r","ack":true}),
                )
                .await
                .unwrap();
                assert_eq!(receive(&mut once, "inputQueued").await["accepted"], true);
                drop(once);
            };
            let (result, ()) = tokio::join!(
                serve_tools(stream, &tools, &directories, &agents, Client::Cli),
                send_once
            );
            assert_eq!(result.unwrap_err().kind(), io::ErrorKind::UnexpectedEof);
            displayed(&mut b, "seen-quick").await;
            write_json(&mut b, &json!({"type":"stop","name":"pair"}))
                .await
                .unwrap();
            receive(&mut b, "stopped").await;
            receive(&mut peer, "detached").await;
        };
        let exercise = async {
            tokio::select! {
                result = presence::observe_tools(&agents, &tools, |_| {}) => panic!("monitor exited: {result:?}"),
                result = serve_tools(peer_stream, &tools, &directories, &peer_host, Client::Cli) =>
                    panic!("independent stream exited: {result:?}"),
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
        let agents = Events::default();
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
                    result = serve_tools(server, &tools, &directories, &agents, Client::Web)=>panic!("stream exited: {result:?}"),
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
