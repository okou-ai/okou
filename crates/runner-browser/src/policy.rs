use std::borrow::Cow;

use serde_json::Value;

use crate::{Object, ProtocolError, text_field};

/// Native CDP target information with opaque provider fields preserved.
#[derive(Clone, Debug, PartialEq)]
pub struct TargetInfo(Object);

impl TargetInfo {
    pub(crate) fn parse(value: Value) -> Option<Self> {
        let Value::Object(raw) = value else {
            return None;
        };
        text_field(&raw, "targetId").filter(|id| !id.is_empty())?;
        text_field(&raw, "type")?;
        Some(Self(raw))
    }

    pub fn target_id(&self) -> &str {
        text_field(&self.0, "targetId").unwrap_or_default()
    }

    pub fn target_type(&self) -> &str {
        text_field(&self.0, "type").unwrap_or_default()
    }

    pub fn title(&self) -> Option<&str> {
        text_field(&self.0, "title")
    }

    pub fn url(&self) -> Option<&str> {
        text_field(&self.0, "url")
    }

    pub fn attached(&self) -> Option<bool> {
        self.0.get("attached").and_then(Value::as_bool)
    }

    pub fn opener_id(&self) -> Option<&str> {
        text_field(&self.0, "openerId")
    }

    pub fn parent_id(&self) -> Option<&str> {
        text_field(&self.0, "parentId")
    }

    pub fn browser_context_id(&self) -> Option<&str> {
        text_field(&self.0, "browserContextId")
    }

    pub fn raw(&self) -> &Object {
        &self.0
    }

    pub fn with_masked_url(&self, url: &str) -> Self {
        let mut raw = self.0.clone();
        raw.insert("url".into(), url.into());
        Self(raw)
    }

    pub(crate) fn into_value(self) -> Value {
        Value::Object(self.0)
    }
}

/// An additional policy decision for a command or target within the window.
#[derive(Clone, Debug, Eq, PartialEq)]
pub enum PolicyDecision {
    Allow,
    Deny { message: Cow<'static, str> },
}

/// Synchronous policy hooks. Keep implementations non-blocking and avoid
/// reentering the proxy. Call the window's policy update hook after a change.
pub trait BrowserPolicy: Send + Sync {
    fn allow_target(&self, _target: &TargetInfo) -> PolicyDecision {
        PolicyDecision::Allow
    }

    fn allow_command(
        &self,
        _method: &str,
        _params: &Object,
        _target: Option<&TargetInfo>,
    ) -> PolicyDecision {
        PolicyDecision::Allow
    }
}

/// Applies the proxy's built-in scoping and command restrictions.
pub struct AllowAllPolicy;

impl BrowserPolicy for AllowAllPolicy {}

pub(crate) fn is_chrome_extension_url(mut url: &str) -> bool {
    loop {
        url = url.trim_start_matches(|ch| ch <= '\u{20}');
        // The URL parser removes ASCII tabs and newlines before reading the scheme.
        let Some((scheme, rest)) = url.split_once(':') else {
            return false;
        };
        let normalized = scheme
            .bytes()
            .filter(|byte| !matches!(byte, b'\t' | b'\r' | b'\n'))
            .map(|byte| byte.to_ascii_lowercase());
        if normalized.clone().eq(b"chrome-extension".iter().copied()) {
            return true;
        }
        if normalized.clone().eq(b"view-source".iter().copied())
            || normalized.clone().eq(b"blob".iter().copied())
            || normalized.eq(b"filesystem".iter().copied())
        {
            url = rest;
            continue;
        }
        return false;
    }
}

pub(crate) fn blocked_command(method: &str, params: &Object) -> Option<ProtocolError> {
    let message = match method {
        "Target.openDevTools" => {
            "Opening DevTools is not supported by this chat's Browser connection"
        }
        "Browser.close" | "Browser.crash" | "Browser.crashGpuProcess" => {
            "This chat's Browser window must remain open; close individual tabs instead"
        }
        "Network.getAllCookies"
        | "Network.clearBrowserCookies"
        | "Storage.getCookies"
        | "Storage.setCookies"
        | "Storage.clearCookies"
        | "Storage.clearDataForOrigin"
        | "Storage.clearDataForStorageKey"
        | "Page.getNavigationHistory"
        | "Page.setDownloadBehavior"
        | "Browser.setDownloadBehavior"
        | "Browser.cancelDownload"
        | "Browser.getBrowserCommandLine"
        | "Browser.grantPermissions"
        | "Browser.resetPermissions"
        | "Browser.setPermission"
        | "Browser.setWindowBounds"
        | "Browser.executeBrowserCommand"
        | "Target.createBrowserContext"
        | "Target.disposeBrowserContext"
        | "Target.exposeDevToolsProtocol"
        | "Target.setRemoteLocations" => {
            "This command is unavailable in the scoped Browser connection"
        }
        method if method.starts_with("Extensions.") => {
            "Extension commands are unavailable in the scoped Browser connection"
        }
        "Target.createTarget" | "Page.navigate"
            if text_field(params, "url").is_some_and(is_chrome_extension_url) =>
        {
            "Extension targets are unavailable in the scoped Browser connection"
        }
        _ => return None,
    };
    Some(ProtocolError::scoped(message))
}
