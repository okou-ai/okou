//! Authorize one producer with the current collector's identity. Keep Runner
//! credentials, API retries and signed object requests on separate transports.

use std::time::Duration;

use api_contracts::generated::constants::runners::SESSION_BACKUP_OBSOLETE;
use base64::Engine;
use reqwest::{Client, RequestBuilder, StatusCode};
use serde::Deserialize;
use uuid::Uuid;

use super::{
    ApiClient, ApiErrorEnvelope, ProviderError, ProviderResult, RunId, RunnerProcessIdentity,
    SessionBackupReader, read_api_error, routes,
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
    Obsolete,
    Conditional(ConditionalPut),
}

/// Only bounded causes cross the transport boundary. Responses may contain signed URLs.
#[derive(Debug, PartialEq, Eq)]
pub enum SessionGrantError {
    Transport,
    Http(u16),
    InvalidGrant,
}

/// A signed capability is single-use and never formatted for logs.
pub struct ConditionalPut(Box<RequestBuilder>);

#[derive(Debug, PartialEq, Eq)]
pub enum SessionPutError {
    Transport,
    Http(u16),
    /// The object may already be committed. Only a fresh grant permits retry.
    Uncertain(Option<u16>),
}

impl ConditionalPut {
    pub async fn put(self, file: tokio::fs::File) -> Result<(), SessionPutError> {
        match self
            .0
            .body(file)
            .timeout(Duration::from_secs(15))
            .send()
            .await
        {
            Ok(response) if response.status() == StatusCode::OK => Ok(()),
            Ok(response)
                if matches!(
                    response.status(),
                    StatusCode::REQUEST_TIMEOUT | StatusCode::GATEWAY_TIMEOUT
                ) =>
            {
                Err(SessionPutError::Uncertain(Some(response.status().as_u16())))
            }
            Ok(response) => Err(SessionPutError::Http(response.status().as_u16())),
            Err(error) if error.is_timeout() => Err(SessionPutError::Uncertain(None)),
            Err(error) if error.is_builder() || error.is_connect() => {
                Err(SessionPutError::Transport)
            }
            Err(_) => Err(SessionPutError::Uncertain(None)),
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
    ) -> Result<SessionUpload, SessionGrantError> {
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
            .map_err(|_| SessionGrantError::Transport)?;
        let status = response.status();
        if status == StatusCode::NOT_FOUND {
            let (_, body) = read_api_error(response).await;
            if body.complete
                && serde_json::from_str::<ApiErrorEnvelope>(&body.text)
                    .is_ok_and(|reply| reply.error.code == SESSION_BACKUP_OBSOLETE)
            {
                return Ok(SessionUpload::Obsolete);
            }
            return Err(SessionGrantError::Http(status.as_u16()));
        }
        if status != StatusCode::OK {
            return Err(SessionGrantError::Http(status.as_u16()));
        }
        let Grant::Upload { url, headers } = response
            .json()
            .await
            .map_err(|_| SessionGrantError::InvalidGrant)?
        else {
            return Ok(SessionUpload::Exists);
        };
        let checksum = base64::engine::general_purpose::STANDARD
            .encode(hex::decode(sha256).map_err(|_| SessionGrantError::InvalidGrant)?);
        if headers.content_type != "application/zstd"
            || headers.content_length != bytes.to_string()
            || headers.x_amz_meta_source_run_id != producer.to_string()
            || headers.x_amz_checksum_sha256 != checksum
        {
            return Err(SessionGrantError::InvalidGrant);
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
            _ => return Err(SessionGrantError::InvalidGrant),
        };
        Ok(SessionUpload::Conditional(ConditionalPut(Box::new(put))))
    }
}
