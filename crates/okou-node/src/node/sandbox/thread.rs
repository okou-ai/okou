//! A Thread has one ephemeral host. Only the Guest knows the service map.
use super::{Node, Publication, Registration};
use crate::directories::DirectoryBrowser;
use crate::node::{
    context::{NodeContext, NodeContextOptions, NodeKind},
    iroh::{
        host::{HostEvent, IrohHost},
        identity::{IrohIdentity, IrohTransportRegistration},
    },
    ticket::{PublicKeySet, TicketClaims, TicketKeys, now_unix, parse_key_set},
};
use ably_subscriber::SubscribeConfig;
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{io::AsyncWriteExt, sync::watch};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

fn new_epoch() -> Value {
    json!({"epoch": Uuid::new_v4().simple().to_string()})
}

struct Local {
    agent_port: Option<u16>,
    context: bool,
    cancelled: CancellationToken,
}

pub(crate) struct Services {
    pub(super) dispatch: Dispatch,
    subject: String,
    pub(super) stopped: CancellationToken,
    local: Mutex<HashMap<String, Arc<Local>>>,
    epoch: watch::Sender<Value>,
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
                local: Mutex::default(),
                epoch: watch::channel(new_epoch()).0,
            })
        })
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
        // Fence even unused tickets minted before this publication. No clocks,
        // service names or port inventory cross the presence boundary.
        self.epoch.send_replace(new_epoch());
        Ok(Owner {
            services: self.clone(),
            local,
        })
    }

    pub(crate) fn resolve(
        &self,
        claims: &TicketClaims,
    ) -> Option<(Publication, CancellationToken)> {
        let [target] = claims.scope.as_slice() else {
            return None;
        };
        let binding = claims.thread.as_ref()?;
        let entries = self.local.lock().ok()?;
        let local = entries.get(target)?;
        if local.cancelled.is_cancelled()
            || binding.run_id != self.dispatch.run_id
            || self.epoch.borrow().get("epoch")?.as_str()? != binding.epoch.simple().to_string()
        {
            return None;
        }
        Some((
            Publication {
                run_id: self.dispatch.run_id,
                subject: self.subject.clone(),
                targets: vec![target.clone()],
                agent_port: local.agent_port,
                context: local
                    .context
                    .then(|| format!("/tmp/okou-context-{}.sock", self.dispatch.run_id)),
                endpoint_id: None,
                transport_path: None,
            },
            local.cancelled.clone(),
        ))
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

    async fn register(
        &self,
        services: &Services,
        transport: &IrohTransportRegistration,
    ) -> Result<Registered, HostFailure> {
        let reply: Registered = self
            .v3("register", json!({"irohTransport":transport}))
            .await?;
        if reply.run_id != self.run_id
            || reply.node_id != services.dispatch.chat_thread_id
            || reply.subject != services.subject
            || reply.v3_channel.is_empty()
            || reply.iroh_relays.is_empty()
            || reply.iroh_relay_token.is_empty()
        {
            return Err(HostFailure::new("assignment"));
        }
        Ok(reply)
    }

    async fn refresh(
        &self,
        host: &mut IrohHost,
        services: &Services,
        binding: &str,
        mut published: IrohTransportRegistration,
        mut current: Registered,
    ) -> Result<(), HostFailure> {
        loop {
            let changed = host
                .configure(
                    &current.iroh_relays,
                    Some(current.iroh_relay_token),
                    Duration::from_secs(2),
                )
                .await
                .map_err(|_| HostFailure::new("relay"))?;
            let mut event = if changed {
                HostEvent::AddressChanged
            } else {
                host.next_event()
                    .await
                    .ok_or(HostFailure::new("endpoint"))?
            };
            loop {
                let next = host.registration(binding).await;
                if matches!(event, HostEvent::RefreshCredentials)
                    || next.direct_addrs != published.direct_addrs
                    || next.relay_urls != published.relay_urls
                {
                    published = next;
                    break;
                }
                event = host
                    .next_event()
                    .await
                    .ok_or(HostFailure::new("endpoint"))?;
            }
            let next = self
                .register(services, &published)
                .await
                .map_err(|err| HostFailure {
                    stage: "refresh",
                    ..err
                })?;
            if next.v3_channel != current.v3_channel {
                return Err(HostFailure::new("assignment"));
            }
            current = next;
        }
    }

    pub(super) async fn host_thread(self: &Arc<Self>, services: Arc<Services>) {
        let thread_id = services.dispatch.chat_thread_id;
        let assignment = &services.dispatch.node_assignment;
        let binding = format!(
            "thread:{thread_id}:{}:{}:{}",
            self.run_id, assignment.runner_id, assignment.heartbeat_generation
        );
        let identity = IrohIdentity::ephemeral();
        let endpoint_id = identity.endpoint_id_hex();
        let proof_timestamp = now_unix();
        let initial = IrohTransportRegistration {
            endpoint_id: endpoint_id.clone(),
            endpoint_proof: identity.sign_endpoint_proof(&binding, proof_timestamp),
            proof_timestamp,
            direct_addrs: vec![],
            relay_urls: vec![],
        };
        let start = async {
            let registered = self.register(&services, &initial).await?;
            let ctx = NodeContext::new(NodeContextOptions {
                kind: NodeKind::Sandbox,
                desktop_version: None,
                keys: TicketKeys::from_keys_url(
                    format!("{}/api/node-tunnel/keys", self.base),
                    parse_key_set(&registered.keys),
                ),
                directories: Arc::new(DirectoryBrowser::new("/".into())),
                node_id: Some(thread_id.to_string()),
            });
            ctx.thread_services
                .set(services.clone())
                .map_err(|_| HostFailure::new("bind"))?;
            let host = IrohHost::bind(identity, ctx.clone(), services.stopped.child_token())
                .await
                .map_err(|_| HostFailure::new("bind"))?;
            Ok::<_, HostFailure>((registered, ctx, host))
        };
        let unregister = self.v3::<Value>("unregister", json!({"endpointId":endpoint_id}));
        let (registered, ctx, mut host) = match start.await {
            Ok(state) => state,
            Err(error) => {
                services.stopped.cancel();
                let _ = tokio::join!(error.report(), unregister);
                return;
            }
        };
        let presence = self.presence(
            registered.v3_channel.clone(),
            endpoint_id,
            services.epoch.subscribe(),
        );
        let result = tokio::select! {
            result = self.refresh(&mut host,&services,&binding, initial, registered) => result,
            result = presence => result,
            _ = self.shutdown.cancelled() => Ok(()),
        };
        ctx.shutdown();
        services.stopped.cancel();
        // Never wait for QUIC drain or API withdrawal to revoke local access.
        let report = async {
            if let Err(error) = result {
                error.report().await;
            }
        };
        let (_, withdrawn, _) = tokio::join!(host.shutdown(), unregister, report);
        if let Err(error) = withdrawn {
            tracing::warn!(%error, "Thread withdrawal failed");
        }
    }

    async fn presence(
        self: &Arc<Self>,
        channel: String,
        endpoint_id: String,
        epoch: watch::Receiver<Value>,
    ) -> Result<(), HostFailure> {
        let node = self.clone();
        let mut config = SubscribeConfig::new(
            Box::new(move || {
                let node = node.clone();
                let body = json!({"endpointId":endpoint_id});
                Box::pin(async move { Ok(node.v3("realtime-token", body).await?) })
            }),
            channel,
        );
        // The signed request supplies its own authorization through the Runner proxy.
        config.token_user_agent = Some("okou-node".into());
        config.enter_presence = true;
        config.presence_data = Some(epoch);
        let mut subscription =
            ably_subscriber::subscribe(config)
                .await
                .map_err(|err| match err {
                    ably_subscriber::Error::TokenFetch(error) => error
                        .downcast::<HostFailure>()
                        .map(|failure| *failure)
                        .unwrap_or_else(|_| HostFailure::new("realtime-token")),
                    ably_subscriber::Error::Http(error) => HostFailure::http("exchange", &error),
                    _ => HostFailure::new("presence"),
                })?;
        while subscription.next().await.is_some() {}
        Err(HostFailure::new("presence"))
    }
}

#[cfg(test)]
mod tests;
