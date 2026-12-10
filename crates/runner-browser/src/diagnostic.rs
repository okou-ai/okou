use chrono::{SecondsFormat, Utc};
use serde::Serialize;

/// Public, stable diagnostic labels shared with the CLI.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum ProxyExitReason {
    OwnerCancelled,
    UpstreamSocketClosed,
    UpstreamSocketError,
    ControlTransportRetired,
    NativeClientAborted,
    WindowRemoved,
    WindowRefreshFailed,
    WindowCleanupFailed,
    LastClientDisconnected,
    UnclaimedListenerTimeout,
    StartupFailed,
    Closed,
}

/// A terminal cause without transport error text or credentials.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ProxyExit {
    pub reason: ProxyExitReason,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub close_code: Option<u16>,
}

impl From<ProxyExitReason> for ProxyExit {
    fn from(reason: ProxyExitReason) -> Self {
        Self {
            reason,
            close_code: None,
        }
    }
}

/// The first recorded terminal cause and its UTC timestamp.
#[derive(Clone, Debug, Eq, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TimedProxyExit {
    pub reason: ProxyExitReason,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub close_code: Option<u16>,
    pub closed_at: String,
}

impl From<ProxyExit> for TimedProxyExit {
    fn from(exit: ProxyExit) -> Self {
        Self {
            reason: exit.reason,
            close_code: exit.close_code.filter(|code| (1000..=4999).contains(code)),
            closed_at: Utc::now().to_rfc3339_opts(SecondsFormat::Millis, true),
        }
    }
}
