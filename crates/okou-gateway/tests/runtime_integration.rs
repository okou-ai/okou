use std::fs;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use ably_subscriber::protocol::{
    AblyMessage, ConnectionDetails, ProtocolMessage, action, decode_msg, encode_msg, flags,
};
use base64::Engine as _;
use chrono::Utc;
use futures_util::{SinkExt, StreamExt};
use httpmock::prelude::*;
use serde_json::{Value, json};
use tokio::net::TcpListener;
use tokio_tungstenite::tungstenite::Message as WsMessage;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use okou_gateway::runtime::{GatewayRuntimeOptions, run_gateway};

#[tokio::test]
async fn gateway_registers_enters_ably_presence_executes_directories_and_shell_and_stops() {
    let temp_home = tempfile::tempdir().unwrap();
    fs::create_dir(temp_home.path().join("project-alpha")).unwrap();

    let host_id = Uuid::new_v4().to_string();
    let dir_cmd_id = Uuid::new_v4().to_string();
    let shell_cmd_id = Uuid::new_v4().to_string();
    let channel_name = format!("computer-use:user_1:org_1:{host_id}:1");

    // 1. Mock Ably REST + WebSocket server to verify MODE_PRESENCE + PRESENCE ENTER
    //    and deliver a `commands_changed` notification.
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
    let seen_attach_flags = Arc::new(Mutex::new(None::<i32>));
    let seen_presence_enter = Arc::new(Mutex::new(false));
    let attach_flags_clone = seen_attach_flags.clone();
    let presence_clone = seen_presence_enter.clone();
    let channel_for_ws = channel_name.clone();

    let ws_task = tokio::spawn(async move {
        let (tcp, _) = ws_listener.accept().await.unwrap();
        let mut ws = tokio_tungstenite::accept_async(tcp).await.unwrap();

        let connected = ProtocolMessage {
            action: action::CONNECTED,
            connection_id: Some("conn-1".to_string()),
            connection_key: Some("conn-1!key".to_string()),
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

        while let Some(Ok(frame)) = ws.next().await {
            if let WsMessage::Binary(bytes) = frame {
                let msg = decode_msg(&bytes).unwrap();
                if msg.action == action::ATTACH {
                    *attach_flags_clone.lock().unwrap() = msg.flags;
                    let attached = ProtocolMessage {
                        action: action::ATTACHED,
                        channel: Some(channel_for_ws.clone()),
                        channel_serial: Some("ser-1".to_string()),
                        flags: Some(flags::HAS_PRESENCE),
                        ..Default::default()
                    };
                    ws.send(WsMessage::Binary(encode_msg(&attached).unwrap().into()))
                        .await
                        .unwrap();
                } else if msg.action == action::PRESENCE {
                    *presence_clone.lock().unwrap() = true;
                    let ack = ProtocolMessage {
                        action: action::ACK,
                        msg_serial: msg.msg_serial,
                        ..Default::default()
                    };
                    ws.send(WsMessage::Binary(encode_msg(&ack).unwrap().into()))
                        .await
                        .unwrap();

                    // Push a commands_changed notification.
                    let notify = ProtocolMessage {
                        action: action::MESSAGE,
                        channel: Some(channel_for_ws.clone()),
                        messages: Some(vec![AblyMessage {
                            name: Some("commands_changed".to_string()),
                            data: Some(json!({ "commandId": "notify-1" })),
                            ..Default::default()
                        }]),
                        ..Default::default()
                    };
                    ws.send(WsMessage::Binary(encode_msg(&notify).unwrap().into()))
                        .await
                        .unwrap();
                } else if msg.action == action::CLOSE {
                    break;
                }
            }
        }
    });

    // 2. Mock Okou API server.
    let api_server = MockServer::start_async().await;
    let captured_shell_perm = Arc::new(Mutex::new(None::<String>));
    let completed_payloads = Arc::new(Mutex::new(Vec::<(String, Value)>::new()));
    let next_call_count = Arc::new(Mutex::new(0usize));
    let stop_called = Arc::new(Mutex::new(false));

    let shell_perm_for_reg = captured_shell_perm.clone();
    let host_id_reg = host_id.clone();
    let channel_reg = channel_name.clone();
    api_server
        .mock_async(move |when, then| {
            when.method(POST)
                .path("/api/computer-use/hosts/register")
                .header("authorization", "Bearer vm0_host_test_token");
            then.status(200).json_body(json!({
                "hostId": host_id_reg,
                "connectionGeneration": 1,
                "livenessMode": "presence",
                "presenceOnly": true,
                "commandNotifications": {
                    "channelName": channel_reg,
                    "eventName": "commands_changed"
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
                "nonce": "nonce-1",
                "mac": "mac-1",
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

    let next_path = format!("/api/computer-use/hosts/{host_id}/commands/next");
    let dir_cmd_id_next = dir_cmd_id.clone();
    let shell_cmd_id_next = shell_cmd_id.clone();
    let next_counter = next_call_count.clone();
    api_server
        .mock_async(move |when, then| {
            when.method(POST).path(next_path.as_str());
            then.respond_with(move |req: &HttpMockRequest| {
                let req_json: Value = serde_json::from_slice(req.body().as_ref()).unwrap();
                if let Some(caps) = req_json
                    .get("supportedCapabilities")
                    .and_then(Value::as_array)
                {
                    for cap in caps {
                        if let Some(s) = cap.as_str()
                            && let Some(perm) = s.strip_prefix("shell.permission:")
                        {
                            *shell_perm_for_reg.lock().unwrap() = Some(perm.to_string());
                        }
                    }
                }
                let mut count = next_counter.lock().unwrap();
                *count += 1;
                let now_iso = Utc::now().to_rfc3339();
                let body = match *count {
                    1 => json!({
                        "status": "command",
                        "command": {
                            "id": dir_cmd_id_next,
                            "kind": "directories.list",
                            "payload": { "path": "~" },
                            "timeoutMs": 15000,
                            "createdAt": now_iso,
                            "claimedAt": now_iso
                        }
                    }),
                    2 => {
                        let perm = shell_perm_for_reg.lock().unwrap().clone().unwrap();
                        json!({
                            "status": "command",
                            "command": {
                                "id": shell_cmd_id_next,
                                "kind": "shell.cmd",
                                "payload": {
                                    "command": "echo okou-gateway-e2e-ok",
                                    "waitMs": 5000,
                                    "shellPermissionId": perm
                                },
                                "timeoutMs": 30000,
                                "createdAt": now_iso,
                                "claimedAt": now_iso
                            }
                        })
                    }
                    _ => json!({ "status": "idle" }),
                };
                HttpMockResponse::builder()
                    .status(200)
                    .header("content-type", "application/json")
                    .body(body.to_string())
                    .build()
            });
        })
        .await;

    let shutdown = CancellationToken::new();
    let shutdown_on_complete = shutdown.clone();
    let completed_store = completed_payloads.clone();
    let complete_prefix = format!("/api/computer-use/hosts/{host_id}/commands/");
    api_server
        .mock_async(move |when, then| {
            when.method(POST).path_prefix(complete_prefix.as_str());
            then.respond_with(move |req: &HttpMockRequest| {
                let body: Value = serde_json::from_slice(req.body().as_ref()).unwrap();
                let path = req.uri().path().to_string();
                let mut store = completed_store.lock().unwrap();
                store.push((path, body));
                if store.len() >= 2 {
                    shutdown_on_complete.cancel();
                }
                HttpMockResponse::builder()
                    .status(200)
                    .header("content-type", "application/json")
                    .body(r#"{"ok":true}"#)
                    .build()
            });
        })
        .await;

    let stop_path = format!("/api/computer-use/hosts/{host_id}/stop");
    let stop_flag = stop_called.clone();
    api_server
        .mock_async(move |when, then| {
            when.method(POST).path(stop_path.as_str());
            then.respond_with(move |_req: &HttpMockRequest| {
                *stop_flag.lock().unwrap() = true;
                HttpMockResponse::builder()
                    .status(200)
                    .header("content-type", "application/json")
                    .body(r#"{"ok":true,"hostId":"stopped"}"#)
                    .build()
            });
        })
        .await;

    let run_result = tokio::time::timeout(
        Duration::from_secs(20),
        run_gateway(
            GatewayRuntimeOptions {
                api_url: api_server.base_url(),
                token: "vm0_host_test_token".to_string(),
                installation_id: Uuid::new_v4().to_string(),
                host_name: "Linux CI Box".to_string(),
                home_dir: temp_home.path().to_path_buf(),
                gateway_bin: None,
                enable_shell: true,
                ably_host: Some(format!("127.0.0.1:{ws_port}")),
                ably_rest_host: Some(format!("127.0.0.1:{}", ably_rest.port())),
            },
            shutdown,
        ),
    )
    .await
    .expect("gateway runtime should shut down after completing commands");

    assert!(run_result.is_ok(), "unexpected error: {run_result:?}");
    let _ = ws_task.await;

    // Verify Ably presence was requested and entered.
    let attach_flags = seen_attach_flags.lock().unwrap().unwrap();
    assert_ne!(attach_flags & flags::MODE_SUBSCRIBE, 0);
    assert_ne!(attach_flags & flags::MODE_PRESENCE, 0);
    assert!(*seen_presence_enter.lock().unwrap());

    // Verify both commands completed with expected results.
    let completions = completed_payloads.lock().unwrap();
    assert_eq!(completions.len(), 2);

    let (dir_path, dir_body) = &completions[0];
    assert!(dir_path.contains(&dir_cmd_id));
    assert_eq!(
        dir_body.get("status").and_then(Value::as_str),
        Some("succeeded")
    );
    let dirs = dir_body
        .get("result")
        .and_then(|r| r.get("directories"))
        .and_then(Value::as_array)
        .unwrap();
    assert_eq!(dirs.len(), 1);
    assert_eq!(
        dirs[0].get("name").and_then(Value::as_str),
        Some("project-alpha")
    );

    let (shell_path, shell_body) = &completions[1];
    assert!(shell_path.contains(&shell_cmd_id));
    assert_eq!(
        shell_body.get("status").and_then(Value::as_str),
        Some("succeeded")
    );
    let output_b64 = shell_body
        .get("result")
        .and_then(|r| r.get("outputBase64"))
        .and_then(Value::as_str)
        .unwrap();
    let output = String::from_utf8(
        base64::engine::general_purpose::STANDARD
            .decode(output_b64)
            .unwrap(),
    )
    .unwrap();
    assert!(output.contains("okou-gateway-e2e-ok"), "output: {output:?}");

    // Verify graceful stop was reported to API.
    assert!(*stop_called.lock().unwrap());
}
