use std::sync::Arc;
use std::time::Duration;

use ably_subscriber::TokenRequest;
use reqwest::StatusCode;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::config::validate_https_or_loopback;

const DEVICE_CODE_GRANT_TYPE: &str = "urn:ietf:params:oauth:grant-type:device_code";

#[derive(Debug, thiserror::Error)]
pub enum ApiError {
    #[error("Unauthorized: sign in again with `okou-gateway login`")]
    Unauthorized,
    #[error("Computer Use is unavailable for this workspace")]
    Forbidden,
    #[error("Host connection is no longer valid")]
    ConnectionInvalid,
    #[error("Command was already completed")]
    Conflict,
    #[error("okou-gateway must be updated to {minimum_supported_version} or later")]
    UpgradeRequired { minimum_supported_version: String },
    #[error("HTTP {status}: {message}")]
    Http { status: u16, message: String },
    #[error("HTTP transport error: {0}")]
    Transport(#[from] reqwest::Error),
    #[error("Invalid API response: {0}")]
    Decode(String),
    #[error("Invalid endpoint URL: {0}")]
    InvalidUrl(String),
}

#[derive(Debug, Clone, Deserialize)]
pub struct OAuthProtectedResourceMetadata {
    pub resource: String,
    #[serde(default)]
    pub authorization_servers: Vec<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct OAuthAuthorizationServerMetadata {
    #[serde(default)]
    pub issuer: Option<String>,
    #[serde(default)]
    pub device_authorization_endpoint: Option<String>,
    pub token_endpoint: String,
}

#[derive(Debug, Clone)]
pub struct DiscoveredOAuth {
    pub issuer: String,
    pub resource: String,
    pub device_authorization_endpoint: String,
    pub token_endpoint: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct DeviceAuthStartResponse {
    pub device_code: String,
    pub user_code: String,
    pub verification_uri: String,
    #[serde(default)]
    pub verification_uri_complete: Option<String>,
    pub expires_in: u64,
    #[serde(default)]
    pub interval: Option<u64>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct OAuthTokenResponse {
    pub access_token: String,
    #[serde(default)]
    pub token_type: Option<String>,
    #[serde(default)]
    pub expires_in: Option<u64>,
    #[serde(default)]
    pub scope: Option<String>,
}

#[derive(Debug, Clone)]
pub enum DeviceTokenPoll {
    Issued(OAuthTokenResponse),
    Pending,
    SlowDown,
    Denied(String),
    Expired(String),
}

pub struct TokenManager {
    credential: String,
}

impl TokenManager {
    pub fn static_token(token: String) -> Result<Self, ApiError> {
        Ok(Self { credential: token })
    }

    pub async fn bearer_token(&self) -> Result<String, ApiError> {
        Ok(self.credential.clone())
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HostPermissions {
    pub accessibility: bool,
    pub screen_recording: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HostRegisterBody {
    pub installation_id: String,
    pub liveness_mode: &'static str,
    pub presence_only: bool,
    pub host_name: String,
    pub app_version: String,
    pub os_version: String,
    pub supported_capabilities: Vec<String>,
    pub permissions: HostPermissions,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HostRuntimeBody {
    pub installation_id: String,
    pub connection_generation: i64,
    pub host_name: String,
    pub app_version: String,
    pub os_version: String,
    pub supported_capabilities: Vec<String>,
    pub permissions: HostPermissions,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CommandNotificationsInfo {
    pub channel_name: String,
    pub event_name: String,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostEnrollResponse {
    pub host_id: String,
    pub host_credential: String,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostRegisterResponse {
    pub host_id: String,
    pub connection_generation: i64,
    pub command_notifications: CommandNotificationsInfo,
    #[serde(default)]
    pub liveness_mode: Option<String>,
    #[serde(default)]
    pub presence_only: Option<bool>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostHeartbeatResponse {
    pub ok: bool,
    pub host_id: String,
    pub has_pending_commands: bool,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NextCommandResponse {
    pub status: String,
    #[serde(default)]
    pub command: Option<ClaimedCommand>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClaimedCommand {
    pub id: String,
    pub kind: String,
    #[serde(default)]
    pub payload: Value,
    #[serde(default)]
    pub timeout_ms: Option<u64>,
    pub created_at: String,
    #[serde(default)]
    pub claimed_at: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CommandErrorPayload {
    pub code: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CompleteCommandBody {
    pub connection_generation: i64,
    pub status: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub result: Option<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<CommandErrorPayload>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
struct UpgradeRequiredBody {
    #[serde(default)]
    minimum_supported_version: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
struct ErrorEnvelope {
    #[serde(default)]
    error: Option<ErrorDetail>,
}

#[derive(Debug, Clone, Deserialize)]
struct ErrorDetail {
    #[serde(default)]
    code: Option<String>,
    #[serde(default)]
    message: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
struct OAuthErrorBody {
    error: String,
    #[serde(default)]
    error_description: String,
}

#[derive(Clone)]
pub struct ApiClient {
    base_url: String,
    http: reqwest::Client,
    tokens: Option<Arc<TokenManager>>,
}

impl ApiClient {
    pub fn new(base_url: impl Into<String>) -> Result<Self, ApiError> {
        let raw = base_url.into();
        let validated = validate_https_or_loopback(&raw, "API").map_err(ApiError::InvalidUrl)?;
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(30))
            .build()?;
        Ok(Self {
            base_url: validated.as_str().trim_end_matches('/').to_string(),
            http,
            tokens: None,
        })
    }

    pub fn with_token_manager(
        base_url: impl Into<String>,
        tokens: Arc<TokenManager>,
    ) -> Result<Self, ApiError> {
        let raw = base_url.into();
        let validated = validate_https_or_loopback(&raw, "API").map_err(ApiError::InvalidUrl)?;
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(30))
            .build()?;
        Ok(Self {
            base_url: validated.as_str().trim_end_matches('/').to_string(),
            http,
            tokens: Some(tokens),
        })
    }

    pub async fn discover_oauth(
        &self,
        issuer_override: Option<&str>,
        resource_override: Option<&str>,
    ) -> Result<DiscoveredOAuth, ApiError> {
        let (issuer, resource) = match (issuer_override, resource_override) {
            (Some(iss), Some(res)) => (iss.trim_end_matches('/').to_string(), res.to_string()),
            _ => {
                let prm_url = format!("{}/.well-known/oauth-protected-resource/mcp", self.base_url);
                let resp = self.http.get(&prm_url).send().await?;
                let prm: OAuthProtectedResourceMetadata = decode_json_response(resp).await?;
                let discovered_issuer = issuer_override
                    .map(str::to_string)
                    .or_else(|| prm.authorization_servers.into_iter().next())
                    .ok_or_else(|| {
                        ApiError::Decode(
                            "Protected resource metadata did not advertise an authorization server"
                                .to_string(),
                        )
                    })?;
                let discovered_resource = resource_override
                    .map(str::to_string)
                    .unwrap_or(prm.resource);
                (
                    discovered_issuer.trim_end_matches('/').to_string(),
                    discovered_resource,
                )
            }
        };

        let issuer_url =
            validate_https_or_loopback(&issuer, "OAuth issuer").map_err(ApiError::InvalidUrl)?;
        let as_url = format!("{issuer}/.well-known/oauth-authorization-server");
        let resp = self.http.get(&as_url).send().await?;
        let as_meta: OAuthAuthorizationServerMetadata = decode_json_response(resp).await?;
        let device_endpoint = as_meta.device_authorization_endpoint.ok_or_else(|| {
            ApiError::Decode(format!(
                "Authorization server {issuer} does not advertise device_authorization_endpoint"
            ))
        })?;
        let device_url =
            validate_https_or_loopback(&device_endpoint, "OAuth device authorization endpoint")
                .map_err(ApiError::InvalidUrl)?;
        let token_url = validate_https_or_loopback(&as_meta.token_endpoint, "OAuth token endpoint")
            .map_err(ApiError::InvalidUrl)?;
        if device_url.origin() != issuer_url.origin() {
            return Err(ApiError::InvalidUrl(
                "OAuth device_authorization_endpoint origin does not match issuer".to_string(),
            ));
        }
        if token_url.origin() != issuer_url.origin() {
            return Err(ApiError::InvalidUrl(
                "OAuth token_endpoint origin does not match issuer".to_string(),
            ));
        }
        let resolved_issuer = as_meta.issuer.unwrap_or(issuer);
        let resolved_issuer_url =
            validate_https_or_loopback(&resolved_issuer, "OAuth issuer metadata")
                .map_err(ApiError::InvalidUrl)?;
        if resolved_issuer_url.origin() != issuer_url.origin() {
            return Err(ApiError::InvalidUrl(
                "OAuth metadata issuer origin does not match discovered issuer".to_string(),
            ));
        }
        Ok(DiscoveredOAuth {
            issuer: resolved_issuer,
            resource,
            device_authorization_endpoint: device_endpoint,
            token_endpoint: as_meta.token_endpoint,
        })
    }

    pub async fn start_device_auth(
        &self,
        device_authorization_endpoint: &str,
        client_id: &str,
        scope: &str,
        resource: &str,
    ) -> Result<DeviceAuthStartResponse, ApiError> {
        let resp = self
            .http
            .post(device_authorization_endpoint)
            .header(
                reqwest::header::CONTENT_TYPE,
                "application/x-www-form-urlencoded",
            )
            .body(encode_form(&[
                ("client_id", client_id),
                ("scope", scope),
                ("resource", resource),
            ]))
            .send()
            .await?;
        decode_json_response(resp).await
    }

    pub async fn poll_device_token(
        &self,
        token_endpoint: &str,
        client_id: &str,
        device_code: &str,
    ) -> Result<DeviceTokenPoll, ApiError> {
        let resp = self
            .http
            .post(token_endpoint)
            .header(
                reqwest::header::CONTENT_TYPE,
                "application/x-www-form-urlencoded",
            )
            .body(encode_form(&[
                ("client_id", client_id),
                ("grant_type", DEVICE_CODE_GRANT_TYPE),
                ("device_code", device_code),
            ]))
            .send()
            .await?;
        let status = resp.status();
        let body = resp.bytes().await?;
        if status == StatusCode::OK {
            let token: OAuthTokenResponse =
                serde_json::from_slice(&body).map_err(|err| ApiError::Decode(err.to_string()))?;
            return Ok(DeviceTokenPoll::Issued(token));
        }
        if status == StatusCode::BAD_REQUEST
            && let Ok(oauth_err) = serde_json::from_slice::<OAuthErrorBody>(&body)
        {
            return match oauth_err.error.as_str() {
                "authorization_pending" => Ok(DeviceTokenPoll::Pending),
                "slow_down" => Ok(DeviceTokenPoll::SlowDown),
                "access_denied" => Ok(DeviceTokenPoll::Denied(oauth_err.error_description)),
                "expired_token" => Ok(DeviceTokenPoll::Expired(oauth_err.error_description)),
                _ => Err(ApiError::Http {
                    status: status.as_u16(),
                    message: if oauth_err.error_description.is_empty() {
                        oauth_err.error
                    } else {
                        oauth_err.error_description
                    },
                }),
            };
        }
        Err(classify_error(status, &body))
    }

    /// Exchange a one-time in-memory Clerk OAuth access token for a per-host credential.
    pub async fn enroll_host(
        &self,
        oauth_access_token: &str,
        body: &HostRegisterBody,
    ) -> Result<HostEnrollResponse, ApiError> {
        let url = format!("{}/api/computer-use/hosts/enroll", self.base_url);
        let resp = self
            .http
            .post(&url)
            .bearer_auth(oauth_access_token)
            .timeout(Duration::from_secs(15))
            .json(body)
            .send()
            .await?;
        decode_json_response(resp).await
    }

    async fn authed_post_bytes<B: Serialize>(
        &self,
        url: &str,
        body: &B,
        timeout: Duration,
    ) -> Result<(StatusCode, bytes::Bytes), ApiError> {
        let Some(ref tokens) = self.tokens else {
            return Err(ApiError::Unauthorized);
        };
        let token = tokens.bearer_token().await?;
        let resp = self
            .http
            .post(url)
            .bearer_auth(&token)
            .timeout(timeout)
            .json(body)
            .send()
            .await?;
        let status = resp.status();
        let bytes = resp.bytes().await?;
        Ok((status, bytes))
    }

    async fn authed_post_json<B: Serialize, T: for<'de> Deserialize<'de>>(
        &self,
        url: &str,
        body: &B,
        timeout: Duration,
    ) -> Result<T, ApiError> {
        let (status, bytes) = self.authed_post_bytes(url, body, timeout).await?;
        if status.is_success() {
            serde_json::from_slice(&bytes).map_err(|err| ApiError::Decode(err.to_string()))
        } else {
            Err(classify_error(status, &bytes))
        }
    }

    pub async fn register_host(
        &self,
        body: &HostRegisterBody,
    ) -> Result<HostRegisterResponse, ApiError> {
        let url = format!("{}/api/computer-use/hosts/register", self.base_url);
        self.authed_post_json(&url, body, Duration::from_secs(10))
            .await
    }

    pub async fn heartbeat_host(
        &self,
        host_id: &str,
        body: &HostRuntimeBody,
    ) -> Result<HostHeartbeatResponse, ApiError> {
        let url = format!(
            "{}/api/computer-use/hosts/{host_id}/heartbeat",
            self.base_url
        );
        self.authed_post_json(&url, body, Duration::from_secs(10))
            .await
    }

    pub async fn sync_host_state(
        &self,
        host_id: &str,
        body: &HostRuntimeBody,
    ) -> Result<HostHeartbeatResponse, ApiError> {
        let url = format!("{}/api/computer-use/hosts/{host_id}/state", self.base_url);
        self.authed_post_json(&url, body, Duration::from_secs(10))
            .await
    }

    pub async fn fetch_realtime_token(
        &self,
        host_id: &str,
        connection_generation: i64,
    ) -> Result<TokenRequest, ApiError> {
        let url = format!(
            "{}/api/computer-use/hosts/{host_id}/realtime-token",
            self.base_url
        );
        let payload = serde_json::json!({
            "connectionGeneration": connection_generation,
        });
        self.authed_post_json(&url, &payload, Duration::from_secs(10))
            .await
    }

    pub async fn report_connection_event(
        &self,
        host_id: &str,
        connection_generation: i64,
        event: &str,
        reason_code: Option<i32>,
    ) -> Result<(), ApiError> {
        let url = format!(
            "{}/api/computer-use/hosts/{host_id}/connection-events",
            self.base_url
        );
        let mut payload = serde_json::json!({
            "connectionGeneration": connection_generation,
            "event": event,
        });
        if let Some(code) = reason_code
            && let Some(map) = payload.as_object_mut()
        {
            map.insert("reasonCode".to_string(), Value::from(code));
        }
        let (status, bytes) = self
            .authed_post_bytes(&url, &payload, Duration::from_secs(5))
            .await?;
        if status.is_success() {
            return Ok(());
        }
        Err(classify_error(status, &bytes))
    }

    pub async fn claim_next_command(
        &self,
        host_id: &str,
        connection_generation: i64,
        supported_capabilities: &[String],
    ) -> Result<NextCommandResponse, ApiError> {
        let url = format!(
            "{}/api/computer-use/hosts/{host_id}/commands/next",
            self.base_url
        );
        let payload = serde_json::json!({
            "connectionGeneration": connection_generation,
            "supportedCapabilities": supported_capabilities,
        });
        self.authed_post_json(&url, &payload, Duration::from_secs(10))
            .await
    }

    pub async fn complete_command(
        &self,
        host_id: &str,
        command_id: &str,
        body: &CompleteCommandBody,
    ) -> Result<(), ApiError> {
        let url = format!(
            "{}/api/computer-use/hosts/{host_id}/commands/{command_id}/complete",
            self.base_url
        );
        let (status, bytes) = self
            .authed_post_bytes(&url, body, Duration::from_secs(10))
            .await?;
        if status.is_success() {
            return Ok(());
        }
        Err(classify_error(status, &bytes))
    }

    pub async fn stop_host(
        &self,
        host_id: &str,
        connection_generation: i64,
    ) -> Result<(), ApiError> {
        let url = format!("{}/api/computer-use/hosts/{host_id}/stop", self.base_url);
        let payload = serde_json::json!({
            "connectionGeneration": connection_generation,
        });
        let (status, bytes) = self
            .authed_post_bytes(&url, &payload, Duration::from_secs(5))
            .await?;
        if status.is_success() || status == StatusCode::UNAUTHORIZED {
            return Ok(());
        }
        Err(classify_error(status, &bytes))
    }

    pub async fn revoke_host(&self, host_id: &str) -> Result<(), ApiError> {
        let url = format!("{}/api/computer-use/hosts/{host_id}/revoke", self.base_url);
        let payload = serde_json::json!({});
        let (status, bytes) = self
            .authed_post_bytes(&url, &payload, Duration::from_secs(10))
            .await?;
        if status.is_success() || status == StatusCode::UNAUTHORIZED {
            return Ok(());
        }
        Err(classify_error(status, &bytes))
    }
}

fn encode_form(pairs: &[(&str, &str)]) -> String {
    let mut serializer = url::form_urlencoded::Serializer::new(String::new());
    serializer.extend_pairs(pairs.iter().copied());
    serializer.finish()
}

async fn decode_json_response<T: for<'de> Deserialize<'de>>(
    resp: reqwest::Response,
) -> Result<T, ApiError> {
    let status = resp.status();
    let bytes = resp.bytes().await?;
    if status.is_success() {
        serde_json::from_slice(&bytes).map_err(|err| ApiError::Decode(err.to_string()))
    } else {
        Err(classify_error(status, &bytes))
    }
}

fn classify_error(status: StatusCode, body: &[u8]) -> ApiError {
    if status == StatusCode::UNAUTHORIZED {
        return ApiError::Unauthorized;
    }
    if status == StatusCode::FORBIDDEN {
        return ApiError::Forbidden;
    }
    if status == StatusCode::UPGRADE_REQUIRED {
        let version = serde_json::from_slice::<UpgradeRequiredBody>(body)
            .ok()
            .and_then(|parsed| parsed.minimum_supported_version)
            .unwrap_or_else(|| "latest".to_string());
        return ApiError::UpgradeRequired {
            minimum_supported_version: version,
        };
    }
    let envelope = serde_json::from_slice::<ErrorEnvelope>(body).ok();
    let code = envelope
        .as_ref()
        .and_then(|env| env.error.as_ref())
        .and_then(|err| err.code.as_deref());
    let message = envelope
        .as_ref()
        .and_then(|env| env.error.as_ref())
        .and_then(|err| err.message.clone())
        .unwrap_or_else(|| String::from_utf8_lossy(body).trim().to_string());
    if status == StatusCode::CONFLICT {
        return match code {
            Some("HOST_CONNECTION_INVALID") => ApiError::ConnectionInvalid,
            _ => ApiError::Conflict,
        };
    }
    ApiError::Http {
        status: status.as_u16(),
        message,
    }
}
