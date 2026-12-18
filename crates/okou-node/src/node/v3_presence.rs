//! One Ably subscription per host generation. Only the authenticated host API
//! supplies credentials, revocation versions and interactive pairing secrets.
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
    pub control: watch::Sender<()>,
    pub network: watch::Sender<()>,
}

#[derive(Deserialize)]
struct Versions {
    control: u64,
    network: u64,
}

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
            control: watch::channel(()).0,
            network: watch::channel(()).0,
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
        let mut previous: Option<Versions> = None;
        while let Some(event) = subscription.next().await {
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
            self.synchronize(&mut previous).await?;
            if connected {
                self.notify("v3Ready");
            }
            self.notify("accessChanged");
        }
        None
    }
    async fn synchronize(&self, previous: &mut Option<Versions>) -> Option<()> {
        let current: Versions =
            serde_json::from_value(self.request("v3-access", None).await?).ok()?;
        if let Some(before) = previous.as_ref() {
            if before.control != current.control {
                self.control.send_replace(());
            }
            if before.network != current.network {
                self.network.send_replace(());
            }
        }
        *previous = Some(current);
        self.active
            .lock()
            .ok()?
            .get_or_insert_with(CancellationToken::new);
        Some(())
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
        let mut versions = None;
        let control = client.control.subscribe();
        let network = client.network.subscribe();
        assert!(client.session().is_none());
        for version in [0, 1] {
            let serve = async {
                let request = requests.recv().await.unwrap();
                assert_eq!(request.route, "v3-access");
                request
                    .reply
                    .send(json!({"control":version,"network":0}))
                    .unwrap();
            };
            let (synced, ()) = tokio::join!(client.synchronize(&mut versions), serve);
            assert!(synced.is_some());
        }
        assert!(control.has_changed().unwrap());
        assert!(!network.has_changed().unwrap());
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
