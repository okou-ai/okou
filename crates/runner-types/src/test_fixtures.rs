//! Minimal synthetic contexts shared by opt-in Runner domain tests.

use std::collections::HashMap;

use crate::ids::RunId;
use crate::types::ExecutionContext;

/// Construct the shared minimal context for tests to customize explicitly.
pub fn execution_context_for_test(run_id: RunId) -> ExecutionContext {
    ExecutionContext {
        run_id,
        reuse_key: None,
        prompt: "test".into(),
        append_system_prompt: None,

        instruction_file: None,
        vars: None,
        sandbox_token: "tok".into(),
        firewall_token: None,
        session_output_publisher: None,
        storage_manifest: None,
        environment: None,
        platform_environment: HashMap::new(),
        continue_session: false,
        local_resume_session_id: None,
        local_secret_env_keys: None,
        secret_connector_map: None,
        secret_connector_metadata_map: None,
        cli_agent_type: String::new(),
        real_agent_in_preview: None,
        api_start_time: None,
        is_first_run: None,
        user_timezone: None,
        capture_network_bodies: None,
        debug_run: false,
        integration_heartbeat: None,
        firewalls: None,
        network_policies: None,
        network_policy_refreshes: None,
        connector_runtime_targets: Vec::new(),
        disallowed_tools: None,
        feature_flags: None,
        billable_firewalls: vec![],
        subscription_usage_identity: None,
        model_usage_provider: None,
        model_usage_long_context_min_total_input_tokens: None,
        codex_runtime_config: None,
        pi_launch_config: None,
        pi_model_config: None,
        voice: None,
        pi_session_id: None,
    }
}
