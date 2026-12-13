//! The device service catalog drives both advertisement and stream admission.
//! Sandbox publications are restricted to separately registered exact targets.

use crate::node::frame::ClientInfo;
use crate::node::ticket::{
    SCOPE_EXEC, SCOPE_FS, SCOPE_META, SCOPE_RESOURCES, SCOPE_TCP, SCOPE_TERMINAL, SCOPE_VNC,
    TicketClaims,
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
        scope: SCOPE_TERMINAL,
        browser: true,
    },
    Registration {
        scope: SCOPE_VNC,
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

pub(super) fn parse_target(raw: &str) -> Option<Target<'_>> {
    if let Some(address) = raw.strip_prefix("tcp://") {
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
        return Some(Target::Tcp { host, port });
    }
    CATALOG
        .iter()
        .find(|entry| entry.scope != SCOPE_TCP && entry.scope == raw)
        .map(|entry| Target::Service(entry.scope))
}

pub(super) fn target_policy(
    target: Target<'_>,
    claims: &TicketClaims,
    client: &ClientInfo,
) -> Result<(), String> {
    // Delegation authorizes one node, never a route through it to other hosts.
    if let Target::Tcp { host, .. } = target
        && claims.delegated()
        && !host
            .parse::<std::net::IpAddr>()
            .is_ok_and(|ip| ip.is_loopback())
    {
        return Err("Delegated TCP targets must use a loopback IP".into());
    }
    let scope = match target {
        Target::Tcp { .. } => SCOPE_TCP,
        Target::Service(name) => name,
    };
    let registration = CATALOG
        .iter()
        .find(|entry| entry.scope == scope)
        .ok_or_else(|| "Unknown target".to_string())?;
    if !claims.allows(scope) {
        return Err(format!("Ticket scope does not allow {scope}"));
    }
    if scope == SCOPE_TERMINAL
        && (claims.loopback_only
            || claims.scope.len() != 1
            || claims.owner != (client.kind == "web"))
    {
        return Err("A dedicated terminal ticket is required".into());
    }
    if scope == SCOPE_VNC
        && (client.kind != "web" || claims.loopback_only || claims.scope.len() != 1)
    {
        return Err("Remote desktop requires a dedicated browser ticket".into());
    }
    if client.kind == "web" && !registration.browser {
        return Err("Browser clients cannot open this target".to_string());
    }
    Ok(())
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_only_supported_targets() {
        assert_eq!(parse_target("svc:fs"), Some(Target::Service(SCOPE_FS)));
        assert_eq!(
            parse_target("tcp://127.0.0.1:5432"),
            Some(Target::Tcp {
                host: "127.0.0.1",
                port: 5432
            })
        );
        assert_eq!(parse_target("tcp://127.0.0.1:0"), None);
        for (address, host) in [
            ("10.0.0.1", "10.0.0.1"),
            ("printer.local", "printer.local"),
            ("[2001:db8::1]", "2001:db8::1"),
        ] {
            assert_eq!(
                parse_target(&format!("tcp://{address}:65535")),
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
            assert_eq!(parse_target(&format!("tcp://{address}")), None, "{address}");
        }
        assert_eq!(parse_target("svc:vnc"), Some(Target::Service(SCOPE_VNC)));
    }
}
