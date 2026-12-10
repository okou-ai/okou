//! Resolve each provider destination once, pin the dial, and verify TLS for its DNS name.

mod discovery;

use std::{
    io,
    pin::Pin,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    task::{Context, Poll},
    time::Duration,
};

use async_trait::async_trait;
use runner_browser::{ProxyLimits, ProxyStartupError, UpstreamConnector, UpstreamIo};
use rustls::pki_types::ServerName;
use tokio::{
    io::{AsyncRead, AsyncWrite, ReadBuf},
    net::TcpStream,
};
use tokio_rustls::{TlsConnector, client::TlsStream};
use tokio_tungstenite::{
    WebSocketStream, client_async_with_config, tungstenite::protocol::WebSocketConfig,
};
use tokio_util::sync::CancellationToken;
use url::Url;

use crate::destination::{self, Network};

const PROVIDER_DOMAIN: &str = "browser-use.com";
const UPGRADE_LIMIT: usize = 32 * 1024;

pub(super) struct ProductionUpstream {
    pub(super) network: Arc<dyn Network>,
    pub(super) tls: Arc<rustls::ClientConfig>,
}

struct ProviderUrl {
    url: Url,
    host: String,
    port: u16,
}

impl ProviderUrl {
    fn parse(raw: &str, allow_https: bool) -> Result<Self, ()> {
        let (scheme, rest) = raw.split_once("://").ok_or(())?;
        let discovery = allow_https && scheme.eq_ignore_ascii_case("https");
        let authority = rest.split(['/', '?', '#']).next().ok_or(())?;
        if (!discovery && !scheme.eq_ignore_ascii_case("wss"))
            || authority.is_empty()
            || !authority.is_ascii()
            || authority.contains('@')
            || raw
                .bytes()
                .any(|byte| byte.is_ascii_control() || byte == b'\\')
        {
            return Err(());
        }
        let url = Url::parse(raw).map_err(|_| ())?;
        let Some(url::Host::Domain(host)) = url.host() else {
            return Err(());
        };
        if url.fragment().is_some()
            || !destination::is_valid_host(host)
            || (host != PROVIDER_DOMAIN && !host.ends_with(".browser-use.com"))
        {
            return Err(());
        }
        let port = url
            .port_or_known_default()
            .filter(|&port| port != 0)
            .ok_or(())?;
        Ok(Self {
            host: host.to_owned(),
            url,
            port,
        })
    }
}

#[async_trait]
impl UpstreamConnector for ProductionUpstream {
    async fn connect(
        &self,
        cdp_url: &str,
        cancel: CancellationToken,
    ) -> Result<WebSocketStream<Box<dyn UpstreamIo>>, ProxyStartupError> {
        tokio::select! {
            biased;
            () = cancel.cancelled() => Err(ProxyStartupError::Cancelled),
            result = tokio::time::timeout(Duration::from_secs(15), self.connect_inner(cdp_url)) => {
                match result {
                    Ok(Ok(websocket)) => Ok(websocket),
                    Ok(Err(stage)) => {
                        tracing::warn!(stage, "Browser upstream connection failed");
                        Err(ProxyStartupError::UpstreamUnavailable)
                    }
                    Err(_) => {
                        tracing::warn!(stage = "timeout", "Browser upstream connection failed");
                        Err(ProxyStartupError::UpstreamUnavailable)
                    }
                }
            }
        }
    }
}

impl ProductionUpstream {
    async fn dial(&self, endpoint: &ProviderUrl) -> Result<TlsStream<TcpStream>, &'static str> {
        // Append a trailing dot so resolution stays absolute and skips search domains.
        let addresses = self
            .network
            .resolve(&format!("{}.", endpoint.host), endpoint.port)
            .await
            .map_err(|_| "dns_resolve")?;
        let address = destination::select_public_address(&addresses, endpoint.port)
            .ok_or("unsafe_address")?;
        let socket = self
            .network
            .connect(address)
            .await
            .map_err(|_| "tcp_connect")?;
        let name =
            ServerName::try_from(endpoint.host.clone()).map_err(|_| "invalid_server_name")?;
        TlsConnector::from(Arc::clone(&self.tls))
            .connect(name, socket)
            .await
            .map_err(|_| "tls_handshake")
    }

    async fn connect_inner(
        &self,
        raw: &str,
    ) -> Result<WebSocketStream<Box<dyn UpstreamIo>>, &'static str> {
        let mut endpoint = ProviderUrl::parse(raw, true).map_err(|()| "invalid_url")?;
        if endpoint.url.scheme() == "https" {
            let socket = self.dial(&endpoint).await?;
            let discovered = discovery::websocket_url(socket, &endpoint)
                .await
                .map_err(|()| "discovery")?;
            endpoint =
                ProviderUrl::parse(&discovered, false).map_err(|()| "invalid_discovery_url")?;
        }
        let socket = self.dial(&endpoint).await?;
        let upgraded = Arc::new(AtomicBool::new(false));
        let stream: Box<dyn UpstreamIo> = Box::new(UpgradeIo {
            socket,
            remaining: UPGRADE_LIMIT,
            upgraded: Arc::clone(&upgraded),
        });
        let limits = ProxyLimits::default();
        let config = WebSocketConfig::default()
            .read_buffer_size(16 * 1024)
            .write_buffer_size(0)
            .max_message_size(Some(limits.max_ws_message_bytes))
            .max_frame_size(Some(limits.max_ws_frame_bytes));
        // The Runner's existing safe_log_metadata filter excludes tungstenite
        // and rustls targets, including tungstenite's raw request trace.
        let (websocket, response) =
            client_async_with_config(endpoint.url.as_str(), stream, Some(config))
                .await
                .map_err(|_| "ws_upgrade")?;
        if response.headers().contains_key("sec-websocket-extensions") {
            return Err("ws_unsolicited_extensions");
        }
        upgraded.store(true, Ordering::Release);
        Ok(websocket)
    }
}

/// Bound the HTTP upgrade before handing subsequent reads to the WebSocket codec.
struct UpgradeIo {
    socket: TlsStream<TcpStream>,
    remaining: usize,
    upgraded: Arc<AtomicBool>,
}

impl AsyncRead for UpgradeIo {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buffer: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        if self.upgraded.load(Ordering::Acquire) || buffer.remaining() == 0 {
            return Pin::new(&mut self.socket).poll_read(cx, buffer);
        }
        if self.remaining == 0 {
            return Poll::Ready(Err(io::Error::from(io::ErrorKind::InvalidData)));
        }
        let len = self.remaining.min(buffer.remaining());
        let mut limited = ReadBuf::new(buffer.initialize_unfilled_to(len));
        std::task::ready!(Pin::new(&mut self.socket).poll_read(cx, &mut limited))?;
        let read = limited.filled().len();
        buffer.advance(read);
        self.remaining -= read;
        Poll::Ready(Ok(()))
    }
}

impl AsyncWrite for UpgradeIo {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        data: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.socket).poll_write(cx, data)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.socket).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.socket).poll_shutdown(cx)
    }
}
