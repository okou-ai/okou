//! Resident node: one loopback port serving the tunnel (`/v1/tunnel`), the
//! `svc:meta|fs|exec` services, and the legacy Desktop loopback endpoints.
//! Contract: `docs/node-tunnel-protocol.md`.

pub mod context;
pub mod control;
pub mod exec;
pub mod exec_codec;
pub mod exec_job;
pub mod frame;
pub mod fs_search;
pub mod http;
pub mod legacy;
pub mod link_relay;
pub mod link_ws;
pub mod server;
pub mod services;
pub mod session;
pub mod shell;
pub mod ticket;

/// Advertised in host registration so the API only issues tunnel wakes and
/// tickets to nodes that speak protocol v1.
pub const NODE_TUNNEL_CAPABILITY: &str = "node.tunnel.v1";
