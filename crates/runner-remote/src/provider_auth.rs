//! Assignment-bound host network-auth failure classification for Guest RPC.
//!
//! Reads only this assignment's host-owned `network.jsonl` (after flushing
//! accepted MITM JSONL entries) for the framework supplied by the API's
//! `ExecutionContext`, returning a bounded content-free `FailureReason`.

use std::{path::PathBuf, sync::Arc};

use guest_contracts::diagnostics::FailureReason;
use runner_host::paths::LogPaths;
use runner_network::{
    provider_auth_diagnostics::{ProviderNetworkAuthKind, classify_provider_network_auth_failure},
    proxy::{MitmJsonlFlushHandle, MitmRunLogFlush},
};
use runner_rpc_proto::{ErrorCode, Response, ResponseWriter};
use runner_types::types::ExecutionContext;
use serde::{Deserialize, Serialize};

use crate::guest_rpc;

pub(crate) const METHOD: &str = "run.provider_auth_failure";

#[derive(Clone)]
pub(crate) struct Runtime {
    log_paths: LogPaths,
    mitm_jsonl_flush: Option<MitmJsonlFlushHandle>,
}

impl Runtime {
    pub(crate) fn new(log_paths: LogPaths, mitm_jsonl_flush: Option<MitmJsonlFlushHandle>) -> Self {
        Self {
            log_paths,
            mitm_jsonl_flush,
        }
    }

    pub(crate) fn for_context(&self, context: &ExecutionContext) -> Arc<Run> {
        let network_log_path = self.log_paths.network_log(context.run_id);
        let mitm_log_flush = self
            .mitm_jsonl_flush
            .as_ref()
            .map(|handle| handle.for_run(context.run_id, network_log_path.clone()));
        Arc::new(Run {
            kind: ProviderNetworkAuthKind::from_cli_agent_type(&context.cli_agent_type),
            network_log_path,
            mitm_log_flush,
        })
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Empty {}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ResultDto {
    failure_reason: Option<FailureReason>,
}

pub(crate) struct Run {
    kind: Option<ProviderNetworkAuthKind>,
    network_log_path: PathBuf,
    mitm_log_flush: Option<MitmRunLogFlush>,
}

impl Run {
    #[cfg(test)]
    pub(crate) fn for_test(
        kind: Option<ProviderNetworkAuthKind>,
        network_log_path: PathBuf,
        mitm_log_flush: Option<MitmRunLogFlush>,
    ) -> Arc<Self> {
        Arc::new(Self {
            kind,
            network_log_path,
            mitm_log_flush,
        })
    }

    pub(crate) async fn dispatch(&self, request: guest_rpc::Request) {
        let guest_rpc::Request {
            input,
            lease,
            run: _,
            started,
            deadline,
            cancelled,
            sandbox_cancelled,
            request,
        } = request;
        let _lease = lease;
        let scope = guest_rpc::Scope {
            cancelled,
            sandbox_cancelled,
            deadline,
        };
        let Some(request_deadline) =
            guest_rpc::standard_request_deadline(request.remaining_ms, started, deadline)
        else {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        };
        let scope = guest_rpc::Scope {
            deadline: request_deadline,
            ..scope
        };
        if serde_json::from_str::<Empty>(request.params.get()).is_err() {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        }
        let failure_reason = match self.kind {
            Some(kind) => {
                let Some(classified) = scope
                    .wait(classify_provider_network_auth_failure(
                        &self.network_log_path,
                        self.mitm_log_flush.as_ref(),
                        kind,
                    ))
                    .await
                else {
                    return;
                };
                classified
            }
            None => None,
        };
        let Ok(data) = serde_json::value::to_raw_value(&ResultDto { failure_reason }) else {
            return;
        };
        let mut writer = ResponseWriter::new(input);
        let _ = scope.wait(writer.send(&Response::Result { data })).await;
    }
}
