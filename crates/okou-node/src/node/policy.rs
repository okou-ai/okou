//! Pure, I/O-free session admission, target authorization, link binding, and
//! revocation reactivity policy for Okou Node tunnel and HTTP services.

use crate::node::frame::{ClientInfo, OpenPayload};
use crate::node::registry::{self, Target, parse_tcp};
use crate::node::session::LinkKind;
use crate::node::ticket::{SCOPE_SCREEN, SCOPE_TCP, SCOPE_TERMINAL, Service, TicketClaims};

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

/// Validate the negotiated version and client kind at admission.
fn validate_hello(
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
        LinkKind::Sandbox {
            run_id,
            subject,
            endpoint_id,
            ..
        } => {
            claims.run_id == Some(*run_id)
                && claims.sub == *subject
                && claims.endpoint_id.as_deref() == Some(endpoint_id.as_str())
        }
        LinkKind::Iroh { endpoint_id, .. } => {
            claims.run_id.is_none()
                && claims.service.is_some()
                && claims.endpoint_id.as_deref() == Some(endpoint_id.as_str())
        }
    }
}

fn interactive_control(claims: &TicketClaims, client: &ClientInfo) -> bool {
    claims.service == Some(Service::Control) && claims.owner && client.kind == "web"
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
    if matches!(scope, SCOPE_SCREEN | SCOPE_TERMINAL) && !interactive_control(claims, client) {
        return Err("Interactive streams require a browser Control session".into());
    }
    if client.kind == "web" && !browser_allowed {
        return Err("Browser clients cannot open this target".to_string());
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
    chrome_expiry: Option<tokio::sync::watch::Sender<u64>>,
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
        if matches!(link, LinkKind::Sandbox { .. })
            && claims.service.is_some()
            && client.kind != "cli"
        {
            return Err(PolicyError::new("policy_denied", "Expected a Run client"));
        }
        if !link_accepts(&link, &claims) {
            return Err(PolicyError::new("ticket_invalid", LINK_ERROR));
        }
        let access_deadline = claims.access_exp;
        let chrome_expiry = claims
            .allows(super::ticket::SCOPE_CHROME)
            .then(|| tokio::sync::watch::channel(claims.exp).0);
        Ok(Self {
            link,
            claims,
            client,
            access_deadline,
            chrome_expiry,
        })
    }

    pub fn link(&self) -> &LinkKind {
        &self.link
    }

    pub(super) fn chrome_expiry(&self) -> Option<tokio::sync::watch::Receiver<u64>> {
        self.chrome_expiry.as_ref().map(|expiry| expiry.subscribe())
    }

    pub fn claims(&self) -> &TicketClaims {
        &self.claims
    }

    pub(super) fn supports_stream_grants(&self) -> bool {
        interactive_control(&self.claims, &self.client)
            && self.claims.access_version.is_some()
            && (self.claims.allows(SCOPE_TERMINAL) || self.claims.allows(SCOPE_SCREEN))
    }

    pub fn ticket_exp(&self) -> u64 {
        self.claims.exp
    }

    pub fn access_deadline(&self) -> Option<u64> {
        self.access_deadline
    }

    /// Validates and applies a verified re-authentication ticket.
    ///
    /// On error, the active ticket claims remain unchanged so the session stays usable
    /// until the prior ticket expires. On success, `access_deadline` stays fixed at the
    /// initial grant boundary.
    pub fn apply_reauth(&mut self, next: TicketClaims) -> Result<u64, PolicyError> {
        if next.service != self.claims.service
            || next.direct_loopback != self.claims.direct_loopback
            || next.chrome_run != self.claims.chrome_run
            || next.scope != self.claims.scope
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
        if let Some(expiry) = &self.chrome_expiry {
            expiry.send_replace(ticket_exp);
        }
        self.claims = next;
        Ok(ticket_exp)
    }

    pub(super) fn check_open(&self, draining: bool, now: u64) -> Result<(), PolicyError> {
        if draining {
            return Err(PolicyError::new("going_away", "Session is draining"));
        }
        if self.claims.exp <= now {
            return Err(PolicyError::new(
                "unauthorized",
                "Ticket expired; re-authenticate",
            ));
        }
        Ok(())
    }

    /// Resolve the signed operation once, directly from the stream header.
    pub(super) fn authorize_stream<'a>(
        &self,
        open: &'a OpenPayload,
        draining: bool,
        now: u64,
    ) -> Result<Target<'a>, PolicyError> {
        self.check_open(draining, now)?;
        let invalid = || PolicyError::new("policy_denied", "Invalid service operation");
        let service = self
            .claims
            .service
            .filter(|s| s.name() == open.target)
            .ok_or_else(invalid)?;
        let scope = open
            .operation
            .as_deref()
            .and_then(|op| service.operation(op))
            .ok_or_else(invalid)?;
        if open.authorization.is_some() && !matches!(scope, SCOPE_SCREEN | SCOPE_TERMINAL) {
            return Err(invalid());
        }
        let target = match (scope, open.address.as_deref()) {
            (SCOPE_TCP, Some(address)) => parse_tcp(address)
                .ok_or_else(|| PolicyError::new("refused", "Invalid TCP address"))?,
            (SCOPE_TCP, None) | (_, Some(_)) => return Err(invalid()),
            (_, None) => Target::Service(scope),
        };
        authorize_device_target(target, &self.claims, &self.client)
            .map_err(|message| PolicyError::new("policy_denied", message))?;
        Ok(target)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::node::ticket::{SCOPE_EXEC, SCOPE_FS};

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
            chrome_run: None,
            run_id: None,
            direct_loopback: false,
            epoch: None,
            service: Some(Service::Control),
            owner,
            sub: sub.into(),
            scope: scope.iter().map(|s| (*s).into()).collect(),
            exp: 2000,
            access_version: None,
            access_exp: Some(5000),
            bridge: None,
            endpoint_id: Some("host".into()),
        }
    }

    #[test]
    fn interactive_streams_require_browser_control() {
        let owner = claims(true, SUB, &[SCOPE_SCREEN, SCOPE_TERMINAL, SCOPE_FS]);
        let web = client("web");
        for target in [
            Target::Service(SCOPE_SCREEN),
            Target::Service(SCOPE_TERMINAL),
        ] {
            assert!(authorize_device_target(target, &owner, &web).is_ok());
            assert!(authorize_device_target(target, &owner, &client("cli")).is_err());
            let agent = TicketClaims {
                owner: false,
                ..owner.clone()
            };
            assert!(authorize_device_target(target, &agent, &web).is_err());
        }
    }

    #[test]
    fn stream_grants_are_advertised_only_to_interactive_viewers() {
        let advertised = |ticket, kind| {
            SessionPolicy::admit(
                LinkKind::Iroh {
                    endpoint_id: "host".into(),
                    path: "direct".into(),
                },
                [super::super::iroh::CONTROL_VERSION; 2],
                ticket,
                client(kind),
            )
            .unwrap()
            .supports_stream_grants()
        };
        let mut owner = claims(true, SUB, &[SCOPE_TERMINAL]);
        assert!(!advertised(owner.clone(), "web"));
        owner.access_version = Some(crate::node::ticket::AccessVersion {
            member_id: Some("alice".into()),
            control: 0,
            network: 0,
        });
        assert!(advertised(owner.clone(), "web"));
        assert!(!advertised(owner.clone(), "cli"));
        owner.scope = vec![SCOPE_SCREEN.into()];
        assert!(advertised(owner.clone(), "web"));
        owner.scope = vec![SCOPE_FS.into()];
        assert!(!advertised(owner, "web"));
    }

    #[test]
    fn agent_sessions_require_the_exact_cli_operation() {
        use crate::node::ticket::{SCOPE_AGENT_PTY, SCOPE_AGENT_SESSIONS};
        for scope in [SCOPE_AGENT_PTY, SCOPE_AGENT_SESSIONS] {
            let agent = claims(false, SUB, &[scope]);
            let web = client("web");
            let cli = client("cli");
            assert!(authorize_device_target(Target::Service(scope), &agent, &cli).is_ok());
            assert!(authorize_device_target(Target::Service(scope), &agent, &web).is_err());
            assert!(
                authorize_device_target(Target::Service(SCOPE_TERMINAL), &agent, &cli).is_err()
            );
            let viewer = claims(true, SUB, &[SCOPE_TERMINAL]);
            assert!(authorize_device_target(Target::Service(scope), &viewer, &cli).is_err());
            let exec = claims(false, SUB, &[SCOPE_EXEC]);
            assert!(authorize_device_target(Target::Service(scope), &exec, &cli).is_err());
        }
    }

    #[test]
    fn chrome_renewal_is_scoped_and_preserves_the_original_deadline() {
        use crate::node::ticket::{SCOPE_CHROME, SCOPE_CHROME_PROFILES};
        let link = LinkKind::Iroh {
            endpoint_id: "host".into(),
            path: "relay".into(),
        };
        let mut original = claims(false, SUB, &[SCOPE_CHROME]);
        original.chrome_run = Some(uuid::Uuid::new_v4());
        assert!(
            authorize_device_target(Target::Service(SCOPE_CHROME), &original, &client("web"))
                .is_err()
        );
        assert!(
            authorize_device_target(Target::Service(SCOPE_CHROME), &original, &client("cli"))
                .is_ok()
        );
        let profiles = claims(false, SUB, &[SCOPE_CHROME_PROFILES]);
        assert!(
            authorize_device_target(
                Target::Service(SCOPE_CHROME_PROFILES),
                &profiles,
                &client("web")
            )
            .is_ok()
        );
        assert!(
            authorize_device_target(Target::Service(SCOPE_CHROME), &profiles, &client("cli"))
                .is_err()
        );
        let mut session = SessionPolicy::admit(
            link,
            [super::super::iroh::CONTROL_VERSION; 2],
            original.clone(),
            client("cli"),
        )
        .unwrap();
        let expiry = session.chrome_expiry().unwrap();
        assert!(session.apply_reauth(profiles).is_err());
        let mut another_run = original.clone();
        another_run.chrome_run = Some(uuid::Uuid::new_v4());
        assert!(session.apply_reauth(another_run).is_err());
        assert_eq!(*expiry.borrow(), 2000);
        let mut renewed = original;
        renewed.exp = 2200;
        renewed.access_exp = Some(8000);
        session.apply_reauth(renewed).unwrap();
        assert_eq!(*expiry.borrow(), 2200);
        assert_eq!(session.access_deadline(), Some(5000));
    }

    #[test]
    fn service_authorization_follows_the_verified_endpoint_and_grant() {
        let link = LinkKind::Iroh {
            endpoint_id: "host".into(),
            path: "direct".into(),
        };
        let original = claims(false, SUB, &[SCOPE_EXEC, SCOPE_FS]);
        let mut session = SessionPolicy::admit(
            link,
            [super::super::iroh::CONTROL_VERSION; 2],
            original.clone(),
            client("cli"),
        )
        .unwrap();
        let open = |op: &str| OpenPayload {
            target: "svc:control".into(),
            operation: Some(op.into()),
            address: None,
            authorization: None,
            reason: None,
            thread_id: None,
            thread_title: None,
        };
        assert!(session.authorize_stream(&open("exec"), false, 1000).is_ok());
        assert!(session.authorize_stream(&open("exec"), true, 1000).is_err());
        assert!(
            session
                .authorize_stream(&open("exec"), false, 2000)
                .is_err()
        );
        assert!(
            session
                .authorize_stream(&open("meta"), false, 1000)
                .is_err()
        );
        let mut next = original.clone();
        next.exp = 3000;
        next.sub = OTHER_SUB.into();
        assert!(session.apply_reauth(next.clone()).is_err());
        next.sub = SUB.into();
        next.endpoint_id = Some("other".into());
        assert!(session.apply_reauth(next.clone()).is_err());
        next.endpoint_id = original.endpoint_id;
        assert_eq!(session.apply_reauth(next), Ok(3000));
        assert!(session.authorize_stream(&open("fs"), false, 2000).is_ok());
    }
}
