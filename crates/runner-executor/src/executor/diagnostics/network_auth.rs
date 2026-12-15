//! Restore API-confirmed personal-provider reconnect guidance lost by CLI
//! discovery or bootstrap failures.

use std::path::Path;

use guest_contracts::diagnostics::{AgentFramework, FailureClass, FailureReason};
use serde::Deserialize;
use tokio::io::{AsyncReadExt, AsyncSeekExt};

use crate::executor::{ExecutionFailure, ExecutionFailureKind};

const MAX_NETWORK_LOG_TAIL_BYTES: u64 = 128 * 1024;

#[derive(Clone, Copy)]
enum ProviderReconnectKind {
    Codex,
    Antigravity,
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

    fn requires_codex_reconnect(&self) -> bool {
        self.status == 502
            && self.firewall_name.as_deref() == Some("model-provider:codex-oauth-token")
            && self.firewall_error.as_deref() == Some("codex_oauth_reconnect_required")
    }

    /// Match credentialed Antigravity API bases configured in
    /// `MODEL_PROVIDER_FIREWALL_CONFIGS.antigravity`. Denied-only requests
    /// (such as `oauth2.googleapis.com/token` or unlisted paths rejected with
    /// `action == "DENY"` before auth) never attempt token refresh and do not
    /// supersede an earlier reconnect diagnostic.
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

    fn requires_antigravity_reconnect(&self) -> bool {
        self.status == 502
            && self.firewall_name.as_deref() == Some("model-provider:antigravity")
            && self.firewall_error.as_deref() == Some("antigravity_oauth_reconnect_required")
    }

    fn matches_target(&self, kind: ProviderReconnectKind, url: &url::Url) -> bool {
        match kind {
            ProviderReconnectKind::Codex => self.is_codex_workspace_discovery(url),
            ProviderReconnectKind::Antigravity => self.is_antigravity_credentialed_request(url),
        }
    }

    fn requires_reconnect(&self, kind: ProviderReconnectKind) -> bool {
        match kind {
            ProviderReconnectKind::Codex => self.requires_codex_reconnect(),
            ProviderReconnectKind::Antigravity => self.requires_antigravity_reconnect(),
        }
    }
}

/// Only supplement an eligible failure from this Run's host-owned network log.
/// Missing or incomplete evidence preserves the failure.
pub(in crate::executor) async fn enrich_provider_oauth_reconnect(
    failure: &mut ExecutionFailure,
    network_log_path: &Path,
) {
    let Some(diagnostic) = failure.diagnostic.as_mut() else {
        return;
    };
    if failure.kind != ExecutionFailureKind::Generic
        || diagnostic.failure_class != FailureClass::CliNonzero
    {
        return;
    }

    let kind = match diagnostic.framework {
        AgentFramework::Codex
            if diagnostic.failure_reason.is_none()
                && failure.error.trim() == "workspace routing discovery failed" =>
        {
            ProviderReconnectKind::Codex
        }
        AgentFramework::Antigravity
            if matches!(
                diagnostic.failure_reason,
                None | Some(
                    FailureReason::InvalidCredentials
                        | FailureReason::ProviderServerError
                        | FailureReason::UnsupportedModel
                )
            ) =>
        {
            ProviderReconnectKind::Antigravity
        }
        _ => return,
    };

    if read_provider_oauth_reconnect(network_log_path, kind)
        .await
        .unwrap_or(false)
    {
        diagnostic.failure_reason = Some(FailureReason::ReconnectRequired);
        // The guest did not classify this reason from host API evidence. Do not
        // attribute the host's network evidence to guest output.
        diagnostic.failure_detail_source = None;
    }
}

async fn read_provider_oauth_reconnect(
    path: &Path,
    kind: ProviderReconnectKind,
) -> std::io::Result<bool> {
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
        return Ok(false);
    }

    // A bounded suffix may start inside a row. Only complete JSONL rows written
    // by the proxy can supply evidence; an unfinished suffix cannot establish
    // the latest outcome, and captured bodies are never interpreted.
    let mut reconnect_required = false;
    for line in bytes
        .split_inclusive(|byte| *byte == b'\n')
        .skip(usize::from(start != 0))
    {
        match serde_json::from_slice::<NetworkLogEntry>(line) {
            Ok(NetworkLogEntry::Http(entry)) => {
                let Ok(url) = url::Url::parse(&entry.url) else {
                    reconnect_required = false;
                    continue;
                };
                if entry.matches_target(kind, &url) {
                    reconnect_required = entry.requires_reconnect(kind);
                }
            }
            Ok(NetworkLogEntry::Other) => {}
            // A damaged row can be a later provider response. It breaks the
            // earlier evidence until a new confirmed provider row arrives.
            Err(_) => reconnect_required = false,
        }
    }
    Ok(reconnect_required)
}
