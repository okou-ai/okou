//! Assignment-bound guest RPC, browser and usage services.

mod authority_invalidation;
mod authority_response;
pub mod browser;
mod connector_accounts;
pub mod debug_events;
mod destination;
pub mod guest_rpc;
pub mod run_usage;
pub mod subscription_usage;
mod tls;

/// Initialization failure confined to remote authority clients.
#[derive(Debug, thiserror::Error)]
pub enum RemoteInitError {
    #[error("Browser authority client initialization failed")]
    BrowserAuthority,
    #[error("Browser upstream TLS initialization failed")]
    BrowserTls,
}

#[cfg(test)]
mod test_fixtures;

/// Keep transport logs out of the runner sinks, including browser URLs and handshake data.
pub fn safe_log_metadata(metadata: &tracing::Metadata<'_>) -> bool {
    !["tungstenite", "tokio_tungstenite", "rustls", "tokio_rustls"]
        .iter()
        .any(|prefix| {
            metadata.target() == *prefix
                || metadata
                    .target()
                    .strip_prefix(prefix)
                    .is_some_and(|suffix| suffix.starts_with("::"))
        })
}
