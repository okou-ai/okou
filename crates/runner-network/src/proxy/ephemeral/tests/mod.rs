use std::os::unix::fs::PermissionsExt;
use std::process::Stdio;
use std::time::Duration;

use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};

use super::*;

fn deadline() -> Instant {
    Instant::now() + Duration::from_secs(5)
}

#[tokio::test]
async fn round_trip_preserves_observations_and_launch_ownership() {
    let directory = tempfile::Builder::new()
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir()
        .unwrap();
    let addon = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../runner/mitm-addon");
    let mut process = tokio::process::Command::new(addon.join(".venv/bin/python"))
        .args(["-u", "-c"])
        .arg(
            r#"
import sys
from pathlib import Path
from ephemeral_registry import EphemeralRegistry
from runner_control import ControlServer
registry = EphemeralRegistry()
server = ControlServer(Path(sys.argv[1]), 'generation-1', ephemeral_owner=registry)
server.start()
try:
    print('ready')
    assert sys.stdin.readline() == 'observe\n'
    entry = registry.lookup('10.200.0.1')
    assert entry is not None
    assert registry.admit(entry, 'api.example.com', 'GET', '/v1/usage') == (True, 0)
    registry.finish(entry.client_ip, entry.registration, 0, 429, retry_after_seconds=45)
    assert registry.admit(entry, 'api.example.com', 'GET', '/v1/usage') == (True, 1)
    registry.finish(
        entry.client_ip,
        entry.registration,
        1,
        200,
        subscription_usage_body={
            'planType': 'pro',
            'primaryWindow': {
                'usedPercent': 25.5,
                'limitWindowSeconds': 18000,
                'resetAtEpochSeconds': 1900000000,
                'resetAfterSeconds': 3600,
            },
            'credits': {'unlimited': False, 'balance': 12.5},
            'resetCreditsAvailableCount': 2,
        },
    )
    assert registry.admit(entry, 'api.example.com', 'GET', '/v1/exact') == (True, 2)
    registry.finish(
        entry.client_ip,
        entry.registration,
        2,
        200,
        reset_credit_details={'nextExpiresAt': '2030-06-01T13:00:00Z'},
    )
    assert registry.admit(entry, 'api.example.com', 'GET', '/v1/usage') == (True, 3)
    registry.deny(entry)
    print('observed')
    assert sys.stdin.readline() == 'stop\n'
finally:
    server.stop()
"#,
        )
        .arg(directory.path())
        .env("PYTHONPATH", addon.join("src"))
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .expect("run uv sync --locked in crates/runner/mitm-addon");
    let mut stdin = process.stdin.take().unwrap();
    let mut lines = BufReader::new(process.stdout.take().unwrap()).lines();
    assert_eq!(
        tokio::time::timeout_at(deadline(), lines.next_line())
            .await
            .unwrap()
            .unwrap()
            .as_deref(),
        Some("ready")
    );
    let control = ControlHandle::default();
    control.set_target(Some(ControlTarget {
        directory: directory.path().to_owned(),
        generation: "generation-1".into(),
    }));
    let owner = MitmEphemeralControl::capture(&control).unwrap();
    let task_id = Uuid::new_v4();
    let client_ip = Ipv4Addr::new(10, 200, 0, 1);
    let rules = [EphemeralEgressRule {
        scheme: EphemeralEgressScheme::Https,
        host: "api.example.com".into(),
        port: None,
        methods: vec!["GET".into()],
        path_prefixes: vec!["/v1/usage".into()],
        exact_paths: vec!["/v1/exact".into()],
        inject_headers: BTreeMap::from([(
            "Authorization".into(),
            Zeroizing::new("Bearer fixture".into()),
        )]),
        strip_headers: vec!["x-old-token".into()],
    }];
    owner
        .register(task_id, client_ip, 60_000, &rules, deadline())
        .await
        .unwrap();
    assert!(
        owner
            .unregister(Uuid::new_v4(), client_ip, deadline())
            .await
            .is_err()
    );
    stdin.write_all(b"observe\n").await.unwrap();
    assert_eq!(
        tokio::time::timeout_at(deadline(), lines.next_line())
            .await
            .unwrap()
            .unwrap()
            .as_deref(),
        Some("observed")
    );
    let summary = owner
        .unregister(task_id, client_ip, deadline())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(
        summary,
        EphemeralEgressSummary {
            requests: vec![
                EphemeralEgressObservation {
                    host: "api.example.com".into(),
                    method: "GET".into(),
                    path: "/v1/usage".into(),
                    status: Some(429),
                    retry_after_seconds: Some(45),
                    subscription_usage_body: None,
                    reset_credit_details: None,
                },
                EphemeralEgressObservation {
                    host: "api.example.com".into(),
                    method: "GET".into(),
                    path: "/v1/usage".into(),
                    status: Some(200),
                    retry_after_seconds: None,
                    subscription_usage_body: Some(ObservedSubscriptionUsageBody {
                        plan_type: Some("pro".into()),
                        primary_window: Some(
                            runner_types::subscription_usage::ObservedSubscriptionUsageWindow {
                                used_percent: Some(25.5),
                                limit_window_seconds: Some(18_000),
                                reset_at_epoch_seconds: Some(1_900_000_000),
                                reset_after_seconds: Some(3_600),
                            },
                        ),
                        secondary_window: None,
                        credits: Some(
                            runner_types::subscription_usage::ObservedSubscriptionUsageCredits {
                                unlimited: false,
                                balance: Some(12.5),
                            },
                        ),
                        reset_credits_available_count: Some(2),
                    }),
                    reset_credit_details: None,
                },
                EphemeralEgressObservation {
                    host: "api.example.com".into(),
                    method: "GET".into(),
                    path: "/v1/exact".into(),
                    status: Some(200),
                    retry_after_seconds: None,
                    subscription_usage_body: None,
                    reset_credit_details: Some(ObservedResetCreditDetails {
                        next_expires_at: Some("2030-06-01T13:00:00Z".into()),
                    }),
                },
                EphemeralEgressObservation {
                    host: "api.example.com".into(),
                    method: "GET".into(),
                    path: "/v1/usage".into(),
                    status: None,
                    retry_after_seconds: None,
                    subscription_usage_body: None,
                    reset_credit_details: None,
                },
            ],
            requests_truncated: false,
            denied_count: 1,
        }
    );
    assert_eq!(
        owner
            .unregister(task_id, client_ip, deadline())
            .await
            .unwrap(),
        None
    );
    control.set_target(None);
    assert_eq!(
        owner
            .unregister(task_id, client_ip, deadline())
            .await
            .unwrap_err()
            .kind(),
        io::ErrorKind::NotConnected
    );
    stdin.write_all(b"stop\n").await.unwrap();
    assert!(
        tokio::time::timeout_at(deadline(), process.wait())
            .await
            .unwrap()
            .unwrap()
            .success()
    );
}
