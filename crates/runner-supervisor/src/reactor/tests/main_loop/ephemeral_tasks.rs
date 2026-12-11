use std::os::unix::fs::PermissionsExt;

use api_contracts::generated::constants::runners::HEARTBEAT_GENERATION_HEADER;
use sandbox::ExecResult;
use sandbox_mock::{MockLifecycleGate, MockSandboxOverrides};
use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{UnixListener, UnixStream};
use tokio_util::task::AbortOnDropHandle;
use uuid::Uuid;

use super::super::super::*;
use super::super::support::{
    MockRunEnv, mock_run_config_with_overrides, seed_idle_pool, test_profiles,
    wait_heartbeat_matching_after, wait_status_mode,
};
use super::startup::configure_public_ingress;
use crate::ingress::test_support::{HOST, PublicIngress, TOKEN};

const WAIT: Duration = Duration::from_secs(5);
const HEADER_FIXTURE: &str = "Bearer test-fixture";

struct ControlCall {
    stream: UnixStream,
    request: Value,
}

impl ControlCall {
    async fn receive(listener: &UnixListener, method: &str) -> Self {
        tokio::time::timeout(WAIT, async {
            let (mut stream, _) = listener.accept().await.unwrap();
            let size = stream.read_u32().await.unwrap();
            let mut bytes = vec![0; size as usize];
            stream.read_exact(&mut bytes).await.unwrap();
            let request: Value = serde_json::from_slice(&bytes).unwrap();
            assert_eq!(request["method"], method);
            Self { stream, request }
        })
        .await
        .unwrap()
    }

    async fn respond(mut self, data: Value) {
        let response = serde_json::to_vec(&json!({
            "requestId": self.request["requestId"],
            "generation": self.request["generation"],
            "type": "result", "data": data,
        }))
        .unwrap();
        self.stream.write_u32(response.len() as u32).await.unwrap();
        self.stream.write_all(&response).await.unwrap();
        self.stream.shutdown().await.unwrap();
    }
}

struct Harness {
    runner: AbortOnDropHandle<RunnerResult<()>>,
    env: MockRunEnv,
    ingress: PublicIngress,
    control: UnixListener,
    crash: mpsc::Sender<()>,
    identity: RunnerProcessIdentity,
    budget: Arc<ResourceBudget>,
}

impl Harness {
    async fn start(overrides: Arc<MockSandboxOverrides>) -> Self {
        let (config, env) = mock_run_config_with_overrides(test_profiles(), 8, 32768, 2, overrides);
        Self::start_configured(config, env).await
    }

    async fn start_configured(mut config: RunConfig, env: MockRunEnv) -> Self {
        config.capacity.max_concurrent_ephemeral = 1;
        config.orphan_reap.process_discovery = Some(OrphanReapProcessDiscovery {
            firecrackers: Arc::new(Vec::new()),
            proc_scan_complete: true,
            incomplete_for_current_runner: false,
        });
        let budget = config.capacity.budget.clone();
        let ingress = configure_public_ingress(&mut config).await;
        let identity = config.runner.identity;
        let dir = config.paths.base_dir.join("ephemeral-control");
        std::fs::create_dir(&dir).unwrap();
        std::fs::set_permissions(&dir, std::fs::Permissions::from_mode(0o700)).unwrap();
        let control = UnixListener::bind(dir.join("control.sock")).unwrap();
        config.proxy.mitm.set_control_directory_for_test(dir);
        let (crash, rx) = mpsc::channel(1);
        config.proxy.mitm_crash_rx = rx;
        let runner = AbortOnDropHandle::new(tokio::spawn(run(config)));
        ControlCall::receive(&control, "catalog.warm")
            .await
            .respond(json!({
                "state": "unavailable", "file": null, "reason": "cache_path_missing",
            }))
            .await;
        ingress.wait_connected().await;
        ingress.allow_health();
        let harness = Self {
            runner,
            env,
            ingress,
            control,
            crash,
            identity,
            budget,
        };
        harness.wait_mode("running").await;
        harness
    }

    async fn wait_mode(&self, mode: &str) {
        wait_status_mode(&self.env._temp_dir.path().join("status.json"), mode, WAIT).await;
    }

    fn request(&self, task_id: Uuid) -> AbortOnDropHandle<reqwest::Response> {
        self.ingress.allow_health();
        let request = self
            .ingress
            .client
            .post(format!(
                "https://{HOST}/runners/{}/control/ephemeral-tasks",
                self.identity.runner_id()
            ))
            .bearer_auth(TOKEN)
            .header(
                HEARTBEAT_GENERATION_HEADER,
                self.identity.heartbeat_generation(),
            )
            .json(&json!({
                "taskId": task_id, "limits": {"timeoutMs": 1000},
                "workload": {"argv": ["/usr/bin/true"]},
                "egress": {"rules": [{
                    "scheme": "https", "host": "api.example.com", "methods": ["GET"],
                    "pathPrefixes": ["/v1/usage"],
                    "injectHeaders": {"Authorization": HEADER_FIXTURE},
                }]},
            }));
        AbortOnDropHandle::new(tokio::spawn(async move { request.send().await.unwrap() }))
    }

    async fn register(&self, task_id: Uuid, response: &mut AbortOnDropHandle<reqwest::Response>) {
        let register = tokio::select! {
            call = ControlCall::receive(&self.control, "ephemeral.register") => call,
            reply = response => panic!("ephemeral request ended before registration: {:?}", reply.unwrap().status()),
        };
        let params = &register.request["params"];
        assert_eq!(params["taskId"], task_id.to_string());
        assert_eq!(params["clientIp"], "10.0.0.1");
        assert_eq!(params["ttlMs"], 16_000);
        assert_eq!(
            params["egress"]["rules"][0]["injectHeaders"]["authorization"],
            HEADER_FIXTURE
        );
        register
            .respond(json!({
                "registered": true, "taskId": task_id, "clientIp": "10.0.0.1",
            }))
            .await;
    }

    async fn unregister(&self, task_id: Uuid) -> ControlCall {
        let call = ControlCall::receive(&self.control, "ephemeral.unregister").await;
        assert_eq!(
            call.request["params"],
            json!({"taskId": task_id, "clientIp": "10.0.0.1"})
        );
        call
    }

    async fn finish(self) {
        tokio::time::timeout(WAIT, self.runner)
            .await
            .unwrap()
            .unwrap()
            .unwrap();
        self.ingress.shutdown().await;
        self.env.shutdown_startup_api().await;
    }
}

fn workload_result(overrides: &MockSandboxOverrides, timed_out: bool) {
    let output = json!({
        "exitCode": if timed_out { None } else { Some(0) },
        "timedOut": timed_out, "stdout": "result", "stderr": "",
        "stdoutTruncated": false, "stderrTruncated": false,
        "files": [], "durationMs": 1,
    });
    overrides.add_exec_result_matcher(
        "guest-agent ephemeral-exec",
        ExecResult::new(0, serde_json::to_vec(&output).unwrap(), Vec::new()),
    );
}

#[tokio::test]
async fn a_full_parked_run_budget_does_not_block_ephemeral_admission_or_inflate_heartbeat() {
    let overrides = Arc::new(MockSandboxOverrides::new());
    let exec = MockLifecycleGate::new();
    overrides.set_exec_lifecycle_gate(exec.clone());
    workload_result(&overrides, false);
    let (mut config, env) = mock_run_config_with_overrides(test_profiles(), 8, 8192, 2, overrides);
    for reuse_key in ["first-parked", "second-parked"] {
        seed_idle_pool(
            &env.idle_pool,
            &config.capacity.budget,
            reuse_key,
            "vm0/default",
            2,
            4096,
        )
        .await;
    }
    assert!(!config.capacity.budget.can_afford(2, 4096));
    let (heartbeat, receiver) = mpsc::unbounded_channel();
    config.test_hooks.manual_routine_heartbeat_rx = Some(receiver);

    let harness = Harness::start_configured(config, env).await;
    let task_id = Uuid::new_v4();
    let mut response = harness.request(task_id);
    harness.register(task_id, &mut response).await;
    exec.wait_entered(1, WAIT).await.unwrap();
    assert_eq!(harness.budget.allocated(), (4, 8192, 2));

    let before = harness.env.handle.heartbeat_count();
    heartbeat.send(()).unwrap();
    assert!(
        wait_heartbeat_matching_after(&harness.env.handle, before, WAIT, |state| {
            state.running_count == 0
                && state.allocated_vcpu == 4
                && state.allocated_memory_mb == 8192
        })
        .await
    );

    exec.release_one();
    let unregister = harness.unregister(task_id).await;
    assert_eq!(harness.request(Uuid::new_v4()).await.unwrap().status(), 429);
    unregister
        .respond(json!({"removed": false, "egress": null}))
        .await;
    assert_eq!(response.await.unwrap().status(), 200);
    harness.env.trigger_stopping().await;
    harness.finish().await;
}

#[tokio::test]
async fn ephemeral_admission_reads_host_memory_before_creating_a_sandbox() {
    let overrides = Arc::new(MockSandboxOverrides::new());
    workload_result(&overrides, false);
    let harness = Harness::start(overrides.clone()).await;
    let meminfo = harness.env._temp_dir.path().join("meminfo");
    let next_meminfo = meminfo.with_extension("next");
    let below_watermark = format!("MemAvailable: {} kB\n", 8191 * 1024);
    for contents in [below_watermark.as_str(), "MemAvailable: malformed kB\n"] {
        tokio::fs::write(&next_meminfo, contents).await.unwrap();
        tokio::fs::rename(&next_meminfo, &meminfo).await.unwrap();
        assert_eq!(harness.request(Uuid::new_v4()).await.unwrap().status(), 429);
        assert!(overrides.create_configs().is_empty());
    }

    // At the watermark, one default sandbox and one foreground profile fit.
    tokio::fs::write(&next_meminfo, format!("MemAvailable: {} kB\n", 8192 * 1024))
        .await
        .unwrap();
    tokio::fs::rename(&next_meminfo, &meminfo).await.unwrap();
    let task_id = Uuid::new_v4();
    let mut response = harness.request(task_id);
    harness.register(task_id, &mut response).await;
    harness
        .unregister(task_id)
        .await
        .respond(json!({"removed": false, "egress": null}))
        .await;
    assert_eq!(response.await.unwrap().status(), 200);
    harness.env.trigger_stopping().await;
    harness.finish().await;
}

#[tokio::test]
async fn soft_drain_waits_for_ephemeral_kill_unregister_and_destroy() {
    let overrides = Arc::new(MockSandboxOverrides::new());
    let exec = MockLifecycleGate::new();
    let kill = MockLifecycleGate::new();
    let destroy = MockLifecycleGate::new();
    overrides.set_exec_lifecycle_gate(exec.clone());
    overrides.set_kill_lifecycle_gate(kill.clone());
    overrides.set_destroy_lifecycle_gate(destroy.clone());
    workload_result(&overrides, false);

    let harness = Harness::start(overrides.clone()).await;
    let task_id = Uuid::new_v4();
    let mut response = harness.request(task_id);
    harness.register(task_id, &mut response).await;
    exec.wait_entered(1, WAIT).await.unwrap();
    assert_eq!(harness.budget.allocated(), (0, 0, 0));
    assert_eq!(harness.request(Uuid::new_v4()).await.unwrap().status(), 429);
    let created = overrides.create_configs();
    assert_eq!(created.len(), 1);
    let home = created[0].home_drive.as_ref().unwrap();
    assert_eq!(home.size_mb, 24576);
    assert!(home.seed_image.is_none());
    assert_eq!(overrides.home_drive_mount_calls(), 0);
    let restores = overrides.guest_state_restore_calls();
    assert_eq!(restores.len(), 1);
    assert_eq!(restores[0].entropy_len, 256);

    harness.env.drain();
    harness.wait_mode("draining").await;
    assert_eq!(harness.request(Uuid::new_v4()).await.unwrap().status(), 503);
    exec.release_one();
    kill.wait_entered(1, WAIT).await.unwrap();
    assert_eq!(overrides.stop_call_count(), 0);
    assert_eq!(destroy.entered_count(), 0);
    kill.release_one();
    let unregister = harness.unregister(task_id).await;
    assert_eq!(destroy.entered_count(), 0);
    unregister
        .respond(json!({
            "removed": true, "egress": {"requests": [{
                "host": "api.example.com", "method": "GET", "path": "/v1/usage", "status": 200,
            }], "requestsTruncated": false, "deniedCount": 1},
        }))
        .await;
    destroy.wait_entered(1, WAIT).await.unwrap();
    harness.wait_mode("draining").await;
    destroy.release_one();
    let response = response.await.unwrap();
    assert_eq!(response.status(), 200);
    let calls = overrides.exec_calls();
    assert_eq!(calls.len(), 1);
    let guest_stdin = calls[0].stdin_bytes.as_deref().unwrap();
    let guest_request: Value = serde_json::from_slice(guest_stdin).unwrap();
    assert_eq!(guest_request["argv"], json!(["/usr/bin/true"]));
    assert!(guest_request.get("egress").is_none());
    assert!(!String::from_utf8_lossy(guest_stdin).contains(HEADER_FIXTURE));
    let body: Value = response.json().await.unwrap();
    assert_eq!(body["status"], "completed");
    assert_eq!(body["egress"]["requests"][0]["status"], 200);
    assert_eq!(body["egress"]["deniedCount"], 1);
    assert_eq!(harness.budget.allocated(), (0, 0, 0));
    harness.finish().await;
}

#[tokio::test]
async fn uncertain_kill_retains_the_slot_and_skips_unregister_until_absence() {
    for kill_panics in [true, false] {
        let overrides = Arc::new(MockSandboxOverrides::new());
        let kill = MockLifecycleGate::new();
        workload_result(&overrides, false);
        if kill_panics {
            overrides.push_kill_panic("synthetic kill panic");
        } else {
            overrides.set_kill_lifecycle_gate(kill.clone());
        }
        let harness = Harness::start(overrides).await;
        let task_id = Uuid::new_v4();
        let mut response = harness.request(task_id);
        harness.register(task_id, &mut response).await;
        if !kill_panics {
            kill.wait_entered(1, WAIT).await.unwrap();
            raw_http_test_support::clock::advance_timer_phase(Duration::from_secs(5)).await;
        }
        assert_eq!(
            tokio::time::timeout(WAIT, response)
                .await
                .unwrap()
                .unwrap()
                .status(),
            500
        );
        assert_eq!(harness.budget.allocated(), (0, 0, 0));
        assert_eq!(harness.request(Uuid::new_v4()).await.unwrap().status(), 429);

        harness.env.trigger_stopping().await;
        harness
            .unregister(task_id)
            .await
            .respond(json!({"removed": false, "egress": null}))
            .await;
        harness.finish().await;
    }
}

#[tokio::test]
async fn proxy_crash_cancels_work_and_shutdown_joins_teardown() {
    let overrides = Arc::new(MockSandboxOverrides::new());
    let exec = MockLifecycleGate::new();
    let kill = MockLifecycleGate::new();
    overrides.set_exec_lifecycle_gate(exec.clone());
    overrides.set_kill_lifecycle_gate(kill.clone());
    let harness = Harness::start(overrides).await;
    let task_id = Uuid::new_v4();
    let mut response = harness.request(task_id);
    harness.register(task_id, &mut response).await;
    exec.wait_entered(1, WAIT).await.unwrap();

    harness.crash.send(()).await.unwrap();
    kill.wait_entered(1, WAIT).await.unwrap();
    assert_eq!(harness.request(Uuid::new_v4()).await.unwrap().status(), 503);
    harness.env.trigger_stopping().await;
    harness.wait_mode("stopping").await;
    kill.release_one();
    harness
        .unregister(task_id)
        .await
        .respond(json!({"removed": false, "egress": null}))
        .await;
    assert_eq!(response.await.unwrap().status(), 500);
    harness.finish().await;
}

#[tokio::test]
async fn proxy_crash_cancels_create_without_starting_a_vm() {
    let overrides = Arc::new(MockSandboxOverrides::new());
    let create = MockLifecycleGate::new();
    let start = MockLifecycleGate::new();
    overrides.set_create_lifecycle_gate(create.clone());
    overrides.set_start_lifecycle_gate(start.clone());
    let harness = Harness::start(overrides.clone()).await;
    let response = harness.request(Uuid::new_v4());
    create.wait_entered(1, WAIT).await.unwrap();
    assert_eq!(harness.request(Uuid::new_v4()).await.unwrap().status(), 429);

    harness.crash.send(()).await.unwrap();
    assert_eq!(
        tokio::time::timeout(WAIT, response)
            .await
            .unwrap()
            .unwrap()
            .status(),
        500
    );
    assert_eq!(start.entered_count(), 0);
    assert_eq!(overrides.kill_call_count(), 0);
    harness.env.trigger_stopping().await;
    harness.finish().await;
}

#[tokio::test]
async fn proxy_crash_cancels_start_and_restore_with_kill_before_destroy() {
    for during_restore in [false, true] {
        let overrides = Arc::new(MockSandboxOverrides::new());
        let preparation = MockLifecycleGate::new();
        let kill = MockLifecycleGate::new();
        if during_restore {
            overrides.set_guest_state_restore_lifecycle_gate(preparation.clone());
        } else {
            overrides.set_start_lifecycle_gate(preparation.clone());
        }
        overrides.set_kill_lifecycle_gate(kill.clone());
        let harness = Harness::start(overrides.clone()).await;
        let response = harness.request(Uuid::new_v4());
        preparation.wait_entered(1, WAIT).await.unwrap();
        harness.crash.send(()).await.unwrap();

        kill.wait_entered(1, WAIT).await.unwrap();
        assert_eq!(overrides.stop_call_count(), 0);
        assert_eq!(overrides.destroy_call_count(), 0);
        kill.release_one();
        assert_eq!(
            tokio::time::timeout(WAIT, response)
                .await
                .unwrap()
                .unwrap()
                .status(),
            500
        );
        assert!(overrides.exec_calls().is_empty());
        assert_eq!(overrides.destroy_call_count(), 1);
        harness.env.trigger_stopping().await;
        harness.finish().await;
    }
}

#[tokio::test]
async fn proxy_crash_cancels_register_but_holds_the_address_after_an_absent_receipt() {
    let overrides = Arc::new(MockSandboxOverrides::new());
    let kill = MockLifecycleGate::new();
    let destroy = MockLifecycleGate::new();
    overrides.set_kill_lifecycle_gate(kill.clone());
    overrides.set_destroy_lifecycle_gate(destroy.clone());
    let harness = Harness::start(overrides.clone()).await;
    let task_id = Uuid::new_v4();
    // Measure from before the request so the ordinary five-second register
    // timeout cannot satisfy the cancellation assertion.
    let cancel_deadline = tokio::time::Instant::now() + Duration::from_secs(4);
    let response = harness.request(task_id);
    let mut register = ControlCall::receive(&harness.control, "ephemeral.register").await;
    assert_eq!(register.request["params"]["taskId"], task_id.to_string());
    harness.crash.send(()).await.unwrap();

    tokio::time::timeout_at(cancel_deadline, kill.wait_entered(1, WAIT))
        .await
        .expect("cancellation must interrupt the register wait")
        .unwrap();
    let receipt_close = tokio::time::timeout(WAIT, register.stream.read_u8())
        .await
        .unwrap()
        .unwrap_err();
    assert_eq!(receipt_close.kind(), std::io::ErrorKind::UnexpectedEof);
    assert_eq!(destroy.entered_count(), 0);
    kill.release_one();
    harness
        .unregister(task_id)
        .await
        .respond(json!({"removed": false, "egress": null}))
        .await;
    assert_eq!(
        tokio::time::timeout(WAIT, response)
            .await
            .unwrap()
            .unwrap()
            .status(),
        500
    );
    assert!(overrides.exec_calls().is_empty());
    assert_eq!(destroy.entered_count(), 0);

    harness.env.trigger_stopping().await;
    destroy.wait_entered(1, WAIT).await.unwrap();
    destroy.release_one();
    harness.finish().await;
}

#[tokio::test]
async fn lost_unregister_keeps_the_address_and_capacity_owned_until_shutdown() {
    let overrides = Arc::new(MockSandboxOverrides::new());
    workload_result(&overrides, true);
    let destroy = MockLifecycleGate::new();
    overrides.set_destroy_lifecycle_gate(destroy.clone());
    let harness = Harness::start(overrides).await;
    let task_id = Uuid::new_v4();
    let mut response = harness.request(task_id);
    harness.register(task_id, &mut response).await;
    drop(harness.unregister(task_id).await);
    let response = response.await.unwrap();
    assert_eq!(response.status(), 200);
    let body: Value = response.json().await.unwrap();
    assert_eq!(body["status"], "timed_out");
    assert!(body["egress"].is_null());
    assert_eq!(destroy.entered_count(), 0);
    assert_eq!(harness.request(Uuid::new_v4()).await.unwrap().status(), 429);

    harness.env.trigger_stopping().await;
    harness
        .unregister(task_id)
        .await
        .respond(json!({"removed": false, "egress": null}))
        .await;
    destroy.wait_entered(1, WAIT).await.unwrap();
    destroy.release_one();
    harness.finish().await;
}

#[tokio::test]
async fn an_absent_entry_cannot_release_the_address_after_a_lost_register_receipt() {
    let overrides = Arc::new(MockSandboxOverrides::new());
    let destroy = MockLifecycleGate::new();
    overrides.set_destroy_lifecycle_gate(destroy.clone());
    let harness = Harness::start(overrides.clone()).await;
    let task_id = Uuid::new_v4();
    let response = harness.request(task_id);
    let register = ControlCall::receive(&harness.control, "ephemeral.register").await;
    assert_eq!(register.request["params"]["taskId"], task_id.to_string());
    drop(register);
    harness
        .unregister(task_id)
        .await
        .respond(json!({"removed": false, "egress": null}))
        .await;
    assert_eq!(response.await.unwrap().status(), 500);
    assert!(overrides.exec_calls().is_empty());
    assert_eq!(destroy.entered_count(), 0);
    assert_eq!(harness.request(Uuid::new_v4()).await.unwrap().status(), 429);

    harness.env.trigger_stopping().await;
    destroy.wait_entered(1, WAIT).await.unwrap();
    destroy.release_one();
    harness.finish().await;
}
