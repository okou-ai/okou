//! Best-effort delivery of per-inference subscription usage from the addon
//! and bounded MITM corroboration reads over `control.sock`.

use std::io;
use std::sync::Arc;
use std::time::Duration;

use runner_types::ids::RunId;
use serde::{Deserialize, Serialize};
use tokio::sync::{Semaphore, mpsc};
use tokio::time::Instant;

use super::control::{self, ControlHandle, ControlTarget};
use crate::axiom_ingest::{AxiomIngest, IngestFailure, IngestGuard, IngestItem};

const PREFIX: &str = "VM0_SUBSCRIPTION_LLM_USAGE_V1 ";
const MAX_RECORD_BYTES: usize = 4096;
const OBSERVATIONS_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_QUANTITY: u64 = (1 << 53) - 1;
const MAX_OBSERVATIONS_PER_RUN: usize = 16;
const MAX_PLAN_TYPE_BYTES: usize = 64;

struct UsageRecord(Vec<u8>);

impl IngestItem for UsageRecord {
    fn events(&mut self) -> impl Iterator<Item = Vec<u8>> + Send {
        std::iter::once(std::mem::take(&mut self.0))
    }
}

pub(super) struct SubscriptionUsageSink {
    queue: mpsc::Sender<UsageRecord>,
    guard: IngestGuard,
    queue_full: bool,
}

impl SubscriptionUsageSink {
    pub(super) fn from_env() -> Option<Self> {
        let token = std::env::var("AXIOM_TOKEN_TELEMETRY").ok()?;
        let suffix = std::env::var("AXIOM_DATASET_SUFFIX").ok()?;
        if token.is_empty() || !matches!(suffix.as_str(), "prod" | "dev") {
            return None;
        }
        let url =
            format!("https://api.axiom.co/v1/datasets/vm0-subscription-llm-usage-{suffix}/ingest");
        let Ok(ingest) = AxiomIngest::new(url, token, 256 * 1024, 256, report_ingest_failure)
        else {
            tracing::warn!("subscription usage Axiom client initialization failed");
            return None;
        };
        let (queue, guard) = ingest.spawn(1024, Duration::from_secs(1));
        Some(Self {
            queue,
            guard,
            queue_full: false,
        })
    }

    /// Consume this envelope even when delivery is disabled to keep attribution
    /// out of the general-purpose mitmdump logs.
    pub(super) fn strip_envelope(line: &str) -> Option<&str> {
        line.strip_prefix(PREFIX)
    }

    pub(super) fn enqueue(&mut self, record: &str) {
        if record.len() + PREFIX.len() + 1 > MAX_RECORD_BYTES
            || serde_json::from_str::<serde_json::Map<String, serde_json::Value>>(record).is_err()
        {
            return;
        }
        let result = self.queue.try_send(UsageRecord(record.as_bytes().to_vec()));
        let full = matches!(result, Err(mpsc::error::TrySendError::Full(_)));
        if full && !self.queue_full {
            tracing::warn!("subscription usage Axiom queue exhausted; dropping records");
        }
        self.queue_full = full;
    }

    pub(super) async fn shutdown(self) {
        self.guard.shutdown().await;
    }
}

fn report_ingest_failure(failure: IngestFailure) {
    tracing::warn!(?failure, "subscription usage Axiom batch delivery failed");
}

/// Freezes the addon generation and run identity for MITM corroboration reads.
#[derive(Clone)]
pub struct MitmSubscriptionUsageHandle {
    control: ControlHandle,
}

#[derive(Clone)]
pub struct MitmRunSubscriptionUsage {
    target: Option<ControlTarget>,
    run_id: RunId,
    admission: Arc<Semaphore>,
}

#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct CorroboratedUsageWindow {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub used_percent: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub limit_window_seconds: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reset_at_epoch_seconds: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reset_after_seconds: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct CorroboratedUsageCredits {
    pub unlimited: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub balance: Option<f64>,
}

#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct CorroboratedUsageBody {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub plan_type: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub primary_window: Option<CorroboratedUsageWindow>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub secondary_window: Option<CorroboratedUsageWindow>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub credits: Option<CorroboratedUsageCredits>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reset_credits_available_count: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct MitmSubscriptionUsageObservation {
    pub seq: u64,
    pub observed_at_ms: u64,
    pub http_status: u16,
    pub body_verified: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub body: Option<CorroboratedUsageBody>,
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(tag = "state", rename_all = "snake_case", deny_unknown_fields)]
pub enum SubscriptionUsageObservations {
    Available {
        #[serde(rename = "runId")]
        run_id: RunId,
        #[serde(rename = "latestSeq")]
        latest_seq: u64,
        observations: Vec<MitmSubscriptionUsageObservation>,
    },
    Unavailable {
        #[serde(rename = "runId")]
        run_id: RunId,
    },
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ObservationsParams {
    run_id: RunId,
    after_seq: u64,
}

impl MitmSubscriptionUsageHandle {
    pub(super) fn new(control: ControlHandle) -> Self {
        Self { control }
    }

    pub fn for_run(&self, run_id: RunId) -> MitmRunSubscriptionUsage {
        MitmRunSubscriptionUsage {
            target: self.control.target(),
            run_id,
            admission: self.control.usage_admission.clone(),
        }
    }
}

impl MitmRunSubscriptionUsage {
    /// Read bounded MITM corroboration observations strictly after `after_seq`.
    pub async fn observations(&self, after_seq: u64) -> io::Result<SubscriptionUsageObservations> {
        if after_seq > MAX_QUANTITY {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "after_seq exceeds JavaScript safe integer range",
            ));
        }
        let _permit = self.admission.try_acquire().map_err(|_| {
            io::Error::new(
                io::ErrorKind::WouldBlock,
                "MITM subscription usage reads saturated",
            )
        })?;
        let target = self.target.as_ref().ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::NotConnected,
                "MITM subscription usage launch unavailable",
            )
        })?;
        let response: SubscriptionUsageObservations = control::exchange(
            &target.directory,
            &target.generation,
            "subscription_usage.observations",
            ObservationsParams {
                run_id: self.run_id,
                after_seq,
            },
            Instant::now() + OBSERVATIONS_TIMEOUT,
        )
        .await?;
        let valid = match &response {
            SubscriptionUsageObservations::Unavailable { run_id } => *run_id == self.run_id,
            SubscriptionUsageObservations::Available {
                run_id,
                latest_seq,
                observations,
            } => {
                *run_id == self.run_id
                    && *latest_seq <= MAX_QUANTITY
                    && observations.len() <= MAX_OBSERVATIONS_PER_RUN
                    && validate_observations(observations, after_seq, *latest_seq)
            }
        };
        if !valid {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "incoherent MITM subscription usage observations",
            ));
        }
        Ok(response)
    }
}

fn validate_observations(
    observations: &[MitmSubscriptionUsageObservation],
    after_seq: u64,
    latest_seq: u64,
) -> bool {
    let mut prev_seq = after_seq;
    for observation in observations {
        if observation.seq <= prev_seq || observation.seq > latest_seq {
            return false;
        }
        if observation.observed_at_ms == 0 || observation.observed_at_ms > MAX_QUANTITY {
            return false;
        }
        if !(100..=599).contains(&observation.http_status) {
            return false;
        }
        if observation.body_verified {
            if observation.http_status != 200 {
                return false;
            }
            let Some(body) = &observation.body else {
                return false;
            };
            if !is_valid_corroborated_body(body) {
                return false;
            }
        } else if observation.body.is_some() {
            return false;
        }
        prev_seq = observation.seq;
    }
    true
}

fn is_valid_corroborated_body(body: &CorroboratedUsageBody) -> bool {
    if let Some(plan_type) = &body.plan_type
        && (plan_type.is_empty()
            || plan_type.len() > MAX_PLAN_TYPE_BYTES
            || plan_type.eq_ignore_ascii_case("unknown")
            || !plan_type
                .bytes()
                .all(|byte| byte.is_ascii_graphic() && !byte.is_ascii_whitespace()))
    {
        return false;
    }
    if let Some(window) = &body.primary_window
        && !is_valid_corroborated_window(window)
    {
        return false;
    }
    if let Some(window) = &body.secondary_window
        && !is_valid_corroborated_window(window)
    {
        return false;
    }
    if let Some(credits) = &body.credits
        && let Some(balance) = credits.balance
        && (!balance.is_finite() || balance < 0.0)
    {
        return false;
    }
    if let Some(count) = body.reset_credits_available_count
        && count > MAX_QUANTITY
    {
        return false;
    }
    true
}

fn is_valid_corroborated_window(window: &CorroboratedUsageWindow) -> bool {
    if let Some(used_percent) = window.used_percent
        && (!used_percent.is_finite() || !(0.0..=100.0).contains(&used_percent))
    {
        return false;
    }
    if let Some(limit_window_seconds) = window.limit_window_seconds
        && (limit_window_seconds == 0 || limit_window_seconds > MAX_QUANTITY)
    {
        return false;
    }
    if let Some(reset_at) = window.reset_at_epoch_seconds
        && reset_at > MAX_QUANTITY
    {
        return false;
    }
    if let Some(reset_after) = window.reset_after_seconds
        && reset_after > MAX_QUANTITY
    {
        return false;
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    use httpmock::prelude::{MockServer, POST};

    #[tokio::test]
    async fn flushes_subscription_envelope_as_an_axiom_event() {
        let server = MockServer::start_async().await;
        let row =
            r#"{"run_id":"run-1","subscription_account_id":"account-1","cache_write_tokens":null}"#;
        let ingest_endpoint = "/v1/datasets/vm0-subscription-llm-usage-dev/ingest";
        let receipt = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path(ingest_endpoint)
                    .header("authorization", "Bearer test-token")
                    .body(format!("[{row}]"));
                then.status(200).json_body(serde_json::json!({
                    "ingested": 1,
                    "failed": 0
                }));
            })
            .await;
        let ingest = AxiomIngest::new(
            server.url(ingest_endpoint),
            "test-token".to_owned(),
            4096,
            10,
            report_ingest_failure,
        )
        .unwrap();
        let (queue, guard) = ingest.spawn(4, Duration::from_secs(60));
        let mut sink = SubscriptionUsageSink {
            queue,
            guard,
            queue_full: false,
        };
        let envelope = format!("{PREFIX}{row}");
        sink.enqueue(SubscriptionUsageSink::strip_envelope(&envelope).unwrap());
        sink.enqueue("malformed");
        sink.shutdown().await;

        receipt.assert_calls_async(1).await;
    }

    #[tokio::test]
    async fn reads_subscription_usage_observations_and_rejects_incoherent_payloads() {
        use std::os::unix::fs::PermissionsExt;
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::UnixListener;

        let directory = tempfile::Builder::new()
            .permissions(std::fs::Permissions::from_mode(0o700))
            .tempdir()
            .unwrap();
        let listener = UnixListener::bind(directory.path().join("control.sock")).unwrap();
        let (proxy, _crash_rx) = crate::proxy::MitmProxy::noop();
        proxy.set_control_directory_for_test(directory.path().into());
        let run_id = RunId::new_v4();
        let reader = MitmSubscriptionUsageHandle::from(&proxy).for_run(run_id);

        let valid = serde_json::json!({
            "state": "available",
            "runId": run_id,
            "latestSeq": 2,
            "observations": [
                {
                    "seq": 2,
                    "observedAtMs": 1_700_000_000_000_u64,
                    "httpStatus": 200,
                    "bodyVerified": true,
                    "body": {
                        "planType": "pro",
                        "primaryWindow": {
                            "usedPercent": 42.5,
                            "limitWindowSeconds": 18000,
                            "resetAtEpochSeconds": 1_800_000_000_u64,
                            "resetAfterSeconds": 9000
                        },
                        "credits": {
                            "unlimited": false,
                            "balance": 12.5
                        },
                        "resetCreditsAvailableCount": 1
                    }
                }
            ]
        });
        let unavailable = serde_json::json!({
            "state": "unavailable",
            "runId": run_id
        });
        let invalid_seq = serde_json::json!({
            "state": "available",
            "runId": run_id,
            "latestSeq": 2,
            "observations": [
                {
                    "seq": 1,
                    "observedAtMs": 1_700_000_000_000_u64,
                    "httpStatus": 200,
                    "bodyVerified": false
                }
            ]
        });
        let invalid_verified_without_body = serde_json::json!({
            "state": "available",
            "runId": run_id,
            "latestSeq": 2,
            "observations": [
                {
                    "seq": 2,
                    "observedAtMs": 1_700_000_000_000_u64,
                    "httpStatus": 200,
                    "bodyVerified": true
                }
            ]
        });
        let payloads = vec![
            valid,
            unavailable,
            invalid_seq,
            invalid_verified_without_body,
        ];

        let server = tokio::spawn(async move {
            for payload in payloads {
                let (mut stream, _) = listener.accept().await.unwrap();
                let len = stream.read_u32().await.unwrap();
                let mut buf = vec![0; len as usize];
                stream.read_exact(&mut buf).await.unwrap();
                let req: serde_json::Value = serde_json::from_slice(&buf).unwrap();
                assert_eq!(req["method"], "subscription_usage.observations");
                assert_eq!(req["params"]["afterSeq"], 1);
                let reply = serde_json::to_vec(&serde_json::json!({
                    "type": "result",
                    "requestId": req["requestId"],
                    "generation": req["generation"],
                    "data": payload
                }))
                .unwrap();
                stream.write_u32(reply.len() as u32).await.unwrap();
                stream.write_all(&reply).await.unwrap();
                stream.shutdown().await.unwrap();
            }
        });

        let SubscriptionUsageObservations::Available {
            latest_seq,
            observations,
            ..
        } = reader.observations(1).await.unwrap()
        else {
            panic!("expected available observations");
        };
        assert_eq!(latest_seq, 2);
        assert_eq!(observations.len(), 1);
        assert!(observations[0].body_verified);
        assert_eq!(
            observations[0].body.as_ref().unwrap().plan_type.as_deref(),
            Some("pro")
        );

        assert!(matches!(
            reader.observations(1).await.unwrap(),
            SubscriptionUsageObservations::Unavailable { .. }
        ));
        assert!(reader.observations(1).await.is_err());
        assert!(reader.observations(1).await.is_err());
        server.await.unwrap();
    }
}
