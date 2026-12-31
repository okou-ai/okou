//! A catalog subscriber cannot start, attach to or write to a terminal.
//! Presence and authorized viewers share one local Core event listener.
use super::{Change, Entry, Monitor, Tools, pairing::Browser};
use crate::node::{agent_tools, context::NodeContext, v3_presence::Client};
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    io,
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};
use tokio::sync::broadcast;
use tokio_tungstenite::{
    connect_async,
    tungstenite::{Message, client::IntoClientRequest},
};
use uuid::Uuid;

#[derive(Deserialize)]
struct Grant {
    url: String,
    key: String,
}
#[derive(Deserialize)]
struct Packet {
    from: Uuid,
    #[serde(rename = "box")]
    payload: Option<String>,
}

// Subscribe before sampling so the first session is discoverable even when
// no browser is connected. Never forward the list or individual activity.
pub(crate) fn observe(
    node: Arc<NodeContext>,
    publish: impl Fn(bool) + Send + Sync + 'static,
) -> tokio_util::task::AbortOnDropHandle<()> {
    tokio_util::task::AbortOnDropHandle::new(tokio::spawn(async move {
        let Some(dir) = agent_tools::tools() else {
            return;
        };
        let tools = Tools {
            dir,
            shell: node.shell_env().await,
        };
        let notify = |value| {
            node.agent_sessions.send_if_modified(|current| {
                let changed = *current != value;
                *current = value;
                changed
            });
            publish(value);
        };
        if let Err(error) = observe_tools(&node.terminals.agents, &tools, notify).await {
            tracing::warn!(%error, "Agent session discovery stopped");
            notify(false);
        }
    }))
}

pub(super) async fn observe_tools(
    agents: &super::Agents,
    tools: &Tools,
    publish: impl Fn(bool),
) -> io::Result<()> {
    let monitor = agents.subscribe(tools)?;
    let mut changes = monitor
        .changes
        .upgrade()
        .ok_or(io::ErrorKind::BrokenPipe)?
        .subscribe();
    let any_live = |rows: &[Entry]| rows.iter().any(|row| row.state != "ended");
    let mut present = None;
    let mut sample = tools.sessions().await.map(|rows| any_live(&rows));
    loop {
        match sample {
            Ok(next) if present != Some(next) => {
                present = Some(next);
                publish(next);
            }
            Ok(_) => {}
            // A failed local list is not evidence that every session ended.
            // Keep the listener and sample again on the next structural event.
            Err(error) => tracing::warn!(%error, "Cannot read local Agent sessions"),
        }
        sample = loop {
            match changes.recv().await {
                Ok(change) => match change.as_ref() {
                    Change::Status { .. } => continue,
                    Change::Reload(shared) => {
                        break shared
                            .get_or_try_init(|| tools.sessions())
                            .await
                            .map(|rows| any_live(rows));
                    }
                },
                Err(broadcast::error::RecvError::Lagged(_)) => {
                    changes = changes.resubscribe();
                    break tools.sessions().await.map(|rows| any_live(&rows));
                }
                Err(broadcast::error::RecvError::Closed) => {
                    return Err(io::ErrorKind::BrokenPipe.into());
                }
            }
        };
    }
}

pub(crate) fn start(
    node: Arc<NodeContext>,
    client: Arc<Client>,
) -> tokio_util::task::AbortOnDropHandle<()> {
    tokio_util::task::AbortOnDropHandle::new(tokio::spawn(run(node, client)))
}
async fn run(node: Arc<NodeContext>, client: Arc<Client>) {
    let mut sessions = node.agent_sessions.subscribe();
    let mut presence = client.presence();
    while presence.wait_for(|active| *active).await.is_ok() {
        if !*sessions.borrow_and_update() {
            if sessions.changed().await.is_err() {
                return;
            }
            continue;
        }
        tokio::select! {
            ()=node.shutdown.cancelled()=>return,
            changed=sessions.changed()=>if changed.is_err(){return},
            changed=presence.changed()=>if changed.is_err(){return},
            ()=connected(&node,&client)=>{
                // Wait for a fresh presence grant before reopening after a refusal.
                tokio::select! {
                    _=sessions.changed()=>{},
                    _=presence.changed()=>{},
                }
            },
        }
    }
}

async fn connected(node: &NodeContext, client: &Client) {
    let Some(host) = node.node_id().and_then(|s| Uuid::parse_str(&s).ok()) else {
        return;
    };
    let Some(dir) = agent_tools::tools() else {
        return;
    };
    let tools = Tools {
        dir,
        shell: node.shell_env().await,
    };
    let mut seen = BTreeMap::new();
    let mut retry = Duration::from_secs(1);
    loop {
        let Some(mut auth) = client.request("agent-catalog").await else {
            return;
        };
        let Some(grant) = auth
            .get_mut("catalog")
            .and_then(|value| serde_json::from_value::<Grant>(value.take()).ok())
        else {
            return;
        };
        let stop = node.session_token();
        tokio::select! {
            ()=stop.cancelled()=>return,
            result=listen(node,&tools,host,grant,&mut seen)=>{
                match result {
                    Ok(())=>retry=Duration::from_secs(1),
                    Err(error) if matches!(error.kind(), io::ErrorKind::UnexpectedEof | io::ErrorKind::Other | io::ErrorKind::BrokenPipe | io::ErrorKind::ConnectionReset)=>{
                        tracing::warn!("Agent directory disconnected");
                        tokio::time::sleep(retry).await;
                        retry=(retry*2).min(Duration::from_secs(30));
                    }
                    Err(_)=>return,
                }
            }
        }
    }
}

struct Directory {
    _monitor: Arc<Monitor>,
    changes: broadcast::Receiver<Arc<Change>>,
    rows: Vec<Entry>,
    epoch: Uuid,
    revision: u64,
}
impl Directory {
    async fn open(node: &NodeContext, tools: &Tools) -> io::Result<Self> {
        let monitor = node.terminals.agents.subscribe(tools)?;
        let changes = monitor
            .changes
            .upgrade()
            .ok_or(io::ErrorKind::BrokenPipe)?
            .subscribe();
        let rows = tools.sessions().await?;
        Ok(Self {
            _monitor: monitor,
            changes,
            rows,
            epoch: Uuid::new_v4(),
            revision: 1,
        })
    }

    async fn change(&mut self, tools: &Tools, event: Event) -> io::Result<Option<Value>> {
        match event {
            Ok(event) => match event.as_ref() {
                Change::Status { address, state } => {
                    let Some(row) = self
                        .rows
                        .iter_mut()
                        .find(|s| s.address.as_ref() == Some(address))
                    else {
                        return Ok(None);
                    };
                    if row.state == *state || row.state == "ended" {
                        return Ok(None);
                    }
                    let id = tools.instance(row)?;
                    row.state.clone_from(state);
                    self.revision += 1;
                    return Ok(Some(json!({"kind":"status","instanceId":id,"state":state})));
                }
                Change::Reload(shared) => {
                    self.rows = shared.get_or_try_init(|| tools.sessions()).await?.clone()
                }
            },
            Err(broadcast::error::RecvError::Lagged(_)) => {
                self.changes = self.changes.resubscribe();
                self.rows = tools.sessions().await?;
            }
            Err(broadcast::error::RecvError::Closed) => {
                return Err(io::ErrorKind::BrokenPipe.into());
            }
        }
        self.revision += 1;
        self.snapshot(tools).map(Some)
    }

    fn snapshot(&self, tools: &Tools) -> io::Result<Value> {
        let rows = self
            .rows
            .iter()
            .filter(|s| s.state != "ended")
            .map(|s| {
                let folder = s
                    .cwd
                    .as_str()
                    .and_then(|p| Path::new(p).file_name())
                    .and_then(|s| s.to_str())
                    .unwrap_or_default();
                Ok(
                    json!({"instanceId":tools.instance(s)?,"name":s.name,"agent":s.agent,
              "folderLabel":folder,"state":s.state}),
                )
            })
            .collect::<io::Result<Vec<_>>>()?;
        Ok(json!({"kind":"snapshot","sessions":rows}))
    }
}

impl Tools {
    // Use the same private store and environment as the pinned kantutani
    // executable. The helper verifies terminal ownership in its list call.
    pub(super) fn store(&self, name: &str) -> io::Result<PathBuf> {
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
    pub(super) async fn target(&self, name: &str) -> io::Result<(Uuid, String)> {
        let row = self
            .sessions()
            .await?
            .into_iter()
            .find(|r| r.state != "ended" && r.name == name)
            .ok_or(io::ErrorKind::NotFound)?;
        let instance = self.instance(&row)?;
        let address = row
            .address
            .filter(|a| {
                a.strip_prefix('t')
                    .is_some_and(|s| s.parse::<u64>().is_ok())
            })
            .ok_or(io::ErrorKind::InvalidData)?;
        Ok((instance, address))
    }
}

type Event = Result<Arc<Change>, broadcast::error::RecvError>;
// Only race a cancellation-safe receive. Once removed from the native
// event queue, a structural refresh must complete even during a join.
async fn wait_change(source: &mut Option<Directory>) -> Event {
    match source {
        Some(dir) => dir.changes.recv().await,
        None => std::future::pending().await,
    }
}

// A service restart can close the relay while device presence stays online.
// Only transient closes use the existing backoff. In particular, a replaced
// host (1000) must never reconnect and evict its successor.
fn relay_closed(code: Option<u16>) -> io::Result<()> {
    match code {
        Some(4001) => Ok(()),
        None | Some(1001 | 1011..=1014) => Err(io::ErrorKind::ConnectionReset.into()),
        _ => Err(io::ErrorKind::ConnectionAborted.into()),
    }
}

async fn listen(
    node: &NodeContext,
    tools: &Tools,
    host: Uuid,
    grant: Grant,
    seen: &mut BTreeMap<Uuid, u64>,
) -> io::Result<()> {
    let mut request = grant.url.into_client_request().map_err(io::Error::other)?;
    if request.uri().scheme_str() != Some("wss") {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    request.headers_mut().insert(
        "Sec-WebSocket-Protocol",
        grant.key.parse().map_err(io::Error::other)?,
    );
    let (mut ws, _) = connect_async(request).await.map_err(io::Error::other)?;
    let mut viewers = BTreeMap::<Uuid, Arc<Browser>>::new();
    let mut source = None;
    let mut health = tokio::time::interval(Duration::from_secs(30));
    health.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    health.tick().await;
    loop {
        let (target, update) = tokio::select! {
            input=ws.next()=>{
                let msg=input.ok_or(io::ErrorKind::UnexpectedEof)?.map_err(io::Error::other)?;
                if let Message::Close(close)=msg{
                    return relay_closed(close.map(|frame| u16::from(frame.code)));
                }
                let Message::Text(text)=msg else{continue};
                let packet:Packet=serde_json::from_str(&text)?;
                let Some(payload)=packet.payload else{
                    viewers.remove(&packet.from);
                    if viewers.is_empty(){source=None}
                    continue
                };
                let now=node.now_unix();
                let Some(peer)=Browser::authenticate(host,&payload,now) else{continue};
                seen.retain(|_,until|*until>now);
                if seen.contains_key(&peer.challenge)||seen.len()>=1024{continue}
                seen.insert(peer.challenge,now+181);
                let peer=Arc::new(peer);
                let dir=match &mut source{
                    None=>source.insert(Directory::open(node,tools).await?),
                    Some(dir)=>dir,
                };
                let mut readers=node.terminals.agents.readers.lock().await;
                readers.retain(|_,r|r.strong_count()>0);
                readers.insert(peer.permit,Arc::downgrade(&peer));
                viewers.insert(packet.from,peer);
                (Some(packet.from),dir.snapshot(tools)?)
            },
            event=wait_change(&mut source)=>{
                let Some(dir)=source.as_mut() else{continue};
                let Some(change)=dir.change(tools,event).await? else{continue};
                (None,change)
            },
            _=health.tick()=> (None,json!({"kind":"health"}))
        };
        viewers.retain(|_, v| v.active(host));
        if viewers.is_empty() {
            source = None;
            continue;
        }
        let Some(directory) = &source else { continue };
        let bytes = serde_json::to_vec(&update)?;
        if bytes.len() > 8 * 1024 * 1024 {
            return Err(io::ErrorKind::InvalidData.into());
        }
        for (to, peer) in &viewers {
            if target.is_some_and(|id| id != *to) {
                continue;
            }
            for (index, chunk) in bytes.chunks(30_000).enumerate() {
                use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
                let body = json!({"challenge":peer.challenge,"endpoint":node.endpoint_id(),"permit":peer.permit,
                    "epoch":directory.epoch,"revision":directory.revision,"index":index,"total":bytes.len().div_ceil(30_000),
                    "data":URL_SAFE_NO_PAD.encode(chunk)});
                let sealed = peer.seal(host, &serde_json::to_vec(&body)?)?;
                ws.send(Message::Text(
                    json!({"to":to,"box":sealed}).to_string().into(),
                ))
                .await
                .map_err(io::Error::other)?;
            }
        }
    }
}
