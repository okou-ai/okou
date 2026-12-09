use std::sync::Arc;

use runner_browser::{AllowAllPolicy, ProxyExitReason, ProxyLimits, ProxyStartupError};
use serde_json::json;
use tokio_util::sync::CancellationToken;

use crate::common::{Harness, within};

#[tokio::test]
async fn wakes_only_the_configured_extension_and_uses_its_running_worker() {
    let (provider, connector) = Harness::provider();
    provider.edit(|browser| browser.ready = false).await;
    let proxy = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    )
    .await
    .unwrap();
    let calls = provider.calls().await;
    assert!(
        calls
            .iter()
            .any(|call| call.method == "Extensions.triggerAction"
                && call.params["id"] == crate::common::RUNTIME_ID)
    );
    assert!(
        calls
            .iter()
            .any(|call| call.method == "Target.attachToTarget"
                && call.params["targetId"] == "WORKER")
    );
    assert!(
        !calls
            .iter()
            .any(|call| call.params["targetId"] == "FOREIGN-WORKER")
    );
    Harness { proxy, provider }.finish().await;
}

#[tokio::test]
async fn a_lost_readiness_observer_is_replaced() {
    let (provider, connector) = Harness::provider();
    let mut held = provider.hold("ServiceWorker.enable", Some("A")).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let replace = async {
        held.observed().await;
        provider
            .edit(|browser| {
                browser.put("C", "page", "https://example.test/c", 0, 3, None);
                browser.remove("A");
            })
            .await;
        held.resume(&provider).await;
    };
    let (proxy, ()) = tokio::join!(startup, replace);
    let calls = provider.calls().await;
    assert!(
        calls
            .iter()
            .any(|call| call.method == "ServiceWorker.enable" && call.target == "B")
    );
    Harness {
        proxy: proxy.unwrap(),
        provider,
    }
    .finish()
    .await;
}

#[tokio::test]
async fn cancelled_startup_retires_a_pending_browser_attachment() {
    let (provider, connector) = Harness::provider();
    let mut held = provider.hold("Target.attachToBrowserTarget", None).await;
    let owner = CancellationToken::new();
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        owner.clone(),
    );
    let cancel = async {
        held.observed().await;
        owner.cancel();
    };
    let (proxy, ()) = tokio::join!(startup, cancel);
    assert!(matches!(proxy, Err(ProxyStartupError::Cancelled)));
    provider.join().await;
}

#[tokio::test]
async fn accepts_bootstrap_buffer_at_capacity() {
    let (provider, connector) = Harness::provider();
    provider
        .edit(|browser| browser.bootstrap_events = 256)
        .await;
    let proxy = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    )
    .await
    .unwrap();
    Harness { proxy, provider }.finish().await;
}

#[tokio::test]
async fn bootstrap_buffer_overflow_invalidates_the_bridge() {
    let (provider, connector) = Harness::provider();
    provider
        .edit(|browser| browser.bootstrap_events = 257)
        .await;
    let proxy = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    )
    .await;
    assert!(matches!(
        proxy,
        Err(ProxyStartupError::ExtensionUnavailable)
    ));
    provider.join().await;
}

#[tokio::test]
async fn binding_sequence_gap_retires_inventory_authority() {
    let harness = Harness::new().await;
    let client = harness.client().await;
    harness.provider.edit(|browser| browser.gap()).await;
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::NativeClientAborted
    );
    client.assert_closed().await;
    harness.finish().await;
}

#[tokio::test]
async fn worker_epoch_change_retires_inventory_authority() {
    let harness = Harness::new().await;
    let client = harness.client().await;
    harness.provider.edit(|browser| browser.new_epoch()).await;
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::NativeClientAborted
    );
    client.assert_closed().await;
    harness.finish().await;
}

#[tokio::test]
async fn bridge_reply_cannot_advance_sequence_without_native_events() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    harness
        .provider
        .edit(|browser| browser.reply_ahead = true)
        .await;
    client
        .send("Target.closeTarget", json!({"targetId": "A"}), None)
        .await;
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::NativeClientAborted
    );
    client.assert_closed().await;
    harness.finish().await;
}

#[tokio::test]
async fn observer_page_loss_without_destroy_event_is_reconciled_via_inventory() {
    let (provider, connector) = Harness::provider();
    let mut held = provider.hold("ServiceWorker.enable", Some("A")).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let replace = async {
        held.observed().await;
        provider
            .edit(|browser| {
                browser.put("C", "page", "https://example.test/c", 0, 3, None);
                let _suppressed = browser.remove_with_delayed_events("A", true, true);
            })
            .await;
        held.reject(&provider, -32001, "Native session not found")
            .await;
    };
    let (proxy, ()) = tokio::join!(startup, replace);
    let calls = provider.calls().await;
    assert!(
        calls
            .iter()
            .any(|call| call.method == "ServiceWorker.enable" && call.target == "B")
    );
    Harness {
        proxy: proxy.unwrap(),
        provider,
    }
    .finish()
    .await;
}
