//! Translate the API-selected effort for the native CLI.

use std::collections::HashMap;

use crate::{env::Framework, error::AgentError};

pub(super) fn resolve(
    framework: Framework,
    user_env: &HashMap<String, String>,
) -> Result<Option<&str>, AgentError> {
    // Pi owns its own launch configuration; native effort is not a Pi setting.
    if framework == Framework::Pi {
        return Ok(None);
    }
    let Some(effort) = user_env.get("OKOU_REASONING_EFFORT") else {
        return Ok(None);
    };
    if effort.trim().is_empty() || (framework == Framework::ClaudeCode && effort.starts_with('-')) {
        return Err(AgentError::Execution(
            "Invalid OKOU_REASONING_EFFORT value".into(),
        ));
    }
    // Okou names Claude's extended level `extra`; Claude Code 2.1.266 calls
    // that flag value `xhigh`. Keep ultracode intact as a separate CLI mode.
    Ok(Some(
        if framework == Framework::ClaudeCode && effort == "extra" {
            "xhigh"
        } else {
            effort
        },
    ))
}

#[cfg(test)]
mod tests;
