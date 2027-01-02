//! Read a frozen run's MITM observations without waiting for billing.

use std::io;
use std::sync::Arc;
use std::time::Duration;

use serde::{Deserialize, Serialize};
use tokio::sync::Semaphore;
use tokio::time::Instant;

use super::control::{self, ControlHandle, ControlTarget};
use runner_types::ids::RunId;

const TIMEOUT: Duration = Duration::from_secs(5);
const MAX_QUANTITY: u64 = (1 << 53) - 1;
const MAX_RESPONSES: u64 = 4096;

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct GenerationTiming {
    pub generated: u64,
    pub generation_ms: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub first_token_ms: Option<u64>,
    pub tool_calls: u64,
}

/// Only returned to live viewers, never included in terminal diagnostics.
#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct LiveRates {
    pub tps: [f64; 30],
    #[serde(skip_serializing_if = "Option::is_none")]
    pub average_ttft_ms: Option<u64>,
}

/// Freezes the addon generation and run identity before execution starts.
#[derive(Clone)]
pub struct MitmUsageHandle {
    control: ControlHandle,
}

#[derive(Clone)]
pub struct MitmRunUsage {
    target: Option<ControlTarget>,
    run_id: RunId,
    admission: Arc<Semaphore>,
}

#[derive(Debug, Clone, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct TokenTotals {
    pub input: u64,
    pub cache_read: u64,
    pub cache_creation: u64,
    pub output: u64,
    pub total: u64,
}

#[derive(Debug, Clone, Copy, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum CoverageReason {
    HistoryLost,
    RetentionLost,
    MissingUsage,
    MissingCategories,
    ParseError,
    AmbiguousResponse,
    UnsupportedProtocol,
    Interrupted,
    Overflow,
    InFlight,
}

/// Completed HTTP and TCP observations. The private socket uses camelCase,
/// while the operation sent to Axiom uses the existing snake_case fields.
#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all(deserialize = "camelCase"), deny_unknown_fields)]
pub struct NetworkTraffic {
    pub net_tx_bytes: u64,
    pub net_rx_bytes: u64,
    pub conn_count: u64,
    pub max_conn_duration_ms: u64,
}

impl NetworkTraffic {
    pub fn add_non_tcp_tx(&mut self, bytes: u64) {
        self.net_tx_bytes = self.net_tx_bytes.saturating_add(bytes).min(MAX_QUANTITY);
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct RunUsageSnapshot {
    pub run_id: RunId,
    pub revision: u64,
    pub sampled_at_ms: u64,
    pub first_llm_request_at_ms: Option<u64>,
    pub traffic: Option<Box<NetworkTraffic>>,
    pub observed_responses: u64,
    pub outstanding_responses: u64,
    pub complete: bool,
    pub reasons: Vec<CoverageReason>,
    pub totals: TokenTotals,
    #[serde(default)]
    pub timing: Option<GenerationTiming>,
    pub live_rates: Option<Box<LiveRates>>,
    #[serde(default)]
    pub connectors: Vec<String>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(tag = "state", rename_all = "snake_case", deny_unknown_fields)]
pub enum RunUsageObservation {
    Available(RunUsageSnapshot),
    Unavailable {
        #[serde(rename = "runId")]
        run_id: RunId,
    },
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum ProviderAuthFailure {
    ReconnectRequired,
    FirewallAuthFailed,
    UpstreamProvider,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct NetworkSnapshot {
    run_id: RunId,
    pub codex: Option<ProviderAuthFailure>,
    pub antigravity: Option<ProviderAuthFailure>,
    pub grok_models: Option<ProviderAuthFailure>,
    pub grok: Option<ProviderAuthFailure>,
}

#[derive(Deserialize)]
#[serde(tag = "state", rename_all = "snake_case", deny_unknown_fields)]
enum NetworkObservation {
    Available(NetworkSnapshot),
    Unavailable {
        #[serde(rename = "runId")]
        run_id: RunId,
    },
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Params {
    run_id: RunId,
}

impl super::ProxyRegistryHandle {
    /// Pin the registry's current addon launch before the agent can issue requests.
    pub fn run_usage(&self, run_id: RunId) -> MitmRunUsage {
        MitmUsageHandle::new(self.control.clone()).for_run(run_id)
    }
}

impl MitmUsageHandle {
    pub(super) fn new(control: ControlHandle) -> Self {
        Self { control }
    }

    pub fn for_run(&self, run_id: RunId) -> MitmRunUsage {
        MitmRunUsage {
            target: self.control.target(),
            run_id,
            admission: self.control.usage_admission.clone(),
        }
    }
}

impl MitmRunUsage {
    pub fn generation(&self) -> Option<&str> {
        self.target
            .as_ref()
            .map(|target| target.generation.as_str())
    }

    /// One bounded, cancellation-safe read. Saturation fails immediately; there
    /// is no queued work and dropping this future closes its socket and permit.
    /// A missing/stale launch is an error, never a fabricated zero snapshot.
    async fn read<T: serde::de::DeserializeOwned>(&self, method: &str) -> io::Result<T> {
        let _permit = self
            .admission
            .try_acquire()
            .map_err(|_| io::Error::new(io::ErrorKind::WouldBlock, "MITM usage reads saturated"))?;
        let target = self.target.as_ref().ok_or_else(|| {
            io::Error::new(io::ErrorKind::NotConnected, "MITM usage launch unavailable")
        })?;
        control::exchange(
            &target.directory,
            &target.generation,
            method,
            Params {
                run_id: self.run_id,
            },
            Instant::now() + TIMEOUT,
        )
        .await
    }

    /// Read the latest recovery decision per target, including model discovery.
    pub async fn network_snapshot(&self) -> io::Result<Option<NetworkSnapshot>> {
        match self.read("network.snapshot").await? {
            NetworkObservation::Available(snapshot) if snapshot.run_id == self.run_id => {
                Ok(Some(snapshot))
            }
            NetworkObservation::Unavailable { run_id } if run_id == self.run_id => Ok(None),
            _ => Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "mismatched MITM network observation",
            )),
        }
    }

    pub async fn snapshot(&self) -> io::Result<RunUsageObservation> {
        let observation = self.read("usage.snapshot").await?;
        let valid = match &observation {
            RunUsageObservation::Unavailable { run_id } => *run_id == self.run_id,
            RunUsageObservation::Available(snapshot) => {
                snapshot.run_id == self.run_id && snapshot.is_valid()
            }
        };
        if !valid {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "incoherent MITM usage observation",
            ));
        }
        Ok(observation)
    }
}

impl RunUsageSnapshot {
    fn is_valid(&self) -> bool {
        let totals = &self.totals;
        let sum = [
            totals.input,
            totals.cache_read,
            totals.cache_creation,
            totals.output,
        ]
        .into_iter()
        .try_fold(0_u64, u64::checked_add);
        self.timing.as_ref().is_none_or(|t| {
            t.generated <= totals.output
                && t.generation_ms <= MAX_QUANTITY
                && t.first_token_ms.unwrap_or(0) <= MAX_QUANTITY
                && t.tool_calls <= MAX_QUANTITY
        }) && self.live_rates.as_ref().is_none_or(|rates| {
            rates.average_ttft_ms.unwrap_or(0) <= MAX_QUANTITY
                && rates
                    .tps
                    .iter()
                    .all(|value| (0.0..=9_007_199_254_740_991.0).contains(value))
        }) && self.connectors.len() <= 32
            && self.connectors.iter().all(|id| {
                (1..=64).contains(&id.len())
                    && id.bytes().all(|b| {
                        b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'-' | b':')
                    })
            })
            && self.sampled_at_ms > 0
            && self.sampled_at_ms <= MAX_QUANTITY
            && self.traffic.as_ref().is_none_or(|t| {
                (1..=MAX_QUANTITY).contains(&t.conn_count)
                    && t.net_tx_bytes <= MAX_QUANTITY
                    && t.net_rx_bytes <= MAX_QUANTITY
                    && t.max_conn_duration_ms <= MAX_QUANTITY
                    && !self.reasons.contains(&CoverageReason::HistoryLost)
            })
            && self.first_llm_request_at_ms.is_none_or(|ms| {
                (1..=self.sampled_at_ms).contains(&ms)
                    && !self.reasons.contains(&CoverageReason::HistoryLost)
            })
            && self.revision <= MAX_QUANTITY
            && self.observed_responses <= MAX_RESPONSES
            && self.outstanding_responses <= MAX_RESPONSES
            && totals.total <= MAX_QUANTITY
            && (self.observed_responses > 0 || totals.total == 0)
            && sum == Some(totals.total)
            && self.complete == self.reasons.is_empty()
            && self.reasons.contains(&CoverageReason::InFlight) == (self.outstanding_responses > 0)
            && self.reasons.iter().enumerate().all(|(index, reason)| {
                !self.reasons.iter().take(index).any(|prior| prior == reason)
            })
    }
}

#[cfg(test)]
mod tests;
