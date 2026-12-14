//! Resident node: one loopback port serving the tunnel (`/v2/tunnel`), the
//! `svc:meta|fs|exec` services, and TCP forwarding.
//! Contract: `docs/node-tunnel-protocol.md`.

pub(crate) mod carrier;
pub mod context;
pub mod control;
pub(crate) mod desktop;
pub mod exec;
pub mod exec_codec;
pub mod exec_job;
mod exec_preview;
pub mod frame;
pub mod fs_search;
pub mod http;

pub mod link_relay;
pub(crate) mod link_webrtc;
pub mod link_ws;
pub(crate) mod mux;
pub mod pipe;
pub mod policy;
pub(crate) mod process_group;
mod registry;
mod resources;
pub mod sandbox;
mod sandbox_client;
pub mod server;
pub mod services;
pub mod session;
pub mod shell;
mod terminal;
pub mod ticket;
pub(crate) mod wake;
pub mod worker;

/// Advertised in host registration so the API only issues tunnel wakes and
/// tickets to nodes that speak protocol v2.
pub const NODE_TUNNEL_CAPABILITY: &str = "node.tunnel.v2";
