use super::*;

use crate::network_log_drain::{NetworkLogDrainCoordinator, NetworkLogDrainProducer};
use crate::network_log_manager::DnsReadinessCounts;
use runner_types::ids::RunId;
use tokio::io::AsyncWriteExt;

fn assert_query_event(entry: &DnsLogEntry<'_>, expected_query_type: &str) {
    assert_eq!(entry.event.name(), "query");
    match &entry.event {
        DnsEvent::Query { query_type } => assert_eq!(*query_type, expected_query_type),
        DnsEvent::Result { .. } => panic!("expected query event"),
    }
}

fn assert_result_event(entry: &DnsLogEntry<'_>, expected_kind: &str, expected_result: &str) {
    assert_eq!(entry.event.name(), expected_kind);
    match &entry.event {
        DnsEvent::Result { result, .. } => assert_eq!(result.as_ref(), expected_result),
        DnsEvent::Query { .. } => panic!("expected result event"),
    }
}

#[tokio::test]
async fn late_dns_reply_cannot_follow_a_reused_ip_into_a_debug_run() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("dns.jsonl");
    let manager = NetworkLogManager::new();
    let ip = "10.200.0.2";
    let ordinary = manager.register_source_ip(ip, Default::default()).await;
    handle_dns_line(
        &manager,
        &format!("41 {ip}/54321 query[A] private.test from {ip}"),
    )
    .await;
    let (producer, mut requests) = NetworkLogDrainProducer::channel("dns");
    let drain = NetworkLogDrainCoordinator::new(vec![producer]);
    tokio::join!(ordinary.close_for_upload(RunId::new_v4(), &drain), async {
        requests.recv().await.unwrap().ack();
    });

    let debug = manager.register_source_ip(ip, path.clone()).await;
    for line in [
        format!("42 {ip}/54321 query[A] debug.test from {ip}"),
        format!("41 {ip}/54321 reply private.test is 192.0.2.1"),
        format!("42 {ip}/54321 reply debug.test is 192.0.2.2"),
    ] {
        handle_dns_line(&manager, &line).await;
    }
    debug
        .close_for_upload(RunId::new_v4(), &NetworkLogDrainCoordinator::noop())
        .await;
    let log = std::fs::read_to_string(path).unwrap();
    let rows: Vec<serde_json::Value> = log
        .lines()
        .map(|line| serde_json::from_str(line).unwrap())
        .collect();
    assert_eq!(rows.len(), 2, "{log}");
    assert_eq!(rows[0]["dns_event"], "query");
    assert_eq!(rows[1]["dns_result"], "192.0.2.2");
}

#[tokio::test]
async fn readiness_observes_query_and_reply_without_a_detail_file() {
    let manager = NetworkLogManager::new();
    let ip = "10.200.0.2";
    let session = manager.register_source_ip(ip, Default::default()).await;
    session.begin_dns_readiness();
    for line in [
        format!("42 {ip}/54321 query[A] {DNS_READINESS_HOSTNAME} from {ip}"),
        format!("42 {ip}/54321 reply {DNS_READINESS_HOSTNAME} is 192.0.2.1"),
    ] {
        handle_dns_line(&manager, &line).await;
    }
    let observation = session
        .close_for_upload(RunId::new_v4(), &NetworkLogDrainCoordinator::noop())
        .await;
    assert_eq!(
        observation.dns_readiness,
        Some(DnsReadinessCounts {
            query_count: 1,
            result_count: 1,
        })
    );
    assert!(!observation.writer_failed());
}

#[tokio::test]
async fn readiness_counts_cover_one_attempt_through_the_drain_even_if_writes_fail() {
    let dir = tempfile::tempdir().unwrap();
    let manager = NetworkLogManager::new();
    let ip = "10.200.0.2";
    let query = format!("42 {ip}/54321 query[A] {DNS_READINESS_HOSTNAME} from {ip}");
    // A directory cannot receive JSONL appends.
    let session = manager.register_source_ip(ip, dir.path().into()).await;
    handle_dns_line(&manager, &query).await;
    session.begin_dns_readiness();
    handle_dns_line(&manager, &query).await;
    handle_dns_line(
        &manager,
        "43 10.200.0.2/123 query[A] other.test from 10.200.0.2",
    )
    .await;
    handle_dns_line(&manager, &query.replace(ip, "10.200.0.3")).await;
    let (producer, mut requests) = NetworkLogDrainProducer::channel("dns");
    let drain = NetworkLogDrainCoordinator::new(vec![producer]);
    let (observation, ()) =
        tokio::join!(session.close_for_upload(RunId::new_v4(), &drain), async {
            let request = requests.recv().await.unwrap();
            for kind in ["reply", "cached", "config"] {
                handle_dns_line(
                    &manager,
                    &format!("42 {ip}/54321 {kind} {DNS_READINESS_HOSTNAME} is 192.0.2.1"),
                )
                .await;
            }
            request.ack();
        });
    assert!(observation.writer_failed());
    assert_eq!(observation.dns_readiness_status(), "complete");
    assert_eq!(
        observation.dns_readiness,
        Some(DnsReadinessCounts {
            query_count: 1,
            result_count: 3
        })
    );

    let retry = manager.register_source_ip(ip, dir.path().into()).await;
    retry.begin_dns_readiness();
    let (observation, ()) = tokio::join!(retry.close_for_upload(RunId::new_v4(), &drain), async {
        requests.recv().await.unwrap().ack();
    });
    assert_eq!(observation.dns_readiness_status(), "complete");
    assert_eq!(
        observation.dns_readiness,
        Some(DnsReadinessCounts::default())
    );
}

#[tokio::test]
async fn readiness_keeps_partial_counts_and_rejects_stale_sessions() {
    let dir = tempfile::tempdir().unwrap();
    let manager = NetworkLogManager::new();
    let ip = "10.200.0.2";
    let path = dir.path().join("network.jsonl");
    let stale = manager.register_source_ip(ip, path.clone()).await;
    let current = manager.register_source_ip(ip, path).await;
    current.begin_dns_readiness();
    handle_dns_line(
        &manager,
        &format!("42 {ip}/54321 query[A] {DNS_READINESS_HOSTNAME} from {ip}"),
    )
    .await;
    stale.begin_dns_readiness();
    let (producer, mut requests) = NetworkLogDrainProducer::channel("dns");
    let drain = NetworkLogDrainCoordinator::new(vec![producer]);
    let observation = stale.close_for_upload(RunId::new_v4(), &drain).await;
    assert_eq!(observation.dns_readiness_status(), "unavailable");
    assert!(observation.dns_readiness.is_none());
    let (observation, ()) =
        tokio::join!(current.close_for_upload(RunId::new_v4(), &drain), async {
            drop(requests.recv().await.unwrap());
        });
    assert_eq!(observation.drain_status("dns"), "ack_dropped");
    assert_eq!(observation.dns_readiness_status(), "partial");
    assert_eq!(observation.dns_readiness.unwrap().query_count, 1);
}

#[test]
fn parse_extra_query_with_serial_and_requestor() {
    let line = "dnsmasq[1234]: 42 10.200.0.2/54321 query[A] api.github.com from 10.200.0.2";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.2");
    assert_eq!(entry.domain, "api.github.com");
    assert_query_event(&entry, "A");
    assert_eq!(entry.serial, 42);
}

#[test]
fn parse_extra_query_with_hash_port_requestor() {
    let line = "dnsmasq[1234]: 42 10.200.0.2#54321 query[A] api.github.com from 10.200.0.2";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.2");
    assert_eq!(entry.domain, "api.github.com");
    assert_eq!(entry.serial, 42);
}

#[test]
fn parse_extra_query_with_syslog_prefix() {
    let line = "Apr 28 12:00:00 runner dnsmasq[1234]: 314 10.200.0.9/41234 query[AAAA] google.com from 10.200.0.9";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.9");
    assert_eq!(entry.domain, "google.com");
    assert_query_event(&entry, "AAAA");
    assert_eq!(entry.serial, 314);
}

#[test]
fn parse_dns_line_skips_unrelated_prefix_tokens() {
    let line = "Apr 28 config runner reply dnsmasq[1234]: 314 10.200.0.9/41234 query[AAAA] google.com from 10.200.0.9";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.9");
    assert_eq!(entry.domain, "google.com");
    assert_query_event(&entry, "AAAA");
    assert_eq!(entry.serial, 314);
}

#[test]
fn parse_dns_line_continues_after_failed_lookahead_candidate() {
    let line = "dnsmasq[1234]: 1 10.200.0.2/54321 reply 314 10.200.0.9/41234 query[AAAA] google.com from 10.200.0.9";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.9");
    assert_eq!(entry.domain, "google.com");
    assert_query_event(&entry, "AAAA");
    assert_eq!(entry.serial, 314);
}

#[test]
fn parse_dns_line_continues_after_failed_query_lookahead_candidate() {
    let line = "dnsmasq[1234]: 1 10.200.0.2/54321 query[A] 314 10.200.0.9/41234 reply api.github.com is 140.82.121.4";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.9");
    assert_eq!(entry.domain, "api.github.com");
    assert_result_event(&entry, "reply", "140.82.121.4");
    assert_eq!(entry.serial, 314);
}

#[test]
fn parse_extra_reply_result() {
    let line = "dnsmasq[1234]: 42 10.200.0.2/54321 reply api.github.com is 140.82.121.4";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.2");
    assert_eq!(entry.domain, "api.github.com");
    assert_result_event(&entry, "reply", "140.82.121.4");
    assert_eq!(entry.serial, 42);
}

#[test]
fn parse_extra_cached_result() {
    let line = "dnsmasq[1234]: 42 10.200.0.2/54321 cached api.github.com is 140.82.121.4";
    let entry = parse_dns_line(line).unwrap();
    assert_result_event(&entry, "cached", "140.82.121.4");
}

#[test]
fn parse_extra_config_result() {
    let line =
        "dnsmasq[1234]: 42 10.200.0.2/54321 config metadata.google.internal is 169.254.169.254";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.domain, "metadata.google.internal");
    assert_result_event(&entry, "config", "169.254.169.254");
}

#[test]
fn parse_extra_negative_result() {
    let line = "dnsmasq[1234]: 42 10.200.0.2/54321 reply missing.example.com is NXDOMAIN";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.domain, "missing.example.com");
    assert_result_event(&entry, "reply", "NXDOMAIN");
}

#[test]
fn parse_extra_result_preserves_multi_token_result() {
    let line = "dnsmasq[1234]: 42 10.200.0.2/54321 reply example.com is <CNAME> target.example.com";
    let entry = parse_dns_line(line).unwrap();
    assert_result_event(&entry, "reply", "<CNAME> target.example.com");
}

#[test]
fn parse_extra_result_with_trailing_carriage_return() {
    let line = "dnsmasq[1234]: 42 10.200.0.2/54321 reply example.com is 1.2.3.4\r";
    let entry = parse_dns_line(line).unwrap();
    assert_result_event(&entry, "reply", "1.2.3.4");
}

#[test]
fn ignore_plain_log_queries_without_extra_metadata() {
    let line = "dnsmasq[1234]: query[A] example.com from 10.200.0.2";
    assert!(parse_dns_line(line).is_none());
}

#[test]
fn ignore_plain_reply_lines_without_extra_metadata() {
    let line = "dnsmasq[1234]: reply example.com is 93.184.216.34";
    assert!(parse_dns_line(line).is_none());
}

#[test]
fn ignore_forwarded_lines() {
    let extra = "dnsmasq[1234]: 42 10.200.0.2/54321 forwarded example.com to 8.8.8.8";
    assert!(parse_dns_line(extra).is_none());
}

#[test]
fn ignore_malformed() {
    assert!(parse_dns_line("").is_none());
    assert!(parse_dns_line("not a dns log").is_none());
    assert!(parse_dns_line("dnsmasq[1]: query[A]").is_none());
    assert!(parse_dns_line("dnsmasq[1]: 42 10.200.0.2/54321 query[A]").is_none());
    assert!(parse_dns_line("dnsmasq[1]: 42 10.200.0.2/54321 reply example.com").is_none());
    assert!(
        parse_dns_line("dnsmasq[1]: abc 10.200.0.2/54321 reply example.com is 1.2.3.4").is_none()
    );
}

#[test]
fn parse_extra_domain_containing_from() {
    let line = "dnsmasq[1234]: 42 10.200.0.2/54321 query[A] from.example.com from 10.200.0.2";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.domain, "from.example.com");
    assert_eq!(entry.source_ip, "10.200.0.2");
}

#[test]
fn ignore_ipv6_source() {
    // VMs use IPv4 only; IPv6 sources should be ignored.
    let extra = "dnsmasq[1234]: 42 ::1/54321 reply example.com is 93.184.216.34";
    assert!(parse_dns_line(extra).is_none());
}

#[test]
fn network_log_row_serializes_provided_timestamp() {
    // Locks the contract that row construction must use the provided
    // timestamp rather than calling `Utc::now()` internally.
    let entry = DnsLogEntry {
        source_ip: "10.200.0.2",
        domain: "example.com",
        serial: 42,
        event: DnsEvent::Query { query_type: "A" },
    };
    let ts = DateTime::parse_from_rfc3339("2024-01-15T10:30:45.123Z")
        .unwrap()
        .with_timezone(&Utc);
    let parsed = network_log_row(&entry, ts);
    assert_eq!(parsed["timestamp"], "2024-01-15T10:30:45.123Z");
}

#[test]
fn network_log_row_serializes_query_fields() {
    let entry = DnsLogEntry {
        source_ip: "10.200.0.2",
        domain: "example.com",
        serial: 42,
        event: DnsEvent::Query { query_type: "AAAA" },
    };

    let parsed = network_log_row(&entry, Utc::now());

    assert_eq!(parsed["type"], "dns");
    assert_eq!(parsed["host"], "example.com");
    assert_eq!(parsed["port"], 53);
    assert_eq!(parsed["dns_event"], "query");
    assert_eq!(parsed["dns_query_type"], "AAAA");
    assert_eq!(parsed["dns_serial"], "42");
    assert_eq!(parsed.get("dns_result"), None);
}

#[tokio::test]
async fn debug_source_keeps_interleaved_queries_and_multiple_answers() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("dns.jsonl");
    let manager = NetworkLogManager::new();
    let ip = "10.0.0.1";
    let _session = manager.register_source_ip(ip, path.clone()).await;
    for line in [
        format!("42 {ip}/54321 query[A] a.test from {ip}"),
        format!("43 {ip}/54322 query[A] b.test from {ip}"),
        format!("43 {ip}/54322 cached b.test is 192.0.2.3"),
        format!("42 {ip}/54321 reply a.test is <CNAME> alias.test"),
        format!("42 {ip}/54321 reply alias.test is 192.0.2.1"),
        format!("42 {ip}/54321 reply alias.test is 192.0.2.2"),
    ] {
        handle_dns_line(&manager, &line).await;
    }
    manager.flush_path(&path).await;
    let content = std::fs::read_to_string(path).unwrap();
    let rows: Vec<serde_json::Value> = content
        .lines()
        .map(|line| serde_json::from_str(line).unwrap())
        .collect();
    assert_eq!(rows.len(), 6);
    assert_eq!(rows[0]["host"], "a.test");
    assert_eq!(rows[1]["host"], "b.test");
    assert_eq!(rows[2]["dns_event"], "cached");
    assert_eq!(rows[2]["dns_serial"], "43");
    assert_eq!(rows[2]["dns_result"], "192.0.2.3");
    assert_eq!(rows[3]["dns_result"], "<CNAME> alias.test");
    for (row, result) in rows[4..].iter().zip(["192.0.2.1", "192.0.2.2"]) {
        assert_eq!(row["type"], "dns");
        assert_eq!(row["host"], "alias.test");
        assert_eq!(row["port"], 53);
        assert_eq!(row["dns_event"], "reply");
        assert_eq!(row["dns_serial"], "42");
        assert_eq!(row["dns_result"], result);
        assert_eq!(row.get("dns_query_type"), None);
        assert!(row["timestamp"].is_string());
    }
}

#[tokio::test]
async fn debug_dns_results_require_a_query_in_the_recent_window() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("dns.jsonl");
    let manager = NetworkLogManager::new();
    let ip = "10.0.0.1";
    let _session = manager.register_source_ip(ip, path.clone()).await;
    for serial in 1..=257 {
        handle_dns_line(
            &manager,
            &format!("{serial} {ip}/54321 query[A] a.test from {ip}"),
        )
        .await;
    }
    for serial in [1, 2, 257] {
        handle_dns_line(
            &manager,
            &format!("{serial} {ip}/54321 reply a.test is 192.0.2.1"),
        )
        .await;
    }
    manager.flush_path(&path).await;
    let replies: Vec<_> = std::fs::read_to_string(path)
        .unwrap()
        .lines()
        .map(|line| serde_json::from_str::<serde_json::Value>(line).unwrap())
        .filter(|row| row["dns_event"] == "reply")
        .map(|mut row| row["dns_serial"].take())
        .collect();
    assert_eq!(replies, ["2", "257"]);
}

#[tokio::test]
async fn append_dns_entry_without_mapping_is_ignored() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("ignored.jsonl");
    let manager = NetworkLogManager::new();

    assert!(
        !append_dns_entry(
            &manager,
            &DnsLogEntry {
                source_ip: "10.0.0.1",
                domain: "ignored.test",
                serial: 42,
                event: DnsEvent::Query { query_type: "A" },
            },
            Utc::now(),
        )
        .await
    );
    manager.flush_path(&path).await;
    assert!(!path.exists());
}

#[tokio::test]
async fn dns_drain_after_cancellation_discards_unattributed_lines_and_restores_capture() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("dns.jsonl");
    let manager = NetworkLogManager::new();
    let ip = "10.0.0.1";
    let cancel = CancellationToken::new();
    let (producer, drain_rx) = NetworkLogDrainProducer::channel("dns");
    let drain = NetworkLogDrainCoordinator::new(vec![producer]);
    let (mut writer, reader) = tokio::io::duplex(1024);

    // Cancellation drops the session while its query is still in the pipe.
    let ordinary = manager.register_source_ip(ip, Default::default()).await;
    writer
        .write_all(b"dnsmasq[1234]: 41 10.0.0.1/54321 query[A] private.test from 10.0.0.1\n")
        .await
        .unwrap();
    drop(ordinary);
    let debug = manager.register_source_ip(ip, path.clone()).await;
    let mut task = tokio::spawn(tail_reader(
        tokio::io::BufReader::new(reader),
        manager.clone(),
        cancel.clone(),
        drain_rx,
    ));
    let closed = debug.close_for_upload(RunId::new_v4(), &drain).await;
    assert_eq!(closed.drain_status("dns"), "acknowledged");
    assert!(!path.exists());

    let next = manager.register_source_ip(ip, path.clone()).await;
    writer
        .write_all(b"dnsmasq[1234]: 42 10.0.0.1/54321 query[A] example.com from 10.0.0.1\n")
        .await
        .unwrap();

    let closed = next.close_for_upload(RunId::new_v4(), &drain).await;
    assert_eq!(closed.drain_status("dns"), "acknowledged");

    let content = std::fs::read_to_string(&path).unwrap();
    let parsed: serde_json::Value = serde_json::from_str(content.trim()).unwrap();
    assert_eq!(parsed["type"], "dns");
    assert_eq!(parsed["host"], "example.com");
    assert_eq!(parsed["dns_event"], "query");

    cancel.cancel();
    let exit = match tokio::time::timeout(std::time::Duration::from_secs(1), &mut task).await {
        Ok(result) => result.unwrap(),
        Err(_) => {
            task.abort();
            let _ = task.await;
            panic!("timed out waiting for DNS tail reader cancellation");
        }
    };
    assert!(matches!(exit, DrainableLineReaderExit::Cancelled));
    drop(writer);
}
