mod continuation;
mod fallback;
mod finalizing_failures;
mod run_control;
mod source_guard;

use super::super::super::*;
use super::super::support::{
    MockRunEnv, minimal_context, mock_run_config, mock_run_config_with_overrides, push_job,
    seed_idle_pool, shutdown, test_profiles, wait_budget_count, wait_cancel_token_removed,
    wait_status_mode,
};
use crate::ingress::test_support::{HOST, PublicIngress, TOKEN};
use runner_host::paths::HomePaths;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::path::Path;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

fn finalizing_producer(
    env: &MockRunEnv,
    source: RunId,
    reuse_key: &str,
) -> runner_lifecycle::active_runs::ActiveRunGuard {
    let guard = env
        .active_runs
        .register(source, Some(reuse_key.into()), "vm0/default".into());
    assert!(
        guard
            .reuse_publisher()
            .mark_finalizing(std::time::Instant::now())
    );
    guard
}

/// A reporting/control provider with no local discovery capability.
struct SuppliedProvider(Arc<dyn JobProvider>, Option<StartLoopTestGate>);

#[async_trait::async_trait]
impl JobProvider for SuppliedProvider {
    async fn prepare_startup_readiness(&self) -> runner_provider::ProviderResult<()> {
        self.0.prepare_startup_readiness().await
    }

    async fn bind_supplied(
        &self,
        context: runner_types::types::ExecutionContext,
    ) -> runner_provider::ProviderResult<runner_provider::ExecutionJob> {
        if let Some(gate) = &self.1 {
            gate.enter_and_wait().await;
        }
        self.0.bind_supplied(context).await
    }

    fn completion_report_timing(&self) -> runner_provider::CompletionReportTiming {
        self.0.completion_report_timing()
    }

    async fn complete(
        &self,
        request: runner_types::types::CompleteRequest,
        auth: runner_provider::CompletionAuth,
    ) {
        self.0.complete(request, auth).await;
    }

    async fn heartbeat(
        &self,
        state: &runner_types::types::HeartbeatState,
    ) -> runner_provider::ProviderResult<()> {
        self.0.heartbeat(state).await
    }

    async fn shutdown(&self) {
        self.0.shutdown().await;
    }
}

fn envelope(env: &MockRunEnv, identity: RunnerProcessIdentity, run_id: RunId) -> Value {
    // Drive the production dispatch and Storage path without a remote fetch.
    // Each Run gets its own version. These tests exercise dispatch and Home
    // selection independently of the instruction-file reuse check.
    let instructions = format!("Dispatch test instructions for {run_id}\n");
    let encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::none());
    let mut tar = tar::Builder::new(encoder);
    let mut header = tar::Header::new_gnu();
    header.set_mode(0o644);
    header.set_size(instructions.len() as u64);
    header.set_cksum();
    tar.append_data(&mut header, "instructions.md", instructions.as_bytes())
        .unwrap();
    let archive = tar.into_inner().unwrap().finish().unwrap();
    let hash = hex::encode(Sha256::digest(&archive));
    let home = HomePaths::with_root(env._temp_dir.path().to_path_buf());
    let cache = home.storage_cache_dir("instruction", &hash);
    std::fs::create_dir_all(&cache).unwrap();
    std::fs::write(cache.join("archive.tar.gz"), &archive).unwrap();

    json!({
        "runnerId": identity.runner_id(), "heartbeatGeneration": identity.heartbeat_generation(),
        "profile": "vm0/default", "notAfter": crate::ingress::dispatch::now_ms() + 60_000,
        "executionContext": {
            "runId": run_id, "prompt": "supplied complete input", "sandboxToken": "run-scoped-token", "firewallToken": "firewall-token",
            "debugRun": false, "cliAgentType": "claude-code", "continueSession": false, "platformEnvironment": {}, "connectorRuntimeTargets": [],
            "startupInputs": {
                "memory": null,
                "contentBundles": {
                    "format": "tar-gzip-v1",
                    "skills": [],
                    "instructions": {
                        "sha256": hash,
                        "archiveBytes": archive.len(),
                        "downloadUrl": "https://unreachable.invalid/already-cached"
                    }
                }
            }
        }
    })
}

#[tokio::test]
async fn supplied_http_during_initial_running_heartbeat_follows_startup_outcome() {
    for cancel_startup in [false, true] {
        let (mut config, env) = mock_run_config(test_profiles(), 8, 32768, 4);
        let peer = super::startup::configure_public_ingress(&mut config).await;
        config.ingress_service_probe = Arc::new(|| Box::pin(async { true }));
        Arc::get_mut(&mut config.exec_config)
            .unwrap()
            .runner_hostname = Some(HOST.into());
        let identity = config.runner.identity;
        let socket = config
            .paths
            .home
            .ingress_dir()
            .join(format!("{}.sock", identity.runner_id()));
        let status = env._temp_dir.path().join("status.json");
        let queued = Arc::new(tokio::sync::Notify::new());
        config.test_hooks.dispatch_work_queued = Some(queued.clone());
        env.handle.block_heartbeats();
        let runner = tokio::spawn(run(config));
        peer.wait_connected().await;
        peer.allow_health();
        assert!(
            env.handle
                .wait_heartbeat_in_flight(1, Duration::from_secs(5))
                .await
        );
        {
            let heartbeats = env.handle.heartbeats.lock().unwrap();
            assert_eq!(heartbeats.len(), 1);
            assert_eq!(heartbeats[0].mode, "running");
            assert_eq!(heartbeats[0].runner_hostname.as_deref(), Some(HOST));
            assert!(heartbeats[0].ingress_service_active);
        }
        wait_status_mode(&status, "starting", Duration::from_secs(5)).await;

        let run_id = RunId::new_v4();
        let body = envelope(&env, identity, run_id).to_string();
        let stream = send_dispatch(&socket, identity, run_id, &body).await;
        let mut response = Box::pin(read_dispatch_response(stream));
        tokio::select! {
            observed = &mut response => panic!("offer settled before queueing: {observed:?}"),
            queued = tokio::time::timeout(Duration::from_secs(5), queued.notified()) => {
                queued.expect("offer should be queued before the first Running heartbeat is acknowledged");
            }
        }

        if cancel_startup {
            // Keep the ACK blocked so the response must come from rollback.
            env.trigger_stopping().await;
            let (status, _, response) = response.await;
            assert_eq!(
                (status, &response["disposition"]),
                (200, &json!("rejected"))
            );
            env.handle.unblock_heartbeats();
        } else {
            env.handle.unblock_heartbeats();
            let (status, _, response) = response.await;
            assert_eq!(
                (status, &response["disposition"]),
                (200, &json!("accepted"))
            );
            let completion = env
                .handle
                .wait_completion(run_id, Duration::from_secs(5))
                .await
                .expect("the original offer should execute after startup acknowledgment");
            assert_eq!(completion.exit_code, 0);
        }
        peer.shutdown().await;
        shutdown(&env, runner).await;
        wait_status_mode(&status, "stopped", Duration::from_secs(5)).await;
        assert_eq!(
            env.handle.completions.lock().unwrap().len(),
            usize::from(!cancel_startup)
        );
        assert!(env.run_registry.handle(run_id).await.is_none());
        assert!(!socket.exists());
    }
}

#[tokio::test]
async fn supplied_http_caller_disconnect_does_not_cancel_accepted_execution() {
    let gate = sandbox_mock::MockLifecycleGate::new();
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.set_wait_process_lifecycle_gate(gate.clone());
    let (mut config, env) = mock_run_config_with_overrides(test_profiles(), 8, 32768, 4, overrides);
    config.provider.provider = Arc::new(SuppliedProvider(config.provider.provider.clone(), None));
    let peer = super::startup::configure_public_ingress(&mut config).await;
    let identity = config.runner.identity;
    let socket = config
        .paths
        .home
        .ingress_dir()
        .join(format!("{}.sock", identity.runner_id()));
    let runner = tokio::spawn(run(config));
    peer.wait_connected().await;
    peer.allow_health();
    wait_status_mode(
        &env._temp_dir.path().join("status.json"),
        "running",
        Duration::from_secs(5),
    )
    .await;
    let run_id = RunId::new_v4();
    let body = envelope(&env, identity, run_id).to_string();
    let stream = send_dispatch(&socket, identity, run_id, &body).await;
    // Observe real executor entry, then discard the unread HTTP response.
    gate.wait_entered(1, Duration::from_secs(5)).await.unwrap();
    drop(stream);
    assert_eq!(
        client(&socket, identity, run_id, &body).await.2["disposition"],
        "accepted"
    );
    assert!(
        !env.run_registry
            .handle(run_id)
            .await
            .unwrap()
            .is_cancelled()
    );
    gate.release_one();
    assert_eq!(
        env.handle
            .wait_completion(run_id, Duration::from_secs(10))
            .await
            .unwrap()
            .exit_code,
        0
    );
    assert_eq!(env.handle.completions.lock().unwrap().len(), 1);
    peer.shutdown().await;
    shutdown(&env, runner).await;
}

#[tokio::test]
async fn supplied_http_activation_panic_uses_existing_terminal_recovery() {
    assert_supplied_panic(OuterJobPanicPoint::JobActivation).await;
}

#[tokio::test]
async fn supplied_http_finalizing_preparation_panic_completes_once_without_a_sandbox() {
    assert_supplied_panic(OuterJobPanicPoint::AcceptedWithoutSandbox).await;
}

async fn assert_supplied_panic(point: OuterJobPanicPoint) {
    let (mut config, env) = mock_run_config(test_profiles(), 2, 4096, 1);
    config.test_hooks.outer_job_panic = Some(point);
    config.provider.provider = Arc::new(SuppliedProvider(config.provider.provider.clone(), None));
    let source = RunId::new_v4();
    let producer = (point == OuterJobPanicPoint::AcceptedWithoutSandbox)
        .then(|| finalizing_producer(&env, source, "thread:finalizing-panic"));
    let budget = config.capacity.budget.clone();
    let peer = super::startup::configure_public_ingress(&mut config).await;
    let identity = config.runner.identity;
    let socket = config
        .paths
        .home
        .ingress_dir()
        .join(format!("{}.sock", identity.runner_id()));
    let runner = tokio::spawn(run(config));
    peer.wait_connected().await;
    peer.allow_health();
    wait_status_mode(
        &env._temp_dir.path().join("status.json"),
        "running",
        Duration::from_secs(5),
    )
    .await;
    let run_id = RunId::new_v4();
    let mut supplied = envelope(&env, identity, run_id);
    if producer.is_some() {
        supplied["executionContext"]["reuseKey"] = json!("thread:finalizing-panic");
        supplied["executionContext"]["continueSession"] = json!(true);
    }
    let body = supplied.to_string();
    let stream = send_dispatch(&socket, identity, run_id, &body).await;
    let live_runner = if producer.is_some() {
        // Finalizing preparation runs in its own task. Its panic must settle
        // the original Run while the reactor keeps serving other work.
        let (status, _, response) = read_dispatch_response(stream).await;
        assert_eq!(
            (status, &response["disposition"]),
            (200, &json!("accepted")),
            "finalizing successor did not reach activation: {response}"
        );
        Some(runner)
    } else {
        assert!(
            tokio::time::timeout(Duration::from_secs(10), runner)
                .await
                .unwrap()
                .unwrap_err()
                .is_panic()
        );
        None
    };
    let completion = env
        .handle
        .wait_completion(run_id, Duration::from_secs(5))
        .await
        .unwrap();
    assert_eq!(
        completion.error.as_deref(),
        Some(if producer.is_some() {
            "runner panicked while preparing a finalizing successor"
        } else {
            "job activation setup panicked"
        })
    );
    assert_eq!(completion.sandbox_id, None);
    assert_eq!(env.handle.completions.lock().unwrap().len(), 1);
    wait_cancel_token_removed(&env.run_registry, run_id, Duration::from_secs(5)).await;
    wait_budget_count(&budget, 0, Duration::from_secs(5)).await;
    peer.shutdown().await;
    if let Some(runner) = live_runner {
        assert!(!runner.is_finished());
        shutdown(&env, runner).await;
    } else {
        env.shutdown_startup_api().await;
    }
}

#[tokio::test]
async fn supplied_http_returns_429_before_body_intake_and_retries_after_slot_recovery() {
    let (mut config, env) = mock_run_config(test_profiles(), 32, 65536, 16);
    let peer = super::startup::configure_public_ingress(&mut config).await;
    let identity = config.runner.identity;
    let socket = config
        .paths
        .home
        .ingress_dir()
        .join(format!("{}.sock", identity.runner_id()));
    env.handle.block_claims();
    let runner = tokio::spawn(run(config));
    peer.wait_connected().await;
    peer.allow_health();
    wait_status_mode(
        &env._temp_dir.path().join("status.json"),
        "running",
        Duration::from_secs(5),
    )
    .await;
    let local_runs: Vec<_> = (0..4).map(|_| RunId::new_v4()).collect();
    for &id in &local_runs {
        push_job(&env, id, "vm0/default", Some(minimal_context(id)));
    }
    assert!(
        env.handle
            .wait_claim_in_flight(4, Duration::from_secs(5))
            .await
    );
    let run_id = RunId::new_v4();
    let body = envelope(&env, identity, run_id).to_string();
    let mut stream = tokio::net::UnixStream::connect(&socket).await.unwrap();
    // Withhold the body: a busy receiver must answer from headers alone,
    // without waiting for either an acceptance slot or the upload deadline.
    stream.write_all(format!("POST /runners/{}/control/runs/{run_id}/dispatch HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n", identity.runner_id(), body.len()).as_bytes()).await.unwrap();
    let mut bytes = Vec::new();
    tokio::time::timeout(Duration::from_secs(1), stream.read_to_end(&mut bytes))
        .await
        .expect("full intake must answer without waiting for a slot or request body")
        .unwrap();
    let response = String::from_utf8(bytes).unwrap();
    let (head, response_body) = response.split_once("\r\n\r\n").unwrap();
    assert!(head.starts_with("HTTP/1.1 429 "));
    assert!(!head.to_ascii_lowercase().contains("retry-after:"));
    assert_eq!(
        serde_json::from_str::<Value>(response_body).unwrap()["disposition"],
        "busy"
    );
    assert!(env.run_registry.handle(run_id).await.is_none());
    env.handle.unblock_claims();
    for id in local_runs {
        assert_eq!(
            env.handle
                .wait_completion(id, Duration::from_secs(10))
                .await
                .unwrap()
                .exit_code,
            0
        );
    }
    // Identical retry becomes admissible; 429 did not install a permanent rejection.
    assert_eq!(
        client(&socket, identity, run_id, &body).await.2["disposition"],
        "accepted"
    );
    assert_eq!(
        env.handle
            .wait_completion(run_id, Duration::from_secs(10))
            .await
            .unwrap()
            .exit_code,
        0
    );
    assert_eq!(env.handle.claim_candidates().len(), 4);
    peer.shutdown().await;
    shutdown(&env, runner).await;
}

#[tokio::test]
async fn supplied_http_reclaims_idle_budget_and_keeps_cancellation_through_drain() {
    let gate = sandbox_mock::MockLifecycleGate::new();
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.set_wait_process_lifecycle_gate(gate.clone());
    let (mut config, env) = mock_run_config_with_overrides(test_profiles(), 2, 4096, 1, overrides);
    let budget = config.capacity.budget.clone();
    seed_idle_pool(
        &env.idle_pool,
        &budget,
        "unrelated-idle",
        "vm0/default",
        2,
        4096,
    )
    .await;
    let peer = super::startup::configure_public_ingress(&mut config).await;
    let identity = config.runner.identity;
    let socket = config
        .paths
        .home
        .ingress_dir()
        .join(format!("{}.sock", identity.runner_id()));
    let runner = tokio::spawn(run(config));
    peer.wait_connected().await;
    peer.allow_health();
    wait_status_mode(
        &env._temp_dir.path().join("status.json"),
        "running",
        Duration::from_secs(5),
    )
    .await;
    let run_id = RunId::new_v4();
    let body = envelope(&env, identity, run_id).to_string();
    assert_eq!(
        client(&socket, identity, run_id, &body).await.2["disposition"],
        "accepted"
    );
    gate.wait_entered(1, Duration::from_secs(5)).await.unwrap();
    env.drain();
    wait_status_mode(
        &env._temp_dir.path().join("status.json"),
        "draining",
        Duration::from_secs(5),
    )
    .await;
    let rejected = RunId::new_v4();
    assert_eq!(
        client(
            &socket,
            identity,
            rejected,
            &envelope(&env, identity, rejected).to_string()
        )
        .await
        .2["disposition"],
        "rejected"
    );
    let handle = env.run_registry.handle(run_id).await.unwrap();
    handle.request_hard_cancellation().await;
    gate.release_one();
    let completion = env
        .handle
        .wait_completion(run_id, Duration::from_secs(10))
        .await
        .unwrap();
    assert_ne!(completion.exit_code, 0);
    peer.shutdown().await;
    shutdown(&env, runner).await;
    wait_cancel_token_removed(&env.run_registry, run_id, Duration::from_secs(5)).await;
    wait_budget_count(&budget, 0, Duration::from_secs(5)).await;
}

async fn client(
    socket: &Path,
    identity: RunnerProcessIdentity,
    run_id: RunId,
    body: &str,
) -> (u16, String, Value) {
    read_dispatch_response(send_dispatch(socket, identity, run_id, body).await).await
}

async fn send_dispatch(
    socket: &Path,
    identity: RunnerProcessIdentity,
    run_id: RunId,
    body: &str,
) -> tokio::net::UnixStream {
    let mut stream = tokio::net::UnixStream::connect(socket).await.unwrap();
    stream.write_all(format!("POST /runners/{}/control/runs/{run_id}/dispatch HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}", identity.runner_id(), body.len()).as_bytes()).await.unwrap();
    stream
}

async fn read_dispatch_response(mut stream: tokio::net::UnixStream) -> (u16, String, Value) {
    let mut bytes = Vec::new();
    tokio::time::timeout(Duration::from_secs(15), stream.read_to_end(&mut bytes))
        .await
        .unwrap()
        .unwrap();
    let response = String::from_utf8(bytes).unwrap();
    let (head, body) = response.split_once("\r\n\r\n").unwrap();
    (
        head.split_whitespace().nth(1).unwrap().parse().unwrap(),
        head.to_owned(),
        serde_json::from_str(body).unwrap_or(Value::Null),
    )
}

#[tokio::test]
async fn supplied_http_executes_once_and_survives_caddy_loss_and_changed_replays() {
    let gate = sandbox_mock::MockLifecycleGate::new();
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.set_wait_process_lifecycle_gate(gate.clone());
    let (mut config, env) = mock_run_config_with_overrides(test_profiles(), 8, 32768, 4, overrides);
    let budget = config.capacity.budget.clone();
    let peer = super::startup::configure_public_ingress(&mut config).await;
    let identity = config.runner.identity;
    let socket = config
        .paths
        .home
        .ingress_dir()
        .join(format!("{}.sock", identity.runner_id()));
    let runner = tokio::spawn(run(config));
    peer.wait_connected().await;
    peer.allow_health();
    wait_status_mode(
        &env._temp_dir.path().join("status.json"),
        "running",
        Duration::from_secs(5),
    )
    .await;

    let run_id = RunId::new_v4();
    let mut input = envelope(&env, identity, run_id);
    input["futureDispatchMetadata"] = json!({"version": 1});
    let body = input.to_string();
    let (first, second) = tokio::join!(
        client(&socket, identity, run_id, &body),
        client(&socket, identity, run_id, &body)
    );
    for response in [first, second] {
        assert_eq!(response.0, 200);
        assert_eq!(response.2["disposition"], "accepted");
        assert_eq!(response.2["runId"], run_id.to_string());
        assert_eq!(response.2["runnerId"], identity.runner_id().to_string());
    }
    gate.wait_entered(1, Duration::from_secs(5)).await.unwrap();
    peer.shutdown().await;
    let handle = env.run_registry.handle(run_id).await.unwrap();
    assert!(!handle.is_cancelled());
    let mut changed = input.clone();
    changed["futureDispatchMetadata"]["version"] = json!(2);
    assert_eq!(
        client(&socket, identity, run_id, &changed.to_string())
            .await
            .2["disposition"],
        "conflict"
    );
    let mut changed = input;
    changed["executionContext"]["prompt"] = json!("replacement input");
    assert_eq!(
        client(&socket, identity, run_id, &changed.to_string())
            .await
            .2["disposition"],
        "conflict"
    );
    // A replacement TLS proxy reaches the unchanged process and replays custody.
    let peer = PublicIngress::start(socket.clone()).await;
    peer.allow_health();
    let response = peer
        .client
        .post(format!(
            "https://{HOST}/runners/{}/control/runs/{run_id}/dispatch",
            identity.runner_id()
        ))
        .bearer_auth(TOKEN)
        .header("content-type", "application/json")
        .body(body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(
        response.json::<Value>().await.unwrap()["disposition"],
        "accepted"
    );
    gate.release_one();
    assert_eq!(
        env.handle
            .wait_completion(run_id, Duration::from_secs(10))
            .await
            .unwrap()
            .exit_code,
        0
    );
    wait_cancel_token_removed(&env.run_registry, run_id, Duration::from_secs(5)).await;
    assert_eq!(
        client(&socket, identity, run_id, &body).await.2["disposition"],
        "accepted"
    );
    assert_eq!(env.handle.completions.lock().unwrap().len(), 1);
    peer.shutdown().await;
    shutdown(&env, runner).await;
    wait_budget_count(&budget, 0, Duration::from_secs(5)).await;
}

#[tokio::test]
async fn supplied_http_rejects_profile_and_resource_refusal_without_leaking_ownership() {
    let (mut config, env) = mock_run_config(test_profiles(), 2, 4096, 1);
    let budget = config.capacity.budget.clone();
    let peer = super::startup::configure_public_ingress(&mut config).await;
    let identity = config.runner.identity;
    let socket = config
        .paths
        .home
        .ingress_dir()
        .join(format!("{}.sock", identity.runner_id()));
    let runner = tokio::spawn(run(config));
    peer.wait_connected().await;
    peer.allow_health();
    wait_status_mode(
        &env._temp_dir.path().join("status.json"),
        "running",
        Duration::from_secs(5),
    )
    .await;
    let run_id = RunId::new_v4();
    let mut body = envelope(&env, identity, run_id);
    body["profile"] = json!("unknown-profile");
    let body = body.to_string();
    assert_eq!(
        client(&socket, identity, run_id, &body).await.2["disposition"],
        "rejected"
    );
    assert_eq!(
        client(&socket, identity, run_id, &body).await.2["disposition"],
        "rejected"
    );
    assert!(env.run_registry.handle(run_id).await.is_none());
    let lease = ResourceBudget::try_reserve_lease(&budget, 2, 4096).unwrap();
    let full_run = RunId::new_v4();
    let body = envelope(&env, identity, full_run).to_string();
    assert_eq!(
        client(&socket, identity, full_run, &body).await.2["disposition"],
        "rejected"
    );
    drop(lease);
    assert_eq!(
        client(&socket, identity, full_run, &body).await.2["disposition"],
        "rejected",
        "resource recovery does not alter a recorded rejection"
    );
    assert!(env.run_registry.handle(full_run).await.is_none());
    assert!(env.handle.completions.lock().unwrap().is_empty());
    peer.shutdown().await;
    shutdown(&env, runner).await;
    wait_budget_count(&budget, 0, Duration::from_secs(5)).await;
}
