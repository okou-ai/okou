use super::*;
use crate::test_fixtures::execution_context::execution_context_for_test;
use guest_contracts::home_cache_history::HomeCacheHistoryProof;
use guest_contracts::session_history_identity::{SessionHistoryIdentity, SessionHistoryRefKind};
use runner_types::ids::RunId;
use sandbox_mock::{MockSandbox, MockSandboxOverrides};
use std::sync::Arc;

fn context() -> ExecutionContext {
    let mut context = execution_context_for_test(RunId::new_v4());
    context.native_continuation = Some(guest_contracts::env::NativeContinuation {
        session_id: Some("session-1".into()),
        generation_run_id: Some(uuid::Uuid::new_v4().to_string()),
        recovery_prompt: None,
    });
    context
}

#[test]
fn current_managed_source_does_not_inherit_cached_or_user_config() {
    let mut context = context();
    context.environment = Some(std::collections::HashMap::from([(
        "CLAUDE_CONFIG_DIR".into(),
        "/tmp/old".into(),
    )]));
    let stale = SessionHistorySourceRef::ClaudeCode {
        config_dir: "/tmp/old".into(),
        working_dir: "/old/cwd".into(),
        session_id: "session-1".into(),
    };
    assert_eq!(
        current_source(&context, &stale),
        Some(SessionHistorySourceRef::ClaudeCode {
            config_dir: CANONICAL_CLAUDE_CONFIG_DIR.into(),
            working_dir: CANONICAL_WORKING_DIR.into(),
            session_id: "session-1".into()
        })
    );
}

#[test]
fn current_source_resolves_antigravity_conversations_dir() {
    let mut context = context();
    context.cli_agent_type = "antigravity".into();
    let session_id = "ec30d0a7-1690-4e41-9da9-34dbca47bb8a";
    context.native_continuation.as_mut().unwrap().session_id = Some(session_id.into());
    let stale = SessionHistorySourceRef::Antigravity {
        conversations_dir: "/tmp/old".into(),
        session_id: session_id.into(),
    };
    assert_eq!(
        current_source(&context, &stale),
        Some(SessionHistorySourceRef::Antigravity {
            conversations_dir: format!(
                "{CANONICAL_GUEST_HOME_DIR}/.gemini/antigravity-cli/conversations"
            ),
            session_id: session_id.into(),
        })
    );
}

fn proof_binding(context: &ExecutionContext) -> HomeCacheHistoryProofBinding {
    let identity = SessionHistoryIdentity::new(
        SessionHistoryFramework::ClaudeCode,
        hex::encode(Sha256::digest(b"session-1")),
        SessionHistoryRefKind::LocalHome,
        hex::encode(Sha256::digest(b"history")),
        7,
        SessionHistorySourceRef::ClaudeCode {
            config_dir: CANONICAL_CLAUDE_CONFIG_DIR.into(),
            working_dir: CANONICAL_WORKING_DIR.into(),
            session_id: "session-1".into(),
        },
    )
    .unwrap();
    let proof = HomeCacheHistoryProof {
        format_version: 1,
        generation: context
            .native_continuation
            .as_ref()
            .unwrap()
            .generation_run_id
            .clone()
            .unwrap(),
        identity,
    };
    HomeCacheHistoryProofBinding {
        sha256: hex::encode(Sha256::digest(proof.to_json_vec().unwrap())),
        proof,
    }
}

#[tokio::test]
async fn retained_home_verification_sends_a_typed_request_to_the_fixed_guest_helper() {
    let context = context();
    let binding = proof_binding(&context);
    let command = format!(
        "{} {HOME_CACHE_HISTORY_VERIFY_COMMAND}",
        guest_contracts::guest_binary::AGENT_PATH
    );
    for verified in [true, false] {
        let overrides = Arc::new(MockSandboxOverrides::new());
        let report = serde_json::to_vec(&HomeCacheHistoryVerifyReport { verified }).unwrap();
        overrides
            .add_exec_result_matcher(&command, sandbox::ExecResult::new(0, report, Vec::new()));
        let sandbox = MockSandbox::with_overrides("retained-proof", overrides);
        assert_eq!(
            verify_home_candidate(
                &sandbox,
                &context,
                binding.clone(),
                &CancellationToken::new()
            )
            .await
            .unwrap(),
            verified
        );
        let calls = sandbox.exec_calls();
        assert_eq!(calls.len(), 1);
        let call = &calls[0];
        assert_eq!(call.cmd, command);
        assert!(call.sudo && call.env_keys.is_empty());
        assert_eq!(call.output_limits, EXEC_OUTPUT_LIMIT_64_KIB);
        let stdin = call.stdin_bytes.as_deref().unwrap();
        assert!(stdin.len() <= HOME_CACHE_HISTORY_HELPER_MAX_BYTES);
        let request: HomeCacheHistoryVerifyRequest = serde_json::from_slice(stdin).unwrap();
        request.validate().unwrap();
        assert_eq!(request.binding, binding);
    }
}

#[tokio::test]
async fn cancellation_is_not_a_successful_history_miss() {
    let context = context();
    let binding = proof_binding(&context);
    let cancel = CancellationToken::new();
    cancel.cancel();
    let sandbox = MockSandbox::new("cancelled-proof");
    assert!(matches!(
        verify_home_candidate(&sandbox, &context, binding, &cancel).await,
        Err(RunnerError::Cancelled)
    ));
}
