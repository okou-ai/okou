//! The device service catalog drives both advertisement and stream admission.
//! Sandbox publications are restricted to separately registered exact targets.

use crate::node::ticket::{
    SCOPE_EXEC, SCOPE_FS, SCOPE_LOCAL_AGENT, SCOPE_META, SCOPE_RESOURCES, SCOPE_SCREEN, SCOPE_TCP,
    SCOPE_TERMINAL,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum Target<'a> {
    Service(&'static str),
    Tcp { host: &'a str, port: u16 },
}

struct Registration {
    scope: &'static str,
    browser: bool,
}

const CATALOG: &[Registration] = &[
    Registration {
        scope: SCOPE_RESOURCES,
        browser: true,
    },
    Registration {
        scope: SCOPE_META,
        browser: true,
    },
    Registration {
        scope: SCOPE_FS,
        browser: true,
    },
    Registration {
        scope: SCOPE_LOCAL_AGENT,
        browser: true,
    },
    Registration {
        scope: SCOPE_TERMINAL,
        browser: true,
    },
    Registration {
        scope: SCOPE_SCREEN,
        browser: true,
    },
    Registration {
        scope: SCOPE_EXEC,
        browser: false,
    },
    Registration {
        scope: SCOPE_TCP,
        browser: false,
    },
];

pub(super) fn services() -> Vec<&'static str> {
    CATALOG.iter().map(|service| service.scope).collect()
}

pub(super) fn parse_tcp(address: &str) -> Option<Target<'_>> {
    let (host, digits) = address.rsplit_once(':')?;
    let port = digits.parse::<u16>().ok()?;
    if port == 0 || port.to_string() != digits {
        return None;
    }
    // Accept only a host and port. Keep DNS resolution on the node,
    // after the session has checked the ticket and client kind.
    let host = if let Some(ip) = host.strip_prefix('[') {
        let ip = ip.strip_suffix(']')?;
        ip.parse::<std::net::Ipv6Addr>().ok()?;
        ip
    } else {
        let name = host.strip_suffix('.').unwrap_or(host);
        if name.len() > 253
            || name.split('.').any(|label| {
                label.is_empty()
                    || label.len() > 63
                    || !label
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
            })
        {
            return None;
        }
        host
    };
    Some(Target::Tcp { host, port })
}

pub(super) fn browser_allowed(scope: &str) -> Option<bool> {
    // Only a registered macOS Desktop may advertise these operations.
    match scope {
        super::ticket::SCOPE_CHROME => return Some(false),
        super::ticket::SCOPE_CHROME_PROFILES => return Some(true),
        _ => {}
    }
    CATALOG
        .iter()
        .find(|entry| entry.scope == scope)
        .map(|entry| entry.browser)
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_only_valid_tcp_addresses() {
        assert_eq!(
            parse_tcp("127.0.0.1:5432"),
            Some(Target::Tcp {
                host: "127.0.0.1",
                port: 5432
            })
        );
        assert_eq!(parse_tcp("127.0.0.1:0"), None);
        for (address, host) in [
            ("10.0.0.1", "10.0.0.1"),
            ("printer.local", "printer.local"),
            ("[2001:db8::1]", "2001:db8::1"),
        ] {
            assert_eq!(
                parse_tcp(&format!("{address}:65535")),
                Some(Target::Tcp { host, port: 65535 })
            );
        }
        for address in [
            ":80",
            "host:65536",
            "host:080",
            "user@host:80",
            "host/path:80",
            "host:80:90",
            "[host]:80",
            "a..b:80",
        ] {
            assert_eq!(parse_tcp(address), None, "{address}");
        }
    }
}
