//! Resident node services over iroh QUIC.
//! Contract: `docs/node-tunnel-protocol.md`.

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
pub mod iroh;

pub mod policy;
pub(crate) mod process_group;
mod registry;
mod resources;
pub mod sandbox;
mod sandbox_client;
pub mod screen;
pub mod services;
pub mod session;
pub mod shell;
mod terminal;
pub mod ticket;
pub(crate) mod v3_presence;
pub mod worker;
