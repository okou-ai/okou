use super::*;
use httpmock::{HttpMockRequest, HttpMockResponse, MockServer};
use hyper::Uri;
use hyper_util::rt::TokioIo;
use raw_http_test_support::clock::advance_timer_phase;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use tokio::net::TcpStream;
use tokio_util::sync::CancellationToken;

#[tokio::test]
async fn heartbeat_skips_account_checks_for_five_minutes_after_a_grant() {
    for framework in [Framework::Codex, Framework::Grok] {
        assert_refresh_interval(framework).await;
    }
}

async fn assert_refresh_interval(framework: Framework) {
    let server = MockServer::start_async().await;
    let (sent, mut requests) = tokio::sync::mpsc::unbounded_channel::<Value>();
    server.mock(|_, then| {
        then.respond_with(move |req| {
            sent.send(serde_json::from_slice(req.body_ref()).unwrap())
                .unwrap();
            HttpMockResponse::builder()
                .status(200)
                .body(r#"{"ok":true,"fetchSubscriptionUsage":true}"#)
                .build()
        });
    });
    let http = crate::http::HttpClient::with_api_config(
        server.base_url(),
        "sandbox-token",
        "test-session",
        Duration::ZERO,
    )
    .unwrap();
    let url = server.url("/api/webhooks/run/heartbeat");
    let check = json!({"runId":"test", "checkSubscriptionUsage":true});
    // Sample the next heartbeat at each offset from a completed probe.
    // Advance virtual time only between requests, never during real HTTP.
    for minutes in 1..=5 {
        let interval = Duration::from_secs(60 * minutes);
        let finished = CancellationToken::new();
        let control = super::super::control_heartbeat_loop(
            &http,
            &url,
            "test",
            interval,
            Some(framework),
            |requested| {
                assert_eq!(requested, framework);
                let done = finished.clone();
                async move { done.cancel() }
            },
        );
        tokio::select! {
            result = control => panic!("unexpected heartbeat result {result:?}"),
            () = async {
                tokio::time::timeout(Duration::from_secs(5), finished.cancelled()).await.unwrap();
                assert_eq!(requests.recv().await.unwrap(), check);
                advance_timer_phase(interval).await;
                let next = tokio::time::timeout(Duration::from_secs(5), requests.recv()).await.unwrap().unwrap();
                if minutes < 5 {
                    assert_eq!(next, json!({"runId":"test"}));
                } else {
                    assert_eq!(next, check);
                }
            } => {}
        }
    }
}

#[tokio::test]
async fn slow_probe_does_not_block_heartbeats_and_is_cancelled_with_the_loop() {
    let server = MockServer::start_async().await;
    let started = CancellationToken::new();
    let stopped = CancellationToken::new();
    let next_tick = CancellationToken::new();
    let tick = next_tick.clone();
    let active = started.clone();
    server.mock(|_, then| {
        then.respond_with(move |_| {
            if active.is_cancelled() {
                tick.cancel();
            }
            HttpMockResponse::builder()
                .status(200)
                .body(r#"{"ok":true,"fetchSubscriptionUsage":true}"#)
                .build()
        });
    });
    let http = crate::http::HttpClient::with_api_config(
        server.base_url(),
        "sandbox-token",
        "test-session",
        Duration::ZERO,
    )
    .unwrap();
    let probe = |framework| {
        assert_eq!(framework, Framework::Antigravity);
        let guard = stopped.clone().drop_guard();
        started.cancel();
        async move {
            let _guard = guard;
            std::future::pending::<()>().await;
        }
    };
    tokio::time::timeout(Duration::from_secs(5), async {
        let url = server.url("/api/webhooks/run/heartbeat");
        let control = super::super::control_heartbeat_loop(
            &http,
            &url,
            "test",
            Duration::from_millis(10),
            Some(Framework::Antigravity),
            probe,
        );
        tokio::select! {
            result = control => panic!("unexpected heartbeat result {result:?}"),
            () = next_tick.cancelled() => assert!(!stopped.is_cancelled()),
        }
        stopped.cancelled().await;
    })
    .await
    .unwrap();
}

fn loopback(addr: SocketAddr) -> impl Connect + Clone {
    tower::service_fn(move |uri: Uri| {
        Box::pin(async move {
            assert_eq!(uri.scheme_str(), Some("https"));
            assert_eq!(uri.port(), None);
            TcpStream::connect(addr).await.map(TokioIo::new)
        })
    })
}

fn captured(request: &HttpMockRequest) -> Value {
    let mut headers = serde_json::Map::new();
    for (name, value) in request.headers_vec() {
        if !matches!(name.as_str(), "host" | "content-length") {
            assert!(headers.insert(name.clone(), json!(value)).is_none());
        }
    }
    let body = if request.body_ref().is_empty() {
        Value::Null
    } else {
        serde_json::from_slice(request.body_ref()).unwrap()
    };
    json!({
        "method": request.method_str(),
        "url": format!("https://{}{}", request.host().unwrap(), request.uri().path_and_query().unwrap()),
        "headers": headers,
        "body": body,
    })
}

#[tokio::test]
async fn guest_reads_match_the_shipped_cli_captures() {
    let server = MockServer::start_async().await;
    let calls = Arc::new(Mutex::new(Vec::new()));
    let recorded = calls.clone();
    server.mock(|_, then| {
        then.respond_with(move |req| {
            recorded.lock().unwrap().push(captured(req));
            HttpMockResponse::builder()
                .status(200)
                .body(r#"{"cloudaicompanionProject":"parity-project-123"}"#)
                .build()
        });
    });
    for framework in [
        Framework::ClaudeCode,
        Framework::Codex,
        Framework::Antigravity,
    ] {
        fetch_with_connector(framework, loopback(*server.address()))
            .await
            .unwrap();
    }
    // TypeScript checks this fixture against real CLIs. The Guest sends only
    // the exact generated markers that the host replaces on the way out.
    let expected = include_str!("requests.json")
        .replace("parity-claude-version", env!("CLAUDE_CODE_VERSION"))
        .replace("parity-codex-version", env!("CODEX_CLI_VERSION"))
        .replace("parity-agy-version", env!("AGY_VERSION"))
        .replace("parity-guest-version", env!("CARGO_PKG_VERSION"))
        .replace(
            "parity-claude-access-token",
            placeholders::CLAUDE_CODE_OAUTH_TOKEN,
        )
        .replace(
            "parity-codex-access-token",
            placeholders::CHATGPT_ACCESS_TOKEN,
        )
        .replace("parity-codex-account-id", placeholders::CHATGPT_ACCOUNT_ID)
        .replace(
            "parity-agy-access-token",
            placeholders::ANTIGRAVITY_ACCESS_TOKEN,
        );
    #[cfg(target_arch = "aarch64")]
    let expected = expected
        .replace("x86_64", "aarch64")
        .replace("amd64", "arm64");
    let mut requests: Vec<Value> = serde_json::from_str(&expected).unwrap();
    let mut actual = calls.lock().unwrap();
    // The two Codex reads can reach the server in either order.
    for batch in [&mut requests, &mut *actual] {
        batch.sort_by(|a, b| a["url"].as_str().cmp(&b["url"].as_str()));
    }
    assert_eq!(*actual, requests);
}

#[tokio::test]
async fn grok_matches_the_stdio_profile_and_credit_requests_once() {
    let server = MockServer::start_async().await;
    let calls = Arc::new(Mutex::new(Vec::new()));
    let recorded = calls.clone();
    server.mock(|_, then| {
        then.respond_with(move |req| {
            recorded.lock().unwrap().push(captured(req));
            HttpMockResponse::builder()
                .status(200)
                .body(r#"{"userId":"native-user"}"#)
                .build()
        });
    });
    fetch_with_connector(Framework::Grok, loopback(*server.address()))
        .await
        .unwrap();
    // Captured from the pinned grok agent stdio billing operation. Transport
    // encodings are omitted because the profile is read as plain JSON.
    let mut headers = json!({
        "accept": "*/*",
        "authorization": format!("Bearer {}", placeholders::GROK_ACCESS_TOKEN),
        "x-xai-token-auth": "xai-grok-cli",
        "x-grok-client-version": env!("GROK_VERSION"),
        "x-grok-client-mode": "stdio",
        "user-agent": format!("grok-shell/{} (linux; {})", env!("GROK_VERSION"), std::env::consts::ARCH),
    });
    let profile = json!({
        "method": "GET", "url": "https://cli-chat-proxy.grok.com/v1/user?include=coding_data_team",
        "headers": headers, "body": null,
    });
    headers["x-userid"] = json!("native-user");
    let billing = json!({
        "method": "GET", "url": "https://cli-chat-proxy.grok.com/v1/billing?format=credits",
        "headers": headers, "body": null,
    });
    assert_eq!(*calls.lock().unwrap(), [profile, billing]);
}

#[tokio::test]
async fn grok_does_not_query_quota_without_a_profile() {
    for body in [
        r#"{}"#,
        r#"{"userId":""}"#,
        r#"{"userId":"wrong\r\nvalue"}"#,
    ] {
        let server = MockServer::start_async().await;
        let requests = server.mock(|_, then| {
            then.status(200).body(body);
        });
        assert!(
            fetch_with_connector(Framework::Grok, loopback(*server.address()))
                .await
                .is_err()
        );
        requests.assert_calls_async(1).await;
    }
}

#[tokio::test]
async fn codex_usage_succeeds_even_if_details_are_unavailable() {
    let server = MockServer::start_async().await;
    let usage = server.mock(|when, then| {
        when.path("/backend-api/wham/usage");
        then.status(200);
    });
    let details = server.mock(|when, then| {
        when.path("/backend-api/wham/rate-limit-reset-credits");
        then.status(503);
    });
    fetch_with_connector(Framework::Codex, loopback(*server.address()))
        .await
        .unwrap();
    usage.assert_calls_async(1).await;
    details.assert_calls_async(1).await;
}

#[tokio::test]
async fn antigravity_preserves_project_strings_and_omits_an_empty_project() {
    for (response, expected) in [
        (json!({}), json!({})),
        (json!({"cloudaicompanionProject": null}), json!({})),
        (json!({"cloudaicompanionProject": ""}), json!({})),
        (
            json!({"cloudaicompanionProject": " p "}),
            json!({"project": " p "}),
        ),
    ] {
        let server = MockServer::start_async().await;
        server.mock(|when, then| {
            when.path("/v1internal:loadCodeAssist");
            then.json_body(response);
        });
        let quota = server.mock(|when, then| {
            when.path("/v1internal:retrieveUserQuotaSummary")
                .json_body(expected);
            then.status(200);
        });
        fetch_with_connector(Framework::Antigravity, loopback(*server.address()))
            .await
            .unwrap();
        quota.assert_calls_async(1).await;
    }
}

#[tokio::test]
async fn antigravity_stops_on_error_redirect_or_invalid_project_response() {
    for (status, body) in [
        (403, "{}".to_owned()),
        (302, "{}".to_owned()),
        (200, "invalid".to_owned()),
        (
            200,
            r#"{"cloudaicompanionProject":{"id":"wrong-type"}}"#.to_owned(),
        ),
        (200, " ".repeat(MAX_RESPONSE_BYTES) + "{}"),
    ] {
        let server = MockServer::start_async().await;
        let read = server.mock(|_, then| {
            then.status(status).header("location", AGY_QUOTA).body(body);
        });
        let result =
            fetch_with_connector(Framework::Antigravity, loopback(*server.address())).await;
        assert!(result.is_err());
        read.assert_calls_async(1).await;
    }
}
