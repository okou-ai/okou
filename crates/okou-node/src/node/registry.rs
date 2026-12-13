//! The device service catalog drives both advertisement and stream admission.
//! Sandbox publications are restricted to separately registered exact targets.

use crate::node::frame::ClientInfo;
use crate::node::ticket::{
    SCOPE_EXEC, SCOPE_FS, SCOPE_META, SCOPE_RESOURCES, SCOPE_TCP, SCOPE_VNC, TicketClaims,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum Target {
    Service(&'static str),
    Tcp(u16),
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

pub(super) fn parse_target(raw: &str) -> Option<Target> {
    if let Some(rest) = raw.strip_prefix("tcp://127.0.0.1:") {
        let port = rest.parse::<u16>().ok()?;
        return (port != 0 && port.to_string() == rest).then_some(Target::Tcp(port));
    }
    CATALOG
        .iter()
        .find(|entry| entry.scope != SCOPE_TCP && entry.scope == raw)
        .map(|entry| Target::Service(entry.scope))
}

pub(super) fn target_policy(
    target: Target,
    claims: &TicketClaims,
    client: &ClientInfo,
) -> Result<(), String> {
    let scope = match target {
        Target::Tcp(_) => SCOPE_TCP,
        Target::Service(name) => name,
    };
    let registration = CATALOG
        .iter()
        .find(|entry| entry.scope == scope)
        .ok_or_else(|| "Unknown target".to_string())?;
    if !claims.allows(scope) {
        return Err(format!("Ticket scope does not allow {scope}"));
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
            Some(Target::Tcp(5432))
        );
        assert_eq!(parse_target("tcp://127.0.0.1:0"), None);
        assert_eq!(parse_target("tcp://10.0.0.1:22"), None);
        assert_eq!(parse_target("tcp://localhost:22"), None);
        assert_eq!(parse_target("svc:vnc"), Some(Target::Service(SCOPE_VNC)));
    }
}
