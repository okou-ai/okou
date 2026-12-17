use std::borrow::Cow;
use std::collections::{BTreeMap, HashMap};

use serde::{Deserialize, Serialize};

use super::{NetworkPolicy as OwnedNetworkPolicy, RunnerResult, capacity};

/// A registration-local view with the same serialized policy fields.
/// Serde borrows unescaped names and owns decoded escaped names. Other registry
/// fields keep their existing types and validation, including model JSON numbers.
/// Keep the owned type's name so Serde's invalid-type/length diagnostics agree.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct NetworkPolicy<'a> {
    #[serde(default, borrow, skip_serializing_if = "BTreeMap::is_empty")]
    mcp_tools: BTreeMap<Cow<'a, str>, Vec<Permission<'a>>>,
    #[serde(borrow)]
    allow: Vec<Permission<'a>>,
    #[serde(borrow)]
    deny: Vec<Permission<'a>>,
    #[serde(borrow)]
    ask: Vec<Permission<'a>>,
    #[serde(borrow)]
    unknown_policy: Cow<'a, str>,
}

#[derive(Serialize, Deserialize)]
struct Permission<'a>(#[serde(borrow)] Cow<'a, str>);

impl AsRef<str> for Permission<'_> {
    fn as_ref(&self) -> &str {
        self.0.as_ref()
    }
}

impl capacity::PolicyCapacity for NetworkPolicy<'_> {
    fn capacity_growth(&self) -> RunnerResult<u64> {
        if !self.mcp_tools.is_empty() {
            return Ok(0);
        }
        capacity::arrays_growth([&self.allow, &self.deny, &self.ask], &self.unknown_policy)
    }
}

pub(super) fn policies(
    values: &HashMap<String, OwnedNetworkPolicy>,
) -> HashMap<String, NetworkPolicy<'_>> {
    values
        .iter()
        .map(|(name, policy)| {
            (
                name.clone(),
                NetworkPolicy {
                    mcp_tools: policy
                        .mcp_tools
                        .iter()
                        .map(|(endpoint, tools)| {
                            (Cow::Borrowed(endpoint.as_str()), permissions(tools))
                        })
                        .collect(),
                    allow: permissions(&policy.allow),
                    deny: permissions(&policy.deny),
                    ask: permissions(&policy.ask),
                    unknown_policy: Cow::Borrowed(&policy.unknown_policy),
                },
            )
        })
        .collect()
}

fn permissions(names: &[String]) -> Vec<Permission<'_>> {
    names
        .iter()
        .map(|name| Permission(Cow::Borrowed(name)))
        .collect()
}
