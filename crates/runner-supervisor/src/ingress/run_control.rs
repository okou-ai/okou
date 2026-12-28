//! Collection controls for a single Runner process generation.
#[cfg(test)]
mod tests;

use std::collections::HashSet;
use std::time::Duration;

use api_contracts::generated::constants::runners::{
    CONNECTOR_RUNTIME_SYNC_TARGETS_MAX, RUNNER_CONTROL_MAX_BODY_BYTES, RUNNER_CONTROL_MAX_RUNS,
    RUNNER_CONTROL_MAX_TARGET_PAIRS,
};
use runner_provider::{BrowserInvalidation, RunCancellationMode, RunControl};
use runner_types::{ids::RunId, types::ConnectorRuntimeTarget};
use serde::{Deserialize, Deserializer};
use serde_json::value::RawValue;
use uuid::{Uuid, Variant};

use super::framing::{ContentEncodingPolicy, read_json_body, validate_json_control_request};
use super::route::canonical_uuid;
use super::{
    Bytes, Full, Incoming, IngressHandler, Request, Response, StatusCode, response,
    uncached_json_response,
};

const MAX_BODY: usize = RUNNER_CONTROL_MAX_BODY_BYTES as usize;
const BODY_TIMEOUT: Duration = Duration::from_secs(2);

// Match the contracts' uuid().lowercase(), including the two special UUIDs.
fn control_uuid(text: &str) -> Option<Uuid> {
    let id = canonical_uuid(text)?;
    (id.is_nil()
        || id.is_max()
        || (id.get_variant() == Variant::RFC4122 && matches!(id.get_version_num(), 1..=8)))
    .then_some(id)
}

pub(super) enum BatchRoute {
    Cancel,
    ActiveInput,
    Browser,
    Connector,
}

impl BatchRoute {
    pub(super) fn from_path(path: &str) -> Option<Self> {
        match path {
            "cancel" => Some(Self::Cancel),
            "active-input" => Some(Self::ActiveInput),
            "browser/invalidate" => Some(Self::Browser),
            "connector-runtime/wake" => Some(Self::Connector),
            _ => None,
        }
    }
}

enum Action {
    Cancel(RunCancellationMode),
    ActiveInput,
    Browser(BrowserInvalidation),
    Connector(Vec<ConnectorRuntimeTarget>),
}

struct Batch {
    runs: Vec<RunId>,
    action: Action,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct Cancel {
    run_ids: Vec<String>,
    mode: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct ActiveInput {
    run_ids: Vec<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct Browser {
    run_ids: Vec<String>,
    // Only an explicit null selects all bindings. Missing is an error.
    #[serde(deserialize_with = "Option::deserialize")]
    instance_id: Option<String>,
    #[serde(default, deserialize_with = "window_id")]
    primary_window_id: Option<i64>,
}

fn window_id<'de, D: Deserializer<'de>>(de: D) -> Result<Option<i64>, D::Error> {
    // Optional, but never nullable.
    i64::deserialize(de).map(Some)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct Connector<'a> {
    run_ids: Vec<String>,
    #[serde(borrow)]
    targets: Vec<&'a RawValue>,
}

#[derive(Deserialize)]
#[serde(
    tag = "kind",
    rename_all = "lowercase",
    rename_all_fields = "camelCase",
    deny_unknown_fields
)]
enum Target {
    Builtin { connector_slug: String },
    Custom { custom_connector_id: String },
}

impl Target {
    fn validate(self) -> Option<ConnectorRuntimeTarget> {
        Some(match self {
            Self::Builtin { connector_slug } => {
                if connector_slug.len() > 64
                    || connector_slug.is_empty()
                    || connector_slug.starts_with('-')
                    || !connector_slug
                        .bytes()
                        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
                {
                    return None;
                }
                ConnectorRuntimeTarget::Builtin { connector_slug }
            }
            Self::Custom {
                custom_connector_id,
            } => {
                control_uuid(&custom_connector_id)?;
                ConnectorRuntimeTarget::Custom {
                    custom_connector_id,
                }
            }
        })
    }
}

// Serde structs and tagged enums also accept positional arrays. Both the
// request envelope and each connector identity must be JSON objects.
fn decode_object<'a, T: Deserialize<'a>>(body: &'a [u8]) -> Option<T> {
    if body.trim_ascii_start().first() != Some(&b'{') {
        return None;
    }
    serde_json::from_slice(body).ok()
}

impl Batch {
    fn decode(route: BatchRoute, body: &[u8]) -> Option<Self> {
        let (ids, action) = match route {
            BatchRoute::Cancel => {
                let Cancel { run_ids, mode } = decode_object(body)?;
                let mode = match mode.as_str() {
                    "cooperative" => RunCancellationMode::Cooperative,
                    "hard" => RunCancellationMode::Hard,
                    _ => return None,
                };
                (run_ids, Action::Cancel(mode))
            }
            BatchRoute::ActiveInput => {
                let ActiveInput { run_ids } = decode_object(body)?;
                (run_ids, Action::ActiveInput)
            }
            BatchRoute::Browser => {
                let Browser {
                    run_ids,
                    instance_id,
                    primary_window_id,
                } = decode_object(body)?;
                let scope = match (instance_id, primary_window_id) {
                    (None, None) => BrowserInvalidation::Run,
                    (Some(id), None) => BrowserInvalidation::Instance(control_uuid(&id)?),
                    (Some(id), Some(window @ 0..=9_007_199_254_740_991)) => {
                        BrowserInvalidation::Window(control_uuid(&id)?, window)
                    }
                    _ => return None,
                };
                (run_ids, Action::Browser(scope))
            }
            BatchRoute::Connector => {
                let Connector { run_ids, targets } = decode_object(body)?;
                if !(1..=CONNECTOR_RUNTIME_SYNC_TARGETS_MAX as usize).contains(&targets.len())
                    || run_ids.len() * targets.len() > RUNNER_CONTROL_MAX_TARGET_PAIRS as usize
                {
                    return None;
                }
                let targets = targets
                    .into_iter()
                    .map(|raw| decode_object::<Target>(raw.get().as_bytes())?.validate())
                    .collect::<Option<Vec<_>>>()?;
                if targets.iter().collect::<HashSet<_>>().len() != targets.len() {
                    return None;
                }
                (run_ids, Action::Connector(targets))
            }
        };
        if !(1..=RUNNER_CONTROL_MAX_RUNS as usize).contains(&ids.len()) {
            return None;
        }
        let runs = ids
            .iter()
            .map(|id| control_uuid(id).map(RunId::from))
            .collect::<Option<Vec<_>>>()?;
        if runs.iter().collect::<HashSet<_>>().len() != runs.len() {
            return None;
        }
        Some(Self { runs, action })
    }

    async fn admit(self, control: &RunControl) -> Result<Vec<RunId>, StatusCode> {
        let mut unresolved = Vec::new();
        match self.action {
            Action::Cancel(mode) => {
                let handles = control.cancellations.handles_for(&self.runs).await;
                for handle in handles.values() {
                    handle.observe_stop_intent(mode);
                }
            }
            Action::ActiveInput => {
                for run in self.runs {
                    control.input.notify(run);
                }
            }
            Action::Browser(scope) => {
                if let Some(browser) = &control.browser {
                    for run in self.runs {
                        if !browser.invalidate(run, scope) {
                            unresolved.push(run);
                        }
                    }
                }
            }
            Action::Connector(targets) => {
                if !control
                    .connectors
                    .notify_connector_runtime_batch(&self.runs, &targets, &control.shutdown)
                    .await
                {
                    return Err(StatusCode::SERVICE_UNAVAILABLE);
                }
            }
        }
        Ok(unresolved)
    }
}

impl IngressHandler {
    pub(super) async fn handle_run_control(
        &self,
        request: Request<Incoming>,
        route: BatchRoute,
    ) -> Response<Full<Bytes>> {
        if let Err(status) =
            validate_json_control_request(&request, ContentEncodingPolicy::UnencodedOnly, MAX_BODY)
        {
            return response(status, "");
        }
        if !self.has_current_heartbeat_generation(&request) {
            return response(StatusCode::CONFLICT, "");
        }
        let Some(control) = self.run_control.get() else {
            return response(StatusCode::SERVICE_UNAVAILABLE, "");
        };
        let body = match read_json_body(request.into_body(), MAX_BODY, BODY_TIMEOUT, || {}).await {
            Ok(body) => body,
            Err(status) => return response(status, ""),
        };
        let Some(batch) = Batch::decode(route, &body) else {
            return response(StatusCode::BAD_REQUEST, "");
        };
        let unresolved = tokio::select! {
            biased;
            () = control.shutdown.cancelled() => return response(StatusCode::SERVICE_UNAVAILABLE, ""),
            result = batch.admit(control) => match result {
                Ok(ids) => ids,
                Err(status) => return response(status, ""),
            },
        };
        uncached_json_response(
            StatusCode::OK,
            &serde_json::json!({"unresolvedRunIds": unresolved}).to_string(),
        )
    }
}
