//! One authenticated control socket per registered generation. The relay
//! cannot forge private wakes. Losing the revocation channel ends access.
use super::{
    context::NodeContext,
    link_webrtc::prepared::{Prepared, Signal},
    ticket::now_unix,
    wake::WakeDispatcher,
};
use crate::pipe_host::{CONNECT_TIMEOUT, HEARTBEAT_INTERVAL, RELAY_SILENCE_TIMEOUT, dial_relay};
use aws_lc_rs::aead::{AES_256_GCM, Aad, LessSafeKey, Nonce, UnboundKey};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{collections::HashMap, time::Duration};
use tokio::{
    sync::mpsc,
    time::{self, Instant},
};
use tokio_tungstenite::tungstenite::Message;
use tokio_util::task::AbortOnDropHandle;

#[derive(Deserialize)]
pub(crate) struct Credentials {
    url: String,
    key: String,
}
#[derive(Deserialize)]
struct Event {
    name: String,
    data: Value,
    until: u64,
}
impl Credentials {
    fn open(&self, text: &str) -> Option<Event> {
        let mut bytes = URL_SAFE_NO_PAD.decode(text).ok()?;
        let (nonce, data) = bytes.split_at_mut_checked(12)?;
        let key = LessSafeKey::new(
            UnboundKey::new(&AES_256_GCM, &URL_SAFE_NO_PAD.decode(&self.key).ok()?).ok()?,
        );
        let clear = key
            .open_in_place(
                Nonce::try_assume_unique_for_key(nonce).ok()?,
                Aad::empty(),
                data,
            )
            .ok()?;
        let event: Event = serde_json::from_slice(clear).ok()?;
        (event.until >= now_unix()).then_some(event)
    }
}

enum Notification {
    Wake(Value, Option<mpsc::Receiver<Signal>>),
    Pair(super::desktop::Pairing),
    State(&'static str),
}
pub(crate) struct Connection {
    events: mpsc::Receiver<Notification>,
    _task: AbortOnDropHandle<()>,
}
impl Connection {
    pub(crate) fn start(credentials: Credentials) -> Self {
        let (send, events) = mpsc::channel(128);
        let task = tokio::spawn(async move {
            let _ = connect(credentials, send).await;
        });
        Self {
            events,
            _task: AbortOnDropHandle::new(task),
        }
    }
    pub(crate) async fn next(
        &mut self,
        ctx: &NodeContext,
        wakes: &mut WakeDispatcher,
        accept: bool,
    ) -> &'static str {
        loop {
            match self.events.recv().await {
                Some(Notification::Wake(payload, signals)) => {
                    if accept {
                        wakes.rendezvous(&payload, signals);
                    }
                }
                Some(Notification::Pair(pair)) => {
                    if accept {
                        ctx.desktops.register(pair);
                    }
                }
                Some(Notification::State("control")) => {
                    ctx.control_revocations.send_replace(());
                    return "accessChanged";
                }
                Some(Notification::State("network")) => {
                    ctx.network_revocations.send_replace(());
                    return "accessChanged";
                }
                Some(Notification::State("agents")) => {
                    ctx.revoke_agents();
                    return "accessChanged";
                }
                Some(Notification::State("revoked")) => {
                    ctx.revoke_all();
                    return "accessChanged";
                }
                Some(Notification::State(state)) => return state,
                None => {
                    if ctx.v3().is_some() {
                        ctx.disconnect_v2();
                    } else {
                        ctx.revoke_all();
                    }
                    return "disconnected";
                }
            }
        }
    }
}
#[derive(Deserialize)]
#[serde(
    tag = "type",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
enum Client {
    Stored {
        slot: String,
    },
    Start {
        pipe_id: String,
        slot: Option<String>,
    },
    Signal {
        pipe_id: String,
        frame: String,
    },
}

async fn prepare(after: Duration) -> Option<Prepared> {
    time::sleep(after).await;
    Prepared::new().await
}
async fn connect(auth: Credentials, events: mpsc::Sender<Notification>) -> Option<()> {
    crate::config::validate_wss_or_loopback(&auth.url).ok()?;
    let (mut ws, _) = dial_relay(&auth.url, CONNECT_TIMEOUT).await.ok()?;
    events.send(Notification::State("ready")).await.ok()?;
    let (out, mut outbound) = mpsc::channel::<String>(128);
    let mut routes = Routes::default();
    let mut heartbeat = time::interval(HEARTBEAT_INTERVAL);
    let mut seen = Instant::now();
    let mut offer = Box::pin(prepare(Duration::ZERO));
    loop {
        let message = tokio::select! {
            _ = heartbeat.tick() => {
                if seen.elapsed() > RELAY_SILENCE_TIMEOUT { return None; }
                routes.pending.retain(|_, sender| !sender.is_closed());
                "ping".to_owned()
            }
            Some(text) = outbound.recv() => text,
            ready = &mut offer => {
                // Refresh before the DO's 20s expiry. Keep the previous peer
                // until any start frame sent during refresh has arrived.
                offer = Box::pin(prepare(Duration::from_secs(17)));
                let Some(prepared) = ready else { continue; };
                let text = json!({"slot":prepared.slot,"offer":prepared.offer}).to_string();
                routes.previous = routes.warm.replace(prepared);
                text
            }
            incoming = ws.next() => {
                let text = match incoming?.ok()? {
                    Message::Text(text) => text,
                    Message::Ping(_) | Message::Pong(_) => continue,
                    _ => return None,
                };
                if text == "pong" {
                    seen = Instant::now();
                } else if text.len() > 131072 {
                    return None;
                } else if text.starts_with('{') {
                    if routes.signal(serde_json::from_str(&text).ok()?, &out) {
                        offer = Box::pin(prepare(Duration::ZERO));
                    }
                } else if let Some(event) = auth.open(&text)
                    && let Some(notice) = routes.event(event) {
                    events.send(notice).await.ok()?;
                }
                continue;
            }
        };
        time::timeout(CONNECT_TIMEOUT, ws.send(Message::Text(message.into())))
            .await
            .ok()?
            .ok()?;
    }
}

#[derive(Default)]
struct Routes {
    pending: HashMap<String, mpsc::Sender<Signal>>,
    warm: Option<Prepared>,
    previous: Option<Prepared>,
}
impl Routes {
    // Only a private authenticated wake can create a route. Socket frames
    // on their own can neither wake a session nor select its permissions.
    fn event(&mut self, event: Event) -> Option<Notification> {
        match event.name.as_str() {
            "pipeWake" => {
                let mut signals = None;
                if event.data.get("direct").and_then(Value::as_bool) == Some(true) {
                    self.pending.retain(|_, sender| !sender.is_closed());
                    let id = event.data.get("pipeId")?.as_str()?;
                    if self.pending.len() < 128 && !self.pending.contains_key(id) {
                        let (tx, rx) = mpsc::channel(129);
                        self.pending.insert(id.to_owned(), tx);
                        signals = Some(rx);
                    }
                }
                Some(Notification::Wake(event.data, signals))
            }
            "pairStream" => serde_json::from_value(event.data)
                .ok()
                .map(Notification::Pair),
            "accessRevoked" if event.data == "control" => Some(Notification::State("control")),
            "accessRevoked" if event.data == "network" => Some(Notification::State("network")),
            "accessRevoked" if event.data == "agents" => Some(Notification::State("agents")),
            "accessRevoked" => Some(Notification::State("revoked")),
            "updateRequested" => Some(Notification::State("updateRequested")),
            "workspacesChanged" => Some(Notification::State("workspacesChanged")),
            "accessChanged" => Some(Notification::State("accessChanged")),
            _ => None,
        }
    }

    /// Refill only when the DO handed off our current offer.
    fn signal(&mut self, client: Client, out: &mpsc::Sender<String>) -> bool {
        match client {
            Client::Stored { slot } => {
                if self.warm.as_ref().is_some_and(|p| p.slot == slot) {
                    self.previous = None;
                }
                false
            }
            Client::Start { pipe_id, slot } => {
                let Some(sender) = self.pending.get(&pipe_id) else {
                    return false;
                };
                let matched = self
                    .warm
                    .as_ref()
                    .is_some_and(|p| Some(&p.slot) == slot.as_ref());
                let prepared = if matched {
                    self.warm.take()
                } else if let Some(slot) = slot {
                    if self.previous.as_ref().is_none_or(|p| p.slot != slot) {
                        return false;
                    }
                    self.previous.take()
                } else {
                    None
                };
                let _ = sender.try_send(Signal::Start(prepared, out.clone()));
                matched
            }
            Client::Signal { pipe_id, frame } => {
                if let Some(sender) = self.pending.get(&pipe_id) {
                    let _ = sender.try_send(Signal::Frame(frame));
                }
                false
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use aws_lc_rs::aead::AES_256_GCM;

    #[test]
    fn update_requires_an_authenticated_current_generation_event() {
        let key = [3; 32];
        let credentials = Credentials {
            url: String::new(),
            key: URL_SAFE_NO_PAD.encode(key),
        };
        let seal = |until| {
            let mut event = json!({"name":"updateRequested","data":null,"until":until})
                .to_string()
                .into_bytes();
            let nonce = [if until == 0 { 1 } else { 2 }; 12];
            LessSafeKey::new(UnboundKey::new(&AES_256_GCM, &key).unwrap())
                .seal_in_place_append_tag(
                    Nonce::assume_unique_for_key(nonce),
                    Aad::empty(),
                    &mut event,
                )
                .unwrap();
            URL_SAFE_NO_PAD.encode([nonce.as_slice(), &event].concat())
        };
        let message = seal(now_unix() + 30);
        let mut routes = Routes::default();
        assert!(matches!(
            credentials
                .open(&message)
                .and_then(|event| routes.event(event)),
            Some(Notification::State("updateRequested"))
        ));
        let previous = Credentials {
            url: String::new(),
            key: URL_SAFE_NO_PAD.encode([4; 32]),
        };
        assert!(previous.open(&message).is_none());
        assert!(credentials.open(&seal(0)).is_none());
    }
}
