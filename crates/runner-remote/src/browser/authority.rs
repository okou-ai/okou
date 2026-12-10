use std::time::Duration;

use api_contracts::{
    ResolvedRoute,
    generated::{
        routes::runners::runs::by_run_id::browser as routes, types::runners::browser as dto,
    },
};
use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_provider::HttpClient;
use runner_types::ids::RunId;
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use tokio::time::Instant;
use uuid::Uuid;
use zeroize::Zeroizing;

use super::Failure;
use crate::{RemoteInitError, authority_response};

pub(super) struct Authority {
    http: HttpClient,
    transport: reqwest::Client,
    token: Zeroizing<String>,
    runner_id: String,
    generation: i64,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct SanitizedBrowser {
    thread_id: String,
    name: String,
    status: String,
    viewer_url: String,
    screenshot_url: Option<String>,
    timeout_minutes: i64,
    idle_expires_at: Option<String>,
    suspended_at: Option<String>,
    suspension_reason: Option<String>,
    created_at: String,
    updated_at: String,
}

pub(super) struct Connection {
    pub(super) browser: SanitizedBrowser,
    pub(super) binding: Binding,
}

pub(super) struct Binding {
    pub(super) instance_id: Uuid,
    pub(super) primary_window_id: i64,
    pub(super) runtime_id: Zeroizing<String>,
    pub(super) cdp_url: Zeroizing<String>,
}

#[derive(Serialize)]
pub(super) struct BusinessError {
    status: u16,
    code: String,
    message: String,
}

impl BusinessError {
    pub(super) fn new(status: u16, code: &str, message: &str) -> Self {
        Self {
            status,
            code: code.into(),
            message: message.into(),
        }
    }

    pub(super) fn denies_authority(&self) -> bool {
        matches!(self.status, 401 | 403 | 404)
    }
}

fn unavailable() -> Failure {
    Failure::Business(BusinessError::new(
        502,
        "BROWSER_AUTHORITY_UNAVAILABLE",
        "Managed Browser authority is unavailable",
    ))
}

#[derive(Deserialize)]
struct ApiError {
    error: ApiErrorFields,
}

#[derive(Deserialize)]
struct ApiErrorFields {
    code: String,
    message: String,
}

fn decode_error(status: u16, body: &[u8]) -> Failure {
    let Ok(ApiError { error }) = serde_json::from_slice(body) else {
        return unavailable();
    };
    let message = Zeroizing::new(error.message);
    if error.code.is_empty()
        || error.code.len() > 128
        || !error
            .code
            .bytes()
            .all(|b| b.is_ascii_uppercase() || b.is_ascii_digit() || b == b'_')
        || message.trim().is_empty()
        || message.len() > 2048
        || message.chars().any(char::is_control)
    {
        return unavailable();
    }
    // The API includes a provider-supplied detail for this code. The Guest only
    // needs the public error code and a stable description of the failure.
    let message = if error.code == "BROWSER_USE_ERROR" {
        "Managed browser provider request failed".to_owned()
    } else {
        message.to_string()
    };
    Failure::Business(BusinessError {
        status,
        code: error.code,
        message,
    })
}

impl TryFrom<dto::ConnectionResponse> for Connection {
    type Error = Failure;

    fn try_from(value: dto::ConnectionResponse) -> Result<Self, Failure> {
        let browser = value.browser;
        let runtime_id = Zeroizing::new(value.extension.runtime_id);
        if browser.status != "active"
            || runtime_id.len() != 32
            || !runtime_id.bytes().all(|byte| (b'a'..=b'p').contains(&byte))
        {
            return Err(unavailable());
        }
        let instance_id = browser
            .window
            .instance_id
            .parse()
            .map_err(|_| unavailable())?;
        let primary_window_id =
            i64::try_from(browser.window.primary_window_id).map_err(|_| unavailable())?;
        Ok(Self {
            binding: Binding {
                instance_id,
                primary_window_id,
                runtime_id,
                cdp_url: value.cdp_url.into_zeroizing(),
            },
            browser: SanitizedBrowser {
                thread_id: browser.thread_id,
                name: browser.name,
                status: browser.status,
                viewer_url: browser.viewer_url,
                screenshot_url: browser.screenshot_url,
                timeout_minutes: browser.timeout_minutes,
                idle_expires_at: browser.idle_expires_at,
                suspended_at: browser.suspended_at,
                suspension_reason: browser.suspension_reason,
                created_at: browser.created_at,
                updated_at: browser.updated_at,
            },
        })
    }
}

pub(super) enum Open {
    Use,
    Create { name: Option<String> },
}

impl Authority {
    pub(super) fn new(
        http: HttpClient,
        token: &str,
        identity: RunnerProcessIdentity,
    ) -> Result<Self, RemoteInitError> {
        let transport = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .retry(reqwest::retry::never())
            .timeout(Duration::from_secs(60))
            .build()
            .map_err(|_| RemoteInitError::BrowserAuthority)?;
        Ok(Self {
            http,
            transport,
            token: Zeroizing::new(token.into()),
            runner_id: identity.runner_id().to_string(),
            generation: i64::try_from(identity.heartbeat_generation())
                .map_err(|_| RemoteInitError::BrowserAuthority)?,
        })
    }

    pub(super) async fn open(
        &self,
        run: RunId,
        operation: Open,
        deadline: Instant,
    ) -> Result<Connection, Failure> {
        let run_id = &run.to_string();
        let response: dto::ConnectionResponse = match operation {
            Open::Use => {
                self.call(
                    routes::use_browser::route(routes::use_browser::Params { run_id }),
                    dto::UseRequest {
                        runner_identity: dto::UseRequestRunnerIdentity {
                            runner_id: self.runner_id.clone(),
                            heartbeat_generation: self.generation,
                        },
                    },
                    200,
                    deadline,
                )
                .await?
            }
            Open::Create { name } => {
                self.call(
                    routes::create::route(routes::create::Params { run_id }),
                    dto::CreateRequest {
                        runner_identity: dto::CreateRequestRunnerIdentity {
                            runner_id: self.runner_id.clone(),
                            heartbeat_generation: self.generation,
                        },
                        name,
                    },
                    201,
                    deadline,
                )
                .await?
            }
        };
        response.try_into()
    }

    pub(super) async fn restart(
        &self,
        run: RunId,
        instance_id: Uuid,
        deadline: Instant,
    ) -> Result<(), Failure> {
        let response: dto::RestartResponse = self
            .call(
                routes::restart::route(routes::restart::Params {
                    run_id: &run.to_string(),
                }),
                dto::RestartRequest {
                    runner_identity: dto::RestartRequestRunnerIdentity {
                        runner_id: self.runner_id.clone(),
                        heartbeat_generation: self.generation,
                    },
                    instance_id: instance_id.to_string(),
                },
                200,
                deadline,
            )
            .await?;
        response.ok.then_some(()).ok_or_else(unavailable)
    }

    async fn call<T: DeserializeOwned>(
        &self,
        route: ResolvedRoute,
        body: impl Serialize,
        success: u16,
        deadline: Instant,
    ) -> Result<T, Failure> {
        let body = serde_json::to_value(body).map_err(|_| unavailable())?;
        let mut request = self
            .http
            .json_request(route, &self.token, &body)
            .map_err(|_| unavailable())?;
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err(Failure::TimedOut);
        }
        *request.timeout_mut() = Some(remaining);
        let response = self.transport.execute(request).await.map_err(|error| {
            if error.is_timeout() {
                Failure::TimedOut
            } else {
                unavailable()
            }
        })?;
        let status = response.status().as_u16();
        if status == success {
            let body = authority_response::read_body(response, 512 * 1024)
                .await
                .map_err(|_| unavailable())?;
            return serde_json::from_slice(&body).map_err(|_| unavailable());
        }
        if matches!(status, 400 | 401 | 403 | 404 | 409 | 502 | 503) {
            let body = authority_response::read_body(response, 8 * 1024)
                .await
                .map_err(|_| unavailable())?;
            return Err(decode_error(status, &body));
        }
        Err(unavailable())
    }
}
