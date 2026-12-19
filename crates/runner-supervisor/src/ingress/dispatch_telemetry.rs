//! Host-owned observations of authenticated dispatch attempts, including replays.
use super::dispatch::{DispatchTiming, Disposition};
use hyper::{HeaderMap, StatusCode};
use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_network::axiom_ingest::IngestItem;
use runner_types::ids::RunId;
use serde::Serialize;
use uuid::Uuid;

/// Old API builds omit this header. Never use it for custody or deduplication.
pub(super) fn attempt_id(headers: &HeaderMap) -> Option<Uuid> {
    let mut values = headers.get_all("x-okou-dispatch-attempt-id").iter();
    let value = values.next()?;
    if values.next().is_some() {
        return None;
    }
    Uuid::try_parse_ascii(value.as_bytes()).ok()
}

#[derive(Serialize)]
pub(super) struct Operation {
    _time: String,
    op_type: &'static str,
    source: &'static str,
    sandbox_type: &'static str,
    runner_id: Uuid,
    heartbeat_generation: u64,
    run_id: RunId,
    #[serde(skip_serializing_if = "Option::is_none")]
    dispatch_attempt_id: Option<Uuid>,
    http_status: u16,
    dispatch_outcome: &'static str,
    success: bool,
    duration_ms: f64,
    #[serde(flatten)]
    timing: DispatchTiming,
}

impl Operation {
    pub(super) fn new(
        identity: RunnerProcessIdentity,
        run_id: RunId,
        dispatch_attempt_id: Option<Uuid>,
        timing: DispatchTiming,
        result: Result<Disposition, StatusCode>,
        status: StatusCode,
    ) -> Self {
        Self {
            _time: chrono::Utc::now().to_rfc3339(),
            op_type: "runner_dispatch",
            source: "runner",
            sandbox_type: "runner",
            runner_id: identity.runner_id(),
            heartbeat_generation: identity.heartbeat_generation(),
            run_id,
            dispatch_attempt_id,
            http_status: status.as_u16(),
            dispatch_outcome: result.map_or("error", Disposition::as_str),
            success: matches!(result, Ok(Disposition::Accepted(_))),
            duration_ms: timing.started_at.elapsed().as_secs_f64() * 1000.0,
            timing,
        }
    }
}

impl IngestItem for Operation {
    fn events(&mut self) -> impl Iterator<Item = Vec<u8>> + Send {
        serde_json::to_vec(self).into_iter()
    }
}
