//! Restore host-observed personal-provider auth failure classifications
//! (`ReconnectRequired` and `FirewallAuthFailed`) lost by CLI discovery or
//! bootstrap failures.

use std::path::Path;

use guest_contracts::diagnostics::{AgentFramework, FailureReason};
use runner_network::proxy::MitmRunLogFlush;
use serde::Deserialize;
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tracing::warn;

use crate::executor::{ExecutionFailure, ExecutionFailureKind};

const MAX_NETWORK_LOG_TAIL_BYTES: u64 = 128 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(in crate::executor) enum NetworkAuthEnrichment {
    Ineligible,
    Unchanged,
    Reclassified(FailureReason),
}

#[derive(Clone, Copy)]
enum ProviderNetworkAuthKind {
    Codex,
    Antigravity,
}

impl ProviderNetworkAuthKind {
    fn firewall_name(self) -> &'static str {
        match self {
            Self::Codex => "model-provider:codex-oauth-token",
            Self::Antigravity => "model-provider:antigravity",
        }
    }

    fn reconnect_firewall_error(self) -> &'static str {
        match self {
            Self::Codex => "codex_oauth_reconnect_required",
            Self::Antigravity => "antigravity_oauth_reconnect_required",
        }
    }
}

#[derive(Deserialize)]
#[serde(tag = "type")]
enum NetworkLogEntry {
    #[serde(rename = "http")]
    Http(NetworkHttpEntry),
    #[serde(other)]
    Other,
}

#[derive(Deserialize)]
struct NetworkHttpEntry {
    method: String,
    url: String,
    status: u16,
    action: Option<String>,
    firewall_name: Option<String>,
    firewall_error: Option<String>,
}

impl NetworkHttpEntry {
    fn is_codex_workspace_discovery(&self, url: &url::Url) -> bool {
        self.method == "GET"
            && url.scheme() == "https"
            && url.host_str() == Some("chatgpt.com")
            && url.port_or_known_default() == Some(443)
            && url.path() == "/backend-api/wham/accounts/check"
    }

    /// Match credentialed Antigravity API bases configured in
    /// `MODEL_PROVIDER_FIREWALL_CONFIGS.antigravity`. Denied-only requests
    /// (such as `oauth2.googleapis.com/token` or unlisted paths rejected with
    /// `action == "DENY"` before auth) never attempt token refresh and do not
    /// supersede an earlier auth diagnostic.
    fn is_antigravity_auth_outcome(&self, url: &url::Url) -> bool {
        if self.action.as_deref() == Some("DENY")
            || url.scheme() != "https"
            || url.port_or_known_default() != Some(443)
        {
            return false;
        }
        // AGY can retry as soon as it receives the translated headers. The
        // first request may log its intermediate 401 after that attempt ends.
        if self.status == 401
            && self.firewall_error.as_deref() == Some("antigravity_oauth_retry")
            && self.firewall_name.as_deref()
                == Some(ProviderNetworkAuthKind::Antigravity.firewall_name())
        {
            return false;
        }
        match url.host_str() {
            Some("daily-cloudcode-pa.googleapis.com") => {
                self.method == "POST" && url.path().starts_with("/v1internal:")
            }
            Some("www.googleapis.com") => {
                self.method == "GET"
                    && matches!(url.path(), "/oauth2/v2/userinfo" | "/oauth2/v2/userinfo/")
            }
            Some("aicode.googleapis.com") => {
                self.method == "GET" && url.path().starts_with("/v1alpha")
            }
            _ => false,
        }
    }

    fn matches_target(&self, kind: ProviderNetworkAuthKind, url: &url::Url) -> bool {
        match kind {
            ProviderNetworkAuthKind::Codex => self.is_codex_workspace_discovery(url),
            ProviderNetworkAuthKind::Antigravity => self.is_antigravity_auth_outcome(url),
        }
    }

    fn classify_auth_failure(&self, kind: ProviderNetworkAuthKind) -> Option<FailureReason> {
        if self.firewall_name.as_deref() != Some(kind.firewall_name()) {
            return None;
        }
        if self.status == 502
            && self.firewall_error.as_deref() == Some(kind.reconnect_firewall_error())
        {
            return Some(FailureReason::ReconnectRequired);
        }
        let local_firewall_auth_failure = self.action.as_deref() == Some("ALLOW")
            && ((self.status == 502
                && matches!(
                    self.firewall_error.as_deref(),
                    Some("auth_failed" | "invalid_auth_expiry" | "invalid_resolved_auth_header")
                ))
                || (self.status == 503
                    && self.firewall_error.as_deref() == Some("firewall_auth_fetch_saturated")));
        local_firewall_auth_failure.then_some(FailureReason::FirewallAuthFailed)
    }
}

/// Only supplement an eligible failure from this Run's host-owned network log.
/// Missing or incomplete evidence preserves the failure.
pub(in crate::executor) async fn enrich_provider_network_auth_failure(
    failure: &mut ExecutionFailure,
    network_log_path: &Path,
    mitm_log_flush: Option<&MitmRunLogFlush>,
) -> NetworkAuthEnrichment {
    let Some(diagnostic) = failure.diagnostic.as_mut() else {
        return NetworkAuthEnrichment::Ineligible;
    };
    if failure.kind != ExecutionFailureKind::Generic
        || !diagnostic.eligible_for_provider_network_auth_classification(&failure.error)
    {
        return NetworkAuthEnrichment::Ineligible;
    }

    let kind = match diagnostic.framework {
        AgentFramework::Codex => ProviderNetworkAuthKind::Codex,
        AgentFramework::Antigravity => ProviderNetworkAuthKind::Antigravity,
        AgentFramework::ClaudeCode | AgentFramework::Pi => {
            return NetworkAuthEnrichment::Ineligible;
        }
    };

    if let Some(mitm_log_flush) = mitm_log_flush
        && !mitm_log_flush.flush().await
    {
        warn!(
            path = %network_log_path.display(),
            "proxy network log flush did not complete before provider auth classification"
        );
    }

    if let Some(reason) = read_provider_network_auth_failure(network_log_path, kind)
        .await
        .ok()
        .flatten()
    {
        diagnostic.failure_reason = Some(reason);
        // The guest did not classify this reason from host API evidence. Do not
        // attribute the host's network evidence to guest output.
        diagnostic.failure_detail_source = None;
        return NetworkAuthEnrichment::Reclassified(reason);
    }
    NetworkAuthEnrichment::Unchanged
}

async fn read_provider_network_auth_failure(
    path: &Path,
    kind: ProviderNetworkAuthKind,
) -> std::io::Result<Option<FailureReason>> {
    let mut file = tokio::fs::File::open(path).await?;
    let start = file
        .metadata()
        .await?
        .len()
        .saturating_sub(MAX_NETWORK_LOG_TAIL_BYTES);
    file.seek(std::io::SeekFrom::Start(start)).await?;
    let mut bytes = Vec::new();
    file.take(MAX_NETWORK_LOG_TAIL_BYTES)
        .read_to_end(&mut bytes)
        .await?;
    if !bytes.ends_with(b"\n") {
        return Ok(None);
    }

    // A bounded suffix may start inside a row. Only complete JSONL rows written
    // by the proxy can supply evidence; an unfinished suffix cannot establish
    // the latest outcome, and captured bodies are never interpreted.
    let mut classified = None;
    for line in bytes
        .split_inclusive(|byte| *byte == b'\n')
        .skip(usize::from(start != 0))
    {
        match serde_json::from_slice::<NetworkLogEntry>(line) {
            Ok(NetworkLogEntry::Http(entry)) => {
                let Ok(url) = url::Url::parse(&entry.url) else {
                    classified = None;
                    continue;
                };
                if entry.matches_target(kind, &url) {
                    classified = entry.classify_auth_failure(kind);
                }
            }
            Ok(NetworkLogEntry::Other) => {}
            // A damaged row can be a later provider response. It breaks the
            // earlier evidence until a new confirmed provider row arrives.
            Err(_) => classified = None,
        }
    }
    Ok(classified)
}
