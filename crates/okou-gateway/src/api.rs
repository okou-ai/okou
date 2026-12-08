use std::time::Duration;

use ably_subscriber::TokenRequest;
use reqwest::StatusCode;
use serde::{Deserialize, Serialize};
use serde_json::Value;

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
}

#[derive(Debug, Clone, Deserialize)]
pub struct DeviceAuthStartResponse {
    pub device_code: String,
    pub user_code: String,
    pub verification_path: String,
    pub expires_in: u64,
    pub interval: u64,
}

#[derive(Debug, Clone, Deserialize)]
pub struct DeviceAuthTokenResponse {
    pub access_token: String,
    pub token_type: String,
    pub expires_in: u64,
}

#[derive(Debug, Clone)]
pub enum DeviceTokenPoll {
    Issued(DeviceAuthTokenResponse),
    Pending,
    Denied(String),
    Expired(String),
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
}

impl ApiClient {
    pub fn new(base_url: impl Into<String>) -> Result<Self, ApiError> {
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(30))
            .build()?;
        Ok(Self {
            base_url: base_url.into().trim_end_matches('/').to_string(),
            http,
        })
    }

    pub async fn start_device_auth(&self) -> Result<DeviceAuthStartResponse, ApiError> {
        let url = format!("{}/api/cli/auth/device", self.base_url);
        let resp = self
            .http
            .post(&url)
            .json(&serde_json::json!({}))
            .send()
            .await?;
        decode_json_response(resp).await
    }

    pub async fn poll_device_token(&self, device_code: &str) -> Result<DeviceTokenPoll, ApiError> {
        let url = format!("{}/api/cli/auth/token", self.base_url);
        let resp = self
            .http
            .post(&url)
            .json(&serde_json::json!({
                "device_code": device_code,
                "scope": "desktop-host",
            }))
            .send()
            .await?;
        let status = resp.status();
        let body = resp.bytes().await?;
        if status == StatusCode::OK {
            let token: DeviceAuthTokenResponse =
                serde_json::from_slice(&body).map_err(|err| ApiError::Decode(err.to_string()))?;
            return Ok(DeviceTokenPoll::Issued(token));
        }
        if status == StatusCode::ACCEPTED {
            return Ok(DeviceTokenPoll::Pending);
        }
        if status == StatusCode::BAD_REQUEST
            && let Ok(oauth_err) = serde_json::from_slice::<OAuthErrorBody>(&body)
        {
            return match oauth_err.error.as_str() {
                "authorization_pending" => Ok(DeviceTokenPoll::Pending),
                "access_denied" => Ok(DeviceTokenPoll::Denied(oauth_err.error_description)),
                "expired_token" => Ok(DeviceTokenPoll::Expired(oauth_err.error_description)),
                _ => Err(ApiError::Http {
                    status: status.as_u16(),
                    message: oauth_err.error_description,
                }),
            };
        }
        Err(classify_error(status, &body))
    }

    pub async fn register_host(
        &self,
        token: &str,
        body: &HostRegisterBody,
    ) -> Result<HostRegisterResponse, ApiError> {
        let url = format!("{}/api/computer-use/hosts/register", self.base_url);
        let resp = self
            .http
            .post(&url)
            .bearer_auth(token)
            .timeout(Duration::from_secs(10))
            .json(body)
            .send()
            .await?;
        decode_json_response(resp).await
    }

    pub async fn heartbeat_host(
        &self,
        token: &str,
        host_id: &str,
        body: &HostRuntimeBody,
    ) -> Result<HostHeartbeatResponse, ApiError> {
        let url = format!(
            "{}/api/computer-use/hosts/{host_id}/heartbeat",
            self.base_url
        );
        let resp = self
            .http
            .post(&url)
            .bearer_auth(token)
            .timeout(Duration::from_secs(10))
            .json(body)
            .send()
            .await?;
        decode_json_response(resp).await
    }

    pub async fn sync_host_state(
        &self,
        token: &str,
        host_id: &str,
        body: &HostRuntimeBody,
    ) -> Result<HostHeartbeatResponse, ApiError> {
        let url = format!("{}/api/computer-use/hosts/{host_id}/state", self.base_url);
        let resp = self
            .http
            .post(&url)
            .bearer_auth(token)
            .timeout(Duration::from_secs(10))
            .json(body)
            .send()
            .await?;
        decode_json_response(resp).await
    }

    pub async fn fetch_realtime_token(
        &self,
        token: &str,
        host_id: &str,
        connection_generation: i64,
    ) -> Result<TokenRequest, ApiError> {
        let url = format!(
            "{}/api/computer-use/hosts/{host_id}/realtime-token",
            self.base_url
        );
        let resp = self
            .http
            .post(&url)
            .bearer_auth(token)
            .timeout(Duration::from_secs(10))
            .json(&serde_json::json!({
                "connectionGeneration": connection_generation,
            }))
            .send()
            .await?;
        decode_json_response(resp).await
    }

    pub async fn report_connection_event(
        &self,
        token: &str,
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
        let resp = self
            .http
            .post(&url)
            .bearer_auth(token)
            .timeout(Duration::from_secs(5))
            .json(&payload)
            .send()
            .await?;
        let status = resp.status();
        if status.is_success() {
            return Ok(());
        }
        let body = resp.bytes().await?;
        Err(classify_error(status, &body))
    }

    pub async fn claim_next_command(
        &self,
        token: &str,
        host_id: &str,
        connection_generation: i64,
        supported_capabilities: &[String],
    ) -> Result<NextCommandResponse, ApiError> {
        let url = format!(
            "{}/api/computer-use/hosts/{host_id}/commands/next",
            self.base_url
        );
        let resp = self
            .http
            .post(&url)
            .bearer_auth(token)
            .timeout(Duration::from_secs(10))
            .json(&serde_json::json!({
                "connectionGeneration": connection_generation,
                "supportedCapabilities": supported_capabilities,
            }))
            .send()
            .await?;
        decode_json_response(resp).await
    }

    pub async fn complete_command(
        &self,
        token: &str,
        host_id: &str,
        command_id: &str,
        body: &CompleteCommandBody,
    ) -> Result<(), ApiError> {
        let url = format!(
            "{}/api/computer-use/hosts/{host_id}/commands/{command_id}/complete",
            self.base_url
        );
        let resp = self
            .http
            .post(&url)
            .bearer_auth(token)
            .timeout(Duration::from_secs(10))
            .json(body)
            .send()
            .await?;
        let status = resp.status();
        if status.is_success() {
            return Ok(());
        }
        let bytes = resp.bytes().await?;
        Err(classify_error(status, &bytes))
    }

    pub async fn stop_host(
        &self,
        token: &str,
        host_id: &str,
        connection_generation: i64,
    ) -> Result<(), ApiError> {
        let url = format!("{}/api/computer-use/hosts/{host_id}/stop", self.base_url);
        let resp = self
            .http
            .post(&url)
            .bearer_auth(token)
            .timeout(Duration::from_secs(5))
            .json(&serde_json::json!({
                "connectionGeneration": connection_generation,
            }))
            .send()
            .await?;
        let status = resp.status();
        if status.is_success() || status == StatusCode::UNAUTHORIZED {
            return Ok(());
        }
        let bytes = resp.bytes().await?;
        Err(classify_error(status, &bytes))
    }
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
