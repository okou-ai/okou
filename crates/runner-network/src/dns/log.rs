use std::borrow::Cow;

use chrono::{DateTime, Utc};
use guest_contracts::dns_readiness::DNS_READINESS_HOSTNAME;
use tokio::io::AsyncBufRead;
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;

use crate::network_log_drain::{
    DrainableLineReaderExit, NetworkLogDrainRequest, run_drainable_line_reader,
};
use crate::network_log_manager::{DnsReadinessEvent, NetworkLogManager};

/// Tail dnsmasq stderr and write DNS log entries to per-sandbox network JSONL.
///
/// dnsmasq `--log-queries=extra --log-facility=-` outputs lines like:
/// ```text
/// dnsmasq[1234]: 42 10.200.0.2/54321 query[A] api.github.com from 10.200.0.2
/// dnsmasq[1234]: 42 10.200.0.2/54321 forwarded api.github.com to 8.8.8.8
/// dnsmasq[1234]: 42 10.200.0.2/54321 reply api.github.com is 140.82.121.4
/// ```
///
/// We parse query and answer/result lines. `forwarded` lines are intentionally
/// not emitted as network-log rows because they describe resolver selection,
/// not a sandbox-visible DNS result.
pub(super) async fn tail_stderr(
    stderr: tokio::process::ChildStderr,
    network_log_manager: NetworkLogManager,
    cancel: CancellationToken,
    drain_rx: mpsc::Receiver<NetworkLogDrainRequest>,
) -> DrainableLineReaderExit {
    tail_reader(
        tokio::io::BufReader::new(stderr),
        network_log_manager,
        cancel,
        drain_rx,
    )
    .await
}

async fn tail_reader<R>(
    reader: R,
    network_log_manager: NetworkLogManager,
    cancel: CancellationToken,
    drain_rx: mpsc::Receiver<NetworkLogDrainRequest>,
) -> DrainableLineReaderExit
where
    R: AsyncBufRead + Unpin,
{
    run_drainable_line_reader(reader, cancel, drain_rx, async move |line| {
        handle_dns_line(&network_log_manager, &line).await;
    })
    .await
}

async fn handle_dns_line(network_log_manager: &NetworkLogManager, line: &str) {
    if let Some(entry) = parse_dns_line(line) {
        // Capture the timestamp before handing the row to the manager so
        // it reflects DNS observation time, not delayed write time.
        let timestamp = Utc::now();
        if entry.domain == DNS_READINESS_HOSTNAME {
            let event = match entry.event {
                DnsEvent::Query { .. } => DnsReadinessEvent::Query,
                DnsEvent::Result { .. } => DnsReadinessEvent::Result,
            };
            network_log_manager.observe_dns_readiness(entry.source_ip, event);
        }
        append_dns_entry(network_log_manager, &entry, timestamp).await;
    }
}

/// Parsed DNS log entry.
struct DnsLogEntry<'a> {
    source_ip: &'a str,
    domain: &'a str,
    serial: &'a str,
    event: DnsEvent<'a>,
}

enum DnsEvent<'a> {
    Query {
        query_type: &'a str,
    },
    Result {
        kind: DnsResultKind,
        result: Cow<'a, str>,
    },
}

impl DnsEvent<'_> {
    fn name(&self) -> &'static str {
        match self {
            Self::Query { .. } => "query",
            Self::Result { kind, .. } => kind.name(),
        }
    }
}

enum DnsResultKind {
    Reply,
    Cached,
    Config,
}

impl DnsResultKind {
    fn parse(token: &str) -> Option<Self> {
        match token {
            "reply" => Some(Self::Reply),
            "cached" => Some(Self::Cached),
            "config" => Some(Self::Config),
            _ => None,
        }
    }

    fn name(&self) -> &'static str {
        match self {
            Self::Reply => "reply",
            Self::Cached => "cached",
            Self::Config => "config",
        }
    }
}

/// Parse a dnsmasq DNS log line.
///
/// Matches dnsmasq `--log-queries=extra` output:
///
/// - `dnsmasq[PID]: SERIAL IP/PORT query[TYPE] DOMAIN from IP`
/// - `dnsmasq[PID]: SERIAL IP/PORT reply DOMAIN is RESULT`
/// - `dnsmasq[PID]: SERIAL IP/PORT cached DOMAIN is RESULT`
/// - `dnsmasq[PID]: SERIAL IP/PORT config DOMAIN is RESULT`
fn parse_dns_line(line: &str) -> Option<DnsLogEntry<'_>> {
    let mut tokens = line.split_whitespace();
    let mut prev_prev = None;
    let mut prev = None;

    while let Some(token) = tokens.next() {
        if token.starts_with("query[")
            && let Some(entry) = parse_extra_query(prev_prev, prev, token, tokens.clone())
        {
            return Some(entry);
        }
        if matches!(token, "reply" | "cached" | "config")
            && let Some(entry) = parse_extra_result(prev_prev, prev, token, tokens.clone())
        {
            return Some(entry);
        }
        prev_prev = prev;
        prev = Some(token);
    }
    None
}

fn parse_extra_query<'a>(
    serial: Option<&'a str>,
    requestor: Option<&'a str>,
    token: &'a str,
    mut tokens: std::str::SplitWhitespace<'a>,
) -> Option<DnsLogEntry<'a>> {
    let (serial, source_ip) = parse_extra_prefix(serial, requestor)?;
    let query_type = parse_query_type(token)?;
    let domain = tokens.next()?;
    if tokens.next()? != "from" {
        return None;
    }
    extract_ipv4_requestor(tokens.next()?)?;
    Some(DnsLogEntry {
        source_ip,
        domain,
        serial,
        event: DnsEvent::Query { query_type },
    })
}

fn parse_extra_result<'a>(
    serial: Option<&'a str>,
    requestor: Option<&'a str>,
    token: &'a str,
    mut tokens: std::str::SplitWhitespace<'a>,
) -> Option<DnsLogEntry<'a>> {
    let (serial, source_ip) = parse_extra_prefix(serial, requestor)?;
    let kind = DnsResultKind::parse(token)?;
    let domain = tokens.next()?;
    if tokens.next()? != "is" {
        return None;
    }
    let first_result = tokens.next()?;
    let result = if tokens.clone().next().is_none() {
        Cow::Borrowed(first_result)
    } else {
        let mut result = first_result.to_string();
        for token in tokens {
            result.push(' ');
            result.push_str(token);
        }
        Cow::Owned(result)
    };
    Some(DnsLogEntry {
        source_ip,
        domain,
        serial,
        event: DnsEvent::Result { kind, result },
    })
}

fn parse_extra_prefix<'a>(
    serial: Option<&'a str>,
    requestor: Option<&'a str>,
) -> Option<(&'a str, &'a str)> {
    let serial = serial?;
    if serial.is_empty() || !serial.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let source_ip = extract_ipv4_requestor(requestor?)?;
    Some((serial, source_ip))
}

fn parse_query_type(token: &str) -> Option<&str> {
    let start = token.find('[')? + 1;
    let end = token[start..].find(']')? + start;
    let query_type = &token[start..end];
    if query_type.is_empty() {
        return None;
    }
    Some(query_type)
}

fn extract_ipv4_requestor(token: &str) -> Option<&str> {
    let ip = token.split(['/', '#']).next()?;
    if ip.parse::<std::net::Ipv4Addr>().is_ok() {
        Some(ip)
    } else {
        None
    }
}

async fn append_dns_entry(
    network_log_manager: &NetworkLogManager,
    entry: &DnsLogEntry<'_>,
    timestamp: DateTime<Utc>,
) -> bool {
    network_log_manager
        .record_for_ip(entry.source_ip, None, || network_log_row(entry, timestamp))
        .await
}

fn network_log_row(entry: &DnsLogEntry<'_>, timestamp: DateTime<Utc>) -> serde_json::Value {
    // [NETWORK_LOG_FIELDS] — keep fields aligned with the Runner ingest allowlist.
    let mut json = serde_json::json!({
        "timestamp": timestamp.to_rfc3339_opts(chrono::SecondsFormat::Millis, true),
        "type": "dns",
        "host": entry.domain,
        "port": 53,
    });
    if let Some(object) = json.as_object_mut() {
        object.insert(
            "dns_event".to_string(),
            serde_json::Value::String(entry.event.name().to_string()),
        );
        match &entry.event {
            DnsEvent::Query { query_type } => {
                object.insert(
                    "dns_query_type".to_string(),
                    serde_json::Value::String((*query_type).to_string()),
                );
            }
            DnsEvent::Result { result, .. } => {
                object.insert(
                    "dns_result".to_string(),
                    serde_json::Value::String(result.to_string()),
                );
            }
        }
        object.insert(
            "dns_serial".to_string(),
            serde_json::Value::String(entry.serial.to_string()),
        );
    }

    json
}

#[cfg(test)]
mod tests;
