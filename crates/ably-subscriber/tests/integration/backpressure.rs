use crate::support::*;
use ably_subscriber::protocol::{ErrorInfo, ProtocolMessage, action, encode_msg};
use ably_subscriber::{Event, TimingConfig, TokenRequestStatus, subscribe};
use futures_util::SinkExt;
use httpmock::prelude::*;
use std::time::Duration;
use tokio_tungstenite::tungstenite;

#[tokio::test]
async fn forbidden_renewal_closes_socket_before_consumer_drains_events() {
    let http = MockServer::start();
    let ws = MockAblyServer::start().await.unwrap();

    mock_token_endpoint(&http, "testKey.testId");
    let mut config = test_config(ws.port, http.port(), "ch");
    let initial = std::sync::atomic::AtomicBool::new(true);
    let get_token = config.get_token;
    config.get_token = Box::new(move || {
        if initial.swap(false, std::sync::atomic::Ordering::Relaxed) {
            get_token()
        } else {
            Box::pin(async { Err(TokenRequestStatus(403).into()) })
        }
    });

    let (sub, conn) = tokio::join!(subscribe(config), ws.accept_and_handshake("ch", "conn-1"));
    let mut sub = sub.unwrap();
    let mut conn = conn.unwrap();
    let request = ProtocolMessage {
        action: action::AUTH,
        ..Default::default()
    };
    conn.send(tungstenite::Message::Binary(
        encode_msg(&request).unwrap().into(),
    ))
    .await
    .unwrap();

    // Leave Connected queued: fatal renewal must close without consumer progress.
    expect_websocket_close_frame(&mut conn).await.unwrap();
    expect_connected(&mut sub, "initial connection")
        .await
        .unwrap();
    assert!(
        matches!(expect_event(&mut sub, "token provider rejection").await.unwrap(),
        Event::Error {code: 80019, message} if message.contains("403"))
    );
    expect_subscription_closed(&mut sub, "forbidden renewal")
        .await
        .unwrap();
}

#[tokio::test]
async fn error_with_undrained_events_closes_socket_before_subscription_close() {
    let http = MockServer::start();
    let ws = MockAblyServer::start().await.unwrap();
    mock_token_endpoint(&http, "testKey.testId");

    let ws_port = ws.port;
    let (closed_tx, closed_rx) = tokio::sync::oneshot::channel::<()>();
    let server_task = tokio::spawn(async move {
        let mut conn = ws.accept_and_handshake("ch", "conn-1").await.unwrap();
        let error = ProtocolMessage {
            action: action::ERROR,
            error: Some(ErrorInfo {
                code: 40000,
                status_code: Some(400),
                message: "bad request".into(),
            }),
            ..Default::default()
        };
        conn.send(tungstenite::Message::Binary(
            encode_msg(&error).unwrap().into(),
        ))
        .await
        .unwrap();

        expect_websocket_close_frame(&mut conn).await.unwrap();
        closed_tx.send(()).unwrap();
    });

    let timing = TimingConfig::default();

    let sub = subscribe(test_config_with_timing(ws_port, http.port(), "ch", timing))
        .await
        .unwrap();

    // Leave Connected queued: a fatal error must close without consumer progress.
    tokio::time::timeout(Duration::from_secs(5), closed_rx)
        .await
        .expect("timed out waiting for socket close before subscription close")
        .unwrap();
    sub.close();
    join_server_task(server_task, "mock server").await.unwrap();
}

#[tokio::test]
async fn channel_error_with_undrained_events_closes_socket_before_subscription_close() {
    let http = MockServer::start();
    let ws = MockAblyServer::start().await.unwrap();
    mock_token_endpoint(&http, "testKey.testId");

    let ws_port = ws.port;
    let (closed_tx, closed_rx) = tokio::sync::oneshot::channel::<()>();
    let server_task = tokio::spawn(async move {
        let mut conn = ws.accept_and_handshake("ch", "conn-1").await.unwrap();
        let error = ProtocolMessage {
            action: action::ERROR,
            channel: Some("ch".into()),
            error: Some(ErrorInfo {
                code: 40001,
                status_code: Some(400),
                message: "channel failed".into(),
            }),
            ..Default::default()
        };
        conn.send(tungstenite::Message::Binary(
            encode_msg(&error).unwrap().into(),
        ))
        .await
        .unwrap();

        expect_websocket_close_frame(&mut conn).await.unwrap();
        closed_tx.send(()).unwrap();
    });

    let timing = TimingConfig::default();

    let sub = subscribe(test_config_with_timing(ws_port, http.port(), "ch", timing))
        .await
        .unwrap();

    // Leave Connected queued: channel failure must close without consumer progress.
    tokio::time::timeout(Duration::from_secs(5), closed_rx)
        .await
        .expect("timed out waiting for channel error socket close")
        .unwrap();
    sub.close();
    join_server_task(server_task, "mock server").await.unwrap();
}
