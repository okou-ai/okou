//! Assignment-bound guest RPC, remote usage, SSH, Tailscale, and VNC services.

pub mod app_state;
mod authority_invalidation;
mod authority_request;
mod authority_response;
mod cloudflare;
mod connector_accounts;
pub mod debug_events;
mod destination;
mod diagnostics;
pub mod guest_rpc;
mod native;
pub mod run_usage;
pub mod ssh;
pub mod tailscale;
mod tls;
pub mod vnc;

/// Initialization failure confined to remote authority clients.
#[derive(Debug, thiserror::Error)]
pub enum RemoteInitError {
    #[error("SSH authority client initialization failed")]
    SshAuthority,
    #[error("SSH Access TLS initialization failed")]
    SshAccessTls,
    #[error("VNC authority client initialization failed")]
    VncAuthority,
}

#[cfg(test)]
mod test_fixtures;
