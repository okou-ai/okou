use std::fmt;

use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Clone, Copy, Debug, Default)]
enum ErrorOrigin {
    #[default]
    Provider,
    Local,
    RequestTimeout,
    InvalidResponse,
    TransportError,
}

/// A CDP error returned on the same channel as the corresponding request.
#[derive(Clone, Debug, Deserialize, Serialize, thiserror::Error)]
#[error("Browser protocol operation failed (code {code})")]
pub struct ProtocolError {
    pub code: i64,
    pub message: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub data: Option<Value>,
    #[serde(skip)]
    origin: ErrorOrigin,
}

impl ProtocolError {
    pub(crate) fn synthetic(code: i64, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
            data: None,
            origin: ErrorOrigin::Local,
        }
    }

    pub(crate) fn scoped(message: impl Into<String>) -> Self {
        Self::synthetic(-32000, message)
    }

    pub(crate) fn cdp_failure_reason(&self) -> ExtensionFailureReason {
        match self.origin {
            ErrorOrigin::Provider => ExtensionFailureReason::CdpRequestFailed {
                code: Some(self.code),
            },
            ErrorOrigin::Local => ExtensionFailureReason::CdpRequestFailed { code: None },
            ErrorOrigin::RequestTimeout => ExtensionFailureReason::CdpRequestTimeout,
            ErrorOrigin::InvalidResponse => ExtensionFailureReason::CdpInvalidResponse,
            ErrorOrigin::TransportError => ExtensionFailureReason::CdpTransportError,
        }
    }

    pub(crate) fn unconfirmed() -> Self {
        Self::scoped("Scoped Browser operation could not be confirmed; inspect before retrying")
    }

    pub(crate) fn request_timeout() -> Self {
        Self {
            origin: ErrorOrigin::RequestTimeout,
            ..Self::unconfirmed()
        }
    }

    pub(crate) fn invalid_response() -> Self {
        Self {
            origin: ErrorOrigin::InvalidResponse,
            ..Self::unconfirmed()
        }
    }

    pub(crate) fn transport_error() -> Self {
        Self {
            origin: ErrorOrigin::TransportError,
            ..Self::unconfirmed()
        }
    }

    pub(crate) fn unavailable_target() -> Self {
        Self::scoped(
            "The target is unavailable in this chat's Browser connection; get current targets from this connection",
        )
    }

    pub(crate) fn unavailable_session() -> Self {
        Self::scoped(
            "The session is unavailable in this chat's Browser connection; attach to a current target before sending session commands",
        )
    }
}

/// Startup phase where extension initialization or lifecycle aborted.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ExtensionStartupStage {
    AttachBrowser,
    DiscoverTargets,
    ListTargets,
    ObserveReadiness,
    WakeExtension,
    WaitWorker,
    AttachWorker,
    EnableRuntime,
    BindEvents,
    Hello,
    WindowScope,
}

impl ExtensionStartupStage {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::AttachBrowser => "attach-browser",
            Self::DiscoverTargets => "discover-targets",
            Self::ListTargets => "list-targets",
            Self::ObserveReadiness => "observe-readiness",
            Self::WakeExtension => "wake-extension",
            Self::WaitWorker => "wait-worker",
            Self::AttachWorker => "attach-worker",
            Self::EnableRuntime => "enable-runtime",
            Self::BindEvents => "bind-events",
            Self::Hello => "hello",
            Self::WindowScope => "window-scope",
        }
    }
}

/// Safe causal classification for [`ProxyStartupError::ExtensionUnavailable`].
/// Never contains provider URLs, credentials, target/session IDs, or raw CDP error text.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ExtensionFailureReason {
    CdpRequestFailed { code: Option<i64> },
    CdpRequestTimeout,
    CdpInvalidResponse,
    CdpConnectionClosed,
    CdpTransportError,
    ReadinessTimeout,
    WorkerUnobserved,
    BridgeMissing,
    ProtocolMismatch,
    CapabilityMissing,
    NativeException,
    NativeOperationFailed,
    InvalidResponse,
    BrowserSessionDetached,
    WorkerCrashed,
    WorkerDetached,
    WorkerContextCleared,
    WorkerTargetDestroyed,
    WorkerSessionDetached,
    WorkerTargetReplaced,
    BindingMalformed,
    BootstrapEventOverflow,
    EpochChanged,
    SequenceGap,
    ResponseSequenceAhead,
}

impl ExtensionFailureReason {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::CdpRequestFailed { .. } => "cdp-request-failed",
            Self::CdpRequestTimeout => "cdp-request-timeout",
            Self::CdpInvalidResponse => "cdp-invalid-response",
            Self::CdpConnectionClosed => "cdp-connection-closed",
            Self::CdpTransportError => "cdp-transport-error",
            Self::ReadinessTimeout => "worker-readiness-timeout",
            Self::WorkerUnobserved => "worker-unobserved",
            Self::BridgeMissing => "bridge-missing",
            Self::ProtocolMismatch => "protocol-mismatch",
            Self::CapabilityMissing => "capability-missing",
            Self::NativeException => "native-exception",
            Self::NativeOperationFailed => "native-operation-failed",
            Self::InvalidResponse => "invalid-response",
            Self::BrowserSessionDetached => "browser-session-detached",
            Self::WorkerCrashed => "worker-crashed",
            Self::WorkerDetached => "worker-detached",
            Self::WorkerContextCleared => "worker-context-cleared",
            Self::WorkerTargetDestroyed => "worker-target-destroyed",
            Self::WorkerSessionDetached => "worker-session-detached",
            Self::WorkerTargetReplaced => "worker-target-replaced",
            Self::BindingMalformed => "binding-malformed",
            Self::BootstrapEventOverflow => "bootstrap-event-overflow",
            Self::EpochChanged => "epoch-changed",
            Self::SequenceGap => "sequence-gap",
            Self::ResponseSequenceAhead => "response-sequence-ahead",
        }
    }

    pub const fn cdp_code(self) -> Option<i64> {
        match self {
            Self::CdpRequestFailed { code } => code,
            _ => None,
        }
    }
}

/// Safe startup attribution for an unavailable extension bridge.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ExtensionStartupDiagnostic {
    pub stage: ExtensionStartupStage,
    pub reason: ExtensionFailureReason,
}

impl fmt::Display for ExtensionStartupDiagnostic {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "stage={}, detail={}",
            self.stage.as_str(),
            self.reason.as_str()
        )?;
        if let Some(code) = self.reason.cdp_code() {
            write!(f, ", cdp_code={code}")?;
        }
        Ok(())
    }
}

/// Safe startup failures. Provider URLs, credentials, and raw CDP text stay private.
#[derive(Clone, Copy, Debug, PartialEq, Eq, thiserror::Error)]
pub enum ProxyStartupError {
    #[error("Browser proxy startup was cancelled")]
    Cancelled,
    #[error("Browser control connection unavailable")]
    UpstreamUnavailable,
    #[error("Browser extension bridge unavailable ({0})")]
    ExtensionUnavailable(ExtensionStartupDiagnostic),
    #[error("Assigned Browser window is unavailable")]
    WindowUnavailable,
    #[error("Browser proxy limits are invalid")]
    InvalidLimits,
}
