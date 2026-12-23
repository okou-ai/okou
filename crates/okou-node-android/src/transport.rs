//! A viewer owns both ends of its own lifetime: no shared endpoint, keys or
//! connection pool. Only the runtime and the iroh implementation are shared.
use std::{error::Error, sync::Arc};

use iroh::{
    Endpoint,
    endpoint::{Connection, RecvStream, SendStream, VarInt},
};
use okou_node::node::{
    embedded::{Handlers, Host},
    iroh::{
        TUNNEL_V3_ALPN,
        endpoint::{IrohEndpointConfig, build_endpoint, build_endpoint_addr},
        identity::IrohIdentity,
    },
    ticket::TicketKeys,
};
use serde::Deserialize;
use tokio::sync::Mutex;

use crate::host::{HostHandle, HostIdentity};

pub type Result<T> = std::result::Result<T, Box<dyn Error + Send + Sync>>;

/// Only transport hints from the authenticated control offer cross JNI.
/// Session tickets, operation grants and the V3 client stay in Kotlin.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Target {
    endpoint_id: String,
    relay_urls: Vec<String>,
    relay_token: Option<String>,
    direct_addrs: Vec<String>,
}

pub struct Viewer {
    pub endpoint: Endpoint,
    pub connection: Connection,
}

impl Viewer {
    pub async fn connect(offer: &[u8]) -> Result<Self> {
        let target: Target = serde_json::from_slice(offer)?;
        let peer = target.endpoint_id.parse()?;
        let addr = build_endpoint_addr(peer, &target.relay_urls, &target.direct_addrs)?;
        let config = IrohEndpointConfig {
            relay_urls: target.relay_urls,
            relay_auth_token: target.relay_token,
            ..Default::default()
        };
        let endpoint = build_endpoint(&IrohIdentity::ephemeral(), &config).await?;
        let connection = endpoint.connect(addr, TUNNEL_V3_ALPN).await?;
        if connection.remote_id() != peer {
            return Err("Unexpected computer identity".into());
        }
        Ok(Self {
            endpoint,
            connection,
        })
    }

    pub async fn open(&self) -> Result<Stream> {
        let (tx, rx) = self.connection.open_bi().await?;
        Ok(Stream {
            tx: Mutex::new(tx),
            rx: Mutex::new(rx),
        })
    }

    pub fn path(&self) -> Option<[i64; 2]> {
        let paths = self.connection.paths();
        let path = paths.iter().find(|p| p.is_selected())?;
        if !path.is_ip() && !path.is_relay() {
            return None;
        }
        Some([i64::from(path.is_ip()), path.rtt().as_millis() as i64])
    }

    pub async fn close(&self) {
        self.connection.close(VarInt::from_u32(0), b"");
        self.endpoint.close().await;
    }
}

/// A blocked receive must not prevent terminal input or clipboard writes.
pub struct Stream {
    pub tx: Mutex<SendStream>,
    rx: Mutex<RecvStream>,
}

impl Stream {
    pub async fn read(&self, size: usize, exact: bool) -> Result<Option<Vec<u8>>> {
        let mut bytes = vec![0; size];
        let mut rx = self.rx.lock().await;
        if exact {
            rx.read_exact(&mut bytes).await?;
        } else if let Some(length) = rx.read(&mut bytes).await? {
            bytes.truncate(length);
        } else {
            return Ok(None);
        }
        Ok(Some(bytes))
    }
}

pub enum Resource {
    Viewer(Arc<Viewer>),
    Stream(Arc<Stream>),
    HostIdentity(Box<HostIdentity>),
    Host(Arc<HostHandle>),
    Probe(Box<Host>),
}

impl Resource {
    pub async fn close(self) {
        match self {
            Self::Viewer(viewer) => viewer.close().await,
            Self::Stream(_) | Self::HostIdentity(_) => {}
            Self::Host(host) => host.shutdown().await,
            Self::Probe(host) => host.shutdown().await,
        }
    }
}

/// Only the device test declares the matching host entry point. No API
/// credentials, trusted ticket keys, presence grants or handlers are supplied.
pub async fn probe() -> Result<(Host, Vec<u8>)> {
    let mut host = Host::start(
        IrohIdentity::ephemeral(),
        "android-probe".into(),
        "android-probe".into(),
        TicketKeys::from_static(Default::default()),
        IrohEndpointConfig {
            bind_addr: Some("127.0.0.1:0".parse()?),
            ..Default::default()
        },
        Handlers::default(),
    )
    .await?;
    let registration = host.registration("android-probe").await;
    let target = serde_json::json!({
        "endpointId": registration.endpoint_id,
        "directAddrs": registration.direct_addrs,
        "relayUrls": [],
    });
    Ok((host, serde_json::to_vec(&target)?))
}
