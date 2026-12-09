use api_contracts::{
    Method,
    generated::{routes, types::runners::browser::ConnectionResponse},
};
use serde_json::{Value, json};

fn browser_connection() -> Value {
    json!({
        "browser": {
            "threadId": "00000000-0000-4000-8000-000000000001",
            "name": "Browser",
            "status": "active",
            "viewerUrl": "https://app.example.test/browsers/00000000-0000-4000-8000-000000000001",
            "liveUrl": null,
            "screenshotUrl": null,
            "timeoutMinutes": 240,
            "idleExpiresAt": "2026-12-09T09:10:00Z",
            "suspendedAt": null,
            "suspensionReason": null,
            "createdAt": "2026-12-09T09:00:00Z",
            "updatedAt": "2026-12-09T09:00:00Z",
            "window": {
                "instanceId": "00000000-0000-4000-8000-000000000002",
                "primaryWindowId": 17
            }
        },
        "cdpUrl": "wss://cdp.example.test/fixture",
        "extension": {
            "id": "00000000-0000-4000-8000-000000000003",
            "runtimeId": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "version": "1.0.0"
        }
    })
}

#[test]
fn runner_browser_connection_deserializes_the_window_and_bounded_credential() {
    let mut body = browser_connection();
    let url_prefix = "wss://cdp.example.test/";
    let max_url = format!("{url_prefix}{}", "x".repeat(8192 - url_prefix.len()));
    body["cdpUrl"] = json!(max_url);

    let connection: ConnectionResponse = serde_json::from_str(&body.to_string()).unwrap();
    assert_eq!(connection.browser.window.primary_window_id, 17);
    assert_eq!(connection.cdp_url.expose(), max_url);
    assert!(connection.browser.live_url.is_none());

    body["cdpUrl"] = json!(format!("{max_url}é"));
    assert!(serde_json::from_str::<ConnectionResponse>(&body.to_string()).is_err());
}

#[test]
fn runner_browser_connection_rejects_unknown_fields() {
    let mut body = browser_connection();
    body["viewer"] = json!("https://app.example.test/unexpected");
    assert!(serde_json::from_str::<ConnectionResponse>(&body.to_string()).is_err());
}

#[test]
fn runner_browser_routes_build_post_urls_for_the_run() {
    use routes::runners::runs::by_run_id::browser::{create, restart, use_browser};

    let run_id = "00000000-0000-4000-8000-000000000001";
    for (action, resolved) in [
        ("use", use_browser::route(use_browser::Params { run_id })),
        ("create", create::route(create::Params { run_id })),
        ("restart", restart::route(restart::Params { run_id })),
    ] {
        assert_eq!(resolved.method, Method::Post);
        assert_eq!(
            resolved.url("https://api.example.test/"),
            format!("https://api.example.test/api/runners/runs/{run_id}/browser/{action}"),
        );
    }
}
