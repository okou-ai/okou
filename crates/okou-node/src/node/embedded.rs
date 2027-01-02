//! In-process Android host for one registration. The app makes authenticated
//! API calls. Rust owns the ephemeral transport, presence and V3 sessions.

use std::io;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use futures_util::future::BoxFuture;
use serde_json::Value;
use tokio::net::TcpStream;
use tokio::sync::{mpsc, oneshot, watch};
use tokio::time::timeout;
use tokio_util::sync::DropGuard;
use tokio_util::task::AbortOnDropHandle;

use super::context::{NodeContext, NodeContextOptions, NodeKind};
use super::frame::{Control, write_json};
use super::iroh::endpoint::IrohEndpointConfig;
use super::iroh::host::{HostEvent, IrohHost};
use super::iroh::identity::{IrohIdentity, IrohTransportRegistration};
use super::iroh::stream::IrohBiStream;
use super::registry::Target;
use super::session::{TARGET_CONNECT_TIMEOUT, reject};
use super::ticket::{SCOPE_FS, SCOPE_TCP, TicketKeys, now_unix};
use super::v3_presence;
use crate::directories::DirectoryBrowser;

/// Serve one file request within the app's current selection. Keep resources
/// in the future so revocation or a peer cancelling its response releases them.
pub trait Files: Send + Sync {
    fn supports_feature(&self, feature: &str) -> bool {
        feature != "transfer"
    }

    fn serve(
        &self,
        stream: IrohBiStream,
        access_deadline: Option<u64>,
    ) -> BoxFuture<'_, io::Result<()>>;
}

/// Authorize the exact destination and connect on the approved Android network.
/// Cancellation must release any pending connection.
pub trait Tcp: Send + Sync {
    fn connect(&self, address: SocketAddr) -> BoxFuture<'_, io::Result<TcpStream>>;
}

#[derive(Default)]
pub struct Handlers {
    pub files: Option<Box<dyn Files>>,
    pub tcp: Option<Box<dyn Tcp>>,
}

impl Handlers {
    pub(super) fn services(&self) -> Vec<&'static str> {
        let mut services = Vec::new();
        if self.files.is_some() {
            services.push(SCOPE_FS);
        }
        if self.tcp.is_some() {
            services.push(SCOPE_TCP);
        }
        services
    }

    // The V3 policy has already checked the signed operation. Never fall
    // through to the desktop dispatcher, even for a valid broader ticket.
    pub(super) async fn serve(
        &self,
        target: Target<'_>,
        mut stream: IrohBiStream,
        access_deadline: Option<u64>,
    ) -> io::Result<()> {
        match target {
            Target::Service(SCOPE_FS) if let Some(files) = &self.files => {
                write_json(&mut stream, &Control::Opened).await?;
                // A provider lookup can block without polling either half of the stream.
                let stopped = stream.writer().stopped();
                return tokio::select! {
                    biased;
                    _ = stopped => Ok(()),
                    result = files.serve(stream, access_deadline) => result,
                };
            }
            Target::Tcp { host, port }
                if let Some(tcp) = &self.tcp
                    && let Ok(ip) = host.parse() =>
            {
                let connect = tcp.connect(SocketAddr::new(ip, port));
                match timeout(TARGET_CONNECT_TIMEOUT, connect).await {
                    Ok(Ok(mut socket)) => {
                        write_json(&mut stream, &Control::Opened).await?;
                        tokio::io::copy_bidirectional(&mut stream, &mut socket).await?;
                    }
                    Ok(Err(_)) => {
                        reject(&mut stream, "refused", "Connection refused").await;
                    }
                    Err(_) => {
                        reject(&mut stream, "timeout", "Connection timed out").await;
                    }
                }
            }
            _ => {
                reject(&mut stream, "policy_denied", "Operation unavailable").await;
            }
        }
        Ok(())
    }
}

/// The app replies with the authenticated API response for this registration.
/// Drop the reply sender on transient failure. If the API rejects this host's
/// authority, immediately call [Host::shutdown] to end active streams.
pub enum Event {
    AddressChanged,
    RefreshCredentials,
    Ready,
    Offline,
    AccessChanged,
    ActiveSessions(usize),
    RealtimeToken(oneshot::Sender<Value>),
    Access(oneshot::Sender<Value>),
}

pub struct Host {
    transport: IrohHost,
    requests: mpsc::Receiver<v3_presence::Request>,
    presence: Option<AbortOnDropHandle<()>>,
    sessions: watch::Receiver<usize>,
    _stop: DropGuard,
}

impl Host {
    /// Register an [ephemeral identity](IrohIdentity::ephemeral) using
    /// [its proof](IrohIdentity::registration) before calling this method.
    /// Supply the registered node ID, presence channel and relay configuration.
    /// The endpoint always accepts inbound V3 sessions. Set `relay_only` when
    /// the app lacks permission for direct traffic.
    pub async fn start(
        identity: IrohIdentity,
        node_id: String,
        channel: String,
        keys: Arc<TicketKeys>,
        config: IrohEndpointConfig,
        handlers: Handlers,
    ) -> Result<Self, String> {
        Self::bind(
            identity,
            node_id,
            keys,
            config,
            handlers,
            v3_presence::Client::start(channel),
        )
        .await
    }

    pub(super) async fn bind(
        identity: IrohIdentity,
        node_id: String,
        keys: Arc<TicketKeys>,
        config: IrohEndpointConfig,
        handlers: Handlers,
        (client, requests, presence): v3_presence::Subscription,
    ) -> Result<Self, String> {
        let node = NodeContext::with_handlers(
            NodeContextOptions {
                kind: NodeKind::Android,
                node_id: Some(node_id),
                keys,
                desktop_version: None,
                directories: Arc::new(DirectoryBrowser::new(Default::default())),
            },
            Arc::new(now_unix),
            handlers,
        );
        node.set_v3(client);
        let sessions = node.updates.subscribe();
        let shutdown = node.shutdown.clone();
        let transport = IrohHost::bind_with(identity, node, shutdown.clone(), config).await?;
        Ok(Self {
            transport,
            requests,
            presence: Some(presence),
            sessions,
            _stop: shutdown.drop_guard(),
        })
    }

    /// Return the current transport hints and a fresh proof for a state update.
    /// Publish once after [Host::start], then on [Event::AddressChanged] and
    /// whenever [Host::configure_relays] returns `Ok(true)`.
    pub async fn registration(&mut self, installation_id: &str) -> IrohTransportRegistration {
        self.transport.registration(installation_id).await
    }

    /// Returns whether the relay configuration changed. The wait for a home
    /// relay can time out even when this method returns `Ok(true)`.
    pub async fn configure_relays(
        &mut self,
        urls: &[String],
        token: Option<String>,
        online_timeout: Duration,
    ) -> Result<bool, String> {
        self.transport.configure(urls, token, online_timeout).await
    }

    /// Notify the underlying iroh endpoint that Android network interfaces changed.
    pub async fn network_change(&mut self) {
        self.transport.network_change().await;
    }

    /// Drive this throughout the session, including during admission.
    /// Keep polling after [Event::Offline] while Ably reconnects. A permanent
    /// end of the subscription returns `None`. Then call [Host::shutdown].
    pub async fn next_event(&mut self) -> Option<Event> {
        loop {
            // NodeContext retains a request sender after presence exits.
            // Observe the task itself so a failed subscription ends the stream.
            let presence = self.presence.as_mut()?;
            tokio::select! {
                _ = presence => {
                    self.presence = None;
                    return None;
                }
                event = self.transport.next_event() => return Some(match event? {
                    HostEvent::AddressChanged => Event::AddressChanged,
                    HostEvent::RefreshCredentials => Event::RefreshCredentials,
                }),
                changed = self.sessions.changed() => {
                    changed.ok()?;
                    return Some(Event::ActiveSessions(*self.sessions.borrow_and_update()));
                }
                request = self.requests.recv() => {
                    let request = request?;
                    return Some(match request.route {
                        "realtime-token" => Event::RealtimeToken(request.reply),
                        "v3-access" => Event::Access(request.reply),
                        "v3Ready" => Event::Ready,
                        "v3Offline" => Event::Offline,
                        "accessChanged" => Event::AccessChanged,
                        // Desktop workspace sync and updates do not apply.
                        _ => continue,
                    });
                }
            }
        }
    }

    /// Wait for this host's listeners, sessions and handler futures to exit.
    pub async fn shutdown(mut self) {
        self.requests.close();
        self.transport.shutdown_and_wait().await;
        if let Some(presence) = self.presence {
            let _ = presence.await;
        }
    }
}
