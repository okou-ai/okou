//! Restore host-confirmed provider authentication failure reasons
//! (`ReconnectRequired` and `FirewallAuthFailed`) lost during CLI discovery or
//! bootstrap failures.

use std::path::Path;

use runner_network::provider_auth_diagnostics::{
    ProviderNetworkAuthKind, classify_provider_network_auth_failure,
};
use runner_network::proxy::MitmRunLogFlush;

use crate::executor::{ExecutionFailure, ExecutionFailureKind};

/// Only supplement an eligible failure from this Run's host-owned network log.
/// Missing, incomplete, or superseded evidence preserves the failure.
pub(in crate::executor) async fn enrich_provider_network_auth_failure(
    failure: &mut ExecutionFailure,
    network_log_path: &Path,
    mitm_log_flush: Option<&MitmRunLogFlush>,
) {
    let Some(diagnostic) = failure.diagnostic.as_mut() else {
        return;
    };
    if failure.kind != ExecutionFailureKind::Generic
        || !diagnostic.eligible_for_provider_network_auth_classification(Some(&failure.error))
    {
        return;
    }
    let Some(kind) = ProviderNetworkAuthKind::from_framework(diagnostic.framework) else {
        return;
    };

    if let Some(reason) =
        classify_provider_network_auth_failure(network_log_path, mitm_log_flush, kind).await
    {
        diagnostic.failure_reason = Some(reason);
        // The guest did not classify this reason from host API evidence. Do not
        // attribute the host's network evidence to guest output.
        diagnostic.failure_detail_source = None;
    }
}
