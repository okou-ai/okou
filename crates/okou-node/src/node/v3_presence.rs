//! One Ably subscription per host generation. Only the authenticated host API
//! supplies credentials, revocation versions and interactive pairing secrets.
use super::ticket::{AccessVersion, TicketClaims};
use ably_subscriber::{Event, SubscribeConfig};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use futures_util::{Stream, StreamExt, stream};
use serde::Deserialize;
use serde_json::Value;
use std::{
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};
use tokio::sync::{mpsc, oneshot, watch};
use tokio::time::Instant;
use tokio_util::task::AbortOnDropHandle;

pub(crate) struct Request {
    pub route: &'static str,
    pub ticket: Option<String>,
    pub reply: oneshot::Sender<Value>,
}

pub(crate) struct Client {
    requests: mpsc::Sender<Request>,
    attached: AtomicBool,
    versions: watch::Sender<Option<Snapshot>>,
    refresh: tokio::sync::Mutex<()>,
}

struct Snapshot {
    versions: Versions,
    checked: Instant,
}

#[derive(Deserialize)]
struct Versions {
    generation: u64,
    control: u64,
    network: u64,
    #[serde(default)]
    members: Vec<Member>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Member {
    member_id: String,
    control: u64,
    network: u64,
}

pub(super) struct Access {
    versions: watch::Receiver<Option<Snapshot>>,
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

    fn valid_until(&self) -> Option<Instant> {
        let snapshot = self.versions.borrow();
        let current = snapshot.as_ref()?;
        self.valid(&current.versions)
            .then_some(current.checked + MAX_AGE)
    }

    pub(super) async fn revoked(mut self) {
        while let Some(end) = self.valid_until() {
            if !matches!(
                tokio::time::timeout_at(end, self.versions.changed()).await,
                Ok(Ok(()))
            ) {
                break;
            }
        }
    }
}

// Bound missed notifications even while Ably reconnects. Only active hosts
// refresh, halfway through the existing one-minute revocation window.
const MAX_AGE: Duration = Duration::from_secs(60);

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
            attached: AtomicBool::new(false),
            versions: watch::channel(None).0,
            refresh: tokio::sync::Mutex::new(()),
        });
        (client, rx)
    }

    pub fn disconnect(&self) {
        self.attached.store(false, Ordering::Release);
        self.versions.send_replace(None);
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
        let subscription = ably_subscriber::subscribe(config).await.ok()?;
        self.listen_events(stream::unfold(subscription, |mut sub| async move {
            sub.next().await.map(|event| (event, sub))
        }))
        .await
    }

    async fn listen_events(&self, events: impl Stream<Item = Event>) -> Option<()> {
        tokio::pin!(events);
        let mut checks = tokio::time::interval(MAX_AGE / 2);
        checks.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        checks.tick().await;
        loop {
            tokio::select! {
                event = events.next() => match event? {
                    Event::Disconnected { .. } => {
                        self.attached.store(false, Ordering::Release);
                        self.notify("v3Offline");
                    }
                    Event::Error { .. } => return None,
                    Event::Connected => {
                        self.attached.store(true, Ordering::Release);
                        self.notify("v3Ready");
                        self.notify("accessChanged");
                        self.check_access().await;
                    }
                    Event::Message(message) => match message.name.as_deref() {
                        Some("accessChanged") => {
                            self.notify("accessChanged");
                            self.check_access().await;
                        }
                        Some("workspacesChanged") => self.notify("workspacesChanged"),
                        Some("updateRequested") => self.notify("updateRequested"),
                        _ => {}
                    },
                },
                _ = checks.tick() => self.check_access().await,
            }
        }
    }

    async fn check_access(&self) {
        if self.versions.receiver_count() > 0 {
            self.refresh_versions().await;
        }
    }

    async fn refresh_versions(&self) -> Option<()> {
        // A read already started before admission could miss a revocation.
        // Concurrent waiters can share a read started after they arrived.
        let requested = Instant::now();
        let _guard = self.refresh.lock().await;
        if self
            .versions
            .borrow()
            .as_ref()
            .is_some_and(|s| s.checked > requested)
        {
            return Some(());
        }
        let checked = Instant::now();
        let versions = serde_json::from_value(self.request("v3-access", None).await?).ok()?;
        self.versions
            .send_if_modified(|current| {
                // A retired generation clears its snapshot. A late response
                // must not restore it while a session is waiting for updates.
                if current.is_none() && !self.attached.load(Ordering::Acquire) {
                    return false;
                }
                *current = Some(Snapshot { versions, checked });
                true
            })
            .then_some(())
    }

    pub(super) async fn admit(&self, claims: &TicketClaims) -> Option<Access> {
        if !self.attached.load(Ordering::Acquire) {
            return None;
        }
        let expected = claims.access_version.clone()?;
        let access = Access {
            versions: self.versions.subscribe(),
            expected,
            control: claims.uses_control_grant(),
            network: claims.uses_network_grant(),
        };
        // A missed notification can leave even a matching snapshot stale.
        self.refresh_versions().await?;
        (self.attached.load(Ordering::Acquire) && access.valid_until()? > Instant::now())
            .then_some(access)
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

    #[tokio::test(start_paused = true)]
    async fn transient_access_read_failure_cannot_extend_the_last_grant() {
        let (client, mut requests) = Client::new();
        client.attached.store(true, Ordering::Release);
        let access = Access {
            versions: client.versions.subscribe(),
            expected: AccessVersion {
                generation: 1,
                member_id: None,
                control: 0,
                network: 0,
            },
            control: true,
            network: false,
        };
        let (_, ()) = tokio::join!(client.check_access(), async {
            requests
                .recv()
                .await
                .unwrap()
                .reply
                .send(json!({"generation":1,"control":0,"network":0}))
                .unwrap();
        });
        let active = tokio::spawn(access.revoked());
        tokio::time::advance(MAX_AGE / 2).await;
        tokio::join!(client.check_access(), async {
            drop(requests.recv().await.unwrap().reply);
        });
        tokio::task::yield_now().await;
        assert!(!active.is_finished());
        tokio::time::advance(MAX_AGE / 2).await;
        tokio::task::yield_now().await;
        assert!(active.is_finished());
    }

    #[tokio::test]
    async fn replacing_a_registration_during_an_access_read_retires_the_result() {
        let (client, mut requests) = Client::new();
        client.attached.store(true, Ordering::Release);
        let (result, ()) = tokio::join!(client.refresh_versions(), async {
            let request = requests.recv().await.unwrap();
            client.disconnect();
            request
                .reply
                .send(json!({"generation":1,"control":0,"network":0}))
                .unwrap();
        });
        assert!(result.is_none());
        assert!(client.versions.borrow().is_none());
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
