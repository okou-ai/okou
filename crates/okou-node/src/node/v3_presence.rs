//! One Ably subscription per host generation. Only the authenticated host API
//! supplies credentials, revocation versions and interactive pairing secrets.
use super::ticket::{AccessVersion, TicketClaims};
use ably_subscriber::{Event, SubscribeConfig};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::Deserialize;
use serde_json::Value;
use std::{
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::{mpsc, oneshot, watch};
use tokio_util::{sync::CancellationToken, task::AbortOnDropHandle};

pub(crate) struct Request {
    pub route: &'static str,
    pub ticket: Option<String>,
    pub reply: oneshot::Sender<Value>,
}

pub(crate) struct Client {
    requests: mpsc::Sender<Request>,
    active: Mutex<Option<CancellationToken>>,
    versions: watch::Sender<Option<Versions>>,
    refresh: tokio::sync::Mutex<()>,
}

#[derive(Deserialize, PartialEq)]
struct Versions {
    generation: u64,
    control: u64,
    network: u64,
    #[serde(default)]
    members: Vec<Member>,
}

#[derive(Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
struct Member {
    member_id: String,
    control: u64,
    network: u64,
}

pub(super) struct Access {
    versions: watch::Receiver<Option<Versions>>,
    expected: AccessVersion,
    control: bool,
    network: bool,
}

impl Access {
    fn valid(&self, versions: &Versions) -> bool {
        if versions.generation != self.expected.generation {
            return false;
        }
        let (control, network) = if let Some(id) = &self.expected.member_id {
            let Some(member) = versions
                .members
                .iter()
                .find(|member| &member.member_id == id)
            else {
                return false;
            };
            (member.control, member.network)
        } else {
            (versions.control, versions.network)
        };
        (!self.control || self.expected.control == control)
            && (!self.network || self.expected.network == network)
    }

    fn current(&self) -> bool {
        self.versions
            .borrow()
            .as_ref()
            .is_some_and(|v| self.valid(v))
    }

    pub(super) async fn revoked(mut self) {
        loop {
            if !self.current() || self.versions.changed().await.is_err() {
                return;
            }
        }
    }
}

const RECHECK: Duration = Duration::from_secs(60);

impl Client {
    pub fn start(channel: String) -> (Arc<Self>, mpsc::Receiver<Request>, AbortOnDropHandle<()>) {
        let (client, rx) = Self::new();
        let owner = client.clone();
        let task = tokio::spawn(async move {
            owner.clone().listen(channel).await;
            owner.disconnect();
            owner.notify("v3Offline");
        });
        (client, rx, AbortOnDropHandle::new(task))
    }

    fn new() -> (Arc<Self>, mpsc::Receiver<Request>) {
        let (requests, rx) = mpsc::channel(64);
        let client = Arc::new(Self {
            requests,
            active: Mutex::new(None),
            versions: watch::channel(None).0,
            refresh: tokio::sync::Mutex::new(()),
        });
        (client, rx)
    }

    pub fn session(&self) -> Option<CancellationToken> {
        self.active.lock().ok()?.clone()
    }
    pub fn disconnect(&self) {
        if let Some(token) = self.active.lock().unwrap_or_else(|e| e.into_inner()).take() {
            token.cancel();
        }
    }

    async fn request(&self, route: &'static str, ticket: Option<String>) -> Option<Value> {
        let (reply, rx) = oneshot::channel();
        self.requests
            .try_send(Request {
                route,
                ticket,
                reply,
            })
            .ok()?;
        tokio::time::timeout(Duration::from_secs(10), rx)
            .await
            .ok()?
            .ok()
    }

    pub async fn pair(&self, ticket: String) -> Option<[u8; 32]> {
        let response = self.request("v3-pair", Some(ticket)).await?;
        let key = response.get("pairingKey")?.as_str()?;
        URL_SAFE_NO_PAD.decode(key).ok()?.try_into().ok()
    }

    async fn listen(self: Arc<Self>, channel: String) -> Option<()> {
        let auth = self.clone();
        let mut config = SubscribeConfig::new(
            Box::new(move || {
                let auth = auth.clone();
                Box::pin(async move {
                    let token = auth
                        .request("realtime-token", None)
                        .await
                        .ok_or("Host token request failed")?;
                    Ok(serde_json::from_value(token)?)
                })
            }),
            channel,
        );
        config.enter_presence = true;
        config.report_presence_latency = true;
        let mut subscription = ably_subscriber::subscribe(config).await.ok()?;
        let mut periodic = tokio::time::interval_at(tokio::time::Instant::now() + RECHECK, RECHECK);
        periodic.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        loop {
            let event = tokio::select! {
                event = subscription.next() => event?,
                _ = periodic.tick() => {
                    self.recheck().await?;
                    continue;
                }
            };
            let connected = matches!(event, Event::Connected);
            match event {
                Event::Disconnected { .. } => {
                    self.disconnect();
                    self.notify("v3Offline");
                    continue;
                }
                Event::Error { .. } => break,
                Event::Connected => {}
                Event::Message(_) if self.session().is_none() => continue,
                Event::Message(message) if message.name.as_deref() == Some("accessChanged") => {}
                Event::Message(message) => {
                    match message.name.as_deref() {
                        Some("workspacesChanged") => self.notify("workspacesChanged"),
                        Some("updateRequested") => self.notify("updateRequested"),
                        _ => {}
                    }
                    continue;
                }
            }
            self.synchronize().await?;
            if connected {
                self.notify("v3Ready");
            }
            self.notify("accessChanged");
        }
        None
    }
    async fn synchronize(&self) -> Option<()> {
        self.refresh_versions().await?;
        self.active
            .lock()
            .ok()?
            .get_or_insert_with(CancellationToken::new);
        Some(())
    }

    async fn recheck(&self) -> Option<()> {
        if self.session().is_some() && self.versions.receiver_count() != 0 {
            self.refresh_versions().await?;
        }
        Some(())
    }

    async fn refresh_versions(&self) -> Option<()> {
        // Never let a slower admission read overwrite a later revocation.
        let _guard = self.refresh.lock().await;
        let current: Versions =
            serde_json::from_value(self.request("v3-access", None).await?).ok()?;
        self.versions.send_if_modified(|versions| {
            if versions.as_ref() == Some(&current) {
                return false;
            }
            *versions = Some(current);
            true
        });
        Some(())
    }

    pub(super) async fn admit(&self, claims: &TicketClaims) -> Option<Access> {
        let expected = claims.access_version.clone()?;
        let access = Access {
            versions: self.versions.subscribe(),
            expected,
            control: claims.uses_control_grant(),
            network: claims.uses_network_grant(),
        };
        // A first-time member or a new grant may arrive ahead of Ably.
        if !access.current() {
            self.refresh_versions().await?;
        }
        access.current().then_some(access)
    }

    fn notify(&self, route: &'static str) {
        let _ = self.requests.try_send(Request {
            route,
            ticket: None,
            reply: oneshot::channel().0,
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[tokio::test]
    async fn admission_waits_for_access_and_disconnect_fences_existing_sessions() {
        let (client, mut requests) = Client::new();
        assert!(client.session().is_none());
        let serve = async {
            let request = requests.recv().await.unwrap();
            assert_eq!(request.route, "v3-access");
            request
                .reply
                .send(json!({"generation":1,"control":0,"network":0}))
                .unwrap();
        };
        let (synced, ()) = tokio::join!(client.synchronize(), serve);
        assert!(synced.is_some());
        let active = client.session().unwrap();
        client.disconnect();
        assert!(active.is_cancelled());
        assert!(client.session().is_none());
    }

    #[tokio::test]
    async fn terminal_pairing_uses_the_authenticated_host_response() {
        let (client, mut requests) = Client::new();
        let ticket = "org:user:owner/session/svc:terminal/pair";
        let serve = async {
            let request = requests.recv().await.unwrap();
            assert_eq!(request.route, "v3-pair");
            assert_eq!(request.ticket.as_deref(), Some(ticket));
            request
                .reply
                .send(json!({"pairingKey": URL_SAFE_NO_PAD.encode([13;32])}))
                .unwrap();
        };
        let (key, ()) = tokio::join!(client.pair(ticket.into()), serve);
        assert_eq!(key, Some([13; 32]));
    }
}

#[cfg(test)]
mod forwarding;
