use super::*;
use httpmock::{HttpMockRequest, HttpMockResponse, MockServer};
use hyper::Uri;
use hyper_util::rt::TokioIo;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use tokio::net::TcpStream;
use tokio_util::sync::CancellationToken;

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
                .body(r#"{"ok":true,"fetchSubscriptionUsage":"antigravity"}"#)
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
    let probe = |provider| {
        assert!(matches!(provider, Provider::Antigravity));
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
            false,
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
    for name in [
        "claude-code-oauth-token",
        "codex-oauth-token",
        "antigravity",
    ] {
        let provider = requested(&json!({"ok":true,"fetchSubscriptionUsage":name})).unwrap();
        fetch_with_connector(provider, loopback(*server.address()))
            .await
            .unwrap();
    }
    // TypeScript checks this fixture against real CLIs. The Guest sends only
    // the exact generated markers that the host replaces on the way out.
    let expected = include_str!("requests.json")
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
    let requests: Vec<Value> = serde_json::from_str(&expected).unwrap();
    assert_eq!(*calls.lock().unwrap(), requests);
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
        fetch_with_connector(Provider::Antigravity, loopback(*server.address()))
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
        let result = fetch_with_connector(Provider::Antigravity, loopback(*server.address())).await;
        assert!(result.is_err());
        read.assert_calls_async(1).await;
    }
}
