use super::super::super::signals::{
    handle_drain_signal, handle_resume_signal, handle_stopping_signal,
};
use super::super::super::*;
use std::collections::BTreeMap;

use super::startup_api::StartupApi;

use crate::executor;
use crate::lifecycle::LifecycleController;
use crate::provider_test_support::{MockJobProvider, MockProviderHandle};
use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_provider::RunCancellationRegistry;
use sandbox_mock::MockSandboxRuntime;

pub(in super::super) const TEST_RUNNER_ID: &str = "550e8400-e29b-41d4-a716-446655440000";
pub(in super::super) const TEST_HEARTBEAT_GENERATION: u64 = 7;

pub(in super::super) fn test_runner_identity() -> RunnerProcessIdentity {
    RunnerProcessIdentity::new(TEST_RUNNER_ID.parse().unwrap(), TEST_HEARTBEAT_GENERATION).unwrap()
}

const TEST_PROFILE_HOME: &str = "fixture-home";
pub(super) const TEST_ROOTFS_HASH: &str =
    "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

fn test_profile(
    name: &str,
    rootfs_hash: &str,
    snapshot_hash: &str,
    vcpu: u32,
    memory_mb: u32,
    home_disk_mb: u32,
) -> RuntimeProfile {
    let home = HomePaths::with_root(PathBuf::from(TEST_PROFILE_HOME));
    let rootfs = runner_host::paths::RootfsPaths::new(&home, rootfs_hash);
    RuntimeProfile {
        vcpu,
        memory_mb,
        rootfs_hash: rootfs_hash.into(),
        rootfs_disk_mb: 12288,
        home_disk_mb,
        factory_config: sandbox::FactoryConfig {
            home_drive_pressure: None,
            profile: name.into(),
            binary_path: PathBuf::new(),
            kernel_path: PathBuf::new(),
            rootfs_path: rootfs.rootfs(),
            base_dir: PathBuf::new(),
            snapshot: Some(sandbox::SnapshotRef {
                output_dir: rootfs.snapshot_dir(snapshot_hash),
                hash: snapshot_hash.into(),
            }),
        },
    }
}

pub(in super::super) fn test_profiles() -> BTreeMap<String, RuntimeProfile> {
    BTreeMap::from([(
        "vm0/default".into(),
        test_profile("vm0/default", TEST_ROOTFS_HASH, "snap", 2, 4096, 24576),
    )])
}

/// Everything a test needs to drive the main loop.
pub(in super::super) struct MockRunEnv {
    pub(in super::super) handle: MockProviderHandle,
    pub(in super::super) provider: Arc<MockJobProvider>,
    pub(in super::super) idle_pool: SharedIdlePool,
    pub(in super::super) active_runs: ActiveRuns,
    pub(in super::super) lifecycle: LifecycleController,
    pub(in super::super) parking_gate: ParkingGate,
    pub(in super::super) start_observer: StartLoopTestObserver,
    pub(in super::super) mode_tx: tokio::sync::watch::Sender<RunnerMode>,
    pub(in super::super) cancel_tokens: RunCancellationRegistry,
    pub(in super::super) cancel: CancellationToken,
    pub(in super::super) _temp_dir: tempfile::TempDir,
    startup_api: Option<StartupApi>,
}

impl MockRunEnv {
    pub(in super::super) fn assert_startup_report_calls(&self, count: usize) {
        let api = self
            .startup_api
            .as_ref()
            .expect("ordinary fixture should own its startup API");
        api.assert_report_calls(count);
    }

    pub(in super::super) async fn shutdown_startup_api(&self) {
        if let Some(api) = &self.startup_api {
            api.shutdown().await;
        }
    }

    /// Simulate SIGUSR1 by driving the real `handle_drain_signal` so
    /// tests exercise the same state-guard path production does:
    /// Running enters Draining, Draining is idempotent, teardown modes ignore it.
    pub(in super::super) fn drain(&self) {
        handle_drain_signal(&self.lifecycle);
    }

    /// Simulate SIGUSR2 via the real `handle_resume_signal` — only
    /// transitions when current mode is Draining.
    pub(in super::super) fn resume(&self) {
        handle_resume_signal(&self.lifecycle);
    }

    /// Simulate SIGTERM by driving the real `handle_stopping_signal`.
    /// Keeps the test path in sync with production.
    pub(in super::super) async fn trigger_stopping(&self) {
        handle_stopping_signal("TEST", &self.cancel, &self.cancel_tokens, &self.lifecycle).await;
    }
}

/// Assemble a complete `RunConfig` with all mock/noop dependencies.
pub(in super::super) fn mock_run_config(
    profiles: BTreeMap<String, RuntimeProfile>,
    budget_vcpu: u32,
    budget_memory_mb: u32,
    max_concurrent: usize,
) -> (RunConfig, MockRunEnv) {
    build_mock_run_config(
        profiles,
        budget_vcpu,
        budget_memory_mb,
        max_concurrent,
        MockJobProvider::new,
    )
}

/// Variant with an explicit discovery delay for regression testing.
pub(in super::super) fn mock_run_config_with_discovery_delay(
    profiles: BTreeMap<String, RuntimeProfile>,
    budget_vcpu: u32,
    budget_memory_mb: u32,
    max_concurrent: usize,
    discovery_delay: Duration,
) -> (RunConfig, MockRunEnv) {
    build_mock_run_config(
        profiles,
        budget_vcpu,
        budget_memory_mb,
        max_concurrent,
        |cancel| MockJobProvider::with_discovery_delay(cancel, Some(discovery_delay)),
    )
}

fn build_mock_run_config(
    profiles: BTreeMap<String, RuntimeProfile>,
    budget_vcpu: u32,
    budget_memory_mb: u32,
    max_concurrent: usize,
    make_provider: impl FnOnce(CancellationToken) -> (Arc<MockJobProvider>, MockProviderHandle),
) -> (RunConfig, MockRunEnv) {
    build_mock_run_config_with_runtime(
        profiles,
        budget_vcpu,
        budget_memory_mb,
        max_concurrent,
        make_provider,
        healthy_mock_sandbox_runtime(),
        None,
    )
}

pub(in super::super) fn mock_run_config_with_runtime(
    profiles: BTreeMap<String, RuntimeProfile>,
    budget_vcpu: u32,
    budget_memory_mb: u32,
    max_concurrent: usize,
    runtime: Box<dyn sandbox::SandboxRuntime>,
) -> (RunConfig, MockRunEnv) {
    build_mock_run_config_with_runtime(
        profiles,
        budget_vcpu,
        budget_memory_mb,
        max_concurrent,
        MockJobProvider::new,
        runtime,
        None,
    )
}

/// Variant that points the runner's HTTP client at an explicit URL. Used by
/// tests that spin up an `httpmock::MockServer` to observe webhook traffic.
pub(in super::super) fn mock_run_config_with_api_url(
    profiles: BTreeMap<String, RuntimeProfile>,
    budget_vcpu: u32,
    budget_memory_mb: u32,
    max_concurrent: usize,
    api_url: &str,
) -> (RunConfig, MockRunEnv) {
    build_mock_run_config_with_runtime(
        profiles,
        budget_vcpu,
        budget_memory_mb,
        max_concurrent,
        MockJobProvider::new,
        healthy_mock_sandbox_runtime(),
        Some(api_url),
    )
}

fn healthy_mock_sandbox_runtime() -> Box<dyn sandbox::SandboxRuntime> {
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    crate::idle_reuse_preparation::add_healthy_reuse_preparation_matcher(&overrides);
    runner_lifecycle::home_promotion::test_support::add_healthy_cache_preparation_matcher(
        &overrides,
    );
    Box::new(MockSandboxRuntime::with_overrides(overrides))
}

fn build_mock_run_config_with_runtime(
    mut profiles: BTreeMap<String, RuntimeProfile>,
    budget_vcpu: u32,
    budget_memory_mb: u32,
    max_concurrent: usize,
    make_provider: impl FnOnce(CancellationToken) -> (Arc<MockJobProvider>, MockProviderHandle),
    runtime: Box<dyn sandbox::SandboxRuntime>,
    api_url: Option<&str>,
) -> (RunConfig, MockRunEnv) {
    let (api_url, startup_api) = match api_url {
        Some(url) => (url.to_owned(), None),
        None => {
            let api = StartupApi::start();
            (api.url().to_owned(), Some(api))
        }
    };
    let temp_dir = tempfile::tempdir().unwrap();
    let meminfo = temp_dir.path().join("meminfo");
    std::fs::write(&meminfo, "MemAvailable: 1073741824 kB\n").unwrap();
    let cancel = CancellationToken::new();
    let (provider, handle) = make_provider(cancel.clone());
    let provider_ref = Arc::clone(&provider);

    let (mode_tx, mode_rx) = tokio::sync::watch::channel(RunnerMode::Starting);
    let parking_gate = ParkingGate::new_open();
    let lifecycle = LifecycleController::new(mode_tx, parking_gate.clone());
    let start_observer = StartLoopTestObserver::default();
    let cancel_tokens = RunCancellationRegistry::new();

    let home = HomePaths::with_root(temp_dir.path().to_path_buf());
    for (name, profile) in &mut profiles {
        let factory = &mut profile.factory_config;
        factory.profile = name.clone();
        factory.base_dir = temp_dir.path().to_path_buf();
        factory.rootfs_path = temp_dir
            .path()
            .join(factory.rootfs_path.strip_prefix(TEST_PROFILE_HOME).unwrap());
        if let Some(snapshot) = &mut factory.snapshot {
            snapshot.output_dir = temp_dir
                .path()
                .join(snapshot.output_dir.strip_prefix(TEST_PROFILE_HOME).unwrap());
        }
    }
    let registry_path = temp_dir.path().join("registry.json");
    let lock_path = temp_dir.path().join("registry.lock");
    // Write empty registry file so ProxyRegistryHandle can read it.
    std::fs::write(&registry_path, r#"{"sandboxes":{},"updatedAt":0}"#).unwrap();
    let registry = proxy::ProxyRegistryHandle::new(registry_path, lock_path);

    let log_dir = temp_dir.path().join("logs");
    std::fs::create_dir_all(&log_dir).unwrap();

    let (mitm, mitm_crash_rx) = proxy::MitmProxy::noop();
    let (usage_flush_tx, usage_flush_rx) = mpsc::channel(1);
    let min_vcpu = profiles_min_vcpu(&profiles);
    let min_memory_mb = profiles_min_memory(&profiles);
    let idle_pool: SharedIdlePool = Arc::new(tokio::sync::Mutex::new(
        IdlePool::new_with_parking_gate(IdlePoolConfig { max_idle: 10 }, parking_gate.clone()),
    ));
    let reuse_state_notify = Arc::new(tokio::sync::Notify::new());
    let active_runs = ActiveRuns::new(Arc::clone(&reuse_state_notify));

    let config = RunConfig {
        ingress: None,
        ingress_service_probe: std::sync::Arc::new(|| Box::pin(async { false })),
        sandbox_op_reporter: None,
        runner: RunnerInfo {
            identity: test_runner_identity(),
            group: "test-group".into(),
            profiles,
            release: "test-runner-release",
        },
        paths: RunPaths {
            home: home.clone(),
            base_dir: temp_dir.path().to_path_buf(),
        },
        sandbox_runtime: SandboxRuntimeConfig { runtime },
        capacity: CapacityPolicy {
            budget: Arc::new(ResourceBudget::new(
                budget_vcpu,
                budget_memory_mb,
                1.0,
                max_concurrent,
            )),
            min_vcpu,
            min_memory_mb,
            max_idle: 10,
            max_concurrent_ephemeral: 2,
            device_rate_limits: None,
        },
        shared: RunnerSharedState {
            idle_pool: Arc::clone(&idle_pool),
            parking_gate: parking_gate.clone(),
            status: Arc::new(StatusTracker::new(
                temp_dir.path().join("status.json"),
                max_concurrent,
                None,
                None,
            )),
            active_runs: active_runs.clone(),
            reuse_state_notify: Arc::clone(&reuse_state_notify),
        },
        provider: ProviderState {
            provider,
            cancel_tokens: cancel_tokens.clone(),
            cancel: cancel.clone(),
        },
        proxy: ProxyState {
            mitm,
            mitm_crash_rx,
        },
        exec_config: Arc::new(executor::ExecutorConfig {
            api_url: api_url.clone(),
            runner_hostname: None,
            registry,
            http: crate::http::HttpClient::new(crate::http::HttpClientConfig {
                api_url,
                vercel_bypass: None,
                client_session_id: "runner-session-test".to_string(),
                runner_version: env!("CARGO_PKG_VERSION"),
            })
            .unwrap(),
            log_paths: runner_host::paths::LogPaths::new(log_dir),
            network_log_manager: NetworkLogManager::new(),
            network_log_drain: NetworkLogDrainCoordinator::noop(),
            network_log_upload_health: crate::network_logs::NetworkLogUploadHealthTracker::new(),
            mitm_jsonl_flush: None,
            connector_runtime_sync: None,
            guest_rpc: None,
            run_context_mounts: None,
            active_runs: Some(active_runs.clone()),
            fresh_archive_delivery: crate::storage_cache::FreshArchiveDeliveryAdmission::new(),
            decoded_cache: crate::storage_cache::decoded::DecodedCache::new(home.clone()),
            background_fill: crate::storage_cache::StorageCacheBackgroundFillCoordinator::new()
                .unwrap(),
            pre_spawn_admission: crate::pre_spawn_admission::PreSpawnAdmission::new(2).unwrap(),
            home,
            home_cache: None,
        }),
        shutdown: ShutdownHandles {
            kmsg_handle: kmsg_log::KmsgHandle::noop(),
            dns_handle: crate::dns::DnsProxy::noop(),
        },
        usage_flush_tx,
        usage_flush_rx,
        signals: SignalState {
            signal_source: SignalSource::Override(SignalController {
                mode_rx,
                lifecycle: lifecycle.clone(),
                handler_task: None,
            }),
        },
        orphan_reap: OrphanReapState {
            process_discovery: None,
        },
        diagnostic_error_tail_max_bytes: 4096,
        test_hooks: RunTestHooks {
            ingress_client: None,
            dispatch_work_queued: None,
            outer_job_panic: None,
            test_observer: start_observer.clone(),
            before_initial_home_cache_scan: None,
            after_initial_home_cache_scan: None,
            manual_routine_heartbeat_rx: None,
            manual_home_cache_gc_rx: None,
            manual_home_cache_pressure_rx: None,
            manual_idle_memory_rx: None,
            host_memory_source: Some(Arc::new(super::FileMemorySource(meminfo))),
        },
    };

    let env = MockRunEnv {
        handle,
        provider: provider_ref,
        idle_pool,
        active_runs,
        lifecycle: lifecycle.clone(),
        parking_gate,
        start_observer,
        mode_tx: lifecycle.mode_tx().clone(),
        cancel_tokens,
        cancel,
        _temp_dir: temp_dir,
        startup_api,
    };
    (config, env)
}

fn profiles_min_vcpu(profiles: &BTreeMap<String, RuntimeProfile>) -> u32 {
    profiles.values().map(|p| p.vcpu).min().unwrap_or(1)
}

fn profiles_min_memory(profiles: &BTreeMap<String, RuntimeProfile>) -> u32 {
    profiles.values().map(|p| p.memory_mb).min().unwrap_or(1)
}

pub(in super::super) fn two_profiles() -> BTreeMap<String, RuntimeProfile> {
    BTreeMap::from([
        (
            "vm0/default".into(),
            test_profile("vm0/default", TEST_ROOTFS_HASH, "snap", 2, 4096, 24576),
        ),
        (
            "vm0/large".into(),
            test_profile("vm0/large", "hash2", "snap2", 4, 8192, 20480),
        ),
    ])
}

pub(in super::super) fn mock_run_config_with_overrides(
    profiles: BTreeMap<String, RuntimeProfile>,
    budget_vcpu: u32,
    budget_memory_mb: u32,
    max_concurrent: usize,
    overrides: Arc<sandbox_mock::MockSandboxOverrides>,
) -> (RunConfig, MockRunEnv) {
    build_mock_run_config_with_overrides(
        profiles,
        budget_vcpu,
        budget_memory_mb,
        max_concurrent,
        overrides,
        None,
    )
}

pub(in super::super) fn mock_run_config_with_overrides_and_api_url(
    profiles: BTreeMap<String, RuntimeProfile>,
    budget_vcpu: u32,
    budget_memory_mb: u32,
    max_concurrent: usize,
    overrides: Arc<sandbox_mock::MockSandboxOverrides>,
    api_url: &str,
) -> (RunConfig, MockRunEnv) {
    build_mock_run_config_with_overrides(
        profiles,
        budget_vcpu,
        budget_memory_mb,
        max_concurrent,
        overrides,
        Some(api_url),
    )
}

fn build_mock_run_config_with_overrides(
    profiles: BTreeMap<String, RuntimeProfile>,
    budget_vcpu: u32,
    budget_memory_mb: u32,
    max_concurrent: usize,
    overrides: Arc<sandbox_mock::MockSandboxOverrides>,
    api_url: Option<&str>,
) -> (RunConfig, MockRunEnv) {
    crate::idle_reuse_preparation::add_healthy_reuse_preparation_matcher(&overrides);
    runner_lifecycle::home_promotion::test_support::add_healthy_cache_preparation_matcher(
        &overrides,
    );
    build_mock_run_config_with_runtime(
        profiles,
        budget_vcpu,
        budget_memory_mb,
        max_concurrent,
        MockJobProvider::new,
        Box::new(MockSandboxRuntime::with_overrides(overrides)),
        api_url,
    )
}
