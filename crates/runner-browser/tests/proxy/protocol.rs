use serde_json::{Value, json};

use crate::common::{Client, Harness};

fn ids(result: &Value) -> Vec<&str> {
    result["targetInfos"]
        .as_array()
        .unwrap()
        .iter()
        .map(|info| info["targetId"].as_str().unwrap())
        .collect()
}

async fn browser_session(client: &mut Client) -> String {
    client
        .result("Target.attachToBrowserTarget", json!({}), None)
        .await["sessionId"]
        .as_str()
        .unwrap()
        .into()
}

#[tokio::test]
async fn target_discovery_filters_foreign_pages_and_unproven_frames() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let result = client
        .result("Target.getTargets", json!({"filter":[{}]}), None)
        .await;
    assert_eq!(result["extra"], "native-result-field");
    let targets = ids(&result);
    for expected in ["A", "BROWSER", "SHARED", "TAB-A"] {
        assert!(targets.contains(&expected));
    }
    for hidden in ["B", "TAB-B", "IFRAME-A", "IFRAME-B", "WORKER"] {
        assert!(!targets.contains(&hidden));
    }
    let result = client
        .result("Target.getTargetInfo", json!({"targetId":"A"}), None)
        .await;
    assert_eq!(result["targetInfo"]["opaque"], 7);
    assert_eq!(result["targetInfo"]["title"], "fixture title");
    harness.finish().await;
}

#[tokio::test]
async fn opaque_request_params_and_native_error_data_round_trip() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let params = json!({"targetId": "opaque", "windowId": 81, "sessionId": "payload"});
    assert_eq!(
        client.result("Future.echo", params.clone(), None).await,
        json!({"opaque": params})
    );
    assert_eq!(
        client.request("Future.error", json!({}), None).await["error"],
        json!({
            "code": -32601, "message": "Native error remains unchanged", "data": {"original": true}
        })
    );
    harness.finish().await;
}

#[tokio::test]
async fn an_owned_session_cannot_be_addressed_by_a_sibling_peer() {
    let harness = Harness::new().await;
    let mut owner = harness.client().await;
    let session = owner.attach("A", true, None).await;
    let mut other = harness.client().await;
    let start = harness.provider.calls().await.len();
    for (method, params, channel) in [
        ("Runtime.enable", json!({}), Some(session.as_str())),
        (
            "Target.detachFromTarget",
            json!({"sessionId": session}),
            None,
        ),
        (
            "Target.sendMessageToTarget",
            json!({"sessionId":session,"message":"{}"}),
            None,
        ),
    ] {
        let reply = other.request(method, params, channel).await;
        assert_eq!(reply["error"]["code"], -32000);
        assert!(
            reply["error"]["message"]
                .as_str()
                .unwrap()
                .contains("session is unavailable")
        );
    }
    assert_eq!(harness.provider.calls().await.len(), start);
    assert_eq!(
        owner
            .result("Runtime.enable", json!({}), Some(&session))
            .await,
        json!({})
    );
    harness.finish().await;
}

#[tokio::test]
async fn ordinary_flat_input_uses_cached_window_admission() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let session = client.attach("A", true, None).await;
    let before = harness
        .provider
        .calls()
        .await
        .iter()
        .filter(|call| {
            call.method == "Browser.getWindowForTarget" && call.params["targetId"] == "A"
        })
        .count();
    for _ in 0..10 {
        assert_eq!(
            client
                .result(
                    "Input.dispatchMouseEvent",
                    json!({"type":"mouseMoved","x":1,"y":2}),
                    Some(&session)
                )
                .await,
            json!({})
        );
    }
    let after = harness
        .provider
        .calls()
        .await
        .iter()
        .filter(|call| {
            call.method == "Browser.getWindowForTarget" && call.params["targetId"] == "A"
        })
        .count();
    assert_eq!(before, after);
    harness.finish().await;
}

#[tokio::test]
async fn invalid_attachment_parameters_keep_native_error_details() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    for (method, params, message) in [
        (
            "Target.setAutoAttach",
            json!({"autoAttach":"invalid","waitForDebuggerOnStart":false}),
            "Native invalid auto-attach parameters",
        ),
        (
            "Target.setAutoAttach",
            json!({"autoAttach":true,"waitForDebuggerOnStart":false,"flatten":"invalid"}),
            "Native invalid auto-attach parameters",
        ),
        (
            "Target.attachToTarget",
            json!({"targetId":"A","flatten":"invalid"}),
            "Native invalid flatten parameter",
        ),
    ] {
        assert_eq!(
            client.request(method, params, None).await["error"],
            json!({"code":-32602,"message":message})
        );
    }
    harness.finish().await;
}

#[tokio::test]
async fn negative_client_ids_remain_independent_of_private_operations() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let id = client
        .send("Target.createTarget", json!({"url":"about:blank"}), None)
        .await;
    client
        .send_id(-1, "Future.echo", json!({"id":"opaque"}), None)
        .await;
    client.send_id(-2, "Future.error", json!({}), None).await;
    assert_eq!(
        client.reply(-1).await["result"],
        json!({"opaque":{"id":"opaque"}})
    );
    assert_eq!(
        client.reply(-2).await["error"]["data"],
        json!({"original":true})
    );
    assert!(client.reply(id).await["result"]["targetId"].is_string());
    harness.finish().await;
}

#[tokio::test]
async fn legacy_child_envelopes_keep_the_inner_id_and_empty_root() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let legacy = client.attach("A", false, None).await;
    for empty_root in [false, true] {
        let mut inner = json!({"id":-99,"method":"Future.echo","params":{"mode":empty_root}});
        if empty_root {
            inner["sessionId"] = "".into();
        }
        client
            .result(
                "Target.sendMessageToTarget",
                json!({"sessionId":legacy,"message":inner.to_string()}),
                None,
            )
            .await;
        let event = client
            .event("Target.receivedMessageFromTarget", |event| {
                event["params"]["sessionId"] == legacy
            })
            .await;
        let reply: Value =
            serde_json::from_str(event["params"]["message"].as_str().unwrap()).unwrap();
        assert_eq!(
            reply,
            json!({"id":-99,"result":{"opaque":{"mode":empty_root}}})
        );
    }
    harness.finish().await;
}

#[tokio::test]
async fn concurrent_attachments_to_the_same_target_keep_their_own_reply_modes() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let mut held = harness
        .provider
        .hold("Target.attachToTarget", Some("A"))
        .await;
    let first = client
        .send(
            "Target.attachToTarget",
            json!({"targetId":"A","flatten":false}),
            None,
        )
        .await;
    held.observed().await;
    let flat = client.attach("A", true, None).await;
    held.resume(&harness.provider).await;
    let response = client.reply(first).await;
    let legacy = response["result"]["sessionId"].as_str().unwrap();
    assert_ne!(flat, legacy);
    assert_eq!(
        client
            .result("Runtime.enable", json!({}), Some(&flat))
            .await,
        json!({})
    );
    client.result("Target.sendMessageToTarget", json!({
        "sessionId":legacy,"message":json!({"id":900,"method":"Runtime.enable","params":{}}).to_string()
    }), None).await;
    let wrapped = client
        .event("Target.receivedMessageFromTarget", |event| {
            event["params"]["sessionId"] == legacy
        })
        .await;
    let reply: Value =
        serde_json::from_str(wrapped["params"]["message"].as_str().unwrap()).unwrap();
    assert_eq!(reply, json!({"id":900,"result":{}}));
    harness.finish().await;
}

#[tokio::test]
async fn browser_attachment_is_non_recursive_and_frame_ownership_requires_provenance() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let browser = browser_session(&mut client).await;
    assert_eq!(
        client
            .request(
                "Target.attachToTarget",
                json!({"targetId":"IFRAME-A","flatten":true}),
                Some(&browser)
            )
            .await["error"]["code"],
        -32000
    );
    let page = client.attach("A", true, Some(&browser)).await;
    client.result("Target.setAutoAttach", json!({"autoAttach":true,"waitForDebuggerOnStart":false,"flatten":true,"filter":[{"type":"iframe"}]}), Some(&page)).await;
    let attached = client
        .event("Target.attachedToTarget", |event| {
            event["sessionId"] == page && event["params"]["targetInfo"]["targetId"] == "IFRAME-A"
        })
        .await;
    let frame = attached["params"]["sessionId"].as_str().unwrap();
    assert_eq!(
        client
            .result("Runtime.enable", json!({}), Some(frame))
            .await,
        json!({})
    );
    assert_eq!(
        client
            .request(
                "Target.attachToTarget",
                json!({"targetId":"IFRAME-B","flatten":true}),
                Some(&browser)
            )
            .await["error"]["code"],
        -32000
    );
    harness.finish().await;
}

#[tokio::test]
async fn early_page_auto_attachment_respects_legacy_encoding() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let page = client.attach("A", true, None).await;
    client
        .result(
            "Target.setAutoAttach",
            json!({"autoAttach":true,"waitForDebuggerOnStart":false,"flatten":false}),
            Some(&page),
        )
        .await;
    let attached = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["targetInfo"]["targetId"] == "IFRAME-A"
        })
        .await;
    let frame = attached["params"]["sessionId"].as_str().unwrap();
    client.result("Target.sendMessageToTarget", json!({
        "sessionId":frame, "message":json!({"id":91,"method":"Runtime.enable","params":{}}).to_string()
    }), Some(&page)).await;
    let event = client
        .event("Target.receivedMessageFromTarget", |event| {
            event["params"]["sessionId"] == frame
        })
        .await;
    assert_eq!(event["sessionId"], page);
    let reply: Value = serde_json::from_str(event["params"]["message"].as_str().unwrap()).unwrap();
    assert_eq!(reply, json!({"id":91,"result":{}}));
    harness.finish().await;
}

#[tokio::test]
async fn browser_auto_attach_selects_only_owned_roots_on_root_and_browser_sessions() {
    for explicit_browser in [false, true] {
        for (kind, target) in [("page", "A"), ("tab", "TAB-A"), ("shared_worker", "SHARED")] {
            let harness = Harness::new().await;
            let mut client = harness.client().await;
            let browser = if explicit_browser {
                Some(browser_session(&mut client).await)
            } else {
                None
            };
            let start = harness.provider.calls().await.len();
            client.result("Target.setAutoAttach", json!({
                "autoAttach":true,"waitForDebuggerOnStart":true,"flatten":true,"filter":[{"type":kind}]
            }), browser.as_deref()).await;
            client
                .event("Target.attachedToTarget", |event| {
                    event["params"]["targetInfo"]["targetId"] == target
                })
                .await;
            let selected: Vec<_> = harness
                .provider
                .calls()
                .await
                .into_iter()
                .skip(start)
                .filter(|call| call.method == "Target.autoAttachRelated")
                .collect();
            assert_eq!(selected.len(), 1, "{selected:?}");
            assert_eq!(selected[0].params["targetId"], target);
            assert_eq!(selected[0].params["waitForDebuggerOnStart"], true);
            assert!(selected[0].session.is_some());
            harness.finish().await;
        }
    }
}

#[tokio::test]
async fn related_browser_target_expands_to_tab_roots_and_can_opt_into_browser_self() {
    for flat_browser in [false, true] {
        let harness = Harness::new().await;
        let mut client = harness.client().await;
        let channel = if flat_browser {
            Some(browser_session(&mut client).await)
        } else {
            None
        };
        let start = harness.provider.calls().await.len();
        client.result("Target.autoAttachRelated", json!({
            "targetId":"BROWSER","waitForDebuggerOnStart":true,"filter":[{"type":"page"},{"type":"browser"}]
        }), channel.as_deref()).await;
        client
            .event("Target.attachedToTarget", |event| {
                event["params"]["targetInfo"]["targetId"] == "A"
            })
            .await;
        let self_attached = client
            .event("Target.attachedToTarget", |event| {
                event["params"]["targetInfo"]["targetId"] == "BROWSER"
            })
            .await;
        let session = self_attached["params"]["sessionId"].as_str().unwrap();
        assert_eq!(
            client
                .result("Runtime.enable", json!({}), Some(session))
                .await,
            json!({})
        );
        let calls = harness.provider.calls().await;
        assert!(
            calls
                .iter()
                .skip(start)
                .any(|call| call.method == "Target.autoAttachRelated"
                    && call.params["targetId"] == "TAB-A")
        );
        assert!(
            !calls
                .iter()
                .skip(start)
                .any(|call| call.method == "Target.autoAttachRelated"
                    && matches!(
                        call.params["targetId"].as_str(),
                        Some("BROWSER" | "B" | "TAB-B")
                    ))
        );
        client
            .result(
                "Target.setAutoAttach",
                json!({"autoAttach":false,"waitForDebuggerOnStart":false,"flatten":true}),
                channel.as_deref(),
            )
            .await;
        client
            .event("Target.detachedFromTarget", |event| {
                event["params"]["sessionId"] == session
            })
            .await;
        harness.finish().await;
    }
}

#[tokio::test]
async fn invalid_related_selection_leaves_existing_automatic_sessions_live() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    client
        .result(
            "Target.setAutoAttach",
            json!({"autoAttach":true,"waitForDebuggerOnStart":false,"flatten":true}),
            None,
        )
        .await;
    let event = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["targetInfo"]["targetId"] == "A"
        })
        .await;
    let session = event["params"]["sessionId"].as_str().unwrap();
    for params in [
        json!({"targetId":"A","waitForDebuggerOnStart":"invalid"}),
        json!({"targetId":"A","waitForDebuggerOnStart":false,"filter":[{"exclude":"invalid"}]}),
    ] {
        assert_eq!(
            client
                .request("Target.autoAttachRelated", params, None)
                .await["error"]["message"],
            "Native invalid related parameters"
        );
        assert_eq!(
            client
                .result("Runtime.enable", json!({}), Some(session))
                .await,
            json!({})
        );
    }
    harness.finish().await;
}

#[tokio::test]
async fn related_failure_restores_the_prior_selector_mode() {
    for automatic in [true, false] {
        let harness = Harness::new().await;
        let mut client = harness.client().await;
        if automatic {
            client
                .result(
                    "Target.setAutoAttach",
                    json!({"autoAttach":true,"waitForDebuggerOnStart":false,"flatten":true}),
                    None,
                )
                .await;
        } else {
            client.result("Target.autoAttachRelated", json!({"targetId":"A","waitForDebuggerOnStart":false,"filter":[{"type":"page"}]}), None).await;
        }
        let original = client
            .event("Target.attachedToTarget", |event| {
                event["params"]["targetInfo"]["targetId"] == "A"
            })
            .await;
        let original = original["params"]["sessionId"].as_str().unwrap();
        harness
            .provider
            .edit(|browser| browser.reject_related = true)
            .await;
        let failing = if automatic { "A" } else { "BROWSER" };
        let reply = client
            .request(
                "Target.autoAttachRelated",
                json!({"targetId":failing,"waitForDebuggerOnStart":false}),
                None,
            )
            .await;
        assert_eq!(reply["error"]["data"], json!({"original":true}));
        let recovered = client
            .event("Target.attachedToTarget", |event| {
                event["params"]["targetInfo"]["targetId"] == "A"
                    && event["params"]["sessionId"] != original
            })
            .await;
        let session = recovered["params"]["sessionId"].as_str().unwrap();
        assert_eq!(
            client
                .result("Runtime.enable", json!({}), Some(session))
                .await,
            json!({})
        );
        if automatic {
            harness
                .provider
                .edit(|browser| browser.move_page("B", 0))
                .await;
            client
                .event("Target.attachedToTarget", |event| {
                    event["params"]["targetInfo"]["targetId"] == "B"
                })
                .await;
        }
        harness.finish().await;
    }
}

#[tokio::test]
async fn discovery_cancellation_is_respected_on_both_channels_during_membership_io() {
    for browser_cancelled in [false, true] {
        for timing in ["before", "removal", "addition"] {
            let harness = Harness::new().await;
            let mut client = harness.client().await;
            let browser = browser_session(&mut client).await;
            let (cancelled, active) = if browser_cancelled {
                (Some(browser.as_str()), None)
            } else {
                (None, Some(browser.as_str()))
            };
            client
                .result("Target.createTarget", json!({"url":"about:blank"}), None)
                .await;
            for channel in [cancelled, active] {
                client
                    .result(
                        "Target.setDiscoverTargets",
                        json!({"discover":true,"filter":[{"type":"tab"},{"type":"page"}]}),
                        channel,
                    )
                    .await;
                client
                    .event("Target.targetCreated", |event| {
                        event["sessionId"].as_str() == channel
                            && event["params"]["targetInfo"]["targetId"] == "TAB-A"
                    })
                    .await;
            }
            if timing == "before" {
                client
                    .result(
                        "Target.setDiscoverTargets",
                        json!({"discover":false}),
                        cancelled,
                    )
                    .await;
            }
            let entering = timing == "addition";
            let target = if entering { "TAB-B" } else { "TAB-A" };
            let held = if timing == "before" {
                None
            } else {
                Some(
                    harness
                        .provider
                        .hold("Browser.getWindowForTarget", Some(target))
                        .await,
                )
            };
            harness
                .provider
                .edit(move |browser| {
                    if entering {
                        browser.move_page("B", 0)
                    } else {
                        browser.move_page("A", 1)
                    }
                })
                .await;
            if let Some(mut held) = held {
                held.observed().await;
                client
                    .result(
                        "Target.setDiscoverTargets",
                        json!({"discover":false}),
                        cancelled,
                    )
                    .await;
                held.resume(&harness.provider).await;
            }
            let event = if entering {
                "Target.targetCreated"
            } else {
                "Target.targetDestroyed"
            };
            client
                .event(event, |message| {
                    message["sessionId"].as_str() == active
                        && (message["params"]["targetId"] == target
                            || message["params"]["targetInfo"]["targetId"] == target)
                })
                .await;
            assert!(!client.pending().iter().any(|message| {
                message["method"] == event
                    && message["sessionId"].as_str() == cancelled
                    && (if entering {
                        message["params"]["targetInfo"]["targetId"] == target
                    } else {
                        message["params"]["targetId"] == target
                    })
            }));
            harness.finish().await;
        }
    }
}

#[tokio::test]
async fn accepted_flat_and_nested_commands_settle_when_their_session_retires() {
    for (flatten, native_error) in [(true, false), (true, true), (false, false), (false, true)] {
        let harness = Harness::new().await;
        let mut client = harness.client().await;
        let session = client.attach("A", flatten, None).await;
        let mut held = harness.provider.hold("Future.echo", Some("A")).await;
        if flatten {
            client
                .send_id(-82, "Future.echo", json!({}), Some(&session))
                .await;
        } else {
            client.result("Target.sendMessageToTarget", json!({
                "sessionId":session, "message":json!({"id":-82,"method":"Future.echo","params":{}}).to_string()
            }), None).await;
        }
        held.observed().await;
        let retire = session.clone();
        harness
            .provider
            .edit(move |browser| browser.detach(&retire))
            .await;
        client
            .event("Target.detachedFromTarget", |event| {
                event["params"]["sessionId"] == session
            })
            .await;
        let native = json!({"code": -32601, "message": "Native error remains unchanged", "data": {"original": true}});
        let expected = if native_error {
            held.receipt(&harness.provider, json!({"error": native}))
                .await;
            native
        } else {
            held.receipt(&harness.provider, json!({"opaque":"retired"}))
                .await;
            json!({"code":-32000,"message":"Scoped Browser operation could not be confirmed; inspect before retrying"})
        };
        let result = if flatten {
            client.reply(-82).await
        } else {
            let wrapper = client
                .event("Target.receivedMessageFromTarget", |event| {
                    event["params"]["sessionId"] == session
                })
                .await;
            serde_json::from_str(wrapper["params"]["message"].as_str().unwrap()).unwrap()
        };
        assert_eq!(result["error"], expected);
        harness.finish().await;
    }
}

#[tokio::test]
async fn native_filters_with_no_eligible_roots_and_invalid_filters_are_preserved() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    for filter in [json!([]), json!([{"type":"iframe"},{"exclude":true}])] {
        client
            .result(
                "Target.setAutoAttach",
                json!({
                    "autoAttach":true,"waitForDebuggerOnStart":false,"flatten":true,"filter":filter
                }),
                None,
            )
            .await;
    }
    assert!(
        !harness
            .provider
            .calls()
            .await
            .iter()
            .any(|call| call.method == "Target.autoAttachRelated")
    );
    client.result("Target.setAutoAttach", json!({
        "autoAttach":true,"waitForDebuggerOnStart":false,"flatten":true,"filter":[{"type":"page"},{"exclude":true}]
    }), None).await;
    let original = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["targetInfo"]["targetId"] == "A"
        })
        .await;
    let session = original["params"]["sessionId"].as_str().unwrap();
    for (enable, filter, error) in [
        (true, json!([{}]), "Native incompatible tab/page filter"),
        (
            false,
            json!([{"type":"page"}]),
            "Native filter when disabling auto-attach",
        ),
    ] {
        let reply = client.request("Target.setAutoAttach", json!({
            "autoAttach":enable,"waitForDebuggerOnStart":false,"flatten":true,"filter":filter
        }), None).await;
        assert_eq!(reply["error"]["message"], error);
        assert_eq!(
            client
                .result("Runtime.enable", json!({}), Some(session))
                .await,
            json!({})
        );
    }
    harness.finish().await;
}

#[tokio::test]
async fn a_related_page_selector_stays_narrow_after_switching_from_automatic_selection() {
    for (use_browser, automatic) in [(false, false), (false, true), (true, true)] {
        let harness = Harness::new().await;
        let mut client = harness.client().await;
        let browser = if use_browser {
            Some(browser_session(&mut client).await)
        } else {
            None
        };
        let channel = browser.as_deref();
        if automatic {
            client
                .result(
                    "Target.setAutoAttach",
                    json!({
                        "autoAttach":true,"waitForDebuggerOnStart":false,"flatten":true
                    }),
                    channel,
                )
                .await;
        }
        client
            .result(
                "Target.setDiscoverTargets",
                json!({"discover":true}),
                channel,
            )
            .await;
        let start = harness.provider.calls().await.len();
        client
            .result(
                "Target.autoAttachRelated",
                json!({"targetId":"A","waitForDebuggerOnStart":false}),
                channel,
            )
            .await;
        harness
            .provider
            .edit(|browser| browser.move_page("B", 0))
            .await;
        client
            .event("Target.targetCreated", |event| {
                event["params"]["targetInfo"]["targetId"] == "B"
            })
            .await;
        client
            .result(
                "Target.setAutoAttach",
                json!({"autoAttach":false,"waitForDebuggerOnStart":false}),
                channel,
            )
            .await;
        let calls = harness.provider.calls().await;
        let roots: Vec<_> = calls
            .iter()
            .skip(start)
            .filter(|call| call.method == "Target.autoAttachRelated")
            .map(|call| &call.params["targetId"])
            .collect();
        assert_eq!(roots, [&json!("A")]);
        harness.finish().await;
    }
}

#[tokio::test]
async fn browser_related_filters_preserve_page_and_tab_attachment_levels() {
    for (filter, page, tab) in [
        (Value::Null, true, false),
        (json!([{}]), true, true),
        (json!([{"type":"page"}]), true, false),
        (json!([{"type":"iframe"}]), false, false),
        (json!([{"type":"tab"}]), false, true),
    ] {
        let harness = Harness::new().await;
        let mut client = harness.client().await;
        let mut params = json!({"targetId":"BROWSER","waitForDebuggerOnStart":true});
        if !filter.is_null() {
            params["filter"] = filter;
        }
        client
            .result("Target.autoAttachRelated", params, None)
            .await;
        let targets = harness
            .provider
            .edit(|browser| browser.attached_targets())
            .await;
        assert_eq!(targets.contains(&"A".to_owned()), page);
        assert_eq!(targets.contains(&"TAB-A".to_owned()), tab);
        for foreign in ["B", "TAB-B", "IFRAME-A"] {
            assert!(!targets.iter().any(|id| id == foreign), "{targets:?}");
        }
        harness.finish().await;
    }
}

#[tokio::test]
async fn browser_and_explicit_page_tab_sources_keep_the_surviving_wait_and_latest_filter() {
    for explicit_browser in [false, true] {
        for iframe in [false, true] {
            let harness = Harness::new().await;
            let mut client = harness.client().await;
            let browser = if explicit_browser {
                Some(browser_session(&mut client).await)
            } else {
                None
            };
            let channel = browser.as_deref();
            client
                .result(
                    "Target.setDiscoverTargets",
                    json!({"discover":true}),
                    channel,
                )
                .await;
            client
                .result(
                    "Target.autoAttachRelated",
                    json!({"targetId":"BROWSER","waitForDebuggerOnStart":false}),
                    channel,
                )
                .await;
            let page = client
                .event("Target.attachedToTarget", |event| {
                    event["params"]["targetInfo"]["targetId"] == "A"
                })
                .await;
            let page_id = page["params"]["sessionId"].as_str().unwrap();
            harness
                .provider
                .edit(|browser| browser.move_page("B", 0))
                .await;
            client
                .event("Target.targetCreated", |event| {
                    event["params"]["targetInfo"]["targetId"] == "B"
                })
                .await;
            for id in ["A", "TAB-A", "B"] {
                client
                    .result(
                        "Target.autoAttachRelated",
                        json!({
                            "targetId":id,"waitForDebuggerOnStart":id == "B",
                            "filter":[{"type":if iframe || id != "B" {"iframe"} else {"page"}}]
                        }),
                        channel,
                    )
                    .await;
            }
            assert_eq!(
                client
                    .result("Runtime.enable", json!({}), Some(page_id))
                    .await,
                json!({})
            );
            let start = harness.provider.calls().await.len();
            harness
                .provider
                .edit(|browser| browser.move_page("B", 1))
                .await;
            client
                .event("Target.targetDestroyed", |event| {
                    event["params"]["targetId"] == "B"
                })
                .await;
            client.result("Target.autoAttachRelated", json!({
                "targetId":"A","waitForDebuggerOnStart":false,"filter":[{"type":if iframe {"iframe"} else {"page"}}]
            }), channel).await;
            let calls = harness.provider.calls().await;
            assert!(
                calls
                    .iter()
                    .skip(start)
                    .any(|call| call.method == "Target.autoAttachRelated"
                        && call.params["targetId"] == "A"
                        && call.params["waitForDebuggerOnStart"] == false
                        && call.params["filter"][0]["type"]
                            == if iframe { "iframe" } else { "page" })
            );
            harness
                .provider
                .edit(|browser| {
                    browser.put(
                        "LATE",
                        "iframe",
                        "https://example.test/frame",
                        0,
                        1,
                        Some("A"),
                    )
                })
                .await;
            if iframe {
                let event = client
                    .event("Target.attachedToTarget", |event| {
                        event["params"]["targetInfo"]["targetId"] == "LATE"
                    })
                    .await;
                assert_eq!(event["params"]["waitingForDebugger"], false);
            } else {
                assert!(
                    !harness
                        .provider
                        .edit(|browser| browser.attached_targets())
                        .await
                        .iter()
                        .any(|id| id == "LATE")
                );
            }
            harness.finish().await;
        }
    }
}

#[tokio::test]
async fn native_target_removal_does_not_rebuild_the_remaining_related_root() {
    for (detach, destroy) in [(false, false), (true, false), (true, true)] {
        let harness = Harness::new().await;
        let mut client = harness.client().await;
        let browser = browser_session(&mut client).await;
        let channel = Some(browser.as_str());
        harness
            .provider
            .edit(|browser| browser.move_page("B", 0))
            .await;
        for target in ["A", "B"] {
            client
                .result(
                    "Target.autoAttachRelated",
                    json!({
                        "targetId":target,"waitForDebuggerOnStart":false,"filter":[{"type":"page"}]
                    }),
                    channel,
                )
                .await;
        }
        let event = client
            .event("Target.attachedToTarget", |event| {
                event["params"]["targetInfo"]["targetId"] == "A"
            })
            .await;
        let survivor = event["params"]["sessionId"].as_str().unwrap();
        let events = harness
            .provider
            .edit(move |browser| browser.remove_with_delayed_events("B", detach, destroy))
            .await;
        client
            .result("Target.getTargets", json!({"filter":[{}]}), channel)
            .await;
        client
            .result(
                "Target.autoAttachRelated",
                json!({
                    "targetId":"A","waitForDebuggerOnStart":false,"filter":[{"type":"page"}]
                }),
                channel,
            )
            .await;
        assert_eq!(
            client
                .result("Runtime.enable", json!({}), Some(survivor))
                .await,
            json!({})
        );
        harness
            .provider
            .edit(move |browser| browser.deliver(events))
            .await;
        harness.finish().await;
    }
}

#[tokio::test]
async fn unrelated_move_during_membership_does_not_retire_an_owned_session() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    client
        .result(
            "Target.autoAttachRelated",
            json!({
                "targetId":"BROWSER","waitForDebuggerOnStart":false,"filter":[{"type":"page"}]
            }),
            None,
        )
        .await;
    let original = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["targetInfo"]["targetId"] == "A"
        })
        .await;
    let session = original["params"]["sessionId"].as_str().unwrap();
    let mut held = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("TAB-A"))
        .await;
    harness
        .provider
        .edit(|browser| browser.move_page("B", 0))
        .await;
    let check = client
        .send(
            "Target.autoAttachRelated",
            json!({
                "targetId":"BROWSER","waitForDebuggerOnStart":false,"filter":[{"type":"page"}]
            }),
            None,
        )
        .await;
    held.observed().await;
    harness
        .provider
        .edit(|browser| browser.move_page("B", 1))
        .await;
    held.resume(&harness.provider).await;
    assert_eq!(client.reply(check).await["result"], json!({}));
    assert_eq!(
        client
            .result("Runtime.enable", json!({}), Some(session))
            .await,
        json!({})
    );
    harness.finish().await;
}

#[tokio::test]
async fn reselection_only_releases_the_browser_attachment_owned_by_related_mode() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let explicit = client.attach("BROWSER", true, None).await;
    client
        .event("Target.attachedToTarget", |event| {
            event["params"]["sessionId"] == explicit
        })
        .await;
    let selection = json!({"targetId":"BROWSER","waitForDebuggerOnStart":true,"filter":[{}]});
    client
        .result("Target.autoAttachRelated", selection.clone(), None)
        .await;
    let previous = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["targetInfo"]["targetId"] == "BROWSER"
        })
        .await;
    let previous = previous["params"]["sessionId"].as_str().unwrap();
    client
        .result(
            "Target.detachFromTarget",
            json!({"sessionId":previous}),
            None,
        )
        .await;
    client
        .event("Target.detachedFromTarget", |event| {
            event["params"]["sessionId"] == previous
        })
        .await;
    client
        .result("Target.autoAttachRelated", selection, None)
        .await;
    let owned = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["targetInfo"]["targetId"] == "BROWSER"
        })
        .await;
    let owned = owned["params"]["sessionId"].as_str().unwrap();
    assert_ne!(previous, owned);
    client
        .result(
            "Target.setAutoAttach",
            json!({"autoAttach":false,"waitForDebuggerOnStart":false}),
            None,
        )
        .await;
    assert_eq!(
        client
            .result("Runtime.enable", json!({}), Some(&explicit))
            .await,
        json!({})
    );
    assert_eq!(
        client
            .request("Runtime.enable", json!({}), Some(owned))
            .await["error"]["code"],
        -32000
    );
    harness.finish().await;
}

#[tokio::test]
async fn child_events_immediately_following_attached_to_target_are_preserved_in_order() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    harness
        .provider
        .edit(|browser| {
            browser.emit_after_attach = Some((
                "Runtime.executionContextCreated".into(),
                json!({"context": {"id": 1}}),
            ));
        })
        .await;
    let session = client.attach("A", true, None).await;
    let attached = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["sessionId"] == session
        })
        .await;
    assert_eq!(attached["params"]["targetInfo"]["targetId"], "A");
    let context = client
        .event("Runtime.executionContextCreated", |event| {
            event["sessionId"] == session
        })
        .await;
    assert_eq!(context["params"]["context"]["id"], 1);
    harness.finish().await;
}

#[tokio::test]
async fn target_moving_out_during_attach_detaches_once_and_keeps_peer_alive() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    client
        .result("Target.createTarget", json!({"url": "about:blank"}), None)
        .await;
    let mut held = harness
        .provider
        .hold("Target.attachToTarget", Some("A"))
        .await;
    let attach = client
        .send(
            "Target.attachToTarget",
            json!({"targetId": "A", "flatten": true}),
            None,
        )
        .await;
    held.observed().await;
    harness
        .provider
        .edit(|browser| browser.move_page("A", 1))
        .await;
    let start = harness.provider.calls().await.len();
    held.resume(&harness.provider).await;
    let reply = client.reply(attach).await;
    assert_eq!(reply["error"]["code"], -32000);
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    let detaches: Vec<_> = harness
        .provider
        .calls()
        .await
        .into_iter()
        .skip(start)
        .filter(|call| call.method == "Target.detachFromTarget")
        .collect();
    assert_eq!(detaches.len(), 1, "{detaches:?}");
    harness.finish().await;
}

#[tokio::test]
async fn departed_related_selector_is_pruned_and_does_not_resurrect_on_reentry() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    client
        .result("Target.setDiscoverTargets", json!({"discover": true}), None)
        .await;
    harness
        .provider
        .edit(|browser| browser.move_page("B", 0))
        .await;
    client
        .event("Target.targetCreated", |event| {
            event["params"]["targetInfo"]["targetId"] == "B"
        })
        .await;
    client
        .result(
            "Target.autoAttachRelated",
            json!({
                "targetId": "B",
                "waitForDebuggerOnStart": true,
                "filter": [{"type": "page"}]
            }),
            None,
        )
        .await;
    harness
        .provider
        .edit(|browser| browser.move_page("B", 1))
        .await;
    client
        .event("Target.targetDestroyed", |event| {
            event["params"]["targetId"] == "B"
        })
        .await;
    // Sync through a root command so reconcile has pruned the departed selector.
    client.result("Runtime.enable", json!({}), None).await;
    let start = harness.provider.calls().await.len();
    harness
        .provider
        .edit(|browser| browser.move_page("B", 0))
        .await;
    client
        .event("Target.targetCreated", |event| {
            event["params"]["targetInfo"]["targetId"] == "B"
        })
        .await;
    client.result("Runtime.enable", json!({}), None).await;
    assert!(
        !harness
            .provider
            .calls()
            .await
            .into_iter()
            .skip(start)
            .any(|call| call.method == "Target.autoAttachRelated" && call.params["targetId"] == "B")
    );
    harness.finish().await;
}

#[tokio::test]
async fn session_events_stay_in_order_across_slow_to_fast_transition() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let session = client.attach("A", true, None).await;
    client
        .result("Target.setDiscoverTargets", json!({"discover": true}), None)
        .await;
    client
        .event("Target.targetCreated", |event| {
            event["params"]["targetInfo"]["targetId"] == "A"
        })
        .await;

    // Hold A's re-admission while moving B so A temporarily leaves admitted, and hold C's lookup
    // so Target.targetCreated(C) pauses the peer's ordered event queue.
    let mut probe_a = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("A"))
        .await;
    let mut probe_c = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("C"))
        .await;
    harness
        .provider
        .edit(|browser| browser.move_page("B", 0))
        .await;
    probe_a.observed().await;
    harness
        .provider
        .edit(|browser| browser.put("C", "page", "https://c.example", 0, 99, None))
        .await;
    probe_c.observed().await;

    // Emit seq=1 while A is not yet re-admitted so router queues it behind Target.targetCreated(C).
    harness
        .provider
        .edit({
            let session = session.clone();
            move |browser| browser.emit_session(&session, "Fixture.seq", json!({"seq": 1}))
        })
        .await;
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    // Resume A and confirm A is live again via an unordered session command while ordered is still paused on probe_c.
    probe_a.resume(&harness.provider).await;
    assert_eq!(
        client
            .result("Runtime.enable", json!({}), Some(&session))
            .await,
        json!({})
    );
    // Emit seq=2 once A is live again; it must queue behind seq=1 and not overtake it on the fast path.
    harness
        .provider
        .edit({
            let session = session.clone();
            move |browser| browser.emit_session(&session, "Fixture.seq", json!({"seq": 2}))
        })
        .await;
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    assert!(
        !client
            .pending()
            .iter()
            .any(|event| event["method"] == "Fixture.seq"),
        "seq=2 overtook queued seq=1 while ordered was paused: {:?}",
        client.pending()
    );

    probe_c.resume(&harness.provider).await;
    let first = client
        .event("Fixture.seq", |event| event["sessionId"] == session)
        .await;
    let second = client
        .event("Fixture.seq", |event| event["sessionId"] == session)
        .await;
    assert_eq!(first["params"]["seq"], 1);
    assert_eq!(second["params"]["seq"], 2);
    harness.finish().await;
}

#[tokio::test]
async fn legacy_send_message_to_target_by_target_id_survives_unrelated_tab_move() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let session = client.attach("A", false, None).await;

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
        .send(
            "Target.sendMessageToTarget",
            json!({
                "targetId": "A",
                "message": json!({"id": 77, "method": "Runtime.enable", "params": {}}).to_string()
            }),
            None,
        )
        .await;
    probe_a.resume(&harness.provider).await;
    assert_eq!(client.reply(req).await["result"], json!({}));
    let wrapped = client
        .event("Target.receivedMessageFromTarget", |event| {
            event["params"]["sessionId"] == session
        })
        .await;
    let inner: Value =
        serde_json::from_str(wrapped["params"]["message"].as_str().unwrap()).unwrap();
    assert_eq!(inner["id"], 77);
    assert_eq!(inner["result"], json!({}));
    harness.finish().await;
}

#[tokio::test]
async fn auto_attach_related_delivers_attached_events_before_reply() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    client
        .result("Target.setDiscoverTargets", json!({"discover": true}), None)
        .await;
    client
        .event("Target.targetCreated", |event| {
            event["params"]["targetInfo"]["targetId"] == "A"
        })
        .await;

    let mut probe_c = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("C"))
        .await;
    harness
        .provider
        .edit(|browser| browser.put("C", "page", "https://c.example", 0, 99, None))
        .await;
    probe_c.observed().await;

    let mut related = harness
        .provider
        .hold("Target.autoAttachRelated", Some("A"))
        .await;
    let req = client
        .send(
            "Target.autoAttachRelated",
            json!({
                "targetId": "A",
                "waitForDebuggerOnStart": false,
                "filter": [{"type": "iframe"}]
            }),
            None,
        )
        .await;
    related.observed().await;
    related.resume(&harness.provider).await;
    // Sync through the upstream socket so Driver has processed attachedToTarget and the
    // Target.autoAttachRelated reply while ordered is still paused on probe_c.
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    assert!(
        !client.pending().iter().any(|message| message["id"] == req),
        "Target.autoAttachRelated reply arrived before ordered events drained"
    );
    probe_c.resume(&harness.provider).await;

    // Drain until we see the reply and confirm attachedToTarget arrived strictly before it.
    let reply = client.reply(req).await;
    assert_eq!(reply["result"], json!({}));
    assert!(
        client.pending().iter().any(|event| {
            event["method"] == "Target.attachedToTarget"
                && event["params"]["targetInfo"]["targetId"] == "IFRAME-A"
        }),
        "expected Target.attachedToTarget(IFRAME-A) before Target.autoAttachRelated reply, pending: {:?}",
        client.pending()
    );
    harness.finish().await;
}

#[tokio::test]
async fn detach_from_target_without_detached_event_retires_browser_session_and_keeps_reconcile_alive()
 {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let browser = browser_session(&mut client).await;
    client
        .result(
            "Target.setAutoAttach",
            json!({
                "autoAttach": true,
                "waitForDebuggerOnStart": false,
                "flatten": true
            }),
            Some(&browser),
        )
        .await;

    // Simulate real Chromium Target.detachFromTarget on a Target.attachToBrowserTarget session:
    // the provider detaches the session and replies {} without emitting Target.detachedFromTarget.
    let mut detach = harness.provider.hold("Target.detachFromTarget", None).await;
    let req = client
        .send(
            "Target.detachFromTarget",
            json!({"sessionId": browser}),
            None,
        )
        .await;
    detach.observed().await;
    harness
        .provider
        .edit({
            let browser = browser.clone();
            move |provider| provider.forget_session_silently(&browser)
        })
        .await;
    detach.receipt(&harness.provider, json!({})).await;
    assert_eq!(client.reply(req).await["result"], json!({}));

    // Trigger reconcile across policy and tab changes; the retired browser session must not be
    // reconciled upstream or crash the peer.
    let start = harness.provider.calls().await.len();
    harness.proxy.notify_policy_changed();
    harness
        .provider
        .edit(|provider| provider.move_page("B", 0))
        .await;
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    let reply = client
        .request("Runtime.enable", json!({}), Some(&browser))
        .await;
    assert_eq!(reply["error"]["code"], -32000);
    assert!(
        !harness
            .provider
            .calls()
            .await
            .into_iter()
            .skip(start)
            .any(|call| call.session.as_deref() == Some(browser.as_str()))
    );
    harness.finish().await;
}

#[tokio::test]
async fn late_child_attach_on_retired_parent_channel_keeps_peer_alive() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let page = client.attach("A", true, None).await;
    client
        .result("Target.setDiscoverTargets", json!({"discover": true}), None)
        .await;
    client
        .event("Target.targetCreated", |event| {
            event["params"]["targetInfo"]["targetId"] == "A"
        })
        .await;

    let mut probe_c = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("C"))
        .await;
    harness
        .provider
        .edit(|browser| browser.put("C", "page", "https://c.example", 0, 99, None))
        .await;
    probe_c.observed().await;

    // Queue a late waitingForDebugger child attachment on `page` behind paused Target.targetCreated(C).
    harness
        .provider
        .edit({
            let page = page.clone();
            move |browser| {
                browser.emit_session(
                    &page,
                    "Target.attachedToTarget",
                    json!({
                        "sessionId": "late-frame-session",
                        "waitingForDebugger": true,
                        "targetInfo": {
                            "targetId": "IFRAME-A",
                            "type": "iframe",
                            "title": "IFRAME-A",
                            "url": "https://frame.example",
                            "attached": true,
                            "parentId": "A",
                            "browserContextId": "default"
                        }
                    }),
                );
            }
        })
        .await;
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );

    // Move page A out and detach its native session while ordered is still paused on probe_c.
    harness
        .provider
        .edit({
            let page = page.clone();
            move |browser| {
                browser.move_page("A", 1);
                browser.detach(&page);
            }
        })
        .await;
    probe_c.resume(&harness.provider).await;

    // Wait for the detachedFromTarget on `page`, then verify the peer stayed alive and did not
    // forward the late child attachment.
    client
        .event("Target.detachedFromTarget", |event| {
            event["params"]["sessionId"] == page
        })
        .await;
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    assert!(!client.pending().iter().any(|event| {
        event["method"] == "Target.attachedToTarget"
            && event["params"]["sessionId"] == "late-frame-session"
    }));
    harness.finish().await;
}

#[tokio::test]
async fn attach_reply_and_immediate_detach_preserve_wire_order_and_never_resurrect_session() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let mut attach = harness
        .provider
        .hold("Target.attachToTarget", Some("A"))
        .await;
    let req = client
        .send(
            "Target.attachToTarget",
            json!({"targetId": "A", "flatten": true}),
            None,
        )
        .await;
    let call = attach.observed().await;
    // Emit Target.attachedToTarget, reply to Target.attachToTarget, and immediately emit
    // Target.detachedFromTarget in one upstream burst.
    let session = harness
        .provider
        .edit(move |browser| browser.attach_target("A", call.session))
        .await;
    attach
        .receipt(&harness.provider, json!({"sessionId": session.clone()}))
        .await;
    harness
        .provider
        .edit({
            let session = session.clone();
            move |browser| browser.detach(&session)
        })
        .await;

    let reply = client.reply(req).await;
    assert_eq!(reply["result"]["sessionId"], session);
    // attachedToTarget must have preceded the reply, while detachedFromTarget must arrive AFTER it.
    assert!(
        client.pending().iter().any(|event| {
            event["method"] == "Target.attachedToTarget" && event["params"]["sessionId"] == session
        }),
        "expected Target.attachedToTarget before reply: {:?}",
        client.pending()
    );
    assert!(
        !client.pending().iter().any(|event| {
            event["method"] == "Target.detachedFromTarget"
                && event["params"]["sessionId"] == session
        }),
        "Target.detachedFromTarget overtook Target.attachToTarget reply: {:?}",
        client.pending()
    );
    client
        .event("Target.detachedFromTarget", |event| {
            event["params"]["sessionId"] == session
        })
        .await;
    // Verify the session is genuinely retired and not resurrected by adapt_reply.
    let after = client
        .request("Runtime.enable", json!({}), Some(&session))
        .await;
    assert_eq!(after["error"]["code"], -32000);
    harness.finish().await;
}

#[tokio::test]
async fn auto_attach_browser_immediate_detach_does_not_resurrect_or_leak_direct_session() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let mut attach = harness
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
            None,
        )
        .await;
    let call = attach.observed().await;
    let session = harness
        .provider
        .edit(move |browser| browser.attach_target("BROWSER", call.session))
        .await;
    attach
        .receipt(&harness.provider, json!({"sessionId": session.clone()}))
        .await;
    harness
        .provider
        .edit({
            let session = session.clone();
            move |browser| browser.detach(&session)
        })
        .await;

    let reply = client.reply(req).await;
    assert_eq!(reply["result"], json!({}));
    client
        .event("Target.detachedFromTarget", |event| {
            event["params"]["sessionId"] == session
        })
        .await;
    let after = client
        .request("Runtime.enable", json!({}), Some(&session))
        .await;
    assert_eq!(after["error"]["code"], -32000);
    assert_eq!(
        client
            .result(
                "Target.setAutoAttach",
                json!({"autoAttach": false, "waitForDebuggerOnStart": false, "flatten": true}),
                None,
            )
            .await,
        json!({})
    );
    harness.finish().await;
}

#[tokio::test]
async fn disable_attachment_tolerates_concurrent_detach_of_browser_session() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    assert_eq!(
        client
            .result(
                "Target.autoAttachRelated",
                json!({
                    "targetId": "BROWSER",
                    "waitForDebuggerOnStart": false,
                    "filter": [{"type": "browser"}]
                }),
                None,
            )
            .await,
        json!({})
    );
    let attached = client
        .event("Target.attachedToTarget", |event| {
            event["params"]["targetInfo"]["type"] == "browser"
        })
        .await;
    let session = attached["params"]["sessionId"].as_str().unwrap().to_owned();

    let mut client_detach = harness
        .provider
        .hold("Target.detachFromTarget", Some(&session))
        .await;
    let detach_req = client
        .send(
            "Target.detachFromTarget",
            json!({"sessionId": session}),
            None,
        )
        .await;
    client_detach.observed().await;

    let mut disable_detach = harness
        .provider
        .hold("Target.detachFromTarget", Some(&session))
        .await;
    let disable_req = client
        .send(
            "Target.setAutoAttach",
            json!({"autoAttach": false, "waitForDebuggerOnStart": false, "flatten": true}),
            None,
        )
        .await;
    disable_detach.observed().await;

    client_detach.resume(&harness.provider).await;
    disable_detach.resume(&harness.provider).await;

    assert_eq!(client.reply(detach_req).await["result"], json!({}));
    assert_eq!(client.reply(disable_req).await["result"], json!({}));
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    harness.finish().await;
}

#[tokio::test]
async fn attach_to_browser_target_on_scope_retired_channel_detaches_native_session() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    let page_session = client
        .result(
            "Target.attachToTarget",
            json!({"targetId": "A", "flatten": true}),
            None,
        )
        .await["sessionId"]
        .as_str()
        .unwrap()
        .to_owned();

    let mut attach_browser = harness
        .provider
        .hold("Target.attachToBrowserTarget", Some("A"))
        .await;
    let req = client
        .send(
            "Target.attachToBrowserTarget",
            json!({}),
            Some(&page_session),
        )
        .await;
    attach_browser.observed().await;

    let mut retire_detach = harness
        .provider
        .hold("Target.detachFromTarget", Some(&page_session))
        .await;
    harness
        .provider
        .edit(|browser| browser.move_page("A", 1))
        .await;
    retire_detach.observed().await;

    attach_browser.resume(&harness.provider).await;
    let reply = client.reply(req).await;
    assert_eq!(reply["error"]["code"], -32000);

    let leaked = harness
        .provider
        .edit({
            let page_session = page_session.clone();
            move |browser| browser.child_sessions(&page_session)
        })
        .await;
    assert!(
        leaked.is_empty(),
        "expected retired-channel browser attachment to be detached, leaked: {leaked:?}"
    );

    retire_detach.resume(&harness.provider).await;
    harness.finish().await;
}

#[tokio::test]
async fn stale_get_targets_reply_does_not_resurrect_destroyed_worker_in_scope() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;
    harness
        .provider
        .edit(|browser| {
            browser.put(
                "SW-TEMP",
                "service_worker",
                "https://example.test/temp-sw.js",
                -1,
                -1,
                None,
            );
        })
        .await;
    assert_eq!(
        client
            .result(
                "Target.autoAttachRelated",
                json!({
                    "targetId": "BROWSER",
                    "waitForDebuggerOnStart": false,
                    "filter": [{"type": "service_worker"}]
                }),
                None,
            )
            .await,
        json!({})
    );

    let mut get_targets = harness.provider.hold("Target.getTargets", None).await;
    let req = client.send("Target.getTargets", json!({}), None).await;
    get_targets.observed().await;

    // Destroy SW-TEMP on root discovery before the stale Target.getTargets reply settles.
    harness
        .provider
        .edit(|browser| browser.remove("SW-TEMP"))
        .await;
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    get_targets
        .receipt(
            &harness.provider,
            json!({
                "targetInfos": [{
                    "targetId": "SW-TEMP",
                    "type": "service_worker",
                    "url": "https://example.test/temp-sw.js",
                    "title": "fixture title",
                    "browserContextId": "ctx-0"
                }]
            }),
        )
        .await;

    let reply = client.reply(req).await;
    assert_eq!(reply["result"]["targetInfos"], json!([]));

    // Trigger reconcile_attachment; a resurrected dead worker would fail autoAttachRelated
    // and close this peer connection.
    harness
        .provider
        .edit(|browser| browser.put("C", "page", "https://example.test/c", 0, 3, None))
        .await;
    let fresh = client.result("Target.getTargets", json!({}), None).await;
    assert!(
        !fresh["targetInfos"]
            .as_array()
            .unwrap()
            .iter()
            .any(|info| info["targetId"] == "SW-TEMP")
    );
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    harness.finish().await;
}

#[tokio::test]
async fn transient_destroyed_attachment_with_waiting_debugger_keeps_peer_alive() {
    let harness = Harness::new().await;
    let mut client = harness.client().await;

    let mut lookup = harness
        .provider
        .hold("Browser.getWindowForTarget", Some("TEMP"))
        .await;
    harness
        .provider
        .edit(|browser| {
            browser.put("TEMP", "page", "https://example.test/temp", 0, 99, None);
        })
        .await;
    lookup.observed().await;
    harness
        .provider
        .edit(|browser| {
            let root = browser.roots()[0].clone();
            browser.emit_session(
                &root,
                "Target.attachedToTarget",
                json!({
                    "sessionId": "ephemeral-session",
                    "targetInfo": {
                        "targetId": "TEMP",
                        "type": "page",
                        "url": "https://example.test/temp",
                        "title": "fixture title",
                        "browserContextId": "ctx-0"
                    },
                    "waitingForDebugger": true
                }),
            );
            browser.emit_session(
                &root,
                "Target.detachedFromTarget",
                json!({"sessionId": "ephemeral-session", "targetId": "TEMP"}),
            );
            browser.remove("TEMP");
        })
        .await;
    lookup.resume(&harness.provider).await;

    // Peer must stay healthy instead of disconnecting when cleanup resume/detach
    // observes that the transient target's session was already natively detached.
    assert_eq!(
        client.result("Runtime.enable", json!({}), None).await,
        json!({})
    );
    assert!(
        !client
            .pending()
            .iter()
            .any(|event| event["params"]["sessionId"] == "ephemeral-session")
    );
    harness.finish().await;
}
