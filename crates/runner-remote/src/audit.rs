//! Durable API receipts contain identities and outcomes, never command or input data.
use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_provider::HttpClient;
use runner_types::ids::RunId;
use serde::Serialize;
use uuid::Uuid;

pub(crate) struct Operation {
    pub(crate) run: RunId,
    pub(crate) connection: Uuid,
    pub(crate) kind: &'static str,
    pub(crate) operation: &'static str,
    pub(crate) session: Option<Uuid>,
    pub(crate) access_event_id: Option<Uuid>,
    pub(crate) success: bool,
    pub(crate) exit_code: Option<u32>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Receipt<'a> {
    event_id: Uuid,
    connection_id: Uuid,
    connection_kind: &'static str,
    operation: &'static str,
    session_id: Option<Uuid>,
    access_event_id: Uuid,
    success: bool,
    exit_code: Option<u32>,
    occurred_at: String,
    runner_identity: Identity<'a>,
}
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Identity<'a> {
    runner_id: &'a str,
    heartbeat_generation: u64,
}

pub(crate) async fn report(
    http: &HttpClient,
    token: &str,
    identity: &RunnerProcessIdentity,
    operation: Operation,
) {
    // The additive resolve header is both an immutable handoff and the API's
    // receipt capability. Older API versions do not advertise this endpoint.
    // Retire this bridge once those serving APIs have drained and are excluded
    // from supported rollback targets; follow-up is tracked in the owning PR.
    let Some(access_event_id) = operation.access_event_id else {
        return;
    };
    let runner_id = identity.runner_id().to_string();
    let body = Receipt {
        event_id: Uuid::new_v4(),
        connection_id: operation.connection,
        connection_kind: operation.kind,
        operation: operation.operation,
        session_id: operation.session,
        access_event_id,
        success: operation.success,
        exit_code: operation.exit_code,
        occurred_at: chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true),
        runner_identity: Identity {
            runner_id: &runner_id,
            heartbeat_generation: identity.heartbeat_generation(),
        },
    };
    let route = api_contracts::generated::routes::runners::runs::by_run_id::remote_audit::route(
        api_contracts::generated::routes::runners::runs::by_run_id::remote_audit::Params {
            run_id: &operation.run.to_string(),
        },
    );
    // The server deduplicates this stable event identity if the transport retries.
    let work = http
        .request_resolved_route(route, token)
        .retry_transient(3, std::time::Duration::from_millis(100))
        .json(&body)
        .send("remote_audit");
    let confirmed = matches!(tokio::time::timeout(std::time::Duration::from_secs(2), work).await,
        Ok(Ok(response)) if response.status().is_success());
    if !confirmed {
        tracing::warn!(run_id = %operation.run, connection_id = %operation.connection, "Remote audit receipt was not confirmed");
    }
}
