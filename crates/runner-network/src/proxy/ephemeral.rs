//! Generation-scoped egress registration for short-lived, non-Run sandboxes.

use std::collections::BTreeMap;
use std::io;
use std::net::Ipv4Addr;

use serde::{Deserialize, Serialize};
use tokio::time::Instant;
use uuid::Uuid;
use zeroize::Zeroizing;

use super::control::{self, ControlHandle, ControlTarget};

/// The launch captured at admission. Cleanup never targets a replacement addon.
#[derive(Clone)]
pub struct MitmEphemeralControl {
    control: ControlHandle,
    target: ControlTarget,
}

/// Host-side egress authorization. Header values may contain credentials.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EphemeralEgressRule {
    pub scheme: EphemeralEgressScheme,
    pub host: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub port: Option<u16>,
    pub methods: Vec<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub path_prefixes: Vec<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub exact_paths: Vec<String>,
    #[serde(skip_serializing_if = "BTreeMap::is_empty")]
    pub inject_headers: BTreeMap<String, Zeroizing<String>>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub strip_headers: Vec<String>,
}

#[derive(Clone, Copy, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum EphemeralEgressScheme {
    Https,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct TaskIdentity {
    task_id: Uuid,
    client_ip: Ipv4Addr,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct RegisterParams<'a> {
    #[serde(flatten)]
    identity: TaskIdentity,
    ttl_ms: u32,
    egress: EgressPolicy<'a>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct EgressPolicy<'a> {
    rules: &'a [EphemeralEgressRule],
    #[serde(skip_serializing_if = "Option::is_none")]
    observation_token: Option<&'a str>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Registered {
    registered: bool,
    task_id: Uuid,
    client_ip: Ipv4Addr,
}

#[derive(Debug, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct EphemeralEgressSummary {
    pub requests: Vec<EphemeralEgressObservation>,
    pub requests_truncated: bool,
    pub denied_count: u32,
}

#[derive(Debug, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct EphemeralEgressObservation {
    pub host: String,
    pub method: String,
    pub path: String,
    pub status: Option<u16>,
    #[serde(default)]
    pub retry_after_seconds: Option<u32>,
}

#[derive(Debug, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Unregistered {
    removed: bool,
    egress: Option<EphemeralEgressSummary>,
}

impl MitmEphemeralControl {
    pub(super) fn capture(control: &ControlHandle) -> Option<Self> {
        Some(Self {
            control: control.clone(),
            target: control.target()?,
        })
    }

    /// Check the registration's independent control-frame budget at intake.
    pub fn registration_fits_frame(
        ttl_ms: u32,
        rules: &[EphemeralEgressRule],
        observation_token: Option<&str>,
    ) -> bool {
        control::request_fits_frame(
            "ephemeral.register",
            RegisterParams {
                identity: TaskIdentity {
                    task_id: Uuid::nil(),
                    // Use the longest representation before the VM has an address.
                    client_ip: Ipv4Addr::BROADCAST,
                },
                ttl_ms,
                egress: EgressPolicy {
                    rules,
                    observation_token,
                },
            },
        )
    }

    /// A verified replacement implies the old proxy exited before it started.
    /// A withdrawn control target alone does not prove process exit.
    pub fn has_replacement(&self) -> bool {
        self.control
            .target()
            .is_some_and(|target| target != self.target)
    }

    /// True only for an explicit rejection, never a transport or receipt error.
    pub fn registration_was_rejected(error: &io::Error) -> bool {
        control::rejected_without_mutation(error)
    }

    /// Registers before the guest workload starts. A lost receipt leaves the
    /// outcome uncertain; the caller still owns stopping the VM and cleanup.
    pub async fn register(
        &self,
        task_id: Uuid,
        client_ip: Ipv4Addr,
        ttl_ms: u32,
        rules: &[EphemeralEgressRule],
        observation_token: Option<&str>,
        deadline: Instant,
    ) -> io::Result<()> {
        let result: Registered = self
            .exchange(
                "ephemeral.register",
                RegisterParams {
                    identity: TaskIdentity { task_id, client_ip },
                    ttl_ms,
                    egress: EgressPolicy {
                        rules,
                        observation_token,
                    },
                },
                deadline,
            )
            .await?;
        if !result.registered || result.task_id != task_id || result.client_ip != client_ip {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "ephemeral registration identity mismatch",
            ));
        }
        Ok(())
    }

    /// Call after the VM has stopped. An absent entry has no summary. A
    /// different task owning the address is reported as a control error.
    pub async fn unregister(
        &self,
        task_id: Uuid,
        client_ip: Ipv4Addr,
        deadline: Instant,
    ) -> io::Result<Option<EphemeralEgressSummary>> {
        let result: Unregistered = self
            .exchange(
                "ephemeral.unregister",
                TaskIdentity { task_id, client_ip },
                deadline,
            )
            .await?;
        if result.removed != result.egress.is_some() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "ephemeral unregister receipt is inconsistent",
            ));
        }
        Ok(result.egress)
    }

    async fn exchange<P: Serialize, T: serde::de::DeserializeOwned>(
        &self,
        method: &str,
        params: P,
        deadline: Instant,
    ) -> io::Result<T> {
        self.ensure_current()?;
        let result = control::exchange(
            &self.target.directory,
            &self.target.generation,
            method,
            params,
            deadline,
        )
        .await?;
        self.ensure_current()?;
        Ok(result)
    }

    fn ensure_current(&self) -> io::Result<()> {
        if self.control.target().as_ref() != Some(&self.target) {
            return Err(io::Error::new(
                io::ErrorKind::NotConnected,
                "ephemeral control launch is no longer current",
            ));
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests;
