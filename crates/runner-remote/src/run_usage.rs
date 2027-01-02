//! Current-assignment provider-token observations composed at query time.

use std::{io, sync::Arc, time::Duration};

use runner_rpc_proto::{ErrorCode, Response, ResponseWriter};
use runner_types::{ids::RunId, types::ExecutionContext};
use serde::{Deserialize, Serialize};

use crate::guest_rpc;
use runner_network::proxy::{
    CoverageReason, GenerationTiming, LiveRates, MitmRunUsage, MitmUsageHandle,
    RunUsageObservation, TokenTotals,
};

const MAX_SAFE_INTEGER: u64 = (1 << 53) - 1;
const TERMINAL_RESERVE: Duration = Duration::from_secs(1);

#[derive(Clone)]
pub struct Runtime {
    mitm: MitmUsageHandle,
}

impl Runtime {
    pub fn new(mitm: MitmUsageHandle) -> Self {
        Self { mitm }
    }

    pub(crate) fn for_context(&self, context: &ExecutionContext) -> Arc<Run> {
        Arc::new(Run {
            context: context
                .platform_environment
                .get("OKOU_LIVE_AGENT_CONTEXT")
                .is_some_and(|v| v == "1")
                .then(Default::default),
            run_id: context.run_id,
            mitm: self.mitm.for_run(context.run_id),
        })
    }
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(rename_all = "kebab-case")]
enum Framework {
    Codex,
    ClaudeCode,
    Pi,
    Antigravity,
    Grok,
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct ContextBytes {
    instructions: u64,
    user: u64,
    assistant: u64,
    calls: u64,
    results: u64,
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Context {
    runtime: Framework,
    input: Option<u64>,
    window: Option<u64>,
    bytes: ContextBytes,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct DiagnosticsParams {
    #[serde(default)]
    live: bool,
    context: Option<Context>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct DiagnosticsUsage {
    input: u64,
    cache_read: u64,
    cache_creation: u64,
    output: u64,
    requests: u64,
    partial: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    timing: Option<GenerationTiming>,
}

#[derive(Serialize)]
struct DiagnosticsSnapshot {
    #[serde(skip_serializing_if = "Vec::is_empty")]
    connectors: Vec<String>,
    #[serde(rename = "liveRates", skip_serializing_if = "Option::is_none")]
    live_rates: Option<Box<LiveRates>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    context: Option<Context>,
    #[serde(skip_serializing_if = "Option::is_none")]
    usage: Option<DiagnosticsUsage>,
}

pub(crate) struct Run {
    context: Option<std::sync::Mutex<Option<Context>>>,
    run_id: RunId,
    mitm: MitmRunUsage,
}

impl Run {
    async fn diagnostics(&self, params: DiagnosticsParams) -> Option<serde_json::Value> {
        let cache = self.context.as_ref()?;
        let current = {
            let mut context = cache.lock().ok()?;
            if let Some(next) = params.context {
                let bytes = &next.bytes;
                if next.window == Some(0)
                    || [
                        next.input.unwrap_or(0),
                        next.window.unwrap_or(0),
                        bytes.instructions,
                        bytes.user,
                        bytes.assistant,
                        bytes.calls,
                        bytes.results,
                    ]
                    .into_iter()
                    .any(|n| n > MAX_SAFE_INTEGER)
                {
                    return None;
                }
                *context = Some(next);
            }
            context.clone()
        };
        let mut connectors = Vec::new();
        let mut live_rates = None;
        let usage = match self.mitm.snapshot().await {
            Ok(RunUsageObservation::Available(sample)) => {
                if params.live {
                    live_rates = sample.live_rates;
                    connectors = sample.connectors;
                }
                (sample.observed_responses > 0).then_some(DiagnosticsUsage {
                    input: sample.totals.input,
                    cache_read: sample.totals.cache_read,
                    cache_creation: sample.totals.cache_creation,
                    output: sample.totals.output,
                    requests: sample.observed_responses,
                    partial: !sample.complete,
                    timing: sample.timing,
                })
            }
            _ => None,
        };
        serde_json::to_value(DiagnosticsSnapshot {
            connectors,
            live_rates,
            context: current,
            usage,
        })
        .ok()
    }

    async fn snapshot(&self) -> ResultDto {
        let sandbox_proxy = sandbox_proxy_source(self.mitm.snapshot().await);
        ResultDto {
            schema_version: 1,
            run_id: self.run_id,
            combined: combine(&sandbox_proxy),
            sources: Sources { sandbox_proxy },
        }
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
        if request.method == "run.diagnostics" {
            let Ok(params) = serde_json::from_str(request.params.get()) else {
                scope.error(input, ErrorCode::InvalidRequest).await;
                return;
            };
            let Some(Some(result)) = scope.wait(self.diagnostics(params)).await else {
                scope.error(input, ErrorCode::Unavailable).await;
                return;
            };
            if let Ok(data) = serde_json::value::to_raw_value(&result) {
                let mut writer = ResponseWriter::new(input);
                let _ = scope.wait(writer.send(&Response::Result { data })).await;
            }
            return;
        }
        if serde_json::from_str::<Empty>(request.params.get()).is_err() {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        }
        let snapshot_scope = guest_rpc::Scope {
            cancelled: scope.cancelled.clone(),
            sandbox_cancelled: scope.sandbox_cancelled.clone(),
            deadline: scope.deadline - TERMINAL_RESERVE,
        };
        let Some(result) = snapshot_scope.wait(self.snapshot()).await else {
            return;
        };
        let Ok(data) = serde_json::value::to_raw_value(&result) else {
            return;
        };
        let mut writer = ResponseWriter::new(input);
        let _ = scope.wait(writer.send(&Response::Result { data })).await;
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Empty {}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
enum Coverage {
    Complete,
    Partial,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "state", rename_all = "kebab-case")]
enum SandboxProxySource {
    Unavailable {
        reason: SandboxUnavailableReason,
    },
    Observed {
        #[serde(rename = "sampledAtMs")]
        sampled_at_ms: u64,
        revision: u64,
        coverage: Coverage,
        reasons: Vec<CoverageReason>,
        #[serde(rename = "observedResponses")]
        observed_responses: u64,
        #[serde(rename = "outstandingResponses")]
        outstanding_responses: u64,
        tokens: TokenTotals,
    },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "kebab-case")]
enum SandboxUnavailableReason {
    NotObserved,
    LaunchUnavailable,
    Busy,
    TimedOut,
    InvalidResponse,
    Transport,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "state", rename_all = "kebab-case")]
enum Combined {
    Observed {
        coverage: Coverage,
        #[serde(rename = "observedTokens")]
        observed_tokens: TokenTotals,
    },
    Unavailable {
        reason: CombinedUnavailableReason,
    },
    Overflow {
        coverage: Coverage,
    },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "kebab-case")]
enum CombinedUnavailableReason {
    NoObservation,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
struct Sources {
    sandbox_proxy: SandboxProxySource,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
struct ResultDto {
    schema_version: u8,
    run_id: RunId,
    combined: Combined,
    sources: Sources,
}

fn sandbox_proxy_source(snapshot: io::Result<RunUsageObservation>) -> SandboxProxySource {
    match snapshot {
        Ok(RunUsageObservation::Available(snapshot)) => SandboxProxySource::Observed {
            sampled_at_ms: snapshot.sampled_at_ms,
            revision: snapshot.revision,
            coverage: if snapshot.complete {
                Coverage::Complete
            } else {
                Coverage::Partial
            },
            reasons: snapshot.reasons,
            observed_responses: snapshot.observed_responses,
            outstanding_responses: snapshot.outstanding_responses,
            tokens: snapshot.totals,
        },
        Ok(RunUsageObservation::Unavailable { .. }) => SandboxProxySource::Unavailable {
            reason: SandboxUnavailableReason::NotObserved,
        },
        Err(error) => SandboxProxySource::Unavailable {
            reason: match error.kind() {
                io::ErrorKind::NotConnected => SandboxUnavailableReason::LaunchUnavailable,
                io::ErrorKind::WouldBlock => SandboxUnavailableReason::Busy,
                io::ErrorKind::TimedOut => SandboxUnavailableReason::TimedOut,
                io::ErrorKind::InvalidData => SandboxUnavailableReason::InvalidResponse,
                _ => SandboxUnavailableReason::Transport,
            },
        },
    }
}

#[cfg(test)]
pub(crate) fn test_run(run_id: RunId) -> Arc<Run> {
    let (proxy, _crash_rx) = runner_network::proxy::MitmProxy::noop();
    Arc::new(Run {
        context: None,
        run_id,
        mitm: MitmUsageHandle::from(&proxy).for_run(run_id),
    })
}

fn combine(sandbox: &SandboxProxySource) -> Combined {
    let SandboxProxySource::Observed {
        coverage, tokens, ..
    } = sandbox
    else {
        return Combined::Unavailable {
            reason: CombinedUnavailableReason::NoObservation,
        };
    };
    if [
        tokens.input,
        tokens.cache_read,
        tokens.cache_creation,
        tokens.output,
        tokens.total,
    ]
    .into_iter()
    .any(|value| value > MAX_SAFE_INTEGER)
    {
        return Combined::Overflow {
            coverage: *coverage,
        };
    }
    Combined::Observed {
        coverage: *coverage,
        observed_tokens: tokens.clone(),
    }
}

#[cfg(test)]
mod tests;
