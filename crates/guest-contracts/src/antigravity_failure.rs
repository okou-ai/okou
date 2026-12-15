//! Content-free evidence retained from one selected Antigravity terminal failure.

use serde::{Deserialize, Serialize};

/// Bounded metadata from the selected Antigravity RPC error or terminal notice.
///
/// Never carries raw provider messages, model identifiers, or external payloads.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AntigravityFailureEvidence {
    /// Channel through which Antigravity reported the selected terminal failure.
    pub source_kind: AntigravityFailureSourceKind,
    /// Allowlisted ACP JSON-RPC method whose error response caused the failure.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rpc_method: Option<AntigravityRpcMethod>,
    /// Integer JSON-RPC error code returned by the peer, when available.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rpc_code: Option<i64>,
    /// Allowlisted structural shape of the terminal notice, when notice-derived.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub notice_kind: Option<AntigravityNoticeKind>,
    /// Valid HTTP error status (`400..=599`) parsed from the selected error, when present.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub http_status: Option<u16>,
}

/// Channel through which Antigravity reported a terminal failure.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AntigravityFailureSourceKind {
    /// JSON-RPC error response to an ACP request.
    RpcError,
    /// Framed `"\n⚠ ..."` terminal notice emitted in assistant text.
    FramedNotice,
    /// Unframed standalone `"⚠ ..."` quota or credit notice emitted in assistant text.
    StandaloneNotice,
}

impl AntigravityFailureSourceKind {
    /// Fixed telemetry spelling of the failure source kind.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::RpcError => "rpc_error",
            Self::FramedNotice => "framed_notice",
            Self::StandaloneNotice => "standalone_notice",
        }
    }
}

/// Allowlisted ACP JSON-RPC methods invoked by the Guest Antigravity backend.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AntigravityRpcMethod {
    /// `initialize` handshake request.
    Initialize,
    /// `session/new` request.
    SessionNew,
    /// `session/resume` request.
    SessionResume,
    /// `session/set_mode` request.
    SessionSetMode,
    /// `session/set_config_option` request.
    SessionSetConfigOption,
    /// `session/prompt` request.
    SessionPrompt,
    /// `session/close` request.
    SessionClose,
    /// Any other ACP method name outside the fixed allowlist.
    Other,
}

impl AntigravityRpcMethod {
    /// Map a raw ACP JSON-RPC method string onto the fixed allowlist.
    #[must_use]
    pub fn from_method(method: &str) -> Self {
        match method {
            "initialize" => Self::Initialize,
            "session/new" => Self::SessionNew,
            "session/resume" => Self::SessionResume,
            "session/set_mode" => Self::SessionSetMode,
            "session/set_config_option" => Self::SessionSetConfigOption,
            "session/prompt" => Self::SessionPrompt,
            "session/close" => Self::SessionClose,
            _ => Self::Other,
        }
    }

    /// Fixed telemetry spelling of the ACP method.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Initialize => "initialize",
            Self::SessionNew => "session_new",
            Self::SessionResume => "session_resume",
            Self::SessionSetMode => "session_set_mode",
            Self::SessionSetConfigOption => "session_set_config_option",
            Self::SessionPrompt => "session_prompt",
            Self::SessionClose => "session_close",
            Self::Other => "other",
        }
    }
}

/// Allowlisted structural shape of an Antigravity terminal notice.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AntigravityNoticeKind {
    /// Exact `"Verification Required"` notice.
    VerificationRequired,
    /// Exact `"executor is not idle"` notice.
    ExecutorNotIdle,
    /// Pre-invocation hook stop notice.
    PreInvocationHook,
    /// High-traffic overload notice (optionally wrapping an HTTP error).
    HighTraffic,
    /// Structured upstream HTTP error (`Error NNN`, gRPC `(code NNN)`, or `request failed (code NNN)`).
    HttpError,
    /// Subscription quota or AI credits exhaustion notice.
    QuotaOrCredit,
    /// Authentication expiration notice.
    AuthExpired,
    /// `"A response attempt was discarded ..."` stream stop notice.
    ResponseDiscarded,
    /// `"A response attempt was blocked ..."` safety/policy notice.
    ResponseBlocked,
    /// `"failed to <action>: ..."` notice without a more specific inner shape.
    FailedTo,
    /// Wrapped executor error notice without a more specific inner shape.
    ExecutorError,
}

impl AntigravityNoticeKind {
    /// Fixed telemetry spelling of the notice shape.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::VerificationRequired => "verification_required",
            Self::ExecutorNotIdle => "executor_not_idle",
            Self::PreInvocationHook => "pre_invocation_hook",
            Self::HighTraffic => "high_traffic",
            Self::HttpError => "http_error",
            Self::QuotaOrCredit => "quota_or_credit",
            Self::AuthExpired => "auth_expired",
            Self::ResponseDiscarded => "response_discarded",
            Self::ResponseBlocked => "response_blocked",
            Self::FailedTo => "failed_to",
            Self::ExecutorError => "executor_error",
        }
    }
}

#[cfg(test)]
mod tests;
