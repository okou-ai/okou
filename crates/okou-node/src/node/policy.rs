//! Pure, I/O-free session admission, target authorization, link binding, and
//! revocation reactivity policy for Okou Node tunnel v2 and HTTP services.

use std::net::IpAddr;

use crate::node::frame::ClientInfo;
use crate::node::registry::{self, Target, parse_target};
use crate::node::session::{LinkKind, PROTOCOL_VERSION};
use crate::node::ticket::{SCOPE_TCP, SCOPE_TERMINAL, SCOPE_VNC, TicketClaims};

/// Lowest relay port reserved for per-member managed links (`relay:{sub}:{port}`).
const MANAGED_PORT_MIN: u16 = 17;
/// Highest relay port reserved for per-member managed links (`relay:{sub}:{port}`).
const MANAGED_PORT_MAX: u16 = 127;

const RELAY_LINK_PREFIX: &str = "relay:";
const DELEGATED_LINK_PREFIX: &str = "relay:delegate:";
const LINK_ERROR: &str = "Ticket does not authorize this transport";

/// Formats a per-member managed link binding when `port` is in the managed range (`17..=127`).
pub fn managed_link(sub: &str, port: u16) -> Option<String> {
    (MANAGED_PORT_MIN..=MANAGED_PORT_MAX)
        .contains(&port)
        .then(|| format!("{RELAY_LINK_PREFIX}{sub}:{port}"))
}

/// Formats a delegated pipe link binding (`relay:delegate:{pipe_id}`).
pub fn delegated_link(pipe_id: &str) -> String {
    format!("{DELEGATED_LINK_PREFIX}{pipe_id}")
}

/// Returns whether a ticket `link` claim identifies any relay-bound link (managed or delegated).
pub fn is_relay_link(link: &str) -> bool {
    link.starts_with(RELAY_LINK_PREFIX)
}

/// Returns whether a ticket `link` claim identifies a delegated pipe link.
pub fn is_delegated_link(link: &str) -> bool {
    link.starts_with(DELEGATED_LINK_PREFIX)
}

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
pub fn validate_hello(versions: [u32; 2], client: &ClientInfo) -> Result<(), PolicyError> {
    let [min, max] = versions;
    if !(min..=max).contains(&PROTOCOL_VERSION) {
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
            !claims.loopback_only
                && claims.managed_link.is_none()
                && claims.sub == publication.subject()
                && matches!(
                    claims.scope.as_slice(),
                    [target] if publication.allows_target(target)
                )
        }
        LinkKind::Loopback => claims.managed_link.is_none(),
        LinkKind::WebRtc { managed } | LinkKind::Relay { managed, .. } => {
            !claims.loopback_only && claims.managed_link == *managed
        }
    }
}

/// Checks whether `claims` and `client` are permitted to open a parsed device target.
pub(super) fn authorize_device_target(
    target: Target<'_>,
    claims: &TicketClaims,
    client: &ClientInfo,
) -> Result<(), String> {
    // Delegation authorizes one node, never a route through it to other hosts.
    if let Target::Tcp { host, .. } = target
        && claims.delegated()
        && !host.parse::<IpAddr>().is_ok_and(|ip| ip.is_loopback())
    {
        return Err("Delegated TCP targets must use a loopback IP".into());
    }
    let scope = match target {
        Target::Tcp { .. } => SCOPE_TCP,
        Target::Service(name) => name,
    };
    let browser_allowed =
        registry::browser_allowed(scope).ok_or_else(|| "Unknown target".to_string())?;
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
        validate_hello(versions, &client)?;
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
    /// - `AgentAccessRevoked` closes non-owner, non-delegated sessions regardless of
    ///   client kind. Owner sessions survive, and delegated sessions rely on their
    ///   dedicated Worker revocation channel.
    pub fn should_close_on(&self, event: RevocationEvent) -> bool {
        match event {
            RevocationEvent::AccessRevoked => true,
            RevocationEvent::AgentAccessRevoked => !self.claims.owner && !self.claims.delegated(),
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
    use crate::node::sandbox::Publication;
    use crate::node::ticket::{SCOPE_EXEC, SCOPE_FS, SCOPE_META, SCOPE_RESOURCES};
    use std::sync::Arc;

    const SUB: &str = "org_1:user_1";
    const OTHER_SUB: &str = "org_1:user_2";
    const MANAGED_BINDING: &str = "relay:org_1:user_1:18";
    const OTHER_MANAGED_BINDING: &str = "relay:org_1:user_1:19";
    const DELEGATED_PIPE: &str = "pipe_123";
    const DELEGATED_BINDING: &str = "relay:delegate:pipe_123";
    const OTHER_DELEGATED_BINDING: &str = "relay:delegate:pipe_999";

    #[derive(Clone, Copy, Debug)]
    enum LinkVariant {
        Loopback,
        RelayUnmanaged,
        RelayManaged,
        RelayDelegated,
        WebRtcUnmanaged,
        WebRtcManaged,
        WebRtcDelegated,
        Sandbox,
    }

    const ALL_LINKS: [LinkVariant; 8] = [
        LinkVariant::Loopback,
        LinkVariant::RelayUnmanaged,
        LinkVariant::RelayManaged,
        LinkVariant::RelayDelegated,
        LinkVariant::WebRtcUnmanaged,
        LinkVariant::WebRtcManaged,
        LinkVariant::WebRtcDelegated,
        LinkVariant::Sandbox,
    ];

    fn make_link(variant: LinkVariant) -> LinkKind {
        match variant {
            LinkVariant::Loopback => LinkKind::Loopback,
            LinkVariant::RelayUnmanaged => LinkKind::Relay {
                managed: None,
                colo: Some("SJC".into()),
                country: Some("US".into()),
            },
            LinkVariant::RelayManaged => LinkKind::Relay {
                managed: Some(MANAGED_BINDING.into()),
                colo: Some("SJC".into()),
                country: Some("US".into()),
            },
            LinkVariant::RelayDelegated => LinkKind::Relay {
                managed: Some(DELEGATED_BINDING.into()),
                colo: None,
                country: None,
            },
            LinkVariant::WebRtcUnmanaged => LinkKind::WebRtc { managed: None },
            LinkVariant::WebRtcManaged => LinkKind::WebRtc {
                managed: Some(MANAGED_BINDING.into()),
            },
            LinkVariant::WebRtcDelegated => LinkKind::WebRtc {
                managed: Some(DELEGATED_BINDING.into()),
            },
            LinkVariant::Sandbox => LinkKind::Sandbox(Arc::new(Publication::for_test(
                SUB,
                vec!["svc:agent".into(), "tcp://127.0.0.1:8080".into()],
            ))),
        }
    }

    fn client(kind: &str) -> ClientInfo {
        ClientInfo {
            kind: kind.into(),
            version: "1.0.0".into(),
        }
    }

    fn claims(
        owner: bool,
        sub: &str,
        scope: &[&str],
        loopback_only: bool,
        managed_link: Option<&str>,
    ) -> TicketClaims {
        TicketClaims {
            owner,
            sub: sub.into(),
            scope: scope.iter().map(|s| (*s).into()).collect(),
            exp: 2000,
            access_exp: Some(5000),
            jti: "jti-1".into(),
            loopback_only,
            managed_link: managed_link.map(str::to_string),
        }
    }

    #[test]
    fn link_binding_helpers_enforce_port_range_and_prefixes() {
        assert_eq!(managed_link(SUB, 0), None);
        assert_eq!(managed_link(SUB, 16), None);
        assert_eq!(managed_link(SUB, 17), Some(format!("relay:{SUB}:17")));
        assert_eq!(managed_link(SUB, 127), Some(format!("relay:{SUB}:127")));
        assert_eq!(managed_link(SUB, 128), None);

        let delegated = delegated_link(DELEGATED_PIPE);
        assert_eq!(delegated, DELEGATED_BINDING);
        assert!(is_relay_link(&delegated));
        assert!(is_delegated_link(&delegated));

        assert!(is_relay_link(MANAGED_BINDING));
        assert!(!is_delegated_link(MANAGED_BINDING));
        assert!(!is_relay_link("loopback"));
        assert!(!is_delegated_link("loopback"));
    }

    #[test]
    fn validate_hello_checks_protocol_version_and_client_kind() {
        let cases = [
            ([2, 2], "web", Ok(())),
            ([2, 2], "cli", Ok(())),
            ([1, 2], "web", Ok(())),
            ([2, 3], "cli", Ok(())),
            ([1, 3], "web", Ok(())),
            (
                [1, 1],
                "web",
                Err(PolicyError::new(
                    "unsupported_version",
                    "No common protocol version",
                )),
            ),
            (
                [3, 4],
                "cli",
                Err(PolicyError::new(
                    "unsupported_version",
                    "No common protocol version",
                )),
            ),
            (
                [3, 1],
                "web",
                Err(PolicyError::new(
                    "unsupported_version",
                    "No common protocol version",
                )),
            ),
            (
                [2, 2],
                "mobile",
                Err(PolicyError::new("protocol_error", "Unknown client kind")),
            ),
            (
                [2, 2],
                "",
                Err(PolicyError::new("protocol_error", "Unknown client kind")),
            ),
            // Version check takes precedence over client kind check.
            (
                [1, 1],
                "unknown",
                Err(PolicyError::new(
                    "unsupported_version",
                    "No common protocol version",
                )),
            ),
        ];
        for (versions, kind, expected) in cases {
            assert_eq!(
                validate_hello(versions, &client(kind)),
                expected,
                "versions={versions:?} kind={kind}"
            );
        }
    }

    #[test]
    fn link_admission_matrix_covers_all_link_kinds_and_ticket_bindings() {
        #[derive(Clone, Copy, Debug)]
        enum TicketShape {
            General,
            LoopbackOnly,
            ManagedMatch,
            ManagedMismatch,
            DelegatedMatch,
            DelegatedMismatch,
            SandboxExact,
            SandboxLoopbackOnly,
            SandboxManagedLink,
            SandboxWrongSub,
            SandboxMultiScope,
            SandboxUnlistedTarget,
        }

        let build_claims = |shape: TicketShape, owner: bool| match shape {
            TicketShape::General => claims(owner, SUB, &[SCOPE_META], false, None),
            TicketShape::LoopbackOnly => claims(owner, SUB, &[SCOPE_META], true, None),
            TicketShape::ManagedMatch => {
                claims(owner, SUB, &[SCOPE_META], false, Some(MANAGED_BINDING))
            }
            TicketShape::ManagedMismatch => claims(
                owner,
                SUB,
                &[SCOPE_META],
                false,
                Some(OTHER_MANAGED_BINDING),
            ),
            TicketShape::DelegatedMatch => {
                claims(owner, SUB, &[SCOPE_TCP], false, Some(DELEGATED_BINDING))
            }
            TicketShape::DelegatedMismatch => claims(
                owner,
                SUB,
                &[SCOPE_TCP],
                false,
                Some(OTHER_DELEGATED_BINDING),
            ),
            TicketShape::SandboxExact => claims(owner, SUB, &["svc:agent"], false, None),
            TicketShape::SandboxLoopbackOnly => claims(owner, SUB, &["svc:agent"], true, None),
            TicketShape::SandboxManagedLink => {
                claims(owner, SUB, &["svc:agent"], false, Some(MANAGED_BINDING))
            }
            TicketShape::SandboxWrongSub => claims(owner, OTHER_SUB, &["svc:agent"], false, None),
            TicketShape::SandboxMultiScope => claims(
                owner,
                SUB,
                &["svc:agent", "tcp://127.0.0.1:8080"],
                false,
                None,
            ),
            TicketShape::SandboxUnlistedTarget => {
                claims(owner, SUB, &["tcp://127.0.0.1:9999"], false, None)
            }
        };

        let expected = |link: LinkVariant, shape: TicketShape| -> bool {
            match link {
                LinkVariant::Loopback => matches!(
                    shape,
                    TicketShape::General
                        | TicketShape::LoopbackOnly
                        | TicketShape::SandboxExact
                        | TicketShape::SandboxLoopbackOnly
                        | TicketShape::SandboxWrongSub
                        | TicketShape::SandboxMultiScope
                        | TicketShape::SandboxUnlistedTarget
                ),
                LinkVariant::RelayUnmanaged | LinkVariant::WebRtcUnmanaged => matches!(
                    shape,
                    TicketShape::General
                        | TicketShape::SandboxExact
                        | TicketShape::SandboxWrongSub
                        | TicketShape::SandboxMultiScope
                        | TicketShape::SandboxUnlistedTarget
                ),
                LinkVariant::RelayManaged | LinkVariant::WebRtcManaged => {
                    matches!(
                        shape,
                        TicketShape::ManagedMatch | TicketShape::SandboxManagedLink
                    )
                }
                LinkVariant::RelayDelegated | LinkVariant::WebRtcDelegated => {
                    matches!(shape, TicketShape::DelegatedMatch)
                }
                LinkVariant::Sandbox => matches!(shape, TicketShape::SandboxExact),
            }
        };

        let all_shapes = [
            TicketShape::General,
            TicketShape::LoopbackOnly,
            TicketShape::ManagedMatch,
            TicketShape::ManagedMismatch,
            TicketShape::DelegatedMatch,
            TicketShape::DelegatedMismatch,
            TicketShape::SandboxExact,
            TicketShape::SandboxLoopbackOnly,
            TicketShape::SandboxManagedLink,
            TicketShape::SandboxWrongSub,
            TicketShape::SandboxMultiScope,
            TicketShape::SandboxUnlistedTarget,
        ];

        for link_variant in ALL_LINKS {
            let link = make_link(link_variant);
            for shape in all_shapes {
                for owner in [false, true] {
                    let ticket = build_claims(shape, owner);
                    let want = expected(link_variant, shape);
                    assert_eq!(
                        link_accepts(&link, &ticket),
                        want,
                        "link={link_variant:?} shape={shape:?} owner={owner}"
                    );
                    for client_kind in ["web", "cli"] {
                        let admitted = SessionPolicy::admit(
                            link.clone(),
                            [2, 2],
                            ticket.clone(),
                            client(client_kind),
                        );
                        assert_eq!(
                            admitted.is_ok(),
                            want,
                            "admit link={link_variant:?} shape={shape:?} owner={owner} client={client_kind}"
                        );
                        if let Err(err) = admitted {
                            assert_eq!(err, PolicyError::new("ticket_invalid", LINK_ERROR));
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn advertised_services_filters_device_catalog_and_echoes_sandbox_scope() {
        let catalog = registry::services();

        let device = SessionPolicy::admit(
            make_link(LinkVariant::Loopback),
            [2, 2],
            claims(
                false,
                SUB,
                &[SCOPE_FS, SCOPE_META, "unknown:scope"],
                false,
                None,
            ),
            client("cli"),
        )
        .unwrap();
        assert_eq!(
            device.advertised_services(&catalog),
            vec![SCOPE_META.to_string(), SCOPE_FS.to_string()]
        );

        let sandbox = SessionPolicy::admit(
            make_link(LinkVariant::Sandbox),
            [2, 2],
            claims(false, SUB, &["svc:agent"], false, None),
            client("web"),
        )
        .unwrap();
        assert_eq!(
            sandbox.advertised_services(&catalog),
            vec!["svc:agent".to_string()]
        );
    }

    #[test]
    fn reauth_matrix_validates_subject_owner_link_and_preserves_access_deadline() {
        // 1. Valid renewal updates ticket_exp and preserves initial access_deadline.
        let mut policy = SessionPolicy::admit(
            make_link(LinkVariant::RelayManaged),
            [2, 2],
            claims(true, SUB, &[SCOPE_RESOURCES], false, Some(MANAGED_BINDING)),
            client("web"),
        )
        .unwrap();
        assert_eq!(policy.ticket_exp(), 2000);
        assert_eq!(policy.access_deadline(), Some(5000));

        let mut renewed = claims(
            true,
            SUB,
            &[SCOPE_RESOURCES, SCOPE_META],
            false,
            Some(MANAGED_BINDING),
        );
        renewed.exp = 2600;
        renewed.access_exp = Some(9999);
        assert_eq!(policy.apply_reauth(renewed), Ok(2600));
        assert_eq!(policy.ticket_exp(), 2600);
        assert_eq!(policy.access_deadline(), Some(5000));
        assert!(policy.claims().allows(SCOPE_META));

        // 2. Rejected renewals leave active claims unchanged.
        let rejections = [
            (
                "subject changed",
                claims(
                    true,
                    OTHER_SUB,
                    &[SCOPE_RESOURCES],
                    false,
                    Some(MANAGED_BINDING),
                ),
                PolicyError::new("ticket_invalid", "Ticket subject changed"),
            ),
            (
                "owner downgraded",
                claims(false, SUB, &[SCOPE_RESOURCES], false, Some(MANAGED_BINDING)),
                PolicyError::new("ticket_invalid", "Ticket subject changed"),
            ),
            (
                "wrong managed binding",
                claims(
                    true,
                    SUB,
                    &[SCOPE_RESOURCES],
                    false,
                    Some(OTHER_MANAGED_BINDING),
                ),
                PolicyError::new("ticket_invalid", LINK_ERROR),
            ),
            (
                "unmanaged ticket on managed relay",
                claims(true, SUB, &[SCOPE_RESOURCES], false, None),
                PolicyError::new("ticket_invalid", LINK_ERROR),
            ),
            (
                "loopback-only ticket on managed relay",
                claims(true, SUB, &[SCOPE_RESOURCES], true, Some(MANAGED_BINDING)),
                PolicyError::new("ticket_invalid", LINK_ERROR),
            ),
            (
                "delegated ticket on managed relay",
                claims(
                    true,
                    SUB,
                    &[SCOPE_RESOURCES],
                    false,
                    Some(DELEGATED_BINDING),
                ),
                PolicyError::new("ticket_invalid", LINK_ERROR),
            ),
        ];
        for (name, next, expected) in rejections {
            assert_eq!(policy.apply_reauth(next), Err(expected), "{name}");
            assert_eq!(policy.ticket_exp(), 2600, "{name} must keep prior claims");
            assert!(
                policy.claims().allows(SCOPE_META),
                "{name} must keep prior scope"
            );
        }

        // 3. Non-owner cannot escalate to owner on reauth.
        let mut agent = SessionPolicy::admit(
            make_link(LinkVariant::Loopback),
            [2, 2],
            claims(false, SUB, &[SCOPE_FS], true, None),
            client("cli"),
        )
        .unwrap();
        assert_eq!(
            agent.apply_reauth(claims(true, SUB, &[SCOPE_FS], true, None)),
            Err(PolicyError::new("ticket_invalid", "Ticket subject changed"))
        );

        // 4. Sandbox reauth enforces publication target & single-scope constraints.
        let mut sandbox = SessionPolicy::admit(
            make_link(LinkVariant::Sandbox),
            [2, 2],
            claims(false, SUB, &["svc:agent"], false, None),
            client("web"),
        )
        .unwrap();
        let mut valid_sandbox_next = claims(false, SUB, &["tcp://127.0.0.1:8080"], false, None);
        valid_sandbox_next.exp = 2900;
        assert_eq!(sandbox.apply_reauth(valid_sandbox_next), Ok(2900));
        assert_eq!(
            sandbox.apply_reauth(claims(false, SUB, &["tcp://127.0.0.1:9999"], false, None)),
            Err(PolicyError::new("ticket_invalid", LINK_ERROR))
        );
        assert_eq!(
            sandbox.apply_reauth(claims(
                false,
                SUB,
                &["svc:agent", "tcp://127.0.0.1:8080"],
                false,
                None
            )),
            Err(PolicyError::new("ticket_invalid", LINK_ERROR))
        );
    }

    #[test]
    fn target_authorization_matrix_covers_device_and_sandbox_rules() {
        struct Case {
            name: &'static str,
            link: LinkVariant,
            client_kind: &'static str,
            owner: bool,
            loopback_only: bool,
            managed_link: Option<&'static str>,
            scope: &'static [&'static str],
            raw_target: &'static str,
            draining: bool,
            now: u64,
            expected_code: Option<&'static str>,
        }

        let cases = [
            // Precedence: draining > expired > target parse/policy.
            Case {
                name: "draining rejects before expiry or scope",
                link: LinkVariant::Loopback,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_META],
                raw_target: "svc:unknown",
                draining: true,
                now: 3000,
                expected_code: Some("going_away"),
            },
            Case {
                name: "expired at exact boundary exp == now",
                link: LinkVariant::Loopback,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_META],
                raw_target: "svc:meta",
                draining: false,
                now: 2000,
                expected_code: Some("unauthorized"),
            },
            Case {
                name: "expired past exp",
                link: LinkVariant::Loopback,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_META],
                raw_target: "svc:meta",
                draining: false,
                now: 2001,
                expected_code: Some("unauthorized"),
            },
            Case {
                name: "unknown device target refused",
                link: LinkVariant::Loopback,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_META],
                raw_target: "svc:bogus",
                draining: false,
                now: 1999,
                expected_code: Some("refused"),
            },
            // Ordinary services for web & cli.
            Case {
                name: "web allowed svc:resources",
                link: LinkVariant::RelayUnmanaged,
                client_kind: "web",
                owner: true,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_RESOURCES],
                raw_target: "svc:resources",
                draining: false,
                now: 1500,
                expected_code: None,
            },
            Case {
                name: "web allowed svc:meta and svc:fs",
                link: LinkVariant::WebRtcUnmanaged,
                client_kind: "web",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_META, SCOPE_FS],
                raw_target: "svc:fs",
                draining: false,
                now: 1500,
                expected_code: None,
            },
            Case {
                name: "missing scope denied",
                link: LinkVariant::Loopback,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_META],
                raw_target: "svc:fs",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            // svc:exec & tcp browser restrictions.
            Case {
                name: "cli allowed svc:exec",
                link: LinkVariant::RelayUnmanaged,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_EXEC],
                raw_target: "svc:exec",
                draining: false,
                now: 1500,
                expected_code: None,
            },
            Case {
                name: "web denied svc:exec even with scope",
                link: LinkVariant::RelayUnmanaged,
                client_kind: "web",
                owner: true,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_EXEC],
                raw_target: "svc:exec",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            Case {
                name: "web denied tcp even with scope",
                link: LinkVariant::Loopback,
                client_kind: "web",
                owner: true,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_TCP],
                raw_target: "tcp://127.0.0.1:8080",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            Case {
                name: "non-delegated cli allowed remote tcp host",
                link: LinkVariant::RelayUnmanaged,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_TCP],
                raw_target: "tcp://printer.local:80",
                draining: false,
                now: 1500,
                expected_code: None,
            },
            // Delegated TCP loopback IP restrictions.
            Case {
                name: "delegated cli allowed ipv4 loopback",
                link: LinkVariant::RelayDelegated,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: Some(DELEGATED_BINDING),
                scope: &[SCOPE_TCP],
                raw_target: "tcp://127.0.0.1:5432",
                draining: false,
                now: 1500,
                expected_code: None,
            },
            Case {
                name: "delegated cli allowed ipv6 loopback",
                link: LinkVariant::WebRtcDelegated,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: Some(DELEGATED_BINDING),
                scope: &[SCOPE_TCP],
                raw_target: "tcp://[::1]:5432",
                draining: false,
                now: 1500,
                expected_code: None,
            },
            Case {
                name: "delegated cli denied private ip",
                link: LinkVariant::RelayDelegated,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: Some(DELEGATED_BINDING),
                scope: &[SCOPE_TCP],
                raw_target: "tcp://10.0.0.1:80",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            Case {
                name: "delegated cli denied localhost hostname",
                link: LinkVariant::RelayDelegated,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: Some(DELEGATED_BINDING),
                scope: &[SCOPE_TCP],
                raw_target: "tcp://localhost:8080",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            // svc:terminal dedicated ticket & owner/client rules.
            Case {
                name: "terminal allowed for web owner dedicated ticket",
                link: LinkVariant::RelayManaged,
                client_kind: "web",
                owner: true,
                loopback_only: false,
                managed_link: Some(MANAGED_BINDING),
                scope: &[SCOPE_TERMINAL],
                raw_target: "svc:terminal",
                draining: false,
                now: 1500,
                expected_code: None,
            },
            Case {
                name: "terminal allowed for cli non-owner dedicated ticket",
                link: LinkVariant::RelayUnmanaged,
                client_kind: "cli",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_TERMINAL],
                raw_target: "svc:terminal",
                draining: false,
                now: 1500,
                expected_code: None,
            },
            Case {
                name: "terminal denied for web non-owner",
                link: LinkVariant::RelayUnmanaged,
                client_kind: "web",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_TERMINAL],
                raw_target: "svc:terminal",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            Case {
                name: "terminal denied for cli owner",
                link: LinkVariant::RelayUnmanaged,
                client_kind: "cli",
                owner: true,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_TERMINAL],
                raw_target: "svc:terminal",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            Case {
                name: "terminal denied for multi-scope ticket",
                link: LinkVariant::RelayUnmanaged,
                client_kind: "web",
                owner: true,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_TERMINAL, SCOPE_META],
                raw_target: "svc:terminal",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            Case {
                name: "terminal denied for loopback-only ticket",
                link: LinkVariant::Loopback,
                client_kind: "web",
                owner: true,
                loopback_only: true,
                managed_link: None,
                scope: &[SCOPE_TERMINAL],
                raw_target: "svc:terminal",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            // svc:vnc dedicated web ticket rules.
            Case {
                name: "vnc allowed for web dedicated non-loopback ticket",
                link: LinkVariant::WebRtcUnmanaged,
                client_kind: "web",
                owner: true,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_VNC],
                raw_target: "svc:vnc",
                draining: false,
                now: 1500,
                expected_code: None,
            },
            Case {
                name: "vnc denied for cli client",
                link: LinkVariant::WebRtcUnmanaged,
                client_kind: "cli",
                owner: true,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_VNC],
                raw_target: "svc:vnc",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            Case {
                name: "vnc denied for loopback-only ticket",
                link: LinkVariant::Loopback,
                client_kind: "web",
                owner: true,
                loopback_only: true,
                managed_link: None,
                scope: &[SCOPE_VNC],
                raw_target: "svc:vnc",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            Case {
                name: "vnc denied for multi-scope ticket",
                link: LinkVariant::RelayUnmanaged,
                client_kind: "web",
                owner: true,
                loopback_only: false,
                managed_link: None,
                scope: &[SCOPE_VNC, SCOPE_META],
                raw_target: "svc:vnc",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            // Sandbox stream admission.
            Case {
                name: "sandbox allowed exact registered target",
                link: LinkVariant::Sandbox,
                client_kind: "web",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &["svc:agent"],
                raw_target: "svc:agent",
                draining: false,
                now: 1500,
                expected_code: None,
            },
            Case {
                name: "sandbox denied different registered target outside ticket scope",
                link: LinkVariant::Sandbox,
                client_kind: "web",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &["svc:agent"],
                raw_target: "tcp://127.0.0.1:8080",
                draining: false,
                now: 1500,
                expected_code: Some("policy_denied"),
            },
            Case {
                name: "sandbox draining returns going_away",
                link: LinkVariant::Sandbox,
                client_kind: "web",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &["svc:agent"],
                raw_target: "svc:agent",
                draining: true,
                now: 1500,
                expected_code: Some("going_away"),
            },
            Case {
                name: "sandbox expired returns unauthorized",
                link: LinkVariant::Sandbox,
                client_kind: "web",
                owner: false,
                loopback_only: false,
                managed_link: None,
                scope: &["svc:agent"],
                raw_target: "svc:agent",
                draining: false,
                now: 2000,
                expected_code: Some("unauthorized"),
            },
        ];

        for case in cases {
            let policy = SessionPolicy::admit(
                make_link(case.link),
                [2, 2],
                claims(
                    case.owner,
                    SUB,
                    case.scope,
                    case.loopback_only,
                    case.managed_link,
                ),
                client(case.client_kind),
            )
            .unwrap_or_else(|err| panic!("{}: unexpected admit failure: {err:?}", case.name));

            let result = policy.authorize_stream(case.raw_target, case.draining, case.now);
            match case.expected_code {
                None => assert!(result.is_ok(), "{}: expected Ok, got {result:?}", case.name),
                Some(code) => {
                    let err =
                        result.expect_err(&format!("{}: expected Err({code}), got Ok", case.name));
                    assert_eq!(err.code, code, "{}", case.name);
                }
            }
        }
    }

    #[test]
    fn http_scope_authorization_matrix_checks_scope_before_link() {
        let managed_ticket = claims(true, SUB, &[SCOPE_RESOURCES], false, Some(MANAGED_BINDING));
        let loopback_ticket = claims(false, SUB, &[SCOPE_META], true, None);
        let remote_ticket = claims(false, SUB, &[SCOPE_META], false, None);

        // Wrong scope fails with scope message even when link also mismatches.
        assert_eq!(
            authorize_http_scope(
                &make_link(LinkVariant::Loopback),
                &managed_ticket,
                SCOPE_META
            ),
            Err(PolicyError::new(
                "policy_denied",
                "Ticket scope does not allow this service",
            ))
        );
        // Matching scope with wrong link fails with link message.
        assert_eq!(
            authorize_http_scope(
                &make_link(LinkVariant::Loopback),
                &managed_ticket,
                SCOPE_RESOURCES
            ),
            Err(PolicyError::new(
                "policy_denied",
                "Ticket belongs to another link",
            ))
        );
        for remote in [LinkVariant::RelayUnmanaged, LinkVariant::WebRtcUnmanaged] {
            assert_eq!(
                authorize_http_scope(&make_link(remote), &loopback_ticket, SCOPE_META),
                Err(PolicyError::new(
                    "policy_denied",
                    "Ticket belongs to another link",
                )),
                "{remote:?}"
            );
            assert_eq!(
                authorize_http_scope(&make_link(remote), &remote_ticket, SCOPE_META),
                Ok(()),
                "{remote:?}"
            );
        }
        assert_eq!(
            authorize_http_scope(
                &make_link(LinkVariant::Loopback),
                &loopback_ticket,
                SCOPE_META
            ),
            Ok(())
        );
        assert_eq!(
            authorize_http_scope(
                &make_link(LinkVariant::RelayManaged),
                &managed_ticket,
                SCOPE_RESOURCES
            ),
            Ok(())
        );
        assert_eq!(
            authorize_http_scope(
                &make_link(LinkVariant::WebRtcManaged),
                &managed_ticket,
                SCOPE_RESOURCES
            ),
            Ok(())
        );
        let delegated_ticket = claims(false, SUB, &[SCOPE_META], false, Some(DELEGATED_BINDING));
        for delegated in [LinkVariant::RelayDelegated, LinkVariant::WebRtcDelegated] {
            assert_eq!(
                authorize_http_scope(&make_link(delegated), &delegated_ticket, SCOPE_META),
                Ok(()),
                "{delegated:?}"
            );
            assert_eq!(
                authorize_http_scope(&make_link(delegated), &remote_ticket, SCOPE_META),
                Err(PolicyError::new(
                    "policy_denied",
                    "Ticket belongs to another link",
                )),
                "{delegated:?}"
            );
        }
        let sandbox_ticket = claims(false, SUB, &["svc:agent"], false, None);
        assert_eq!(
            authorize_http_scope(
                &make_link(LinkVariant::Sandbox),
                &sandbox_ticket,
                "svc:agent"
            ),
            Ok(())
        );
        assert_eq!(
            authorize_http_scope(&make_link(LinkVariant::Sandbox), &remote_ticket, SCOPE_META),
            Err(PolicyError::new(
                "policy_denied",
                "Ticket belongs to another link",
            ))
        );
    }

    #[test]
    fn revocation_reactivity_matrix_covers_all_links_clients_owners_and_events() {
        for link_variant in ALL_LINKS {
            let link = make_link(link_variant);
            let (managed_binding, scope) = match link_variant {
                LinkVariant::Loopback
                | LinkVariant::RelayUnmanaged
                | LinkVariant::WebRtcUnmanaged => (None, &[SCOPE_META][..]),
                LinkVariant::RelayManaged | LinkVariant::WebRtcManaged => {
                    (Some(MANAGED_BINDING), &[SCOPE_META][..])
                }
                LinkVariant::RelayDelegated | LinkVariant::WebRtcDelegated => {
                    (Some(DELEGATED_BINDING), &[SCOPE_TCP][..])
                }
                LinkVariant::Sandbox => (None, &["svc:agent"][..]),
            };
            let is_delegated = managed_binding.is_some_and(is_delegated_link);

            for client_kind in ["web", "cli"] {
                for owner in [false, true] {
                    let ticket = claims(owner, SUB, scope, false, managed_binding);
                    let policy =
                        SessionPolicy::admit(link.clone(), [2, 2], ticket, client(client_kind))
                            .unwrap();

                    // Broad AccessRevoked closes every session.
                    assert!(
                        policy.should_close_on(RevocationEvent::AccessRevoked),
                        "AccessRevoked must close link={link_variant:?} client={client_kind} owner={owner}"
                    );

                    // AgentAccessRevoked closes only non-owner, non-delegated sessions,
                    // independent of client kind (`web` vs `cli`).
                    let expect_agent_close = !owner && !is_delegated;
                    assert_eq!(
                        policy.should_close_on(RevocationEvent::AgentAccessRevoked),
                        expect_agent_close,
                        "AgentAccessRevoked link={link_variant:?} client={client_kind} owner={owner} delegated={is_delegated}"
                    );
                }
            }
        }
    }
}
