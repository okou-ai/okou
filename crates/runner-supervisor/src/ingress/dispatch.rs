//! Delivery-window deduplication. A lost response or expired history never
//! releases accepted execution. Senders retain the original immutable deadline.

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_provider::decode_execution_publication;
use runner_types::{ids::RunId, types::ExecutionContext};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::sync::{OwnedSemaphorePermit, Semaphore, mpsc, watch};

mod preferred_home;
pub(crate) use preferred_home::PreferredHomeProbe;

pub(super) const MAX_BODY: usize =
    api_contracts::generated::constants::runners::DISPATCH_MAX_BODY_BYTES as usize;
const MAX_VALIDITY_MS: u64 =
    api_contracts::generated::constants::runners::DISPATCH_MAX_VALIDITY_MS as u64;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Disposition {
    /// This HTTP attempt acquired no custody. Says nothing about an earlier attempt.
    Busy,
    /// No custody. Only send to peers that offered a separate Home lock deadline.
    HomeBusy,
    Pending,
    Accepted(Instant),
    Rejected,
    Unknown,
    Conflict,
}

impl Disposition {
    pub(super) fn as_str(self) -> &'static str {
        match self {
            Self::Busy => "busy",
            Self::HomeBusy => "homeBusy",
            Self::Pending => "pending",
            Self::Accepted(_) => "accepted",
            Self::Rejected => "rejected",
            Self::Unknown => "unknown",
            Self::Conflict => "conflict",
        }
    }
}

#[derive(Serialize)]
pub(super) struct DispatchTiming {
    #[serde(skip)]
    pub(super) started_at: Instant,
    runner_version: &'static str,
    #[serde(
        rename = "runner_body_read_ms",
        skip_serializing_if = "Option::is_none"
    )]
    pub(super) body_read_ms: Option<f64>,
    #[serde(
        rename = "runner_body_first_frame_ms",
        skip_serializing_if = "Option::is_none"
    )]
    pub(super) body_first_frame_ms: Option<f64>,
    #[serde(
        rename = "runner_body_first_to_last_frame_ms",
        skip_serializing_if = "Option::is_none"
    )]
    pub(super) body_first_to_last_frame_ms: Option<f64>,
    #[serde(
        rename = "runner_body_gzip_decode_ms",
        skip_serializing_if = "Option::is_none"
    )]
    pub(super) body_gzip_decode_ms: Option<f64>,
    #[serde(
        rename = "runner_envelope_parse_ms",
        skip_serializing_if = "Option::is_none"
    )]
    envelope_parse_ms: Option<f64>,
    #[serde(
        rename = "runner_context_decode_ms",
        skip_serializing_if = "Option::is_none"
    )]
    context_decode_ms: Option<f64>,
    #[serde(
        rename = "runner_acceptance_ms",
        skip_serializing_if = "Option::is_none"
    )]
    acceptance_ms: Option<f64>,
}

impl DispatchTiming {
    pub(super) fn start(runner_version: &'static str) -> Self {
        Self {
            started_at: Instant::now(),
            runner_version,
            body_read_ms: None,
            body_first_frame_ms: None,
            body_first_to_last_frame_ms: None,
            body_gzip_decode_ms: None,
            envelope_parse_ms: None,
            context_decode_ms: None,
            acceptance_ms: None,
        }
    }
}

// Dispatch senders and receivers roll independently.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Envelope {
    runner_id: uuid::Uuid,
    heartbeat_generation: u64,
    profile: String,
    not_after: u64,
    execution_context: Box<serde_json::value::RawValue>,
    completed_predecessor_run_id: Option<RunId>,
    preferred_home_checkout: Option<PreferredHomeCheckout>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PreferredHomeCheckout {
    predecessor_run_id: RunId,
    // Bounds deferral before custody. A late retry still selects this source.
    wait_until: u64,
    handoff_until: Option<u64>,
}

struct Record {
    digest: [u8; 32],
    not_after: u64,
    verdict: watch::Sender<Disposition>,
}

pub(crate) struct DispatchIntake {
    records: Mutex<HashMap<RunId, Record>>,
    sender: mpsc::Sender<DispatchWork>,
    slots: Arc<Semaphore>,
    latest_time_ms: AtomicU64,
    preferred_home_probe: Option<PreferredHomeProbe>,
    #[cfg(test)]
    pub(crate) work_queued: Option<Arc<tokio::sync::Notify>>,
}

pub(crate) struct DispatchWork {
    pub context: Option<ExecutionContext>,
    pub profile: String,
    pub completed_predecessor_run_id: Option<RunId>,
    pub preferred_home_source: Option<RunId>,
    pub deadline: tokio::time::Instant,
    pub permit: Option<OwnedSemaphorePermit>,
    verdict: watch::Sender<Disposition>,
}

impl DispatchWork {
    pub fn settle(&self, verdict: Disposition) {
        self.verdict.send_if_modified(|current| {
            if *current != Disposition::Pending {
                return false;
            }
            *current = verdict;
            true
        });
    }
}

impl Drop for DispatchWork {
    fn drop(&mut self) {
        // Unexpected owner loss/panic is not evidence that no work executed.
        self.settle(Disposition::Unknown);
    }
}

pub(crate) async fn reject_queued(mut receiver: mpsc::Receiver<DispatchWork>) {
    receiver.close();
    while let Some(work) = receiver.recv().await {
        work.settle(Disposition::Rejected);
    }
}

pub(crate) fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .ok()
        .and_then(|d| u64::try_from(d.as_millis()).ok())
        .unwrap_or(u64::MAX)
}

impl DispatchIntake {
    pub fn new(
        slots: Arc<Semaphore>,
        preferred_home_probe: Option<PreferredHomeProbe>,
    ) -> (Self, mpsc::Receiver<DispatchWork>) {
        // Constructed before intake is enabled, with the fresh shared transaction slots.
        let (sender, receiver) = mpsc::channel(slots.available_permits());
        (
            Self {
                records: Mutex::new(HashMap::new()),
                sender,
                slots,
                latest_time_ms: AtomicU64::new(0),
                preferred_home_probe,
                #[cfg(test)]
                work_queued: None,
            },
            receiver,
        )
    }

    pub(super) fn try_reserve(&self) -> Option<OwnedSemaphorePermit> {
        self.slots.clone().try_acquire_owned().ok()
    }

    fn observe_time(&self, now: u64) -> u64 {
        // Once history expires, a stale timestamp or clock rollback must not
        // make that original request admissible again.
        self.latest_time_ms
            .fetch_max(now, Ordering::Relaxed)
            .max(now)
    }

    pub(super) fn expire(&self, now: u64) {
        if now == u64::MAX {
            // An invalid wall-clock sample must not erase or poison history.
            return;
        }
        let mut records = self.records.lock().unwrap_or_else(|e| e.into_inner());
        let now = self.observe_time(now);
        records.retain(|_, record| record.not_after > now);
    }

    pub(super) async fn submit(
        &self,
        identity: RunnerProcessIdentity,
        run_id: RunId,
        bytes: &[u8],
        permit: OwnedSemaphorePermit,
        received_at_ms: u64,
        timing: &mut DispatchTiming,
    ) -> Disposition {
        if received_at_ms == u64::MAX {
            return Disposition::Unknown;
        }
        let received_at = tokio::time::Instant::now();
        let now = self.observe_time(received_at_ms);
        let digest: [u8; 32] = Sha256::digest(bytes).into();
        let receiver = {
            let records = self.records.lock().unwrap_or_else(|e| e.into_inner());
            records.get(&run_id).map(|record| {
                if record.not_after <= now {
                    Err(Disposition::Unknown)
                } else if record.digest == digest {
                    Ok(record.verdict.subscribe())
                } else {
                    Err(Disposition::Conflict)
                }
            })
        };
        if let Some(receiver) = receiver {
            drop(permit);
            return match receiver {
                Ok(receiver) => observe(receiver).await,
                Err(verdict) => verdict,
            };
        }
        let parse_started = Instant::now();
        let envelope = serde_json::from_slice::<Envelope>(bytes);
        timing.envelope_parse_ms = Some(parse_started.elapsed().as_secs_f64() * 1000.0);
        let envelope = match envelope {
            Ok(envelope) => envelope,
            Err(_) => return Disposition::Unknown,
        };
        if envelope.runner_id != identity.runner_id()
            || envelope.heartbeat_generation != identity.heartbeat_generation()
        {
            return Disposition::Unknown;
        }
        if envelope.not_after <= now || envelope.not_after > now.saturating_add(MAX_VALIDITY_MS) {
            return Disposition::Unknown;
        }
        // Freeze the remaining validity on a monotonic clock before decoding or
        // waiting for local resources. Wall-clock adjustment must not extend it.
        let deadline = received_at + Duration::from_millis(envelope.not_after - now);
        let decode_started = Instant::now();
        let context = decode_execution_publication(envelope.execution_context.get().as_bytes());
        timing.context_decode_ms = Some(decode_started.elapsed().as_secs_f64() * 1000.0);
        let context = match context {
            Ok(context) if context.run_id == run_id && !context.sandbox_token.is_empty() => context,
            _ => return Disposition::Unknown,
        };
        let mut permit = Some(permit);
        let preferred_home = envelope.preferred_home_checkout.filter(|hint| {
            hint.predecessor_run_id != run_id
                && hint.wait_until <= envelope.not_after
                && context.reuse_key().is_some_and(|key| !key.is_empty())
        });
        // Old API senders only understand Busy. Retire the short probe and
        // response path after sender drain and rollback exclusion (#61127).
        let handoff_until = preferred_home.as_ref().and_then(|hint| {
            hint.handoff_until.filter(|&until| {
                until >= hint.wait_until
                    && until <= envelope.not_after
                    && until <= now.saturating_add(preferred_home::MAX_HANDOFF_MS)
            })
        });
        let probe = self.preferred_home_probe.as_ref().and_then(|probe| {
            let hint = preferred_home.as_ref()?;
            let remaining = handoff_until.unwrap_or(hint.wait_until).checked_sub(now)?;
            if handoff_until.is_none() && remaining > preferred_home::MAX_WAIT_MS {
                return None;
            }
            probe.start(
                &context,
                &envelope.profile,
                hint.predecessor_run_id,
                received_at + Duration::from_millis(remaining),
            )
        });
        let mut contended = false;
        if let Some(probe) = probe {
            // The dedicated hint probe cannot reserve ordinary admission capacity.
            drop(permit.take());
            contended = probe.await;
            if !contended {
                permit = self.try_reserve();
            }
        }
        let mut context = Some(context);
        let mut to_submit = None;
        let receiver = {
            let mut records = self.records.lock().unwrap_or_else(|e| e.into_inner());
            let now = self.observe_time(received_at_ms);
            if envelope.not_after <= now || tokio::time::Instant::now() >= deadline {
                return Disposition::Unknown;
            }
            // A concurrent request may have installed its record during decoding.
            if let Some(record) = records.get(&run_id) {
                if record.not_after <= now {
                    return Disposition::Unknown;
                }
                if record.digest != digest {
                    return Disposition::Conflict;
                }
                record.verdict.subscribe()
            } else {
                let Some(admission_permit) = permit.take() else {
                    // No custody was published. The caller can retry these bytes.
                    drop(records);
                    if contended {
                        tracing::info!(%run_id, "preferred dispatch deferred on Home checkout contention");
                        if handoff_until.is_some() {
                            return Disposition::HomeBusy;
                        }
                    }
                    return Disposition::Busy;
                };
                let (verdict, receiver) = watch::channel(Disposition::Pending);
                to_submit = Some(DispatchWork {
                    context: context.take(),
                    profile: envelope.profile,
                    completed_predecessor_run_id: envelope.completed_predecessor_run_id,
                    preferred_home_source: preferred_home.map(|hint| hint.predecessor_run_id),
                    deadline,
                    permit: Some(admission_permit),
                    verdict: verdict.clone(),
                });
                records.insert(
                    run_id,
                    Record {
                        digest,
                        not_after: envelope.not_after,
                        verdict,
                    },
                );
                receiver
            }
        };
        // A raced duplicate decoded before seeing the installed record. Release
        // its unused context/slot before observing the original admission.
        drop((context, permit));
        // Queueing and failed-send payload destruction do not hold the custody lock.
        let Some(work) = to_submit else {
            return observe(receiver).await;
        };
        match self.sender.try_send(work) {
            Ok(()) =>
            {
                #[cfg(test)]
                if let Some(queued) = &self.work_queued {
                    queued.notify_one();
                }
            }
            Err(error) => error.into_inner().settle(Disposition::Rejected),
        }
        let verdict = observe(receiver).await;
        // Only the attempt that enqueued work can report its custody boundary.
        if let Disposition::Accepted(accepted_at) = verdict {
            timing.acceptance_ms =
                Some(accepted_at.duration_since(timing.started_at).as_secs_f64() * 1000.0);
        }
        verdict
    }
}

async fn observe(mut receiver: watch::Receiver<Disposition>) -> Disposition {
    let wait = async {
        loop {
            let current = *receiver.borrow_and_update();
            if current != Disposition::Pending {
                return current;
            }
            if receiver.changed().await.is_err() {
                return Disposition::Unknown;
            }
        }
    };
    tokio::time::timeout(std::time::Duration::from_secs(10), wait)
        .await
        .unwrap_or(Disposition::Pending)
}

#[cfg(test)]
mod tests;
