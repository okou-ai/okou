//! Resident node services over iroh QUIC.
//! Contract: `docs/node-tunnel-protocol.md`.

pub mod chrome;
pub mod context;
pub mod control;
pub mod embedded;
pub mod exec;
pub mod exec_codec;
pub mod exec_job;
mod exec_preview;
pub mod files;
pub mod frame;
#[cfg(not(target_os = "android"))]
pub mod fs_search;
#[cfg(not(target_os = "android"))]
mod git;
pub(crate) mod host_runtime;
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
