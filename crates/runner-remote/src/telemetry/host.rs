use super::{Job, Sink, events};
use guest_contracts::oom_evidence::OomEvidence;
use runner_types::types::ExecutionContext;
use serde::Serialize;
use serde_json::{Map, Value, json};
use std::sync::Arc;

/// Selected once, before the active run can be released by completion.
#[derive(Clone)]
pub struct HostSink {
    pub(super) sink: Sink,
    pub(super) job: Option<Arc<Job>>,
    pub(super) version: &'static str,
}

impl Sink {
    pub fn for_job(&self, context: &ExecutionContext, version: &'static str) -> Option<HostSink> {
        Some(HostSink {
            sink: self.clone(),
            job: Some(Arc::new(Job::from_context(context)?)),
            version,
        })
    }

    pub fn for_runner(self, version: &'static str) -> HostSink {
        HostSink {
            sink: self,
            job: None,
            version,
        }
    }
}

impl Job {
    pub(super) fn from_context(context: &ExecutionContext) -> Option<Self> {
        let Some(identity) = context
            .subscription_usage_identity
            .as_ref()
            .filter(|id| !id.user_id.is_empty())
        else {
            tracing::warn!(run_id = %context.run_id, "direct telemetry disabled: missing assignment identity");
            return None;
        };
        Some(Self {
            run: context.run_id,
            user: identity.user_id.clone(),
            framework: context.cli_agent_type.clone(),
            subscription: identity.provider_type.clone(),
            capture: context.capture_network_bodies.unwrap_or(false),
        })
    }

    pub(super) fn stamp(&self, fields: &mut Map<String, Value>) {
        fields.insert("source".into(), "sandbox".into());
        fields.insert("sandbox_type".into(), "runner".into());
        fields.insert("run_id".into(), json!(self.run));
        fields.insert("user_id".into(), json!(self.user));
        fields.insert("framework".into(), json!(self.framework));
        if let Some(provider) = &self.subscription {
            fields.insert("subscription_provider_type".into(), json!(provider));
        }
    }
}

impl HostSink {
    pub async fn evidence(&self, evidence: &OomEvidence, sandbox: &str) -> bool {
        let Some(rows) = self
            .job
            .as_ref()
            .and_then(|job| events::evidence_rows(evidence, job, sandbox))
        else {
            return false;
        };
        self.sink.0.metrics.ingest_confirmed(&rows).await
    }

    /// Only Runner-generated SandboxOps come through here. Guest operations
    /// use their narrower RPC schema and cannot supply host dimensions.
    pub async fn operations(&self, ops: &[impl Serialize], hostname: Option<&str>) -> bool {
        let Some(rows) = ops
            .iter()
            .map(|op| self.operation(op, hostname))
            .collect::<Option<Vec<_>>>()
        else {
            return false;
        };
        self.sink.0.operations.ingest_confirmed(&rows).await
    }

    fn operation(&self, op: &impl Serialize, hostname: Option<&str>) -> Option<Value> {
        let Value::Object(mut fields) = serde_json::to_value(op).ok()? else {
            return None;
        };
        let time = fields.remove("ts")?;
        let action = fields.remove("action_type")?;
        fields.insert("_time".into(), time);
        fields.insert("op_type".into(), action);
        for (key, prefix) in [
            ("archive_size_mismatch", "archive_size_mismatch_"),
            ("archive_connection_attempt", "archive_connection_attempt_"),
            ("storage_stage_write", "storage_stage_"),
        ] {
            if let Some(Value::Object(values)) = fields.remove(key) {
                fields.extend(
                    values
                        .into_iter()
                        .map(|(name, v)| (format!("{prefix}{name}"), v)),
                );
            }
        }
        if let Some(Value::Number(n)) = fields.get("runner_heartbeat_generation") {
            fields.insert("runner_heartbeat_generation".into(), n.to_string().into());
        }
        fields.retain(|_, v| !v.is_null() && v.as_str() != Some(""));
        if let Some(hostname) = hostname.filter(|s| !s.is_empty()) {
            fields.insert("runner_hostname".into(), hostname.into());
        }
        fields.insert("runner_version".into(), self.version.into());
        if let Some(job) = &self.job {
            job.stamp(&mut fields);
        } else {
            fields.insert("source".into(), "runner".into());
            fields.insert("runner_auth_type".into(), "official-runner".into());
            fields.insert("sandbox_type".into(), "runner".into());
        }
        Some(Value::Object(fields))
    }
}
