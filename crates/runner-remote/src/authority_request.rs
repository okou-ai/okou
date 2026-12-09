//! Authenticated HTTP exchange shared by the SSH and VNC authorities.

use std::time::Duration;

use api_contracts::ResolvedRoute;
use runner_provider::HttpClient;
use serde::{Serialize, de::DeserializeOwned};

const DEVICE_POLICY: &str = "x-okou-remote-device-policy";
const OBSERVATION_TIMEOUT: Duration = Duration::from_secs(1);

async fn send(
    http: &HttpClient,
    transport: &reqwest::Client,
    token: &str,
    route: ResolvedRoute,
    body: &impl Serialize,
) -> Result<reqwest::Response, ()> {
    let body = serde_json::to_value(body).map_err(|_| ())?;
    let mut request = http.json_request(route, token, &body).map_err(|_| ())?;
    request.headers_mut().insert(
        DEVICE_POLICY,
        reqwest::header::HeaderValue::from_static("1"),
    );
    transport.execute(request).await.map_err(|_| ())
}

/// Send a connection observation and check for a successful HTTP status.
pub(super) async fn report_observation(
    http: &HttpClient,
    transport: &reqwest::Client,
    token: &str,
    route: ResolvedRoute,
    body: &impl Serialize,
) -> bool {
    let request = send(http, transport, token, route, body);
    match tokio::time::timeout(OBSERVATION_TIMEOUT, request).await {
        Ok(Ok(response)) => response.status().is_success(),
        _ => false,
    }
}

/// The response flag distinguishes device policy from legacy Run authority.
pub(super) async fn call<T: DeserializeOwned>(
    http: &HttpClient,
    transport: &reqwest::Client,
    token: &str,
    route: ResolvedRoute,
    body: &impl Serialize,
    created_at_header: &str,
) -> Result<
    (
        T,
        Option<chrono::DateTime<chrono::Utc>>,
        bool,
        Option<uuid::Uuid>,
    ),
    (),
> {
    let response = send(http, transport, token, route, body).await?;
    // An older API or a flag-off resolve leaves the existing Run authority in use.
    // Drain those Runs before turning the switch on. Retire this branch with the
    // flag-off policy after the preceding API and Runner versions have drained.
    let device_policy = response
        .headers()
        .get(DEVICE_POLICY)
        .is_some_and(|value| value == "1");
    let access_event_id = response
        .headers()
        .get("x-okou-access-audit-id")
        .and_then(|value| value.to_str().ok())
        .and_then(|value| uuid::Uuid::parse_str(value).ok());
    let (body, created_at) = super::authority_response::decode(response, created_at_header).await?;
    Ok((body, created_at, device_policy, access_event_id))
}
