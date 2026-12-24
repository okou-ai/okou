use super::*;

use crate::network_log_drain::{
    NetworkLogDrainContext, NetworkLogDrainCoordinator, NetworkLogDrainProducer,
};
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
    assert_eq!(entry.serial, "42");
}

#[test]
fn parse_extra_query_with_hash_port_requestor() {
    let line = "dnsmasq[1234]: 42 10.200.0.2#54321 query[A] api.github.com from 10.200.0.2";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.2");
    assert_eq!(entry.domain, "api.github.com");
    assert_eq!(entry.serial, "42");
}

#[test]
fn parse_extra_query_with_syslog_prefix() {
    let line = "Apr 28 12:00:00 runner dnsmasq[1234]: 314 10.200.0.9/41234 query[AAAA] google.com from 10.200.0.9";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.9");
    assert_eq!(entry.domain, "google.com");
    assert_query_event(&entry, "AAAA");
    assert_eq!(entry.serial, "314");
}

#[test]
fn parse_dns_line_skips_unrelated_prefix_tokens() {
    let line = "Apr 28 config runner reply dnsmasq[1234]: 314 10.200.0.9/41234 query[AAAA] google.com from 10.200.0.9";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.9");
    assert_eq!(entry.domain, "google.com");
    assert_query_event(&entry, "AAAA");
    assert_eq!(entry.serial, "314");
}

#[test]
fn parse_dns_line_continues_after_failed_lookahead_candidate() {
    let line = "dnsmasq[1234]: 1 10.200.0.2/54321 reply 314 10.200.0.9/41234 query[AAAA] google.com from 10.200.0.9";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.9");
    assert_eq!(entry.domain, "google.com");
    assert_query_event(&entry, "AAAA");
    assert_eq!(entry.serial, "314");
}

#[test]
fn parse_dns_line_continues_after_failed_query_lookahead_candidate() {
    let line = "dnsmasq[1234]: 1 10.200.0.2/54321 query[A] 314 10.200.0.9/41234 reply api.github.com is 140.82.121.4";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.9");
    assert_eq!(entry.domain, "api.github.com");
    assert_result_event(&entry, "reply", "140.82.121.4");
    assert_eq!(entry.serial, "314");
}

#[test]
fn parse_extra_reply_result() {
    let line = "dnsmasq[1234]: 42 10.200.0.2/54321 reply api.github.com is 140.82.121.4";
    let entry = parse_dns_line(line).unwrap();
    assert_eq!(entry.source_ip, "10.200.0.2");
    assert_eq!(entry.domain, "api.github.com");
    assert_result_event(&entry, "reply", "140.82.121.4");
    assert_eq!(entry.serial, "42");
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
        serial: "42",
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
        serial: "42",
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
async fn append_dns_entry_registered_source_writes_file() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("dns.jsonl");
    let manager = NetworkLogManager::new();
    let _session = manager.register_source_ip("10.200.0.2", path.clone()).await;
    let entry = DnsLogEntry {
        source_ip: "10.200.0.2",
        domain: "api.github.com",
        serial: "42",
        event: DnsEvent::Result {
            kind: DnsResultKind::Reply,
            result: Cow::Borrowed("140.82.121.4"),
        },
    };
    assert!(append_dns_entry(&manager, &entry, Utc::now()).await);
    manager.flush_path(&path).await;
    let content = std::fs::read_to_string(&path).unwrap();
    let parsed: serde_json::Value = serde_json::from_str(content.trim()).unwrap();
    assert_eq!(parsed["type"], "dns");
    assert_eq!(parsed["host"], "api.github.com");
    assert_eq!(parsed["port"], 53);
    assert_eq!(parsed["dns_event"], "reply");
    assert_eq!(parsed["dns_result"], "140.82.121.4");
    assert_eq!(parsed["dns_serial"], "42");
    assert_eq!(parsed.get("dns_query_type"), None);
    assert!(parsed["timestamp"].is_string());
}

#[tokio::test]
async fn append_dns_entry_appends_multiple_entries() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("dns.jsonl");
    let manager = NetworkLogManager::new();
    let _session = manager.register_source_ip("10.0.0.1", path.clone()).await;
    for domain in ["a.com", "b.com", "c.com"] {
        assert!(
            append_dns_entry(
                &manager,
                &DnsLogEntry {
                    source_ip: "10.0.0.1",
                    domain,
                    serial: "42",
                    event: DnsEvent::Result {
                        kind: DnsResultKind::Reply,
                        result: Cow::Borrowed("1.2.3.4"),
                    },
                },
                Utc::now(),
            )
            .await
        );
    }
    manager.flush_path(&path).await;
    let content = std::fs::read_to_string(&path).unwrap();
    let lines: Vec<&str> = content.lines().collect();
    assert_eq!(lines.len(), 3);
    let hosts: std::collections::HashSet<String> = lines
        .iter()
        .map(|line| {
            let parsed: serde_json::Value = serde_json::from_str(line).unwrap();
            parsed["host"].as_str().unwrap().to_string()
        })
        .collect();
    assert_eq!(
        hosts,
        ["a.com", "b.com", "c.com"]
            .into_iter()
            .map(str::to_string)
            .collect()
    );
}

#[tokio::test]
async fn append_dns_entry_preserves_multiple_answers_for_same_query() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("dns.jsonl");
    let manager = NetworkLogManager::new();
    let _session = manager.register_source_ip("10.0.0.1", path.clone()).await;

    for result in ["140.82.121.3", "140.82.121.4"] {
        assert!(
            append_dns_entry(
                &manager,
                &DnsLogEntry {
                    source_ip: "10.0.0.1",
                    domain: "api.github.com",
                    serial: "42",
                    event: DnsEvent::Result {
                        kind: DnsResultKind::Reply,
                        result: Cow::Borrowed(result),
                    },
                },
                Utc::now(),
            )
            .await
        );
    }

    manager.flush_path(&path).await;
    let content = std::fs::read_to_string(&path).unwrap();
    let mut results: Vec<String> = content
        .lines()
        .map(|line| {
            let parsed: serde_json::Value = serde_json::from_str(line).unwrap();
            assert_eq!(parsed["host"], "api.github.com");
            assert_eq!(parsed["dns_event"], "reply");
            assert_eq!(parsed["dns_serial"], "42");
            parsed["dns_result"].as_str().unwrap().to_string()
        })
        .collect();
    results.sort();
    assert_eq!(results, ["140.82.121.3", "140.82.121.4"]);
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
                serial: "42",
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
async fn drain_barrier_processes_queued_dns_line_before_ack() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("dns.jsonl");
    let manager = NetworkLogManager::new();
    let _session = manager.register_source_ip("10.0.0.1", path.clone()).await;
    let cancel = CancellationToken::new();
    let (producer, drain_rx) = NetworkLogDrainProducer::channel("dns-test");
    let (mut writer, reader) = tokio::io::duplex(1024);
    let mut task = tokio::spawn(tail_reader(
        tokio::io::BufReader::new(reader),
        manager.clone(),
        cancel.clone(),
        drain_rx,
    ));

    writer
        .write_all(b"dnsmasq[1234]: 42 10.0.0.1/54321 query[A] example.com from 10.0.0.1\n")
        .await
        .unwrap();

    producer
        .drain(
            NetworkLogDrainContext {
                run_id: RunId::from(uuid::Uuid::nil()),
                source_ip: "10.0.0.1",
                path: &path,
                generation: 1,
            },
            std::time::Duration::from_secs(1),
        )
        .await;
    manager.flush_path(&path).await;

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
