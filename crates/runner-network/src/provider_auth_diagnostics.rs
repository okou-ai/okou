//! Classify host-observed provider firewall authentication failures from a
//! Run's host-owned `network.jsonl` log.
//!
//! Personal-provider CLIs (such as Antigravity and Codex) can discard the proxy's
//! structured local 502/503 responses during discovery or bootstrap and surface a
//! misleading downstream error (for example, Antigravity rejecting
//! `session/set_config_option` with `-32602 Unknown model ID` after local
//! firewall auth timeouts prevent `fetchAvailableModels`).

use std::path::Path;
use std::time::Duration;

use guest_contracts::diagnostics::{AgentFramework, FailureReason};
use guest_contracts::env::CliAgentTypeSelection;
use serde::Deserialize;
use tokio::io::{AsyncReadExt, AsyncSeekExt};

use crate::proxy::MitmRunLogFlush;

const MAX_NETWORK_LOG_TAIL_BYTES: u64 = 128 * 1024;
const DIAGNOSTIC_FLUSH_TIMEOUT: Duration = Duration::from_secs(1);

const ANTIGRAVITY_FIREWALL_NAME: &str = "model-provider:antigravity";
const CODEX_OAUTH_FIREWALL_NAME: &str = "model-provider:codex-oauth-token";

/// Provider whose host network log can establish reconnect or local firewall
/// authentication failures lost during CLI bootstrap or discovery.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ProviderNetworkAuthKind {
    Codex,
    Antigravity,
}

impl ProviderNetworkAuthKind {
    /// Map a guest framework to its host network-auth classifier, if any.
    #[must_use]
    pub const fn from_framework(framework: AgentFramework) -> Option<Self> {
        match framework {
            AgentFramework::Codex => Some(Self::Codex),
            AgentFramework::Antigravity => Some(Self::Antigravity),
            AgentFramework::ClaudeCode | AgentFramework::Pi => None,
        }
    }

    /// Map a host-owned `ExecutionContext.cli_agent_type` to its classifier.
    #[must_use]
    pub fn from_cli_agent_type(cli_agent_type: &str) -> Option<Self> {
        let framework: AgentFramework = CliAgentTypeSelection::parse(cli_agent_type)
            .framework()
            .into();
        Self::from_framework(framework)
    }

    const fn firewall_name(self) -> &'static str {
        match self {
            Self::Codex => CODEX_OAUTH_FIREWALL_NAME,
            Self::Antigravity => ANTIGRAVITY_FIREWALL_NAME,
        }
    }

    const fn reconnect_error_code(self) -> &'static str {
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
    /// `action == "DENY"` before auth) never attempt token resolution and do
    /// not supersede an earlier auth diagnostic.
    fn is_antigravity_credentialed_request(&self, url: &url::Url) -> bool {
        if self.action.as_deref() == Some("DENY")
            || url.scheme() != "https"
            || url.port_or_known_default() != Some(443)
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
            ProviderNetworkAuthKind::Antigravity => self.is_antigravity_credentialed_request(url),
        }
    }

    fn classify_auth_failure(&self, kind: ProviderNetworkAuthKind) -> Option<FailureReason> {
        if self.firewall_name.as_deref() != Some(kind.firewall_name()) {
            return None;
        }
        if self.status == 502 && self.firewall_error.as_deref() == Some(kind.reconnect_error_code())
        {
            return Some(FailureReason::ReconnectRequired);
        }
        if self.action.as_deref() == Some("ALLOW")
            && matches!(
                (self.status, self.firewall_error.as_deref()),
                (
                    502,
                    Some("auth_failed" | "invalid_auth_expiry" | "invalid_resolved_auth_header")
                ) | (503, Some("firewall_auth_fetch_saturated"))
            )
        {
            return Some(FailureReason::FirewallAuthFailed);
        }
        None
    }
}

/// Flush accepted proxy JSONL entries (when a flush handle is available) and
/// classify the latest matching provider authentication failure in this Run's
/// host-owned `network.jsonl`.
///
/// Missing, incomplete, or superseded evidence returns `None` so callers
/// preserve the existing failure classification.
pub async fn classify_provider_network_auth_failure(
    network_log_path: &Path,
    mitm_log_flush: Option<&MitmRunLogFlush>,
    kind: ProviderNetworkAuthKind,
) -> Option<FailureReason> {
    if let Some(flush) = mitm_log_flush {
        let _ = flush.flush_with_timeout(DIAGNOSTIC_FLUSH_TIMEOUT).await;
    }
    read_provider_network_auth_failure(network_log_path, kind)
        .await
        .ok()
        .flatten()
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

#[cfg(test)]
mod tests;
