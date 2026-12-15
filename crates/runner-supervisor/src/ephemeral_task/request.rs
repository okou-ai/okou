use std::collections::BTreeMap;

use api_contracts::generated::types::runners::ephemeral_tasks::{Request, RequestEgressRule};
use guest_contracts::ephemeral_exec::{
    EphemeralExecCapture, EphemeralExecInputFile, EphemeralExecRequest,
    decode_ephemeral_exec_inputs,
};
use hyper::header::HeaderName;
use runner_network::proxy::{EphemeralEgressRule, EphemeralEgressScheme, MitmEphemeralControl};
use runner_types::{firewall_hostname_policy, types::valid_ephemeral_egress_path};
use uuid::Uuid;

use super::REGISTRATION_GRACE_MS;

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum PreflightError {
    Invalid,
    TooLarge,
}

pub(crate) struct PreparedRequest {
    pub(super) task_id: Uuid,
    pub(super) timeout_ms: u32,
    pub(super) guest_stdin: Vec<u8>,
    // Separate host-only credentials from the fully encoded Guest request.
    pub(super) rules: Vec<EphemeralEgressRule>,
    pub(super) observation_token: Option<api_contracts::SecretUtf8Text<2048>>,
}

impl PreparedRequest {
    pub(crate) fn task_id(&self) -> Uuid {
        self.task_id
    }

    pub(crate) fn prepare(request: Request) -> Result<Self, PreflightError> {
        let task_id = Uuid::parse_str(&request.task_id).map_err(|_| PreflightError::Invalid)?;
        if task_id
            .as_hyphenated()
            .encode_lower(&mut Uuid::encode_buffer())
            != request.task_id.as_str()
        {
            return Err(PreflightError::Invalid);
        }
        let mut capture = EphemeralExecCapture::default();
        if let Some(requested) = request.capture {
            if let Some(limit) = requested.stdout_max_bytes {
                capture.stdout_max_bytes = limit as usize;
            }
            if let Some(limit) = requested.stderr_max_bytes {
                capture.stderr_max_bytes = limit as usize;
            }
            capture.files = requested.files.unwrap_or_default();
        }
        let guest = EphemeralExecRequest {
            task_id,
            timeout_ms: request.limits.timeout_ms,
            argv: request.workload.argv,
            env: request.workload.env.unwrap_or_default(),
            files: request
                .workload
                .files
                .unwrap_or_default()
                .into_iter()
                .map(|file| EphemeralExecInputFile {
                    path: file.path,
                    content_base64: file.content_base64,
                    mode: file.mode,
                })
                .collect(),
            capture,
        };
        guest.validate().map_err(|_| PreflightError::Invalid)?;
        let guest_stdin = serde_json::to_vec(&guest).map_err(|_| PreflightError::Invalid)?;
        if guest_stdin.len() > guest_control_proto::MAX_EXEC_STDIN_BYTES {
            return Err(PreflightError::TooLarge);
        }
        decode_ephemeral_exec_inputs(&guest.files).map_err(|_| PreflightError::Invalid)?;
        let timeout_ms = guest.timeout_ms as u32;

        let (raw_rules, observation_token) = match request.egress {
            Some(egress) => (egress.rules, egress.observation_token),
            None => (Vec::new(), None),
        };
        if let Some(token) = observation_token.as_ref() {
            let raw = token.expose();
            if raw.is_empty() || !raw.bytes().all(|byte| (b'!'..=b'~').contains(&byte)) {
                return Err(PreflightError::Invalid);
            }
        }
        if raw_rules.len() > 16 {
            return Err(PreflightError::Invalid);
        }
        let rules = raw_rules
            .into_iter()
            .map(prepare_rule)
            .collect::<Result<Vec<_>, _>>()?;
        if !MitmEphemeralControl::registration_fits_frame(
            timeout_ms + REGISTRATION_GRACE_MS,
            &rules,
            observation_token
                .as_ref()
                .map(api_contracts::SecretUtf8Text::expose),
        ) {
            return Err(PreflightError::TooLarge);
        }
        Ok(Self {
            task_id,
            timeout_ms,
            guest_stdin,
            rules,
            observation_token,
        })
    }
}

fn prepare_rule(rule: RequestEgressRule) -> Result<EphemeralEgressRule, PreflightError> {
    if rule.path_prefixes.as_ref().is_some_and(Vec::is_empty)
        || rule.exact_paths.as_ref().is_some_and(Vec::is_empty)
    {
        return Err(PreflightError::Invalid);
    }
    let path_prefixes = rule.path_prefixes.unwrap_or_default();
    let exact_paths = rule.exact_paths.unwrap_or_default();
    if !firewall_hostname_policy::is_canonical_dns_hostname(&rule.host)
        || rule.port == Some(0)
        || rule.methods.is_empty()
        || rule.methods.iter().any(|method| {
            method.len() > 32
                || method.bytes().any(|byte| byte.is_ascii_lowercase())
                || HeaderName::from_bytes(method.as_bytes()).is_err()
                || matches!(method.as_str(), "CONNECT" | "TRACE" | "TRACK")
        })
        || (path_prefixes.is_empty() && exact_paths.is_empty())
        || !path_prefixes
            .iter()
            .all(|path| valid_ephemeral_egress_path(path))
        || !exact_paths
            .iter()
            .all(|path| valid_ephemeral_egress_path(path))
    {
        return Err(PreflightError::Invalid);
    }

    let mut inject_headers = BTreeMap::new();
    for (name, value) in rule.inject_headers.unwrap_or_default() {
        let canonical = allowed_header(&name).ok_or(PreflightError::Invalid)?;
        if !value
            .expose()
            .bytes()
            .all(|byte| byte == b'\t' || (b' '..=b'~').contains(&byte))
            || inject_headers
                .insert(canonical, value.into_zeroizing())
                .is_some()
        {
            return Err(PreflightError::Invalid);
        }
    }
    let strip_headers = rule.strip_headers.unwrap_or_default();
    if strip_headers
        .iter()
        .any(|name| allowed_header(name).is_none())
    {
        return Err(PreflightError::Invalid);
    }

    Ok(EphemeralEgressRule {
        scheme: EphemeralEgressScheme::Https,
        host: rule.host,
        port: rule.port,
        methods: rule.methods,
        path_prefixes,
        exact_paths,
        inject_headers,
        strip_headers,
    })
}

fn allowed_header(name: &str) -> Option<String> {
    let name = HeaderName::from_bytes(name.as_bytes()).ok()?;
    if matches!(
        name.as_str(),
        "host"
            | "connection"
            | "content-length"
            | "expect"
            | "keep-alive"
            | "proxy-authenticate"
            | "proxy-authorization"
            | "proxy-connection"
            | "te"
            | "trailer"
            | "transfer-encoding"
            | "upgrade"
            | "x-http-method-override"
            | "x-method-override"
            | "x-http-method"
    ) {
        return None;
    }
    Some(name.as_str().to_owned())
}
