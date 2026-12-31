use std::collections::HashMap;

use crate::test_fixtures::execution_context::execution_context_for_test;
use runner_types::ids::RunId;
use runner_types::types::{ExecutionContext, FirewallEntry};

pub(in crate::executor::tests) fn minimal_context() -> ExecutionContext {
    let mut ctx = execution_context_for_test(RunId::from(uuid::Uuid::nil()));
    ctx.prompt = "test prompt".into();
    ctx.sandbox_token = "tok".into();
    ctx
}

pub(in crate::executor::tests) fn codex_oauth_context() -> ExecutionContext {
    let mut context = minimal_context();
    context.cli_agent_type = "codex".into();
    // Exercise real prefetch even when the test host runs mock Codex.
    context.real_agent_in_preview = Some(true);
    context.firewall_token = Some("host-firewall-token".into());
    context.firewalls = Some(vec![FirewallEntry::Builtin {
        name: "model-provider:codex-oauth-token".into(),
        base_url_vars: None,
        source_id: None,
    }]);
    context
}

pub(in crate::executor::tests) fn context_with_env(
    environment: HashMap<String, String>,
) -> ExecutionContext {
    let mut ctx = minimal_context();
    ctx.environment = Some(environment);
    ctx
}
