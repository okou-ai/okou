//! HTTP client for webhook calls and presigned S3 uploads.

use crate::constants;
use crate::env;
use crate::error::AgentError;
use crate::urls;
use api_contracts::generated::constants::client::headers::{
    CLIENT_REQUEST_ID_HEADER, CLIENT_SESSION_ID_HEADER, CLIENT_TYPE_HEADER, CLIENT_VERSION_HEADER,
};
use api_contracts::generated::constants::client::types::CLIENT_TYPE_GUEST_AGENT;
use bytes::{Bytes, BytesMut};
use guest_contracts::diagnostics::{HttpAttemptFailureKind, HttpCompletedAttemptDiagnostic};
use guest_telemetry::log_warn;
use http_body::{Frame, SizeHint};
use pin_project_lite::pin_project;
use reqwest::header::CONTENT_TYPE;
use reqwest::{Client, RequestBuilder, Response, StatusCode};
use serde::Serialize;
use serde_json::Value;
use std::future::Future;
use std::path::Path;
use std::pin::Pin;
use std::sync::{Arc, Mutex, MutexGuard};
use std::task::{Context, Poll};
use std::time::Duration;
use tokio::io::{AsyncRead, ReadBuf};
use tokio::time::Instant;
use uuid::Uuid;

const LOG_TAG: &str = "sandbox:guest-agent";
const HTTP_TOO_MANY_REQUESTS: u16 = 429;
const DEFAULT_RETRY_DELAY: Duration = Duration::from_secs(1);
const SESSION_OUTPUT_REQUEST_TIMEOUT: Duration = Duration::from_secs(3);
const HTTP2_KEEP_ALIVE_INTERVAL: Duration = Duration::from_secs(30);
const HTTP2_KEEP_ALIVE_TIMEOUT: Duration = Duration::from_secs(10);
#[cfg(debug_assertions)]
const TEST_DISABLE_HTTP_RETRY_DELAY_ENV: &str = "OKOU_TEST_DISABLE_HTTP_RETRY_DELAY";
const GUEST_AGENT_CLIENT_VERSION: &str = env!("CARGO_PKG_VERSION");
const API_RESPONSE_BODY_TOO_LARGE_DIAGNOSTIC: &str =
    "API response body exceeds the configured limit";
const API_ERROR_RESPONSE_BODY_TOO_LARGE_DIAGNOSTIC: &str =
    "API error response body exceeds the configured limit";

enum ResponseBodyCollectionError {
    TooLarge,
    Transport(reqwest::Error),
}

/// Content-safe facts published before one observed request is awaited.
#[derive(Debug, Clone)]
pub(crate) struct HttpAttemptStarted {
    pub attempt: u32,
    pub client_request_id: String,
    pub started_at: Instant,
}

/// Content-safe facts published after one observed request completes.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct HttpAttemptFinished {
    pub attempt: u32,
    pub client_request_id: String,
    pub elapsed_ms: u64,
    pub outcome: HttpAttemptOutcome,
}

impl HttpAttemptFinished {
    /// Retain completed failure facts without recording successful attempts.
    pub(crate) fn into_failure_diagnostic(self) -> Option<HttpCompletedAttemptDiagnostic> {
        let HttpAttemptOutcome::Failure {
            kind,
            http_status,
            timeout_observed,
            connect_observed,
        } = self.outcome
        else {
            return None;
        };

        Some(HttpCompletedAttemptDiagnostic {
            attempt: self.attempt,
            client_request_id: self.client_request_id,
            elapsed_ms: self.elapsed_ms,
            failure_kind: kind,
            http_status,
            timeout_observed,
            connect_observed,
        })
    }
}

/// Transport outcome for an observed request.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum HttpAttemptOutcome {
    Success,
    Failure {
        kind: HttpAttemptFailureKind,
        http_status: Option<u16>,
        timeout_observed: Option<bool>,
        connect_observed: Option<bool>,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum RetryableFailure {
    HttpStatus(u16),
    Timeout { connect_observed: bool },
    Connect,
    Transport,
}

impl RetryableFailure {
    fn from_status(status: reqwest::StatusCode) -> Self {
        Self::HttpStatus(status.as_u16())
    }

    fn from_transport(error: &reqwest::Error) -> Self {
        let timeout_observed = error.is_timeout();
        let connect_observed = error.is_connect();
        if timeout_observed {
            Self::Timeout { connect_observed }
        } else if connect_observed {
            Self::Connect
        } else {
            Self::Transport
        }
    }

    fn attempt_outcome(self) -> HttpAttemptOutcome {
        match self {
            Self::HttpStatus(status) => HttpAttemptOutcome::Failure {
                kind: HttpAttemptFailureKind::HttpStatus,
                http_status: Some(status),
                timeout_observed: None,
                connect_observed: None,
            },
            Self::Timeout { connect_observed } => HttpAttemptOutcome::Failure {
                kind: HttpAttemptFailureKind::Timeout,
                http_status: None,
                timeout_observed: Some(true),
                connect_observed: Some(connect_observed),
            },
            Self::Connect => HttpAttemptOutcome::Failure {
                kind: HttpAttemptFailureKind::Connect,
                http_status: None,
                timeout_observed: Some(false),
                connect_observed: Some(true),
            },
            Self::Transport => HttpAttemptOutcome::Failure {
                kind: HttpAttemptFailureKind::Transport,
                http_status: None,
                timeout_observed: Some(false),
                connect_observed: Some(false),
            },
        }
    }
}

/// Synchronous observer for selected control and event request paths.
pub(crate) trait HttpAttemptObserver: Send + Sync {
    fn attempt_started(&self, attempt: HttpAttemptStarted) -> Result<(), AgentError>;
    fn attempt_finished(&self, attempt: HttpAttemptFinished) -> Result<(), AgentError>;

    /// Let the request owner retire stale work before another attempt starts.
    fn before_retry(&self) -> Result<(), AgentError> {
        Ok(())
    }
}

fn format_reqwest_error(error: reqwest::Error) -> String {
    error.without_url().to_string()
}

fn is_pool_retirement_status(status: StatusCode) -> bool {
    matches!(
        status,
        StatusCode::BAD_GATEWAY | StatusCode::GATEWAY_TIMEOUT
    )
}

fn build_reqwest_client(
    connect_timeout: Duration,
    #[cfg(test)] extra_root_certs: &[reqwest::Certificate],
) -> Result<Client, AgentError> {
    let builder = Client::builder()
        .connect_timeout(connect_timeout)
        .timeout(Duration::from_secs(constants::HTTP_TIMEOUT_SECS))
        .http2_keep_alive_interval(HTTP2_KEEP_ALIVE_INTERVAL)
        .http2_keep_alive_timeout(HTTP2_KEEP_ALIVE_TIMEOUT)
        .http2_keep_alive_while_idle(true);
    #[cfg(test)]
    let builder = extra_root_certs
        .iter()
        .fold(builder, |b, cert| b.add_root_certificate(cert.clone()));
    builder
        .build()
        .map_err(|e| AgentError::Http(format!("failed to build guest-agent HTTP client: {e}")))
}

/// Replace failed HTTP client pools without cancelling active requests.
struct ClientPool {
    current: Mutex<Arc<Client>>,
    connect_timeout: Duration,
    #[cfg(test)]
    extra_root_certs: Vec<reqwest::Certificate>,
}

impl ClientPool {
    fn new(
        connect_timeout: Duration,
        #[cfg(test)] extra_root_certs: Vec<reqwest::Certificate>,
    ) -> Result<Self, AgentError> {
        let initial = build_reqwest_client(
            connect_timeout,
            #[cfg(test)]
            &extra_root_certs,
        )?;
        Ok(Self {
            current: Mutex::new(Arc::new(initial)),
            connect_timeout,
            #[cfg(test)]
            extra_root_certs,
        })
    }

    fn lock(&self) -> MutexGuard<'_, Arc<Client>> {
        self.current
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    fn current(&self) -> Arc<Client> {
        Arc::clone(&self.lock())
    }

    fn retire(&self, failed: &Arc<Client>) {
        if !Arc::ptr_eq(&self.current(), failed) {
            return;
        }
        // Build replacement outside the pool lock so concurrent requests never
        // stall on TLS/proxy setup and late failures never overwrite a newer pool.
        let replacement = match build_reqwest_client(
            self.connect_timeout,
            #[cfg(test)]
            &self.extra_root_certs,
        ) {
            Ok(client) => Arc::new(client),
            Err(error) => {
                log_warn!(
                    LOG_TAG,
                    "HTTP client pool replacement failed; retaining current pool: {error}",
                );
                return;
            }
        };
        let mut current = self.lock();
        if Arc::ptr_eq(&current, failed) {
            *current = replacement;
        }
        // Active requests retain their own Arc<Client> clones until finished.
    }
}

/// Shared guest-agent HTTP client.
///
/// API-enabled runs build this during initialization and pass cheap clones to
/// background tasks. That keeps webhook/S3 timeout configuration consistent
/// across all HTTP calls and makes client-construction failures explicit at
/// startup. Local/test runs without `OKOU_API_TOKEN` use a disabled client so
/// they do not fail on HTTP stack setup they will never use.
#[derive(Clone)]
pub struct HttpClient {
    inner: Option<Arc<ClientPool>>,
    retry_delay: Duration,
    api: Option<Arc<ApiHttpConfig>>,
}

struct ApiHttpConfig {
    base_url: String,
    urls: ApiUrls,
    token: String,
    client_session_id: String,
}

#[derive(Clone)]
struct ApiUrls {
    events: String,
    session_output: String,
    complete: String,
    heartbeat: String,
    telemetry: String,
    storage_prepare: String,
    storage_commit: String,
}

impl HttpClient {
    /// Build an HTTP transport client without API webhook configuration.
    ///
    /// This constructor always initializes the underlying `reqwest` client and
    /// does not check `OKOU_API_TOKEN`. It can send presigned uploads, but
    /// webhook JSON posts require API config from [`Self::with_api_config`],
    /// or [`Self::for_config`].
    /// Production guest-agent initialization should use [`Self::for_config`]
    /// so API settings come from the captured runtime config.
    pub fn new() -> Result<Self, AgentError> {
        Self::with_retry_delay(DEFAULT_RETRY_DELAY)
    }

    /// Build an enabled client with a custom retry delay.
    ///
    /// Integration tests use this to cover real retry behavior without paying
    /// production backoff time. This constructor does not enable API webhook
    /// auth by itself; use [`Self::with_api_config`] for explicit API tests or
    /// [`Self::for_config`] for production guest-agent initialization.
    #[doc(hidden)]
    pub fn with_retry_delay(retry_delay: Duration) -> Result<Self, AgentError> {
        Self::build(
            None,
            retry_delay,
            Duration::from_secs(constants::HTTP_CONNECT_TIMEOUT_SECS),
        )
    }

    #[doc(hidden)]
    pub fn with_api_config(
        base_url: impl Into<String>,
        token: impl Into<String>,
        client_session_id: impl Into<String>,
        retry_delay: Duration,
    ) -> Result<Self, AgentError> {
        Self::with_api_config_and_connect_timeout(
            base_url,
            token,
            client_session_id,
            retry_delay,
            Duration::from_secs(constants::HTTP_CONNECT_TIMEOUT_SECS),
        )
    }

    /// Build an API-configured client with a custom connection timeout.
    ///
    /// Integration tests use this to exercise stalled connection setup without
    /// advancing the runtime's global clock.
    #[doc(hidden)]
    pub fn with_api_config_and_connect_timeout(
        base_url: impl Into<String>,
        token: impl Into<String>,
        client_session_id: impl Into<String>,
        retry_delay: Duration,
        connect_timeout: Duration,
    ) -> Result<Self, AgentError> {
        Self::build(
            Some(ApiHttpConfig::new(
                base_url.into(),
                token.into(),
                client_session_id.into(),
            )?),
            retry_delay,
            connect_timeout,
        )
    }

    fn build(
        api: Option<ApiHttpConfig>,
        retry_delay: Duration,
        connect_timeout: Duration,
    ) -> Result<Self, AgentError> {
        let pool = ClientPool::new(
            connect_timeout,
            #[cfg(test)]
            Vec::new(),
        )?;

        Ok(Self {
            inner: Some(Arc::new(pool)),
            retry_delay,
            api: api.map(Arc::new),
        })
    }

    #[cfg(test)]
    fn with_api_config_and_root_cert(
        base_url: impl Into<String>,
        token: impl Into<String>,
        client_session_id: impl Into<String>,
        retry_delay: Duration,
        root_cert: reqwest::Certificate,
    ) -> Result<Self, AgentError> {
        let pool = ClientPool::new(
            Duration::from_secs(constants::HTTP_CONNECT_TIMEOUT_SECS),
            vec![root_cert],
        )?;
        Ok(Self {
            inner: Some(Arc::new(pool)),
            retry_delay,
            api: Some(Arc::new(ApiHttpConfig::new(
                base_url.into(),
                token.into(),
                client_session_id.into(),
            )?)),
        })
    }

    /// Build the HTTP client from an owned guest-agent config.
    pub fn for_config(config: &env::GuestConfig) -> Result<Self, AgentError> {
        let Some(api) =
            Self::api_config_from_values(&config.api_url, &config.api_token, &config.run_id)?
        else {
            return Ok(Self {
                inner: None,
                retry_delay: DEFAULT_RETRY_DELAY,
                api: None,
            });
        };
        let retry_delay = {
            #[cfg(debug_assertions)]
            {
                if std::env::var_os(TEST_DISABLE_HTTP_RETRY_DELAY_ENV).is_some() {
                    Duration::ZERO
                } else {
                    DEFAULT_RETRY_DELAY
                }
            }
            #[cfg(not(debug_assertions))]
            {
                DEFAULT_RETRY_DELAY
            }
        };
        Self::build(
            Some(api),
            retry_delay,
            Duration::from_secs(constants::HTTP_CONNECT_TIMEOUT_SECS),
        )
    }

    /// Returns whether backend API/webhook configuration is present.
    ///
    /// This reports API capability, not generic HTTP transport availability.
    /// [`Self::new`] returns `false` here while still providing a transport for
    /// presigned uploads. [`Self::for_config`] also returns `false` when its API
    /// token is empty, but that API-disabled client has no transport. Presigned
    /// uploads require only the transport, while backend API operations require
    /// API configuration.
    pub fn has_api(&self) -> bool {
        self.api.is_some()
    }

    pub(crate) fn retry_delay(&self) -> Duration {
        self.retry_delay
    }

    fn pool(&self) -> Result<&Arc<ClientPool>, AgentError> {
        self.inner.as_ref().ok_or_else(|| {
            AgentError::Http(
                "guest-agent HTTP client is disabled because OKOU_API_TOKEN is unset".into(),
            )
        })
    }

    fn api_config(&self) -> Result<&ApiHttpConfig, AgentError> {
        self.api
            .as_ref()
            .map(Arc::as_ref)
            .ok_or_else(|| {
                AgentError::Http(
                    "guest-agent API HTTP config is disabled; build the client with API config to send webhooks".into(),
                )
            })
    }

    fn api_config_from_values(
        base_url: &str,
        token: &str,
        client_session_id: &str,
    ) -> Result<Option<ApiHttpConfig>, AgentError> {
        if token.is_empty() {
            return Ok(None);
        }

        Ok(Some(ApiHttpConfig::new(
            base_url.to_string(),
            token.to_string(),
            client_session_id.to_string(),
        )?))
    }

    pub(crate) fn events_url(&self) -> Result<&str, AgentError> {
        Ok(&self.api_config()?.urls.events)
    }

    fn session_output_url(&self) -> Result<&str, AgentError> {
        Ok(&self.api_config()?.urls.session_output)
    }

    pub(crate) fn complete_url(&self) -> Result<&str, AgentError> {
        Ok(&self.api_config()?.urls.complete)
    }

    pub(crate) fn activity_url(&self) -> Result<String, AgentError> {
        Ok(urls::activity_url(&self.api_config()?.base_url))
    }

    pub(crate) fn heartbeat_url(&self) -> Result<&str, AgentError> {
        Ok(&self.api_config()?.urls.heartbeat)
    }

    pub(crate) fn integration_heartbeat_url(
        &self,
        channel_type: api_contracts::generated::types::runners::runs::IntegrationHeartbeatConfigType,
    ) -> Result<String, AgentError> {
        let segment = match channel_type {
            api_contracts::generated::types::runners::runs::IntegrationHeartbeatConfigType::Telegram => "telegram",
            api_contracts::generated::types::runners::runs::IntegrationHeartbeatConfigType::Agentphone => "agentphone",
            api_contracts::generated::types::runners::runs::IntegrationHeartbeatConfigType::Wechat => "wechat",
            api_contracts::generated::types::runners::runs::IntegrationHeartbeatConfigType::Discord => "discord",
        };
        Ok(urls::integration_heartbeat_url(
            &self.api_config()?.base_url,
            segment,
        ))
    }

    pub(crate) fn telemetry_url(&self) -> Result<&str, AgentError> {
        Ok(&self.api_config()?.urls.telemetry)
    }

    pub(crate) fn storage_prepare_url(&self) -> Result<&str, AgentError> {
        Ok(&self.api_config()?.urls.storage_prepare)
    }

    pub(crate) fn storage_commit_url(&self) -> Result<&str, AgentError> {
        Ok(&self.api_config()?.urls.storage_commit)
    }

    fn steered_input_url(&self, run_id: &str, event_id: &str) -> Result<String, AgentError> {
        Ok(urls::steered_input_url(
            &self.api_config()?.base_url,
            run_id,
            event_id,
        ))
    }
}

impl ApiHttpConfig {
    fn new(base_url: String, token: String, client_session_id: String) -> Result<Self, AgentError> {
        if base_url.is_empty() {
            return Err(AgentError::Http(
                "OKOU_API_BACKEND_URL is required when OKOU_API_TOKEN is set".into(),
            ));
        }
        if token.is_empty() {
            return Err(AgentError::Http(
                "OKOU_API_TOKEN is required for enabled API HTTP config".into(),
            ));
        }
        reqwest::header::HeaderValue::from_str(&client_session_id)
            .map_err(|e| AgentError::Http(format!("invalid client session id: {e}")))?;
        Ok(Self {
            base_url: base_url.clone(),
            urls: ApiUrls::new(&base_url),
            token,
            client_session_id,
        })
    }
}

impl ApiUrls {
    fn new(base_url: &str) -> Self {
        Self {
            events: urls::events_url(base_url),
            session_output: urls::session_output_url(base_url),
            complete: urls::complete_url(base_url),
            heartbeat: urls::heartbeat_url(base_url),
            telemetry: urls::telemetry_url(base_url),
            storage_prepare: urls::storage_prepare_url(base_url),
            storage_commit: urls::storage_commit_url(base_url),
        }
    }
}

struct RetryRequest {
    active_client: Arc<Client>,
    builder: RequestBuilder,
    client_request_id: Option<String>,
}

impl RetryRequest {
    fn observed(
        active_client: Arc<Client>,
        builder: RequestBuilder,
        client_request_id: String,
    ) -> Self {
        Self {
            active_client,
            builder,
            client_request_id: Some(client_request_id),
        }
    }
}

struct RetryPolicy<'a> {
    label: &'a str,
    max_attempts: u32,
    retry_delay: Duration,
}

async fn send_with_retry<
    BuildRequest,
    BuildRequestFuture,
    BuildClientError,
    ClientErrorFuture,
    BuildFinalError,
>(
    policy: RetryPolicy<'_>,
    pool: &ClientPool,
    build_final_error: BuildFinalError,
    mut build_request: BuildRequest,
    mut build_client_error: BuildClientError,
    observer: Option<&dyn HttpAttemptObserver>,
) -> Result<(Response, Arc<Client>), AgentError>
where
    BuildRequest: FnMut() -> BuildRequestFuture,
    BuildRequestFuture: Future<Output = Result<RetryRequest, AgentError>>,
    BuildClientError: FnMut(Response, u32, u32) -> ClientErrorFuture,
    ClientErrorFuture: Future<Output = AgentError>,
    BuildFinalError: FnOnce(Option<RetryableFailure>) -> AgentError,
{
    let RetryPolicy {
        label,
        max_attempts,
        retry_delay,
    } = policy;
    let mut last_retryable_failure = None;
    for attempt in 1..=max_attempts {
        if attempt > 1
            && let Some(observer) = observer
        {
            observer.before_retry()?;
        }
        let request = build_request().await?;
        let active_client = request.active_client;
        let active_attempt =
            request
                .client_request_id
                .map(|client_request_id| HttpAttemptStarted {
                    attempt,
                    client_request_id,
                    started_at: Instant::now(),
                });
        if let Some(observer) = observer {
            let started = active_attempt.as_ref().ok_or_else(|| {
                AgentError::Execution(
                    "observed HTTP request omitted its client request ID".to_string(),
                )
            })?;
            observer.attempt_started(started.clone())?;
        }
        match request.builder.send().await {
            Ok(resp) if resp.status().is_success() => {
                observe_attempt_finished(observer, active_attempt, HttpAttemptOutcome::Success)?;
                return Ok((resp, active_client));
            }
            Ok(resp) => {
                let status = resp.status();
                let failure = RetryableFailure::from_status(status);
                let observed =
                    observe_attempt_finished(observer, active_attempt, failure.attempt_outcome());
                if is_pool_retirement_status(status) {
                    pool.retire(&active_client);
                }
                observed?;
                // 4xx errors are deterministic except for rate limits.
                if status.is_client_error() && status.as_u16() != HTTP_TOO_MANY_REQUESTS {
                    return Err(build_client_error(resp, attempt, max_attempts).await);
                }
                last_retryable_failure = Some(failure);
                log_warn!(
                    LOG_TAG,
                    "HTTP {label} failed (attempt {attempt}/{max_attempts}): HTTP {status}",
                );
            }
            Err(error) => {
                let failure = RetryableFailure::from_transport(&error);
                let observed =
                    observe_attempt_finished(observer, active_attempt, failure.attempt_outcome());
                pool.retire(&active_client);
                observed?;
                last_retryable_failure = Some(failure);
                let error = format_reqwest_error(error);
                log_warn!(
                    LOG_TAG,
                    "HTTP {label} failed (attempt {attempt}/{max_attempts}): {error}"
                );
            }
        }

        if attempt < max_attempts && !retry_delay.is_zero() {
            tokio::time::sleep(retry_delay).await;
        }
    }

    Err(build_final_error(last_retryable_failure))
}

fn observe_attempt_finished(
    observer: Option<&dyn HttpAttemptObserver>,
    started: Option<HttpAttemptStarted>,
    outcome: HttpAttemptOutcome,
) -> Result<(), AgentError> {
    let Some(observer) = observer else {
        return Ok(());
    };
    let started = started.ok_or_else(|| {
        AgentError::Execution("observed HTTP attempt lost its request context".to_string())
    })?;
    observer.attempt_finished(HttpAttemptFinished {
        attempt: started.attempt,
        client_request_id: started.client_request_id,
        elapsed_ms: u64::try_from(started.started_at.elapsed().as_millis()).unwrap_or(u64::MAX),
        outcome,
    })
}

async fn collect_response_body(
    mut response: Response,
    max_bytes: usize,
) -> Result<Bytes, ResponseBodyCollectionError> {
    let capacity = match response.content_length() {
        Some(length) if length > max_bytes as u64 => {
            return Err(ResponseBodyCollectionError::TooLarge);
        }
        Some(length) => {
            usize::try_from(length).map_err(|_| ResponseBodyCollectionError::TooLarge)?
        }
        None => 0,
    };
    let mut body = BytesMut::with_capacity(capacity);

    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(ResponseBodyCollectionError::Transport)?
    {
        let length = body
            .len()
            .checked_add(chunk.len())
            .ok_or(ResponseBodyCollectionError::TooLarge)?;
        if length > max_bytes {
            return Err(ResponseBodyCollectionError::TooLarge);
        }
        body.extend_from_slice(&chunk);
    }

    Ok(body.freeze())
}

async fn collect_api_success_json(
    pool: &ClientPool,
    active_client: &Arc<Client>,
    response: Response,
) -> Result<Option<Value>, AgentError> {
    let body = collect_response_body(response, constants::API_SUCCESS_RESPONSE_BODY_MAX_BYTES)
        .await
        .map_err(|error| match error {
            ResponseBodyCollectionError::TooLarge => {
                AgentError::Http(API_RESPONSE_BODY_TOO_LARGE_DIAGNOSTIC.to_string())
            }
            ResponseBodyCollectionError::Transport(error) => {
                pool.retire(active_client);
                AgentError::Http(format_reqwest_error(error))
            }
        })?;
    if body.is_empty() {
        return Ok(None);
    }
    let value =
        serde_json::from_slice(&body).map_err(|error| AgentError::Http(error.to_string()))?;
    Ok(Some(value))
}

impl HttpClient {
    /// POST JSON to a webhook endpoint with Bearer auth and retry.
    ///
    /// `max_attempts` is the total request budget, including the initial request.
    /// Returns the parsed JSON response on success, or `None` if the response body
    /// is empty. Returns `Err` immediately on non-retriable 4xx errors (except 429),
    /// or after the attempt budget is exhausted for 5xx / 429 / network errors.
    pub async fn post_json(
        &self,
        url: &str,
        body: &impl Serialize,
        max_attempts: u32,
    ) -> Result<Option<Value>, AgentError> {
        let body = Bytes::from(serde_json::to_vec(body)?);
        self.post_json_bytes(url, body, max_attempts).await
    }

    pub(crate) async fn post_json_observed(
        &self,
        url: &str,
        body: &impl Serialize,
        max_attempts: u32,
        observer: &dyn HttpAttemptObserver,
    ) -> Result<Option<Value>, AgentError> {
        let pool = self.pool()?;
        let body = Bytes::from(serde_json::to_vec(body)?);
        let (resp, active_client) = self
            .post_json_response(url, body, max_attempts, Some(observer), None)
            .await?;
        collect_api_success_json(pool, &active_client, resp).await
    }

    pub(crate) async fn post_json_bytes(
        &self,
        url: &str,
        body: Bytes,
        max_attempts: u32,
    ) -> Result<Option<Value>, AgentError> {
        self.post_json_bytes_with_timeout(url, body, max_attempts, None)
            .await
    }

    /// Send one best-effort ordinary telemetry request under its dedicated
    /// ingest-derived budget, including connection and response-body reads.
    pub(crate) async fn post_telemetry(
        &self,
        body: &impl Serialize,
    ) -> Result<Option<Value>, AgentError> {
        self.post_json_bytes_with_timeout(
            self.telemetry_url()?,
            Bytes::from(serde_json::to_vec(body)?),
            1,
            Some(Duration::from_millis(
                api_contracts::generated::constants::runners::AGENT_TELEMETRY_HTTP_TIMEOUT_MS,
            )),
        )
        .await
    }

    async fn post_json_bytes_with_timeout(
        &self,
        url: &str,
        body: Bytes,
        max_attempts: u32,
        request_timeout: Option<Duration>,
    ) -> Result<Option<Value>, AgentError> {
        let pool = self.pool()?;
        let (resp, active_client) = self
            .post_json_response(url, body, max_attempts, None, request_timeout)
            .await?;

        collect_api_success_json(pool, &active_client, resp).await
    }

    pub(crate) async fn post_event_bytes(
        &self,
        url: &str,
        body: Bytes,
        max_attempts: u32,
        observer: Option<&dyn HttpAttemptObserver>,
    ) -> Result<(), AgentError> {
        self.post_json_response(url, body, max_attempts, observer, None)
            .await?;
        Ok(())
    }

    /// Publish one best-effort session-output delta exactly once.
    ///
    /// A timeout can race with successful server publication, so this path must
    /// never retry. The caller stops previewing the affected text block and
    /// leaves reconciliation to the durable event path.
    pub(crate) async fn post_session_output(
        &self,
        body: &impl Serialize,
    ) -> Result<(), AgentError> {
        let url = self.session_output_url()?;
        let body = Bytes::from(serde_json::to_vec(body)?);
        self.post_json_response(url, body, 1, None, Some(SESSION_OUTPUT_REQUEST_TIMEOUT))
            .await?;
        Ok(())
    }

    /// Connector discovery is best effort and cannot delay or fail a Run.
    pub(crate) async fn connector_whisper(self) -> Option<String> {
        self.fetch_connector_whisper().await.ok().flatten()
    }

    /// One bounded request to the Okou API. Only the API contacts the selector.
    async fn fetch_connector_whisper(&self) -> Result<Option<String>, AgentError> {
        let url = urls::connector_whisper_url(&self.api_config()?.base_url);
        let response = self
            .post_json_bytes_with_timeout(
                &url,
                Bytes::from_static(b"{}"),
                1,
                Some(Duration::from_secs(7)),
            )
            .await?;
        Ok(response
            .as_ref()
            .and_then(|body| body.get("prompt")?.as_str())
            .map(str::trim)
            .filter(|text| !text.is_empty() && text.len() <= 1024)
            .map(str::to_owned))
    }

    /// Declare one backend-accepted active input steered into the run.
    ///
    /// The API operation is idempotent for this run. The steered declaration
    /// worker owns the single attempt; a `409` is returned as
    /// [`AgentError::HttpStatus`] for the caller to treat as final.
    pub async fn post_steered_input(&self, run_id: &str, event_id: &str) -> Result<(), AgentError> {
        let url = self.steered_input_url(run_id, event_id)?;
        self.post_json_response(
            &url,
            Bytes::from_static(b"{}"),
            1,
            None,
            Some(Duration::from_secs(
                constants::ACTIVE_INPUT_STEERED_TIMEOUT_SECS,
            )),
        )
        .await?;
        Ok(())
    }

    async fn post_json_response(
        &self,
        url: &str,
        body: Bytes,
        max_attempts: u32,
        observer: Option<&dyn HttpAttemptObserver>,
        request_timeout: Option<Duration>,
    ) -> Result<(Response, Arc<Client>), AgentError> {
        let pool = self.pool()?;
        let api = self.api_config()?;
        send_with_retry(
            RetryPolicy {
                label: "POST",
                max_attempts,
                retry_delay: self.retry_delay,
            },
            pool,
            {
                let final_error = format!("POST failed after {max_attempts} attempts to {url}");
                move |_| AgentError::Http(final_error)
            },
            || {
                let active_client = pool.current();
                let request_id = Uuid::new_v4().to_string();
                let mut req = active_client
                    .post(url)
                    .header("Authorization", format!("Bearer {}", api.token))
                    .header(CONTENT_TYPE, "application/json")
                    .body(body.clone());

                if let Some(request_timeout) = request_timeout {
                    req = req.timeout(request_timeout);
                }

                req = req
                    .header(CLIENT_VERSION_HEADER, GUEST_AGENT_CLIENT_VERSION)
                    .header(CLIENT_TYPE_HEADER, CLIENT_TYPE_GUEST_AGENT)
                    .header(CLIENT_SESSION_ID_HEADER, api.client_session_id.as_str())
                    .header(CLIENT_REQUEST_ID_HEADER, &request_id);

                std::future::ready(Ok(RetryRequest::observed(active_client, req, request_id)))
            },
            |resp, attempt, max_attempts| {
                let url = url.to_owned();
                async move {
                    let status = resp.status();
                    let error_msg = match collect_response_body(
                        resp,
                        constants::API_ERROR_RESPONSE_BODY_MAX_BYTES,
                    )
                    .await
                    {
                        Ok(body) => serde_json::from_slice::<Value>(&body).ok().and_then(|value| {
                            value
                                .get("error")?
                                .get("message")?
                                .as_str()
                                .map(String::from)
                        }),
                        Err(ResponseBodyCollectionError::TooLarge) => {
                            log_warn!(
                                LOG_TAG,
                                "HTTP POST failed: HTTP {status} — {API_ERROR_RESPONSE_BODY_TOO_LARGE_DIAGNOSTIC}",
                            );
                            return AgentError::HttpStatus {
                                status: status.as_u16(),
                                message: format!(
                                    "HTTP {status}: {API_ERROR_RESPONSE_BODY_TOO_LARGE_DIAGNOSTIC}"
                                ),
                            };
                        }
                        Err(ResponseBodyCollectionError::Transport(_)) => None,
                    };

                    match error_msg {
                        Some(msg) => {
                            log_warn!(LOG_TAG, "HTTP POST failed: HTTP {status} — {msg}",);
                            AgentError::HttpStatus {
                                status: status.as_u16(),
                                message: format!("POST {url}: {msg}"),
                            }
                        }
                        None => {
                            log_warn!(
                                LOG_TAG,
                                "HTTP POST failed (attempt {attempt}/{max_attempts}): HTTP {status}",
                            );
                            AgentError::HttpStatus {
                                status: status.as_u16(),
                                message: format!("POST {url}: HTTP {status}"),
                            }
                        }
                    }
                }
            },
            observer,
        )
        .await
    }

    /// PUT raw bytes to a presigned S3 URL.
    ///
    /// No auth headers — the URL itself carries the authorization.
    /// Uses a per-request timeout override for longer uploads.
    pub async fn put_presigned(
        &self,
        url: &str,
        data: Bytes,
        content_type: &str,
    ) -> Result<(), AgentError> {
        let pool = self.pool()?;
        let status = Self::send_presigned_put(pool, url, data.into(), content_type).await?;
        Self::check_presigned_put_status(status)
    }

    async fn send_presigned_put(
        pool: &ClientPool,
        url: &str,
        body: reqwest::Body,
        content_type: &str,
    ) -> Result<reqwest::StatusCode, AgentError> {
        let active_client = pool.current();
        let response = active_client
            .put(url)
            .timeout(Duration::from_secs(constants::HTTP_UPLOAD_TIMEOUT_SECS))
            .header("Content-Type", content_type)
            .body(body)
            .send()
            .await
            .map_err(|error| {
                pool.retire(&active_client);
                AgentError::Http(format!("PUT presigned: {}", format_reqwest_error(error)))
            })?;
        let status = response.status();
        if is_pool_retirement_status(status) {
            pool.retire(&active_client);
        }
        Ok(status)
    }

    fn check_presigned_put_status(status: reqwest::StatusCode) -> Result<(), AgentError> {
        if !status.is_success() {
            return Err(AgentError::Http(format!("PUT presigned: HTTP {status}")));
        }
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// Streaming file upload
// ---------------------------------------------------------------------------

/// Chunk size for streaming file reads (256 KB).
const STREAM_CHUNK_SIZE: usize = 256 * 1024;

fn next_chunk_size(remaining: u64) -> usize {
    usize::try_from(remaining)
        .unwrap_or(usize::MAX)
        .min(STREAM_CHUNK_SIZE)
}

pin_project! {
    /// HTTP body backed by an async file reader with a known size.
    ///
    /// Reports the remaining byte count via [`size_hint`](http_body::Body::size_hint),
    /// which lets hyper set `Content-Length` automatically — no chunked encoding,
    /// no manual header.
    struct SizedBody {
        #[pin]
        reader: tokio::fs::File,
        remaining: u64,
        buffer: BytesMut,
    }
}

impl SizedBody {
    fn new(reader: tokio::fs::File, remaining: u64) -> Self {
        Self {
            reader,
            remaining,
            buffer: BytesMut::with_capacity(next_chunk_size(remaining)),
        }
    }
}

impl http_body::Body for SizedBody {
    type Data = Bytes;
    type Error = std::io::Error;

    fn poll_frame(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<Result<Frame<Self::Data>, Self::Error>>> {
        let this = self.project();
        if *this.remaining == 0 {
            return Poll::Ready(None);
        }

        let buffer_len = this.buffer.len();
        let to_read = next_chunk_size(*this.remaining);
        let spare_capacity = this.buffer.capacity() - buffer_len;
        if spare_capacity < to_read {
            // `reserve` takes additional space relative to length, not capacity.
            this.buffer.reserve(to_read);
        }

        let Some(spare) = this.buffer.spare_capacity_mut().get_mut(..to_read) else {
            return Poll::Ready(Some(Err(std::io::Error::other(
                "failed to reserve streaming upload buffer",
            ))));
        };
        let mut read_buf = ReadBuf::uninit(spare);
        match this.reader.poll_read(cx, &mut read_buf) {
            Poll::Ready(Ok(())) => {
                let n = read_buf.filled().len();
                if n == 0 {
                    let missing = *this.remaining;
                    *this.remaining = 0;
                    return Poll::Ready(Some(Err(std::io::Error::new(
                        std::io::ErrorKind::UnexpectedEof,
                        format!("streaming upload source ended {missing} bytes early"),
                    ))));
                }
                // SAFETY: `poll_read` initialized exactly `n` bytes in the spare
                // capacity exposed to `ReadBuf` above.
                unsafe {
                    this.buffer.set_len(buffer_len + n);
                }
                let frame_data = this.buffer.split_to(n).freeze();
                debug_assert!((n as u64) <= *this.remaining);
                *this.remaining -= n as u64;
                Poll::Ready(Some(Ok(Frame::data(frame_data))))
            }
            Poll::Ready(Err(e)) => Poll::Ready(Some(Err(e))),
            Poll::Pending => Poll::Pending,
        }
    }

    fn is_end_stream(&self) -> bool {
        self.remaining == 0
    }

    fn size_hint(&self) -> SizeHint {
        SizeHint::with_exact(self.remaining)
    }
}

impl HttpClient {
    /// Download immutable storage bytes without API authorization or bypass headers.
    pub(crate) async fn get_presigned_file(
        &self,
        url: &str,
        path: &Path,
        max_bytes: u64,
    ) -> Result<(), AgentError> {
        use tokio::io::AsyncWriteExt;

        let pool = self.pool()?;
        let active_client = pool.current();
        let mut response = active_client
            .get(url)
            .timeout(Duration::from_secs(constants::HTTP_UPLOAD_TIMEOUT_SECS))
            .send()
            .await
            .map_err(|error| {
                pool.retire(&active_client);
                AgentError::Http(format_reqwest_error(error))
            })?;
        if !response.status().is_success() {
            if is_pool_retirement_status(response.status()) {
                pool.retire(&active_client);
            }
            return Err(AgentError::Http(format!(
                "GET presigned: HTTP {}",
                response.status()
            )));
        }
        if response
            .content_length()
            .is_some_and(|size| size > max_bytes)
        {
            return Err(AgentError::Http(
                "Memory download exceeds the size limit".into(),
            ));
        }
        let mut file = tokio::fs::File::create(path).await?;
        let mut received = 0_u64;
        while let Some(chunk) = response.chunk().await.map_err(|error| {
            pool.retire(&active_client);
            AgentError::Http(format_reqwest_error(error))
        })? {
            received = received.saturating_add(chunk.len() as u64);
            if received > max_bytes {
                return Err(AgentError::Http(
                    "Memory download exceeds the size limit".into(),
                ));
            }
            file.write_all(&chunk).await?;
        }
        file.flush().await?;
        Ok(())
    }

    /// PUT a file to a presigned S3 URL by streaming from disk.
    ///
    /// Unlike [`Self::put_presigned`], this avoids loading the entire file into
    /// memory. A `SizedBody` streams bounded chunks and reports the file size via
    /// `size_hint`, so hyper sets `Content-Length` automatically.
    pub async fn put_presigned_file(
        &self,
        url: &str,
        path: &Path,
        content_type: &str,
    ) -> Result<(), AgentError> {
        let status = self.send_presigned_file(url, path, content_type).await?;
        Self::check_presigned_put_status(status)
    }

    /// Upload a generated snapshot archive, with one retry on HTTP 503.
    pub(crate) async fn put_presigned_archive(
        &self,
        url: &str,
        path: &Path,
    ) -> Result<(), AgentError> {
        self.put_presigned_snapshot_file(
            url,
            path,
            "application/gzip",
            &[StatusCode::SERVICE_UNAVAILABLE],
        )
        .await
    }

    /// Upload a generated snapshot manifest, with one retry on HTTP 500 or 503.
    pub(crate) async fn put_presigned_manifest(
        &self,
        url: &str,
        path: &Path,
    ) -> Result<(), AgentError> {
        self.put_presigned_snapshot_file(
            url,
            path,
            "application/json",
            &[
                StatusCode::INTERNAL_SERVER_ERROR,
                StatusCode::SERVICE_UNAVAILABLE,
            ],
        )
        .await
    }

    async fn put_presigned_snapshot_file(
        &self,
        url: &str,
        path: &Path,
        content_type: &str,
        retry_statuses: &[StatusCode],
    ) -> Result<(), AgentError> {
        let deadline = Instant::now() + Duration::from_secs(constants::HTTP_UPLOAD_TIMEOUT_SECS);
        let status = self.send_presigned_file(url, path, content_type).await?;
        if !retry_statuses.contains(&status) {
            return Self::check_presigned_put_status(status);
        }

        // The generated file stays stable until commit, so replay it to the same
        // key within the time left after the first attempt.
        let status = tokio::time::timeout_at(deadline, async {
            tokio::time::sleep(self.retry_delay).await;
            self.send_presigned_file(url, path, content_type).await
        })
        .await
        .map_err(|_| {
            AgentError::Http(format!(
                "PUT presigned: retry budget elapsed after HTTP {status}"
            ))
        })??;
        Self::check_presigned_put_status(status)
    }

    async fn send_presigned_file(
        &self,
        url: &str,
        path: &Path,
        content_type: &str,
    ) -> Result<reqwest::StatusCode, AgentError> {
        let pool = self.pool()?;
        let file = tokio::fs::File::open(path).await?;
        let file_len = file.metadata().await?.len();
        let body = reqwest::Body::wrap(SizedBody::new(file, file_len));
        Self::send_presigned_put(pool, url, body, content_type).await
    }
}

#[cfg(test)]
mod tests;
