use super::*;
use crate::{
    api::{ApiClient, TokenManager},
    directories::DirectoryBrowser,
    node::{
        context::{NodeContext, NodeContextOptions, NodeKind},
        ticket::TicketKeys,
    },
    runtime::DeviceGrant,
};
use ably_subscriber::protocol::{ProtocolMessage, action, decode_msg, encode_msg};
use futures_util::{SinkExt, StreamExt};
use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
use serde_json::json;
use tokio::{
    net::{TcpListener, TcpStream},
    time::timeout,
};
use tokio_tungstenite::{WebSocketStream, accept_async, tungstenite::Message};

fn node(home: &tempfile::TempDir) -> Arc<NodeContext> {
    NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        node_id: Some("host".into()),
        keys: TicketKeys::from_static(Default::default()),
        directories: Arc::new(DirectoryBrowser::new(home.path().into())),
    })
}

fn grant() -> DeviceGrant {
    DeviceGrant {
        connection_id: "host".into(),
        endpoint_id: "a".repeat(64),
        channel: "old".into(),
    }
}

fn token(channel: &str, id: &str, nonce: &str) -> TokenRequest {
    TokenRequest {
        key_name: "test.key".into(),
        client_id: Some(id.into()),
        capability: json!({(channel): ["presence", "subscribe"]}).to_string(),
        nonce: nonce.into(),
        timestamp: 1,
        ttl: None,
        mac: "test".into(),
    }
}

type Socket = WebSocketStream<TcpStream>;

async fn send(socket: &mut Socket, frame: ProtocolMessage) {
    socket
        .send(Message::Binary(encode_msg(&frame).unwrap().into()))
        .await
        .unwrap();
}

async fn receive(socket: &mut Socket, expected: i32) -> ProtocolMessage {
    loop {
        let data = socket.next().await.unwrap().unwrap().into_data();
        let frame = decode_msg(&data).unwrap();
        if frame.action != action::HEARTBEAT {
            assert_eq!(frame.action, expected);
            return frame;
        }
    }
}

async fn attach(listener: &TcpListener, channel: &str) -> Socket {
    let mut socket = accept_async(listener.accept().await.unwrap().0)
        .await
        .unwrap();
    send(
        &mut socket,
        ProtocolMessage {
            action: action::CONNECTED,
            connection_id: Some("connection".into()),
            connection_key: Some("connection!key".into()),
            ..Default::default()
        },
    )
    .await;
    assert_eq!(
        receive(&mut socket, action::ATTACH)
            .await
            .channel
            .as_deref(),
        Some(channel)
    );
    send(
        &mut socket,
        ProtocolMessage {
            action: action::ATTACHED,
            channel: Some(channel.into()),
            ..Default::default()
        },
    )
    .await;
    assert_eq!(
        receive(&mut socket, action::PRESENCE)
            .await
            .channel
            .as_deref(),
        Some(channel)
    );
    socket
}

async fn renew(socket: &mut Socket) {
    send(
        socket,
        ProtocolMessage {
            action: action::AUTH,
            ..Default::default()
        },
    )
    .await;
}

fn response(value: impl serde::Serialize) -> RawHttpAction {
    RawHttpAction::Respond(json_response(
        "200 OK",
        &serde_json::to_string(&value).unwrap(),
    ))
}

fn loopback_config(
    api: &RawHttpTestServer,
    exchange: &RawHttpTestServer,
    listener: &TcpListener,
) -> SubscribeConfig {
    let mut config = grant().presence_config(api_client(api));
    config.host = Some(listener.local_addr().unwrap().to_string());
    config.rest_host = Some(exchange.url().trim_start_matches("http://").into());
    config
}

fn api_client(api: &RawHttpTestServer) -> ApiClient {
    ApiClient::with_token_manager(
        api.url(),
        Arc::new(TokenManager::static_token("test".into()).unwrap()),
    )
    .unwrap()
}

async fn assert_waits_for_shutdown(loss: &AuthorityLoss, result: Result<(), String>) {
    let shutdown = CancellationToken::new();
    let service = loss.finish(result, &shutdown);
    tokio::pin!(service);
    assert!(futures_util::poll!(&mut service).is_pending());
    shutdown.cancel();
    service.await.unwrap();
}

#[tokio::test]
async fn renewal_rotates_only_on_a_changed_target_and_retires_the_old_client() {
    for (channel, id) in [("new", "host"), ("new", "user"), ("old", "host")] {
        recover(channel, id, false).await;
    }
}

#[tokio::test]
async fn terminal_ably_error_recovers_on_the_same_registration() {
    recover("old", "user", true).await;
}

#[tokio::test]
async fn renewal_denial_survives_concurrent_host_teardown() {
    let home = tempfile::tempdir().unwrap();
    let node = node(&home);
    let loss = AuthorityLoss::default();
    let stop = CancellationToken::new();
    let denied = Arc::new(tokio::sync::Notify::new());
    let exchange = RawHttpTestServer::spawn(vec![response(json!({
        "token": "initial", "clientId": "user", "expires": 4_102_444_800_000_i64
    }))])
    .await;
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let api = RawHttpTestServer::spawn(vec![
        response(token("old", "user", "initial")),
        RawHttpAction::Respond(json_response(
            "409 Conflict",
            r#"{"error":{"code":"HOST_CONNECTION_INVALID"}}"#,
        )),
    ])
    .await;
    let config = || {
        let mut config = loopback_config(&api, &exchange, &listener);
        let fetch = config.get_token;
        let signal = denied.clone();
        config.get_token = Box::new(move || {
            let request = fetch();
            let signal = signal.clone();
            Box::pin(async move { request.await.inspect_err(|_| signal.notify_one()) })
        });
        config
    };
    let work = async {
        let mut socket = attach(&listener, "old").await;
        renew(&mut socket).await;
        denied.notified().await;
        // A failed state update stops presence while the subscriber is closing.
        stop.cancel();
        receive(&mut socket, action::CLOSE).await;
    };
    let ((), result) = timeout(Duration::from_secs(10), async {
        tokio::join!(biased; work, run(&node, &loss, &stop, config, |_| {}, async |_| Ok(())))
    })
    .await
    .unwrap();
    result.unwrap();
    // The host returns the state error, even after joining the listener.
    assert_waits_for_shutdown(&loss, Err("HTTP 503".into())).await;
    api.assert_finished().await;
    exchange.assert_finished().await;
}

#[tokio::test]
async fn access_conflict_allows_upgrade_only_after_withdrawing_the_same_endpoint() {
    let conflict = r#"{"error":{"code":"HOST_CONNECTION_INVALID"}}"#;
    for (status, body) in [
        ("200 OK", r#"{"ok":true,"hostId":"host"}"#),
        ("409 Conflict", conflict),
        ("503 Service Unavailable", "{}"),
    ] {
        let home = tempfile::tempdir().unwrap();
        let grant = grant();
        let api = RawHttpTestServer::spawn(vec![
            response(token("old", "user", "initial")),
            RawHttpAction::Respond(json_response("409 Conflict", conflict)),
            RawHttpAction::Respond(json_response(status, body)),
        ])
        .await;
        let exchange = RawHttpTestServer::spawn(vec![response(json!({
            "token": "initial", "clientId": "user", "expires": 4_102_444_800_000_i64
        }))])
        .await;
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = api_client(&api);
        let node = node(&home);
        let loss = AuthorityLoss::default();
        let revoked = node.session_token();
        let stop = CancellationToken::new();
        let work = async {
            let mut socket = attach(&listener, "old").await;
            receive(&mut socket, action::CLOSE).await;
        };
        // Exercise the access check made on attachment with an active session.
        let handle = async |request: v3_presence::Request| {
            if request.route == "accessChanged" {
                client
                    .v3_access(&grant.connection_id, &grant.endpoint_id, false)
                    .await?;
            }
            Ok(())
        };
        let ((), result) = timeout(Duration::from_secs(10), async {
            tokio::join!(
                work,
                run(
                    &node,
                    &loss,
                    &stop,
                    || loopback_config(&api, &exchange, &listener),
                    |_| {},
                    handle
                )
            )
        })
        .await
        .unwrap();
        assert!(revoked.is_cancelled());
        let withdrawal = client
            .stop_host(&grant.connection_id, &grant.endpoint_id)
            .await;
        loss.withdrawal(&node, withdrawal);
        let requests = api.assert_finished_with_requests().await;
        assert!(requests[1].starts_with("POST /api/computer-use/hosts/host/v3-access "));
        assert!(requests[2].starts_with("POST /api/node-tunnel/v3/unregister "));
        assert!(requests.iter().all(|r| r.contains(&grant.endpoint_id)));
        exchange.assert_finished().await;
        if status == "200 OK" {
            let shutdown = CancellationToken::new();
            assert!(
                matches!(
                    futures_util::poll!(Box::pin(loss.finish(result, &shutdown))),
                    std::task::Poll::Ready(Err(_))
                ),
                "valid endpoint must return to the managed upgrade path"
            );
        } else {
            assert_waits_for_shutdown(&loss, result).await;
        }
    }
}

async fn recover(channel: &str, id: &str, terminal: bool) {
    let home = tempfile::tempdir().unwrap();
    let signed = [
        token("old", "user", "initial"),
        token("old", "user", "renew"),
        token(channel, id, "rotate"),
    ];
    let api = RawHttpTestServer::spawn(
        signed
            .iter()
            .map(response)
            .chain([RawHttpAction::Respond(json_response("409 Conflict", "{}"))])
            .collect(),
    )
    .await;
    let responses = signed.iter().map(|request| {
        response(json!({
            "token": request.nonce,
            "clientId": request.client_id,
            "expires": 4_102_444_800_000_i64
        }))
    });
    let exchange = RawHttpTestServer::spawn(responses.collect()).await;
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let node = node(&home);
    let loss = AuthorityLoss::default();
    let config = || loopback_config(&api, &exchange, &listener);
    let stop = CancellationToken::new();
    let (online, mut status) = watch::channel(false);
    let work = async {
        let mut old = attach(&listener, "old").await;
        let previous = node.v3().unwrap();
        renew(&mut old).await;
        assert_eq!(
            receive(&mut old, action::AUTH)
                .await
                .auth
                .unwrap()
                .access_token,
            "renew"
        );
        status.wait_for(|&active| active).await.unwrap();
        if terminal {
            send(
                &mut old,
                ProtocolMessage {
                    action: action::ERROR,
                    error: Some(ably_subscriber::protocol::ErrorInfo {
                        code: 80000,
                        ..Default::default()
                    }),
                    ..Default::default()
                },
            )
            .await;
            status.wait_for(|&active| !active).await.unwrap();
            raw_http_test_support::clock::advance_timer_phase(FIRST_RETRY + Duration::from_secs(1))
                .await;
        } else {
            renew(&mut old).await;
            // A changed credential may only be exchanged for a fresh connection.
            receive(&mut old, action::CLOSE).await;
        }
        let mut new = attach(&listener, channel).await;
        assert!(!Arc::ptr_eq(&previous, &node.v3().unwrap()));
        status.wait_for(|&active| active).await.unwrap();
        let revoked = node.session_token();
        renew(&mut new).await;
        revoked.cancelled().await;
        assert!(!*status.borrow());
    };
    let (result, ()) = timeout(Duration::from_secs(10), async {
        tokio::join!(
            run(
                &node,
                &loss,
                &stop,
                config,
                |active| {
                    online.send_replace(active);
                },
                async |_| Ok(())
            ),
            work
        )
    })
    .await
    .unwrap();
    assert_waits_for_shutdown(&loss, result).await;
    let requests = api.assert_finished_with_requests().await;
    assert_eq!(requests.len(), 4);
    for request in requests {
        assert!(request.starts_with("POST /api/node-tunnel/v3/realtime-token "));
        assert!(request.contains(&"a".repeat(64)));
    }
    let exchanges = exchange.assert_finished_with_requests().await;
    assert_eq!(exchanges.len(), signed.len());
    for (exchange, expected) in exchanges.iter().zip(signed) {
        let body = exchange.split_once("\r\n\r\n").unwrap().1;
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(body).unwrap(),
            json!(expected)
        );
    }
}

#[test]
fn ambiguous_or_incomplete_targets_are_not_usable() {
    let mut request = token("ch", "id", "nonce");
    for capability in [
        json!({"one":["presence","subscribe"],"two":["presence","subscribe"]}),
        json!({"*":["presence","subscribe"]}),
        json!({"ch":["subscribe"]}),
        json!({"ch":["presence"]}),
    ] {
        request.capability = capability.to_string();
        assert!(Target::from_request(&request).is_none());
    }
}

#[tokio::test(start_paused = true)]
async fn repeated_rotation_and_short_connections_back_off_until_stable() {
    let mut retry = Recovery::default();
    assert!(retry.retry(true).is_zero());
    for expected in [5, 10, 20, 40, 80, 160, 300, 300] {
        retry.attached = Some(Instant::now());
        tokio::time::advance(Duration::from_secs(59)).await;
        let max = Duration::from_secs(expected);
        assert!((max * 4 / 5..=max).contains(&retry.retry(true)));
    }
    retry.attached = Some(Instant::now());
    tokio::time::advance(STABLE).await;
    assert!(retry.retry(true).is_zero());
}

#[tokio::test(start_paused = true)]
async fn temporary_setup_failure_retries_but_denied_credentials_and_shutdown_stop_recovery() {
    for status in [401, 403, 409, 503] {
        let home = tempfile::tempdir().unwrap();
        let node = node(&home);
        let loss = AuthorityLoss::default();
        let attempts = std::sync::atomic::AtomicUsize::new(0);
        let config = || {
            let status = if attempts.fetch_add(1, std::sync::atomic::Ordering::Relaxed) == 0 {
                503
            } else {
                status
            };
            SubscribeConfig::new(
                Box::new(move || Box::pin(async move { Err(TokenRequestStatus(status).into()) })),
                "ch",
            )
        };
        let stop = CancellationToken::new();
        let revoked = node.session_token();
        let running = run(
            &node,
            &loss,
            &stop,
            config,
            |_| panic!("unexpected change"),
            async |_| Ok(()),
        );
        tokio::pin!(running);
        assert!(futures_util::poll!(&mut running).is_pending());
        tokio::time::advance(FIRST_RETRY + Duration::from_secs(1)).await;
        if status == 503 {
            assert!(futures_util::poll!(&mut running).is_pending());
            stop.cancel();
            running.await.unwrap();
        } else {
            assert!(matches!(
                futures_util::poll!(&mut running),
                std::task::Poll::Ready(Ok(()))
            ));
        }
        assert_eq!(revoked.is_cancelled(), status != 503);
        assert_eq!(attempts.load(std::sync::atomic::Ordering::Relaxed), 2);
    }
}
