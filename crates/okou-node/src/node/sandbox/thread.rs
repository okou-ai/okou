//! A Thread has one ephemeral host. Only the Guest knows the service map.
use super::{Node, Registration};
use crate::directories::DirectoryBrowser;
use crate::node::{
    context::{NodeContext, NodeContextOptions, NodeKind, SandboxStop},
    host_runtime::{self, Endpoint, Host, Relays},
    iroh::identity::{IrohIdentity, IrohTransportRegistration},
    policy::PolicyError,
    ticket::{PublicKeySet, TicketClaims, TicketKeys, parse_key_set},
    v3_presence,
};
use ably_subscriber::SubscribeConfig;
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};
use tokio::{
    io::AsyncWriteExt,
    sync::{Notify, watch},
};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

// Fence Agent and Context grants without exposing the local port list.
fn presence_data() -> Value {
    json!({"epoch": Uuid::new_v4().simple().to_string()})
}

pub(in crate::node) struct Local {
    pub(super) agent_port: Option<u16>,
    pub(super) context: bool,
    pub(in crate::node) cancelled: CancellationToken,
}

pub(crate) struct Services {
    pub(super) dispatch: Dispatch,
    pub(crate) subject: String,
    pub(super) stopped: CancellationToken,
    pub(in crate::node) stop_reason: OnceLock<SandboxStop>,
    local: Mutex<HashMap<String, Arc<Local>>>,
    presence: watch::Sender<Value>,
    attached: AtomicBool,
}

pub(super) struct Owner {
    services: Arc<Services>,
    local: Arc<Local>,
}

impl Drop for Owner {
    fn drop(&mut self) {
        self.local.cancelled.cancel();
        if let Ok(mut entries) = self.services.local.lock() {
            entries.retain(|_, value| !Arc::ptr_eq(value, &self.local));
        }
    }
}

impl Services {
    // Only the proxy has the signature. The API verifies the assignment
    // and returns its authenticated subject before accepting inbound QUIC.
    pub(super) fn from_token(run_id: Uuid, token: &str) -> Option<Arc<Self>> {
        let payload = token.strip_prefix("vm0_sandbox_")?.split('.').nth(1)?;
        let dispatch: Dispatch =
            serde_json::from_slice(&URL_SAFE_NO_PAD.decode(payload).ok()?).ok()?;
        (dispatch.run_id == run_id).then(|| {
            Arc::new(Self {
                subject: format!("{}:{}", dispatch.org_id, dispatch.user_id),
                dispatch,
                stopped: CancellationToken::new(),
                stop_reason: OnceLock::new(),
                local: Mutex::default(),
                presence: watch::channel(presence_data()).0,
                attached: AtomicBool::new(false),
            })
        })
    }

    pub(in crate::node) fn stop(&self, reason: SandboxStop) {
        // The Guest pipe, Run socket and inbound host can race. Record the first
        // cause before cancelling any publisher or waking a tunnel session.
        self.stop_reason.get_or_init(|| reason);
        self.stopped.cancel();
    }

    pub(super) fn publish(
        self: &Arc<Self>,
        request: &Registration,
        targets: &[String],
    ) -> Result<Owner, String> {
        let mut entries = self.local.lock().map_err(|_| "Registry unavailable")?;
        if self.stopped.is_cancelled() {
            return Err("Thread host unavailable".into());
        }
        if targets.iter().any(|target| entries.contains_key(target)) {
            return Err("Target already published".into());
        }
        let local = Arc::new(Local {
            agent_port: request.agent_port,
            context: request.context,
            cancelled: self.stopped.child_token(),
        });
        for target in targets {
            entries.insert(target.clone(), local.clone());
        }
        // TCP resolves the publisher on each stream and has no epoch.
        if request.agent_port.is_some() || request.context {
            self.presence.send_replace(presence_data());
        }
        Ok(Owner {
            services: self.clone(),
            local,
        })
    }

    pub(in crate::node) fn attached(&self) -> bool {
        self.attached.load(Ordering::Acquire)
    }

    pub(in crate::node) fn exact(&self, claims: &TicketClaims) -> Result<Arc<Local>, PolicyError> {
        let ([target], Some(epoch)) = (claims.scope.as_slice(), claims.epoch) else {
            return Err(PolicyError::new(
                "ticket_invalid",
                "Expected an exact grant",
            ));
        };
        let entries = self
            .local
            .lock()
            .map_err(|_| PolicyError::new("internal", "Registry unavailable"))?;
        // Only a live target can benefit from rediscovery, even if the epoch also changed.
        let owner = entries
            .get(target)
            .filter(|local| !local.cancelled.is_cancelled())
            .ok_or_else(|| {
                PolicyError::new("publication_unavailable", "Target is not published")
            })?;
        let presence = self.presence.borrow();
        let current = presence
            .get("epoch")
            .and_then(Value::as_str)
            .ok_or_else(|| PolicyError::new("internal", "Missing publication epoch"))?;
        if current != epoch.simple().to_string() {
            return Err(PolicyError::new("publication_stale", "Publication changed"));
        }
        Ok(owner.clone())
    }

    pub(in crate::node) fn published_port(&self, port: u16) -> Option<Arc<Local>> {
        self.local
            .lock()
            .ok()?
            .get(&format!("tcp://127.0.0.1:{port}"))
            .cloned()
    }

    pub(crate) fn run_id(&self) -> Uuid {
        self.dispatch.run_id
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Dispatch {
    org_id: String,
    user_id: String,
    run_id: Uuid,
    pub(super) chat_thread_id: Uuid,
    node_assignment: Assignment,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Assignment {
    runner_id: Uuid,
    heartbeat_generation: u64,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Registered {
    node_id: Uuid,
    run_id: Uuid,
    subject: String,
    v3_channel: String,
    #[serde(flatten)]
    keys: PublicKeySet,
    iroh_relays: Vec<String>,
    iroh_relay_token: String,
}

// Only the stage and HTTP status are safe to send to the supervising Guest.
#[derive(Debug, thiserror::Error, serde::Serialize)]
#[error("{stage} (HTTP {status:?})")]
struct HostFailure {
    stage: &'static str,
    status: Option<u16>,
}

impl HostFailure {
    fn new(stage: &'static str) -> Self {
        Self {
            stage,
            status: None,
        }
    }

    fn http(stage: &'static str, error: &reqwest::Error) -> Self {
        Self {
            stage,
            status: error.status().map(|s| s.as_u16()),
        }
    }

    async fn report(&self) {
        tracing::warn!(error = %self, "Thread host stopped");
        if let Ok(mut report) = serde_json::to_vec(self) {
            report.push(b'\n');
            let mut stdout = tokio::io::stdout();
            let _ = stdout.write_all(&report).await;
            let _ = stdout.flush().await;
        }
    }
}

impl Node {
    async fn v3<T: DeserializeOwned>(
        &self,
        route: &'static str,
        body: Value,
    ) -> Result<T, HostFailure> {
        self.client
            .post(format!("{}/api/node-tunnel/v3/{route}", self.base))
            .bearer_auth(&self.token)
            .json(&body)
            .send()
            .await
            .and_then(reqwest::Response::error_for_status)
            .map_err(|e| HostFailure::http(route, &e))?
            .json()
            .await
            .map_err(|_| HostFailure::new(route))
    }

    async fn write_transport(
        &self,
        route: &'static str,
        transport: &IrohTransportRegistration,
    ) -> Result<Registered, HostFailure> {
        let reply: Registered = self.v3(route, json!({"irohTransport":transport})).await?;
        if reply.run_id != self.run_id
            || reply.node_id != self.services.dispatch.chat_thread_id
            || reply.subject != self.services.subject
            || reply.v3_channel.is_empty()
            || reply.iroh_relays.is_empty()
            || reply.iroh_relay_token.is_empty()
        {
            return Err(HostFailure::new("assignment"));
        }
        Ok(reply)
    }

    pub(super) async fn host_thread(self: &Arc<Self>) {
        let services = &self.services;
        let thread_id = services.dispatch.chat_thread_id;
        let assignment = &services.dispatch.node_assignment;
        let binding = format!(
            "thread:{thread_id}:{}:{}:{}",
            self.run_id, assignment.runner_id, assignment.heartbeat_generation
        );
        let identity = IrohIdentity::ephemeral();
        let endpoint_id = identity.endpoint_id_hex();
        let host = ThreadHost {
            node: self.clone(),
            endpoint_id,
            relay_requested: Notify::new(),
        };
        // The Run adapter reports the terminal cause alongside withdrawal.
        let _ = host_runtime::run(
            &host,
            Endpoint::Run(Box::new(identity), &host.relay_requested),
            &binding,
            watch::channel(()).1,
            &self.shutdown,
        )
        .await;
    }
}

struct ThreadHost {
    node: Arc<Node>,
    endpoint_id: String,
    relay_requested: Notify,
}

impl ThreadHost {
    async fn withdraw(&self) {
        if let Err(error) = self
            .node
            .v3::<Value>("unregister", json!({"endpointId":self.endpoint_id}))
            .await
        {
            tracing::warn!(%error, "Thread withdrawal failed");
        }
    }
}

impl Registered {
    fn relays(self) -> Relays {
        Relays {
            urls: self.iroh_relays,
            token: Some(self.iroh_relay_token),
            timeout: Duration::from_secs(2),
        }
    }
}

impl Host for ThreadHost {
    type Grant = String;
    type Error = HostFailure;
    type State = ();

    async fn register(
        &self,
        transport: &IrohTransportRegistration,
        _: &(),
    ) -> Result<host_runtime::Registration<String>, HostFailure> {
        let services = &self.node.services;
        let home = crate::config::home_dir().map_err(|_| HostFailure::new("home"))?;
        let registered = self.node.write_transport("register", transport).await?;
        let thread_id = services.dispatch.chat_thread_id;
        let ctx = NodeContext::new(NodeContextOptions {
            kind: NodeKind::Sandbox,
            desktop_version: None,
            keys: TicketKeys::from_keys_url(
                format!("{}/api/node-tunnel/keys", self.node.base),
                parse_key_set(&registered.keys),
            ),
            directories: Arc::new(DirectoryBrowser::new(home)),
            node_id: Some(thread_id.to_string()),
        });
        ctx.thread_services
            .set(services.clone())
            .map_err(|_| HostFailure::new("bind"))?;
        Ok(host_runtime::Registration {
            context: ctx,
            grant: registered.v3_channel.clone(),
            relays: registered.relays(),
        })
    }

    async fn publish(
        &self,
        channel: &String,
        transport: &IrohTransportRegistration,
        _: &(),
    ) -> Result<Relays, HostFailure> {
        let next = self
            .node
            .write_transport("state", transport)
            .await
            .map_err(|err| HostFailure {
                stage: "refresh",
                ..err
            })?;
        if next.v3_channel != *channel {
            return Err(HostFailure::new("assignment"));
        }
        Ok(next.relays())
    }

    async fn presence(&self, channel: &String, stop: CancellationToken) -> Result<(), HostFailure> {
        let node = self.node.clone();
        let endpoint_id = self.endpoint_id.clone();
        let mut config = SubscribeConfig::new(
            Box::new(move || {
                let node = node.clone();
                let body = json!({"endpointId":endpoint_id});
                Box::pin(async move { Ok(node.v3("realtime-token", body).await?) })
            }),
            channel.clone(),
        );
        // The interop fixture serves the API and Ably on one loopback port.
        #[cfg(feature = "dev-relay")]
        if let Some(port) = self.node.base.strip_prefix("http://127.0.0.1:")
            && let Ok(port) = port.parse::<u16>()
        {
            config.host = Some(format!("127.0.0.1:{port}"));
        }
        // The signed request supplies its own authorization through the Runner proxy.
        config.token_user_agent = Some("okou-node".into());
        config.presence_data = Some(self.node.services.presence.subscribe());
        v3_presence::listen(
            config,
            v3_presence::Host::Run(&self.node.services.attached, &self.relay_requested),
            stop.cancelled(),
        )
        .await
        .map_err(|err| match err {
            ably_subscriber::Error::TokenFetch(error) => error
                .downcast::<HostFailure>()
                .map(|failure| *failure)
                .unwrap_or_else(|_| HostFailure::new("realtime-token")),
            ably_subscriber::Error::Http(error) => HostFailure::http("exchange", &error),
            _ => HostFailure::new("presence"),
        })?;
        if stop.is_cancelled() {
            Ok(())
        } else {
            Err(HostFailure::new("presence"))
        }
    }

    fn relay_error(&self, _: String) -> HostFailure {
        HostFailure::new("relay")
    }
    fn endpoint_error(&self) -> HostFailure {
        HostFailure::new("endpoint")
    }
    async fn drain(&self) {
        // A Guest exit has already recorded its cause before cancelling the host.
        self.node.services.stop(SandboxStop::HostFailure);
    }
    async fn unregister(&self, _: Option<&String>, failure: Option<&mut HostFailure>) {
        // A slow API must not delay the safe diagnostic sent to the Guest.
        let report = async {
            if let Some(error) = failure {
                error.report().await;
            }
        };
        tokio::join!(report, self.withdraw());
    }
}

#[cfg(test)]
mod tests;
