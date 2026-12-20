//! A Thread has one ephemeral host. Only the Guest knows the service map.
use super::{Node, Publication, Registration};
use crate::directories::DirectoryBrowser;
use crate::node::{
    context::{NodeContext, NodeContextOptions, NodeKind},
    iroh::{
        host::IrohHost,
        identity::{IrohIdentity, IrohTransportRegistration},
    },
    ticket::{PublicKeySet, ThreadBinding, TicketClaims, TicketKeys, now_unix, parse_key_set},
};
use ably_subscriber::SubscribeConfig;
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex, OnceLock},
    time::Duration,
};
use tokio::sync::watch;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

struct Local {
    agent_port: Option<u16>,
    context: bool,
    cancelled: CancellationToken,
}

pub(crate) struct Services {
    run_id: Uuid,
    subject: OnceLock<String>,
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
    pub(super) fn new(run_id: Uuid) -> Arc<Self> {
        Arc::new(Self {
            run_id,
            subject: OnceLock::new(),
            local: Mutex::default(),
            epoch: watch::channel(Value::Null).0,
        })
    }

    pub(super) fn publish(
        self: &Arc<Self>,
        request: &Registration,
        targets: &[String],
    ) -> Result<Owner, String> {
        let mut entries = self.local.lock().map_err(|_| "Registry unavailable")?;
        if targets.iter().any(|target| entries.contains_key(target)) {
            return Err("Target already published".into());
        }
        let local = Arc::new(Local {
            agent_port: request.agent_port,
            context: request.context,
            cancelled: CancellationToken::new(),
        });
        for target in targets {
            entries.insert(target.clone(), local.clone());
        }
        // Fence even unused tickets minted before this publication. No clocks,
        // service names or port inventory cross the presence boundary.
        self.epoch
            .send_replace(json!({"epoch": Uuid::new_v4().simple().to_string()}));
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
        if binding.run_id != self.run_id
            || self.epoch.borrow().get("epoch")?.as_str()? != binding.epoch.simple().to_string()
        {
            return None;
        }
        Some((
            Publication {
                binding: Some(ThreadBinding {
                    run_id: self.run_id,
                    epoch: binding.epoch,
                }),
                subject: self.subject.get()?.clone(),
                targets: vec![target.clone()],
                agent_port: local.agent_port,
                context: local
                    .context
                    .then(|| format!("/tmp/okou-context-{}.sock", self.run_id)),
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

impl Node {
    // The proxy retains the signature. These fields construct the proof only;
    // registration verifies the signed assignment and returns the trusted subject.
    pub(super) fn dispatch(&self) -> Option<Dispatch> {
        let payload = self.token.strip_prefix("vm0_sandbox_")?.split('.').nth(1)?;
        let claims: Dispatch =
            serde_json::from_slice(&URL_SAFE_NO_PAD.decode(payload).ok()?).ok()?;
        (claims.run_id == self.run_id).then_some(claims)
    }

    async fn v3<T: DeserializeOwned>(&self, route: &str, body: Value) -> Result<T, String> {
        self.client
            .post(format!("{}/api/node-tunnel/v3/{route}", self.base))
            .bearer_auth(&self.token)
            .json(&body)
            .send()
            .await
            .and_then(reqwest::Response::error_for_status)
            .map_err(|_| format!("Thread {route} failed"))?
            .json()
            .await
            .map_err(|_| format!("Invalid Thread {route} response"))
    }

    pub(super) async fn host_thread(
        self: &Arc<Self>,
        services: Arc<Services>,
    ) -> Result<(), String> {
        let dispatch = self.dispatch().ok_or("Missing Thread assignment")?;
        let thread_id = dispatch.chat_thread_id;
        let assignment = dispatch.node_assignment;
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
        let run = async {
            let registered: Registered = self
                .v3("register", json!({"irohTransport":initial}))
                .await?;
            if registered.run_id != self.run_id
                || registered.node_id != thread_id
                || registered.subject.is_empty()
            {
                return Err("Wrong Thread assignment".into());
            }
            services
                .subject
                .set(registered.subject.clone())
                .map_err(|_| "Already registered")?;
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
                .map_err(|_| "Already serving")?;
            let mut host =
                IrohHost::bind(identity, ctx.clone(), self.shutdown.child_token()).await?;
            let serve = async {
                let mut current = registered;
                let channel = current.v3_channel.clone();
                let refresh = async {
                    loop {
                        if current.run_id != self.run_id
                            || current.node_id != thread_id
                            || Some(&current.subject) != services.subject.get()
                            || current.v3_channel != channel
                            || current.iroh_relays.is_empty()
                            || current.iroh_relay_token.is_empty()
                        {
                            return Err("Wrong Thread registration".to_string());
                        }
                        let changed = host
                            .configure(
                                &current.iroh_relays,
                                Some(current.iroh_relay_token),
                                Duration::from_secs(2),
                            )
                            .await?;
                        if !changed && host.next_event().await.is_none() {
                            return Err("Thread endpoint stopped".into());
                        }
                        current = self
                            .v3(
                                "register",
                                json!({"irohTransport":host.registration(&binding)}),
                            )
                            .await?;
                    }
                };
                tokio::select! {
                    result = refresh => result,
                    result = self.presence(channel.clone(),endpoint_id.clone(),services.epoch.subscribe()) => result,
                    _ = self.shutdown.cancelled() => Ok(()),
                }
            };
            let result = serve.await;
            ctx.shutdown();
            self.shutdown.cancel();
            host.shutdown().await;
            result
        };
        let result = run.await;
        let _ = self
            .v3::<Value>("unregister", json!({"endpointId":endpoint_id}))
            .await;
        result
    }

    async fn presence(
        self: &Arc<Self>,
        channel: String,
        endpoint_id: String,
        epoch: watch::Receiver<Value>,
    ) -> Result<(), String> {
        let node = self.clone();
        let mut config = SubscribeConfig::new(
            Box::new(move || {
                let node = node.clone();
                let body = json!({"endpointId":endpoint_id});
                Box::pin(async move { Ok(node.v3("realtime-token", body).await?) })
            }),
            channel,
        );
        config.enter_presence = true;
        config.presence_data = Some(epoch);
        let mut subscription = ably_subscriber::subscribe(config)
            .await
            .map_err(|_| "Thread presence unavailable")?;
        while subscription.next().await.is_some() {}
        Err("Thread presence ended".into())
    }
}
