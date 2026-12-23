//! One Native Messaging port per Chrome profile. A tunnel stream owns exactly
//! one binding. Neither the caller nor the extension can choose another stream's ID.
use std::collections::HashMap;
use std::io;
use std::os::unix::fs::{DirBuilderExt, FileTypeExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde::Deserialize;
use serde_json::{Value, json};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{UnixListener, UnixStream};
use tokio::sync::{mpsc, oneshot, watch};
use tokio::task::JoinSet;
use tokio::time::timeout;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use super::context::{NodeContext, NodeKind};
use super::frame::{read_json, write_json};

const PROTOCOL: u32 = 2;
const MAX_PROFILES: usize = 32;
const MAX_FRAME: usize = 1024 * 1024;
const RESPONSE_TIMEOUT: Duration = Duration::from_secs(25);

fn invalid() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "Invalid Chrome message")
}

fn socket_path(home: &Path, id: &str) -> io::Result<PathBuf> {
    if id.len() != 32 || !id.bytes().all(|c| matches!(c, b'a'..=b'p')) {
        return Err(invalid());
    }
    Ok(home.join(".okou").join("chrome").join(id))
}

#[cfg(any(target_os = "macos", test))]
fn connect_extension(home: &Path, origin: &str) -> io::Result<std::os::unix::net::UnixStream> {
    const BUNDLED: &str = "poamihhgpdaecnbkadnjdbnnbbcjbjbc";
    const STORE: &str = "bmognlenmkabmphpncckgpgihdapkief";
    const DEV: &str = "hhgdkphkgelbkkpkmhipademihjdgfcd";

    // Desktop owns one listener per build. Store installs use the production
    // listener and share its permission checks, profile limits and lifetime.
    let listener = match origin
        .strip_prefix("chrome-extension://")
        .and_then(|s| s.strip_suffix('/'))
    {
        Some(BUNDLED | STORE) => BUNDLED,
        Some(DEV) => DEV,
        _ => return Err(invalid()),
    };
    std::os::unix::net::UnixStream::connect(socket_path(home, listener)?)
}

/// Chrome starts the signed, bundled executable with the calling extension's
/// origin as argv[1]. This mode has no network listener and no account token.
#[cfg(target_os = "macos")]
pub fn relay(origin: &str) -> io::Result<()> {
    let mut peer = connect_extension(&crate::config::home_dir()?, origin)?;
    let mut writer = peer.try_clone()?;
    std::thread::spawn(move || {
        let _ = io::copy(&mut io::stdin().lock(), &mut writer);
        let _ = writer.shutdown(std::net::Shutdown::Both);
    });
    let stdout = io::stdout();
    let mut out = stdout.lock();
    let mut buf = [0_u8; 8192];
    loop {
        let n = io::Read::read(&mut peer, &mut buf)?;
        if n == 0 {
            break;
        }
        io::Write::write_all(&mut out, buf.get(..n).ok_or_else(invalid)?)?;
        io::Write::flush(&mut out)?;
    }
    Ok(())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Hello {
    profile_id: Uuid,
    name: String,
    version: String,
    protocol: u32,
}

struct Call {
    message: Value,
    reply: Option<oneshot::Sender<Value>>,
}

#[derive(Clone)]
struct Port {
    generation: Uuid,
    send: mpsc::Sender<Call>,
    stop: CancellationToken,
}

struct Profile {
    hello: Hello,
    port: Port,
    active: u32,
}

#[derive(Default)]
pub(super) struct Hub {
    profiles: Mutex<HashMap<Uuid, Profile>>,
    updated: watch::Sender<()>,
    enabled: std::sync::atomic::AtomicBool,
}

fn label(s: &str) -> String {
    s.chars()
        .filter(|c| !c.is_control())
        .take(40)
        .collect::<String>()
        .trim()
        .to_owned()
}

impl Hub {
    fn entries(&self) -> std::sync::MutexGuard<'_, HashMap<Uuid, Profile>> {
        self.profiles.lock().unwrap_or_else(|e| e.into_inner())
    }
    pub(super) fn changed(&self) -> watch::Receiver<()> {
        self.updated.subscribe()
    }
    pub(super) fn available(&self, ctx: &NodeContext) -> bool {
        ctx.kind == NodeKind::Desktop
            && *ctx.native_screen.borrow()
            && self.enabled.load(std::sync::atomic::Ordering::Acquire)
    }
    pub(super) fn profiles(&self) -> Vec<Value> {
        let mut rows: Vec<_> = self
            .entries()
            .values()
            .map(|p| {
                let display = label(&p.hello.name);
                let name = if display.is_empty() {
                    "Chrome"
                } else {
                    &display
                };
                json!({"profileId":p.hello.profile_id,"name":name,"version":label(&p.hello.version),
              "active":p.active, "compatible":p.hello.protocol==PROTOCOL})
            })
            .collect();
        rows.sort_by_key(|v| v["profileId"].to_string());
        rows
    }
    pub(super) fn manage(&self, id: Uuid, name: Option<String>) {
        if let Some(p) = self.entries().get(&id) {
            let message = match name {
                Some(name) => json!({"kind":"rename","name":label(&name)}),
                None => json!({"kind":"stop"}),
            };
            if p.port
                .send
                .try_send(Call {
                    message,
                    reply: None,
                })
                .is_err()
            {
                p.port.stop.cancel();
            }
        }
    }
    fn clear(&self) {
        if !self
            .enabled
            .swap(false, std::sync::atomic::Ordering::AcqRel)
        {
            return;
        }
        for (_, p) in self.entries().drain() {
            p.port.stop.cancel();
        }
        self.updated.send_replace(());
    }
}

#[derive(Default)]
pub(super) struct Host {
    task: Option<(String, tokio_util::task::AbortOnDropHandle<()>)>,
}
impl Host {
    pub(super) fn active_id(&self) -> Option<&str> {
        self.task
            .as_ref()
            .filter(|(_, task)| !task.is_finished())
            .map(|(id, _)| id.as_str())
    }
    pub(super) fn stop(&mut self, ctx: &NodeContext) {
        self.task = None;
        ctx.chrome.clear();
    }
    pub(super) fn configure(
        &mut self,
        ctx: &Arc<NodeContext>,
        home: &Path,
        extension: Option<String>,
    ) -> io::Result<()> {
        let result = self.apply(ctx, home, extension);
        // Acknowledge explicit Chrome requests even when the listener could not bind.
        ctx.chrome.updated.send_replace(());
        result
    }

    fn apply(
        &mut self,
        ctx: &Arc<NodeContext>,
        home: &Path,
        extension: Option<String>,
    ) -> io::Result<()> {
        let Some(id) = extension.filter(|_| {
            cfg!(target_os = "macos")
                && *ctx.native_screen.borrow()
                && ctx.kind == NodeKind::Desktop
        }) else {
            self.stop(ctx);
            return Ok(());
        };
        if self
            .task
            .as_ref()
            .is_some_and(|(current, task)| current == &id && !task.is_finished())
        {
            return Ok(());
        }
        self.stop(ctx);
        let path = socket_path(home, &id)?;
        let dir = path.parent().ok_or_else(invalid)?;
        std::fs::DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(dir)?;
        let meta = dir.symlink_metadata()?;
        if !meta.is_dir() || meta.permissions().mode() & 0o077 != 0 {
            return Err(invalid());
        }
        if let Ok(meta) = path.symlink_metadata() {
            if !meta.file_type().is_socket()
                || std::os::unix::net::UnixStream::connect(&path).is_ok()
            {
                return Err(io::ErrorKind::AddrInUse.into());
            }
            std::fs::remove_file(&path)?;
        }
        let listener = UnixListener::bind(path)?;
        ctx.chrome
            .enabled
            .store(true, std::sync::atomic::Ordering::Release);
        let owner = ctx.clone();
        let task = tokio::spawn(async move {
            let mut ports = JoinSet::new();
            loop {
                tokio::select! {
                    peer=listener.accept()=> {
                        let Ok((peer,_))=peer else{break};
                        if ports.len()<MAX_PROFILES {
                            ports.spawn(native_port(owner.clone(),peer));
                        }
                    }
                    Some(_)=ports.join_next()=>{}
                }
            }
        });
        self.task = Some((id, tokio_util::task::AbortOnDropHandle::new(task)));
        Ok(())
    }
}

// Native Messaging uses little endian lengths, Tunnel v3 uses network order.
async fn read_native(reader: &mut (impl AsyncRead + Unpin)) -> io::Result<Value> {
    let n = reader.read_u32_le().await? as usize;
    if n > MAX_FRAME {
        return Err(invalid());
    }
    let mut bytes = vec![0; n];
    reader.read_exact(&mut bytes).await?;
    Ok(serde_json::from_slice(&bytes)?)
}

async fn native_port(ctx: Arc<NodeContext>, socket: UnixStream) -> io::Result<()> {
    let (mut read, mut write) = socket.into_split();
    let hello: Hello =
        serde_json::from_value(timeout(Duration::from_secs(5), read_native(&mut read)).await??)?;
    let id = hello.profile_id;
    let generation = Uuid::new_v4();
    let stop = CancellationToken::new();
    let (send, mut calls) = mpsc::channel::<Call>(32);
    {
        let mut entries = ctx.chrome.entries();
        if !ctx.chrome.available(&ctx) || entries.len() >= MAX_PROFILES || entries.contains_key(&id)
        {
            return Err(invalid());
        }
        let port = Port {
            generation,
            send,
            stop: stop.clone(),
        };
        entries.insert(
            id,
            Profile {
                hello,
                port,
                active: 0,
            },
        );
    }
    ctx.chrome.updated.send_replace(());
    let pump = async {
        let mut pending = HashMap::<Uuid, oneshot::Sender<Value>>::new();
        loop {
            let incoming = read_native(&mut read);
            tokio::pin!(incoming);
            loop {
                tokio::select! {
                    result=&mut incoming=> {
                        let value=result?;
                        if value.get("kind").and_then(Value::as_str)==Some("status") {
                            if let Some(p)=ctx.chrome.entries().get_mut(&id).filter(|p|p.port.generation==generation) {
                                p.active=value.get("active").and_then(Value::as_u64).unwrap_or(0).min(1000) as u32;
                                if let Some(name)=value.get("name").and_then(Value::as_str){p.hello.name=label(name)}
                            }
                            ctx.chrome.updated.send_replace(());
                        } else {
                            let key:Uuid=serde_json::from_value(value.get("id").ok_or_else(invalid)?.clone())?;
                            if let Some(send)=pending.remove(&key) {
                                let _=send.send(value.get("body").ok_or_else(invalid)?.clone());
                            }
                        }
                        break;
                    }
                    Some(mut call)=calls.recv()=> {
                        pending.retain(|_,reply|!reply.is_closed());
                        if let Some(reply)=call.reply {
                            if reply.is_closed() || pending.len()>=64 {continue}
                            let key=Uuid::new_v4();
                            call.message.as_object_mut().ok_or_else(invalid)?.insert("id".into(),json!(key));
                            pending.insert(key,reply);
                        }
                        let bytes=serde_json::to_vec(&call.message)?;
                        if bytes.len()>MAX_FRAME {return Err(invalid())}
                        write.write_u32_le(bytes.len() as u32).await?;
                        write.write_all(&bytes).await?;
                    }
                }
            }
        }
    };
    let result: io::Result<()> = tokio::select! {r=pump=>r, _=stop.cancelled()=>Ok(())};
    stop.cancel();
    let mut entries = ctx.chrome.entries();
    if entries
        .get(&id)
        .is_some_and(|p| p.port.generation == generation)
    {
        entries.remove(&id);
    }
    ctx.chrome.updated.send_replace(());
    result
}

struct Binding {
    id: Uuid,
    port: Port,
}
impl Binding {
    async fn call(&self, message: Value) -> io::Result<Value> {
        let (tx, rx) = oneshot::channel();
        self.port
            .send
            .try_send(Call {
                message,
                reply: Some(tx),
            })
            .map_err(|_| invalid())?;
        timeout(RESPONSE_TIMEOUT, rx).await?.map_err(|_| invalid())
    }
}
impl Drop for Binding {
    fn drop(&mut self) {
        if self
            .port
            .send
            .try_send(Call {
                message: json!({"kind":"release","binding":self.id}),
                reply: None,
            })
            .is_err()
        {
            self.port.stop.cancel();
        }
    }
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase", deny_unknown_fields)]
enum Request {
    #[serde(rename_all = "camelCase")]
    Tabs { profile_id: Uuid },
    #[serde(rename_all = "camelCase")]
    Action {
        profile_id: Uuid,
        op: String,
        args: serde_json::Map<String, Value>,
    },
    #[serde(rename_all = "camelCase")]
    Bind {
        profile_id: Uuid,
        tab: Option<Uuid>,
        new_tab: bool,
        title: Option<String>,
    },
}

pub(super) async fn serve(
    ctx: &NodeContext,
    stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
    mut expiry: watch::Receiver<u64>,
    thread_id: Option<&str>,
    run: Option<Uuid>,
) -> io::Result<()> {
    let group = thread_id.and_then(|id| Uuid::parse_str(id).ok());
    let req: Request = timeout(Duration::from_secs(10), read_json(stream)).await??;
    let action = matches!(req, Request::Action { .. });
    let (profile, message) = match req {
        Request::Action {
            profile_id,
            op,
            args,
        } => {
            // Activity labels are caller-supplied. Only the signed run can own action state.
            let run = run.ok_or_else(invalid)?;
            (
                profile_id,
                json!({"kind":"action","op":op,"args":args,"run":run,"group":group}),
            )
        }
        Request::Tabs { profile_id } => (profile_id, json!({"kind":"tabs"})),
        Request::Bind {
            profile_id,
            tab,
            new_tab,
            title,
        } if new_tab == tab.is_none() && (new_tab || title.is_none()) => (
            profile_id,
            json!({"kind":"bind","tab":tab,"group":group,"run":run,"title":title.as_deref().map(label)}),
        ),
        _ => return Err(invalid()),
    };
    let port = ctx
        .chrome
        .entries()
        .get(&profile)
        .filter(|p| p.hello.protocol == PROTOCOL)
        .map(|p| p.port.clone());
    let Some(port) = port else {
        return write_json(stream, &json!({"error":"Profile offline or incompatible"})).await;
    };
    let binding = Binding {
        id: Uuid::new_v4(),
        port,
    };
    let current = expiry.clone();
    let work = async {
        let mut message = message;
        let mut first = true;
        let listing = message.get("kind").and_then(Value::as_str) == Some("tabs");
        loop {
            if !ctx.chrome.available(ctx) || ctx.now_unix() >= *current.borrow() {
                return Err(invalid());
            }
            message
                .as_object_mut()
                .ok_or_else(invalid)?
                .insert("binding".into(), json!(binding.id));
            let reply = binding.call(message).await?;
            if !ctx.chrome.available(ctx) || ctx.now_unix() >= *current.borrow() {
                return Err(invalid());
            }
            let done = action && reply.get("next").is_none();
            let bytes = serde_json::to_vec(&reply)?;
            if bytes.len() > MAX_FRAME {
                return Err(invalid());
            }
            stream.write_u32(bytes.len() as u32).await?;
            stream.write_all(&bytes).await?;
            stream.flush().await?;
            if done
                || listing
                || reply.get("closed").is_some()
                || first && reply.get("error").is_some()
            {
                return Ok(());
            }
            first = false;
            let cmd: Value = read_json(stream).await?;
            message = if action {
                // A continuation can only advance this operation. The worker owns the cursor.
                json!({"kind":"continue","chunk":cmd.get("chunk"),"offset":cmd.get("offset")})
            } else {
                json!({"kind":"cdp","method":cmd.get("method"),"params":cmd.get("params")})
            };
        }
    };
    let deadline = async {
        loop {
            let remaining = expiry.borrow_and_update().saturating_sub(ctx.now_unix());
            if remaining == 0
                || !matches!(
                    timeout(Duration::from_secs(remaining), expiry.changed()).await,
                    Ok(Ok(()))
                )
            {
                return;
            }
        }
    };
    tokio::select! {r=work=>r, _=deadline=>Ok(()), _=binding.port.stop.cancelled()=>Ok(())}
}

#[cfg(test)]
mod tests;
