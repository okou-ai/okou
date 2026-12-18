//! A CDP proxy for one managed browser window, with an injected upstream connector.
//!
//! The Runner owns the provider connection and the downstream stream's authorization.
//! This crate does not dial provider URLs or manage a browser instance.

mod diagnostic;
mod error;
mod extension;
mod limits;
mod peer;
mod policy;
mod proxy;
mod scope;
mod upgrade;
mod wire;

pub use diagnostic::{ProxyExit, ProxyExitReason, TimedProxyExit};
pub use error::{
    ExtensionFailureReason, ExtensionStartupDiagnostic, ExtensionStartupStage, ProtocolError,
    ProxyStartupError,
};
pub use limits::ProxyLimits;
pub use policy::{AllowAllPolicy, BrowserPolicy, PolicyDecision, TargetInfo};
pub use proxy::{ProxyConfig, UpstreamConnector, UpstreamIo, WindowProxy};

use serde_json::{Map, Value};

type Object = Map<String, Value>;

fn text_field<'a>(object: &'a Object, key: &str) -> Option<&'a str> {
    object.get(key).and_then(Value::as_str)
}
