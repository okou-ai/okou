use super::{HostSink, Job};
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
        payload: NetworkLogPayload,
    ) -> Result<Box<dyn PreparedNetworkLogRequest>, String> {
        let job = self
            .job
            .as_ref()
            .filter(|job| job.debug_run && job.run == payload.run_id)
            .ok_or("network logs require a matching Debug Run assignment")?;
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

    async fn send(self: Box<Self>) -> Result<reqwest::StatusCode, NetworkLogSendError> {
        let mut provider_requests = Vec::new();
        let mut rows = Vec::new();
        for entry in self.payload.entries {
            let row = network_row(entry, &self.job).ok_or_else(|| NetworkLogSendError {
                message: "invalid network log entry".into(),
                transport: None,
            })?;
            if let Some(request) = provider_request(&row, &self.job) {
                provider_requests.push(request);
            }
            rows.push(row);
        }
        let response = self
            .destination
            .0
            .network
            .ingest_batch(&rows)
            .await
            .map_err(send_error)?;
        // Derived operations are best effort. Their failure
        // must not prevent delivery of subsequent raw network batches.
        for batch in provider_requests.chunks(4096) {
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
    fields.retain(|key, value| allowed(key, value));
    // Native HTTP errors may include wire data. Keep the failure signal for
    // interrupted 2xx responses even when the message cannot be exported.
    if fields.get("type").and_then(Value::as_str) == Some("http")
        && let Some(Value::String(error)) = fields.get_mut("error")
        && !matches!(
            error.as_str(),
            "Connection killed."
                | "Client disconnected."
                | "client disconnected"
                | "connection reset by peer"
                | "peer closed connection"
                | "server closed connection"
                | "timed out"
        )
    {
        *error = "connection error".into();
    }
    fields.insert("_time".into(), time.into());
    fields.insert("runId".into(), json!(job.run));
    fields.insert("userId".into(), json!(job.user));
    Some(Value::Object(fields))
}

// [NETWORK_LOG_FIELDS] Only these fields may leave the host.
fn allowed(key: &str, value: &mut Value) -> bool {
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

fn measurement(row: &Value, key: &str) -> Option<f64> {
    row.get(key)?.as_f64().filter(|v| *v >= 0.0)
}

fn provider_request(row: &Value, job: &Job) -> Option<Value> {
    if row.get("type")?.as_str()? != "http" {
        return None;
    }
    let firewall = row.get("firewall_name")?.as_str()?;
    if !firewall.starts_with("model-provider:") {
        return None;
    }
    measurement(row, "latency_ms")?;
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
    Some(Value::Object(op))
}
