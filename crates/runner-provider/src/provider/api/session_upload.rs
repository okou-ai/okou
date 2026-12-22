//! Authorize one producer with the current collector's identity. Keep Runner
//! credentials, API retries and signed object requests on separate transports.

use std::time::Duration;

use base64::Engine;
use reqwest::{Client, RequestBuilder, StatusCode};
use serde::Deserialize;
use uuid::Uuid;

use super::{
    ApiClient, ProviderError, ProviderResult, RunId, RunnerProcessIdentity, SessionBackupReader,
    routes,
};

pub struct SessionBackupWriter {
    api: ApiClient,
    identity: RunnerProcessIdentity,
    object: Client,
}

impl SessionBackupReader {
    /// Use the collector's current heartbeat even when the Home was published
    /// by another process generation on this host.
    pub fn writer(&self) -> ProviderResult<SessionBackupWriter> {
        self.build_writer(true)
    }

    /// Permit HTTP only in the loopback object-store fixture.
    #[cfg(feature = "test-support")]
    pub fn writer_for_test(&self) -> ProviderResult<SessionBackupWriter> {
        self.build_writer(false)
    }

    fn build_writer(&self, https_only: bool) -> ProviderResult<SessionBackupWriter> {
        let object = Client::builder()
            .https_only(https_only)
            .redirect(reqwest::redirect::Policy::none())
            .retry(reqwest::retry::never())
            .build()
            .map_err(|_| ProviderError::Internal("session upload client unavailable".into()))?;
        Ok(SessionBackupWriter {
            api: self.api.clone(),
            identity: self.identity,
            object,
        })
    }
}

pub enum SessionUpload {
    Exists,
    Conditional(ConditionalPut),
}

/// A signed capability is single-use and never formatted for logs.
pub struct ConditionalPut(Box<RequestBuilder>);

#[derive(Debug, PartialEq, Eq)]
pub enum SessionPutResult {
    Committed,
    Conflict,
    Uncertain,
    Failed,
}

impl ConditionalPut {
    pub async fn put(self, file: tokio::fs::File) -> SessionPutResult {
        match self
            .0
            .body(file)
            .timeout(Duration::from_secs(15))
            .send()
            .await
        {
            Ok(response) if response.status() == StatusCode::OK => SessionPutResult::Committed,
            Ok(response) if response.status() == StatusCode::PRECONDITION_FAILED => {
                SessionPutResult::Conflict
            }
            Ok(response)
                if matches!(
                    response.status(),
                    StatusCode::REQUEST_TIMEOUT | StatusCode::GATEWAY_TIMEOUT
                ) =>
            {
                SessionPutResult::Uncertain
            }
            Ok(_) => SessionPutResult::Failed,
            Err(error) if error.is_timeout() => SessionPutResult::Uncertain,
            Err(error) if error.is_builder() || error.is_connect() => SessionPutResult::Failed,
            Err(_) => SessionPutResult::Uncertain,
        }
    }
}

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "camelCase")]
enum Grant {
    Exists,
    Upload { url: String, headers: SignedHeaders },
}

#[derive(Deserialize)]
#[serde(rename_all = "kebab-case")]
struct SignedHeaders {
    content_type: String,
    content_length: String,
    x_amz_checksum_sha256: String,
    x_amz_meta_source_run_id: String,
    if_none_match: Option<String>,
    if_match: Option<String>,
}

impl SessionBackupWriter {
    /// Does not require this cold victim to appear in the heartbeat inventory.
    pub async fn authorize(
        &self,
        thread_id: Uuid,
        profile: &str,
        producer: RunId,
        bytes: u64,
        sha256: &str,
    ) -> Option<SessionUpload> {
        let response = self
            .api
            .http
            .request_route(routes::runners::session_backups::ACCESS, &self.api.token)
            .json(&serde_json::json!({
                "action": "upload", "threadId": thread_id, "profile": profile,
                "sourceRunId": producer, "bytes": bytes, "sha256": sha256,
                "runnerId": self.identity.runner_id(),
                "heartbeatGeneration": self.identity.heartbeat_generation()
            }))
            .timeout(Duration::from_secs(2))
            .send("authorize session backup")
            .await
            .ok()?;
        if response.status() != StatusCode::OK {
            return None;
        }
        let Grant::Upload { url, headers } = response.json().await.ok()? else {
            return Some(SessionUpload::Exists);
        };
        let checksum = base64::engine::general_purpose::STANDARD.encode(hex::decode(sha256).ok()?);
        if headers.content_type != "application/zstd"
            || headers.content_length != bytes.to_string()
            || headers.x_amz_meta_source_run_id != producer.to_string()
            || headers.x_amz_checksum_sha256 != checksum
        {
            return None;
        }
        let put = self
            .object
            .put(url)
            .header("content-type", headers.content_type)
            .header("content-length", headers.content_length)
            .header("x-amz-checksum-sha256", checksum)
            .header("x-amz-meta-source-run-id", headers.x_amz_meta_source_run_id);
        let put = match (headers.if_none_match, headers.if_match) {
            (Some(tag), None) if tag == "*" => put.header("if-none-match", tag),
            (None, Some(tag)) if super::strong_session_etag(&tag) => put.header("if-match", tag),
            _ => return None,
        };
        Some(SessionUpload::Conditional(ConditionalPut(Box::new(put))))
    }
}
