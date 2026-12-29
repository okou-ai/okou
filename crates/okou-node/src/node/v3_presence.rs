//! One Ably subscription per registered endpoint. Only the authenticated host API
//! supplies credentials and revocation versions.
use super::ticket::{AccessVersion, TicketClaims};
use ably_subscriber::{Event, SubscribeConfig};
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
use tokio::sync::{Notify, mpsc, oneshot, watch};
use tokio::time::Instant;
use tokio_util::task::AbortOnDropHandle;

pub(crate) struct Request {
    pub route: &'static str,
    pub reply: oneshot::Sender<Value>,
}

pub(super) type Subscription = (Arc<Client>, mpsc::Receiver<Request>, AbortOnDropHandle<()>);

pub(crate) struct Client {
    pub(super) catalog: watch::Sender<bool>,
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
    #[serde(rename = "endpointId")]
    endpoint_id: Option<String>,
    generation: Option<u64>,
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
    endpoint_id: String,
    control: bool,
    network: bool,
}

impl Access {
    fn valid(&self, versions: &Versions) -> bool {
        // A rollback API only supplies a generation. Never accept an unbound
        // snapshot or fall back to a generation for a different endpoint.
        match &versions.endpoint_id {
            Some(id) if id == &self.endpoint_id => {}
            None if versions.generation.is_some()
                && versions.generation == self.expected.generation => {}
            _ => return false,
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

pub(crate) enum Host<'a> {
    Device(&'a Client),
    Run(&'a AtomicBool, &'a Notify),
}

impl Host<'_> {
    fn attached(&self) -> &AtomicBool {
        match self {
            Self::Device(client) => &client.attached,
            Self::Run(attached, _) => attached,
        }
    }
}

impl Drop for Host<'_> {
    fn drop(&mut self) {
        self.attached().store(false, Ordering::Release);
    }
}

// The subscriber owns reattachment, token renewal and re-entering with
// current presence data. Only devices consume access and update messages.
pub(crate) async fn listen(
    mut config: SubscribeConfig,
    host: Host<'_>,
    stop: impl Future<Output = ()>,
) -> Result<(), ably_subscriber::Error> {
    config.enter_presence = true;
    config.report_presence_latency = matches!(host, Host::Device(_));
    tokio::pin!(stop);
    let mut subscription = tokio::select! {
        biased;
        _ = &mut stop => return Ok(()),
        result = ably_subscriber::subscribe(config) => result?,
    };
    tokio::select! {
        _ = listen_events(&host, stream::unfold(&mut subscription, |sub| async move {
            sub.next().await.map(|event| (event, sub))
        })) => {},
        _ = stop => {
            if subscription.close_and_wait().await.is_err() {
                tracing::warn!("V3 presence transport did not close cleanly");
            }
        }
    }
    Ok(())
}

pub(super) async fn listen_events(host: &Host<'_>, events: impl Stream<Item = Event>) {
    let device = match host {
        Host::Device(client) => Some(*client),
        Host::Run(..) => None,
    };
    tokio::pin!(events);
    // Device grants alone have a revocation window. Run tokens never
    // create a periodic access check.
    let mut checks = device.map(|_| {
        let mut timer = tokio::time::interval_at(Instant::now() + MAX_AGE / 2, MAX_AGE / 2);
        timer.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        timer
    });
    loop {
        let event = tokio::select! {
            event = events.next() => event,
            Some(client) = async {
                checks.as_mut()?.tick().await;
                device
            } => {
                client.check_access().await;
                continue;
            }
        };
        match event {
            None | Some(Event::Error { .. }) => return,
            Some(Event::Disconnected { .. }) => {
                tracing::info!("V3 presence disconnected");
                host.attached().store(false, Ordering::Release);
                if let Some(client) = device {
                    client.catalog.send_replace(false);
                    client.notify("v3Offline");
                }
            }
            Some(Event::Connected) => {
                tracing::info!("V3 presence attached");
                host.attached().store(true, Ordering::Release);
                if let Some(client) = device {
                    client.catalog.send_replace(true);
                    client.notify("v3Ready");
                    client.notify("accessChanged");
                    client.check_access().await;
                }
            }
            Some(Event::Message(message)) => {
                if let Host::Run(_, requested) = host
                    && message.name.as_deref() == Some("relayRequested")
                {
                    requested.notify_one();
                }
                if let Some(client) = device {
                    match message.name.as_deref() {
                        Some("accessChanged") => {
                            client.notify("accessChanged");
                            client.check_access().await;
                        }
                        Some("workspacesChanged") => client.notify("workspacesChanged"),
                        Some("updateRequested") => client.notify("updateRequested"),
                        _ => {}
                    }
                }
            }
        }
    }
}

impl Client {
    pub fn start(channel: String) -> Subscription {
        let (client, rx) = Self::new();
        let owner = client.clone();
        let task = tokio::spawn(async move {
            owner.clone().listen(channel).await;
            owner.disconnect();
            owner.notify("v3Offline");
        });
        (client, rx, AbortOnDropHandle::new(task))
    }

    pub(crate) fn new() -> (Arc<Self>, mpsc::Receiver<Request>) {
        let (requests, rx) = mpsc::channel(64);
        let client = Arc::new(Self {
            requests,
            catalog: watch::channel(false).0,
            attached: AtomicBool::new(false),
            versions: watch::channel(None).0,
            refresh: tokio::sync::Mutex::new(()),
        });
        (client, rx)
    }

    pub fn disconnect(&self) {
        self.catalog.send_replace(false);
        self.attached.store(false, Ordering::Release);
        self.versions.send_replace(None);
    }

    pub(super) async fn request(&self, route: &'static str) -> Option<Value> {
        let (reply, rx) = oneshot::channel();
        self.requests.try_send(Request { route, reply }).ok()?;
        tokio::time::timeout(Duration::from_secs(10), rx)
            .await
            .ok()?
            .ok()
    }

    fn config(self: &Arc<Self>, channel: String) -> SubscribeConfig {
        let auth = self.clone();
        SubscribeConfig::new(
            Box::new(move || {
                let auth = auth.clone();
                Box::pin(async move {
                    let token = auth
                        .request("realtime-token")
                        .await
                        .ok_or("Host token request failed")?;
                    Ok(serde_json::from_value(token)?)
                })
            }),
            channel,
        )
    }

    async fn listen(self: Arc<Self>, channel: String) {
        let _ = listen(
            self.config(channel),
            Host::Device(&self),
            self.requests.closed(),
        )
        .await;
    }

    #[cfg(test)]
    async fn listen_events(&self, events: impl Stream<Item = Event>) {
        listen_events(&Host::Device(self), events).await;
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
        let versions = serde_json::from_value(self.request("v3-access").await?).ok()?;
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
            endpoint_id: claims.endpoint_id.clone()?,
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
            reply: oneshot::channel().0,
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[tokio::test]
    async fn a_replacement_endpoint_retires_an_existing_grant_even_with_matching_counters() {
        let (client, mut requests) = Client::new();
        client.attached.store(true, Ordering::Release);
        let access = Access {
            versions: client.versions.subscribe(),
            endpoint_id: "local".into(),
            expected: AccessVersion {
                generation: Some(1),
                member_id: None,
                control: 0,
                network: 0,
            },
            control: true,
            network: false,
        };
        for endpoint in ["local", "replacement"] {
            tokio::join!(client.check_access(), async {
                requests
                    .recv()
                    .await
                    .unwrap()
                    .reply
                    .send(json!({"endpointId":endpoint,"generation":1,"control":0,"network":0}))
                    .unwrap();
            });
            assert_eq!(access.valid_until().is_some(), endpoint == "local");
        }
    }

    #[tokio::test(start_paused = true)]
    async fn transient_access_read_failure_cannot_extend_the_last_grant() {
        let (client, mut requests) = Client::new();
        client.attached.store(true, Ordering::Release);
        let access = Access {
            versions: client.versions.subscribe(),
            endpoint_id: "local".into(),
            expected: AccessVersion {
                generation: None,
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
                .send(json!({"endpointId":"local","control":0,"network":0}))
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
                .send(json!({"endpointId":"local","control":0,"network":0}))
                .unwrap();
        });
        assert!(result.is_none());
        assert!(client.versions.borrow().is_none());
    }
}

#[cfg(test)]
mod forwarding;
