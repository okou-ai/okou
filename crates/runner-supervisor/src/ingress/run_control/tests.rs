use super::*;
use crate::ingress::{
    HEARTBEAT_GENERATION_HEADER, IngressRuntime,
    test_support::{HOST, RUNNER_VERSION, TOKEN},
    tests::{namespace, request},
};
use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_provider::{
    ApiProvider, ApiProviderConfig, BrowserControl, BuiltinFirewallCatalogCachePaths,
    ConnectorRuntimeRegistry, ConnectorRuntimeRegistryTransaction,
    ConnectorRuntimeSyncRegistration, HttpClient, HttpClientConfig, JobProvider, ProviderResult,
    RunControlRegistry, decode_execution_publication,
};
use runner_types::types::ConnectorRuntimeTargetRegistration;
use serde_json::{Value, json};
use std::{path::PathBuf, sync::Arc};
use tokio::time::timeout;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

const FIXTURES: &str = include_str!(
    "../../../../../turbo/packages/api-contracts/src/contracts/__tests__/fixtures/runner-control.json"
);
const PUBLICATION: &str = include_str!(
    "../../../../../turbo/packages/api-contracts/src/contracts/__tests__/fixtures/runner-execution-context.json"
);

struct Harness {
    _root: tempfile::TempDir,
    ingress: IngressRuntime,
    id: Uuid,
    socket: PathBuf,
    provider: Arc<ApiProvider>,
    registry: RunControlRegistry,
    server: RawHttpTestServer,
}

impl Harness {
    async fn start(actions: Vec<RawHttpAction>) -> Self {
        let (root, directory) = namespace();
        let id = Uuid::new_v4();
        let identity = RunnerProcessIdentity::new(id, 7).unwrap();
        let ingress = IngressRuntime::start(
            directory.clone(),
            identity,
            HOST.into(),
            TOKEN,
            RUNNER_VERSION,
        )
        .await
        .unwrap();
        let server = RawHttpTestServer::spawn(actions).await;
        let registry = RunControlRegistry::new();
        let provider = ApiProvider::new(
            HttpClient::new(HttpClientConfig {
                api_url: server.url(),
                vercel_bypass: None,
                client_session_id: "control-test".into(),
                runner_version: RUNNER_VERSION,
            })
            .unwrap(),
            TOKEN.into(),
            ApiProviderConfig {
                browser_control: None,
                runner_identity: identity,
                group: "test".into(),
            },
            BuiltinFirewallCatalogCachePaths {
                cache_path: root.path().join("catalog.json"),
                lock_path: root.path().join("catalog.lock"),
            },
            CancellationToken::new(),
            registry.clone(),
        );
        Self {
            _root: root,
            ingress,
            id,
            socket: directory.join(format!("{id}.sock")),
            provider,
            registry,
            server,
        }
    }

    fn enable(&self) {
        self.ingress
            .enable_run_control(self.provider.run_control().unwrap());
    }

    async fn with_runs(count: usize) -> Self {
        Self::start(
            (0..count)
                .map(|_| RawHttpAction::Respond(json_response("503 Unavailable", "{}")))
                .collect(),
        )
        .await
    }

    async fn bind(&mut self, run: RunId) -> runner_provider::ActiveInputSource {
        let mut publication: Value = serde_json::from_str(PUBLICATION).unwrap();
        publication["runId"] = json!(run);
        publication["reuseKey"] = json!("thread:test");
        let context =
            decode_execution_publication(&serde_json::to_vec(&publication).unwrap()).unwrap();
        let input = self.provider.bind_supplied(context).await.unwrap();
        // Let the initial reconciliation read reach the server before shutdown.
        let request = self.server.next_request("initial cancellation read").await;
        assert!(request.starts_with(&format!("GET /api/runners/runs/{run}/cancellation?")));
        input.into_parts().2.unwrap()
    }

    fn wire(&self, path: &str, body: &str) -> String {
        format!(
            "POST /runners/{}/control/runs/{path} HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {TOKEN}\r\n{HEARTBEAT_GENERATION_HEADER}: 7\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}",
            self.id,
            body.len()
        )
    }

    async fn post(&self, path: &str, body: Value) -> Value {
        let (status, body, headers) =
            request(&self.socket, &self.wire(path, &body.to_string())).await;
        assert_eq!(status, 200, "{path}: {headers}");
        assert!(headers.contains("cache-control: no-store"));
        serde_json::from_str(&body).unwrap()
    }

    async fn finish(self) {
        self.ingress.shutdown().await;
        self.provider.shutdown().await;
        self.server.cancel_and_reap().await;
    }
}

#[tokio::test]
async fn shared_wire_examples_and_batch_limits() {
    let h = Harness::start(vec![]).await;
    h.enable();
    let cases: Value = serde_json::from_str(FIXTURES).unwrap();
    for (path, group) in cases.as_object().unwrap() {
        for body in group["valid"].as_array().unwrap() {
            assert_eq!(
                h.post(path, body.clone()).await,
                json!({"unresolvedRunIds":[]})
            );
        }
        for body in group["invalid"].as_array().unwrap() {
            let raw = h.wire(path, &body.to_string());
            assert_eq!(request(&h.socket, &raw).await.0, 400, "{path}: {body}");
        }
    }
    for (runs, targets, status) in [
        (128, 8, 200),
        (129, 1, 400),
        (4, 256, 200),
        (1, 257, 400),
        (5, 256, 400),
    ] {
        let ids: Vec<_> = (0..runs).map(|_| RunId::new_v4()).collect();
        let targets: Vec<_> = (0..targets)
            .map(|i| json!({"kind":"builtin","connectorSlug":format!("target-{i}")}))
            .collect();
        let raw = h.wire(
            "connector-runtime/wake",
            &json!({"runIds":ids,"targets":targets}).to_string(),
        );
        assert_eq!(request(&h.socket, &raw).await.0, status);
    }
    h.finish().await;
}

#[tokio::test]
async fn validate_everything_before_waking_the_reader() {
    let mut h = Harness::with_runs(1).await;
    let run = RunId::new_v4();
    let registration = h.registry.register(run).await.unwrap();
    let mut input = h.bind(run).await;
    let body = json!({"runIds":[run]}).to_string();
    let raw = h.wire("active-input", &body);
    let at_limit = body.clone() + &" ".repeat(MAX_BODY - body.len());
    assert_eq!(request(&h.socket, &raw).await.0, 503);
    h.enable();
    for (invalid, status) in [
        (raw.replace(TOKEN, "bad"), 401),
        (raw.replace(HOST, "wrong.example.org"), 404),
        (raw.replace(": 7\r\n", ": 6\r\n"), 409),
        (raw.replace("POST ", "PUT "), 405),
        (raw.replace("active-input ", "active-input?x "), 404),
        (raw.replace("active-input ", "active-input/ "), 404),
        (
            raw.replace("Content-Type:", "Content-Encoding: gzip\r\nContent-Type:"),
            400,
        ),
        (
            h.wire("active-input", &json!({"runIds":[run, "bad"]}).to_string()),
            400,
        ),
        (
            raw.replace(
                &format!("Content-Length: {}", body.len()),
                &format!("Content-Length: {}", MAX_BODY + 1),
            ),
            413,
        ),
    ] {
        assert_eq!(request(&h.socket, &invalid).await.0, status);
    }
    assert!(futures_util::poll!(Box::pin(input.wait_until_next_read())).is_pending());
    assert_eq!(
        request(&h.socket, &h.wire("active-input", &at_limit))
            .await
            .0,
        200
    );
    assert!(
        timeout(Duration::from_secs(2), input.wait_until_next_read())
            .await
            .unwrap()
    );
    assert!(registration.unregister().await);
    assert_eq!(
        futures_util::poll!(Box::pin(input.wait_until_next_read())),
        std::task::Poll::Ready(false)
    );
    h.finish().await;
}

#[tokio::test]
async fn active_input_batches_coalesce_until_each_addressed_reader_resumes() {
    let mut h = Harness::with_runs(3).await;
    h.enable();
    let target = RunId::new_v4();
    let busy = RunId::new_v4();
    let other = RunId::new_v4();
    let mut registrations = Vec::new();
    for run in [target, busy, other] {
        registrations.push(h.registry.register(run).await.unwrap());
    }
    let mut input = h.bind(target).await;
    let mut reading = h.bind(busy).await;
    let mut idle = h.bind(other).await;
    let mut waiting = Box::pin(input.wait_until_next_read());
    assert!(futures_util::poll!(&mut waiting).is_pending());

    for _ in 0..3 {
        let mut ids = vec![target, busy];
        ids.resize_with(RUNNER_CONTROL_MAX_RUNS as usize, RunId::new_v4);
        assert_eq!(
            h.post("active-input", json!({"runIds": ids})).await,
            json!({"unresolvedRunIds":[]})
        );
    }
    assert_eq!(futures_util::poll!(waiting), std::task::Poll::Ready(true));
    assert_eq!(
        futures_util::poll!(Box::pin(reading.wait_until_next_read())),
        std::task::Poll::Ready(true)
    );
    for reader in [&mut input, &mut reading, &mut idle] {
        assert!(futures_util::poll!(Box::pin(reader.wait_until_next_read())).is_pending());
    }
    for registration in registrations {
        registration.unregister().await;
    }
    h.finish().await;
}

#[tokio::test]
async fn cancellation_is_registration_scoped_coalesced_and_joined() {
    let mut h = Harness::with_runs(3).await;
    let a = RunId::new_v4();
    let b = RunId::new_v4();
    let revoked = CancellationToken::new();
    let mut control = h.provider.run_control().unwrap();
    control.browser = Some(Arc::new(Windows {
        instance: Uuid::new_v4(),
        full: b,
        revoked: revoked.clone(),
    }));
    h.ingress.enable_run_control(control);
    let first = h.registry.register(a).await.unwrap();
    let second = h.registry.register(b).await.unwrap();
    let gate = first.handle().transfer_guard().await;
    let _input = h.bind(a).await;
    for mode in ["cooperative", "hard", "cooperative", "hard"] {
        assert_eq!(
            h.post("cancel", json!({"runIds":[a,b],"mode":mode})).await,
            json!({"unresolvedRunIds":[]})
        );
    }
    // b received its push between registration and observer attachment.
    let mut input = h.bind(b).await;
    timeout(
        Duration::from_secs(2),
        second.handle().signals().hard().cancelled(),
    )
    .await
    .unwrap();
    assert!(!second.handle().signals().cooperative_user().is_cancelled());
    // The transfer guard still holds a's cancellation. Revoking that Run's
    // Browser and waking the other Run must both make progress.
    let notice = h.post(
        "browser/invalidate",
        json!({"runIds":[a],"instanceId":null}),
    );
    assert_eq!(
        timeout(Duration::from_secs(2), notice).await.unwrap(),
        json!({"unresolvedRunIds":[]})
    );
    assert!(revoked.is_cancelled());
    assert!(!first.token().is_cancelled());
    h.post("active-input", json!({"runIds":[b]})).await;
    assert!(
        timeout(Duration::from_secs(2), input.wait_until_next_read())
            .await
            .unwrap()
    );

    timeout(Duration::from_secs(2), first.unregister())
        .await
        .unwrap();
    let replacement = h.registry.register(a).await.unwrap();
    let _input = h.bind(a).await;
    drop(gate);
    h.post("cancel", json!({"runIds":[a],"mode":"cooperative"}))
        .await;
    timeout(
        Duration::from_secs(2),
        replacement
            .handle()
            .signals()
            .cooperative_user()
            .cancelled(),
    )
    .await
    .unwrap();
    assert!(!replacement.handle().signals().hard().is_cancelled());
    let gate = replacement.handle().transfer_guard().await;
    h.post("cancel", json!({"runIds":[a],"mode":"hard"})).await;
    timeout(Duration::from_secs(2), h.provider.shutdown())
        .await
        .unwrap();
    let raw = h.wire("cancel", &json!({"runIds":[a],"mode":"hard"}).to_string());
    assert_eq!(request(&h.socket, &raw).await.0, 503);
    drop(gate);
    assert!(!replacement.handle().signals().hard().is_cancelled());
    assert!(replacement.unregister().await);
    assert!(second.unregister().await);
    h.finish().await;
}

struct Windows {
    instance: Uuid,
    full: RunId,
    revoked: CancellationToken,
}

impl BrowserControl for Windows {
    fn invalidate(&self, run: RunId, scope: BrowserInvalidation) -> bool {
        if run == self.full {
            return false;
        }
        if scope.matches(self.instance, 8) {
            self.revoked.cancel();
        }
        true
    }
}

#[tokio::test]
async fn window_scope_and_partial_admission_reach_the_caller() {
    let h = Harness::start(vec![]).await;
    let mut control = h.provider.run_control().unwrap();
    let id = Uuid::new_v4();
    let full = RunId::new_v4();
    let active = RunId::new_v4();
    let revoked = CancellationToken::new();
    control.browser = Some(Arc::new(Windows {
        instance: id,
        full,
        revoked: revoked.clone(),
    }));
    h.ingress.enable_run_control(control);
    for window in [7, 8, 8] {
        let result = h
            .post(
                "browser/invalidate",
                json!({"runIds":[full,active],"instanceId":id,"primaryWindowId":window}),
            )
            .await;
        assert_eq!(result, json!({"unresolvedRunIds":[full]}));
        assert_eq!(revoked.is_cancelled(), window == 8);
    }
    h.finish().await;
}

struct NoPublication;

#[async_trait::async_trait]
impl ConnectorRuntimeRegistry for NoPublication {
    async fn begin_transaction(
        &self,
    ) -> ProviderResult<Box<dyn ConnectorRuntimeRegistryTransaction>> {
        panic!("the upstream sync response is held")
    }
}

#[tokio::test]
async fn connector_wake_admits_only_registered_targets_without_waiting_for_sync() {
    let mut h = Harness::start(vec![RawHttpAction::WaitForDisconnect]).await;
    h.enable();
    let id = RunId::new_v4();
    let connectors = h.provider.connector_runtime_sync_handle();
    connectors
        .register_run(ConnectorRuntimeSyncRegistration {
            run_id: id,
            registry: Arc::new(NoPublication),
            source_ip: "10.200.0.2",
            targets: &[ConnectorRuntimeTargetRegistration::Builtin {
                connector_slug: "slack".into(),
                base_url_vars: None,
                source_id: None,
            }],
            refreshes: None,
        })
        .await;
    let payload = json!({"runIds":[id,RunId::new_v4()],"targets":[{"kind":"builtin","connectorSlug":"slack"},{"kind":"builtin","connectorSlug":"other"}]});
    assert_eq!(
        h.post("connector-runtime/wake", payload.clone()).await,
        json!({"unresolvedRunIds":[]})
    );
    let sync = h.server.next_request("scheduled connector sync").await;
    assert!(sync.contains(&id.to_string()));
    let body: Value = serde_json::from_str(sync.split_once("\r\n\r\n").unwrap().1).unwrap();
    assert_eq!(
        body["targets"],
        json!([{"kind":"builtin","connectorSlug":"slack"}])
    );
    connectors.shutdown().await;
    let raw = h.wire("connector-runtime/wake", &payload.to_string());
    assert_eq!(request(&h.socket, &raw).await.0, 503);
    h.finish().await;
}
