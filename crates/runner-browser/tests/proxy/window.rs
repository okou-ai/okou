use runner_browser::ProxyExitReason;
use serde_json::json;

use crate::common::{Harness, within};

#[tokio::test]
async fn creates_a_tab_in_the_assigned_window_and_hides_the_placement_marker() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let target = client
        .result(
            "Target.createTarget",
            json!({"url":"https://example.test/new"}),
            None,
        )
        .await;
    let id = target["targetId"].as_str().unwrap().to_owned();
    let info = client.result("Target.getTargetInfo", target, None).await;
    assert_eq!(info["targetInfo"]["url"], "https://example.test/new");
    assert!(
        harness
            .provider
            .edit(move |browser| browser.pages(0).contains(&id))
            .await
    );
    let calls = harness.provider.calls().await;
    assert!(calls.iter().any(|call| {
        call.method == "Target.createTarget"
            && call.params["url"]
                .as_str()
                .is_some_and(|url| url.starts_with("about:blank#okou-cdp-create-"))
    }));
    assert!(
        calls.iter().any(|call| call.method == "Page.navigate"
            && call.params["url"] == "https://example.test/new")
    );
    harness.finish().await;
}

#[tokio::test]
async fn window_completes_a_creation_accepted_before_its_peer_disconnected() {
    let harness = Harness::new().await;
    let mut peer = harness.client().await;
    let mut observer = harness.client().await;
    observer
        .result(
            "Target.setDiscoverTargets",
            json!({"discover":true,"filter":[{"type":"page"}]}),
            None,
        )
        .await;
    let mut creation = harness.provider.hold("Target.createTarget", None).await;
    peer.send(
        "Target.createTarget",
        json!({"url":"https://example.test/accepted"}),
        None,
    )
    .await;
    creation.observed().await;
    let mut peer_detach = harness.provider.hold("Target.detachFromTarget", None).await;
    drop(peer);
    peer_detach.observed().await;
    peer_detach.resume(&harness.provider).await;
    creation.resume(&harness.provider).await;
    observer
        .event("Target.targetCreated", |event| {
            event["params"]["targetInfo"]["url"] == "https://example.test/accepted"
        })
        .await;
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(0)).await,
        ["A", "new-11"]
    );
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(1)).await,
        ["B"]
    );
    harness.finish().await;
}

#[tokio::test]
async fn ordinary_input_stays_live_while_a_native_window_observation_waits() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let session = client.attach("A", true, None).await;
    // Hold a lookup for a newly announced target without invalidating A.
    let mut another = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("C"))
        .await;
    harness
        .provider
        .edit(|browser| browser.put("C", "page", "https://example.test/c", 0, 3, None))
        .await;
    another.observed().await;
    let lookup = client
        .send(
            "Target.getTargets",
            json!({"filter":[{"type":"page"}]}),
            None,
        )
        .await;
    assert_eq!(
        client
            .result(
                "Input.dispatchKeyEvent",
                json!({"type":"keyUp"}),
                Some(&session)
            )
            .await,
        json!({})
    );
    another.resume(&harness.provider).await;
    assert!(
        client.reply(lookup).await["result"]["targetInfos"]
            .as_array()
            .unwrap()
            .iter()
            .any(|info| info["targetId"] == "C")
    );
    harness.finish().await;
}

#[tokio::test]
async fn movement_revokes_a_page_session_even_when_target_info_stays_the_same() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let session = client.attach("A", true, None).await;
    client
        .result("Target.createTarget", json!({"url":"about:blank"}), None)
        .await;
    harness
        .provider
        .edit(|browser| browser.move_page("A", 1))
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
    harness.finish().await;
}

#[tokio::test]
async fn proven_frame_survives_an_unrelated_move_but_not_its_parent_leaving() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let page = client.attach("A", true, None).await;
    client
        .result(
            "Target.setAutoAttach",
            json!({"autoAttach":true,"waitForDebuggerOnStart":false,"flatten":true}),
            Some(&page),
        )
        .await;
    let frame = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["targetInfo"]["targetId"] == "IFRAME-A"
        })
        .await;
    let frame_id = frame["params"]["sessionId"].as_str().unwrap();
    harness
        .provider
        .edit(|browser| browser.move_page("B", 0))
        .await;
    assert_eq!(
        client
            .result("Runtime.enable", json!({}), Some(frame_id))
            .await,
        json!({})
    );
    harness
        .provider
        .edit(|browser| browser.move_page("A", 1))
        .await;
    client
        .event("Target.detachedFromTarget", |event| {
            event["params"]["sessionId"] == page
        })
        .await;
    assert_eq!(
        client
            .request("Runtime.enable", json!({}), Some(frame_id))
            .await["error"]["code"],
        -32000
    );
    harness.finish().await;
}

#[tokio::test]
async fn native_iframe_close_errors_do_not_create_a_replacement_tab() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let page = client.attach("A", true, None).await;
    client
        .result(
            "Target.setAutoAttach",
            json!({"autoAttach":true,"waitForDebuggerOnStart":false,"flatten":true}),
            Some(&page),
        )
        .await;
    let frame = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["targetInfo"]["targetId"] == "IFRAME-A"
        })
        .await;
    let session = frame["params"]["sessionId"].as_str().unwrap();
    for (method, params, channel) in [
        ("Page.close", json!({}), Some(session)),
        ("Target.closeTarget", json!({"targetId":"IFRAME-A"}), None),
    ] {
        assert_eq!(
            client.request(method, params, channel).await["error"]["message"],
            "Command can only be executed on top-level targets"
        );
    }
    assert!(
        !harness
            .provider
            .calls()
            .await
            .iter()
            .any(|call| call.method == "Target.createTarget")
    );
    harness.finish().await;
}

#[tokio::test]
async fn closes_a_page_or_tab_with_a_blank_survivor_in_the_same_window() {
    for target in ["A", "TAB-A"] {
        let harness = Harness::new().await;
        let mut client = harness.client().await;
        assert_eq!(
            client
                .result("Target.closeTarget", json!({"targetId":target}), None)
                .await,
            json!({"success":true})
        );
        let pages = harness
            .provider
            .edit(|browser| (browser.pages(0), browser.pages(1)))
            .await;
        assert_eq!(pages.0.len(), 1);
        assert!(pages.0[0].starts_with("new-"));
        assert_eq!(pages.1, ["B"]);
        harness.finish().await;
    }
}

#[tokio::test]
async fn page_close_receipt_can_settle_after_its_native_session_retires() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let session = client.attach("A", true, None).await;
    assert_eq!(
        client.result("Page.close", json!({}), Some(&session)).await,
        json!({})
    );
    assert_eq!(
        harness
            .provider
            .edit(|browser| browser.pages(0).len())
            .await,
        1
    );
    harness.finish().await;
}

#[tokio::test]
async fn extension_control_tab_is_never_the_only_survivor() {
    let harness = Harness::new().await;
    harness
        .provider
        .edit(|browser| {
            browser.put(
                "CONTROL",
                "page",
                "chrome-extension://another/control.html",
                0,
                3,
                None,
            )
        })
        .await;
    let mut client = harness.client().await;
    client
        .result("Target.closeTarget", json!({"targetId":"A"}), None)
        .await;
    let pages = harness.provider.edit(|browser| browser.pages(0)).await;
    assert_eq!(pages, ["CONTROL", "new-11"]);
    harness.finish().await;
}

#[tokio::test]
async fn an_unfinished_creation_is_excluded_from_close_survivors() {
    let harness = Harness::new().await;
    let mut creator = harness.client().await;
    let mut closer = harness.client().await;
    let mut navigation = harness.provider.hold("Page.navigate", None).await;
    let create = creator
        .send(
            "Target.createTarget",
            json!({"url":"https://example.test/wait"}),
            None,
        )
        .await;
    navigation.observed().await;
    closer
        .result("Target.closeTarget", json!({"targetId":"A"}), None)
        .await;
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(0)).await,
        ["new-11", "new-12"]
    );
    navigation.resume(&harness.provider).await;
    assert_eq!(creator.reply(create).await["result"]["targetId"], "new-11");
    harness.finish().await;
}

#[tokio::test]
async fn failed_placement_navigation_rolls_back_without_exposing_the_target() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let mut navigation = harness.provider.hold("Page.navigate", None).await;
    let create = client
        .send(
            "Target.createTarget",
            json!({"url":"https://example.test/rollback"}),
            None,
        )
        .await;
    navigation.observed().await;
    navigation
        .reject(&harness.provider, -32000, "Native navigation failed")
        .await;
    assert_eq!(
        client.reply(create).await["error"]["message"],
        "Native navigation failed"
    );
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(0)).await,
        ["A"]
    );
    client
        .result("Target.closeTarget", json!({"targetId":"A"}), None)
        .await;
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(0)).await,
        ["new-12"]
    );
    harness.finish().await;
}

#[tokio::test]
async fn failed_blank_preparation_retains_the_original_and_can_be_retried_explicitly() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let mut navigation = harness.provider.hold("Page.navigate", None).await;
    let close = client
        .send("Target.closeTarget", json!({"targetId":"A"}), None)
        .await;
    navigation.observed().await;
    navigation
        .reject(&harness.provider, -32000, "Native navigation failed")
        .await;
    assert_eq!(
        client.reply(close).await["error"]["message"],
        "Native navigation failed"
    );
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(0)).await,
        ["A"]
    );
    assert_eq!(
        client
            .result("Target.closeTarget", json!({"targetId":"A"}), None)
            .await,
        json!({"success":true})
    );
    harness.finish().await;
}

#[tokio::test]
async fn rechecks_the_close_target_after_replacement_is_prepared() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let mut navigation = harness.provider.hold("Page.navigate", None).await;
    let close = client
        .send("Target.closeTarget", json!({"targetId":"A"}), None)
        .await;
    navigation.observed().await;
    harness
        .provider
        .edit(|browser| browser.move_page("A", 1))
        .await;
    navigation.resume(&harness.provider).await;
    assert_eq!(client.reply(close).await["error"]["code"], -32000);
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(1)).await,
        ["A", "B"]
    );
    harness.finish().await;
}

#[tokio::test]
async fn overlapping_closes_with_delayed_native_retirement_share_one_survivor() {
    for method in ["Target.closeTarget", "Page.close"] {
        let harness = Harness::new().await;
        let mut one = harness.client().await;
        let mut two = harness.client().await;
        let mut input = harness.client().await;
        harness
            .provider
            .edit(|browser| {
                browser.put("C", "page", "https://example.test/c", 0, 3, None);
                browser.defer_close.insert("A".into());
                browser.defer_close.insert("C".into());
            })
            .await;
        let (a, c) = if method == "Page.close" {
            (
                Some(one.attach("A", true, None).await),
                Some(two.attach("C", true, None).await),
            )
        } else {
            (None, None)
        };
        let first = one
            .send(method, json!({"targetId":"A"}), a.as_deref())
            .await;
        assert!(one.reply(first).await.get("result").is_some());
        let mut held = harness.provider.hold(method, Some("C")).await;
        let second = two
            .send(method, json!({"targetId":"C"}), c.as_deref())
            .await;
        held.observed().await;
        assert_eq!(
            input
                .result("Input.dispatchKeyEvent", json!({"type":"keyUp"}), None)
                .await,
            json!({})
        );
        held.resume(&harness.provider).await;
        assert!(two.reply(second).await.get("result").is_some());
        harness
            .provider
            .edit(|browser| {
                browser.remove("A");
                browser.remove("C");
            })
            .await;
        assert_eq!(
            harness.provider.edit(|browser| browser.pages(0)).await,
            ["new-11"]
        );
        harness.finish().await;
    }
}

#[tokio::test]
async fn a_close_with_lost_acknowledgement_keeps_its_reservation() {
    let harness = Harness::new().await;
    let mut one = harness.client().await;
    let mut two = harness.client().await;
    harness
        .provider
        .edit(|browser| browser.put("C", "page", "https://example.test/c", 0, 3, None))
        .await;
    let mut close = harness.provider.hold("Target.closeTarget", Some("A")).await;
    one.send("Target.closeTarget", json!({"targetId":"A"}), None)
        .await;
    close.observed().await;
    drop(one);
    close
        .reject(&harness.provider, -32000, "Unconfirmed close")
        .await;
    two.result("Target.closeTarget", json!({"targetId":"C"}), None)
        .await;
    harness.provider.edit(|browser| browser.remove("A")).await;
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(0)).await,
        ["new-11"]
    );
    harness.finish().await;
}

#[tokio::test]
async fn window_creation_and_profile_operations_are_denied_without_native_mutation() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let start = harness.provider.calls().await.len();
    for (method, params) in [
        (
            "Target.createTarget",
            json!({"url":"about:blank","newWindow":true}),
        ),
        (
            "Target.createTarget",
            json!({"url":"about:blank","hidden":true}),
        ),
        (
            "Target.createTarget",
            json!({"url":"about:blank","browserContextId":"another"}),
        ),
        ("Target.closeTarget", json!({"targetId":"BROWSER"})),
        ("Target.closeTarget", json!({"targetId":"B"})),
        ("Browser.close", json!({})),
        ("Browser.crash", json!({})),
        (
            "Target.disposeBrowserContext",
            json!({"browserContextId":"default"}),
        ),
    ] {
        assert_eq!(
            client.request(method, params, None).await["error"]["code"],
            -32000,
            "{method}"
        );
    }
    assert_eq!(harness.provider.calls().await.len(), start);
    assert_eq!(
        harness
            .provider
            .edit(|browser| (browser.pages(0), browser.pages(1)))
            .await,
        (vec!["A".to_owned()], vec!["B".to_owned()])
    );
    harness.finish().await;
}

#[tokio::test]
async fn rewrites_window_id_for_reading_bounds_and_content_size_only() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    client
        .result(
            "Browser.setContentsSize",
            json!({"windowId":1,"width":800,"height":600}),
            None,
        )
        .await;
    assert_eq!(
        client
            .result("Browser.getWindowBounds", json!({"windowId":1}), None)
            .await,
        json!({"bounds":{"width":800,"height":600}})
    );
    assert_eq!(
        client
            .request(
                "Browser.setWindowBounds",
                json!({"windowId":1,"bounds":{"width":1024}}),
                None
            )
            .await["error"]["code"],
        -32000
    );
    assert_eq!(
        client
            .result("Browser.getWindowForTarget", json!({}), None)
            .await["windowId"],
        0
    );
    let calls = harness.provider.calls().await;
    assert!(
        calls
            .iter()
            .filter(|call| matches!(
                call.method.as_str(),
                "Browser.getWindowBounds" | "Browser.setContentsSize"
            ))
            .all(|call| call.params["windowId"] == 0)
    );
    assert!(
        !calls
            .iter()
            .any(|call| call.method == "Browser.setWindowBounds")
    );
    harness.finish().await;
}

#[tokio::test]
async fn removing_the_native_window_retires_the_proxy() {
    let harness = Harness::new().await;
    let client = harness.client().await;
    harness.provider.edit(|browser| browser.remove("A")).await;
    assert_eq!(
        within(harness.proxy.wait_closed()).await.reason,
        ProxyExitReason::WindowRemoved
    );
    client.assert_closed().await;
    harness.finish().await;
}

#[tokio::test]
async fn closing_non_final_pages_and_tabs_preserves_native_behavior() {
    for id in ["A", "TAB-A"] {
        let harness = Harness::new().await;
        let mut client = harness.client().await;
        let tab = client.attach("TAB-A", true, None).await;
        assert_eq!(
            client.request("Page.close", json!({}), Some(&tab)).await["error"]["code"],
            -32601
        );
        harness
            .provider
            .edit(|browser| browser.put("C", "page", "https://example.test/c", 0, 3, None))
            .await;
        assert_eq!(
            client
                .result("Target.closeTarget", json!({"targetId":id}), None)
                .await,
            json!({"success":true})
        );
        assert_eq!(
            harness.provider.edit(|browser| browser.pages(0)).await,
            ["C"]
        );
        assert!(
            !harness
                .provider
                .calls()
                .await
                .iter()
                .any(|call| call.method == "Target.createTarget")
        );
        harness.finish().await;
    }
}

#[tokio::test]
async fn closing_commands_answer_on_flat_and_legacy_routes_after_page_retirement() {
    for flatten in [true, false] {
        for (method, target) in [
            ("Page.close", None),
            ("Target.closeTarget", Some("A")),
            ("Target.closeTarget", Some("TAB-A")),
        ] {
            let harness = Harness::new().await;
            let mut client = harness.client().await;
            let page = client.attach("A", flatten, None).await;
            let params = target.map_or_else(|| json!({}), |id| json!({"targetId":id}));
            let result = if flatten {
                client.result(method, params, Some(&page)).await
            } else {
                client.result("Target.sendMessageToTarget", json!({
                    "sessionId":page,"message":json!({"id":67,"method":method,"params":params}).to_string()
                }), None).await;
                let event = client
                    .event("Target.receivedMessageFromTarget", |event| {
                        event["params"]["sessionId"] == page
                    })
                    .await;
                let reply: serde_json::Value =
                    serde_json::from_str(event["params"]["message"].as_str().unwrap()).unwrap();
                assert_eq!(reply["id"], 67);
                reply["result"].clone()
            };
            assert_eq!(
                result,
                if method == "Page.close" {
                    json!({})
                } else {
                    json!({"success":true})
                }
            );
            assert_eq!(
                harness.provider.edit(|browser| browser.pages(0)).await,
                ["new-11"]
            );
            harness.finish().await;
        }
    }
}

#[tokio::test]
async fn rollback_and_committed_navigation_receipts_keep_an_unfinished_tab_out_of_survivors() {
    for rollback in [false, true] {
        let harness = Harness::new().await;
        let mut creator = harness.client().await;
        let mut closer = harness.client().await;
        let mut nav = harness.provider.hold("Page.navigate", None).await;
        let create = creator
            .send(
                "Target.createTarget",
                json!({"url":"https://example.test/new"}),
                None,
            )
            .await;
        let selected = nav.observed().await.session.unwrap();
        let mut detach = harness
            .provider
            .hold("Target.detachFromTarget", Some(&selected))
            .await;
        nav.resume(&harness.provider).await;
        detach.observed().await;
        let detach = if rollback {
            harness
                .provider
                .edit(|browser| {
                    browser.defer_close.insert("new-11".into());
                })
                .await;
            detach
                .reject(&harness.provider, -32000, "Native detach unavailable")
                .await;
            assert_eq!(
                creator.reply(create).await["error"]["message"],
                "Native detach unavailable"
            );
            None
        } else {
            Some(detach)
        };
        closer
            .result("Target.closeTarget", json!({"targetId":"A"}), None)
            .await;
        assert_eq!(
            harness.provider.edit(|browser| browser.pages(0)).await,
            ["new-11", "new-12"]
        );
        if let Some(detach) = detach {
            detach.resume(&harness.provider).await;
            assert_eq!(creator.reply(create).await["result"]["targetId"], "new-11");
        } else {
            harness
                .provider
                .edit(|browser| browser.remove("new-11"))
                .await;
            assert_eq!(
                harness.provider.edit(|browser| browser.pages(0)).await,
                ["new-12"]
            );
        }
        harness.finish().await;
    }
}

#[tokio::test]
async fn a_failed_close_does_not_release_another_clients_reservation_on_the_same_page() {
    let harness = Harness::new().await;
    let mut one = harness.client().await;
    let mut two = harness.client().await;
    let mut prep = harness.provider.hold("Page.navigate", None).await;
    let first = one
        .send("Target.closeTarget", json!({"targetId":"A"}), None)
        .await;
    prep.observed().await;
    let second = two
        .send("Target.closeTarget", json!({"targetId":"A"}), None)
        .await;
    assert_eq!(
        two.result("Future.echo", json!({"barrier":true}), None)
            .await,
        json!({"opaque":{"barrier":true}})
    );
    prep.reject(&harness.provider, -32000, "Native navigation failed")
        .await;
    assert_eq!(
        one.reply(first).await["error"]["message"],
        "Native navigation failed"
    );
    assert_eq!(two.reply(second).await["result"], json!({"success":true}));
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(0)).await,
        ["new-12"]
    );
    harness.finish().await;
}

#[tokio::test]
async fn retired_source_settles_create_reply_without_undoing_a_confirmed_tab() {
    for flatten in [false, true] {
        let harness = Harness::new().await;
        let mut creator = harness.client().await;
        let mut closer = harness.client().await;
        let source = creator.attach("A", flatten, None).await;
        let mut navigation = harness.provider.hold("Page.navigate", None).await;
        let params = json!({"url":"https://example.test/create"});
        if flatten {
            creator
                .send_id(53, "Target.createTarget", params, Some(&source))
                .await;
        } else {
            creator.result("Target.sendMessageToTarget", json!({
                "sessionId":source,
                "message":json!({"id":53,"method":"Target.createTarget","params":params}).to_string()
            }), None).await;
        }
        navigation.observed().await;
        closer
            .result("Target.closeTarget", json!({"targetId":"A"}), None)
            .await;
        navigation.resume(&harness.provider).await;
        let reply = if flatten {
            creator.reply(53).await
        } else {
            let message = creator
                .event("Target.receivedMessageFromTarget", |event| {
                    event["params"]["sessionId"] == source
                })
                .await;
            serde_json::from_str(message["params"]["message"].as_str().unwrap()).unwrap()
        };
        assert_eq!(
            reply["error"]["message"],
            "Scoped Browser operation could not be confirmed; inspect before retrying"
        );
        assert_eq!(
            harness.provider.edit(|browser| browser.pages(0)).await,
            ["new-11", "new-12"]
        );
        harness.finish().await;
    }
}

#[tokio::test]
async fn nested_command_waiting_for_authority_keeps_its_reply_after_channel_retirement() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let mut closer = harness.client().await;
    let source = client.attach("A", false, None).await;
    let mut lookup = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("LATE"))
        .await;
    harness
        .provider
        .edit(|browser| {
            browser.put(
                "LATE",
                "page",
                "https://example.test/elsewhere",
                1,
                40,
                None,
            )
        })
        .await;
    client
        .result(
            "Target.sendMessageToTarget",
            json!({
                "sessionId":source, "message":json!({
                    "id":52,"method":"Target.getTargetInfo","params":{"targetId":"LATE"}
                }).to_string()
            }),
            None,
        )
        .await;
    lookup.observed().await;
    closer
        .result("Target.closeTarget", json!({"targetId":"A"}), None)
        .await;
    lookup.resume(&harness.provider).await;
    let event = client
        .event("Target.receivedMessageFromTarget", |event| {
            event["params"]["sessionId"] == source
        })
        .await;
    let reply: serde_json::Value =
        serde_json::from_str(event["params"]["message"].as_str().unwrap()).unwrap();
    assert_eq!(reply["id"], 52);
    assert_eq!(reply["error"]["code"], -32000);
    assert!(
        reply["error"]["message"]
            .as_str()
            .unwrap()
            .contains("target is unavailable")
    );
    harness.finish().await;
}

#[tokio::test]
async fn discovery_reply_waiting_for_filtering_settles_after_its_page_retires() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let mut closer = harness.client().await;
    let source = client.attach("A", true, None).await;
    let mut lookup = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("LATE"))
        .await;
    harness
        .provider
        .edit(|browser| browser.put("LATE", "page", "https://example.test/late", 0, 40, None))
        .await;
    let id = client
        .send("Target.getTargets", json!({}), Some(&source))
        .await;
    lookup.observed().await;
    assert_eq!(
        client
            .result("Future.echo", json!({"barrier":true}), Some(&source))
            .await,
        json!({"opaque":{"barrier":true}})
    );
    closer
        .result("Target.closeTarget", json!({"targetId":"A"}), None)
        .await;
    lookup.resume(&harness.provider).await;
    assert_eq!(
        client.reply(id).await["error"]["message"],
        "Scoped Browser operation could not be confirmed; inspect before retrying"
    );
    harness.finish().await;
}

#[tokio::test]
async fn root_related_iframe_survives_an_unrelated_tab_move_during_revalidation() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    client
        .result(
            "Target.autoAttachRelated",
            json!({
                "targetId": "A",
                "waitForDebuggerOnStart": false,
                "filter": [{"type": "iframe"}]
            }),
            None,
        )
        .await;
    let attached = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["targetInfo"]["targetId"] == "IFRAME-A"
        })
        .await;
    let frame_session = attached["params"]["sessionId"].as_str().unwrap().to_owned();
    let mut probe_a = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("A"))
        .await;
    harness
        .provider
        .edit(|browser| browser.move_page("B", 0))
        .await;
    probe_a.observed().await;
    let req = client
        .send("Runtime.enable", json!({}), Some(&frame_session))
        .await;
    probe_a.resume(&harness.provider).await;
    assert_eq!(client.reply(req).await["result"], json!({}));
    assert!(!client.pending().iter().any(|event| {
        event["method"] == "Target.detachedFromTarget"
            && event["params"]["sessionId"] == frame_session
    }));
    harness.finish().await;
}

#[tokio::test]
async fn transient_window_lookup_error_does_not_poison_target_membership() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let mut probe = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("TAB-A"))
        .await;
    let first = client
        .send("Target.getTargetInfo", json!({"targetId": "TAB-A"}), None)
        .await;
    probe.observed().await;
    probe
        .reject(&harness.provider, -32001, "Transient lookup error")
        .await;
    assert_eq!(client.reply(first).await["error"]["code"], -32001);
    let info = client
        .result("Target.getTargetInfo", json!({"targetId": "TAB-A"}), None)
        .await;
    assert_eq!(info["targetInfo"]["targetId"], "TAB-A");
    harness.finish().await;
}

#[tokio::test]
async fn concurrent_transient_window_lookup_error_propagates_to_all_waiters() {
    let harness = Harness::new().await;
    let mut first_client = harness.client().await;
    let mut second_client = harness.client().await;
    let mut probe = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("TAB-A"))
        .await;
    let req1 = first_client
        .send("Target.getTargetInfo", json!({"targetId": "TAB-A"}), None)
        .await;
    probe.observed().await;
    let req2 = second_client
        .send("Target.getTargetInfo", json!({"targetId": "TAB-A"}), None)
        .await;
    // Let the second client join the in-flight shared membership future before rejecting it.
    let _ = second_client
        .result("Runtime.enable", json!({}), None)
        .await;
    probe
        .reject(&harness.provider, -32001, "Transient lookup error")
        .await;
    assert_eq!(first_client.reply(req1).await["error"]["code"], -32001);
    assert_eq!(second_client.reply(req2).await["error"]["code"], -32001);

    let info = second_client
        .result("Target.getTargetInfo", json!({"targetId": "TAB-A"}), None)
        .await;
    assert_eq!(info["targetInfo"]["targetId"], "TAB-A");
    harness.finish().await;
}

#[tokio::test]
async fn close_target_creates_survivor_when_another_tab_leaves_after_survivor_check() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    harness
        .provider
        .edit(|browser| browser.put("C", "page", "https://example.test/c", 0, 3, None))
        .await;
    assert_eq!(
        client
            .result("Target.getTargetInfo", json!({"targetId": "C"}), None)
            .await["targetInfo"]["targetId"],
        "C"
    );

    let mut get_window = harness.provider.hold("Runtime.evaluate", None).await;
    let close = client
        .send("Target.closeTarget", json!({"targetId": "A"}), None)
        .await;
    get_window.observed().await;
    // Hold the post-getWindow confirm_window check on A, then move C out before A closes.
    let mut confirm_a = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("A"))
        .await;
    get_window.resume(&harness.provider).await;
    confirm_a.observed().await;
    harness
        .provider
        .edit(|browser| browser.move_page("C", 1))
        .await;
    confirm_a.resume(&harness.provider).await;

    assert_eq!(
        client.reply(close).await["result"],
        json!({"success": true})
    );
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(0)).await,
        ["new-11"]
    );
    harness.finish().await;
}

#[tokio::test]
async fn disconnected_peer_before_close_dispatch_releases_close_reservation() {
    let harness = Harness::new().await;
    let mut first = harness.client().await;
    let mut second = harness.client().await;
    harness
        .provider
        .edit(|browser| browser.put("C", "page", "https://example.test/c", 0, 3, None))
        .await;
    assert_eq!(
        second
            .result("Target.getTargetInfo", json!({"targetId": "C"}), None)
            .await["targetInfo"]["targetId"],
        "C"
    );

    let mut get_window = harness.provider.hold("Runtime.evaluate", None).await;
    let _close_a = first
        .send("Target.closeTarget", json!({"targetId": "A"}), None)
        .await;
    get_window.observed().await;
    drop(first);
    // Sync through the shared upstream wire so Driver processes first's root release
    // before resuming get_window.
    assert_eq!(
        second.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    get_window.resume(&harness.provider).await;

    // Closing C from the surviving peer must serialize behind first's aborted close and see
    // zero leaked reservation for A, so no spurious replacement tab is created.
    assert_eq!(
        second
            .result("Target.closeTarget", json!({"targetId": "C"}), None)
            .await,
        json!({"success": true})
    );
    assert_eq!(
        harness.provider.edit(|browser| browser.pages(0)).await,
        ["A"]
    );
    harness.finish().await;
}
