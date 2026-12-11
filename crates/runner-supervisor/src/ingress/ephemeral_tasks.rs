use api_contracts::generated::constants::runners::EPHEMERAL_TASK_MAX_BODY_BYTES;
use api_contracts::generated::types::runners::ephemeral_tasks::Request as TaskRequest;
use tokio::sync::{mpsc, oneshot};
use tokio_util::sync::CancellationToken;

use super::framing::{ContentEncodingPolicy, read_json_body, validate_json_control_request};
use super::{
    Bytes, Duration, Full, Incoming, IngressHandler, Request, Response, StatusCode, response,
    uncached_json_response,
};
use crate::ephemeral_task::{PreflightError, PreparedRequest, TaskOutcome};

const MAX_BODY: usize = EPHEMERAL_TASK_MAX_BODY_BYTES as usize;
const BODY_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_PENDING_REQUESTS: usize = 2;

pub(crate) struct EphemeralTaskIntake(mpsc::Sender<EphemeralSubmission>);

pub(crate) struct EphemeralSubmission {
    pub(crate) request: PreparedRequest,
    pub(crate) cancel: CancellationToken,
    pub(crate) reply: oneshot::Sender<TaskOutcome>,
}

impl EphemeralTaskIntake {
    pub(crate) fn new() -> (Self, mpsc::Receiver<EphemeralSubmission>) {
        let (tx, rx) = mpsc::channel(MAX_PENDING_REQUESTS);
        (Self(tx), rx)
    }
}

pub(crate) async fn reject_queued(mut rx: mpsc::Receiver<EphemeralSubmission>) {
    rx.close();
    while let Some(work) = rx.recv().await {
        let _ = work.reply.send(TaskOutcome::Unavailable);
    }
}

impl IngressHandler {
    pub(super) async fn handle_ephemeral_task(
        &self,
        request: Request<Incoming>,
    ) -> Response<Full<Bytes>> {
        if let Err(status) =
            validate_json_control_request(&request, ContentEncodingPolicy::UnencodedOnly, MAX_BODY)
        {
            return response(status, "");
        }
        if !self.has_current_heartbeat_generation(&request) {
            return response(StatusCode::CONFLICT, "");
        }
        let Some(intake) = self.ephemeral_tasks.get() else {
            return response(StatusCode::SERVICE_UNAVAILABLE, "");
        };
        let body = match read_json_body(request.into_body(), MAX_BODY, BODY_TIMEOUT, || {}).await {
            Ok(body) => body,
            Err(status) => return response(status, ""),
        };
        let Ok(task) = serde_json::from_slice::<TaskRequest>(&body) else {
            return response(StatusCode::BAD_REQUEST, "");
        };
        drop(body);
        let request = match PreparedRequest::prepare(task) {
            Ok(request) => request,
            Err(PreflightError::Invalid) => return response(StatusCode::BAD_REQUEST, ""),
            Err(PreflightError::TooLarge) => return response(StatusCode::PAYLOAD_TOO_LARGE, ""),
        };
        let (reply, result) = oneshot::channel();
        let cancel = CancellationToken::new();
        // The HTTP/1 service future is dropped when its peer disconnects.
        // Cancellation asks the reactor-owned task to clean up its VM.
        let _cancel_on_drop = cancel.clone().drop_guard();
        match intake.0.try_send(EphemeralSubmission {
            request,
            cancel,
            reply,
        }) {
            Ok(()) => {}
            Err(mpsc::error::TrySendError::Full(_)) => {
                return response(StatusCode::TOO_MANY_REQUESTS, "");
            }
            Err(mpsc::error::TrySendError::Closed(_)) => {
                return response(StatusCode::SERVICE_UNAVAILABLE, "");
            }
        }
        match result.await {
            Ok(TaskOutcome::Completed(outcome)) => match serde_json::to_string(&outcome) {
                Ok(body) => uncached_json_response(StatusCode::OK, &body),
                Err(_) => response(StatusCode::INTERNAL_SERVER_ERROR, ""),
            },
            Ok(TaskOutcome::Busy) => response(StatusCode::TOO_MANY_REQUESTS, ""),
            Ok(TaskOutcome::Unavailable) => response(StatusCode::SERVICE_UNAVAILABLE, ""),
            Ok(TaskOutcome::Failed) | Err(_) => response(StatusCode::INTERNAL_SERVER_ERROR, ""),
        }
    }
}

#[cfg(test)]
mod tests;
