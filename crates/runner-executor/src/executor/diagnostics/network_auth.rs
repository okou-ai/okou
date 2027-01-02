//! Restore host-observed personal-provider auth decisions lost by the CLI.

use crate::executor::{ExecutionFailure, ExecutionFailureKind};
use guest_contracts::diagnostics::{AgentFramework, FailureClass, FailureReason};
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
    let grok_discovery = diagnostic.framework == AgentFramework::Grok
        && diagnostic.failure_class == FailureClass::CliExecutionError;
    let outcome = match diagnostic.framework {
        AgentFramework::Codex => snapshot.codex,
        AgentFramework::Antigravity => snapshot.antigravity,
        AgentFramework::Grok if grok_discovery => snapshot.grok_models,
        AgentFramework::Grok => snapshot.grok,
        AgentFramework::ClaudeCode | AgentFramework::Pi => {
            return NetworkAuthEnrichment::Ineligible;
        }
    };
    let reason = match outcome {
        Some(ProviderAuthFailure::ReconnectRequired) => FailureReason::ReconnectRequired,
        Some(ProviderAuthFailure::FirewallAuthFailed) => FailureReason::FirewallAuthFailed,
        Some(ProviderAuthFailure::UpstreamProvider) if grok_discovery => {
            FailureReason::ProviderServerError
        }
        Some(ProviderAuthFailure::UpstreamProvider) | None => {
            return NetworkAuthEnrichment::Unchanged;
        }
    };
    diagnostic.failure_reason = Some(reason);
    // Do not attribute host evidence to Guest output.
    diagnostic.failure_detail_source = None;
    NetworkAuthEnrichment::Reclassified(reason)
}
