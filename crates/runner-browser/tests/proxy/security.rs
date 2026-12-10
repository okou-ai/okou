use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};
use std::time::Duration;

use runner_browser::{AllowAllPolicy, BrowserPolicy, PolicyDecision, ProxyLimits, TargetInfo};
use serde_json::{Map, Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio_util::sync::CancellationToken;

use crate::common::{Harness, upgrade_header, upgrade_key, within};

const RESTRICTED: &[&str] = &[
    "Network.getAllCookies",
    "Network.clearBrowserCookies",
    "Storage.getCookies",
    "Storage.setCookies",
    "Storage.clearCookies",
    "Storage.clearDataForOrigin",
    "Storage.clearDataForStorageKey",
    "Page.getNavigationHistory",
    "Page.setDownloadBehavior",
    "Browser.crashGpuProcess",
    "Browser.getBrowserCommandLine",
    "Browser.setDownloadBehavior",
    "Browser.cancelDownload",
    "Browser.grantPermissions",
    "Browser.resetPermissions",
    "Browser.setPermission",
    "Browser.setWindowBounds",
    "Browser.executeBrowserCommand",
    "Target.createBrowserContext",
    "Target.disposeBrowserContext",
    "Target.openDevTools",
    "Target.exposeDevToolsProtocol",
    "Target.setRemoteLocations",
    "Extensions.fixture",
];

#[tokio::test]
async fn refuses_restricted_commands_on_root_and_nested_channels() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let session = client.attach("A", false, None).await;
    let start = harness.provider.calls().await.len();
    for method in RESTRICTED {
        let reply = client.request(method, json!({}), None).await;
        assert_eq!(reply["error"]["code"], -32000, "{method}: {reply}");
        if *method == "Target.openDevTools" {
            assert_eq!(
                reply["error"]["message"],
                "Opening DevTools is not supported by this chat's Browser connection"
            );
        }
        let message =
            json!({"id": -1, "method": method, "params": {}, "sessionId": ""}).to_string();
        assert_eq!(
            client
                .result(
                    "Target.sendMessageToTarget",
                    json!({"sessionId": session, "message": message}),
                    None
                )
                .await,
            json!({})
        );
        let event = client
            .event("Target.receivedMessageFromTarget", |event| {
                event["params"]["sessionId"] == session
            })
            .await;
        let reply: Value =
            serde_json::from_str(event["params"]["message"].as_str().unwrap()).unwrap();
        assert_eq!(reply["error"]["code"], -32000, "{method}: {reply}");
    }
    assert!(
        harness
            .provider
            .calls()
            .await
            .into_iter()
            .skip(start)
            .all(|call| !RESTRICTED.contains(&call.method.as_str()))
    );
    harness.finish().await;
}

#[tokio::test]
async fn all_extension_targets_are_omitted_even_on_the_assigned_window() {
    let harness = Harness::new().await;
    harness
        .provider
        .edit(|browser| {
            browser.put(
                "EXT-PAGE",
                "page",
                "chrome-extension://another/page.html",
                0,
                30,
                None,
            );
            browser.put(
                "EXT-WORKER",
                "service_worker",
                "CHROME-EXTENSION://another/worker.js",
                -1,
                -1,
                None,
            );
            browser.put(
                "EXT-BACKGROUND",
                "background_page",
                "chrome-extension://another/background.html",
                0,
                31,
                Some("A"),
            );
            browser.put(
                "EXT-BLOB-WORKER",
                "shared_worker",
                "blob:chrome-extension://another/worker-uuid",
                -1,
                -1,
                None,
            );
            browser.put(
                "EXT-FS-PAGE",
                "page",
                "filesystem:chrome-extension://another/temporary/page.html",
                0,
                32,
                None,
            );
            browser.put("EMPTY-WORKER", "service_worker", "", -1, -1, None);
        })
        .await;
    let mut client = harness.client().await;
    let targets = client
        .result("Target.getTargets", json!({"filter": [{}]}), None)
        .await;
    for hidden in [
        "EXT-PAGE",
        "EXT-WORKER",
        "EXT-BACKGROUND",
        "EXT-BLOB-WORKER",
        "EXT-FS-PAGE",
        "EMPTY-WORKER",
        "WORKER",
    ] {
        assert!(
            !targets["targetInfos"]
                .as_array()
                .unwrap()
                .iter()
                .any(|info| info["targetId"] == hidden)
        );
        assert_eq!(
            client
                .request(
                    "Target.attachToTarget",
                    json!({"targetId": hidden, "flatten": true}),
                    None
                )
                .await["error"]["code"],
            -32000
        );
    }
    harness.finish().await;
}

#[tokio::test]
async fn blocks_extension_navigation_and_creation_before_native_dispatch() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let session = client.attach("A", true, None).await;
    let start = harness.provider.calls().await.len();
    for url in [
        "chrome-extension://example/page",
        " CHROME-EXTENSION://example/page",
        "\tchrome-extension://example/page",
        "view-source:chrome-extension://example/page",
        " VIEW-SOURCE:chrome-extension://example/page",
        "blob:chrome-extension://example/blob-id",
        " BLOB:CHROME-EXTENSION://example/blob-id",
        "filesystem:chrome-extension://example/temporary/page",
        "view-source:blob:chrome-extension://example/blob-id",
    ] {
        assert_eq!(
            client
                .request("Target.createTarget", json!({"url": url}), None)
                .await["error"]["code"],
            -32000
        );
        assert_eq!(
            client
                .request("Page.navigate", json!({"url": url}), Some(&session))
                .await["error"]["code"],
            -32000
        );
    }
    assert!(
        harness
            .provider
            .calls()
            .await
            .into_iter()
            .skip(start)
            .all(|call| !matches!(
                call.method.as_str(),
                "Target.createTarget" | "Page.navigate"
            ))
    );
    // Ordinary non-extension blob/filesystem URLs remain allowed.
    for url in [
        "blob:https://example.com/blob-id",
        "filesystem:https://example.com/temporary/page",
    ] {
        assert_eq!(
            client
                .result("Page.navigate", json!({"url": url}), Some(&session))
                .await,
            json!({"frameId": "A"})
        );
    }
    harness.finish().await;
}

#[tokio::test]
async fn native_url_change_revokes_an_already_admitted_session() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let session = client.attach("A", true, None).await;
    harness
        .provider
        .edit(|browser| browser.set_url("A", "chrome-extension://fixture/control"))
        .await;
    client
        .event("Target.detachedFromTarget", |event| {
            event["params"]["sessionId"] == session
        })
        .await;
    assert_eq!(
        client
            .request("Runtime.enable", json!({}), Some(&session))
            .await["error"]["code"],
        -32000
    );
    let inventory = client.result("Target.getTargets", json!({}), None).await;
    assert!(
        !inventory["targetInfos"]
            .as_array()
            .unwrap()
            .iter()
            .any(|info| info["targetId"] == "A")
    );
    harness.finish().await;
}

#[derive(Default)]
struct Policy {
    hide: AtomicBool,
    revoke_on_activate: AtomicBool,
}

impl BrowserPolicy for Policy {
    fn allow_target(&self, target: &TargetInfo) -> PolicyDecision {
        if self.hide.load(Ordering::Acquire) && target.target_id() == "A" {
            return PolicyDecision::Deny {
                message: "target policy".into(),
            };
        }
        PolicyDecision::Allow
    }

    fn allow_command(
        &self,
        method: &str,
        params: &Map<String, Value>,
        target: Option<&TargetInfo>,
    ) -> PolicyDecision {
        if method == "Target.activateTarget" && self.revoke_on_activate.load(Ordering::Acquire) {
            self.hide.store(true, Ordering::Release);
        }
        if method == "Future.echo"
            && params.get("blocked") == Some(&json!(true))
            && target.is_some_and(|info| info.target_id() == "A")
        {
            return PolicyDecision::Deny {
                message: "command policy".into(),
            };
        }
        PolicyDecision::Allow
    }
}

#[tokio::test]
async fn policy_receives_the_parsed_command_and_resolved_session_target() {
    let harness = Harness::with(Arc::new(Policy::default()), ProxyLimits::default()).await;
    let mut client = harness.client().await;
    let session = client.attach("A", true, None).await;
    let denied = client
        .request("Future.echo", json!({"blocked": true}), Some(&session))
        .await;
    assert_eq!(
        denied["error"],
        json!({"code": -32000, "message":"command policy"})
    );
    assert_eq!(
        client
            .result("Future.echo", json!({"blocked": false}), Some(&session))
            .await,
        json!({"opaque":{"blocked": false}})
    );
    harness.finish().await;
}

#[tokio::test]
async fn checks_current_target_authority_at_the_queued_dispatch_boundary() {
    let policy = Arc::new(Policy::default());
    let harness = Harness::with(policy.clone(), ProxyLimits::default()).await;
    let mut client = harness.client().await;
    policy.revoke_on_activate.store(true, Ordering::Release);
    let result = client
        .request("Target.activateTarget", json!({"targetId":"A"}), None)
        .await;
    assert_eq!(result["error"]["code"], -32000);
    assert!(
        !harness
            .provider
            .calls()
            .await
            .iter()
            .any(|call| call.method == "Target.activateTarget")
    );
    harness.finish().await;
}

#[tokio::test]
async fn policy_revocation_detaches_and_empty_discovery_is_repopulated() {
    let policy = Arc::new(Policy::default());
    let harness = Harness::with(policy.clone(), ProxyLimits::default()).await;
    let mut client = harness.client().await;
    let session = client.attach("A", true, None).await;
    let filter = json!([{"type": "page", "exclude": false}]);
    client
        .result(
            "Target.setDiscoverTargets",
            json!({"discover":true, "filter":filter}),
            None,
        )
        .await;
    client
        .event("Target.targetCreated", |event| {
            event["params"]["targetInfo"]["targetId"] == "A"
        })
        .await;
    policy.hide.store(true, Ordering::Release);
    harness.proxy.notify_policy_changed();
    client
        .event("Target.targetDestroyed", |event| {
            event["params"]["targetId"] == "A"
        })
        .await;
    client
        .event("Target.detachedFromTarget", |event| {
            event["params"]["sessionId"] == session
        })
        .await;
    assert_eq!(
        client
            .request("Runtime.enable", json!({}), Some(&session))
            .await["error"]["code"],
        -32000
    );
    let mut another = harness.client().await;
    another
        .result(
            "Target.setDiscoverTargets",
            json!({"discover":true, "filter":filter}),
            None,
        )
        .await;
    assert_eq!(
        another
            .result("Target.getTargets", json!({"filter":filter}), None)
            .await["targetInfos"],
        json!([])
    );
    policy.hide.store(false, Ordering::Release);
    harness.proxy.notify_policy_changed();
    another
        .event("Target.targetCreated", |event| {
            event["params"]["targetInfo"]["targetId"] == "A"
        })
        .await;
    let session = another.attach("A", true, None).await;
    assert_eq!(
        another
            .result("Runtime.enable", json!({}), Some(&session))
            .await,
        json!({})
    );
    harness.finish().await;
}

#[tokio::test]
async fn validates_bad_path_protocol_and_rfc6455_headers_before_admission() {
    let harness = Harness::new().await;
    let start = harness.provider.calls().await.len();
    let header = upgrade_header();
    let key = upgrade_key();
    for (head, status) in [
        (header.replace("/devtools/browser", "/other"), 404),
        (header.replace("HTTP/1.1", "HTTP/1.0"), 400),
        (header.replace("Host: test\r\n", ""), 400),
        (header.replace("keep-alive, Upgrade", "keep-alive"), 400),
        (
            header.replace("Upgrade: websocket", "Upgrade: not-websocket"),
            400,
        ),
        (header.replace("Version: 13", "Version: 12"), 400),
        (header.replace(&key, "invalid"), 400),
        (
            header.replace(
                "Sec-WebSocket-Key:",
                &format!("Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Key:"),
            ),
            400,
        ),
        (
            header.replace("Host: test", "Host: test\r\n bad continuation"),
            400,
        ),
        (format!("{header}unexpected-pre-101-bytes"), 400),
    ] {
        let reply = harness.raw_status(&head).await;
        assert!(reply.starts_with(&format!("HTTP/1.1 {status} ")), "{reply}");
    }
    assert_eq!(harness.provider.calls().await.len(), start);
    harness.finish().await;
}

#[tokio::test]
async fn websocket_upgrade_never_negotiates_extensions() {
    let harness = Harness::new().await;
    let mut stream = harness.stream(8192, CancellationToken::new());
    let header = upgrade_header().replace(
        "Host: test",
        "Host: test\r\nSec-WebSocket-Extensions: permessage-deflate",
    );
    within(stream.write_all(header.as_bytes())).await.unwrap();
    let reply = within(async {
        let mut reply = Vec::new();
        while !reply.ends_with(b"\r\n\r\n") {
            reply.push(stream.read_u8().await.unwrap());
        }
        String::from_utf8(reply).unwrap()
    })
    .await;
    assert!(reply.starts_with("HTTP/1.1 101 "));
    assert!(reply.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="));
    assert!(!reply.contains("Sec-WebSocket-Extensions"));
    harness.finish().await;
}

#[tokio::test]
async fn header_size_cap_is_enforced_before_any_native_attachment() {
    let limits = ProxyLimits {
        max_upgrade_header_bytes: 512,
        ..ProxyLimits::default()
    };
    let harness = Harness::with(Arc::new(AllowAllPolicy), limits).await;
    let start = harness.provider.calls().await.len();
    let header = upgrade_header().replace(
        "Host: test",
        &format!("Host: test\r\nX-Padding: {}", "x".repeat(512)),
    );
    assert!(
        harness
            .raw_status(&header)
            .await
            .starts_with("HTTP/1.1 400 ")
    );
    assert_eq!(harness.provider.calls().await.len(), start);
    harness.finish().await;
}

#[tokio::test(start_paused = true)]
async fn incomplete_http_upgrade_expires() {
    let limits = ProxyLimits {
        upgrade_timeout: Duration::from_secs(1),
        ..ProxyLimits::default()
    };
    let harness = Harness::with(Arc::new(AllowAllPolicy), limits).await;
    let start = harness.provider.calls().await.len();
    let mut stream = harness.stream(8192, CancellationToken::new());
    within(stream.write_all(b"GET /devtools/browser HTTP/1.1\r\n"))
        .await
        .unwrap();
    assert_eq!(
        within(stream.read_u8()).await.unwrap_err().kind(),
        std::io::ErrorKind::UnexpectedEof
    );
    assert_eq!(harness.provider.calls().await.len(), start);
    harness.finish().await;
}

#[tokio::test]
async fn connection_bound_includes_pending_upgrades() {
    let limits = ProxyLimits {
        max_concurrent_peers: 1,
        ..ProxyLimits::default()
    };
    let harness = Harness::with(Arc::new(AllowAllPolicy), limits).await;
    let _one = harness.stream(8192, CancellationToken::new());
    assert!(
        harness
            .raw_status(&upgrade_header())
            .await
            .starts_with("HTTP/1.1 503 ")
    );
    harness.finish().await;
}

#[tokio::test]
async fn in_flight_cap_keeps_the_accepted_request_alive() {
    let limits = ProxyLimits {
        max_inflight_requests_per_peer: 1,
        ..ProxyLimits::default()
    };
    let harness = Harness::with(Arc::new(AllowAllPolicy), limits).await;
    let mut client = harness.client().await;
    let mut held = harness.provider.hold("Future.echo", None).await;
    let accepted = client
        .send("Future.echo", json!({"first":true}), None)
        .await;
    held.observed().await;
    let rejected = client
        .request("Future.echo", json!({"first":false}), None)
        .await;
    assert_eq!(rejected["error"]["code"], -32000);
    held.resume(&harness.provider).await;
    assert_eq!(
        client.reply(accepted).await["result"],
        json!({"opaque":{"first":true}})
    );
    harness.finish().await;
}

#[tokio::test]
async fn websocket_size_limits_disconnect_only_the_offending_client() {
    for limits in [
        ProxyLimits {
            max_ws_frame_bytes: 1024,
            ..ProxyLimits::default()
        },
        ProxyLimits {
            max_ws_message_bytes: 4096,
            ..ProxyLimits::default()
        },
    ] {
        let harness = Harness::with(Arc::new(AllowAllPolicy), limits).await;
        let mut healthy = harness.client().await;
        let mut rejected = harness.client().await;
        rejected
            .send_message(
                json!({"id": 1, "method": "Future.echo", "params": {"size": "x".repeat(5000)}})
                    .to_string(),
            )
            .await;
        rejected.assert_closed().await;
        assert_eq!(
            healthy.result("Runtime.enable", json!({}), None).await,
            json!({})
        );
        assert!(
            !harness
                .provider
                .calls()
                .await
                .iter()
                .any(|call| call.method == "Future.echo")
        );
        harness.finish().await;
    }
}

#[tokio::test]
async fn full_egress_queue_closes_only_its_slow_peer() {
    let limits = ProxyLimits {
        max_peer_egress_messages: 4,
        ..ProxyLimits::default()
    };
    let harness = Harness::with(Arc::new(AllowAllPolicy), limits).await;
    let mut fast = harness.client().await;
    let slow = harness.client_buffer(1024).await;
    harness
        .provider
        .edit(|browser| {
            let root = browser.roots()[2].clone();
            browser.emit_to_root(&root, 12, 16 * 1024);
        })
        .await;
    assert_eq!(
        fast.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    slow.assert_closed().await;
    harness.finish().await;
}

#[tokio::test]
async fn null_and_non_object_params_never_bypass_scoping_or_adaptation() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    client
        .send_message(json!({"id": 10, "method": "Target.getTargets", "params": null}).to_string())
        .await;
    let targets = client.reply(10).await;
    let ids: Vec<_> = targets["result"]["targetInfos"]
        .as_array()
        .unwrap()
        .iter()
        .map(|info| info["targetId"].as_str().unwrap())
        .collect();
    assert!(ids.contains(&"A"));
    assert!(!ids.contains(&"B"));
    assert!(!ids.contains(&"WORKER"));

    let start = harness.provider.calls().await.len();
    client
        .send_message(json!({"id": 11, "method": "Target.getTargets", "params": []}).to_string())
        .await;
    assert_eq!(client.reply(11).await["error"]["code"], -32602);
    assert_eq!(harness.provider.calls().await.len(), start);

    client
        .send_message(
            json!({"id": 12, "method": "Target.attachToBrowserTarget", "params": null}).to_string(),
        )
        .await;
    let browser = client.reply(12).await["result"]["sessionId"]
        .as_str()
        .unwrap()
        .to_owned();
    assert_eq!(
        client
            .result("Runtime.enable", json!({}), Some(&browser))
            .await,
        json!({})
    );

    let page = client.attach("A", true, None).await;
    client
        .send_message(
            json!({"id": 13, "method": "Page.close", "params": null, "sessionId": page})
                .to_string(),
        )
        .await;
    assert_eq!(client.reply(13).await["result"], json!({}));
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(0)).await,
        ["new-11"]
    );
    harness.finish().await;
}

#[tokio::test]
async fn target_addressed_detach_rejects_foreign_and_extension_targets_before_dispatch() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let start = harness.provider.calls().await.len();
    for target in ["B", "WORKER"] {
        let reply = client
            .request("Target.detachFromTarget", json!({"targetId": target}), None)
            .await;
        assert_eq!(reply["error"]["code"], -32000, "{target}: {reply}");
    }
    assert_eq!(harness.provider.calls().await.len(), start);
    harness.finish().await;
}

#[tokio::test]
async fn disallowed_child_session_is_retired_even_when_parent_was_invalidated_by_unrelated_move() {
    struct ToggleIframePolicy(Arc<AtomicBool>);
    impl BrowserPolicy for ToggleIframePolicy {
        fn allow_target(&self, target: &TargetInfo) -> PolicyDecision {
            if target.target_id() == "IFRAME-A" && self.0.load(Ordering::Acquire) {
                PolicyDecision::Deny {
                    message: "Iframe denied".into(),
                }
            } else {
                PolicyDecision::Allow
            }
        }
    }

    let deny_iframe = Arc::new(AtomicBool::new(false));
    let harness = Harness::with(
        Arc::new(ToggleIframePolicy(Arc::clone(&deny_iframe))),
        ProxyLimits::default(),
    )
    .await;
    let mut client = harness.client().await;
    // Deliberately keep discovery disabled so retire_sessions must re-verify parent A itself.
    let page = client.attach("A", true, None).await;
    client
        .result(
            "Target.setAutoAttach",
            json!({
                "autoAttach": true,
                "waitForDebuggerOnStart": false,
                "flatten": true
            }),
            Some(&page),
        )
        .await;
    let attached = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["targetInfo"]["targetId"] == "IFRAME-A"
        })
        .await;
    let frame = attached["params"]["sessionId"].as_str().unwrap().to_owned();

    let mut probe_a = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("A"))
        .await;
    deny_iframe.store(true, Ordering::Release);
    harness
        .provider
        .edit(|browser| browser.move_page("B", 0))
        .await;
    probe_a.observed().await;
    harness.proxy.notify_policy_changed();
    probe_a.resume(&harness.provider).await;

    client
        .event("Target.detachedFromTarget", |event| {
            event["params"]["sessionId"] == frame
        })
        .await;
    assert_eq!(
        client
            .result("Runtime.enable", json!({}), Some(&page))
            .await,
        json!({})
    );
    harness.finish().await;
}

#[tokio::test]
async fn failed_detach_of_denied_attach_closes_only_offending_peer() {
    struct TogglePagePolicy(Arc<AtomicBool>);
    impl BrowserPolicy for TogglePagePolicy {
        fn allow_target(&self, target: &TargetInfo) -> PolicyDecision {
            if target.target_id() == "A" && self.0.load(Ordering::Acquire) {
                PolicyDecision::Deny {
                    message: "Page A denied".into(),
                }
            } else {
                PolicyDecision::Allow
            }
        }
    }

    let deny_a = Arc::new(AtomicBool::new(false));
    let harness = Harness::with(
        Arc::new(TogglePagePolicy(Arc::clone(&deny_a))),
        ProxyLimits::default(),
    )
    .await;
    let mut client = harness.client().await;
    let mut sibling = harness.client().await;

    let mut attach = harness
        .provider
        .hold("Target.attachToTarget", Some("A"))
        .await;
    let _req = client
        .send(
            "Target.attachToTarget",
            json!({"targetId": "A", "flatten": true}),
            None,
        )
        .await;
    let call = attach.observed().await;
    let session = harness
        .provider
        .edit(move |browser| browser.attach_target("A", call.session))
        .await;
    client
        .event("Target.attachedToTarget", |event| {
            event["params"]["sessionId"] == session
        })
        .await;

    // Deny A right before adapt_reply runs and fail the cleanup Target.detachFromTarget;
    // the peer must close so its native root detach cascades to the leaked session.
    deny_a.store(true, Ordering::Release);
    harness
        .provider
        .edit(|browser| browser.reject_detach = true)
        .await;
    attach
        .receipt(&harness.provider, json!({"sessionId": session}))
        .await;

    client.assert_closed().await;
    assert_eq!(
        sibling.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    assert!(
        !harness
            .provider
            .edit(|browser| browser.attached_targets())
            .await
            .iter()
            .any(|target| target == "A")
    );
    harness.finish().await;
}
