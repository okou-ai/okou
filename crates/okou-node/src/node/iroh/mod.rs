//! Native `iroh` + QUIC transport (Okou Tunnel v3).
//!
//! Uses upstream `iroh` (`presets::Minimal`, zero n0 relays/DNS/PKARR, zero mesh)
//! and maps Okou Tunnel streams directly onto native QUIC bidirectional streams
//! with native QUIC flow control.

pub mod cli;
pub mod client;
pub mod endpoint;
pub(crate) mod host;
pub mod identity;
pub(crate) mod loopback;
#[cfg(feature = "dev-relay")]
pub mod relay_server;
pub mod server;
pub mod stream;

/// Native control handshake version.
pub const CONTROL_VERSION: u32 = 3;

/// Dedicated ALPN for Okou Tunnel v3 over native `iroh` QUIC.
pub const TUNNEL_V3_ALPN: &[u8] = b"okou/tunnel/3";

/// Host capability advertised when a node has an active `iroh` endpoint.
pub const NODE_TUNNEL_V3_CAPABILITY: &str = "node.tunnel.v3";
