use std::sync::Arc;
use std::time::Duration;

use runner_browser::{
    AllowAllPolicy, ExtensionFailureReason, ExtensionStartupDiagnostic, ExtensionStartupStage,
    ProxyExitReason, ProxyLimits, ProxyStartupError, WindowProxy,
};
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

fn assert_attach_failure(
    startup: Result<WindowProxy, ProxyStartupError>,
    detail: &str,
    code: Option<i64>,
) {
    let error = startup.err().expect("browser attachment should fail");
    let ProxyStartupError::ExtensionUnavailable(diagnostic) = error else {
        panic!("unexpected startup error: {error}");
    };
    assert_eq!(diagnostic.stage, ExtensionStartupStage::AttachBrowser);
    assert_eq!(diagnostic.reason.as_str(), detail);
    assert_eq!(diagnostic.reason.cdp_code(), code);
    assert!(!format!("{error:?} {error}").contains("private"));
}

#[tokio::test(start_paused = true)]
async fn browser_attach_timeout_releases_the_connection_and_allows_a_fresh_attach() {
    let (provider, connector) = Harness::provider();
    let mut held = provider.hold("Target.attachToBrowserTarget", None).await;
    let failed = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits {
            control_request_timeout: Duration::from_secs(1),
            ..ProxyLimits::default()
        },
        CancellationToken::new(),
    )
    .await;
    held.observed().await;
    assert_attach_failure(failed, "cdp-request-timeout", None);

    let recovered = Harness::recover_with(provider, |browser| {
        assert_eq!(browser.calls.len(), 1);
    })
    .await;
    let mut client = recovered.client().await;
    let targets = client.result("Target.getTargets", json!({}), None).await;
    assert!(targets["targetInfos"].is_array());
    recovered.finish().await;
}

#[tokio::test]
async fn browser_attach_distinguishes_invalid_replies_from_provider_rejections() {
    for (reply, detail, code) in [
        (
            json!({"error":{"message":"private provider response"}}),
            "cdp-invalid-response",
            None,
        ),
        (
            json!({"result":{"sessionId":""}}),
            "cdp-invalid-response",
            None,
        ),
        (
            json!({"error":{"code":-32000,"message":"wss://private.invalid","data":"private payload"}}),
            "cdp-request-failed",
            Some(-32000),
        ),
    ] {
        let (provider, connector) = Harness::provider();
        let mut held = provider.hold("Target.attachToBrowserTarget", None).await;
        let startup = Harness::start(
            &connector,
            Arc::new(AllowAllPolicy),
            ProxyLimits::default(),
            CancellationToken::new(),
        );
        let respond = async {
            held.observed().await;
            held.reply_and_close(&provider, reply).await;
        };
        let (failed, ()) = tokio::join!(startup, respond);
        assert_attach_failure(failed, detail, code);
        provider.join().await;
    }
}

#[tokio::test]
async fn browser_attach_reports_the_upstream_transport_failure() {
    for (close, detail) in [
        (true, "cdp-connection-closed"),
        (false, "cdp-transport-error"),
    ] {
        let (provider, connector) = Harness::provider();
        let mut held = provider.hold("Target.attachToBrowserTarget", None).await;
        let startup = Harness::start(
            &connector,
            Arc::new(AllowAllPolicy),
            ProxyLimits::default(),
            CancellationToken::new(),
        );
        let disconnect = async {
            held.observed().await;
            provider
                .edit(move |browser| {
                    if close {
                        browser.close(1011);
                    } else {
                        browser.send_binary();
                    }
                })
                .await;
        };
        let (failed, ()) = tokio::join!(startup, disconnect);
        assert_attach_failure(failed, detail, None);
        provider.join().await;
    }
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
        Err(ProxyStartupError::ExtensionUnavailable(
            ExtensionStartupDiagnostic {
                stage: ExtensionStartupStage::Hello,
                reason: ExtensionFailureReason::BootstrapEventOverflow,
            }
        ))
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
        Err(ProxyStartupError::ExtensionUnavailable(
            ExtensionStartupDiagnostic {
                stage: ExtensionStartupStage::WaitWorker,
                reason: ExtensionFailureReason::ReadinessTimeout,
            }
        ))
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
        Err(ProxyStartupError::ExtensionUnavailable(
            ExtensionStartupDiagnostic {
                stage: ExtensionStartupStage::ObserveReadiness,
                reason: ExtensionFailureReason::CdpRequestFailed { code: Some(-32000) },
            }
        ))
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
        Err(ProxyStartupError::ExtensionUnavailable(
            ExtensionStartupDiagnostic {
                stage: ExtensionStartupStage::EnableRuntime,
                reason: ExtensionFailureReason::WorkerSessionDetached
                    | ExtensionFailureReason::WorkerTargetDestroyed,
            }
        ))
    ));
    provider.join().await;
}

#[tokio::test(start_paused = true)]
async fn stopped_updates_for_an_old_target_or_version_do_not_displace_the_running_worker() {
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
                let stale = json!({
                    "scriptURL": script, "runningStatus": "stopped",
                    "versionId": "2", "targetId": "OLD-WORKER"
                });
                browser.emit_session(
                    &observer,
                    "ServiceWorker.workerVersionUpdated",
                    json!({
                        "versions": [
                            {"scriptURL": script, "runningStatus": "running",
                             "versionId": "2", "targetId": "WORKER"},
                            stale
                        ]
                    }),
                );
                browser.emit_session(
                    &observer,
                    "ServiceWorker.workerVersionUpdated",
                    json!({"versions": [
                        stale,
                        {"scriptURL": script, "runningStatus": "stopped", "versionId": "1"}
                    ]}),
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

#[tokio::test]
async fn already_running_worker_skips_redundant_wake_action() {
    let harness = Harness::new().await;
    let calls = harness.provider.calls().await;
    assert!(
        !calls
            .iter()
            .any(|call| call.method == "Extensions.triggerAction"),
        "already-running extension worker should not receive a redundant wake action"
    );
    harness.finish().await;
}

#[tokio::test]
async fn vanished_wake_tab_reconciles_via_inventory_while_live_wake_error_fails_closed() {
    // Part 1: A wake tab distinct from the surviving observer page vanishes concurrently -> retries on TAB-A.
    let (provider, connector) = Harness::provider();
    provider
        .edit(|browser| {
            browser.ready = false;
            browser.put("TAB-0", "tab", "", 1, 99, None);
        })
        .await;
    let mut held = provider.hold("Extensions.triggerAction", None).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let vanish_tab = async {
        let call = held.observed().await;
        assert_eq!(call.params["targetId"], "TAB-0");
        provider
            .edit(|browser| {
                // Removing TAB-0 (tab 99) leaves observer page A (tab 1) alive.
                browser.remove("TAB-0");
            })
            .await;
        held.resume(&provider).await;
    };
    let (proxy, ()) = tokio::join!(startup, vanish_tab);
    let calls = provider.calls().await;
    assert!(calls.iter().any(|call| {
        call.method == "Extensions.triggerAction" && call.params["targetId"] == "TAB-A"
    }));
    Harness {
        proxy: proxy.unwrap(),
        provider,
    }
    .finish()
    .await;

    // Part 2: Wake error while selected tab still exists fails closed with exact attribution.
    let (provider, connector) = Harness::provider();
    provider.edit(|browser| browser.ready = false).await;
    let mut held = provider.hold("Extensions.triggerAction", None).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let reject = async {
        held.observed().await;
        held.reject(&provider, -32602, "Unknown extension id").await;
    };
    let (proxy, ()) = tokio::join!(startup, reject);
    assert!(matches!(
        proxy,
        Err(ProxyStartupError::ExtensionUnavailable(
            ExtensionStartupDiagnostic {
                stage: ExtensionStartupStage::WakeExtension,
                reason: ExtensionFailureReason::CdpRequestFailed { code: Some(-32602) },
            }
        ))
    ));
    provider.join().await;
}

#[tokio::test]
async fn pre_attach_worker_turnover_recovers_once_via_wake_within_readiness_deadline() {
    let (provider, connector) = Harness::provider();
    let mut held = provider.hold("Target.attachToTarget", Some("WORKER")).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let turnover = async {
        held.observed().await;
        provider
            .edit(|browser| {
                browser.remove("WORKER");
                browser.ready = false;
                browser.worker_id = "WORKER-2".into();
            })
            .await;
        held.resume(&provider).await;
    };
    let (proxy, ()) = tokio::join!(startup, turnover);
    let proxy = proxy.expect("vanished pre-attach worker should recover via wake");
    let calls = provider.calls().await;
    assert!(
        calls
            .iter()
            .any(|call| call.method == "Extensions.triggerAction")
    );
    assert!(calls.iter().any(|call| {
        call.method == "Target.attachToTarget" && call.params["targetId"] == "WORKER-2"
    }));
    Harness { proxy, provider }.finish().await;
}

#[tokio::test(start_paused = true)]
async fn worker_lost_before_wake_reply_can_be_woken_again() {
    for destroyed in [true, false] {
        let (provider, connector) = Harness::provider();
        provider.edit(|browser| browser.ready = false).await;
        let mut wake = provider.hold("Extensions.triggerAction", None).await;
        let startup = Harness::start(
            &connector,
            Arc::new(AllowAllPolicy),
            ProxyLimits::default(),
            CancellationToken::new(),
        );
        let turnover = async {
            wake.observed().await;
            provider
                .edit(move |browser| {
                    browser.set_worker_running(true);
                    if destroyed {
                        browser.remove("WORKER");
                        browser.worker_id = "WORKER-2".into();
                    } else {
                        browser.set_worker_running(false);
                    }
                })
                .await;
            wake.receipt(&provider, json!({})).await;
        };
        let (proxy, ()) = tokio::join!(startup, turnover);
        assert_eq!(
            provider
                .calls()
                .await
                .iter()
                .filter(|call| call.method == "Extensions.triggerAction")
                .count(),
            2
        );
        Harness {
            proxy: proxy.expect("the replacement worker must be usable"),
            provider,
        }
        .finish()
        .await;
    }
}

#[tokio::test(start_paused = true)]
async fn wake_and_attachment_share_one_worker_recovery() {
    let (provider, connector) = Harness::provider();
    provider.edit(|browser| browser.ready = false).await;
    let mut wake = provider.hold("Extensions.triggerAction", None).await;
    let mut attach = provider.hold("Target.attachToTarget", Some("WORKER")).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let turnover = async {
        wake.observed().await;
        provider
            .edit(|browser| {
                browser.set_worker_running(true);
                browser.set_worker_running(false);
            })
            .await;
        wake.receipt(&provider, json!({})).await;
        attach.observed().await;
        provider.edit(|browser| browser.remove("WORKER")).await;
        attach.resume(&provider).await;
    };
    let (proxy, ()) = tokio::join!(startup, turnover);
    assert!(matches!(
        proxy,
        Err(ProxyStartupError::ExtensionUnavailable(
            ExtensionStartupDiagnostic {
                stage: ExtensionStartupStage::AttachWorker,
                reason: ExtensionFailureReason::CdpRequestFailed { code: Some(-32000) },
            }
        ))
    ));
    provider.join().await;
}

#[tokio::test]
async fn stale_worker_attach_receipt_with_immediate_detach_recovers_without_aborting() {
    let (provider, connector) = Harness::provider();
    let mut held = provider.hold("Target.attachToTarget", Some("WORKER")).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let race = async {
        let call = held.observed().await;
        let browser_session = call.session.unwrap();
        provider
            .edit(|browser| {
                browser.remove("WORKER");
                browser.ready = false;
                browser.worker_id = "WORKER-2".into();
            })
            .await;
        held.receipt(&provider, json!({"sessionId": "STALE-SESSION"}))
            .await;
        provider
            .edit(move |browser| {
                browser.emit_session(
                    &browser_session,
                    "Target.detachedFromTarget",
                    json!({"sessionId": "STALE-SESSION"}),
                );
            })
            .await;
    };
    let (proxy, ()) = tokio::join!(startup, race);
    let proxy = proxy.expect("stale attach receipt + detach must recover instead of aborting");
    let calls = provider.calls().await;
    assert!(calls.iter().any(|call| {
        call.method == "Target.detachFromTarget" && call.params["sessionId"] == "STALE-SESSION"
    }));
    assert!(calls.iter().any(|call| {
        call.method == "Target.attachToTarget" && call.params["targetId"] == "WORKER-2"
    }));
    Harness { proxy, provider }.finish().await;
}

#[tokio::test]
async fn observer_loss_during_worker_attach_keeps_healthy_worker_attachment() {
    let (provider, connector) = Harness::provider();
    let mut held = provider.hold("Target.attachToTarget", Some("WORKER")).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let drop_observer = async {
        held.observed().await;
        provider
            .edit(|browser| {
                browser.put("C", "page", "https://example.test/c", 0, 3, None);
                browser.remove("A");
            })
            .await;
        held.resume(&provider).await;
    };
    let (proxy, ()) = tokio::join!(startup, drop_observer);
    let proxy = proxy.expect("closing the temporary observer page must not reject worker attach");
    let calls = provider.calls().await;
    assert_eq!(
        calls
            .iter()
            .filter(|call| {
                call.method == "Target.attachToTarget" && call.params["targetId"] == "WORKER"
            })
            .count(),
        1,
        "healthy worker attachment should not be retried after observer page loss"
    );
    Harness { proxy, provider }.finish().await;
}

#[tokio::test]
async fn pre_attach_worker_destruction_before_attach_recovers_via_wake() {
    let (provider, connector) = Harness::provider();
    provider.edit(|browser| browser.ready = false).await;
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
                        "versions": [{
                            "scriptURL": script,
                            "runningStatus": "running",
                            "targetId": "WORKER"
                        }]
                    }),
                );
                browser.remove("WORKER");
                browser.worker_id = "WORKER-2".into();
            })
            .await;
        held.resume(&provider).await;
    };
    let (proxy, ()) = tokio::join!(startup, drive);
    let proxy = proxy.expect("pre-attach worker destruction before attach should recover via wake");
    let calls = provider.calls().await;
    assert!(
        calls
            .iter()
            .any(|call| call.method == "Extensions.triggerAction")
    );
    assert!(calls.iter().any(|call| {
        call.method == "Target.attachToTarget" && call.params["targetId"] == "WORKER-2"
    }));
    Harness { proxy, provider }.finish().await;
}

#[tokio::test]
async fn repeated_pre_attach_worker_loss_fails_closed_with_attach_diagnostic() {
    let (provider, connector) = Harness::provider();
    let mut first_attach = provider.hold("Target.attachToTarget", Some("WORKER")).await;
    let mut second_attach = provider
        .hold("Target.attachToTarget", Some("WORKER-2"))
        .await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let drive = async {
        first_attach.observed().await;
        provider
            .edit(|browser| {
                browser.remove("WORKER");
                browser.ready = false;
                browser.worker_id = "WORKER-2".into();
            })
            .await;
        first_attach.resume(&provider).await;

        second_attach.observed().await;
        provider
            .edit(|browser| {
                browser.remove("WORKER-2");
                browser.ready = false;
                browser.worker_id = "WORKER-3".into();
            })
            .await;
        second_attach.resume(&provider).await;
    };
    let (proxy, ()) = tokio::join!(startup, drive);
    assert!(matches!(
        proxy,
        Err(ProxyStartupError::ExtensionUnavailable(
            ExtensionStartupDiagnostic {
                stage: ExtensionStartupStage::AttachWorker,
                reason: ExtensionFailureReason::CdpRequestFailed { code: Some(-32000) },
            }
        ))
    ));
    provider.join().await;
}

#[tokio::test]
async fn missing_bridge_reports_hello_bridge_missing_and_retry_attaches_once_ready() {
    let (provider, connector) = Harness::provider();
    provider.edit(|browser| browser.bridge_missing = true).await;
    let failed = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    )
    .await;
    assert!(matches!(
        failed,
        Err(ProxyStartupError::ExtensionUnavailable(
            ExtensionStartupDiagnostic {
                stage: ExtensionStartupStage::Hello,
                reason: ExtensionFailureReason::BridgeMissing,
            }
        ))
    ));
    let recovered = Harness::recover_with(provider, |browser| {
        browser.bridge_missing = false;
    })
    .await;
    let mut client = recovered.client().await;
    let version = client.result("Target.getTargets", json!({}), None).await;
    assert!(version["targetInfos"].is_array());
    recovered.finish().await;
}

#[tokio::test]
async fn worker_abort_during_window_scope_startup_is_attributed_to_window_scope() {
    let (provider, connector) = Harness::provider();
    let mut held = provider.hold("Target.getTargets", Some("BROWSER")).await;
    let mut second_get_targets = provider.hold("Target.getTargets", None).await;
    let startup = Harness::start(
        &connector,
        Arc::new(AllowAllPolicy),
        ProxyLimits::default(),
        CancellationToken::new(),
    );
    let drive = async {
        held.observed().await;
        held.resume(&provider).await;
        second_get_targets.observed().await;
        provider.edit(|browser| browser.remove("WORKER")).await;
    };
    let (proxy, ()) = tokio::join!(startup, drive);
    assert!(matches!(
        proxy,
        Err(ProxyStartupError::ExtensionUnavailable(
            ExtensionStartupDiagnostic {
                stage: ExtensionStartupStage::WindowScope,
                reason: ExtensionFailureReason::WorkerSessionDetached
                    | ExtensionFailureReason::WorkerTargetDestroyed,
            }
        ))
    ));
    provider.join().await;
}
