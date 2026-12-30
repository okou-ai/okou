use super::evidence::valid_evidence;
use super::{Assignment, Destinations, GuestQueue, Job};
use chrono::Utc;
use guest_contracts::oom_evidence::decode_evidence;
use serde::Deserialize;
use serde_json::{Value, json, value::RawValue};

/// Each operation targets one fixed dataset. Never merge arbitrary Guest fields into a row.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) enum Batch {
    SystemLog(String),
    Metrics(Vec<Metric>),
    SandboxOperations(Vec<Operation>),
    OomEvidence(Box<RawValue>),
}

#[derive(Deserialize)]
pub(super) struct Metric {
    ts: String,
    cpu: f64,
    mem_used: u64,
    mem_total: u64,
    cpu_steal_percent: Option<f64>,
    scheduled_lag_ms: Option<u64>,
    control_cpu_usage_usec: Option<u64>,
    control_cpu_nr_throttled: Option<u64>,
    control_cpu_throttled_usec: Option<u64>,
    workload_cpu_usage_usec: Option<u64>,
    workload_cpu_nr_throttled: Option<u64>,
    workload_cpu_throttled_usec: Option<u64>,
    rootfs: Option<Value>,
    home: Option<Value>,
}

#[derive(Deserialize)]
pub(super) struct Operation {
    ts: String,
    action_type: String,
    duration_ms: u64,
    success: bool,
    error: Option<String>,
    outcome: Option<String>,
    reason: Option<String>,
    runner_startup_path: Option<guest_contracts::sandbox_startup::SandboxStartupPath>,
}

impl Batch {
    pub(super) fn prepare_ordinary<'a>(
        self,
        sinks: &'a Destinations,
        assignment: &Assignment,
    ) -> Option<(&'a GuestQueue, Vec<Value>)> {
        let id = &assignment.job;
        let (queue, rows) = match self {
            Self::SystemLog(log) if !log.is_empty() => (
                &sinks.guest_system,
                vec![json!({
                    "_time": Utc::now(), "runId": id.run, "userId": id.user, "log": log,
                })],
            ),
            Self::Metrics(items) => (
                &sinks.guest_metrics,
                items.into_iter().map(|item| item.row(id)).collect(),
            ),
            Self::SandboxOperations(items) => (
                &sinks.guest_operations,
                items.into_iter().map(|item| item.row(id)).collect(),
            ),
            Self::SystemLog(_) | Self::OomEvidence(_) => return None,
        };
        (!rows.is_empty()).then_some((queue, rows))
    }
}

pub(super) fn prepare_incident(raw: &RawValue, assignment: &Assignment) -> Option<Vec<Value>> {
    let rows = evidence_rows(
        &decode_evidence(raw.get().as_bytes()).ok()?,
        &assignment.job,
        &assignment.sandbox,
    )?;
    (!rows.is_empty()).then_some(rows)
}

impl Metric {
    fn row(self, id: &Job) -> Value {
        let mut row = json!({
            "_time": self.ts, "runId": id.run, "userId": id.user, "cpu": self.cpu,
            "mem_used": self.mem_used, "mem_total": self.mem_total,
            "cpu_steal_percent": self.cpu_steal_percent, "scheduled_lag_ms": self.scheduled_lag_ms,
            "control_cpu_usage_usec": self.control_cpu_usage_usec,
            "control_cpu_nr_throttled": self.control_cpu_nr_throttled,
            "control_cpu_throttled_usec": self.control_cpu_throttled_usec,
            "workload_cpu_usage_usec": self.workload_cpu_usage_usec,
            "workload_cpu_nr_throttled": self.workload_cpu_nr_throttled,
            "workload_cpu_throttled_usec": self.workload_cpu_throttled_usec,
        });
        if let Some(fields) = row.as_object_mut() {
            fields.retain(|_, v| !v.is_null());
            for (prefix, sample) in [("rootfs", self.rootfs), ("home", self.home)] {
                if let Some(sample) = sample.and_then(filesystem) {
                    for (key, counter) in sample {
                        fields.insert(format!("{prefix}_{key}"), counter);
                    }
                }
            }
        }
        row
    }
}

// Reject a malformed optional sample without losing the other metrics.
fn filesystem(sample: Value) -> Option<serde_json::Map<String, Value>> {
    let mut counters = serde_json::Map::new();
    for unit in ["bytes", "inodes"] {
        let mut read = |name: &str| {
            let key = format!("{name}_{unit}");
            let n = sample.get(&key)?.as_u64()?;
            counters.insert(key, n.into());
            Some(n)
        };
        let total = read("total")?;
        if total > (1 << 53) - 1 || read("available")? > total.checked_sub(read("used")?)? {
            return None;
        }
    }
    Some(counters)
}

impl Operation {
    fn row(self, id: &Job) -> Value {
        let mut row = json!({
            "_time": self.ts, "op_type": self.action_type,
            "duration_ms": self.duration_ms, "success": self.success, "error": self.error,
            "outcome": self.outcome, "reason": self.reason, "runner_startup_path": self.runner_startup_path,
        });
        if let Some(fields) = row.as_object_mut() {
            id.stamp(fields);
            fields.retain(|_, v| !v.is_null() && v.as_str() != Some(""));
        }
        row
    }
}

pub(super) fn evidence_rows(
    evidence: &guest_contracts::oom_evidence::OomEvidence,
    id: &Job,
    sandbox: &str,
) -> Option<Vec<Value>> {
    if !valid_evidence(evidence) {
        return None;
    }
    let identity = json!({
        "runId": id.run, "userId": id.user, "sandboxId": sandbox,
        "operation_id": evidence.operation_id, "guest_boot_id": evidence.guest_boot_id,
        "started_boottime_us": evidence.started_boottime_us, "kernel_cursor": evidence.kernel_cursor,
        "ingested_at": Utc::now(), "dropped_incidents": evidence.dropped_incidents,
    });
    let mut rows = vec![json!({
        "type": "guest_memory_snapshot", "_time": evidence.sampled_at,
        "sampled_at": evidence.sampled_at, "kernel_status": evidence.kernel_status, "groups": evidence.groups,
    })];
    for incident in &evidence.incidents {
        rows.push(json!({
            "type": "guest_oom_incident", "_time": incident.captured_at,
            "incident_id": incident.id, "captured_at": incident.captured_at, "reason": incident.reason,
            "after_observation": incident.after_observation, "before_cleanup": incident.before_cleanup,
            "kernel_status": incident.kernel_status, "kernel_events": incident.kernel_events, "groups": incident.groups,
        }));
    }
    for row in &mut rows {
        row.as_object_mut()?.extend(identity.as_object()?.clone());
    }
    Some(rows)
}
