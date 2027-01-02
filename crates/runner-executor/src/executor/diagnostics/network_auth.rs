//! Restore host-observed personal-provider auth failure classifications
//! (`ReconnectRequired` and `FirewallAuthFailed`) lost by CLI discovery or
//! bootstrap failures.

use crate::executor::{ExecutionFailure, ExecutionFailureKind};
use guest_contracts::diagnostics::{AgentFramework, FailureReason};
use runner_network::proxy::{MitmRunUsage, ProviderAuthFailure};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(in crate::executor) enum NetworkAuthEnrichment {
    Ineligible,
    Unchanged,
    Reclassified(FailureReason),
}

/// Preserve eligibility for the deferred Guest completion read even when
/// the proxy has no evidence or the original launch is unavailable.
pub(in crate::executor) async fn enrich_provider_network_auth_failure(
    failure: &mut ExecutionFailure,
    observations: &MitmRunUsage,
) -> NetworkAuthEnrichment {
    let Some(diagnostic) = failure.diagnostic.as_mut() else {
        return NetworkAuthEnrichment::Ineligible;
    };
    if failure.kind != ExecutionFailureKind::Generic
        || !diagnostic.eligible_for_provider_network_auth_classification(&failure.error)
    {
        return NetworkAuthEnrichment::Ineligible;
    }

    let Ok(Some(snapshot)) = observations.network_snapshot().await else {
        return NetworkAuthEnrichment::Unchanged;
    };
    let outcome = match diagnostic.framework {
        AgentFramework::Codex => snapshot.codex,
        AgentFramework::Antigravity => snapshot.antigravity,
        AgentFramework::ClaudeCode | AgentFramework::Pi | AgentFramework::Grok => {
            return NetworkAuthEnrichment::Ineligible;
        }
    };
    let reason = match outcome {
        Some(ProviderAuthFailure::ReconnectRequired) => FailureReason::ReconnectRequired,
        Some(ProviderAuthFailure::FirewallAuthFailed) => FailureReason::FirewallAuthFailed,
        None => return NetworkAuthEnrichment::Unchanged,
    };
    diagnostic.failure_reason = Some(reason);
    // Do not attribute host evidence to Guest output.
    diagnostic.failure_detail_source = None;
    NetworkAuthEnrichment::Reclassified(reason)
}
