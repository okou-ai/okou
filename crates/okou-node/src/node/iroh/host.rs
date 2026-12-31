//! Shared inbound transport for V3 hosts. The owner
//! supplies relay configuration and decides how to request fresh credentials.

use std::sync::Arc;
use std::time::Duration;

use futures_util::stream::{self, BoxStream, StreamExt};
use iroh::{Endpoint, Watcher};
use tokio_util::sync::CancellationToken;

use super::endpoint::{
    IrohEndpointConfig, apply_relay_urls, build_endpoint, connected_relay_index,
    endpoint_direct_addrs, normalized_relay_urls, ordered_host_relay_urls, validate_relay_url,
    wait_relay_auth_failure, wait_relay_online,
};
use super::identity::{IrohIdentity, IrohTransportRegistration, RelayStatus};
use super::server::{IrohServerHandle, spawn_server};
use crate::node::context::{NodeContext, NodeKind};

#[cfg(test)]
mod tests;

pub(crate) enum HostEvent {
    AddressChanged,
    RefreshCredentials,
}

pub(crate) struct IrohHost {
    identity: IrohIdentity,
    node: Arc<NodeContext>,
    server: IrohServerHandle,
    loopback: Option<tokio_util::task::AbortOnDropHandle<()>>,
    shutdown: CancellationToken,
    config: IrohEndpointConfig,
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
        node: Arc<NodeContext>,
        shutdown: CancellationToken,
    ) -> Result<Self, String> {
        let mut host = Self::bind(IrohIdentity::ephemeral(), node, shutdown).await?;
        host.loopback = super::loopback::start(
            host.node.clone(),
            host.identity.clone(),
            host.shutdown.clone(),
        )
        .await;
        Ok(host)
    }

    // Only start() installs the device loopback listener.
    pub(crate) async fn bind(
        identity: IrohIdentity,
        node: Arc<NodeContext>,
        shutdown: CancellationToken,
    ) -> Result<Self, String> {
        Self::bind_with(identity, node, shutdown, IrohEndpointConfig::default()).await
    }

    pub(crate) async fn bind_with(
        identity: IrohIdentity,
        node: Arc<NodeContext>,
        shutdown: CancellationToken,
        mut config: IrohEndpointConfig,
    ) -> Result<Self, String> {
        config.accept_inbound = true;
        config.relay_urls = normalized_relay_urls(&config.relay_urls)?;
        let endpoint = build_endpoint(&identity, &config)
            .await
            .map_err(|err| format!("Failed to start iroh endpoint: {err}"))?;
        node.update_state(|state| state.endpoint_id = Some(identity.endpoint_id_hex()));
        let server = spawn_server(endpoint.clone(), node.clone(), shutdown.clone());
        Ok(Self {
            identity,
            node,
            server,
            loopback: None,
            shutdown,
            config,
            refresh_pending: false,
            events: events(endpoint, false),
        })
    }

    pub(crate) fn endpoint_id(&self) -> String {
        self.identity.endpoint_id_hex()
    }

    pub(crate) async fn network_change(&mut self) {
        self.server.endpoint().network_change().await;
    }

    pub(crate) async fn registration(
        &mut self,
        installation_id: &str,
    ) -> IrohTransportRegistration {
        let endpoint = self.server.endpoint();
        let direct_addrs = endpoint_direct_addrs(&endpoint).await;
        let relay_urls = ordered_host_relay_urls(&endpoint, &self.config.relay_urls);
        IrohTransportRegistration {
            relay_status: (self.node.kind == NodeKind::Sandbox).then(|| RelayStatus {
                connected_index: connected_relay_index(&endpoint, &relay_urls),
            }),
            relay_urls,
            direct_addrs,
            ..self.identity.registration(installation_id)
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
        let initial = self.config.relay_urls.is_empty();
        let previous = self.server.endpoint();
        let renew =
            self.refresh_pending && token.is_some() && token != self.config.relay_auth_token;
        if renew {
            // iroh caches a relay actor's credentials across removal. Start
            // accepting on the same identity before retiring the old listener.
            let endpoint = build_endpoint(
                &self.identity,
                &IrohEndpointConfig {
                    relay_urls: urls.clone(),
                    relay_auth_token: token.clone(),
                    ..self.config
                },
            )
            .await?;
            let server = spawn_server(endpoint.clone(), self.node.clone(), self.shutdown.clone());
            self.events = events(endpoint, true);
            let old = std::mem::replace(&mut self.server, server);
            old.retire(&self.node.tunnel_tasks);
            self.refresh_pending = false;
            self.config.relay_auth_token = token;
        } else {
            let additions: Vec<_> = urls
                .iter()
                .filter(|url| !self.config.relay_urls.contains(url))
                .cloned()
                .collect();
            if additions.is_empty() && urls.len() == self.config.relay_urls.len() {
                return Ok(false);
            }
            // Add before removing so iroh can switch homes on live sessions.
            if !additions.is_empty() {
                apply_relay_urls(&previous, &additions, token.as_deref()).await?;
                self.config.relay_auth_token = token;
            }
        }
        // Retired endpoints may still carry direct sessions. Stop their
        // relay connections so they cannot compete for the same identity.
        for url in &self.config.relay_urls {
            if renew || !urls.contains(url) {
                previous
                    .remove_relay(&validate_relay_url(url)?.into())
                    .await;
            }
        }
        self.config.relay_urls = urls;
        if initial || renew {
            let _ = wait_relay_online(&self.server.endpoint(), online_timeout).await;
        }
        Ok(true)
    }

    pub(crate) async fn shutdown_and_wait(self) {
        self.shutdown.cancel();
        self.node.shutdown();
        let tasks = &self.node.tunnel_tasks;
        self.server.retire(tasks);
        if let Some(loopback) = self.loopback {
            let _ = loopback.await;
        }
        tasks.close();
        tasks.wait().await;
    }

    pub(crate) async fn shutdown(self) {
        // The Run owns the sandbox token and bounds its drain to one second.
        // Cancelling it on host failure would also signal Run exit to retired listeners.
        if self.node.kind != NodeKind::Sandbox {
            self.shutdown.cancel();
        } else if self.shutdown.is_cancelled() {
            return self.shutdown_and_wait().await;
        }
        let endpoint = self.server.endpoint();
        self.server.shutdown().await;
        if let Some(loopback) = self.loopback {
            let _ = loopback.await;
        }
        let _ = tokio::time::timeout(Duration::from_secs(2), endpoint.close()).await;
    }
}
