use std::time::Duration;

use runner_browser::{AllowAllPolicy, ProxyExit, ProxyExitReason, ProxyLimits};
use serde_json::json;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio_util::sync::CancellationToken;

use crate::common::{Harness, upgrade_header, within};

#[tokio::test]
async fn shared_provider_keeps_independent_browser_roots_and_request_ids() {
    let harness = Harness::new().await;
    let mut one = harness.client().await;
    let mut two = harness.client().await;
    let a = one.attach("A", true, None).await;
    let b = two.attach("A", true, None).await;
    assert_ne!(a, b);
    assert_eq!(
        harness.provider.edit(|browser| browser.roots().len()).await,
        3
    );
    let (a, b) = tokio::join!(
        one.result("Future.echo", json!({"peer":1}), Some(&a)),
        two.result("Future.echo", json!({"peer":2}), Some(&b)),
    );
    assert_eq!(a, json!({"opaque":{"peer":1}}));
    assert_eq!(b, json!({"opaque":{"peer":2}}));
    drop(one);
    assert_eq!(
        two.result("Future.echo", json!({"stillOpen":true}), None)
            .await,
        json!({"opaque":{"stillOpen":true}})
    );
    harness.finish().await;
}

#[tokio::test]
async fn provider_close_wins_and_remains_the_exit_after_explicit_close() {
    let harness = Harness::new().await;
    let client = harness.client().await;
    harness.provider.edit(|browser| browser.close(4001)).await;
    let exit = within(harness.proxy.wait_closed()).await;
    assert_eq!(exit.reason, ProxyExitReason::UpstreamSocketClosed);
    assert_eq!(exit.close_code, Some(4001));
    client.assert_closed().await;
    assert_eq!(
        harness.proxy.close(ProxyExitReason::Closed.into()).await,
        exit
    );
    harness.finish().await;
}

#[tokio::test]
async fn invalid_upstream_message_terminates_the_transport() {
    let harness = Harness::new().await;
    let client = harness.client().await;
    harness.provider.edit(|browser| browser.send_binary()).await;
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::UpstreamSocketError
    );
    client.assert_closed().await;
    harness.finish().await;
}

#[tokio::test]
async fn last_client_counts_only_after_the_upgrade() {
    let harness = Harness::new().await;
    let client = harness.client().await;
    drop(client);
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::LastClientDisconnected
    );
    assert!(!harness.proxy.expect_reconnect(Duration::from_secs(1)));
    harness.finish().await;
}

async fn abandoned_upgrade(cancel_stream: bool) {
    let harness = Harness::new().await;
    let mut sibling = harness.client().await;
    let mut acquisition = harness
        .provider
        .hold("Target.attachToBrowserTarget", None)
        .await;
    let cancel = CancellationToken::new();
    let mut stream = harness.stream(8192, cancel.clone());
    within(stream.write_all(upgrade_header().as_bytes()))
        .await
        .unwrap();
    acquisition.observed().await;

    // One pending read proves the HTTP 101 has not preceded the native attach.
    let mut byte = [0; 1];
    assert!(futures_util::poll!(std::pin::pin!(stream.read(&mut byte))).is_pending());
    if cancel_stream {
        cancel.cancel();
        assert_eq!(within(stream.read(&mut byte)).await.unwrap(), 0);
    }
    drop(stream);
    let mut release = harness.provider.hold("Target.detachFromTarget", None).await;
    acquisition.resume(&harness.provider).await;
    release.observed().await;
    assert_eq!(
        sibling
            .result("Future.echo", json!({"sibling":true}), None)
            .await,
        json!({"opaque":{"sibling":true}})
    );
    release.resume(&harness.provider).await;
    assert_eq!(
        harness.provider.edit(|browser| browser.roots().len()).await,
        2
    );
    harness.finish().await;
}

#[tokio::test]
async fn disconnected_http_upgrade_reclaims_its_late_root() {
    abandoned_upgrade(false).await;
}

#[tokio::test]
async fn cancelled_stream_reclaims_its_late_root() {
    abandoned_upgrade(true).await;
}

#[tokio::test]
async fn loopback_tcp_reset_reclaims_a_browser_root_before_reusing_the_slot() {
    let harness = Harness::new().await;
    let mut sibling = harness.client().await;
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let client = tokio::net::TcpSocket::new_v4().unwrap();
    client.set_zero_linger().unwrap();
    let mut stream = within(client.connect(listener.local_addr().unwrap()))
        .await
        .unwrap();
    let (runner, _) = within(listener.accept()).await.unwrap();
    harness.proxy.serve_stream(runner, CancellationToken::new());
    let mut acquisition = harness
        .provider
        .hold("Target.attachToBrowserTarget", None)
        .await;
    within(stream.write_all(upgrade_header().as_bytes()))
        .await
        .unwrap();
    acquisition.observed().await;
    drop(stream);
    let mut detach = harness.provider.hold("Target.detachFromTarget", None).await;
    acquisition.resume(&harness.provider).await;
    detach.observed().await;
    detach.resume(&harness.provider).await;
    assert_eq!(
        sibling.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    harness.finish().await;
}

#[tokio::test]
async fn late_root_reclamation_failure_retires_unknown_native_state() {
    let harness = Harness::new().await;
    let client = harness.client().await;
    let mut acquisition = harness
        .provider
        .hold("Target.attachToBrowserTarget", None)
        .await;
    let mut stream = harness.stream(8192, CancellationToken::new());
    within(stream.write_all(upgrade_header().as_bytes()))
        .await
        .unwrap();
    acquisition.observed().await;
    drop(stream);
    harness
        .provider
        .edit(|browser| browser.reject_detach = true)
        .await;
    acquisition.resume(&harness.provider).await;
    let exit = within(harness.proxy.wait_closed()).await;
    assert_eq!(exit.reason, ProxyExitReason::ControlTransportRetired);
    client.assert_closed().await;
    harness.finish().await;
}

#[tokio::test]
async fn native_root_retirement_makes_a_late_detach_error_irrelevant() {
    let harness = Harness::new().await;
    let mut sibling = harness.client().await;
    let other = harness.client().await;
    let mut detach = harness.provider.hold("Target.detachFromTarget", None).await;
    drop(other);
    let session = detach.observed().await.params["sessionId"]
        .as_str()
        .unwrap()
        .to_owned();
    harness
        .provider
        .edit(move |browser| browser.detach(&session))
        .await;
    detach
        .reject(&harness.provider, -32000, "Already retired")
        .await;
    assert_eq!(
        sibling.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    harness.finish().await;
}

#[tokio::test]
async fn detach_failure_for_an_attached_peer_retires_the_transport() {
    let harness = Harness::new().await;
    let client = harness.client().await;
    let mut other = harness.client().await;
    other.result("Target.getTargets", json!({}), None).await;
    harness
        .provider
        .edit(|browser| browser.reject_detach = true)
        .await;
    drop(other);
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::ControlTransportRetired
    );
    client.assert_closed().await;
    harness.finish().await;
}

#[tokio::test]
async fn unexpected_root_retirement_only_disconnects_its_owner() {
    let harness = Harness::new().await;
    let one = harness.client().await;
    let mut two = harness.client().await;
    harness
        .provider
        .edit(|browser| {
            let id = browser.roots()[1].clone();
            browser.detach(&id);
        })
        .await;
    one.assert_closed().await;
    assert_eq!(
        two.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    harness.finish().await;
}

#[tokio::test]
async fn empty_and_default_peer_roots_release_attached_page_sessions() {
    for root in [None, Some("")] {
        let harness = Harness::new().await;
        let mut sibling = harness.client().await;
        let mut other = harness.client().await;
        let session = other.attach("A", true, root).await;
        let mut detach = harness.provider.hold("Target.detachFromTarget", None).await;
        drop(other);
        let release = detach.observed().await;
        assert_ne!(release.params["sessionId"], session);
        detach.resume(&harness.provider).await;
        assert_eq!(
            harness.provider.edit(|browser| browser.roots().len()).await,
            2
        );
        assert_eq!(
            sibling.result("Runtime.enable", json!({}), None).await,
            json!({})
        );
        harness.finish().await;
    }
}

#[tokio::test]
async fn provider_loss_during_close_ends_both_existing_and_connecting_peers() {
    for connecting in [false, true] {
        let harness = Harness::new().await;
        let mut client = harness.client().await;
        harness
            .provider
            .edit(|browser| browser.put("C", "page", "https://example.test/c", 0, 3, None))
            .await;
        let mut waiting = None;
        let mut connected = None;
        if connecting {
            let mut acquisition = harness
                .provider
                .hold("Target.attachToBrowserTarget", None)
                .await;
            let mut stream = harness.stream(8192, CancellationToken::new());
            within(stream.write_all(upgrade_header().as_bytes()))
                .await
                .unwrap();
            acquisition.observed().await;
            waiting = Some(stream);
        } else {
            connected = Some(harness.client().await);
        }
        let mut close = harness.provider.hold("Target.closeTarget", Some("A")).await;
        client
            .send("Target.closeTarget", json!({"targetId":"A"}), None)
            .await;
        close.observed().await;
        harness.provider.edit(|browser| browser.close(4000)).await;
        assert_eq!(
            within(harness.proxy.wait_closed()).await.reason,
            ProxyExitReason::UpstreamSocketClosed
        );
        client.assert_closed().await;
        if let Some(other) = connected {
            other.assert_closed().await;
        }
        if let Some(mut stream) = waiting {
            assert_eq!(
                within(stream.read_u8()).await.unwrap_err().kind(),
                std::io::ErrorKind::UnexpectedEof
            );
        }
        let recovered = Harness::recover(harness.provider).await;
        let mut client = recovered.client().await;
        assert_eq!(
            client
                .result("Browser.getWindowForTarget", json!({"targetId":"C"}), None)
                .await["windowId"],
            0
        );
        assert_eq!(
            recovered.provider.edit(|browser| browser.pages(1)).await,
            ["B"]
        );
        recovered.finish().await;
    }
}

#[tokio::test]
async fn close_joins_all_the_streams_even_during_acquisition() {
    let harness = Harness::new().await;
    let connected = harness.client().await;
    let incomplete_headers = harness.stream(8192, CancellationToken::new());
    let mut acquisition = harness
        .provider
        .hold("Target.attachToBrowserTarget", None)
        .await;
    let mut stream = harness.stream(8192, CancellationToken::new());
    within(stream.write_all(upgrade_header().as_bytes()))
        .await
        .unwrap();
    acquisition.observed().await;
    let (closed, observed) = tokio::join!(
        within(harness.proxy.close(ProxyExit {
            reason: ProxyExitReason::Closed,
            close_code: Some(27)
        })),
        within(harness.proxy.wait_closed()),
    );
    assert_eq!(closed, observed);
    assert_eq!(closed.reason, ProxyExitReason::Closed);
    assert_eq!(closed.close_code, None);
    assert_eq!(
        within(stream.read_u8()).await.unwrap_err().kind(),
        std::io::ErrorKind::UnexpectedEof
    );
    let mut headers = incomplete_headers;
    assert_eq!(
        within(headers.read_u8()).await.unwrap_err().kind(),
        std::io::ErrorKind::UnexpectedEof
    );
    connected.assert_closed().await;
    let mut late = harness.stream(8192, CancellationToken::new());
    assert_eq!(
        within(late.read_u8()).await.unwrap_err().kind(),
        std::io::ErrorKind::UnexpectedEof
    );
    harness.finish().await;
}

#[tokio::test]
async fn owner_cancellation_closes_established_peers() {
    let (provider, connector) = Harness::provider();
    let owner = CancellationToken::new();
    let proxy = Harness::start(
        &connector,
        std::sync::Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        owner.clone(),
    )
    .await
    .unwrap();
    let harness = Harness { proxy, provider };
    let client = harness.client().await;
    owner.cancel();
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::OwnerCancelled
    );
    client.assert_closed().await;
    harness.finish().await;
}

#[tokio::test(start_paused = true)]
async fn unclaimed_start_expires_without_a_client() {
    let harness = Harness::new().await;
    tokio::time::advance(ProxyLimits::default().unclaimed_timeout).await;
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::UnclaimedListenerTimeout
    );
    harness.finish().await;
}

#[tokio::test(start_paused = true)]
async fn reconnect_window_bridges_the_last_disconnect() {
    let harness = Harness::new().await;
    let old = harness.client().await;
    assert!(harness.proxy.expect_reconnect(Duration::from_secs(10)));
    drop(old);
    let mut new = harness.client().await;
    tokio::time::advance(Duration::from_secs(10)).await;
    assert_eq!(
        new.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    drop(new);
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::LastClientDisconnected
    );
    harness.finish().await;
}

#[tokio::test(start_paused = true)]
async fn expired_reconnect_window_does_not_kill_a_client_that_stayed() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    assert!(harness.proxy.expect_reconnect(Duration::from_secs(10)));
    tokio::time::advance(Duration::from_secs(10)).await;
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    drop(client);
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::LastClientDisconnected
    );
    harness.finish().await;
}

#[tokio::test(start_paused = true)]
async fn expired_reconnect_window_closes_when_the_client_left() {
    let harness = Harness::new().await;
    let client = harness.client().await;
    assert!(harness.proxy.expect_reconnect(Duration::from_secs(10)));
    drop(client);
    tokio::time::advance(Duration::from_secs(10)).await;
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::UnclaimedListenerTimeout
    );
    harness.finish().await;
}

#[test]
fn diagnostic_reason_labels_and_optional_close_code_are_stable() {
    for (reason, label) in [
        (ProxyExitReason::OwnerCancelled, "owner-cancelled"),
        (
            ProxyExitReason::UpstreamSocketClosed,
            "upstream-socket-closed",
        ),
        (
            ProxyExitReason::UpstreamSocketError,
            "upstream-socket-error",
        ),
        (
            ProxyExitReason::ControlTransportRetired,
            "control-transport-retired",
        ),
        (
            ProxyExitReason::NativeClientAborted,
            "native-client-aborted",
        ),
        (ProxyExitReason::WindowRemoved, "window-removed"),
        (
            ProxyExitReason::WindowRefreshFailed,
            "window-refresh-failed",
        ),
        (
            ProxyExitReason::WindowCleanupFailed,
            "window-cleanup-failed",
        ),
        (
            ProxyExitReason::LastClientDisconnected,
            "last-client-disconnected",
        ),
        (
            ProxyExitReason::UnclaimedListenerTimeout,
            "unclaimed-listener-timeout",
        ),
        (ProxyExitReason::StartupFailed, "startup-failed"),
        (ProxyExitReason::Closed, "closed"),
    ] {
        assert_eq!(
            serde_json::to_value(ProxyExit::from(reason)).unwrap(),
            json!({"reason":label})
        );
    }
    for (code, expected) in [
        (999, None),
        (1000, Some(1000)),
        (4999, Some(4999)),
        (5000, None),
    ] {
        let exit = runner_browser::TimedProxyExit::from(ProxyExit {
            reason: ProxyExitReason::UpstreamSocketClosed,
            close_code: Some(code),
        });
        let value = serde_json::to_value(exit).unwrap();
        assert_eq!(
            value.get("closeCode").and_then(serde_json::Value::as_u64),
            expected
        );
        assert!(chrono::DateTime::parse_from_rfc3339(value["closedAt"].as_str().unwrap()).is_ok());
    }
}

#[tokio::test]
async fn upstream_disconnect_during_startup_reports_upstream_unavailable() {
    let (provider, connector) = Harness::provider();
    let mut held = provider.hold("Target.getTargets", None).await;
    let startup = Harness::start(
        &connector,
        std::sync::Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let drop_upstream = async {
        held.observed().await;
        provider.edit(|browser| browser.close(1011)).await;
    };
    let (proxy, ()) = tokio::join!(startup, drop_upstream);
    assert!(matches!(
        proxy,
        Err(runner_browser::ProxyStartupError::UpstreamUnavailable)
    ));
    provider.join().await;
}

#[tokio::test]
async fn peer_disconnect_during_in_flight_attach_keeps_sibling_usable() {
    let harness = Harness::new().await;
    let mut sibling = harness.client().await;
    let mut leaving = harness.client().await;
    let mut held = harness
        .provider
        .hold("Target.attachToTarget", Some("A"))
        .await;
    leaving
        .send(
            "Target.attachToTarget",
            json!({"targetId": "A", "flatten": true}),
            None,
        )
        .await;
    held.observed().await;
    drop(leaving);
    held.resume(&harness.provider).await;
    assert_eq!(
        sibling.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    harness.finish().await;
}

#[tokio::test]
async fn expired_attachment_after_parent_detach_keeps_proxy_healthy() {
    let limits = ProxyLimits {
        internal_inject_timeout: Duration::from_millis(50),
        ..ProxyLimits::default()
    };
    let harness = Harness::with(std::sync::Arc::new(AllowAllPolicy), limits).await;
    let mut client = harness.client().await;
    let mut sibling = harness.client().await;

    let child_browser = client
        .result("Target.attachToBrowserTarget", json!({}), None)
        .await["sessionId"]
        .as_str()
        .unwrap()
        .to_owned();

    let mut held = harness
        .provider
        .hold("Target.attachToTarget", Some("BROWSER"))
        .await;
    let req = client
        .send(
            "Target.autoAttachRelated",
            json!({
                "targetId": "BROWSER",
                "waitForDebuggerOnStart": false,
                "filter": [{"type": "browser"}]
            }),
            Some(&child_browser),
        )
        .await;
    held.observed().await;

    let reply = client.reply(req).await;
    assert_eq!(reply["error"]["code"], -32000);

    assert_eq!(
        client
            .result(
                "Target.detachFromTarget",
                json!({"sessionId": child_browser}),
                None,
            )
            .await,
        json!({})
    );

    // Late attachment reply for the already-detached parent must not record an
    // orphan or fail the shared upstream control transport.
    held.receipt(&harness.provider, json!({"sessionId": "late-orphan"}))
        .await;

    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    assert_eq!(
        sibling.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    harness.finish().await;
}
