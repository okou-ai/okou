//! Persistent PTYs belong to this node, never to a transport or a chat.
//! The screen, subscription point and input owner change under one lock.
pub(super) mod agent;

use super::frame::{read_json, write_json};
use super::process_group::{DropPolicy, ManagedProcessGroup, ProcessSignal, SessionSetup};
use crate::directories::DirectoryBrowser;
use base64::{Engine, engine::general_purpose::STANDARD};
use nix::{
    fcntl::{FcntlArg, FdFlag, OFlag, fcntl},
    pty::{Winsize, openpty},
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{
    collections::BTreeMap,
    fs::File,
    io::{self, Read, Write},
    num::NonZeroU16,
    os::fd::AsRawFd,
    path::PathBuf,
    process::Stdio,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncWrite, unix::AsyncFd},
    sync::{broadcast, mpsc, watch},
};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

const MAX_SESSIONS: usize = 16;
const MAX_PENDING_INPUTS: usize = 64;
const EXIT_DRAIN_TIMEOUT: Duration = Duration::from_millis(200);
const KILL_GRACE: Duration = Duration::from_millis(200);

pub(super) struct Hub {
    agents: agent::Agents,
    sessions: Arc<Mutex<BTreeMap<Uuid, Session>>>,
    changes: watch::Sender<()>,
    updates: Arc<super::context::UpdateWindow>,
    directories: Arc<DirectoryBrowser>,
}

#[cfg(test)]
impl Default for Hub {
    fn default() -> Self {
        let home = std::env::var_os("HOME")
            .map(PathBuf::from)
            .unwrap_or_else(|| PathBuf::from("/"));
        Self::new(Default::default(), Arc::new(DirectoryBrowser::new(home)))
    }
}

struct Session {
    master: Arc<AsyncFd<File>>,
    state: Arc<Mutex<Screen>>,
    input: mpsc::Sender<(Uuid, Vec<u8>)>,
    stop: CancellationToken,
}
impl Drop for Session {
    fn drop(&mut self) {
        self.stop.cancel();
    }
}

// Keep the shell's OSC title with the PTY even when there are no viewers.
// vt100 already handles control sequences split across reads.
struct Title {
    text: String,
    changes: watch::Sender<()>,
}
impl vt100::Callbacks for Title {
    fn set_window_title(&mut self, _: &mut vt100::Screen, title: &[u8]) {
        let text: String = String::from_utf8_lossy(title)
            .chars()
            .filter(|c| !c.is_control())
            .take(96)
            .collect();
        if self.text != text {
            self.text = text;
            self.changes.send_replace(());
        }
    }
}

struct Screen {
    parser: vt100::Parser<Title>,
    controller: Uuid,
    events: broadcast::Sender<Event>,
}

#[derive(Clone)]
enum Event {
    Output { bytes: Arc<[u8]>, alternate: bool },
    Size(u16, u16),
    Control(Uuid),
}

#[derive(Serialize)]
#[serde(tag = "type", rename = "list")]
struct SessionList {
    ids: Vec<Uuid>,
    #[serde(skip_serializing_if = "BTreeMap::is_empty")]
    titles: BTreeMap<Uuid, String>,
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum Request {
    List,
    Create {
        cwd: Option<PathBuf>,
    },
    Attach {
        id: Uuid,
    },
    End {
        id: Uuid,
    },
    Take {
        id: Uuid,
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

// Use the installed Ghostty startup files, never modify the user's dotfiles.
// Other shells and programs can still set their own OSC 0/2 titles.
fn configure_titles(cmd: &mut std::process::Command, shell: &std::path::Path) {
    let resources = std::env::var_os("GHOSTTY_RESOURCES_DIR")
        .map(std::path::PathBuf::from)
        .into_iter()
        .chain([
            "/Applications/Ghostty.app/Contents/Resources/ghostty".into(),
            "/usr/share/ghostty".into(),
            "/usr/local/share/ghostty".into(),
            "/opt/homebrew/share/ghostty".into(),
        ])
        .filter(|path| path.is_absolute())
        .map(|path| path.join("shell-integration"));
    for dir in resources {
        match shell.file_name().and_then(|s| s.to_str()) {
            Some("zsh")
                if dir.join("zsh/.zshenv").is_file()
                    && dir.join("zsh/ghostty-integration").is_file() =>
            {
                if let Some(original) = std::env::var_os("ZDOTDIR") {
                    cmd.env("GHOSTTY_ZSH_ZDOTDIR", original);
                }
                cmd.env("ZDOTDIR", dir.join("zsh"));
            }
            Some("bash")
                if !(cfg!(target_os = "macos") && shell == std::path::Path::new("/bin/bash"))
                    && dir.join("bash/ghostty.bash").is_file() =>
            {
                if let Some(original) = std::env::var_os("ENV") {
                    cmd.env("GHOSTTY_BASH_ENV", original);
                }
                cmd.arg("--posix")
                    .env("ENV", dir.join("bash/ghostty.bash"))
                    .env("GHOSTTY_BASH_INJECT", "1");
            }
            _ => continue,
        }
        cmd.env("GHOSTTY_SHELL_FEATURES", "title");
        break;
    }
}

fn dimensions(cols: NonZeroU16, rows: NonZeroU16) -> Winsize {
    Winsize {
        ws_col: cols.get(),
        ws_row: rows.get(),
        ws_xpixel: 0,
        ws_ypixel: 0,
    }
}

fn spawn_pty(
    mut cmd: std::process::Command,
    cols: NonZeroU16,
    rows: NonZeroU16,
) -> io::Result<(Arc<AsyncFd<File>>, ManagedProcessGroup)> {
    let pair = openpty(Some(&dimensions(cols, rows)), None)?;
    for fd in [&pair.master, &pair.slave] {
        fcntl(fd, FcntlArg::F_SETFD(FdFlag::FD_CLOEXEC))?;
    }
    fcntl(&pair.master, FcntlArg::F_SETFL(OFlag::O_NONBLOCK))?;
    // SAFETY: AsyncFd exclusively owns this File and its stable descriptor.
    let master = Arc::new(unsafe { AsyncFd::register(File::from(pair.master))? });
    let slave = File::from(pair.slave);
    cmd.env("TERM", "xterm-256color")
        .stdin(Stdio::from(slave.try_clone()?))
        .stdout(Stdio::from(slave.try_clone()?))
        .stderr(Stdio::from(slave));
    let group = ManagedProcessGroup::spawn(
        cmd,
        SessionSetup::ControllingTerminal,
        DropPolicy::KillGroup,
    )?;
    Ok((master, group))
}

fn resize_pty(master: &AsyncFd<File>, cols: NonZeroU16, rows: NonZeroU16) -> io::Result<()> {
    // SAFETY: master stays open and dimensions lives through the ioctl.
    if unsafe {
        libc::ioctl(
            master.get_ref().as_raw_fd(),
            libc::TIOCSWINSZ,
            &dimensions(cols, rows),
        )
    } < 0
    {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

impl Session {
    fn start(id: Uuid, controller: Uuid, cwd: Option<PathBuf>, hub: &Hub) -> io::Result<Self> {
        let activity = hub
            .updates
            .enter()
            .ok_or(io::ErrorKind::ConnectionAborted)?;
        let sessions = Arc::downgrade(&hub.sessions);
        let changes = hub.changes.clone();
        let shell = super::shell::terminal_shell();
        let mut cmd = std::process::Command::new(&shell);
        configure_titles(&mut cmd, &shell);
        cmd.args(["-l", "-i"]).env("SHELL", &shell);
        if let Some(path) = cwd {
            let resolved = match path.to_str() {
                Some(raw) if raw == "~" || raw.starts_with("~/") => hub
                    .directories
                    .resolve_path(raw)
                    .ok_or(io::ErrorKind::InvalidInput)?,
                _ => path,
            };
            if !resolved.is_absolute() {
                return Err(io::ErrorKind::InvalidInput.into());
            }
            cmd.current_dir(resolved);
        } else if let Some(home) = std::env::var_os("HOME") {
            cmd.current_dir(home);
        }
        let (session, _task) = Self::spawn(
            cmd,
            controller,
            changes.clone(),
            Some(activity),
            move || {
                if let Some(sessions) = sessions.upgrade()
                    && sessions
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .remove(&id)
                        .is_some()
                {
                    changes.send_replace(());
                }
            },
        )?;
        Ok(session)
    }

    fn spawn(
        cmd: std::process::Command,
        controller: Uuid,
        changes: watch::Sender<()>,
        activity: Option<super::context::Activity>,
        on_exit: impl FnOnce() + Send + 'static,
    ) -> io::Result<(Self, tokio::task::JoinHandle<()>)> {
        let cols = vt100::Parser::DEFAULT_COLS;
        let rows = vt100::Parser::DEFAULT_ROWS;
        let (master, mut group) = spawn_pty(cmd, cols, rows)?;
        let state = Arc::new(Mutex::new(Screen {
            parser: vt100::Parser::new_with_callbacks(
                rows,
                cols,
                0,
                Title {
                    text: String::new(),
                    changes,
                },
            ),
            controller,
            events: broadcast::channel(128).0,
        }));
        let (input, input_rx) = mpsc::channel(MAX_PENDING_INPUTS);
        let stop = CancellationToken::new();
        let session = Self {
            master: master.clone(),
            state: state.clone(),
            input,
            stop: stop.clone(),
        };
        let task = tokio::spawn(async move {
            let _activity = activity;
            let exited = {
                let reader = read_pty(master.clone(), state.clone());
                let writer = write_pty(master, state, input_rx);
                let wait = group.wait();
                tokio::pin!(reader);
                tokio::pin!(writer);
                tokio::pin!(wait);
                let mut writing = true;
                loop {
                    tokio::select! {
                        _ = stop.cancelled() => break false,
                        _ = &mut wait => {
                            let _ = tokio::time::timeout(EXIT_DRAIN_TIMEOUT, &mut reader).await;
                            break true;
                        }
                        _ = &mut reader => break false,
                        _ = &mut writer, if writing => writing = false,
                    }
                }
            };
            on_exit();
            stop.cancel();
            if !exited {
                let _ = group.terminate_with(ProcessSignal::Hup, KILL_GRACE).await;
            }
        });
        Ok((session, task))
    }

    fn snapshot(&self, id: Uuid, viewer: Uuid) -> (View, Vec<u8>, u16, u16, bool) {
        let screen = self.screen();
        let (rows, cols) = screen.parser.screen().size();
        (
            View {
                id,
                needs_primary: screen.parser.screen().alternate_screen(),
                events: screen.events.subscribe(),
                stop: self.stop.clone(),
            },
            screen.parser.screen().state_formatted().into_bytes(),
            cols.get(),
            rows.get(),
            screen.controller == viewer,
        )
    }

    fn screen(&self) -> std::sync::MutexGuard<'_, Screen> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn resize(&self, viewer: Uuid, cols: u16, rows: u16) {
        let mut screen = self.screen();
        if screen.controller != viewer {
            return;
        }
        let (Some(cols), Some(rows)) = (
            NonZeroU16::new(cols.clamp(2, 400)),
            NonZeroU16::new(rows.clamp(2, 160)),
        ) else {
            return;
        };
        if resize_pty(&self.master, cols, rows).is_err() {
            return;
        }
        screen.parser.set_size(rows, cols);
        let _ = screen.events.send(Event::Size(cols.get(), rows.get()));
    }
}

async fn read_pty(master: Arc<AsyncFd<File>>, state: Arc<Mutex<Screen>>) -> io::Result<()> {
    let mut buffer = [0; 8192];
    loop {
        let mut ready = master.readable().await?;
        let mut screen = state.lock().unwrap_or_else(|e| e.into_inner());
        let Ok(result) = ready.try_io(|fd| fd.get_ref().read(&mut buffer)) else {
            continue;
        };
        let n = result?;
        if n == 0 {
            return Ok(());
        }
        let data = buffer.get(..n).ok_or(io::ErrorKind::InvalidData)?;
        screen.parser.process(data);
        let _ = screen.events.send(Event::Output {
            bytes: data.into(),
            alternate: screen.parser.screen().alternate_screen(),
        });
    }
}

async fn write_pty(
    master: Arc<AsyncFd<File>>,
    state: Arc<Mutex<Screen>>,
    mut input: mpsc::Receiver<(Uuid, Vec<u8>)>,
) {
    while let Some((viewer, bytes)) = input.recv().await {
        let mut data = bytes.as_slice();
        while !data.is_empty() {
            let Ok(mut ready) = master.writable().await else {
                return;
            };
            let screen = state.lock().unwrap_or_else(|e| e.into_inner());
            if screen.controller != viewer {
                break;
            }
            if let Ok(result) = ready.try_io(|fd| fd.get_ref().write(data)) {
                match result {
                    Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
                    Ok(0) | Err(_) => return,
                    Ok(n) => data = data.get(n..).unwrap_or_default(),
                }
            }
        }
    }
}

struct View {
    id: Uuid,
    // A snapshot only contains the visible grid. A viewer joining inside a
    // full-screen application has no primary grid to restore on exit.
    needs_primary: bool,
    events: broadcast::Receiver<Event>,
    stop: CancellationToken,
}

enum SessionTarget {
    New(Option<PathBuf>),
    Existing(Uuid),
}

impl Hub {
    pub(super) fn new(
        updates: Arc<super::context::UpdateWindow>,
        directories: Arc<DirectoryBrowser>,
    ) -> Self {
        Self {
            agents: agent::Agents::default(),
            sessions: Default::default(),
            changes: watch::channel(()).0,
            updates,
            directories,
        }
    }

    pub fn clear(&self) {
        let mut sessions = self.sessions();
        if !sessions.is_empty() {
            sessions.clear();
            self.changes.send_replace(());
        }
    }

    fn list(&self) -> SessionList {
        let sessions = self.sessions();
        let ids = sessions.keys().copied().collect();
        let mut titles = BTreeMap::new();
        for (id, session) in sessions.iter() {
            let screen = session.screen();
            let title = &screen.parser.callbacks().text;
            if !title.is_empty() {
                titles.insert(*id, title.clone());
            }
        }
        SessionList { ids, titles }
    }
    fn sessions(&self) -> std::sync::MutexGuard<'_, BTreeMap<Uuid, Session>> {
        let mut sessions = self.sessions.lock().unwrap_or_else(|e| e.into_inner());
        sessions.retain(|_, s| !s.stop.is_cancelled());
        sessions
    }
    fn attach(
        &self,
        target: SessionTarget,
        viewer: Uuid,
    ) -> io::Result<(View, Vec<u8>, u16, u16, bool)> {
        let mut sessions = self.sessions();
        let id = match target {
            SessionTarget::Existing(id) => id,
            SessionTarget::New(cwd) => {
                if sessions.len() >= MAX_SESSIONS {
                    return Err(io::ErrorKind::StorageFull.into());
                }
                let id = Uuid::new_v4();
                sessions.insert(id, Session::start(id, viewer, cwd, self)?);
                self.changes.send_replace(());
                id
            }
        };
        let session = sessions.get(&id).ok_or(io::ErrorKind::NotFound)?;
        Ok(session.snapshot(id, viewer))
    }
    fn input(&self, id: Uuid, viewer: Uuid, data: Vec<u8>) -> bool {
        if let Some(session) = self.sessions().get(&id)
            && session.screen().controller == viewer
        {
            return session.input.try_send((viewer, data)).is_ok();
        }
        false
    }
}

async fn output(out: &mut (impl AsyncWrite + Unpin), data: &[u8]) -> io::Result<()> {
    for chunk in data.chunks(16384) {
        write_json(out, &json!({"type":"output","data":STANDARD.encode(chunk)})).await?;
    }
    Ok(())
}

async fn send_snapshot(
    out: &mut (impl AsyncWrite + Unpin),
    hub: &Hub,
    target: SessionTarget,
    viewer: Uuid,
) -> io::Result<Option<View>> {
    let Ok((next, bytes, cols, rows, control)) = hub.attach(target, viewer) else {
        return Ok(None);
    };
    write_json(
        out,
        &json!({"type":"snapshot","id":next.id,"cols":cols,"rows":rows}),
    )
    .await?;
    output(out, &bytes).await?;
    write_json(out, &json!({"type":"control","control":control})).await?;
    Ok(Some(next))
}

async fn next_event(view: &mut Option<View>) -> Option<Event> {
    let Some(view) = view else {
        return std::future::pending().await;
    };
    view.next().await
}

impl View {
    async fn next(&mut self) -> Option<Event> {
        tokio::select! {
            biased;
            event = self.events.recv() => event.ok(),
            _ = self.stop.cancelled() => None,
        }
    }
}

pub(super) async fn serve(io: impl AsyncRead + AsyncWrite + Unpin, hub: &Hub) -> io::Result<()> {
    let viewer = Uuid::new_v4();
    let (mut reader, mut out) = tokio::io::split(io);
    let mut view: Option<View> = None;
    let mut changes = hub.changes.subscribe();
    let mut watching = false;
    loop {
        // Keep a partial request alive while output is flowing.
        let request = read_json::<Request>(&mut reader);
        tokio::pin!(request);
        let action = loop {
            tokio::select! {
                request=&mut request=>break request?,
                Ok(()) = changes.changed(), if watching => {
                    write_json(&mut out, &hub.list()).await?;
                }
                event=next_event(&mut view)=>match event{
                    Some(Event::Output { bytes, alternate }) => {
                        // Replace just this subscription at the snapshot boundary.
                        // Already-buffered output up to that point is in the new grid.
                        if !alternate
                            && let Some(current) = &view
                            && current.needs_primary
                            && let Some(next) = send_snapshot(
                                &mut out, hub, SessionTarget::Existing(current.id), viewer,
                            ).await?
                        {
                            view = Some(next);
                        } else {
                            output(&mut out, &bytes).await?;
                        }
                    },
                    Some(Event::Size(cols,rows))=>write_json(&mut out,&json!({"type":"size","cols":cols,"rows":rows})).await?,
                    Some(Event::Control(owner))=>write_json(&mut out,&json!({"type":"control","control":owner==viewer})).await?,
                    None=>{view=None;write_json(&mut out,&json!({"type":"detached"})).await?;}
                }
            }
        };
        let attached = view.as_ref().map(|v| v.id);
        let target = match action {
            Request::List => {
                // Mark before taking the snapshot. Changes during a slow write
                // coalesce into one subsequent snapshot, including on first use.
                watching = true;
                changes.borrow_and_update();
                write_json(&mut out, &hub.list()).await?;
                continue;
            }
            Request::Create { cwd } => SessionTarget::New(cwd),
            Request::Attach { id } => SessionTarget::Existing(id),
            Request::End { id } => {
                if hub.sessions().remove(&id).is_some() {
                    hub.changes.send_replace(());
                }
                write_json(&mut out, &json!({"type":"ended","id":id})).await?;
                continue;
            }
            Request::Take { id } if attached == Some(id) => {
                if let Some(session) = hub.sessions().get(&id) {
                    let mut screen = session.screen();
                    screen.controller = viewer;
                    let _ = screen.events.send(Event::Control(viewer));
                }
                continue;
            }
            Request::Input { id, data, ack } if attached == Some(id) => {
                let accepted = hub.input(id, viewer, data.into_bytes());
                if ack {
                    write_json(&mut out, &json!({"type":"inputQueued","accepted":accepted}))
                        .await?;
                }
                continue;
            }
            Request::Resize { id, cols, rows } if attached == Some(id) => {
                if let Some(session) = hub.sessions().get(&id) {
                    session.resize(viewer, cols, rows);
                }
                continue;
            }
            _ => continue,
        };
        if let Some(next) = send_snapshot(&mut out, hub, target, viewer).await? {
            view = Some(next);
        } else {
            write_json(&mut out, &json!({"type":"unavailable"})).await?;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    // Reproduce what the viewer can display from its snapshot and the live stream.
    async fn read_watching_screen(
        client: &mut tokio::io::DuplexStream,
        screen: &mut vt100::Parser,
        id: Uuid,
        marker: &str,
    ) {
        let mut replaying = false;
        loop {
            let message: Value = read_json(client).await.unwrap();
            match message["type"].as_str() {
                Some("snapshot") => {
                    assert_eq!(message["id"], json!(id));
                    *screen = vt100::Parser::default();
                    replaying = true;
                }
                Some("output") => {
                    screen.process(&STANDARD.decode(message["data"].as_str().unwrap()).unwrap());
                }
                Some("control") => {
                    assert_eq!(message["control"], false);
                    replaying = false;
                }
                _ => panic!("unexpected terminal event: {message}"),
            }
            if !replaying && screen.screen().contents().contains(marker) {
                return;
            }
        }
    }

    #[tokio::test]
    async fn joining_a_full_screen_program_restores_the_shell_on_exit() {
        let hub = Hub::default();
        let (server, mut client) = tokio::io::duplex(65536);
        let request = async {
            let owner = Uuid::new_v4();
            let (mut original, ..) = hub.attach(SessionTarget::New(None), owner).unwrap();
            let id = original.id;
            // The literal markers never appear in the command echoed by the PTY.
            let script = concat!(
                "printf '\\033[2J\\033[Hshell-%s\\r\\n' before; ",
                "printf '\\033[?1049h\\033[2J\\033[Heditor-%s' active; read -r line; ",
                "printf '\\033[?1049lshell-%s\\r\\n' after; read -r line\n",
            );
            hub.input(id, owner, script.as_bytes().to_vec());
            let mut first = vt100::Parser::default();
            while !first.screen().contents().contains("editor-active") {
                if let Event::Output { bytes, .. } = original.events.recv().await.unwrap() {
                    first.process(&bytes);
                }
            }
            write_json(&mut client, &json!({"type":"attach","id":id}))
                .await
                .unwrap();
            let mut joined = vt100::Parser::default();
            read_watching_screen(&mut client, &mut joined, id, "editor-active").await;
            assert!(!joined.screen().contents().contains("shell-before"));

            hub.input(id, owner, b"\n".to_vec());
            read_watching_screen(&mut client, &mut joined, id, "shell-after").await;
            let contents = joined.screen().contents();
            assert!(contents.contains("shell-before"), "{contents:?}");
            assert!(!contents.contains("editor-active"), "{contents:?}");
        };
        tokio::select! {
            result = serve(server, &hub) => panic!("unexpected disconnect: {result:?}"),
            result = tokio::time::timeout(Duration::from_secs(5), request) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn reattached_snapshot_keeps_the_clamped_terminal_dimensions() {
        let hub = Hub::default();
        let (server, mut client) = tokio::io::duplex(65536);
        let request = async {
            write_json(&mut client, &json!({"type":"create"}))
                .await
                .unwrap();
            let initial: Value = read_json(&mut client).await.unwrap();
            assert_eq!(initial["cols"], 80);
            assert_eq!(initial["rows"], 24);
            let id = &initial["id"];
            write_json(
                &mut client,
                &json!({"type":"resize","id":id,"cols":500,"rows":0}),
            )
            .await
            .unwrap();
            write_json(&mut client, &json!({"type":"attach","id":id}))
                .await
                .unwrap();
            loop {
                let message: Value = read_json(&mut client).await.unwrap();
                if message["type"] == "snapshot" {
                    assert_eq!(message["cols"], 400);
                    assert_eq!(message["rows"], 2);
                    break;
                }
            }
        };
        tokio::select! {
            result = serve(server, &hub) => panic!("unexpected disconnect: {result:?}"),
            result = tokio::time::timeout(Duration::from_secs(5), request) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn create_starts_the_shell_in_the_literal_project_directory() {
        let folder = tempfile::Builder::new()
            .prefix("project $HOME ")
            .tempdir()
            .unwrap();
        let cwd = folder.path().canonicalize().unwrap();
        let hub = Hub::default();
        let (server, mut client) = tokio::io::duplex(65536);
        let request = async {
            write_json(&mut client, &json!({"type":"create", "cwd":cwd}))
                .await
                .unwrap();
            let snapshot: Value = read_json(&mut client).await.unwrap();
            assert_eq!(snapshot["type"], "snapshot");
            write_json(
                &mut client,
                &json!({
                    "type":"input", "id":snapshot["id"],
                    "data":"printf 'cwd=%s\\n' \"$(pwd -P)\"; exit\n",
                }),
            )
            .await
            .unwrap();
            let mut output = Vec::new();
            loop {
                let message: Value = read_json(&mut client).await.unwrap();
                match message["type"].as_str() {
                    Some("output") => {
                        output.extend(STANDARD.decode(message["data"].as_str().unwrap()).unwrap())
                    }
                    Some("detached") => break,
                    _ => {}
                }
            }
            let output = String::from_utf8_lossy(&output);
            assert!(
                output.contains(&format!("cwd={}", cwd.display())),
                "{output:?}"
            );
        };
        tokio::select! {
            result = serve(server, &hub) => panic!("unexpected disconnect: {result:?}"),
            result = tokio::time::timeout(Duration::from_secs(5), request) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn create_expands_tilde_project_directory() {
        let home = tempfile::tempdir().unwrap();
        let project = home.path().join("Code/project");
        std::fs::create_dir_all(&project).unwrap();
        let expected = project.canonicalize().unwrap();
        let hub = Hub::new(
            Default::default(),
            Arc::new(DirectoryBrowser::new(home.path().to_path_buf())),
        );
        let (server, mut client) = tokio::io::duplex(65536);
        let request = async {
            write_json(
                &mut client,
                &json!({"type":"create", "cwd":"~/Code/project"}),
            )
            .await
            .unwrap();
            let snapshot: Value = read_json(&mut client).await.unwrap();
            assert_eq!(snapshot["type"], "snapshot");
            write_json(
                &mut client,
                &json!({
                    "type":"input", "id":snapshot["id"],
                    "data":"printf 'cwd=%s\\n' \"$(pwd -P)\"; exit\n",
                }),
            )
            .await
            .unwrap();
            let mut output = Vec::new();
            loop {
                let message: Value = read_json(&mut client).await.unwrap();
                match message["type"].as_str() {
                    Some("output") => {
                        output.extend(STANDARD.decode(message["data"].as_str().unwrap()).unwrap())
                    }
                    Some("detached") => break,
                    _ => {}
                }
            }
            let output = String::from_utf8_lossy(&output);
            assert!(
                output.contains(&format!("cwd={}", expected.display())),
                "{output:?}"
            );
        };
        tokio::select! {
            result = serve(server, &hub) => panic!("unexpected disconnect: {result:?}"),
            result = tokio::time::timeout(Duration::from_secs(5), request) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn list_includes_an_unattached_shells_latest_title() {
        let hub = Hub::default();
        let viewer = Uuid::new_v4();
        let (mut view, ..) = hub.attach(SessionTarget::New(None), viewer).unwrap();
        let id = view.id.to_string();
        // Keep the command active so a prompt hook cannot replace the title.
        hub.input(
            view.id,
            viewer,
            b"printf '\\033]0;old\\007\\033]2;worker\\007'; read -r line\n".to_vec(),
        );
        tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                view.events.recv().await.unwrap();
                let sessions = hub.sessions();
                let screen = sessions.get(&view.id).unwrap().screen();
                if screen.parser.callbacks().text == "worker" {
                    break;
                }
            }
        })
        .await
        .expect("the shell should set its title");
        drop(view);
        let (server, mut client) = tokio::io::duplex(65536);
        let request = async {
            write_json(&mut client, &json!({"type":"list"}))
                .await
                .unwrap();
            let list: Value = read_json(&mut client).await.unwrap();
            assert_eq!(
                list,
                json!({"type":"list","ids":[id],"titles":{&id:"worker"}})
            );
            write_json(&mut client, &json!({"type":"end", "id":id}))
                .await
                .unwrap();
            let ended: Value = read_json(&mut client).await.unwrap();
            assert_eq!(ended, json!({"type":"ended", "id":id}));
            let empty: Value = read_json(&mut client).await.unwrap();
            assert_eq!(empty, json!({"type":"list","ids":[]}));
        };
        tokio::select! {
            result = serve(server, &hub) => panic!("unexpected disconnect: {result:?}"),
            () = request => {}
        }
    }

    #[tokio::test]
    async fn a_watcher_sees_a_detached_shell_change_title_and_exit_before_update() {
        let hub = Hub::default();
        let (server, mut client) = tokio::io::duplex(65536);
        let request = async {
            write_json(&mut client, &json!({"type":"list"}))
                .await
                .unwrap();
            let initial: Value = read_json(&mut client).await.unwrap();
            assert_eq!(initial, json!({"type":"list","ids":[]}));

            let viewer = Uuid::new_v4();
            let (view, ..) = hub.attach(SessionTarget::New(None), viewer).unwrap();
            let id = view.id;
            drop(view);
            let list: Value = read_json(&mut client).await.unwrap();
            assert_eq!(list["ids"], json!([id]));
            hub.updates.prepare();
            let reconnected = hub
                .updates
                .enter()
                .expect("can reattach during an update wait");
            hub.input(
                id,
                viewer,
                b"printf '\\033]2;running\\007'; read -r line; exit\n".to_vec(),
            );
            loop {
                let list: Value = read_json(&mut client).await.unwrap();
                if list["titles"][id.to_string()] == "running" {
                    break;
                }
            }
            drop(reconnected);
            hub.input(id, viewer, b"done\n".to_vec());
            loop {
                let list: Value = read_json(&mut client).await.unwrap();
                if list["ids"] == json!([]) {
                    break;
                }
            }
            hub.updates.ready.notified().await;
            assert!(hub.updates.enter().is_none());
        };
        tokio::select! {
            result = serve(server, &hub) => panic!("unexpected disconnect: {result:?}"),
            result = tokio::time::timeout(Duration::from_secs(5), request) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn interact_flushes_final_output_cleans_hub_and_survives_concurrent_exit() {
        let hub = Arc::new(Hub::default());
        let (server_io, mut client_io) = tokio::io::duplex(65536);
        let hub_task = hub.clone();
        let server = tokio::spawn(async move { serve(server_io, &hub_task).await });

        // 1. Final output before shell exit must be delivered before `detached`,
        //    and the dead session must be eagerly removed from Hub.
        write_json(&mut client_io, &json!({"type": "create"}))
            .await
            .unwrap();
        let snapshot: Value = read_json(&mut client_io).await.unwrap();
        assert_eq!(snapshot["type"], "snapshot");
        let id = snapshot["id"].as_str().unwrap().to_string();
        loop {
            let msg: Value = read_json(&mut client_io).await.unwrap();
            if msg["type"] == "control" {
                assert_eq!(msg["control"], true);
                break;
            }
        }

        write_json(
            &mut client_io,
            &json!({
                "type": "input",
                "id": id,
                "data": "printf 'FINAL_MARKER_OK\\n'; exit\n",
            }),
        )
        .await
        .unwrap();

        let mut collected = Vec::new();
        tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                let msg: Value = read_json(&mut client_io).await.unwrap();
                match msg["type"].as_str() {
                    Some("output") => {
                        let chunk = STANDARD.decode(msg["data"].as_str().unwrap()).unwrap();
                        collected.extend_from_slice(&chunk);
                    }
                    Some("detached") => break,
                    _ => {}
                }
            }
        })
        .await
        .expect("terminal should detach after shell exit");
        let text = String::from_utf8_lossy(&collected);
        assert!(
            text.contains("FINAL_MARKER_OK"),
            "final output was dropped on shell exit: {text:?}"
        );
        // Dead session was eagerly removed from Hub without needing a viewer poll.
        assert!(hub.sessions.lock().unwrap().is_empty());

        // 2. Concurrent input/resize while a PTY exits must not kill the viewer connection.
        write_json(&mut client_io, &json!({"type": "create"}))
            .await
            .unwrap();
        let snapshot: Value = read_json(&mut client_io).await.unwrap();
        assert_eq!(snapshot["type"], "snapshot");
        let id2 = snapshot["id"].as_str().unwrap().to_string();
        loop {
            let msg: Value = read_json(&mut client_io).await.unwrap();
            if msg["type"] == "control" {
                break;
            }
        }
        write_json(
            &mut client_io,
            &json!({"type": "input", "id": id2, "data": "exit\n"}),
        )
        .await
        .unwrap();
        for _ in 0..5 {
            write_json(
                &mut client_io,
                &json!({"type": "input", "id": id2, "data": "x"}),
            )
            .await
            .unwrap();
            write_json(
                &mut client_io,
                &json!({"type": "resize", "id": id2, "cols": 100, "rows": 30}),
            )
            .await
            .unwrap();
        }
        tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                let msg: Value = read_json(&mut client_io).await.unwrap();
                if msg["type"] == "detached" {
                    break;
                }
            }
        })
        .await
        .expect("viewer should stay connected and receive detached");

        write_json(&mut client_io, &json!({"type": "list"}))
            .await
            .unwrap();
        let list: Value = read_json(&mut client_io).await.unwrap();
        assert_eq!(list, json!({"type": "list", "ids": []}));

        drop(client_io);
        let _ = server.await;
    }

    #[tokio::test]
    async fn large_input_to_non_reading_command_does_not_block_output_or_control() {
        let hub = Arc::new(Hub::default());
        let (server_io, mut client_io) = tokio::io::duplex(65536);
        let hub_task = hub.clone();
        let server = tokio::spawn(async move { serve(server_io, &hub_task).await });

        write_json(&mut client_io, &json!({"type": "create"}))
            .await
            .unwrap();
        let snapshot: Value = read_json(&mut client_io).await.unwrap();
        assert_eq!(snapshot["type"], "snapshot");
        let id = snapshot["id"].as_str().unwrap().to_string();
        loop {
            let msg: Value = read_json(&mut client_io).await.unwrap();
            if msg["type"] == "control" {
                break;
            }
        }

        // Start a foreground command that produces output while ignoring stdin.
        // Disable canonical mode (`-icanon`) so Linux n_tty cannot silently
        // discard overflow bytes instead of exerting EAGAIN backpressure, and
        // split each marker literal so PTY echo cannot satisfy checks early.
        write_json(
            &mut client_io,
            &json!({
                "type": "input",
                "id": id,
                "data": "sh -c 'stty -echo -icanon; printf \"%s_%s\\n\" READY BLOCK; sleep 0.2; printf \"%s_%s\\n\" LIVE WHILE_BLOCKED; sleep 30'\n",
            }),
        )
        .await
        .unwrap();

        let mut collected = Vec::new();
        tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                let msg: Value = read_json(&mut client_io).await.unwrap();
                if msg["type"] == "output" {
                    let chunk = STANDARD.decode(msg["data"].as_str().unwrap()).unwrap();
                    collected.extend_from_slice(&chunk);
                    if String::from_utf8_lossy(&collected).contains("READY_BLOCK") {
                        break;
                    }
                }
            }
        })
        .await
        .expect("foreground command should start");

        // A non-controller viewer must not be able to fill the input queue.
        let non_controller = Uuid::new_v4();
        let session_id = Uuid::parse_str(&id).unwrap();
        for _ in 0..(MAX_PENDING_INPUTS + 8) {
            hub.input(session_id, non_controller, b"noise".to_vec());
        }
        assert_eq!(
            hub.sessions().get(&session_id).unwrap().input.capacity(),
            MAX_PENDING_INPUTS
        );

        // Saturate the kernel PTY input buffer across multiple 8 KiB chunks
        // (matching the browser client) so write_pty genuinely blocks on
        // EAGAIN on both macOS (~1 KiB) and Linux (~14 KiB) while leaving
        // remaining chunks queued in `session.input`.
        let chunk = "x\n".repeat(4096);
        for _ in 0..4 {
            write_json(
                &mut client_io,
                &json!({
                    "type": "input",
                    "id": id,
                    "data": chunk,
                }),
            )
            .await
            .unwrap();
        }
        write_json(&mut client_io, &json!({"type": "list"}))
            .await
            .unwrap();

        let mut saw_list = false;
        let mut saw_live = false;
        tokio::time::timeout(Duration::from_secs(5), async {
            while !saw_list || !saw_live {
                let msg: Value = read_json(&mut client_io).await.unwrap();
                match msg["type"].as_str() {
                    Some("list") => {
                        assert_eq!(msg["ids"][0], id);
                        saw_list = true;
                    }
                    Some("output") => {
                        let chunk = STANDARD.decode(msg["data"].as_str().unwrap()).unwrap();
                        collected.extend_from_slice(&chunk);
                        if String::from_utf8_lossy(&collected).contains("LIVE_WHILE_BLOCKED") {
                            saw_live = true;
                        }
                    }
                    _ => {}
                }
            }
        })
        .await
        .expect("saturated PTY input must not stall list or output");

        assert!(
            hub.sessions().get(&session_id).unwrap().input.capacity() < MAX_PENDING_INPUTS,
            "saturated PTY input should backpressure into the pending queue"
        );

        // Ending the session must also complete immediately.
        write_json(&mut client_io, &json!({"type": "end", "id": id}))
            .await
            .unwrap();
        tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                let msg: Value = read_json(&mut client_io).await.unwrap();
                if msg["type"] == "ended" {
                    assert_eq!(msg["id"], id);
                    break;
                }
            }
        })
        .await
        .expect("end request should complete promptly");

        drop(client_io);
        let _ = server.await;
    }
}
