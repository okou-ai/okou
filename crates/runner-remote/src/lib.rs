//! Assignment-bound guest RPC, Browser, remote usage, SSH, Tailscale, and VNC services.

mod audit;
mod authority_invalidation;
mod authority_request;
mod authority_response;
pub mod browser;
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
    #[error("Browser authority client initialization failed")]
    BrowserAuthority,
    #[error("Browser upstream TLS initialization failed")]
    BrowserTls,
    #[error("SSH authority client initialization failed")]
    SshAuthority,
    #[error("SSH Access TLS initialization failed")]
    SshAccessTls,
    #[error("VNC authority client initialization failed")]
    VncAuthority,
}

#[cfg(test)]
mod test_fixtures;
