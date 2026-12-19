//! Transient previews only. The Guest waits for a publish receipt before
//! advancing chunkIndex, and durable events remain the source of truth.

use super::Scope;
use chrono::{SecondsFormat, Utc};
use runner_rpc_proto::{
    Delivery, ErrorCode, Response, ResponseWriter, SESSION_OUTPUT_DELTA_MAX_BYTES,
    SESSION_OUTPUT_TIMEOUT, SessionOutputDelta,
};
use runner_types::{
    ids::RunId,
    types::{ExecutionContext, SessionOutputPublisher},
};
use sandbox::GuestRpcStream;
use serde::Serialize;
use serde_json::value::RawValue;
use std::sync::Arc;
use tokio::sync::Mutex;
use url::Url;
use uuid::Uuid;
use zeroize::Zeroizing;

// Keep identical to assistantEventIdForRunEvent in the API. The durable
// replacement and the optimistic preview must have the same identity.
const EVENT_NAMESPACE: Uuid = Uuid::from_u128(0xbfec4fb6_d5b8_43e4_a72a_9f58f87d7e01);

pub(super) struct Publisher {
    run: RunId,
    thread: Uuid,
    token: Zeroizing<String>,
    endpoint: Url,
    client: reqwest::Client,
    in_flight: Mutex<()>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Preview {
    thread_id: Uuid,
    run_id: RunId,
    event_id: Uuid,
    created_at: String,
    #[serde(flatten)]
    chunk: SessionOutputDelta,
}

impl Publisher {
    pub(super) fn for_run(context: &ExecutionContext) -> Option<Arc<Self>> {
        let grant = context.session_output_publisher.as_ref()?;
        Self::new(
            context.run_id,
            grant,
            Url::parse("https://rest.ably.io").ok()?,
        )
    }

    pub(super) fn new(
        run: RunId,
        grant: &SessionOutputPublisher,
        mut endpoint: Url,
    ) -> Option<Arc<Self>> {
        endpoint
            .path_segments_mut()
            .ok()?
            .extend(["channels", &grant.channel, "messages"]);
        let client = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .retry(reqwest::retry::never())
            .timeout(SESSION_OUTPUT_TIMEOUT)
            .build()
            .map_err(
                |_| tracing::warn!(run_id = %run, "Failed to initialize session output client"),
            )
            .ok()?;
        Some(Arc::new(Self {
            run,
            thread: grant.thread_id,
            token: Zeroizing::new(grant.token.clone()),
            endpoint,
            client,
            in_flight: Mutex::new(()),
        }))
    }

    pub(super) async fn dispatch(
        &self,
        input: Box<dyn GuestRpcStream>,
        params: &RawValue,
        scope: Scope,
    ) {
        let Ok(chunk) = serde_json::from_str::<SessionOutputDelta>(params.get()) else {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        };
        if chunk.run_event_id.is_empty()
            || chunk.run_event_id.len() > 512
            || chunk.delta.is_empty()
            || chunk.delta.len() > SESSION_OUTPUT_DELTA_MAX_BYTES
        {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        }
        // A single Guest worker already queues these. Do not let concurrent
        // callers occupy all assignment RPC permits waiting for Ably.
        let Ok(_permit) = self.in_flight.try_lock() else {
            scope.error(input, ErrorCode::ResourceExhausted).await;
            return;
        };
        let result = scope.wait(self.publish(chunk)).await;
        let response = match result {
            Some(true) => Response::Result {
                data: RawValue::NULL.to_owned(),
            },
            Some(false) => Response::error(ErrorCode::Unavailable, Delivery::Unknown),
            None => return,
        };
        let mut writer = ResponseWriter::new(input);
        let _ = scope.wait(writer.send(&response)).await;
    }

    async fn publish(&self, chunk: SessionOutputDelta) -> bool {
        let key = format!("{}:{}", self.run, chunk.run_event_id);
        let preview = Preview {
            thread_id: self.thread,
            run_id: self.run,
            event_id: Uuid::new_v5(&EVENT_NAMESPACE, key.as_bytes()),
            created_at: Utc::now().to_rfc3339_opts(SecondsFormat::Millis, true),
            chunk,
        };
        // Ably SDKs decode the JSON encoding before delivering Message.data.
        let Ok(data) = serde_json::to_string(&preview) else {
            return false;
        };
        let response = self
            .client
            .post(self.endpoint.clone())
            .header("X-Ably-Version", "6")
            .bearer_auth(self.token.as_str())
            .json(&serde_json::json!({ "name": self.run, "encoding": "json", "data": data }))
            .send()
            .await;
        let Ok(mut response) = response else {
            return false;
        };
        if !response.status().is_success() {
            return false;
        }
        // Consume the small publish receipt so the connection can be reused.
        loop {
            match response.chunk().await {
                Ok(Some(_)) => continue,
                Ok(None) => return true,
                Err(_) => return false,
            }
        }
    }
}
