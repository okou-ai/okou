//! Best-effort subscription reads. The transparent host proxy replaces the
//! placeholders and reports the response. Only routing IDs are read here.

use crate::env::Framework;
use api_contracts::generated::constants::model_provider_env::placeholders;
use bytes::Bytes;
use guest_telemetry::log_warn;
use http_body_util::{BodyExt, Full, Limited};
use hyper::{Request, StatusCode};
use hyper_rustls::HttpsConnectorBuilder;
use hyper_util::client::legacy::{Client, connect::Connect};
use hyper_util::rt::TokioExecutor;
use serde_json::{Map, Value, json};
use std::time::Duration;

pub(super) const REFRESH_INTERVAL: Duration = Duration::from_secs(5 * 60);
const TIMEOUT: Duration = Duration::from_secs(8);
const MAX_RESPONSE_BYTES: usize = 64 * 1024;
const AGY_LOAD: &str = "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist";
const AGY_QUOTA: &str =
    "https://daily-cloudcode-pa.googleapis.com/v1internal:retrieveUserQuotaSummary";

type ProbeResult<T> = Result<T, Box<dyn std::error::Error + Send + Sync>>;

pub(super) async fn fetch(framework: Framework) {
    // Hyper lets us omit Accept on AGY and never follows redirects. Use the
    // system trust store for the host MITM certificate, as on other Guest calls.
    let probe = async {
        let https = HttpsConnectorBuilder::new()
            .with_provider_and_platform_verifier(rustls::crypto::aws_lc_rs::default_provider())?
            .https_only()
            .enable_http1()
            .build();
        fetch_with_connector(framework, https).await
    };
    if !matches!(tokio::time::timeout(TIMEOUT, probe).await, Ok(Ok(()))) {
        log_warn!(
            super::LOG_TAG,
            "Subscription usage read failed for {framework:?}"
        );
    }
}

async fn fetch_with_connector<C>(framework: Framework, connector: C) -> ProbeResult<()>
where
    C: Connect + Clone + Send + Sync + 'static,
{
    let client = Client::builder(TokioExecutor::new())
        .retry_canceled_requests(false)
        .build(connector);
    let send = async |request: Request<Full<Bytes>>| -> ProbeResult<Bytes> {
        let response = client.request(request).await?;
        let status = response.status();
        // Drain error responses too so the host can process 401/403 reports.
        let body = Limited::new(response.into_body(), MAX_RESPONSE_BYTES)
            .collect()
            .await?;
        if status != StatusCode::OK {
            return Err("subscription read returned non-200".into());
        }
        Ok(body.to_bytes())
    };

    let request = match framework {
        Framework::Pi => return Ok(()),
        Framework::ClaudeCode => Request::get("https://api.anthropic.com/api/oauth/usage")
            .header("accept", "application/json, text/plain, */*")
            .header("anthropic-beta", "oauth-2025-04-20")
            .header(
                "authorization",
                format!("Bearer {}", placeholders::CLAUDE_CODE_OAUTH_TOKEN),
            )
            .header("content-type", "application/json")
            .header(
                "user-agent",
                concat!(
                    "claude-cli/",
                    env!("CLAUDE_CODE_VERSION"),
                    " (external, sdk-cli)"
                ),
            )
            .body(Full::default())?,
        Framework::Codex => {
            let usage = codex_request("https://chatgpt.com/backend-api/wham/usage")?;
            let details =
                codex_request("https://chatgpt.com/backend-api/wham/rate-limit-reset-credits")?;
            // As in Codex, details are optional. The host reports each response independently.
            let (result, _) = tokio::join!(
                send(usage),
                tokio::time::timeout(Duration::from_secs(5), send(details))
            );
            return result.map(|_| ());
        }
        Framework::Antigravity => {
            let load = agy_request(AGY_LOAD, json!({"metadata":{"ideType":"ANTIGRAVITY"}}))?;
            let response: Map<String, Value> = serde_json::from_slice(&send(load).await?)?;
            let body = match response.get("cloudaicompanionProject") {
                Some(Value::String(id)) if !id.is_empty() => json!({"project":id}),
                Some(Value::String(_) | Value::Null) | None => json!({}),
                _ => return Err("invalid AGY project".into()),
            };
            agy_request(AGY_QUOTA, body)?
        }
        Framework::Grok => {
            // The stdio CLI sends the profile's userId on its credit request.
            // The host determines account ownership from the Run independently.
            let profile =
                grok_request("https://cli-chat-proxy.grok.com/v1/user?include=coding_data_team")
                    .body(Full::default())?;
            let response: Map<String, Value> = serde_json::from_slice(&send(profile).await?)?;
            let id = response
                .get("userId")
                .and_then(Value::as_str)
                .filter(|id| !id.is_empty())
                .ok_or("missing Grok user ID")?;
            grok_request("https://cli-chat-proxy.grok.com/v1/billing?format=credits")
                .header("x-userid", id)
                .body(Full::default())?
        }
    };
    send(request).await?;
    Ok(())
}

fn grok_request(url: &'static str) -> hyper::http::request::Builder {
    Request::get(url)
        .header("accept", "*/*")
        .header(
            "authorization",
            format!("Bearer {}", placeholders::GROK_ACCESS_TOKEN),
        )
        .header("x-xai-token-auth", "xai-grok-cli")
        .header("x-grok-client-version", env!("GROK_VERSION"))
        .header("x-grok-client-mode", "stdio")
        .header(
            "user-agent",
            format!(
                "grok-shell/{} (linux; {})",
                env!("GROK_VERSION"),
                std::env::consts::ARCH
            ),
        )
}

fn codex_request(url: &'static str) -> ProbeResult<Request<Full<Bytes>>> {
    Ok(Request::get(url)
        .header("accept", "*/*")
        .header(
            "authorization",
            format!("Bearer {}", placeholders::CHATGPT_ACCESS_TOKEN),
        )
        .header("chatgpt-account-id", placeholders::CHATGPT_ACCOUNT_ID)
        .header(
            "user-agent",
            format!(
                "vm0-guest-agent/{} (Ubuntu 24.4.0; {}) unknown (vm0-guest-agent; {})",
                env!("CODEX_CLI_VERSION"),
                std::env::consts::ARCH,
                env!("CARGO_PKG_VERSION")
            ),
        )
        .body(Full::default())?)
}

fn agy_request(url: &'static str, body: Value) -> ProbeResult<Request<Full<Bytes>>> {
    let arch = if cfg!(target_arch = "aarch64") {
        "arm64"
    } else {
        "amd64"
    };
    Ok(Request::post(url)
        .header("authorization", format!("Bearer {}", placeholders::ANTIGRAVITY_ACCESS_TOKEN))
        .header("content-type", "application/json")
        .header("user-agent", format!(
            "antigravity/cli/{} (aidev_client; os_type=linux; arch={arch}; cl=1055525670; auth_method=consumer)",
            env!("AGY_VERSION")
        ))
        .body(Full::new(Bytes::from(serde_json::to_vec(&body)?)))?)
}

#[cfg(test)]
mod tests;
