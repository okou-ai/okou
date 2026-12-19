use super::{HostSink, Job};
use chrono::Utc;
use runner_network::axiom_ingest::IngestFailure;
use runner_network::network_log_transport::{
    NetworkLogHttpClient, NetworkLogRequestContext, NetworkLogSendError,
    NetworkLogTransportFailure, PreparedNetworkLogRequest,
};
use runner_network::network_logs::NetworkLogPayload;
use serde_json::{Map, Value, json};
use std::sync::Arc;

struct Upload {
    destination: super::Sink,
    job: Arc<Job>,
    context: NetworkLogRequestContext,
    payload: NetworkLogPayload,
}

impl NetworkLogHttpClient for HostSink {
    fn prepare_network_log_upload(
        &self,
        _sandbox_token: &str,
        payload: NetworkLogPayload,
    ) -> Result<Box<dyn PreparedNetworkLogRequest>, String> {
        let job = self
            .job
            .as_ref()
            .filter(|job| job.run.to_string() == payload.run_id)
            .ok_or("network logs require a matching assignment")?;
        Ok(Box::new(Upload {
            destination: self.sink.clone(),
            job: job.clone(),
            context: NetworkLogRequestContext {
                client_request_id: uuid::Uuid::new_v4().to_string(),
                client_session_id: self.sink.0.session_id.clone(),
                client_version: self.version.into(),
            },
            payload,
        }))
    }
}

#[async_trait::async_trait]
impl PreparedNetworkLogRequest for Upload {
    fn context(&self) -> &NetworkLogRequestContext {
        &self.context
    }

    async fn send(self: Box<Self>) -> Result<reqwest::Response, NetworkLogSendError> {
        let mut traffic = Traffic::default();
        let mut rows = Vec::new();
        for entry in self.payload.into_entries() {
            let row = network_row(entry, &self.job).ok_or_else(|| NetworkLogSendError {
                message: "invalid network log entry".into(),
                transport: None,
            })?;
            traffic.observe(&row, &self.job);
            rows.push(row);
        }
        let response = self
            .destination
            .0
            .network
            .ingest_batch(&rows)
            .await
            .map_err(send_error)?;
        // Derived operations are best effort, as on the webhook. Their failure
        // must not prevent delivery of subsequent raw network batches.
        for batch in traffic.finish(&self.job).chunks(4096) {
            self.destination.0.operations.ingest_confirmed(batch).await;
        }
        Ok(response)
    }
}

fn send_error(error: IngestFailure) -> NetworkLogSendError {
    let transport = match error {
        IngestFailure::Request { timeout } => Some(NetworkLogTransportFailure {
            kind: if timeout { "timeout" } else { "transport" },
            cause: "axiom_request",
        }),
        _ => None,
    };
    NetworkLogSendError {
        message: format!("network log Axiom ingest failed: {error:?}"),
        transport,
    }
}

fn network_row(entry: Value, job: &Job) -> Option<Value> {
    let Value::Object(mut fields) = entry else {
        return None;
    };
    let Value::String(time) = fields.remove("timestamp")? else {
        return None;
    };
    fields.retain(|key, value| allowed(key, value, job.capture));
    fields.insert("_time".into(), time.into());
    fields.insert("runId".into(), json!(job.run));
    fields.insert("userId".into(), json!(job.user));
    Some(Value::Object(fields))
}

// [NETWORK_LOG_FIELDS] Match networkLogEntrySchema in api-contracts. Keep the existing producer
// redaction and require explicit body capture even for local JSONL input.
fn allowed(key: &str, value: &mut Value, capture: bool) -> bool {
    match key {
        "type"
        | "action"
        | "host"
        | "method"
        | "url"
        | "model_catalog_cache_status"
        | "model_catalog_cache_upstream_encoding"
        | "model_catalog_cache_bypass_reason"
        | "model_catalog_prefetch_role"
        | "dns_event"
        | "dns_query_type"
        | "dns_result"
        | "dns_serial"
        | "firewall_base"
        | "firewall_name"
        | "audit_event_id"
        | "firewall_source_id"
        | "firewall_permission"
        | "firewall_rule_match"
        | "firewall_error"
        | "upstream_binding_reason"
        | "upstream_binding_trusted_host"
        | "upstream_binding_request_host"
        | "upstream_binding_server_address"
        | "upstream_binding_server_peername"
        | "upstream_binding_server_sockname"
        | "upstream_binding_client_sockname"
        | "upstream_binding_server_id"
        | "upstream_binding_client_id"
        | "upstream_binding_direct_binding_host"
        | "upstream_binding_direct_binding_kinds"
        | "upstream_binding_client_binding_hosts"
        | "connector_diagnostic_slug"
        | "connector_diagnostic_reason"
        | "connector_diagnostic_base"
        | "connector_route_reason"
        | "error" => value.is_string(),
        "port"
        | "url_original_char_count"
        | "status"
        | "latency_ms"
        | "request_size"
        | "response_size"
        | "model_catalog_cache_entry_age_ms"
        | "model_catalog_cache_validation_latency_ms"
        | "model_catalog_cache_eviction_count"
        | "upstream_binding_request_port"
        | "upstream_binding_direct_binding_port"
        | "upstream_binding_client_binding_count" => value.is_number(),
        "url_truncated"
        | "browser_user_agent"
        | "firewall_billable"
        | "upstream_binding_server_connected"
        | "upstream_binding_direct_binding_present"
        | "upstream_binding_client_binding_match"
        | "upstream_binding_client_binding_endpoint_match"
        | "auth_cache_hit"
        | "auth_url_rewrite" => value.is_boolean(),
        "openrouter" => openrouter(value),
        "firewall_params" => value
            .as_object()
            .is_some_and(|map| map.values().all(Value::is_string)),
        "connector_diagnostic_env_names"
        | "connector_route_candidates"
        | "auth_resolved_secrets"
        | "auth_refreshed_connectors"
        | "auth_refreshed_secrets" => value
            .as_array()
            .is_some_and(|items| items.iter().all(Value::is_string)),
        "request_headers" | "response_headers" => {
            capture
                && value
                    .as_object()
                    .is_some_and(|map| map.values().all(Value::is_string))
        }
        "request_headers_truncated"
        | "request_body_truncated"
        | "response_headers_truncated"
        | "response_body_truncated" => capture && value.is_boolean(),
        "request_body" | "request_body_encoding" | "response_body" | "response_body_encoding" => {
            capture && value.is_string()
        }
        _ => false,
    }
}

fn openrouter(value: &mut Value) -> bool {
    let Some(fields) = value.as_object_mut() else {
        return false;
    };
    fields.retain(|key, value| match key.as_str() {
        "generation_id" => value.as_str().is_some_and(|id| {
            id.len() <= 128
                && id.strip_prefix("gen-").is_some_and(|suffix| {
                    !suffix.is_empty()
                        && suffix
                            .bytes()
                            .all(|b| b.is_ascii_alphanumeric() || b == b'-')
                })
        }),
        "model" | "provider" => value
            .as_str()
            .is_some_and(|s| !s.is_empty() && s.len() <= 128),
        "attempts_incomplete" => value.is_boolean(),
        "attempts" => value.as_array_mut().is_some_and(|items| {
            items.len() <= 32
                && items.iter_mut().all(|item| {
                    let Some(item) = item.as_object_mut() else {
                        return false;
                    };
                    item.retain(|name, v| match name.as_str() {
                        "model" | "provider" => {
                            v.as_str().is_some_and(|s| !s.is_empty() && s.len() <= 128)
                        }
                        "status" => v
                            .as_u64()
                            .is_some_and(|status| (100..=599).contains(&status)),
                        _ => false,
                    });
                    item.len() == 3
                })
        }),
        _ => false,
    });
    true
}

// Same per-upload aggregation as recordTelemetryNetworkOperations in the API.
#[derive(Default)]
struct Traffic {
    operations: Vec<Value>,
    tx: f64,
    rx: f64,
    longest: f64,
    connections: usize,
    has_sizes: bool,
}

fn measurement(row: &Value, key: &str) -> Option<f64> {
    row.get(key)?.as_f64().filter(|v| *v >= 0.0)
}

impl Traffic {
    fn observe(&mut self, row: &Value, job: &Job) {
        let kind = row.get("type").and_then(Value::as_str);
        if kind == Some("dns") {
            return;
        }
        for (key, sum) in [
            ("request_size", &mut self.tx),
            ("response_size", &mut self.rx),
        ] {
            if let Some(size) = measurement(row, key) {
                *sum = (*sum + size).min(9_007_199_254_740_991.0);
                self.has_sizes = true;
            }
        }
        if !matches!(kind, Some("http" | "tcp")) {
            return;
        }
        self.connections += 1;
        let Some(latency) = measurement(row, "latency_ms") else {
            return;
        };
        self.longest = self.longest.max(latency);
        let Some(firewall) = row.get("firewall_name").and_then(Value::as_str) else {
            return;
        };
        if kind != Some("http") || !firewall.starts_with("model-provider:") {
            return;
        }
        let status = row.get("status");
        let success = row.get("error").is_none()
            && status
                .and_then(Value::as_f64)
                .is_some_and(|s| (200.0..400.0).contains(&s));
        let mut op = Map::new();
        job.stamp(&mut op);
        op.insert("_time".into(), json!(row.get("_time")));
        op.insert("op_type".into(), "model_provider_request".into());
        op.insert("success".into(), success.into());
        op.insert("duration_ms".into(), json!(row.get("latency_ms")));
        op.insert("firewall_name".into(), firewall.into());
        if let Some(status) = status {
            op.insert("http_status".into(), status.clone());
        }
        for key in ["request_size", "response_size"] {
            if measurement(row, key).is_some() {
                op.insert(key.into(), json!(row.get(key)));
            }
        }
        self.operations.push(Value::Object(op));
    }

    fn finish(mut self, job: &Job) -> Vec<Value> {
        if self.has_sizes || self.connections > 0 {
            let mut summary = json!({
                "_time": Utc::now(), "op_type": "sandbox_network_summary", "success": true,
                "duration_ms": self.longest, "max_conn_duration_ms": self.longest,
                "net_tx_bytes": self.tx, "net_rx_bytes": self.rx, "conn_count": self.connections,
            });
            if let Some(fields) = summary.as_object_mut() {
                job.stamp(fields);
            }
            self.operations.push(summary);
        }
        self.operations
    }
}
