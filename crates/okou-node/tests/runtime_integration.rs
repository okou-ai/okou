use std::sync::{Arc, Mutex};
use std::time::Duration;

use ably_subscriber::protocol::{
    AblyMessage, ConnectionDetails, ProtocolMessage, action, decode_msg, encode_msg, flags,
};
use chrono::Utc;
use futures_util::{SinkExt, StreamExt};
use httpmock::prelude::*;
use serde_json::{Value, json};
use tokio::net::TcpListener;
use tokio_tungstenite::tungstenite::Message as WsMessage;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use okou_node::api::{ApiClient, DeviceTokenPoll, HostPermissions, HostRegisterBody, TokenManager};
use okou_node::config::NodeConfig;
use okou_node::runtime::{
    ACCESS_REVOKED_EVENT, NodeIrohOptions, NodeRuntimeOptions, PIPE_WAKE_EVENT, run_node,
};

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
    let host_id = Uuid::new_v4().to_string();
    let host_id_enroll = host_id.clone();
    api_server
        .mock_async(move |when, then| {
            when.method(POST)
                .path("/api/computer-use/hosts/enroll")
                .header("authorization", "Bearer at_ephemeral_enroll_only");
            then.status(200).json_body(json!({
                "hostId": host_id_enroll,
                "hostCredential": "okou_gw_per_host_secret_123"
            }));
        })
        .await;

    let installation_id = Uuid::new_v4().to_string();
    let enroll_body = HostRegisterBody {
        installation_id: installation_id.clone(),
        liveness_mode: "presence",
        presence_only: true,
        host_name: "enroll-test".to_string(),
        app_version: "1.5.0".to_string(),
        os_version: "Linux".to_string(),
        supported_capabilities: vec!["node.tunnel.v2".to_string()],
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
    assert_eq!(enrolled.host_id, host_id);
    assert_eq!(enrolled.host_credential, "okou_gw_per_host_secret_123");

    // 4. Persist ONLY per-host credential, register with it, and revoke it cleanly.
    let tmp_dir = tempfile::tempdir().unwrap();
    let cfg_path = tmp_dir.path().join("node.json");
    let cfg = NodeConfig {
        api_url: api_server.base_url(),
        installation_id: installation_id.clone(),
        host_id: Some(enrolled.host_id.clone()),
        host_name: Some("enroll-test".to_string()),
        host_credential: Some(enrolled.host_credential.clone()),
    };
    cfg.save(&cfg_path).unwrap();

    let host_id_reg = host_id.clone();
    api_server
        .mock_async(move |when, then| {
            when.method(POST)
                .path("/api/computer-use/hosts/register")
                .header("authorization", "Bearer okou_gw_per_host_secret_123");
            then.status(200).json_body(json!({
                "hostId": host_id_reg,
                "connectionGeneration": 1,
                "livenessMode": "presence",
                "presenceOnly": true,
                "commandNotifications": {
                    "channelName": "ch-1",
                    "eventName": "commandsChanged"
                }
            }));
        })
        .await;

    let revoke_path = format!("/api/computer-use/hosts/{host_id}/revoke");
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
    assert_eq!(reg.host_id, host_id);

    authed_client.revoke_host(&host_id).await.unwrap();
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

#[tokio::test]
async fn ably_tunnel_wake_sessions_close_as_revoked_or_shutdown() {
    async fn send_channel_message(
        ws: &mut tokio_tungstenite::WebSocketStream<tokio::net::TcpStream>,
        channel: &str,
        message: AblyMessage,
    ) {
        let protocol = ProtocolMessage {
            action: action::MESSAGE,
            channel: Some(channel.to_string()),
            messages: Some(vec![message]),
            ..Default::default()
        };
        ws.send(WsMessage::Binary(encode_msg(&protocol).unwrap().into()))
            .await
            .unwrap();
    }

    let temp_home = tempfile::tempdir().unwrap();
    let host_id = Uuid::new_v4().to_string();
    let channel_name = format!("computer-use-host:user_1:org_1:{host_id}:1");
    let future_exp = (Utc::now().timestamp() + 600) as u64;
    let shutdown = CancellationToken::new();

    // Relay: one host connection per tunnel wake. Each pairs, waits for the
    // node's first frame, and reports the reason in the host's close message.
    let relay_listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
    let relay_port = relay_listener.local_addr().unwrap().port();
    let (up_tx, mut up_rx) = tokio::sync::mpsc::unbounded_channel::<()>();
    let (closed_tx, mut closed_rx) = tokio::sync::mpsc::unbounded_channel::<String>();
    let relay_task = tokio::spawn(async move {
        for _ in 0..2 {
            let (tcp, _) = relay_listener.accept().await.unwrap();
            let mut ws = tokio_tungstenite::accept_async(tcp).await.unwrap();
            ws.send(WsMessage::Text(r#"{"type":"paired"}"#.into()))
                .await
                .unwrap();
            let mut up = false;
            let mut reason = String::new();
            while let Some(Ok(msg)) = ws.next().await {
                match msg {
                    WsMessage::Binary(_) if !up => {
                        up = true;
                        let _ = up_tx.send(());
                    }
                    WsMessage::Text(text) if text.as_str() == "ping" => {
                        ws.send(WsMessage::Text("pong".into())).await.unwrap();
                    }
                    WsMessage::Text(text) => {
                        if let Ok(value) = serde_json::from_str::<Value>(text.as_str())
                            && value["type"] == "close"
                        {
                            reason = value["reason"].as_str().unwrap_or_default().to_string();
                            break;
                        }
                    }
                    _ => {}
                }
            }
            let _ = closed_tx.send(reason);
        }
    });

    let ably_rest = MockServer::start_async().await;
    ably_rest
        .mock_async(|when, then| {
            when.method(POST).path("/keys/test.key/requestToken");
            then.status(200).json_body(json!({
                "token": "ably-access-token",
                "expires": (Utc::now().timestamp_millis() + 3_600_000),
                "issued": Utc::now().timestamp_millis(),
                "capability": "{}",
                "clientId": "user_1"
            }));
        })
        .await;

    let ws_listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
    let ws_port = ws_listener.local_addr().unwrap().port();
    let channel_for_ws = channel_name.clone();
    let tunnel_wake = move |pipe: &str| AblyMessage {
        name: Some(PIPE_WAKE_EVENT.to_string()),
        data: Some(json!({
            "pipeId": pipe.repeat(43),
            "sub": "org_1:user_1",
            "port": 1,
            "exp": future_exp,
            "hostSig": "s".repeat(43),
            "mode": "tunnel",
            "relayUrl": format!("ws://127.0.0.1:{relay_port}"),
        })),
        ..Default::default()
    };
    let config_path = temp_home.path().join("node.json");
    let live_config = config_path.clone();
    let stop_node = shutdown.clone();
    let ws_task = tokio::spawn(async move {
        let (tcp, _) = ws_listener.accept().await.unwrap();
        let mut ws = tokio_tungstenite::accept_async(tcp).await.unwrap();
        let connected = ProtocolMessage {
            action: action::CONNECTED,
            connection_id: Some("conn-tunnel".to_string()),
            connection_key: Some("conn-tunnel!key".to_string()),
            connection_details: Some(ConnectionDetails {
                client_id: Some("user_1".to_string()),
                max_idle_interval: Some(15_000),
                connection_state_ttl: Some(120_000),
                ..Default::default()
            }),
            ..Default::default()
        };
        ws.send(WsMessage::Binary(encode_msg(&connected).unwrap().into()))
            .await
            .unwrap();

        let mut revoked_reason = None;
        while let Some(Ok(frame)) = ws.next().await {
            let WsMessage::Binary(bytes) = frame else {
                continue;
            };
            let msg = decode_msg(&bytes).unwrap();
            if msg.action == action::ATTACH {
                let attached = ProtocolMessage {
                    action: action::ATTACHED,
                    channel: Some(channel_for_ws.clone()),
                    channel_serial: Some("ser-tunnel".to_string()),
                    flags: Some(flags::HAS_PRESENCE),
                    ..Default::default()
                };
                ws.send(WsMessage::Binary(encode_msg(&attached).unwrap().into()))
                    .await
                    .unwrap();
            } else if msg.action == action::PRESENCE {
                let ack = ProtocolMessage {
                    action: action::ACK,
                    msg_serial: msg.msg_serial,
                    ..Default::default()
                };
                ws.send(WsMessage::Binary(encode_msg(&ack).unwrap().into()))
                    .await
                    .unwrap();
                if revoked_reason.is_some() {
                    continue;
                }
                // Revoke access under the first tunnel, then stop the
                // Node under a second one.
                send_channel_message(&mut ws, &channel_for_ws, tunnel_wake("a")).await;
                up_rx.recv().await.unwrap();
                let revoked = AblyMessage {
                    name: Some(ACCESS_REVOKED_EVENT.to_string()),
                    data: None,
                    ..Default::default()
                };
                send_channel_message(&mut ws, &channel_for_ws, revoked).await;
                revoked_reason = closed_rx.recv().await;
                send_channel_message(&mut ws, &channel_for_ws, tunnel_wake("b")).await;
                up_rx.recv().await.unwrap();
                assert!(
                    okou_node::instance::status(&live_config)
                        .unwrap()
                        .unwrap()
                        .connected
                );
                stop_node.cancel();
            } else if msg.action == action::CLOSE {
                break;
            }
        }
        (revoked_reason, closed_rx)
    });

    let api_server = MockServer::start_async().await;
    let host_id_reg = host_id.clone();
    api_server
        .mock_async(move |when, then| {
            when.method(POST).path("/api/computer-use/hosts/register");
            then.status(200).json_body(json!({
                "hostId": host_id_reg,
                "connectionGeneration": 1,
                "livenessMode": "presence",
                "presenceOnly": true,
                "commandNotifications": {
                    "channelName": channel_name,
                    "eventName": "commandsChanged"
                }
            }));
        })
        .await;
    let rt_path = format!("/api/computer-use/hosts/{host_id}/realtime-token");
    api_server
        .mock_async(move |when, then| {
            when.method(POST).path(rt_path.as_str());
            then.status(200).json_body(json!({
                "keyName": "test.key",
                "timestamp": Utc::now().timestamp_millis(),
                "nonce": "nonce-tunnel",
                "mac": "mac-tunnel",
                "capability": "{}",
                "ttl": 3600000,
                "clientId": "user_1"
            }));
        })
        .await;
    let conn_evt_path = format!("/api/computer-use/hosts/{host_id}/connection-events");
    api_server
        .mock_async(move |when, then| {
            when.method(POST).path(conn_evt_path.as_str());
            then.status(204);
        })
        .await;
    let stop_path = format!("/api/computer-use/hosts/{host_id}/stop");
    api_server
        .mock_async(move |when, then| {
            when.method(POST).path(stop_path.as_str());
            then.status(200)
                .json_body(json!({ "ok": true, "hostId": "stopped" }));
        })
        .await;

    let run_res = tokio::time::timeout(
        Duration::from_secs(15),
        run_node(
            NodeRuntimeOptions {
                config_path: config_path.clone(),
                api_url: api_server.base_url(),
                token_manager: Arc::new(
                    TokenManager::static_token("okou_gw_test".to_string()).unwrap(),
                ),
                installation_id: Uuid::new_v4().to_string(),
                host_name: "Tunnel Box".to_string(),
                home_dir: temp_home.path().to_path_buf(),
                ably_host: Some(format!("127.0.0.1:{ws_port}")),
                ably_rest_host: Some(format!("127.0.0.1:{}", ably_rest.port())),
                shareable: false,
                iroh: NodeIrohOptions::default(),
            },
            shutdown,
        ),
    )
    .await
    .expect("node should stop once the second tunnel is up");
    assert!(run_res.is_ok(), "unexpected error: {run_res:?}");

    assert!(okou_node::instance::status(&config_path).unwrap().is_none());
    let (revoked_reason, mut closed_rx) = ws_task.await.unwrap();
    assert_eq!(revoked_reason.as_deref(), Some("access_revoked"));
    let stopped_reason = tokio::time::timeout(Duration::from_secs(5), closed_rx.recv())
        .await
        .expect("the second tunnel should close when the Node stops");
    assert_eq!(stopped_reason.as_deref(), Some("shutdown"));
    let _ = relay_task.await;
}
