//! A signed Agent stream owns only a transient viewer PTY. Herdr owns the
//! long-lived PTY. Dropping the stream must release the kantutani input lease.
use super::{KILL_GRACE, output, read_json, resize_pty, spawn_pty, write_json};
use crate::node::{
    agent_tools,
    context::NodeContext,
    process_group::{DropPolicy, ManagedProcessGroup, ProcessSignal, SessionSetup},
    shell::ShellEnv,
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    fs::File,
    io::{self, Read, Write},
    num::NonZeroU16,
    path::PathBuf,
    process::{Command, Stdio},
    sync::Arc,
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, Interest, unix::AsyncFd},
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

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum Request {
    List,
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
    fn command(&self, action: &str) -> Command {
        let mut cmd = Command::new(self.dir.join("kantutani"));
        if let Some(vars) = &self.shell.vars {
            cmd.envs(vars);
        }
        cmd.env("KANTUTANI_HC", self.dir.join("herdr-core"))
            .arg(action);
        cmd
    }

    async fn list(&self) -> io::Result<Value> {
        let installed = run(self.command("agents")).await?;
        let agents: Vec<_> = rows(&installed)?
            .iter()
            .filter(|agent| agent["executable"].is_string())
            .map(|agent| &agent["agent"])
            .collect();
        let list = run(self.command("list")).await?;
        let sessions: Vec<_> = rows(&list)?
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
                json!({"name":s["name"], "agent":s["agent"], "cwd":s["cwd"],
                   "state":state, "resumable":s["native_id"].is_string()})
            })
            .collect();
        Ok(json!({"type":"agents","agents":agents,"sessions":sessions}))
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

struct Viewer {
    id: Uuid,
    master: Arc<AsyncFd<File>>,
    group: ManagedProcessGroup,
}

impl Viewer {
    async fn write(&self, mut bytes: &[u8]) -> io::Result<()> {
        while !bytes.is_empty() {
            let n = self
                .master
                .async_io(Interest::WRITABLE, |mut fd| fd.write(bytes))
                .await?;
            if n == 0 {
                return Err(io::ErrorKind::WriteZero.into());
            }
            bytes = bytes.get(n..).ok_or(io::ErrorKind::InvalidData)?;
        }
        Ok(())
    }
}

async fn read(viewer: &Option<Viewer>, buf: &mut [u8]) -> io::Result<usize> {
    let Some(viewer) = viewer else {
        return std::future::pending().await;
    };
    match viewer
        .master
        .async_io(Interest::READABLE, |mut fd| fd.read(buf))
        .await
    {
        Err(err) if err.raw_os_error() == Some(libc::EIO) => Ok(0),
        result => result,
    }
}

async fn detach(viewer: &mut Option<Viewer>) -> io::Result<()> {
    if let Some(mut previous) = viewer.take() {
        previous
            .group
            .terminate_with(ProcessSignal::Hup, KILL_GRACE)
            .await?;
    }
    Ok(())
}

async fn change_session(
    tools: &Tools,
    directories: &crate::directories::DirectoryBrowser,
    request: Request,
) -> io::Result<Option<String>> {
    let (name, action) = match request {
        Request::Start { name, agent, cwd } => {
            let dir = directories
                .resolve_path(&cwd)
                .ok_or(io::ErrorKind::InvalidInput)?;
            let mut cmd = tools.command("start");
            cmd.arg(agent.program()).arg("--cwd").arg(dir).arg("--name");
            (name, Some(cmd))
        }
        Request::Resume { name } => {
            let mut cmd = tools.command("resume");
            cmd.arg("--");
            (name, Some(cmd))
        }
        Request::Attach { name } => (name, None),
        Request::Stop { name } => {
            let mut cmd = tools.command("stop");
            cmd.arg("--").arg(name);
            run(cmd).await?;
            return Ok(None);
        }
        _ => return Err(io::ErrorKind::InvalidInput.into()),
    };
    if let Some(mut cmd) = action {
        cmd.arg(&name);
        run(cmd).await?;
    }
    Ok(Some(name))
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
    serve_tools(io, tools, &ctx.directories).await
}

async fn serve_tools(
    io: impl AsyncRead + AsyncWrite + Unpin,
    tools: Tools,
    directories: &crate::directories::DirectoryBrowser,
) -> io::Result<()> {
    let (mut reader, mut out) = tokio::io::split(io);
    let mut viewer: Option<Viewer> = None;
    let mut buffer = [0; 8192];
    loop {
        // Keep a partially received frame alive while forwarding native output.
        let request = read_json::<Request>(&mut reader);
        tokio::pin!(request);
        let action = loop {
            tokio::select! {
                request = &mut request => break request?,
                n = read(&viewer, &mut buffer) => match n? {
                    0 => {
                        detach(&mut viewer).await?;
                        write_json(&mut out, &json!({"type":"detached"})).await?;
                    }
                    count => output(&mut out, buffer.get(..count).ok_or(io::ErrorKind::InvalidData)?).await?,
                },
            }
        };
        match action {
            Request::Input { id, data } => {
                if let Some(current) = &viewer
                    && current.id == id
                {
                    timeout(Duration::from_secs(5), current.write(data.as_bytes())).await??;
                }
            }
            Request::Resize { id, cols, rows } => {
                if let Some(current) = &viewer
                    && current.id == id
                    && let (Some(cols), Some(rows)) = (
                        NonZeroU16::new(cols.clamp(2, 400)),
                        NonZeroU16::new(rows.clamp(2, 160)),
                    )
                {
                    resize_pty(&current.master, cols, rows)?;
                    write_json(&mut out, &json!({"type":"size","cols":cols,"rows":rows})).await?;
                }
            }
            Request::List => write_json(&mut out, &tools.list().await?).await?,
            other => {
                detach(&mut viewer).await?;
                match change_session(&tools, directories, other).await {
                    Ok(Some(name)) => {
                        let mut cmd = tools.command("attach");
                        cmd.arg("--").arg(&name);
                        let cols = vt100::Parser::DEFAULT_COLS;
                        let rows = vt100::Parser::DEFAULT_ROWS;
                        let (master, group) = spawn_pty(cmd, cols, rows)?;
                        let id = Uuid::new_v4();
                        viewer = Some(Viewer { id, master, group });
                        write_json(
                            &mut out,
                            &json!({"type":"snapshot","name":name,"id":id,"cols":cols,"rows":rows}),
                        )
                        .await?;
                    }
                    Ok(None) => write_json(&mut out, &json!({"type":"stopped"})).await?,
                    Err(err) => {
                        tracing::warn!(%err, "Local agent operation unavailable");
                        write_json(&mut out, &json!({"type":"unavailable"})).await?;
                    }
                }
                write_json(&mut out, &tools.list().await?).await?;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::{Engine, engine::general_purpose::STANDARD};
    use std::{fs, os::unix::fs::PermissionsExt, path::Path};
    use tokio::io::DuplexStream;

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

    #[tokio::test]
    async fn switching_viewers_rejects_stale_keyboard_input() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        executable(
            &dir.join("kantutani"),
            r#"#!/bin/sh
case "$1" in
    agents) echo '[{"agent":"claude","executable":"/bin/claude"}]' ;;
    list) echo '[{"name":"one","agent":"claude","cwd":"/","state":"live","status":{"state":"blocked"}}]' ;;
    attach) stty -echo; echo "attached $3"; read -r line; echo "received $line"; read -r more ;;
    *) exit 1 ;;
esac"#,
        );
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
            let list = receive(&mut client, "agents").await;
            assert_eq!(list["sessions"][0]["state"], "blocked");
            let attach = json!({"type":"attach","name":"one"});
            write_json(&mut client, &attach).await.unwrap();
            let first = receive(&mut client, "snapshot").await;
            displayed(&mut client, "attached one").await;
            write_json(&mut client, &attach).await.unwrap();
            let next = receive(&mut client, "snapshot").await;
            displayed(&mut client, "attached one").await;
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
        };
        tokio::select! {
            result = serve_tools(server,tools,&directories) => panic!("stream exited: {result:?}"),
            result = timeout(Duration::from_secs(5),verify) => result.unwrap(),
        }
    }

    // Exercise both release binaries without a vendor login or a user's Core.
    #[cfg(bundled_agent_tools)]
    #[tokio::test]
    async fn packaged_agents_survive_a_stream_disconnect() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path();
        let dir = PathBuf::from(env!("OKOU_AGENT_TOOLS"));
        executable(
            &home.join("claude"),
            r#"#!/bin/sh
stty -echo
echo "agent-started"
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
                        json!({"type":"start","agent":"claude","name":"demo","cwd":"~"})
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
                        assert_eq!(list["sessions"][0]["state"], "ended");
                        write_json(&mut client, &json!({"type":"resume","name":"demo"}))
                            .await
                            .unwrap();
                        receive(&mut client, "snapshot").await;
                        displayed(&mut client, "agent-started").await;
                    }
                };
                tokio::select! {
                    result=serve_tools(server,tools,&directories)=>panic!("stream exited: {result:?}"),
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
