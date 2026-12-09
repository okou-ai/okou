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

#[tokio::test(start_paused = true)]
async fn observer_replacement_shares_the_original_readiness_deadline() {
    let (provider, connector) = Harness::provider();
    provider
        .edit(|browser| {
            browser.ready = false;
            browser.wake = false;
        })
        .await;
    let mut first_enable = provider.hold("ServiceWorker.enable", Some("A")).await;
    let mut second_enable = provider.hold("ServiceWorker.enable", Some("B")).await;
    let startup = runner_browser::WindowProxy::start(
        "opaque provider connection",
        runner_browser::ProxyConfig {
            primary_window_id: 0,
            extension_runtime_id: crate::common::RUNTIME_ID.into(),
            limits: ProxyLimits::default(),
            policy: Arc::new(AllowAllPolicy),
        },
        &connector,
        CancellationToken::new(),
    );
    let drive = async {
        first_enable.observed().await;
        tokio::time::advance(std::time::Duration::from_secs(6)).await;
        provider
            .edit(|browser| {
                browser.put("C", "page", "https://example.test/c", 0, 3, None);
                browser.remove("A");
            })
            .await;
        first_enable.resume(&provider).await;
        second_enable.observed().await;
        second_enable.resume(&provider).await;
        tokio::time::advance(std::time::Duration::from_secs(4)).await;
    };
    let (proxy, ()) = tokio::join!(startup, drive);
    assert!(matches!(
        proxy,
        Err(ProxyStartupError::ExtensionUnavailable)
    ));
    provider.join().await;
}

#[tokio::test]
async fn observer_failure_without_page_loss_fails_bootstrap_and_cleans_up_sessions() {
    let (provider, connector) = Harness::provider();
    let mut held = provider.hold("ServiceWorker.enable", Some("A")).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let fail = async {
        held.observed().await;
        held.reject(&provider, -32000, "Observer enable denied")
            .await;
    };
    let (proxy, ()) = tokio::join!(startup, fail);
    assert!(matches!(
        proxy,
        Err(ProxyStartupError::ExtensionUnavailable)
    ));
    let browser = provider.join().await;
    assert!(
        !browser
            .calls
            .iter()
            .any(|call| call.method == "ServiceWorker.enable" && call.target == "B")
    );
    assert!(
        browser
            .calls
            .iter()
            .filter(|call| call.method == "Target.detachFromTarget")
            .count()
            >= 2
    );
}

#[tokio::test]
async fn worker_destruction_during_bootstrap_fails_immediately() {
    let (provider, connector) = Harness::provider();
    let mut held = provider.hold("Runtime.enable", Some("WORKER")).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let destroy = async {
        held.observed().await;
        provider.edit(|browser| browser.remove("WORKER")).await;
    };
    let (proxy, ()) = tokio::join!(startup, destroy);
    assert!(matches!(
        proxy,
        Err(ProxyStartupError::ExtensionUnavailable)
    ));
    provider.join().await;
}

#[tokio::test]
async fn running_worker_is_selected_even_when_redundant_stopped_version_follows_in_same_batch() {
    let (provider, connector) = Harness::provider();
    provider
        .edit(|browser| {
            browser.ready = false;
            browser.wake = false;
        })
        .await;
    let mut held = provider.hold("ServiceWorker.enable", Some("A")).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let drive = async {
        let call = held.observed().await;
        let observer = call.session.unwrap();
        let script = format!(
            "chrome-extension://{}/background.js",
            crate::common::RUNTIME_ID
        );
        provider
            .edit(move |browser| {
                browser.emit_session(
                    &observer,
                    "ServiceWorker.workerVersionUpdated",
                    json!({
                        "versions": [
                            {"scriptURL": script, "runningStatus": "running", "targetId": "WORKER"},
                            {"scriptURL": script, "runningStatus": "stopped", "targetId": "OLD-WORKER"}
                        ]
                    }),
                );
            })
            .await;
        held.receipt(&provider, json!({})).await;
    };
    let (proxy, ()) = tokio::join!(startup, drive);
    let proxy = proxy.expect("running worker should not be overwritten by trailing stopped entry");
    proxy
        .close(runner_browser::ProxyExitReason::Closed.into())
        .await;
    provider.join().await;
}
