//! Production Android embedded host actor. One Tokio task owns `embedded::Host`
//! so event polling, registration refreshes, relay reconfiguration, network
//! changes and shutdown never contend on a mutex across `.await`.

use std::{
    collections::HashMap,
    sync::{
        Arc, Mutex,
        atomic::{AtomicI64, Ordering},
    },
    time::Duration,
};

use okou_node::node::{
    embedded::{Event, Handlers, Host},
    iroh::{endpoint::IrohEndpointConfig, identity::IrohIdentity},
    ticket::{PublicKeyEntry, PublicKeySet, TicketKeys, parse_key_set},
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::{
    sync::{Mutex as AsyncMutex, mpsc, oneshot},
    task::JoinHandle,
};
use tokio_util::sync::CancellationToken;

use crate::transport::Result;

const COMMAND_CAPACITY: usize = 32;
const EVENT_CAPACITY: usize = 64;
const KEY_REQUEST_CAPACITY: usize = 8;
const DEFAULT_ONLINE_TIMEOUT_MS: u64 = 0;
const MAX_ONLINE_TIMEOUT_MS: u64 = 5_000;

/// Holds an ephemeral `iroh` identity between registration proof generation and
/// `HostHandle::start` so private key bytes never cross JNI.
pub struct HostIdentity {
    identity: IrohIdentity,
}

impl HostIdentity {
    pub fn create(installation_id: &str) -> Result<(Self, Vec<u8>)> {
        if installation_id.trim().is_empty() {
            return Err("Installation ID must not be empty".into());
        }
        let identity = IrohIdentity::ephemeral();
        let registration = identity.registration(installation_id);
        let bytes = serde_json::to_vec(&registration)?;
        Ok((Self { identity }, bytes))
    }

    pub fn into_inner(self) -> IrohIdentity {
        self.identity
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StartHostConfig {
    pub installation_id: String,
    pub node_id: String,
    pub channel: String,
    #[serde(default)]
    pub relay_urls: Vec<String>,
    pub relay_token: Option<String>,
    #[serde(default)]
    pub relay_only: bool,
    #[serde(default)]
    pub ticket_keys: Vec<PublicKeyEntry>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ConfigureRelaysConfig {
    #[serde(default)]
    relay_urls: Vec<String>,
    relay_token: Option<String>,
    #[serde(default = "default_online_timeout_ms")]
    online_timeout_ms: u64,
}

fn default_online_timeout_ms() -> u64 {
    DEFAULT_ONLINE_TIMEOUT_MS
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ConfigureRelaysReply {
    changed: bool,
}

#[derive(Serialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum HostEventWire {
    AddressChanged,
    RefreshCredentials,
    Ready,
    Offline,
    AccessChanged,
    ActiveSessions {
        count: usize,
    },
    RealtimeToken {
        #[serde(rename = "replyId")]
        reply_id: i64,
    },
    Access {
        #[serde(rename = "replyId")]
        reply_id: i64,
    },
    TicketKeys {
        #[serde(rename = "replyId")]
        reply_id: i64,
    },
}

enum PendingReply {
    Json(oneshot::Sender<Value>),
    TicketKeys(oneshot::Sender<PublicKeySet>),
}

enum HostCommand {
    Registration {
        installation_id: String,
        reply: oneshot::Sender<Result<Vec<u8>>>,
    },
    ConfigureRelays {
        urls: Vec<String>,
        token: Option<String>,
        online_timeout: Duration,
        reply: oneshot::Sender<Result<Vec<u8>>>,
    },
    NetworkChange,
}

pub struct HostHandle {
    commands: mpsc::Sender<HostCommand>,
    events: AsyncMutex<mpsc::Receiver<Vec<u8>>>,
    replies: Arc<Mutex<HashMap<i64, PendingReply>>>,
    stop: CancellationToken,
    actor: AsyncMutex<Option<JoinHandle<()>>>,
}

impl HostHandle {
    pub async fn start(
        identity: HostIdentity,
        raw_config: &[u8],
        handlers: Handlers,
    ) -> Result<(Self, Vec<u8>)> {
        let config: StartHostConfig = serde_json::from_slice(raw_config)?;
        if config.installation_id.trim().is_empty()
            || config.node_id.trim().is_empty()
            || config.channel.trim().is_empty()
        {
            return Err("Invalid host start configuration".into());
        }
        let endpoint_config = IrohEndpointConfig {
            relay_urls: config.relay_urls,
            relay_auth_token: config.relay_token.filter(|v| !v.is_empty()),
            relay_only: config.relay_only,
            accept_inbound: true,
            ..Default::default()
        };
        let initial_keys = parse_key_set(&PublicKeySet {
            keys: config.ticket_keys,
        });
        let (key_tx, key_rx) = mpsc::channel(KEY_REQUEST_CAPACITY);
        let keys = TicketKeys::from_fetcher(initial_keys, key_tx);
        let mut host = Host::start(
            identity.into_inner(),
            config.node_id,
            config.channel,
            keys,
            endpoint_config,
            handlers,
        )
        .await
        .map_err(|err| -> Box<dyn std::error::Error + Send + Sync> { err.into() })?;
        let initial_registration =
            serde_json::to_vec(&host.registration(&config.installation_id).await)?;
        let handle = Self::spawn(host, key_rx);
        Ok((handle, initial_registration))
    }

    pub(crate) fn spawn(host: Host, key_rx: mpsc::Receiver<oneshot::Sender<PublicKeySet>>) -> Self {
        let (cmd_tx, cmd_rx) = mpsc::channel(COMMAND_CAPACITY);
        let (event_tx, event_rx) = mpsc::channel(EVENT_CAPACITY);
        let replies: Arc<Mutex<HashMap<i64, PendingReply>>> = Arc::new(Mutex::default());
        let stop = CancellationToken::new();
        let actor_replies = replies.clone();
        let actor_stop = stop.clone();
        let actor = tokio::spawn(run_actor(
            host,
            cmd_rx,
            key_rx,
            event_tx,
            actor_replies,
            actor_stop,
        ));
        Self {
            commands: cmd_tx,
            events: AsyncMutex::new(event_rx),
            replies,
            stop,
            actor: AsyncMutex::new(Some(actor)),
        }
    }

    pub async fn registration(&self, installation_id: String) -> Result<Vec<u8>> {
        if installation_id.trim().is_empty() {
            return Err("Installation ID must not be empty".into());
        }
        let (tx, rx) = oneshot::channel();
        self.commands
            .send(HostCommand::Registration {
                installation_id,
                reply: tx,
            })
            .await
            .map_err(|_| "Host stopped")?;
        rx.await.map_err(|_| "Host stopped")?
    }

    pub async fn configure_relays(&self, raw_config: &[u8]) -> Result<Vec<u8>> {
        let config: ConfigureRelaysConfig = serde_json::from_slice(raw_config)?;
        let online_timeout =
            Duration::from_millis(config.online_timeout_ms.min(MAX_ONLINE_TIMEOUT_MS));
        let (tx, rx) = oneshot::channel();
        self.commands
            .send(HostCommand::ConfigureRelays {
                urls: config.relay_urls,
                token: config.relay_token.filter(|v| !v.is_empty()),
                online_timeout,
                reply: tx,
            })
            .await
            .map_err(|_| "Host stopped")?;
        rx.await.map_err(|_| "Host stopped")?
    }

    pub fn network_change(&self) {
        let _ = self.commands.try_send(HostCommand::NetworkChange);
    }

    /// Cancel-safe wait for the next JSON-encoded host event. Returns `None`
    /// once the host shuts down or its presence subscription terminates.
    pub async fn next_event(&self) -> Option<Vec<u8>> {
        self.events.lock().await.recv().await
    }

    /// Resolve a pending host request by `reply_id`. Passing `None` (or
    /// malformed JSON) drops the sender so the Rust waiter fails immediately.
    pub fn reply(&self, reply_id: i64, payload: Option<&[u8]>) {
        let pending = self
            .replies
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .remove(&reply_id);
        let (Some(pending), Some(bytes)) = (pending, payload) else {
            return;
        };
        match pending {
            PendingReply::Json(tx) => {
                if let Ok(value) = serde_json::from_slice::<Value>(bytes) {
                    let _ = tx.send(value);
                }
            }
            PendingReply::TicketKeys(tx) => {
                if let Ok(keys) = serde_json::from_slice::<PublicKeySet>(bytes) {
                    let _ = tx.send(keys);
                }
            }
        }
    }

    pub async fn shutdown(&self) {
        self.stop.cancel();
        clear_replies(&self.replies);
        let actor = self.actor.lock().await.take();
        if let Some(actor) = actor {
            let _ = actor.await;
        }
    }
}

fn clear_replies(replies: &Mutex<HashMap<i64, PendingReply>>) {
    replies.lock().unwrap_or_else(|p| p.into_inner()).clear();
}

fn stash_reply(replies: &Mutex<HashMap<i64, PendingReply>>, pending: PendingReply) -> i64 {
    static NEXT_REPLY_ID: AtomicI64 = AtomicI64::new(1);
    let id = NEXT_REPLY_ID.fetch_add(1, Ordering::Relaxed);
    replies
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .insert(id, pending);
    id
}

async fn emit_event(
    event_tx: &mpsc::Sender<Vec<u8>>,
    wire: &HostEventWire,
    stop: &CancellationToken,
) -> bool {
    let Ok(bytes) = serde_json::to_vec(wire) else {
        return false;
    };
    tokio::select! {
        biased;
        _ = stop.cancelled() => false,
        res = event_tx.send(bytes) => res.is_ok(),
    }
}

async fn run_actor(
    mut host: Host,
    mut cmd_rx: mpsc::Receiver<HostCommand>,
    mut key_rx: mpsc::Receiver<oneshot::Sender<PublicKeySet>>,
    event_tx: mpsc::Sender<Vec<u8>>,
    replies: Arc<Mutex<HashMap<i64, PendingReply>>>,
    stop: CancellationToken,
) {
    let mut keys_open = true;
    loop {
        tokio::select! {
            biased;
            _ = stop.cancelled() => break,
            cmd = cmd_rx.recv() => {
                let Some(cmd) = cmd else { break };
                match cmd {
                    HostCommand::Registration { installation_id, reply } => {
                        let reg = tokio::select! {
                            biased;
                            _ = stop.cancelled() => break,
                            reg = host.registration(&installation_id) => reg,
                        };
                        let result = serde_json::to_vec(&reg)
                            .map_err(|err| -> Box<dyn std::error::Error + Send + Sync> { err.into() });
                        let _ = reply.send(result);
                    }
                    HostCommand::ConfigureRelays { urls, token, online_timeout, reply } => {
                        let configured = tokio::select! {
                            biased;
                            _ = stop.cancelled() => break,
                            res = host.configure_relays(&urls, token, online_timeout) => res,
                        };
                        let result = match configured {
                            Ok(changed) => serde_json::to_vec(&ConfigureRelaysReply { changed })
                                .map_err(|err| -> Box<dyn std::error::Error + Send + Sync> { err.into() }),
                            Err(err) => Err(err.into()),
                        };
                        let _ = reply.send(result);
                    }
                    HostCommand::NetworkChange => {
                        tokio::select! {
                            biased;
                            _ = stop.cancelled() => break,
                            () = host.network_change() => {}
                        }
                    }
                }
            }
            req = key_rx.recv(), if keys_open => {
                let Some(tx) = req else {
                    keys_open = false;
                    continue;
                };
                let reply_id = stash_reply(&replies, PendingReply::TicketKeys(tx));
                if !emit_event(&event_tx, &HostEventWire::TicketKeys { reply_id }, &stop).await {
                    replies.lock().unwrap_or_else(|p| p.into_inner()).remove(&reply_id);
                    break;
                }
            }
            event = host.next_event() => {
                let Some(event) = event else { break };
                let (wire, reply_id) = match event {
                    Event::AddressChanged => (HostEventWire::AddressChanged, None),
                    Event::RefreshCredentials => (HostEventWire::RefreshCredentials, None),
                    Event::Ready => (HostEventWire::Ready, None),
                    Event::Offline => (HostEventWire::Offline, None),
                    Event::AccessChanged => (HostEventWire::AccessChanged, None),
                    Event::ActiveSessions(count) => (HostEventWire::ActiveSessions { count }, None),
                    Event::RealtimeToken(tx) => {
                        let id = stash_reply(&replies, PendingReply::Json(tx));
                        (HostEventWire::RealtimeToken { reply_id: id }, Some(id))
                    }
                    Event::Access(tx) => {
                        let id = stash_reply(&replies, PendingReply::Json(tx));
                        (HostEventWire::Access { reply_id: id }, Some(id))
                    }
                };
                if !emit_event(&event_tx, &wire, &stop).await {
                    if let Some(id) = reply_id {
                        replies.lock().unwrap_or_else(|p| p.into_inner()).remove(&id);
                    }
                    break;
                }
            }
        }
    }
    clear_replies(&replies);
    drop(cmd_rx);
    drop(event_tx);
    host.shutdown().await;
}
