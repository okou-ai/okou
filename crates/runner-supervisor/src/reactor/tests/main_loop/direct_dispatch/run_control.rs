use super::*;
use api_contracts::generated::constants::runners::HEARTBEAT_GENERATION_HEADER;
use httpmock::MockServer;
use runner_provider::{
    ApiProvider, ApiProviderConfig, BrowserControl, BrowserInvalidation,
    BuiltinFirewallCatalogCachePaths, HttpClient, HttpClientConfig,
};

const WAIT: Duration = Duration::from_secs(5);

struct Browser(RunId);

impl BrowserControl for Browser {
    fn invalidate(&self, run: RunId, scope: BrowserInvalidation) -> bool {
        // Report backpressure for this binding so a missing handler cannot pass.
        (run, scope) != (self.0, BrowserInvalidation::Run)
    }
}

async fn control(
    socket: &Path,
    identity: RunnerProcessIdentity,
    action: &str,
    body: Value,
) -> Value {
    let mut stream = tokio::net::UnixStream::connect(socket).await.unwrap();
    let body = body.to_string();
    let request = format!(
        "POST /runners/{}/control/runs/{action} HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {TOKEN}\r\n{HEARTBEAT_GENERATION_HEADER}: {}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}",
        identity.runner_id(),
        identity.heartbeat_generation(),
        body.len()
    );
    stream.write_all(request.as_bytes()).await.unwrap();
    let (status, _, response) = read_dispatch_response(stream).await;
    assert_eq!(status, 200, "{action}");
    response
}

#[tokio::test]
async fn fresh_api_runner_keeps_http_controls_during_drain_without_a_subscription() {
    let gate = sandbox_mock::MockLifecycleGate::new();
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.set_wait_process_lifecycle_gate(gate.clone());
    let (mut config, env) =
        mock_run_config_with_overrides(test_profiles(), 2, 4096, 1, overrides.clone());
    let identity = config.runner.identity;
    let run_id = RunId::new_v4();
    let root = env._temp_dir.path();
    let api = MockServer::start();
    let tokens = api.mock(|when, then| {
        when.path("/api/runners/realtime/token");
        then.status(403);
    });
    let catalog = api.mock(|when, then| {
        when.path("/api/runners/builtin-firewalls");
        then.status(200).json_body(json!({
            "catalogDigest": format!("sha256:{}", "a".repeat(64)),
            "catalogVersion": "control-test",
            "firewalls": {"slack": {"name": "slack", "apis": [{
                "id": "", "base": "https://api.example.com", "auth": {"headers": {}},
                "permissions": [{"name": "read", "rules": ["GET /items"]}]
            }]}}
        }));
    });
    api.mock(|when, then| {
        when.path(format!("/api/runners/runs/{run_id}/cancellation"));
        then.status(200).json_body(json!({
            "protocolVersion": 1, "state": "present", "runId": run_id, "mode": null
        }));
    });
    let input_path = format!("/api/runners/runs/{run_id}/steerable-inputs/next");
    let empty = api.mock(|when, then| {
        when.path(&input_path);
        then.status(200).json_body(json!({"input": null}));
    });
    let event = uuid::Uuid::new_v4().to_string();
    let pending = api.mock(|when, then| {
        when.path(&input_path);
        then.status(200)
            .json_body(json!({"input":{"eventId":event,"prompt":"during drain"}}));
    });
    let target = json!({"kind":"builtin","connectorSlug":"slack"});
    let policy = json!({"allow":[],"deny":[],"ask":[],"unknownPolicy":"ask"});
    let updated = uuid::Uuid::new_v4().to_string();
    let sync = api.mock(|when, then| {
        when.path(format!("/api/runners/runs/{run_id}/connector-runtime/sync"));
        then.status(200).json_body(json!({"results":[{
            "target":target, "state":"available", "networkPolicy":policy,
            "accountBinding":{"connectionId":updated,"baseUrlVars":{}}
        }]}));
    });
    for path in ["/api/runners/heartbeat", "/api/webhooks/run/complete"] {
        api.mock(|when, then| {
            when.path(path);
            then.status(200);
        });
    }

    let provider = ApiProvider::new(
        HttpClient::new(HttpClientConfig {
            api_url: api.base_url(),
            vercel_bypass: None,
            client_session_id: "drain-control".into(),
            runner_version: env!("CARGO_PKG_VERSION"),
        })
        .unwrap(),
        TOKEN.into(),
        ApiProviderConfig {
            browser_control: Some(Arc::new(Browser(run_id))),
            runner_identity: identity,
            group: "vm0/default".into(),
        },
        BuiltinFirewallCatalogCachePaths {
            cache_path: root.join("catalog.json"),
            lock_path: root.join("catalog.lock"),
        },
        env.cancel.clone(),
        env.cancel_tokens.clone(),
    );
    Arc::get_mut(&mut config.exec_config)
        .unwrap()
        .connector_runtime_sync = Some(provider.connector_runtime_sync_handle());
    config.provider.provider = provider;
    let peer = super::super::startup::configure_public_ingress(&mut config).await;
    let socket = config
        .paths
        .home
        .ingress_dir()
        .join(format!("{}.sock", identity.runner_id()));
    let runner = tokio::spawn(run(config));
    peer.wait_connected().await;
    peer.allow_health();
    wait_status_mode(&root.join("status.json"), "running", WAIT).await;
    catalog.assert_calls(1);
    tokens.assert_calls(0);

    let mut body = envelope(&env, identity, run_id);
    let context = &mut body["executionContext"];
    context["reuseKey"] = json!("thread:test");
    let initial = uuid::Uuid::new_v4();
    context["connectorRuntimeTargets"] =
        json!([{"kind":"builtin","connectorSlug":"slack","sourceId":initial}]);
    context["firewalls"] = json!([{"kind":"builtin","name":"slack","sourceId":initial}]);
    context["networkPolicies"] = json!({"slack":policy});
    assert_eq!(
        client(&socket, identity, run_id, &body.to_string()).await.2["disposition"],
        "accepted"
    );
    gate.wait_entered(1, WAIT).await.unwrap();
    tokio::time::timeout(WAIT, async {
        while empty.calls_async().await == 0 {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    empty.delete_async().await;
    env.drain();
    wait_status_mode(&root.join("status.json"), "draining", WAIT).await;

    let post = |action, body| control(&socket, identity, action, body);
    let accepted = json!({"unresolvedRunIds":[]});
    assert_eq!(
        post(
            "browser/invalidate",
            json!({"runIds":[run_id],"instanceId":null})
        )
        .await,
        json!({"unresolvedRunIds":[run_id]})
    );
    assert_eq!(
        post("active-input", json!({"runIds":[run_id]})).await,
        accepted
    );
    assert!(overrides.wait_for_process_control_calls(1, WAIT).await);
    assert_eq!(overrides.process_control_calls()[0].message_id, event);
    pending.assert_calls(1);
    assert_eq!(
        post(
            "connector-runtime/wake",
            json!({"runIds":[run_id],"targets":[target]})
        )
        .await,
        accepted
    );
    tokio::time::timeout(WAIT, async {
        loop {
            for write in overrides.private_write_file_calls() {
                if let Ok(value) = serde_json::from_slice::<Value>(&write.content)
                    && value["targets"][0]["connectionId"] == updated
                {
                    return;
                }
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("updated connector account must reach the Guest");
    sync.assert_calls(1);

    let handle = env.cancel_tokens.handle(run_id).await.unwrap();
    assert_eq!(
        post("cancel", json!({"runIds":[run_id],"mode":"hard"})).await,
        accepted
    );
    tokio::time::timeout(WAIT, handle.signals().hard().cancelled())
        .await
        .unwrap();
    gate.release_one();
    wait_cancel_token_removed(&env.cancel_tokens, run_id, WAIT).await;
    peer.shutdown().await;
    shutdown(&env, runner).await;
    tokens.assert_calls(0);
}
