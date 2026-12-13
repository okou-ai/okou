//! Persistent PTYs belong to this node, never to a transport or a chat.
//! The screen, subscription point and input owner change under one lock.
use super::frame::{read_json, write_json};
use base64::{Engine, engine::general_purpose::STANDARD};
use nix::{
    fcntl::{FcntlArg, FdFlag, OFlag, fcntl},
    pty::{Winsize, openpty},
};
use serde::Deserialize;
use serde_json::json;
use std::{
    collections::BTreeMap,
    fs::File,
    io::{self, Read, Write},
    os::fd::AsRawFd,
    process::Stdio,
    sync::{Arc, Mutex},
};
use tokio::{
    io::{AsyncRead, AsyncWrite, unix::AsyncFd},
    process::Command,
    sync::broadcast,
};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

const MAX_SESSIONS: usize = 16;
#[derive(Default)]
pub(super) struct Hub(Mutex<BTreeMap<Uuid, Session>>);

struct Session {
    master: Arc<AsyncFd<File>>,
    state: Arc<Mutex<Screen>>,
    stop: CancellationToken,
}
impl Drop for Session {
    fn drop(&mut self) {
        self.stop.cancel();
    }
}

struct Screen {
    parser: vt100::Parser,
    controller: Uuid,
    events: broadcast::Sender<Event>,
}

#[derive(Clone)]
enum Event {
    Output(Arc<[u8]>),
    Size(u16, u16),
    Control(Uuid),
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum Request {
    List,
    Create,
    Attach { id: Uuid },
    End { id: Uuid },
    Take { id: Uuid },
    Input { id: Uuid, data: String },
    Resize { id: Uuid, cols: u16, rows: u16 },
}

fn dimensions(cols: u16, rows: u16) -> Winsize {
    Winsize {
        ws_col: cols,
        ws_row: rows,
        ws_xpixel: 0,
        ws_ypixel: 0,
    }
}

impl Session {
    fn start(controller: Uuid) -> io::Result<Self> {
        let pair = openpty(Some(&dimensions(80, 24)), None)?;
        for fd in [&pair.master, &pair.slave] {
            fcntl(fd, FcntlArg::F_SETFD(FdFlag::FD_CLOEXEC))?;
        }
        fcntl(&pair.master, FcntlArg::F_SETFL(OFlag::O_NONBLOCK))?;
        // SAFETY: AsyncFd exclusively owns this File and its stable descriptor.
        let master = Arc::new(unsafe { AsyncFd::register(File::from(pair.master))? });
        let slave = File::from(pair.slave);
        let mut cmd = Command::new(super::shell::user_shell());
        cmd.args(["-l", "-i"])
            .env("TERM", "xterm-256color")
            .stdin(Stdio::from(slave.try_clone()?))
            .stdout(Stdio::from(slave.try_clone()?))
            .stderr(Stdio::from(slave))
            .kill_on_drop(true);
        if let Some(home) = std::env::var_os("HOME") {
            cmd.current_dir(home);
        }
        // SAFETY: only session and terminal syscalls between fork and exec.
        // stdin has already been redirected to the slave by Command.
        unsafe {
            cmd.pre_exec(|| {
                if libc::setsid() < 0 || libc::ioctl(0, libc::TIOCSCTTY as _, 0) < 0 {
                    return Err(io::Error::last_os_error());
                }
                Ok(())
            });
        }
        let mut child = cmd.spawn()?;
        let state = Arc::new(Mutex::new(Screen {
            parser: vt100::Parser::new(24, 80, 0),
            controller,
            events: broadcast::channel(128).0,
        }));
        let stop = CancellationToken::new();
        let session = Self {
            master: master.clone(),
            state: state.clone(),
            stop: stop.clone(),
        };
        tokio::spawn(async move {
            tokio::select! {
                _=stop.cancelled()=>{},
                _=child.wait()=>{},
                _=read_pty(master,state)=>{},
            }
            stop.cancel();
            let _ = child.kill().await;
        });
        Ok(session)
    }

    fn screen(&self) -> std::sync::MutexGuard<'_, Screen> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn resize(&self, viewer: Uuid, cols: u16, rows: u16) -> io::Result<()> {
        let mut screen = self.screen();
        if screen.controller != viewer {
            return Ok(());
        }
        let cols = cols.clamp(2, 400);
        let rows = rows.clamp(2, 160);
        // SAFETY: master stays open and dimensions lives through the ioctl.
        if unsafe {
            libc::ioctl(
                self.master.get_ref().as_raw_fd(),
                libc::TIOCSWINSZ,
                &dimensions(cols, rows),
            )
        } < 0
        {
            return Err(io::Error::last_os_error());
        }
        screen.parser.screen_mut().set_size(rows, cols);
        let _ = screen.events.send(Event::Size(cols, rows));
        Ok(())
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
        let _ = screen.events.send(Event::Output(data.into()));
    }
}

struct View {
    id: Uuid,
    events: broadcast::Receiver<Event>,
    stop: CancellationToken,
}

impl Hub {
    pub fn clear(&self) {
        self.sessions().clear();
    }
    fn sessions(&self) -> std::sync::MutexGuard<'_, BTreeMap<Uuid, Session>> {
        let mut sessions = self.0.lock().unwrap_or_else(|e| e.into_inner());
        sessions.retain(|_, s| !s.stop.is_cancelled());
        sessions
    }
    fn attach(
        &self,
        requested: Option<Uuid>,
        viewer: Uuid,
    ) -> io::Result<(View, Vec<u8>, u16, u16, bool)> {
        let mut sessions = self.sessions();
        let id = if let Some(id) = requested {
            id
        } else {
            if sessions.len() >= MAX_SESSIONS {
                return Err(io::ErrorKind::StorageFull.into());
            }
            let id = Uuid::new_v4();
            sessions.insert(id, Session::start(viewer)?);
            id
        };
        let session = sessions.get(&id).ok_or(io::ErrorKind::NotFound)?;
        let screen = session.screen();
        let (rows, cols) = screen.parser.screen().size();
        Ok((
            View {
                id,
                events: screen.events.subscribe(),
                stop: session.stop.clone(),
            },
            screen.parser.screen().state_formatted(),
            cols,
            rows,
            screen.controller == viewer,
        ))
    }
    async fn input(&self, id: Uuid, viewer: Uuid, mut data: &[u8]) -> io::Result<()> {
        let Some((master, stop)) = self
            .sessions()
            .get(&id)
            .map(|s| (s.master.clone(), s.stop.clone()))
        else {
            return Ok(());
        };
        while !data.is_empty() {
            let mut ready =
                tokio::select! {_=stop.cancelled()=>return Ok(()),ready=master.writable()=>ready?};
            let sessions = self.sessions();
            let Some(session) = sessions.get(&id) else {
                return Ok(());
            };
            let screen = session.screen();
            if screen.controller != viewer {
                return Ok(());
            }
            if let Ok(result) = ready.try_io(|fd| fd.get_ref().write(data)) {
                let n = result?;
                if n == 0 {
                    return Err(io::ErrorKind::WriteZero.into());
                }
                data = data.get(n..).ok_or(io::ErrorKind::InvalidData)?;
            }
        }
        Ok(())
    }
}

async fn output(out: &mut (impl AsyncWrite + Unpin), data: &[u8]) -> io::Result<()> {
    for chunk in data.chunks(16384) {
        write_json(out, &json!({"type":"output","data":STANDARD.encode(chunk)})).await?;
    }
    Ok(())
}

async fn next_event(view: &mut Option<View>) -> Option<Event> {
    let Some(view) = view else {
        return std::future::pending().await;
    };
    tokio::select! {
        _=view.stop.cancelled()=>None,
        event=view.events.recv()=>event.ok(),
    }
}

async fn interact(io: tokio::io::DuplexStream, hub: &Hub) -> io::Result<()> {
    let viewer = Uuid::new_v4();
    let (mut reader, mut out) = tokio::io::split(io);
    let mut view: Option<View> = None;
    loop {
        // Keep a partial request alive while output is flowing.
        let request = read_json::<Request>(&mut reader);
        tokio::pin!(request);
        let action = loop {
            tokio::select! {
                request=&mut request=>break request?,
                event=next_event(&mut view)=>match event{
                    Some(Event::Output(bytes))=>output(&mut out,&bytes).await?,
                    Some(Event::Size(cols,rows))=>write_json(&mut out,&json!({"type":"size","cols":cols,"rows":rows})).await?,
                    Some(Event::Control(owner))=>write_json(&mut out,&json!({"type":"control","control":owner==viewer})).await?,
                    None=>{view=None;write_json(&mut out,&json!({"type":"detached"})).await?;}
                }
            }
        };
        let attached = view.as_ref().map(|v| v.id);
        match action {
            Request::List => {
                let ids: Vec<_> = hub.sessions().keys().copied().collect();
                write_json(&mut out, &json!({"type":"list","ids":ids})).await?;
            }
            Request::Create | Request::Attach { .. } => {
                let requested = if let Request::Attach { id } = action {
                    Some(id)
                } else {
                    None
                };
                let Ok((next, bytes, cols, rows, control)) = hub.attach(requested, viewer) else {
                    write_json(&mut out, &json!({"type":"unavailable"})).await?;
                    continue;
                };
                write_json(
                    &mut out,
                    &json!({"type":"snapshot","id":next.id,"cols":cols,"rows":rows}),
                )
                .await?;
                output(&mut out, &bytes).await?;
                write_json(&mut out, &json!({"type":"control","control":control})).await?;
                view = Some(next);
            }
            Request::End { id } => {
                hub.sessions().remove(&id);
                write_json(&mut out, &json!({"type":"ended","id":id})).await?;
            }
            Request::Take { id } if attached == Some(id) => {
                if let Some(session) = hub.sessions().get(&id) {
                    let mut screen = session.screen();
                    screen.controller = viewer;
                    let _ = screen.events.send(Event::Control(viewer));
                }
            }
            Request::Input { id, data } if attached == Some(id) => {
                hub.input(id, viewer, data.as_bytes()).await?
            }
            Request::Resize { id, cols, rows } if attached == Some(id) => {
                if let Some(session) = hub.sessions().get(&id) {
                    session.resize(viewer, cols, rows)?;
                }
            }
            _ => {}
        }
    }
}

pub(super) async fn serve(
    stream: impl AsyncRead + AsyncWrite + Unpin,
    secret: [u8; 32],
    hub: &Hub,
) -> io::Result<()> {
    let (link, io) = tokio::io::duplex(65536);
    tokio::select! {
        result=super::desktop::terminal_link(stream,secret,link)=>result,
        result=interact(io,hub)=>result,
    }
}
