//! Shared inbound transport for standalone and Desktop hosts. The owner
//! supplies relay configuration and decides how to request fresh credentials.

use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use futures_util::stream::{self, BoxStream, StreamExt};
use iroh::{Endpoint, Watcher};
use tokio_util::sync::CancellationToken;

use super::endpoint::{
    IrohEndpointConfig, apply_relay_urls, build_endpoint, endpoint_direct_addrs,
    normalized_relay_urls, ordered_host_relay_urls, validate_relay_url, wait_relay_auth_failure,
    wait_relay_online,
};
use super::identity::{IrohIdentity, IrohTransportRegistration};
use super::server::{IrohServerHandle, spawn_server};
use crate::node::context::NodeContext;
use crate::node::ticket::now_unix;

pub(crate) enum HostEvent {
    AddressChanged,
    RefreshCredentials,
}

pub(crate) struct IrohHost {
    identity: IrohIdentity,
    node: Arc<NodeContext>,
    server: IrohServerHandle,
    shutdown: CancellationToken,
    relay_urls: Vec<String>,
    relay_token: Option<String>,
    refresh_pending: bool,
    events: BoxStream<'static, HostEvent>,
}

fn events(endpoint: Endpoint, renewed: bool) -> BoxStream<'static, HostEvent> {
    let addresses = endpoint
        .watch_addr()
        .stream()
        .skip(1)
        .map(|_| HostEvent::AddressChanged);
    // One rejection per endpoint. Only rearm after the replacement has
    // connected, so a bad replacement token cannot start a refresh loop.
    let rejection = stream::once(async move {
        if renewed {
            endpoint.online().await;
        }
        wait_relay_auth_failure(&endpoint)
            .await
            .map(|_| HostEvent::RefreshCredentials)
    })
    .filter_map(std::future::ready);
    stream::select(addresses, rejection).boxed()
}

impl IrohHost {
    pub(crate) async fn start(
        path: &Path,
        node: Arc<NodeContext>,
        shutdown: CancellationToken,
    ) -> Result<Self, String> {
        let identity = IrohIdentity::load_or_create(path)
            .map_err(|err| format!("Failed to initialize iroh identity: {err}"))?;
        let host = Self::bind(identity, node, shutdown).await?;
        super::loopback::start(
            host.node.clone(),
            host.identity.clone(),
            host.shutdown.clone(),
        );
        Ok(host)
    }

    // Sandbox hosts never start the device loopback listener.
    pub(crate) async fn bind(
        identity: IrohIdentity,
        node: Arc<NodeContext>,
        shutdown: CancellationToken,
    ) -> Result<Self, String> {
        let endpoint = build_endpoint(
            &identity,
            &IrohEndpointConfig {
                accept_inbound: true,
                ..Default::default()
            },
        )
        .await
        .map_err(|err| format!("Failed to start iroh endpoint: {err}"))?;
        node.update_state(|state| state.endpoint_id = Some(identity.endpoint_id_hex()));
        let server = spawn_server(endpoint.clone(), node.clone(), shutdown.clone());
        Ok(Self {
            identity,
            node,
            server,
            shutdown,
            relay_urls: Vec::new(),
            relay_token: None,
            refresh_pending: false,
            events: events(endpoint, false),
        })
    }

    pub(crate) fn endpoint_id(&self) -> String {
        self.identity.endpoint_id_hex()
    }

    pub(crate) async fn registration(
        &mut self,
        installation_id: &str,
    ) -> IrohTransportRegistration {
        let endpoint = self.server.endpoint();
        let direct_addrs = endpoint_direct_addrs(&endpoint).await;
        let proof_timestamp = now_unix();
        IrohTransportRegistration {
            endpoint_id: self.endpoint_id(),
            endpoint_proof: self
                .identity
                .sign_endpoint_proof(installation_id, proof_timestamp),
            proof_timestamp,
            relay_urls: ordered_host_relay_urls(&endpoint, &self.relay_urls),
            direct_addrs,
        }
    }

    pub(crate) async fn next_event(&mut self) -> Option<HostEvent> {
        let event = self.events.next().await?;
        if matches!(event, HostEvent::RefreshCredentials) {
            self.refresh_pending = true;
        }
        Some(event)
    }

    pub(crate) async fn configure(
        &mut self,
        urls: &[String],
        token: Option<String>,
        online_timeout: Duration,
    ) -> Result<bool, String> {
        if urls.is_empty() {
            return Ok(false);
        }
        let urls = normalized_relay_urls(urls)?;
        let token = token.filter(|value| !value.is_empty());
        let initial = self.relay_urls.is_empty();
        let previous = self.server.endpoint();
        let renew = self.refresh_pending && token.is_some() && token != self.relay_token;
        if renew {
            // iroh caches a relay actor's credentials across removal. Start
            // accepting on the same identity before retiring the old listener.
            let endpoint = build_endpoint(
                &self.identity,
                &IrohEndpointConfig {
                    accept_inbound: true,
                    relay_urls: urls.clone(),
                    relay_auth_token: token.clone(),
                    ..Default::default()
                },
            )
            .await?;
            let server = spawn_server(endpoint.clone(), self.node.clone(), self.shutdown.clone());
            self.events = events(endpoint, true);
            let old = std::mem::replace(&mut self.server, server);
            old.shutdown().await;
            self.refresh_pending = false;
            self.relay_token = token;
        } else {
            let additions: Vec<_> = urls
                .iter()
                .filter(|url| !self.relay_urls.contains(url))
                .cloned()
                .collect();
            if additions.is_empty() && urls.len() == self.relay_urls.len() {
                return Ok(false);
            }
            // Add before removing so iroh can switch homes on live sessions.
            if !additions.is_empty() {
                apply_relay_urls(&previous, &additions, token.as_deref()).await?;
                self.relay_token = token;
            }
        }
        // Retired endpoints may still carry direct sessions. Stop their
        // relay connections so they cannot compete for the same identity.
        for url in &self.relay_urls {
            if renew || !urls.contains(url) {
                previous
                    .remove_relay(&validate_relay_url(url)?.into())
                    .await;
            }
        }
        self.relay_urls = urls;
        if initial || renew {
            let _ = wait_relay_online(&self.server.endpoint(), online_timeout).await;
        }
        Ok(true)
    }

    pub(crate) async fn shutdown(self) {
        self.shutdown.cancel();
        let endpoint = self.server.endpoint();
        self.server.shutdown().await;
        let _ = tokio::time::timeout(Duration::from_secs(2), endpoint.close()).await;
    }
}
