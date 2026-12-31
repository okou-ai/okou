use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use reqwest::StatusCode;
use serde::{Deserialize, Serialize};

use crate::config::{NodeConfig, validate_https_or_loopback};

const DEVICE_CODE_GRANT_TYPE: &str = "urn:ietf:params:oauth:grant-type:device_code";

#[derive(Debug, thiserror::Error)]
pub enum ApiError {
    #[error("Unauthorized: sign in again with `okou-node login`")]
    Unauthorized,
    #[error("The saved service credential changed or could not be read")]
    ServiceEnrollmentUnavailable,
    #[error("Computer Use is unavailable for this workspace")]
    Forbidden,
    #[error("Host connection is no longer valid")]
    ConnectionInvalid,
    #[error("okou-node must be updated to {minimum_supported_version} or later")]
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
    service_config: Option<PathBuf>,
}

impl TokenManager {
    pub fn static_token(token: String) -> Result<Self, ApiError> {
        Ok(Self {
            credential: token,
            service_config: None,
        })
    }

    pub fn saved_service_token(credential: String, config: PathBuf) -> Self {
        Self {
            credential,
            service_config: Some(config),
        }
    }

    // A service now outlives individual registrations. Never reconnect with a
    // signed-out credential or adopt a replacement under the old runtime identity.
    pub(crate) fn check_enrollment(&self) -> Result<(), ApiError> {
        if let Some(path) = &self.service_config
            && !NodeConfig::load_or_default(path)
                .is_ok_and(|cfg| cfg.saved_credential() == Some(self.credential.as_str()))
        {
            return Err(ApiError::ServiceEnrollmentUnavailable);
        }
        Ok(())
    }

    pub async fn bearer_token(&self) -> Result<String, ApiError> {
        Ok(self.credential.clone())
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct HostPermissions {
    pub accessibility: bool,
    pub screen_recording: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HostRegisterBody {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub has_local_agent_session: Option<bool>,
    pub installation_id: String,
    pub host_name: String,
    pub app_version: String,
    pub os_version: String,
    pub supported_capabilities: Vec<String>,
    pub permissions: HostPermissions,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub iroh_transport: Option<crate::node::iroh::identity::IrohTransportRegistration>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HostRuntimeBody {
    pub has_local_agent_session: bool,
    #[serde(rename = "hostId")]
    pub connection_id: String,
    pub installation_id: String,
    pub endpoint_id: String,
    pub host_name: String,
    pub app_version: String,
    pub os_version: String,
    pub supported_capabilities: Vec<String>,
    pub permissions: HostPermissions,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub iroh_transport: Option<crate::node::iroh::identity::IrohTransportRegistration>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostEnrollResponse {
    #[serde(rename = "hostId")]
    pub connection_id: String,
    pub host_credential: String,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostRegisterResponse {
    pub v3_channel: String,
    #[serde(rename = "hostId")]
    pub connection_id: String,
    pub endpoint_id: String,
    #[serde(default)]
    pub iroh_relays: Vec<String>,
    #[serde(default)]
    pub iroh_relay_token: Option<String>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct HostRequest<'a> {
    host_id: &'a str,
    endpoint_id: &'a str,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct AccessRequest<'a> {
    endpoint_id: &'a str,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostStateResponse {
    pub ok: bool,
    #[serde(rename = "hostId")]
    pub connection_id: String,
    #[serde(default)]
    pub iroh_relays: Vec<String>,
    #[serde(default)]
    pub iroh_relay_token: Option<String>,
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

    fn tokens(&self) -> Result<&TokenManager, ApiError> {
        self.tokens.as_deref().ok_or(ApiError::Unauthorized)
    }

    async fn authed_post<B: Serialize>(
        &self,
        url: &str,
        body: &B,
        timeout: Duration,
    ) -> Result<reqwest::Response, ApiError> {
        let token = self.tokens()?.bearer_token().await?;
        let resp = self
            .http
            .post(url)
            .bearer_auth(&token)
            .timeout(timeout)
            .json(body)
            .send()
            .await?;
        Ok(resp)
    }

    async fn authed_post_bytes<B: Serialize>(
        &self,
        url: &str,
        body: &B,
        timeout: Duration,
    ) -> Result<(StatusCode, bytes::Bytes), ApiError> {
        let resp = self.authed_post(url, body, timeout).await?;
        let status = resp.status();
        // A truncated error body must not erase an authority rejection or a
        // mandatory upgrade. Successful responses still require a complete body.
        let bytes = if status.is_success() {
            resp.bytes().await?
        } else {
            resp.bytes().await.unwrap_or_default()
        };
        Ok((status, bytes))
    }

    async fn authed_post_json<B: Serialize, T: for<'de> Deserialize<'de>>(
        &self,
        url: &str,
        body: &B,
        timeout: Duration,
    ) -> Result<T, ApiError> {
        let (status, bytes) = self.authed_post_bytes(url, body, timeout).await?;
        decode_json(status, &bytes)
    }

    pub async fn register_host(
        &self,
        body: &HostRegisterBody,
    ) -> Result<HostRegisterResponse, ApiError> {
        self.tokens()?.check_enrollment()?;
        let url = format!("{}/api/node-tunnel/v3/register", self.base_url);
        self.authed_post_json(&url, body, Duration::from_secs(10))
            .await
    }

    pub(crate) async fn publish_state(
        &self,
        body: &HostRuntimeBody,
    ) -> Result<HostStateResponse, ApiError> {
        let url = format!("{}/api/node-tunnel/v3/state", self.base_url);
        self.authed_post_json(&url, body, Duration::from_secs(10))
            .await
    }

    pub(crate) async fn realtime_token(
        &self,
        connection_id: &str,
        endpoint_id: &str,
    ) -> Result<ably_subscriber::TokenRequest, ably_subscriber::BoxError> {
        self.tokens()?.check_enrollment()?;
        let url = format!("{}/api/node-tunnel/v3/realtime-token", self.base_url);
        let body = HostRequest {
            host_id: connection_id,
            endpoint_id,
        };
        let response = self
            .authed_post(&url, &body, Duration::from_secs(10))
            .await?;
        // A slow or invalid error body must not turn a 403 into a timeout.
        if !response.status().is_success() {
            return Err(ably_subscriber::TokenRequestStatus(response.status().as_u16()).into());
        }
        Ok(response.json().await?)
    }

    pub(crate) async fn announce_agents(
        &self,
        connection_id: &str,
        endpoint_id: &str,
    ) -> Result<(), ApiError> {
        self.tokens()?.check_enrollment()?;
        let url = format!(
            "{}/api/computer-use/hosts/{connection_id}/agent-ready",
            self.base_url
        );
        let body = AccessRequest { endpoint_id };
        self.authed_post_json::<_, serde_json::Value>(&url, &body, Duration::from_secs(5))
            .await?;
        Ok(())
    }

    pub(crate) async fn v3_access(
        &self,
        connection_id: &str,
        endpoint_id: &str,
    ) -> Result<serde_json::Value, ApiError> {
        let url = format!(
            "{}/api/computer-use/hosts/{connection_id}/v3-access",
            self.base_url
        );
        let body = AccessRequest { endpoint_id };
        self.authed_post_json(&url, &body, Duration::from_secs(10))
            .await
    }

    pub async fn stop_host(&self, connection_id: &str, endpoint_id: &str) -> Result<(), ApiError> {
        let url = format!("{}/api/node-tunnel/v3/unregister", self.base_url);
        let payload = HostRequest {
            host_id: connection_id,
            endpoint_id,
        };
        let (status, bytes) = self
            .authed_post_bytes(&url, &payload, Duration::from_secs(5))
            .await?;
        if status.is_success() {
            return Ok(());
        }
        Err(classify_error(status, &bytes))
    }

    pub async fn revoke_host(&self, connection_id: &str) -> Result<(), ApiError> {
        let url = format!(
            "{}/api/computer-use/hosts/{connection_id}/revoke",
            self.base_url
        );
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
    decode_json(status, &bytes)
}

fn decode_json<T: for<'de> Deserialize<'de>>(
    status: StatusCode,
    bytes: &[u8],
) -> Result<T, ApiError> {
    if status.is_success() {
        serde_json::from_slice(bytes).map_err(|err| ApiError::Decode(err.to_string()))
    } else {
        Err(classify_error(status, bytes))
    }
}

fn classify_error(status: StatusCode, body: &[u8]) -> ApiError {
    if status == StatusCode::UNAUTHORIZED {
        return ApiError::Unauthorized;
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
    if status == StatusCode::FORBIDDEN && code != Some("COMPUTER_LIMIT_REACHED") {
        return ApiError::Forbidden;
    }
    let message = envelope
        .as_ref()
        .and_then(|env| env.error.as_ref())
        .and_then(|err| err.message.clone())
        .unwrap_or_else(|| String::from_utf8_lossy(body).trim().to_string());
    if status == StatusCode::CONFLICT && code == Some("HOST_CONNECTION_INVALID") {
        return ApiError::ConnectionInvalid;
    }
    ApiError::Http {
        status: status.as_u16(),
        message,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use httpmock::prelude::*;
    use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
    use serde_json::json;

    #[tokio::test]
    async fn interrupted_host_responses_preserve_recovery_status_but_never_succeed() {
        let truncated = |status: &str| {
            RawHttpAction::Respond(
                format!("HTTP/1.1 {status}\r\nContent-Length: 80\r\nConnection: close\r\n\r\n{{")
                    .into_bytes(),
            )
        };
        let server = RawHttpTestServer::spawn(vec![
            truncated("401 Unauthorized"),
            truncated("403 Forbidden"),
            truncated("409 Conflict"),
            truncated("426 Upgrade Required"),
            RawHttpAction::Respond(json_response(
                "426 Upgrade Required",
                r#"{"minimumSupportedVersion":"9.0.0"}"#,
            )),
            truncated("200 OK"),
        ])
        .await;
        let token = TokenManager::static_token("test".into()).unwrap();
        let client = ApiClient::with_token_manager(server.url(), Arc::new(token)).unwrap();
        let access = || client.v3_access("host", "endpoint");
        assert!(matches!(access().await, Err(ApiError::Unauthorized)));
        assert!(matches!(access().await, Err(ApiError::Forbidden)));
        assert!(matches!(
            access().await,
            Err(ApiError::Http { status: 409, .. })
        ));
        for expected in ["latest", "9.0.0"] {
            assert!(matches!(
                access().await,
                Err(ApiError::UpgradeRequired { minimum_supported_version })
                    if minimum_supported_version == expected
            ));
        }
        assert!(matches!(access().await, Err(ApiError::Transport(_))));
        server.assert_finished().await;
    }

    #[tokio::test]
    async fn host_requests_use_only_the_authority_issued_at_registration() {
        let api = MockServer::start_async().await;
        let token = TokenManager::static_token("test".into()).unwrap();
        let client = ApiClient::with_token_manager(api.base_url(), Arc::new(token)).unwrap();
        let endpoint_id = "a".repeat(64);
        let body = json!({"endpointId": endpoint_id});
        let mut device = body.clone();
        device["hostId"] = json!("host");
        let access = api
            .mock_async(|when, then| {
                when.method(POST)
                    .path("/api/computer-use/hosts/host/v3-access")
                    .json_body(body);
                then.json_body(json!({"control":0,"network":0}));
            })
            .await;
        client.v3_access("host", &endpoint_id).await.unwrap();
        access.assert_async().await;
        let token = api
            .mock_async(|when, then| {
                when.method(POST)
                    .path("/api/node-tunnel/v3/realtime-token")
                    .json_body(device.clone());
                then.status(403);
            })
            .await;
        let unregister = api
            .mock_async(|when, then| {
                when.method(POST)
                    .path("/api/node-tunnel/v3/unregister")
                    .json_body(device);
                then.json_body(json!({"ok":true}));
            })
            .await;
        assert!(client.realtime_token("host", &endpoint_id).await.is_err());
        client.stop_host("host", &endpoint_id).await.unwrap();
        token.assert_async().await;
        unregister.assert_async().await;
        unregister.delete_async().await;

        // The service needs to distinguish lost authority from a clean stop.
        api.mock_async(|when, then| {
            when.method(POST).path("/api/node-tunnel/v3/unregister");
            then.status(401);
        })
        .await;
        assert!(matches!(
            client.stop_host("host", &endpoint_id).await,
            Err(ApiError::Unauthorized)
        ));
    }
}
