use httpmock::prelude::*;
use serde_json::json;
use std::sync::{Arc, Mutex};
use uuid::Uuid;

use okou_node::api::{ApiClient, DeviceTokenPoll, HostPermissions, HostRegisterBody, TokenManager};
use okou_node::config::NodeConfig;

#[tokio::test]
async fn shutdown_before_discovery_skips_registration() {
    use okou_node::runtime::{NodeRuntimeOptions, run_node_service};
    use tokio_util::sync::CancellationToken;

    let home = tempfile::tempdir().unwrap();
    let api = MockServer::start_async().await;
    let register = api
        .mock_async(|when, then| {
            when.method(POST).path("/api/node-tunnel/v3/register");
            then.status(403);
        })
        .await;
    let options = NodeRuntimeOptions {
        config_path: home.path().join("node.json"),
        api_url: api.base_url(),
        token_manager: Arc::new(TokenManager::static_token("test".to_string()).unwrap()),
        installation_id: Uuid::new_v4().to_string(),
        host_name: "local-test".into(),
        home_dir: home.path().into(),
    };
    let shutdown = CancellationToken::new();
    shutdown.cancel();
    run_node_service(options, shutdown, None).await.unwrap();
    register.assert_calls_async(0).await;
}

#[tokio::test]
async fn standalone_uses_ephemeral_identity_and_cleans_legacy_key_file() {
    use okou_node::node::iroh::identity::IrohTransportRegistration;
    use okou_node::runtime::{NodeRuntimeOptions, run_node_service};
    use tokio_util::sync::CancellationToken;

    #[derive(serde::Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct RegisterPayload {
        iroh_transport: IrohTransportRegistration,
    }

    let home = tempfile::tempdir().unwrap();
    let config_dir = home.path().join("config");
    std::fs::create_dir(&config_dir).unwrap();
    let config_path = config_dir.join("node.json");
    let legacy_key = config_dir.join("iroh-identity.key");
    std::fs::write(&legacy_key, b"legacy-plaintext-key").unwrap();

    let api = MockServer::start_async().await;
    let seen_endpoints: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
    let captured = seen_endpoints.clone();
    api.mock_async(move |when, then| {
        when.method(POST).path("/api/node-tunnel/v3/register");
        then.respond_with(move |req: &HttpMockRequest| {
            let body: RegisterPayload =
                serde_json::from_slice(req.body_ref()).expect("valid register payload");
            assert!(body.iroh_transport.endpoint_registration);
            captured
                .lock()
                .unwrap()
                .push(body.iroh_transport.endpoint_id);
            HttpMockResponse::builder().status(403).build()
        });
    })
    .await;

    let make_options = || NodeRuntimeOptions {
        config_path: config_path.clone(),
        api_url: api.base_url(),
        token_manager: Arc::new(TokenManager::static_token("test".to_string()).unwrap()),
        installation_id: Uuid::new_v4().to_string(),
        host_name: "local-test".into(),
        home_dir: home.path().into(),
    };

    assert!(
        run_node_service(make_options(), CancellationToken::new(), None)
            .await
            .is_err()
    );
    assert!(
        !legacy_key.exists(),
        "legacy plaintext key file must be removed on standalone startup"
    );

    #[cfg(unix)]
    let symlink_target = {
        let target = home.path().join("keep-target.txt");
        std::fs::write(&target, b"keep-me").unwrap();
        std::os::unix::fs::symlink(&target, &legacy_key).unwrap();
        target
    };

    assert!(
        run_node_service(make_options(), CancellationToken::new(), None)
            .await
            .is_err()
    );

    #[cfg(unix)]
    {
        assert!(
            std::fs::symlink_metadata(&legacy_key)
                .unwrap()
                .file_type()
                .is_symlink(),
            "legacy cleanup must not delete symlinks"
        );
        assert_eq!(std::fs::read(&symlink_target).unwrap(), b"keep-me");
    }
    #[cfg(not(unix))]
    assert!(!legacy_key.exists());

    let endpoints = seen_endpoints.lock().unwrap();
    assert_eq!(endpoints.len(), 2);
    assert_eq!(endpoints[0].len(), 64);
    assert_eq!(endpoints[1].len(), 64);
    assert_ne!(
        endpoints[0], endpoints[1],
        "standalone restart must generate a fresh ephemeral endpointId"
    );
}

#[cfg(all(feature = "dev-relay", target_os = "linux"))]
#[tokio::test]
async fn a_rejected_presence_grant_stops_the_state_publisher_without_exiting() {
    denied_device(DeniedAt::Presence).await;
}

#[cfg(all(feature = "dev-relay", target_os = "linux"))]
#[tokio::test]
async fn an_address_update_can_detect_a_superseded_device_before_renewal() {
    denied_device(DeniedAt::State).await;
}

#[cfg(all(feature = "dev-relay", target_os = "linux"))]
#[tokio::test]
async fn withdrawal_can_reveal_a_replacement_after_state_publication_failed() {
    denied_device(DeniedAt::Withdrawal(409)).await;
}

#[cfg(all(feature = "dev-relay", target_os = "linux"))]
#[tokio::test]
async fn withdrawal_can_reveal_a_revoked_credential_after_state_publication_failed() {
    for status in [401, 403] {
        denied_device(DeniedAt::Withdrawal(status)).await;
    }
}

#[cfg(all(test, feature = "dev-relay", target_os = "linux"))]
enum DeniedAt {
    Presence,
    State,
    Withdrawal(u16),
}

#[cfg(test)]
#[cfg(all(feature = "dev-relay", target_os = "linux"))]
async fn denied_device(denied: DeniedAt) {
    use okou_node::node::iroh::relay_server::LocalIrohRelay;
    use okou_node::runtime::{NodeRuntimeOptions, run_node_service};
    use raw_http_test_support::raw_http::{json_response, read_http_request};
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::time::Duration;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio_util::sync::CancellationToken;

    let home = tempfile::tempdir().unwrap();
    let relay = LocalIrohRelay::spawn("127.0.0.1:0".parse().unwrap(), None)
        .await
        .unwrap();
    let url = relay.url();
    // Only one request confirms the loss of authority. A 503 on the
    // other path must neither hide that result nor cause it on its own.
    let (route, failure_status, withdrawal_status) = match denied {
        DeniedAt::Presence => ("realtime-token", 409, 503),
        DeniedAt::State => ("state", 409, 503),
        DeniedAt::Withdrawal(status) => ("state", 503, status),
    };
    let error = |status: u16| match status {
        401 => json_response("401 Unauthorized", "{}"),
        403 => json_response("403 Forbidden", "{}"),
        409 => json_response(
            "409 Conflict",
            r#"{"error":{"code":"HOST_CONNECTION_INVALID"}}"#,
        ),
        503 => json_response("503 Service Unavailable", "{}"),
        other => panic!("unexpected status {other}"),
    };
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let api_url = format!("http://{}", listener.local_addr().unwrap());
    let registrations = Arc::new(AtomicUsize::new(0));
    let failures = Arc::new(AtomicUsize::new(0));
    let withdrawals = Arc::new(AtomicUsize::new(0));
    let withdrawn = Arc::new(tokio::sync::Notify::new());
    let server = tokio_util::task::AbortOnDropHandle::new(tokio::spawn({
        let registrations = registrations.clone();
        let failures = failures.clone();
        let withdrawals = withdrawals.clone();
        let withdrawn = withdrawn.clone();
        async move {
            let mut conns = tokio::task::JoinSet::new();
            loop {
                let Ok((mut socket, _)) = listener.accept().await else {
                    break;
                };
                let url = url.clone();
                let registrations = registrations.clone();
                let failures = failures.clone();
                let withdrawals = withdrawals.clone();
                let withdrawn = withdrawn.clone();
                conns.spawn(async move {
                    let Ok(request) = read_http_request(&mut socket).await else {
                        return;
                    };
                    let path = request
                        .lines()
                        .next()
                        .and_then(|line| line.split_whitespace().nth(1))
                        .unwrap_or_default();
                    let (response, notify_after_close) = match path {
                        "/api/node-tunnel/v3/register" => {
                            registrations.fetch_add(1, Ordering::Relaxed);
                            let body = request.split_once("\r\n\r\n").unwrap().1;
                            let parsed: serde_json::Value = serde_json::from_str(body).unwrap();
                            (
                                json_response(
                                    "200 OK",
                                    &json!({
                                        "hostId": "host",
                                        "endpointId": parsed["irohTransport"]["endpointId"],
                                        "v3Channel": "host",
                                        "irohRelays": [url]
                                    })
                                    .to_string(),
                                ),
                                false,
                            )
                        }
                        "/api/node-tunnel/v3/realtime-token" => {
                            if route == "realtime-token" {
                                failures.fetch_add(1, Ordering::Relaxed);
                                (error(failure_status), false)
                            } else {
                                (error(503), false)
                            }
                        }
                        "/api/node-tunnel/v3/state" => {
                            if route == "state" {
                                failures.fetch_add(1, Ordering::Relaxed);
                                (error(failure_status), false)
                            } else {
                                (
                                    json_response(
                                        "200 OK",
                                        &json!({"ok": true, "hostId": "host"}).to_string(),
                                    ),
                                    false,
                                )
                            }
                        }
                        "/api/node-tunnel/v3/unregister" => {
                            withdrawals.fetch_add(1, Ordering::Relaxed);
                            (error(withdrawal_status), true)
                        }
                        other => panic!("unexpected path {other}"),
                    };
                    let _ = socket.write_all(&response).await;
                    let _ = socket.shutdown().await;
                    if notify_after_close {
                        // Wait until reqwest finishes consuming or dropping the
                        // closing response so the test observes post-withdrawal state.
                        let mut eof = [0; 1];
                        let _ = socket.read(&mut eof).await;
                        withdrawn.notify_one();
                    }
                });
            }
        }
    }));
    let config_path = home.path().join("node.json");
    let options = NodeRuntimeOptions {
        config_path: config_path.clone(),
        api_url,
        token_manager: Arc::new(TokenManager::static_token("test".into()).unwrap()),
        installation_id: Uuid::new_v4().to_string(),
        host_name: "local-test".into(),
        home_dir: home.path().into(),
    };
    let stop = CancellationToken::new();
    let service = run_node_service(options, stop.clone(), None);
    tokio::pin!(service);
    tokio::time::timeout(Duration::from_secs(12), async {
        tokio::select! {
            result = &mut service => panic!("service exited before shutdown: {result:?}"),
            () = withdrawn.notified() => {}
        }
        // Poll the service after withdrawal completes to prove it stays parked
        // in AuthorityLoss::finish rather than exiting before explicit shutdown.
        for _ in 0..8 {
            tokio::select! {
                biased;
                result = &mut service => panic!("service exited before shutdown: {result:?}"),
                () = tokio::task::yield_now() => {}
            }
        }
        assert!(
            !okou_node::instance::status(&config_path)
                .unwrap()
                .unwrap()
                .connected
        );
        stop.cancel();
        service.await.unwrap();
    })
    .await
    .unwrap();
    drop(server);
    assert_eq!(registrations.load(Ordering::Relaxed), 1);
    assert!(failures.load(Ordering::Relaxed) >= 1);
    assert_eq!(withdrawals.load(Ordering::Relaxed), 1);
    relay.shutdown().await;
}

#[cfg(all(feature = "dev-relay", target_os = "linux"))]
#[tokio::test]
async fn standalone_advertises_a_new_standby_while_the_home_relay_stays_online() {
    assert_eq!(
        stop_after_standby_update(403).await,
        okou_node::api::ApiError::Forbidden.to_string()
    );
}

#[cfg(all(feature = "dev-relay", target_os = "linux"))]
#[tokio::test]
async fn unavailable_state_api_withdraws_the_registered_endpoint() {
    assert!(stop_after_standby_update(503).await.starts_with("HTTP 503"));
}

#[cfg(test)]
#[cfg(all(feature = "dev-relay", target_os = "linux"))]
async fn stop_after_standby_update(status: u16) -> String {
    use okou_node::node::iroh::identity::IrohTransportRegistration;
    use okou_node::node::iroh::relay_server::LocalIrohRelay;
    use okou_node::runtime::{NodeRuntimeOptions, run_node_service};
    use std::time::Duration;
    use tokio_util::sync::CancellationToken;

    let home = tempfile::tempdir().unwrap();
    let relay = LocalIrohRelay::spawn("127.0.0.1:0".parse().unwrap(), None)
        .await
        .unwrap();
    let standby = LocalIrohRelay::spawn("127.0.0.1:0".parse().unwrap(), None)
        .await
        .unwrap();
    let api = MockServer::start_async().await;
    let registered = Arc::new(Mutex::new(String::new()));
    let captured = registered.clone();
    let home_relay = relay.url();
    api.mock_async(move |when, then| {
        when.method(POST).path("/api/node-tunnel/v3/register");
        then.respond_with(move |request: &HttpMockRequest| {
            let body: Publication = serde_json::from_slice(request.body_ref()).unwrap();
            let endpoint = body.iroh_transport.endpoint_id;
            *captured.lock().unwrap() = endpoint.clone();
            HttpMockResponse::builder()
                .status(200)
                .body(
                    json!({
                        "hostId": "host", "endpointId": endpoint, "v3Channel": "host",
                        "irohRelays": [home_relay]
                    })
                    .to_string(),
                )
                .build()
        });
    })
    .await;
    #[derive(serde::Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Publication {
        iroh_transport: IrohTransportRegistration,
    }
    let advertises = |expected: Vec<String>| {
        move |request: &HttpMockRequest| {
            serde_json::from_slice::<Publication>(request.body_ref()).is_ok_and(|body| {
                let urls = body.iroh_transport.relay_urls;
                urls.len() == expected.len() && expected.iter().all(|url| urls.contains(url))
            })
        }
    };
    let current = || {
        let registered = registered.clone();
        move |request: &HttpMockRequest| {
            let body: serde_json::Value = serde_json::from_slice(request.body_ref()).unwrap();
            body["hostId"] == "host" && body["endpointId"] == *registered.lock().unwrap()
        }
    };
    let presence = api
        .mock_async(|when, then| {
            when.method(POST)
                .path("/api/node-tunnel/v3/realtime-token")
                .is_true(current());
            then.status(503);
        })
        .await;
    let withdraw = api
        .mock_async(|when, then| {
            when.method(POST)
                .path("/api/node-tunnel/v3/unregister")
                .is_true(current());
            then.json_body(json!({"ok": true}));
        })
        .await;
    let state = "/api/node-tunnel/v3/state";
    let initial = api
        .mock_async(|when, then| {
            when.method(POST)
                .path(state)
                .is_true(current())
                .is_true(advertises(vec![relay.url()]));
            then.json_body(json!({
                "hostId": "host", "ok": true, "irohRelays": [relay.url(), standby.url()]
            }));
        })
        .await;
    // Reject the next publication after adding a standby without changing the home relay.
    let changed = api
        .mock_async(|when, then| {
            when.method(POST)
                .path(state)
                .is_true(current())
                .is_true(advertises(vec![relay.url(), standby.url()]));
            then.status(status);
        })
        .await;
    let options = NodeRuntimeOptions {
        config_path: home.path().join("node.json"),
        api_url: api.base_url(),
        token_manager: Arc::new(TokenManager::static_token("test".to_string()).unwrap()),
        installation_id: Uuid::new_v4().to_string(),
        host_name: "local-test".into(),
        home_dir: home.path().into(),
    };
    let result = tokio::time::timeout(
        Duration::from_secs(12),
        run_node_service(options, CancellationToken::new(), None),
    )
    .await;
    standby.shutdown().await;
    relay.shutdown().await;
    initial.assert_async().await;
    changed.assert_async().await;
    assert!(presence.calls_async().await > 0);
    withdraw.assert_async().await;
    result.unwrap().unwrap_err()
}

#[tokio::test]
async fn oauth_device_flow_enrolls_per_host_credential_and_revokes_on_logout() {
    let oauth_server = MockServer::start_async().await;
    let api_server = MockServer::start_async().await;

    let issuer_url = oauth_server.base_url();
    let api_resource = format!("{}/mcp", api_server.base_url());

    // 1. Protected resource metadata on Okou API + Authorization server metadata on Clerk.
    let issuer_for_prm = issuer_url.clone();
    let resource_for_prm = api_resource.clone();
    api_server
        .mock_async(move |when, then| {
            when.method(GET)
                .path("/.well-known/oauth-protected-resource/mcp");
            then.status(200).json_body(json!({
                "resource": resource_for_prm,
                "authorization_servers": [issuer_for_prm],
            }));
        })
        .await;

    let issuer_for_as = issuer_url.clone();
    let device_ep = format!("{issuer_url}/oauth/device_authorization");
    let token_ep = format!("{issuer_url}/oauth/token");
    let device_ep_for_as = device_ep.clone();
    let token_ep_for_as = token_ep.clone();
    oauth_server
        .mock_async(move |when, then| {
            when.method(GET)
                .path("/.well-known/oauth-authorization-server");
            then.status(200).json_body(json!({
                "issuer": issuer_for_as,
                "device_authorization_endpoint": device_ep_for_as,
                "token_endpoint": token_ep_for_as,
            }));
        })
        .await;

    // 2. Device authorization start + pending/slow_down/issued token polling.
    oauth_server
        .mock_async(|when, then| {
            when.method(POST).path("/oauth/device_authorization");
            then.status(200).json_body(json!({
                "device_code": "dev-code-123",
                "user_code": "ABCD-EFGH",
                "verification_uri": "https://accounts.example.test/device",
                "verification_uri_complete": "https://accounts.example.test/device?user_code=ABCD-EFGH",
                "expires_in": 600,
                "interval": 5
            }));
        })
        .await;

    let poll_calls = Arc::new(Mutex::new(0usize));
    let poll_calls_mock = poll_calls.clone();
    oauth_server
        .mock_async(move |when, then| {
            when.method(POST).path("/oauth/token");
            then.respond_with(move |_req: &HttpMockRequest| {
                let mut n = poll_calls_mock.lock().unwrap();
                *n += 1;
                match *n {
                    1 => HttpMockResponse::builder()
                        .status(400)
                        .header("content-type", "application/json")
                        .body(r#"{"error":"authorization_pending"}"#)
                        .build(),
                    2 => HttpMockResponse::builder()
                        .status(400)
                        .header("content-type", "application/json")
                        .body(r#"{"error":"slow_down"}"#)
                        .build(),
                    _ => HttpMockResponse::builder()
                        .status(200)
                        .header("content-type", "application/json")
                        .body(
                            json!({
                                "access_token": "at_ephemeral_enroll_only",
                                "expires_in": 600
                            })
                            .to_string(),
                        )
                        .build(),
                }
            });
        })
        .await;

    let unauth_client = ApiClient::new(api_server.base_url()).unwrap();
    let discovered = unauth_client.discover_oauth(None, None).await.unwrap();
    assert_eq!(discovered.resource, api_resource);
    assert_eq!(discovered.device_authorization_endpoint, device_ep);
    assert_eq!(discovered.token_endpoint, token_ep);

    let started = unauth_client
        .start_device_auth(
            &discovered.device_authorization_endpoint,
            "test-client-id",
            "openid profile user:org:read okou:gateway:host",
            &discovered.resource,
        )
        .await
        .unwrap();
    assert_eq!(started.user_code, "ABCD-EFGH");

    assert!(matches!(
        unauth_client
            .poll_device_token(
                &discovered.token_endpoint,
                "test-client-id",
                &started.device_code
            )
            .await
            .unwrap(),
        DeviceTokenPoll::Pending
    ));
    assert!(matches!(
        unauth_client
            .poll_device_token(
                &discovered.token_endpoint,
                "test-client-id",
                &started.device_code
            )
            .await
            .unwrap(),
        DeviceTokenPoll::SlowDown
    ));
    let issued = match unauth_client
        .poll_device_token(
            &discovered.token_endpoint,
            "test-client-id",
            &started.device_code,
        )
        .await
        .unwrap()
    {
        DeviceTokenPoll::Issued(tok) => tok,
        other => panic!("expected Issued, got {other:?}"),
    };
    assert_eq!(issued.access_token, "at_ephemeral_enroll_only");

    // 3. Exchange ephemeral OAuth access token at /enroll for a per-host credential.
    let connection_id = Uuid::new_v4().to_string();
    let connection_id_enroll = connection_id.clone();
    api_server
        .mock_async(move |when, then| {
            when.method(POST)
                .path("/api/computer-use/hosts/enroll")
                .header("authorization", "Bearer at_ephemeral_enroll_only");
            then.status(200).json_body(json!({
                "hostId": connection_id_enroll,
                "hostCredential": "okou_gw_per_host_secret_123"
            }));
        })
        .await;

    let installation_id = Uuid::new_v4().to_string();
    let enroll_body = HostRegisterBody {
        installation_id: installation_id.clone(),
        host_name: "enroll-test".to_string(),
        app_version: "1.5.0".to_string(),
        os_version: "Linux".to_string(),
        supported_capabilities: vec!["node.tunnel.v3".to_string()],
        permissions: HostPermissions {
            accessibility: false,
            screen_recording: false,
        },
        iroh_transport: None,
    };
    api_server
        .mock_async(|when, then| {
            when.method(POST)
                .path("/api/computer-use/hosts/enroll")
                .header("authorization", "Bearer at_limit");
            then.status(403).json_body(json!({
                "error": {
                    "code": "COMPUTER_LIMIT_REACHED",
                    "message": "Remove a computer before connecting another."
                }
            }));
        })
        .await;
    let denied = unauth_client
        .enroll_host("at_limit", &enroll_body)
        .await
        .unwrap_err();
    assert!(
        denied
            .to_string()
            .contains("Remove a computer before connecting another.")
    );
    let enrolled = unauth_client
        .enroll_host(&issued.access_token, &enroll_body)
        .await
        .unwrap();
    assert_eq!(enrolled.connection_id, connection_id);
    assert_eq!(enrolled.host_credential, "okou_gw_per_host_secret_123");

    // 4. Persist ONLY per-host credential, register with it, and revoke it cleanly.
    let tmp_dir = tempfile::tempdir().unwrap();
    let cfg_path = tmp_dir.path().join("node.json");
    let cfg = NodeConfig {
        api_url: api_server.base_url(),
        installation_id: installation_id.clone(),
        connection_id: Some(enrolled.connection_id.clone()),
        host_name: Some("enroll-test".to_string()),
        host_credential: Some(enrolled.host_credential.clone()),
    };
    cfg.save(&cfg_path).unwrap();

    let connection_id_reg = connection_id.clone();
    api_server
        .mock_async(move |when, then| {
            when.method(POST)
                .path("/api/node-tunnel/v3/register")
                .header("authorization", "Bearer okou_gw_per_host_secret_123");
            then.status(200).json_body(json!({
                "hostId": connection_id_reg,
                "endpointId": "a".repeat(64),
                "v3Channel": "host"
            }));
        })
        .await;

    let revoke_path = format!("/api/computer-use/hosts/{connection_id}/revoke");
    let revoke_mock = api_server
        .mock_async(move |when, then| {
            when.method(POST)
                .path(revoke_path.as_str())
                .header("authorization", "Bearer okou_gw_per_host_secret_123");
            then.status(200).json_body(json!({
                "ok": true,
                "hostId": "revoked"
            }));
        })
        .await;

    let manager = Arc::new(TokenManager::static_token(enrolled.host_credential).unwrap());
    let authed_client = ApiClient::with_token_manager(api_server.base_url(), manager).unwrap();
    let reg = authed_client.register_host(&enroll_body).await.unwrap();
    assert_eq!(reg.connection_id, connection_id);
    assert_eq!(reg.v3_channel, "host");

    authed_client.revoke_host(&connection_id).await.unwrap();
    revoke_mock.assert_async().await;
}

#[tokio::test]
async fn discover_oauth_rejects_cross_origin_token_endpoint() {
    let oauth_server = MockServer::start_async().await;
    let api_server = MockServer::start_async().await;
    let issuer_url = oauth_server.base_url();

    let issuer_for_prm = issuer_url.clone();
    api_server
        .mock_async(move |when, then| {
            when.method(GET)
                .path("/.well-known/oauth-protected-resource/mcp");
            then.status(200).json_body(json!({
                "resource": "https://api.okou.ai/mcp",
                "authorization_servers": [issuer_for_prm],
            }));
        })
        .await;

    let issuer_for_as = issuer_url.clone();
    let device_ep = format!("{issuer_url}/oauth/device_authorization");
    oauth_server
        .mock_async(move |when, then| {
            when.method(GET)
                .path("/.well-known/oauth-authorization-server");
            then.status(200).json_body(json!({
                "issuer": issuer_for_as,
                "device_authorization_endpoint": device_ep,
                "token_endpoint": "https://evil.example.com/oauth/token",
            }));
        })
        .await;

    let client = ApiClient::new(api_server.base_url()).unwrap();
    let err = client.discover_oauth(None, None).await.unwrap_err();
    assert!(
        err.to_string().contains("origin does not match issuer"),
        "unexpected error: {err}"
    );
}
