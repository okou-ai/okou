use serde::{Deserialize, Serialize};
use serde_json::Value;

/// A CDP error returned on the same channel as the corresponding request.
#[derive(Clone, Debug, Deserialize, Serialize, thiserror::Error)]
#[error("Browser protocol operation failed (code {code})")]
pub struct ProtocolError {
    pub code: i64,
    pub message: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub data: Option<Value>,
}

impl ProtocolError {
    pub(crate) fn scoped(message: impl Into<String>) -> Self {
        Self {
            code: -32000,
            message: message.into(),
            data: None,
        }
    }

    pub(crate) fn unconfirmed() -> Self {
        Self::scoped("Scoped Browser operation could not be confirmed; inspect before retrying")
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

/// Safe startup failures. Provider URLs, credentials, and raw CDP text stay private.
#[derive(Clone, Copy, Debug, PartialEq, Eq, thiserror::Error)]
pub enum ProxyStartupError {
    #[error("Browser proxy startup was cancelled")]
    Cancelled,
    #[error("Browser control connection unavailable")]
    UpstreamUnavailable,
    #[error("Browser extension bridge unavailable")]
    ExtensionUnavailable,
    #[error("Assigned Browser window is unavailable")]
    WindowUnavailable,
    #[error("Browser proxy limits are invalid")]
    InvalidLimits,
}
