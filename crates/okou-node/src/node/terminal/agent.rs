//! Each viewer owns a Core attachment. The Node broadcasts catalog changes.
mod core;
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
use serde_json::json;
use std::{
    fs::File,
    io::{self, Read, Write},
    path::PathBuf,
    process::{Command, Stdio},
    sync::Arc,
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncWrite, Interest, unix::AsyncFd},
    sync::{Notify, broadcast},
    time::timeout,
};
use uuid::Uuid;

#[derive(Clone, Copy, Deserialize, Serialize, PartialEq)]
#[serde(rename_all = "lowercase")]
enum Agent {
    Codex,
    Claude,
    Antigravity,
}
impl Agent {
    fn binary(self) -> &'static str {
        match self {
            Self::Codex => "codex",
            Self::Claude => "claude",
            Self::Antigravity => "agy",
        }
    }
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
    fn core(&self) -> Command {
        let mut cmd = Command::new(self.dir.join("herdr-core"));
        if let Some(vars) = &self.shell.vars {
            cmd.envs(vars);
        }
        cmd.env("PATH", self.agent_path());
        cmd
    }

    fn variable(&self, key: &str) -> Option<String> {
        self.shell
            .vars
            .as_ref()
            .and_then(|vars| vars.get(key).cloned())
            .or_else(|| std::env::var(key).ok())
    }

    // Discover newly installed CLIs without replacing a user's PATH preference.
    fn agent_path(&self) -> String {
        let mut path = self.variable("PATH").unwrap_or_default();
        if let Some(home) = self.variable("HOME")
            && home.starts_with('/')
            && !home.contains(':')
        {
            let bin = format!("{home}/.local/bin");
            if !path.split(':').any(|dir| dir == bin) {
                if !path.is_empty() {
                    path.push(':');
                }
                path.push_str(&bin);
            }
        }
        path
    }

    fn executable(&self, agent: Agent) -> Option<PathBuf> {
        use std::os::unix::fs::PermissionsExt;
        std::env::split_paths(&self.agent_path())
            .filter(|dir| dir.is_absolute())
            .map(|dir| dir.join(agent.binary()))
            .find(|path| {
                path.metadata()
                    .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
            })
    }

    fn installed(&self) -> Vec<Agent> {
        [Agent::Codex, Agent::Claude, Agent::Antigravity]
            .into_iter()
            .filter(|&agent| self.executable(agent).is_some())
            .collect()
    }

    async fn install(&self, agent: Agent) -> io::Result<bool> {
        if self.executable(agent).is_some() {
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
}

#[derive(Clone, PartialEq, Serialize)]
struct Entry {
    #[serde(skip)]
    address: Option<String>,
    name: String,
    agent: Agent,
    cwd: PathBuf,
    state: String,
    resumable: bool,
}

#[derive(Default)]
struct Catalog {
    agents: Vec<Agent>,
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
        agents: &'a [Agent],
        sessions: &'a [Entry],
    },
}

impl Catalog {
    async fn send(&self, out: &mut (impl AsyncWrite + Unpin)) -> io::Result<()> {
        // Reserve the larger, final envelope on every frame. Measure encoded
        // bytes so escaped paths and multi-byte characters count correctly.
        let last = |sessions| CatalogFrame::Agents {
            can_install: true,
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
    _attachment: ManagedProcessGroup,
}

impl Tools {
    fn attach(&self, address: String) -> io::Result<Viewer> {
        let mut cmd = self.core();
        cmd.args(["attach", &address, "--history", "0"]);
        let (master, attachment) = spawn_pty(
            cmd,
            vt100::Parser::DEFAULT_COLS,
            vt100::Parser::DEFAULT_ROWS,
        )?;
        Ok(Viewer {
            id: Uuid::new_v4(),
            master,
            _attachment: attachment,
        })
    }
}

impl Viewer {
    async fn snapshot(&self, name: &str, out: &mut (impl AsyncWrite + Unpin)) -> io::Result<()> {
        write_json(
            out,
            &json!({
                "type":"snapshot", "id":self.id, "name":name, "bytes":0,
                "cols":vt100::Parser::DEFAULT_COLS, "rows":vt100::Parser::DEFAULT_ROWS,
            }),
        )
        .await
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
    let (name, address) = match request {
        Request::Start { name, agent, cwd } => {
            let dir = directories
                .resolve_path(&cwd)
                .filter(|path| path.is_dir())
                .ok_or(io::ErrorKind::InvalidInput)?;
            let address = tools.launch(&name, Some((agent, dir))).await?;
            (name, address)
        }
        Request::Resume { name } => {
            let address = tools.launch(&name, None).await?;
            (name, address)
        }
        Request::Attach { name } => {
            let address = tools.target(&name).await?;
            (name, address)
        }
        Request::Stop { name } => {
            tools.stop(&name).await?;
            return Ok(None);
        }
        _ => return Err(io::ErrorKind::InvalidInput.into()),
    };
    let viewer = tools.attach(address)?;
    Ok(Some((name, viewer)))
}

pub(in crate::node) async fn serve(
    io: impl AsyncRead + AsyncWrite + Unpin,
    ctx: &NodeContext,
) -> io::Result<()> {
    let _activity = ctx
        .updates
        .enter()
        .ok_or(io::ErrorKind::ConnectionAborted)?;
    let tools = Tools {
        dir: agent_tools::tools().ok_or(io::ErrorKind::Unsupported)?,
        shell: ctx.shell_env().await,
    };
    serve_tools(io, &tools, &ctx.directories, &ctx.agent_events).await
}

async fn serve_tools(
    io: impl AsyncRead + AsyncWrite + Unpin,
    tools: &Tools,
    directories: &crate::directories::DirectoryBrowser,
    events: &Events,
) -> io::Result<()> {
    let (mut reader, mut out) = tokio::io::split(io);
    let mut viewer: Option<Viewer> = None;
    let mut changes = events.subscribe();
    let mut buffer = [0u8; 8192];
    let mut catalog = Catalog::default();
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
                    Err(error) => return Err(error),
                },
                Some(result) = install.next() => {
                    catalog.agents = tools.installed();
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
            Request::Input { id, data } => {
                if let Some(current) = &mut viewer
                    && current.id == id
                {
                    timeout(
                        Duration::from_secs(5),
                        current.write(data.as_bytes(), &mut buffer, &mut out),
                    )
                    .await??;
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
                // An installResult has no request id. Other streams run independently.
                if !install.is_empty() {
                    return Err(io::ErrorKind::InvalidInput.into());
                }
                install.push(tools.install(agent));
            }
            Request::List => {
                watching = true;
                changes = events.subscribe();
                catalog.agents = tools.installed();
                catalog.sessions = tools.sessions().await?;
                catalog.send(&mut out).await?;
            }
            other => {
                let attach = matches!(other, Request::Attach { .. });
                viewer = None;
                match change_session(tools, directories, other).await {
                    Ok(Some((name, next))) => {
                        next.snapshot(&name, &mut out).await?;
                        viewer = Some(next);
                    }
                    Ok(None) => write_json(&mut out, &json!({"type":"stopped"})).await?,
                    Err(err) => {
                        tracing::warn!(%err, "Local agent operation unavailable");
                        let payload = match err.kind() {
                            io::ErrorKind::AlreadyExists => {
                                json!({"type":"unavailable","reason":"alreadyExists"})
                            }
                            _ => json!({"type":"unavailable"}),
                        };
                        write_json(&mut out, &payload).await?;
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
    use serde_json::Value;
    use std::{fs, io::Write, os::unix::fs::PermissionsExt, path::Path};
    use tokio::io::{AsyncReadExt, AsyncWriteExt, DuplexStream};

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

    fn live(name: &str, address: &str, state: &str) -> Value {
        json!({
            "name": name, "address":address, "agent":"codex","cwd":"/project",
            "state":"live","keep":false,"status":{"state":state},
            "argv":["/bin/codex","--no-daemon"],"labels":{"okou":name,"agent":"codex"}
        })
    }

    fn install_tools(home: &Path) -> Tools {
        nix::unistd::mkfifo(&home.join("events"), nix::sys::stat::Mode::S_IRWXU).unwrap();
        fs::write(home.join("rows"), "[]").unwrap();
        fs::write(home.join("history"), "{}").unwrap();
        executable(
            &home.join("herdr-core"),
            r#"#!/bin/sh
case "$1" in
    events) exec /bin/cat "$HOME/events" ;;
    attach) export PATH=/bin:/usr/bin; exec "$HOME/attach" "$2" ;;
    connect) ;;
    *) exit 1 ;;
esac
id=0
while IFS= read -r request; do
    id=$((id + 1))
    printf '{"jsonrpc":"2.0","id":%s,"result":' "$id"
    case "$request" in
        *'"method":"doc.get"'*) printf '{"version":1,"value":%s}' "$(/bin/cat "$HOME/history")" ;;
        *'"method":"terminal.list"'*) printf '{"terminals":%s}' "$(/bin/cat "$HOME/rows")" ;;
        *'"method":"terminal.get"'*) /bin/cat "$HOME/get" ;;
        *) exit 1 ;;
    esac
    echo '}'
done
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
        let rows = dir.join("rows");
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
            fs::write(&rows, json!([live("one", "t1", "idle")]).to_string()).unwrap();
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
        fs::write(
            home.join("rows"),
            json!([live("one", "t1", "unknown")]).to_string(),
        )
        .unwrap();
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
                let (result, ()) =
                    tokio::join!(serve_tools(server, &tools, &directories, &events), watch);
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
            result = serve_tools(server, &tools, &directories, &agents) => panic!("stream exited: {result:?}"),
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
                result = serve_tools(server, &tools, &directories, &events) => panic!("stream exited: {result:?}"),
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
    async fn resolves_herdr_core_terminals_without_okou_label_or_keep_restrictions() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        let tools = install_tools(dir);
        let kept_unlabeled = json!({
            "name": "DirectRun",
            "address": "t1b",
            "cwd": "/project",
            "state": "live",
            "keep": true,
            "status": {"state": "blocked"},
            "argv": ["claude", "--resume"],
            "labels": {}
        });
        let unnamed = json!({
            "address": "t2c",
            "cwd": "/other",
            "state": "live",
            "keep": false,
            "status": {"state": "idle"},
            "argv": ["agy", "--no-server"],
            "labels": {}
        });
        fs::write(
            dir.join("rows"),
            json!([kept_unlabeled, unnamed]).to_string(),
        )
        .unwrap();
        fs::write(dir.join("get"), kept_unlabeled.to_string()).unwrap();

        assert_eq!(tools.target("t1b").await.unwrap(), "t1b");
        assert_eq!(tools.target("DirectRun").await.unwrap(), "t1b");
        let sessions = tools.sessions().await.unwrap();
        assert_eq!(sessions.len(), 2);
        assert_eq!(sessions[0].name, "DirectRun");
        assert_eq!(sessions[0].state, "blocked");
        assert_eq!(sessions[1].name, "t2c");
        assert_eq!(sessions[1].state, "idle");
    }

    #[tokio::test]
    async fn duplicate_session_name_reports_already_exists_reason() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        let tools = install_tools(dir);
        let project = dir.join("book");
        fs::create_dir(&project).unwrap();
        fs::write(
            dir.join("history"),
            json!({"book": {"agent": "codex", "cwd": project}}).to_string(),
        )
        .unwrap();
        let directories = crate::directories::DirectoryBrowser::new(dir.to_owned());
        let agents = Events::default();
        let (mut client, server) = tokio::io::duplex(65536);
        let verify = async {
            write_json(
                &mut client,
                &json!({"type":"start","agent":"codex","name":"book","cwd":"~/book"}),
            )
            .await
            .unwrap();
            let duplicate: Value = read_json(&mut client).await.unwrap();
            assert_eq!(
                duplicate,
                json!({"type":"unavailable","reason":"alreadyExists"})
            );
            let catalog: Value = read_json(&mut client).await.unwrap();
            assert_eq!(catalog["type"], "agents");

            write_json(
                &mut client,
                &json!({"type":"start","agent":"codex","name":"fresh","cwd":"~/missing"}),
            )
            .await
            .unwrap();
            let invalid: Value = read_json(&mut client).await.unwrap();
            assert_eq!(invalid, json!({"type":"unavailable"}));
            let catalog: Value = read_json(&mut client).await.unwrap();
            assert_eq!(catalog["type"], "agents");
        };
        tokio::select! {
            result = serve_tools(server, &tools, &directories, &agents) => panic!("stream exited: {result:?}"),
            result = timeout(Duration::from_secs(5), verify) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn failed_terminal_run_does_not_record_history_or_claim_already_exists() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        let tools = install_tools(dir);
        executable(&dir.join("codex"), "#!/bin/sh\nexit 0\n");
        let project = dir.join("work");
        fs::create_dir(&project).unwrap();
        executable(
            &dir.join("herdr-core"),
            r#"#!/bin/sh
case "$1" in
    connect) ;;
    *) exit 1 ;;
esac
id=0
while IFS= read -r request; do
    id=$((id + 1))
    case "$request" in
        *'"method":"doc.get"'*)
            printf '{"jsonrpc":"2.0","id":%s,"result":{"version":1,"value":%s}}\n' "$id" "$(/bin/cat "$HOME/history")"
            ;;
        *'"method":"doc.set"'*)
            echo written > "$HOME/doc-set-called"
            printf '{"jsonrpc":"2.0","id":%s,"result":{"version":2}}\n' "$id"
            ;;
        *'"method":"terminal.list"'*)
            printf '{"jsonrpc":"2.0","id":%s,"result":{"terminals":%s}}\n' "$id" "$(/bin/cat "$HOME/rows")"
            ;;
        *'"method":"terminal.run"'*)
            printf '{"jsonrpc":"2.0","id":%s,"error":{"code":-32000,"message":"holder binary missing"}}\n' "$id"
            ;;
        *'"method":"terminal.get"'*)
            if [ -f "$HOME/get" ]; then
                printf '{"jsonrpc":"2.0","id":%s,"result":%s}\n' "$id" "$(/bin/cat "$HOME/get")"
            else
                printf '{"jsonrpc":"2.0","id":%s,"error":{"code":-32004,"message":"not found"}}\n' "$id"
            fi
            ;;
        *) exit 1 ;;
    esac
done
"#,
        );
        let err = tools
            .launch("fresh", Some((Agent::Codex, project.clone())))
            .await
            .unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::Other);
        assert!(err.to_string().contains("holder binary missing"), "{err}");
        assert!(!dir.join("doc-set-called").exists());

        let directories = crate::directories::DirectoryBrowser::new(dir.to_owned());
        let agents = Events::default();
        let (mut client, server) = tokio::io::duplex(65536);
        let verify = async {
            write_json(
                &mut client,
                &json!({"type":"start","agent":"codex","name":"fresh","cwd":"~/work"}),
            )
            .await
            .unwrap();
            let failed: Value = read_json(&mut client).await.unwrap();
            assert_eq!(failed, json!({"type":"unavailable"}));
            let catalog: Value = read_json(&mut client).await.unwrap();
            assert_eq!(catalog["type"], "agents");
            assert_eq!(catalog["sessions"], json!([]));
            assert!(!dir.join("doc-set-called").exists());

            // When terminal.run fails because a live terminal already holds the name,
            // report alreadyExists without mutating history.
            fs::write(dir.join("get"), live("taken", "t1", "idle").to_string()).unwrap();
            write_json(
                &mut client,
                &json!({"type":"start","agent":"codex","name":"taken","cwd":"~/work"}),
            )
            .await
            .unwrap();
            let duplicate: Value = read_json(&mut client).await.unwrap();
            assert_eq!(
                duplicate,
                json!({"type":"unavailable","reason":"alreadyExists"})
            );
            let catalog: Value = read_json(&mut client).await.unwrap();
            assert_eq!(catalog["type"], "agents");
            assert!(!dir.join("doc-set-called").exists());
        };
        tokio::select! {
            result = serve_tools(server, &tools, &directories, &agents) => panic!("stream exited: {result:?}"),
            result = timeout(Duration::from_secs(5), verify) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn large_catalog_keeps_history_and_the_live_session_in_order() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        let tools = install_tools(dir);
        executable(&dir.join("codex"), "#!/bin/sh\nexit 0\n");
        let history = (0..500).map(|i| {
            json!({
                "name":format!("build-{i:03}"), "agent":"claude",
                "cwd":"/Users/dev/项目/一个很长的工作目录/remote-agent", "native_id": Uuid::new_v4()
            })
        });
        let picker = json!({"name":"pick", "agent":"codex", "cwd":"/project"});
        let agy = json!({"name":"select", "agent":"antigravity", "cwd":"/project"});
        let rows: Vec<_> = history
            .chain([picker, agy, live("work", "t3", "idle")])
            .collect();
        let mut records = json!({});
        for item in &rows {
            records[item["name"].as_str().unwrap()] = item.clone();
        }
        fs::write(dir.join("history"), records.to_string()).unwrap();
        fs::write(dir.join("rows"), json!([rows.last().unwrap()]).to_string()).unwrap();
        let agents = Events::default();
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
            result = serve_tools(server, &tools, &directories, &agents) => panic!("stream exited: {result:?}"),
            result = timeout(Duration::from_secs(5),verify) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn switching_viewers_rejects_stale_keyboard_input() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        let tools = install_tools(dir);
        let session = live("one", "t1", "blocked");
        fs::write(dir.join("rows"), json!([session]).to_string()).unwrap();
        fs::write(dir.join("get"), session.to_string()).unwrap();
        let mut events = fs::OpenOptions::new()
            .read(true)
            .write(true)
            .open(dir.join("events"))
            .unwrap();
        executable(
            &dir.join("attach"),
            r#"#!/bin/sh
stty -echo; echo "attached $1"; read -r line
stty raw -echo; echo "received $line"
dd bs=1 count=1 of=/dev/null 2>/dev/null
dd if=/dev/zero bs=4096 count=16 2>/dev/null
head -c 49151 >/dev/null
echo paste-done
read -r more
"#,
        );
        let agents = Events::default();
        let directories = crate::directories::DirectoryBrowser::new(dir.to_owned());
        let (mut client, server) = tokio::io::duplex(65536);
        let verify = async {
            write_json(&mut client, &json!({"type":"list"}))
                .await
                .unwrap();
            let list = receive(&mut client, "agents").await;
            assert_eq!(list["sessions"][0]["state"], "blocked");
            assert!(list["sessions"][0].get("address").is_none());
            let attach = json!({"type":"attach","name":"one"});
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
            result = serve_tools(server, &tools, &directories, &agents) => panic!("stream exited: {result:?}"),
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
                "XDG_STATE_HOME".into(),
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
        let serve_client = |stream| serve_tools(stream, &tools, &directories, &agents);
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
            // A separate Node can attach to the same Core terminal by name.
            write_json(&mut peer, &json!({"type":"attach","name":"pair"}))
                .await
                .unwrap();
            let external = receive(&mut peer, "snapshot").await;
            displayed(&mut peer, "shared-ready").await;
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
            write_json(&mut b, &json!({"type":"stop","name":"pair"}))
                .await
                .unwrap();
            receive(&mut b, "stopped").await;
            receive(&mut peer, "detached").await;
        };
        let exercise = async {
            tokio::select! {
                result = presence::observe_tools(&agents, &tools, |_| {}) => panic!("monitor exited: {result:?}"),
                result = serve_tools(peer_stream, &tools, &directories, &peer_host) =>
                    panic!("independent stream exited: {result:?}"),
                result = serve_client(server_b) => panic!("second stream exited: {result:?}"),
                _ = async {
                    tokio::join!(async {
                        let result = serve_client(server_a).await;
                        // Dropping the viewer can interrupt either a status write or the input read.
                        assert!(matches!(result.unwrap_err().kind(), io::ErrorKind::UnexpectedEof | io::ErrorKind::BrokenPipe));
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
    async fn previous_interactive_history_survives_upgrade_and_core_restart() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path();
        let tools = Tools {
            dir: PathBuf::from(env!("OKOU_AGENT_TOOLS")),
            shell: Arc::new(ShellEnv {
                program: "/bin/sh".into(),
                vars: Some(std::collections::HashMap::from([
                    ("HOME".into(), home.display().to_string()),
                    ("PATH".into(), format!("{}:/bin:/usr/bin", home.display())),
                    ("HC_SESSION".into(), "upgrade".into()),
                    (
                        "KANTUTANI_HOME".into(),
                        home.join("old").display().to_string(),
                    ),
                ])),
            }),
        };
        executable(
            &home.join("claude"),
            r#"#!/bin/sh
echo "resumed $*"
exec cat
"#,
        );
        let directories = crate::directories::DirectoryBrowser::new(home.to_owned());
        let events = Events::default();
        let id = Uuid::new_v4();
        let exercise = async {
            let (mut client, server) = tokio::io::duplex(65536);
            let verify = async {
                let list = json!({"type":"list"});
                write_json(&mut client, &list).await.unwrap();
                receive(&mut client, "agents").await;
                let status = tools
                    .core()
                    .args(["server", "status", "--json"])
                    .output()
                    .unwrap();
                let info: Value = serde_json::from_slice(&status.stdout).unwrap();
                for (name, core) in [
                    ("saved", info["core"]["id"].as_str().unwrap()),
                    ("foreign", "other-core"),
                ] {
                    let path = home.join("old").join(name);
                    fs::create_dir_all(&path).unwrap();
                    let record = json!({"name":name,"core_id":core,"native_id":id,
                        "launch":{"interactive":true,"cwd":home,"agent":"claude","binary":"/previous/path/claude"}});
                    fs::write(path.join("session.json"), record.to_string()).unwrap();
                }
                for first in [true, false] {
                    write_json(&mut client, &list).await.unwrap();
                    let catalog = receive(&mut client, "agents").await;
                    assert_eq!(
                        catalog["sessions"],
                        json!([{"name":"saved","agent":"claude","cwd":home,"resumable":true,"state":"ended"}])
                    );
                    write_json(&mut client, &json!({"type":"resume","name":"saved"}))
                        .await
                        .unwrap();
                    receive(&mut client, "snapshot").await;
                    displayed(&mut client, &format!("resumed --resume {id}")).await;
                    write_json(&mut client, &json!({"type":"stop","name":"saved"}))
                        .await
                        .unwrap();
                    receive(&mut client, "stopped").await;
                    receive(&mut client, "agents").await;
                    if first {
                        fs::rename(home.join("old"), home.join("archived")).unwrap();
                        assert!(
                            tools
                                .core()
                                .args(["server", "stop"])
                                .output()
                                .unwrap()
                                .status
                                .success()
                        );
                    }
                }
            };
            tokio::select! {
                result = serve_tools(server, &tools, &directories, &events) => panic!("stream exited: {result:?}"),
                () = verify => {}
            }
        };
        let result = timeout(Duration::from_secs(15), exercise).await;
        tools.core().args(["server", "stop"]).output().unwrap();
        result.unwrap();
    }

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
                "XDG_STATE_HOME".into(),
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
                        json!({"type":"attach","name":"demo"})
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
                    result = serve_tools(server, &tools, &directories, &agents)=>panic!("stream exited: {result:?}"),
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
