use std::sync::Arc;
use std::time::Duration;

use api_contracts::generated::routes::runners::{builtin_firewalls, realtime::token};
use raw_http_test_support::clock::advance_timer_phase;
use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_provider::{
    ApiProvider, ApiProviderConfig, BuiltinFirewallCatalogCachePaths, HttpClient, HttpClientConfig,
    JobProvider, RunCancellationRegistry,
};
use tokio_util::sync::CancellationToken;

type TestResult<T = ()> = Result<T, Box<dyn std::error::Error + Send + Sync>>;

enum HeldRequest {
    AblyToken,
    CatalogRefresh,
}

async fn provider(
    held: HeldRequest,
) -> TestResult<(tempfile::TempDir, RawHttpTestServer, Arc<ApiProvider>)> {
    let directory = tempfile::tempdir()?;
    let catalog = serde_json::json!({
        "catalogDigest": format!("sha256:{}", "a".repeat(64)),
        "catalogVersion": "shutdown-test",
        "firewalls": {
            "example": {
                "name": "example",
                "apis": [{
                    "id": "", "base": "https://api.example.com",
                    "auth": { "headers": {} },
                    "permissions": [{ "name": "read", "rules": ["GET /items"] }],
                }],
            },
        },
    });
    let mut actions = vec![RawHttpAction::Respond(json_response(
        "200 OK",
        &catalog.to_string(),
    ))];
    if matches!(held, HeldRequest::CatalogRefresh) {
        // Keep the token request out of the catalog probe. Advancing five
        // minutes would time it out independently of provider shutdown.
        actions.push(RawHttpAction::Respond(json_response("403 Forbidden", "{}")));
    }
    actions.push(RawHttpAction::WaitForDisconnect);
    let mut server = RawHttpTestServer::spawn(actions).await;
    let http = HttpClient::new(HttpClientConfig {
        api_url: server.url(),
        vercel_bypass: None,
        client_session_id: "api-shutdown-test".into(),
        runner_version: env!("CARGO_PKG_VERSION"),
    })?;
    let provider = ApiProvider::new(
        http,
        "synthetic-runner-token".into(),
        ApiProviderConfig {
            ably_side_message_handler: None,
            runner_identity: RunnerProcessIdentity::new(uuid::Uuid::new_v4(), 1)?,
            group: "test".into(),
        },
        BuiltinFirewallCatalogCachePaths {
            cache_path: directory.path().join("catalog.json"),
            lock_path: directory.path().join("catalog.lock"),
        },
        CancellationToken::new(),
        RunCancellationRegistry::new(),
    );
    // Its separately exported shutdown already retains custody. Retire it
    // through the public API so it cannot mask the remaining worker owners.
    provider.connector_runtime_sync_handle().shutdown().await;
    provider.prepare_startup_readiness().await?;
    let catalog_get = format!("GET {} ", builtin_firewalls::GET.path);
    let startup = server.next_request("startup catalog publication").await;
    assert!(startup.starts_with(&catalog_get));
    let token_request = server.next_request("Ably token").await;
    assert!(token_request.starts_with(&format!("POST {} ", token::CREATE.path)));
    if matches!(held, HeldRequest::CatalogRefresh) {
        // The periodic worker starts before Ably. Advance only after the
        // token POST, then observe the refresh on a running clock.
        advance_timer_phase(Duration::from_secs(301)).await;
        let refresh = server.next_request("periodic catalog refresh").await;
        assert!(refresh.starts_with(&catalog_get));
    }
    Ok((directory, server, provider))
}

async fn finish(
    directory: &tempfile::TempDir,
    server: RawHttpTestServer,
    provider: &ApiProvider,
) -> TestResult {
    // Require the held request to close before another shutdown or Drop
    // can retire a worker missed by the callers under test.
    server.assert_finished().await;
    tokio::time::timeout(Duration::from_secs(2), provider.shutdown()).await?;
    let cache: serde_json::Value =
        serde_json::from_slice(&tokio::fs::read(directory.path().join("catalog.json")).await?)?;
    assert_eq!(
        cache
            .get("catalogVersion")
            .and_then(serde_json::Value::as_str),
        Some("shutdown-test")
    );
    Ok(())
}

#[tokio::test(flavor = "current_thread")]
async fn concurrent_provider_shutdown_retires_ably() -> TestResult {
    concurrent_shutdown(HeldRequest::AblyToken).await
}

#[tokio::test(flavor = "current_thread")]
async fn concurrent_provider_shutdown_retires_catalog_refresh() -> TestResult {
    concurrent_shutdown(HeldRequest::CatalogRefresh).await
}

async fn concurrent_shutdown(held: HeldRequest) -> TestResult {
    let (directory, server, provider) = provider(held).await?;
    let second_provider = provider.clone();
    let third_provider = provider.clone();
    let mut first = Box::pin(provider.shutdown());
    assert!(futures_util::poll!(first.as_mut()).is_pending());
    let mut second = Box::pin(second_provider.shutdown());
    assert!(futures_util::poll!(second.as_mut()).is_pending());
    let mut third = Box::pin(third_provider.shutdown());
    assert!(
        futures_util::poll!(third.as_mut()).is_pending(),
        "concurrent provider shutdown must retain all worker joins"
    );
    tokio::time::timeout(Duration::from_secs(2), async {
        tokio::join!(first, second, third);
    })
    .await?;
    finish(&directory, server, &provider).await
}

#[tokio::test(flavor = "current_thread")]
async fn cancelled_provider_shutdown_retry_retires_ably() -> TestResult {
    cancelled_shutdown(HeldRequest::AblyToken).await
}

#[tokio::test(flavor = "current_thread")]
async fn cancelled_provider_shutdown_retry_retires_catalog_refresh() -> TestResult {
    cancelled_shutdown(HeldRequest::CatalogRefresh).await
}

async fn cancelled_shutdown(held: HeldRequest) -> TestResult {
    let (directory, server, provider) = provider(held).await?;
    let mut first = Box::pin(provider.shutdown());
    assert!(futures_util::poll!(first.as_mut()).is_pending());
    drop(first);
    let mut second = Box::pin(provider.shutdown());
    assert!(futures_util::poll!(second.as_mut()).is_pending());
    drop(second);
    let mut retry = Box::pin(provider.shutdown());
    assert!(
        futures_util::poll!(retry.as_mut()).is_pending(),
        "cancelled provider shutdown must retain all worker joins"
    );
    tokio::time::timeout(Duration::from_secs(2), retry).await?;
    finish(&directory, server, &provider).await
}
