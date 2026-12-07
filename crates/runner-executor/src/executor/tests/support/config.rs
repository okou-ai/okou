use std::path::Path;
use std::sync::Arc;

use sandbox::Sandbox;

use super::super::super::{ExecutorConfig, JobParams};
use crate::idle_pool::ReusableIdleSandbox;
use crate::network_log_drain::NetworkLogDrainCoordinator;
use crate::network_log_manager::NetworkLogManager;
use crate::proxy;
use crate::telemetry::JobTelemetry;
use runner_host::paths::{HomePaths, LogPaths};
use runner_provider::http::{HttpClient, HttpClientConfig};
use runner_types::types::ExecutionContext;

const TEST_API_URL: &str = "http://localhost:9999";

pub(in crate::executor::tests) fn test_executor_http_client() -> HttpClient {
    HttpClient::new(HttpClientConfig {
        api_url: TEST_API_URL.into(),
        vercel_bypass: None,
        client_session_id: "runner-session-test".to_string(),
        runner_version: env!("CARGO_PKG_VERSION"),
    })
    .unwrap()
}

/// Build a real `ExecutorConfig` backed by tempdir files.
pub(in crate::executor::tests) async fn test_executor_config(dir: &Path) -> ExecutorConfig {
    test_executor_config_with_http(dir, test_executor_http_client()).await
}

pub(in crate::executor::tests) async fn test_executor_config_with_http(
    dir: &Path,
    http: HttpClient,
) -> ExecutorConfig {
    let registry_path = dir.join("proxy-registry.json");
    let lock_path = dir.join("proxy-registry.json.lock");
    tokio::fs::write(&registry_path, r#"{"sandboxes":{},"updatedAt":0}"#)
        .await
        .unwrap();
    let log_dir = dir.join("logs");
    tokio::fs::create_dir_all(&log_dir).await.unwrap();

    ExecutorConfig {
        api_url: TEST_API_URL.into(),
        runner_hostname: None,
        registry: proxy::ProxyRegistryHandle::new(registry_path, lock_path),
        http,
        log_paths: LogPaths::new(log_dir),
        network_log_manager: NetworkLogManager::new(),
        network_log_drain: NetworkLogDrainCoordinator::noop(),
        network_log_upload_health: crate::network_logs::NetworkLogUploadHealthTracker::new(),
        mitm_jsonl_flush: None,
        connector_runtime_sync: None,
        guest_rpc: None,
        run_context_mounts: None,
        active_runs: None,
        fresh_archive_delivery: crate::storage_cache::FreshArchiveDeliveryAdmission::new(),
        decoded_cache: crate::storage_cache::decoded::DecodedCache::new(HomePaths::with_root(
            dir.to_owned(),
        )),
        background_fill: crate::storage_cache::StorageCacheBackgroundFillCoordinator::new()
            .unwrap(),
        pre_spawn_admission: crate::pre_spawn_admission::PreSpawnAdmission::new(2).unwrap(),
        home: HomePaths::with_root(dir.to_path_buf()),
        home_cache: None,
    }
}

/// Keep the returned HTTP server alive while testing nominal execution timing.
pub(in crate::executor::tests) async fn test_executor_config_with_startup_api(
    dir: &Path,
) -> (ExecutorConfig, httpmock::MockServer) {
    let server = httpmock::MockServer::start_async().await;
    server.mock(|when, then| {
        when.method(httpmock::Method::PUT)
            .path_matches("/api/runners/runs/[^/]+/startup");
        then.status(204);
    });
    let mut config = test_executor_config(dir).await;
    config.http = runner_provider::http::HttpClient::new(HttpClientConfig {
        api_url: server.base_url(),
        vercel_bypass: None,
        client_session_id: "startup-api-test".into(),
        runner_version: env!("CARGO_PKG_VERSION"),
    })
    .unwrap();
    (config, server)
}

pub(in crate::executor::tests) fn default_params() -> JobParams {
    JobParams {
        required_home_source_run_id: None,
        profile_name: "vm0/default".into(),
        rootfs_hash: "test-rootfs".into(),
        vcpu: 2,
        memory_mb: 2048,
        home_disk_mb: 16_384,
        restore_guest_state: false,
        device_rate_limits: None,
        home_image_prepare_policy: Default::default(),
    }
}

pub(in crate::executor::tests) fn test_device_rate_limits() -> sandbox::DeviceRateLimits {
    sandbox::DeviceRateLimits {
        block: sandbox::BlockRateLimits {
            bandwidth_bytes_per_sec: 100 * 1024 * 1024,
            ops_per_sec: 10_000,
        },
        network: sandbox::NetworkRateLimits {
            rx_bytes_per_sec: 50 * 1024 * 1024,
            tx_bytes_per_sec: 25 * 1024 * 1024,
        },
    }
}

pub(in crate::executor::tests) fn test_budget_lease() -> crate::resource_budget::BudgetLease {
    let budget = Arc::new(crate::resource_budget::ResourceBudget::new(1, 1, 1.0, 0));
    crate::resource_budget::ResourceBudget::try_reserve_lease(&budget, 2, 2048).unwrap()
}

pub(in crate::executor::tests) async fn make_reusable_idle_sandbox(
    sandbox: Box<dyn Sandbox>,
    source_ip: String,
    session_id: &str,
) -> (ReusableIdleSandbox, crate::resource_budget::BudgetLease) {
    make_reusable_idle_sandbox_with_fingerprints(
        sandbox,
        source_ip,
        session_id,
        crate::storage_fingerprints::StorageFingerprints::default(),
    )
    .await
}

pub(in crate::executor::tests) async fn make_reusable_idle_sandbox_with_fingerprints(
    mut sandbox: Box<dyn Sandbox>,
    source_ip: String,
    session_id: &str,
    fingerprints: crate::storage_fingerprints::StorageFingerprints,
) -> (ReusableIdleSandbox, crate::resource_budget::BudgetLease) {
    use crate::idle_pool::{
        IdlePool, IdlePoolConfig, IdleUnparkResult, ParkResult,
        test_support::ParkedIdleCandidateBuilder,
    };

    assert_eq!(
        sandbox.park().await.unwrap(),
        sandbox::SandboxParkOutcome::Reusable
    );
    let mut pool = IdlePool::new(IdlePoolConfig { max_idle: 0 });
    let candidate = ParkedIdleCandidateBuilder::new(session_id, test_budget_lease())
        .with_sandbox(sandbox)
        .with_source_ip(source_ip)
        .with_storage_fingerprints(fingerprints)
        .build();
    assert!(matches!(pool.park(candidate), ParkResult::Parked));
    let entry = pool.take(session_id).expect("idle entry should exist");
    match entry
        .try_unpark_for_run(runner_types::ids::RunId::new_v4())
        .await
    {
        IdleUnparkResult::Reused {
            sandbox,
            budget_lease,
        } => (*sandbox, budget_lease),
        IdleUnparkResult::Failed { error, .. } => {
            panic!("test idle entry should unpark: {error}");
        }
    }
}

pub(in crate::executor::tests) fn test_telemetry(
    config: &ExecutorConfig,
    ctx: &ExecutionContext,
) -> JobTelemetry {
    crate::telemetry::JobTelemetry::new(
        config.http.clone(),
        ctx.run_id,
        ctx.sandbox_token.clone(),
        config.runner_hostname.clone(),
    )
}

pub(in crate::executor::tests) async fn assert_proxy_registry_empty(dir: &Path) {
    let raw = tokio::fs::read_to_string(dir.join("proxy-registry.json"))
        .await
        .unwrap();
    let registry: serde_json::Value = serde_json::from_str(&raw).unwrap();
    assert_eq!(
        registry["sandboxes"]
            .as_object()
            .map(|sandboxes| sandboxes.len()),
        Some(0),
        "proxy registry should not retain a sandbox after executor cleanup: {registry}",
    );
    assert!(
        registry["updatedAt"]
            .as_i64()
            .is_some_and(|updated_at| updated_at > 0),
        "proxy registry should record a cleanup mutation: {registry}",
    );
}
