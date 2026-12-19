//! Pure, I/O-free session admission, target authorization, link binding, and
//! revocation reactivity policy for Okou Node tunnel and HTTP services.

use crate::node::frame::ClientInfo;
use crate::node::registry::{self, Target, parse_target};
use crate::node::session::LinkKind;
use crate::node::ticket::{SCOPE_SCREEN, SCOPE_TCP, SCOPE_TERMINAL, TicketClaims};

const LINK_ERROR: &str = "Ticket does not authorize this transport";

/// Structured wire-level rejection returned by policy checks.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PolicyError {
    pub code: &'static str,
    pub message: String,
}

impl PolicyError {
    pub fn new(code: &'static str, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
        }
    }
}

/// Revocation events delivered to a running node.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RevocationEvent {
    /// Broad revocation (`accessRevoked` without `"agents"` payload) — closes every session.
    AccessRevoked,
    /// Agent-only revocation (`accessRevoked` with data `"agents"`).
    AgentAccessRevoked,
}

/// Parsed and policy-authorized target for a tunnel stream `OpenPayload`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum AuthorizedTarget<'a> {
    Device(Target<'a>),
    Sandbox(&'a str),
}

/// Validates protocol version negotiation and client kind before async ticket verification.
pub fn validate_hello(
    versions: [u32; 2],
    client: &ClientInfo,
    version: u32,
) -> Result<(), PolicyError> {
    let [min, max] = versions;
    if !(min..=max).contains(&version) {
        return Err(PolicyError::new(
            "unsupported_version",
            "No common protocol version",
        ));
    }
    if client.kind != "web" && client.kind != "cli" {
        return Err(PolicyError::new("protocol_error", "Unknown client kind"));
    }
    Ok(())
}

/// Returns whether `claims` are authorized to run on `link`.
pub fn link_accepts(link: &LinkKind, claims: &TicketClaims) -> bool {
    match link {
        LinkKind::Sandbox(publication) => {
            claims.endpoint_id.is_some()
                && claims.sub == publication.subject()
                && publication.endpoint_id() == claims.endpoint_id.as_deref()
                && matches!(
                    claims.scope.as_slice(),
                    [target] if publication.allows_target(target)
                )
        }
        LinkKind::Iroh { endpoint_id, .. } => {
            claims.endpoint_id.as_deref() == Some(endpoint_id.as_str())
        }
    }
}

/// Checks whether `claims` and `client` are permitted to open a parsed device target.
pub(super) fn authorize_device_target(
    target: Target<'_>,
    claims: &TicketClaims,
    client: &ClientInfo,
) -> Result<(), String> {
    let scope = match target {
        Target::Tcp { .. } => SCOPE_TCP,
        Target::Service(name) => name,
    };
    let browser_allowed =
        registry::browser_allowed(scope).ok_or_else(|| "Unknown target".to_string())?;
    if !claims.allows(scope) {
        return Err(format!("Ticket scope does not allow {scope}"));
    }
    let shared = claims.service == Some(super::ticket::Service::Control) && claims.owner;
    if scope == SCOPE_TERMINAL
        && ((!shared && claims.scope.len() != 1) || claims.owner != (client.kind == "web"))
    {
        return Err("A dedicated terminal ticket is required".into());
    }
    if scope == SCOPE_SCREEN
        && (!claims.owner || client.kind != "web" || (!shared && claims.scope.len() != 1))
    {
        return Err("Remote desktop requires a dedicated browser ticket".into());
    }
    if client.kind == "web" && !browser_allowed {
        return Err("Browser clients cannot open this target".to_string());
    }
    Ok(())
}

/// Authorizes an HTTP service request's bearer ticket scope and transport binding.
pub fn authorize_http_scope(
    link: &LinkKind,
    claims: &TicketClaims,
    scope: &str,
) -> Result<(), PolicyError> {
    if !claims.allows(scope) {
        return Err(PolicyError::new(
            "policy_denied",
            "Ticket scope does not allow this service",
        ));
    }
    if !link_accepts(link, claims) {
        return Err(PolicyError::new(
            "policy_denied",
            "Ticket belongs to another link",
        ));
    }
    Ok(())
}

/// Pure, I/O-free session admission and authorization state machine.
#[derive(Debug, Clone)]
pub struct SessionPolicy {
    link: LinkKind,
    claims: TicketClaims,
    client: ClientInfo,
    /// Hard grant boundary captured from the initial ticket; preserved across reauth.
    access_deadline: Option<u64>,
}

impl SessionPolicy {
    /// Admits a tunnel handshake after ticket signature/expiry verification.
    pub fn admit(
        link: LinkKind,
        versions: [u32; 2],
        claims: TicketClaims,
        client: ClientInfo,
    ) -> Result<Self, PolicyError> {
        validate_hello(versions, &client, super::iroh::CONTROL_VERSION)?;
        if !link_accepts(&link, &claims) {
            return Err(PolicyError::new("ticket_invalid", LINK_ERROR));
        }
        let access_deadline = claims.access_exp;
        Ok(Self {
            link,
            claims,
            client,
            access_deadline,
        })
    }

    pub fn link(&self) -> &LinkKind {
        &self.link
    }

    pub fn claims(&self) -> &TicketClaims {
        &self.claims
    }

    pub fn ticket_exp(&self) -> u64 {
        self.claims.exp
    }

    pub fn access_deadline(&self) -> Option<u64> {
        self.access_deadline
    }

    /// Computes the `services` list advertised in `Control::Welcome`.
    pub fn advertised_services(&self, catalog: &[&'static str]) -> Vec<String> {
        if matches!(self.link, LinkKind::Sandbox(_)) {
            self.claims.scope.clone()
        } else {
            catalog
                .iter()
                .copied()
                .filter(|service| self.claims.allows(service))
                .map(str::to_string)
                .collect()
        }
    }

    /// Validates and applies a verified re-authentication ticket.
    ///
    /// On error, the active ticket claims remain unchanged so the session stays usable
    /// until the prior ticket expires. On success, `access_deadline` stays fixed at the
    /// initial grant boundary.
    pub fn apply_reauth(&mut self, next: TicketClaims) -> Result<u64, PolicyError> {
        if next.service != self.claims.service
            || ((next.service.is_some() || self.claims.access_version.is_some())
                && next.scope != self.claims.scope)
            || !self.claims.same_grant(&next)
        {
            return Err(PolicyError::new(
                "ticket_invalid",
                "Service or operations changed",
            ));
        }
        if next.sub != self.claims.sub || next.owner != self.claims.owner {
            return Err(PolicyError::new("ticket_invalid", "Ticket subject changed"));
        }
        if !link_accepts(&self.link, &next) {
            return Err(PolicyError::new("ticket_invalid", LINK_ERROR));
        }
        let ticket_exp = next.exp;
        self.claims = next;
        Ok(ticket_exp)
    }

    /// Returns whether this session must close on the given revocation event.
    ///
    /// - `AccessRevoked` closes every session.
    /// - `AgentAccessRevoked` leaves owner sessions active.
    pub fn should_close_on(&self, event: RevocationEvent) -> bool {
        match event {
            RevocationEvent::AccessRevoked => true,
            RevocationEvent::AgentAccessRevoked => !self.claims.owner,
        }
    }

    /// Authorizes opening a target stream at `now` (Unix seconds).
    pub(super) fn authorize_stream<'a>(
        &self,
        raw_target: &'a str,
        draining: bool,
        now: u64,
    ) -> Result<AuthorizedTarget<'a>, PolicyError> {
        if draining {
            return Err(PolicyError::new("going_away", "Session is draining"));
        }
        if self.claims.exp <= now {
            return Err(PolicyError::new(
                "unauthorized",
                "Ticket expired; re-authenticate",
            ));
        }
        if let LinkKind::Sandbox(publication) = &self.link {
            if !self.claims.allows(raw_target) || !publication.allows_target(raw_target) {
                return Err(PolicyError::new("policy_denied", "Target not authorized"));
            }
            return Ok(AuthorizedTarget::Sandbox(raw_target));
        }
        let Some(target) = parse_target(raw_target) else {
            return Err(PolicyError::new("refused", "Unknown target"));
        };
        authorize_device_target(target, &self.claims, &self.client)
            .map_err(|message| PolicyError::new("policy_denied", message))?;
        Ok(AuthorizedTarget::Device(target))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::node::ticket::{SCOPE_EXEC, SCOPE_FS, SCOPE_META};

    const SUB: &str = "org_1:user_1";
    const OTHER_SUB: &str = "org_1:user_2";
    fn client(kind: &str) -> ClientInfo {
        ClientInfo {
            kind: kind.into(),
            version: "1.0.0".into(),
        }
    }

    fn claims(owner: bool, sub: &str, scope: &[&str]) -> TicketClaims {
        TicketClaims {
            service: None,
            owner,
            sub: sub.into(),
            scope: scope.iter().map(|s| (*s).into()).collect(),
            exp: 2000,
            access_version: None,
            access_exp: Some(5000),
            jti: "jti-1".into(),
            bridge: None,
            endpoint_id: Some("host".into()),
        }
    }

    #[test]
    fn screen_requires_a_dedicated_interactive_web_ticket() {
        let screen = Target::Service(SCOPE_SCREEN);
        let owner = claims(true, SUB, &[SCOPE_SCREEN]);
        let web = client("web");
        assert!(authorize_device_target(screen, &owner, &web).is_ok());
        assert!(authorize_device_target(screen, &owner, &client("cli")).is_err());
        for denied in [
            claims(false, SUB, &[SCOPE_SCREEN]),
            claims(true, SUB, &[SCOPE_SCREEN, SCOPE_FS]),
        ] {
            assert!(authorize_device_target(screen, &denied, &web).is_err());
        }
    }

    #[test]
    fn service_authorization_follows_the_verified_endpoint_and_grant() {
        let link = LinkKind::Iroh {
            endpoint_id: "host".into(),
            path: "direct".into(),
        };
        let original = claims(false, SUB, &[SCOPE_EXEC, SCOPE_FS]);
        let mut session = SessionPolicy::admit(
            link.clone(),
            [super::super::iroh::CONTROL_VERSION; 2],
            original.clone(),
            client("cli"),
        )
        .unwrap();
        assert!(session.should_close_on(RevocationEvent::AgentAccessRevoked));
        assert!(session.authorize_stream("svc:exec", false, 1000).is_ok());
        assert!(session.authorize_stream("svc:exec", true, 1000).is_err());
        assert!(session.authorize_stream("svc:exec", false, 2000).is_err());
        assert!(authorize_http_scope(&link, &original, SCOPE_FS).is_ok());
        assert!(authorize_http_scope(&link, &original, SCOPE_META).is_err());
        let mut next = original.clone();
        next.exp = 3000;
        next.sub = OTHER_SUB.into();
        assert!(session.apply_reauth(next.clone()).is_err());
        next.sub = SUB.into();
        next.endpoint_id = Some("other".into());
        assert!(session.apply_reauth(next.clone()).is_err());
        next.endpoint_id = original.endpoint_id;
        assert_eq!(session.apply_reauth(next), Ok(3000));
        assert!(session.authorize_stream("svc:fs", false, 2000).is_ok());
    }
}
