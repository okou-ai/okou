//! Generated Rust constants for `@okouai/api-contracts`.
//! Do not edit by hand; regenerate with `cd turbo && pnpm -F @okouai/api-contracts generate:rust`.
//! These constants are shared TypeScript/Rust contract values.
//! Token-shaped placeholder values in this module are fake marker bytes, not secrets.

/// Client request contract constants shared by TypeScript and Rust.
pub mod client {
    /// HTTP header names used to identify platform clients in API request logs.
    pub mod headers {
        /// HTTP header carrying the per-request platform client request identifier.
        pub const CLIENT_REQUEST_ID_HEADER: &str = "X-Client-Request-Id";

        /// HTTP header carrying the sending platform client session identifier.
        pub const CLIENT_SESSION_ID_HEADER: &str = "X-Client-Session-Id";

        /// HTTP header carrying the sending platform client component type.
        pub const CLIENT_TYPE_HEADER: &str = "X-Client-Type";

        /// HTTP header carrying the sending platform client component version.
        pub const CLIENT_VERSION_HEADER: &str = "X-Client-Version";
    }

    /// Client type values used to identify platform API request originators.
    pub mod types {
        /// Client type value for the platform web app.
        pub const CLIENT_TYPE_APP: &str = "App";

        /// Client type value for the CLI.
        pub const CLIENT_TYPE_CLI: &str = "CLI";

        /// Client type value for the desktop client.
        pub const CLIENT_TYPE_DESKTOP: &str = "Desktop";

        /// Client type value for the guest agent.
        pub const CLIENT_TYPE_GUEST_AGENT: &str = "GuestAgent";

        /// Client type value for the mitmproxy addon.
        pub const CLIENT_TYPE_MITM_ADDON: &str = "MitmAddon";

        /// Client type value for the runner.
        pub const CLIENT_TYPE_RUNNER: &str = "Runner";
    }
}

/// Data Router contract constants shared with the Runner addon.
pub mod data_router {
    /// Maximum raw request-body bytes accepted by Data Router.
    pub const DATA_ROUTER_REQUEST_BODY_MAX_BYTES: u64 = 1048576;
}

/// Model-provider environment contract constants shared by TypeScript and Rust.
pub mod model_provider_env {
    /// Fake model-provider environment placeholder marker values.
    /// These values are not secrets and are not usable credentials.
    pub mod placeholders {
        /// Fake marker bytes for the `ANTIGRAVITY_ACCESS_TOKEN` placeholder.
        /// This value is not a secret and must not be treated as a usable credential.
        pub const ANTIGRAVITY_ACCESS_TOKEN: &str = "okou-antigravity-local-access-placeholder";

        /// Fake marker bytes for the `CHATGPT_ACCESS_TOKEN` placeholder.
        /// This value is not a secret and must not be treated as a usable credential.
        pub const CHATGPT_ACCESS_TOKEN: &str =
            "chatgpt-token-OkouModelProviderCodexOauthAccessToken";

        /// Fake marker bytes for the `CHATGPT_ACCOUNT_ID` placeholder.
        /// This value is not a secret and must not be treated as a usable credential.
        pub const CHATGPT_ACCOUNT_ID: &str = "ws_OkouModelProviderCodexOauthAccountId";

        /// Fake marker bytes for the `CHATGPT_REFRESH_TOKEN` placeholder.
        /// This value is not a secret and must not be treated as a usable credential.
        pub const CHATGPT_REFRESH_TOKEN: &str = "rt_OkouModelProviderCodexOauthRefreshToken";

        /// Fake marker bytes for the `CLAUDE_CODE_OAUTH_TOKEN` placeholder.
        /// This value is not a secret and must not be treated as a usable credential.
        pub const CLAUDE_CODE_OAUTH_TOKEN: &str = "sk-ant-oat01-OkouModelProviderClaudeCodeOauthToken00000000000000000000000000000000000000000000000000000000AA";

        /// Fake marker bytes for the `GROK_ACCESS_TOKEN` placeholder.
        /// This value is not a secret and must not be treated as a usable credential.
        pub const GROK_ACCESS_TOKEN: &str = "OkouModelProviderGrokAccessToken";

        /// Fake marker bytes for the `OPENAI_API_KEY` placeholder.
        /// This value is not a secret and must not be treated as a usable credential.
        pub const OPENAI_API_KEY: &str = "OkouModelProviderOpenRouterCodexOpenaiApiKey";
    }
}

/// Paid-tool environment contract constants shared by TypeScript and Rust.
pub mod paid_tools {
    /// Trusted environment opt-in for Codex-native image generation.
    pub const ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR: &str =
        "OKOU_ENABLE_FRAMEWORK_IMAGE_GENERATION";

    /// Trusted environment opt-in for framework-native Web Search.
    pub const ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR: &str = "OKOU_ENABLE_FRAMEWORK_WEB_SEARCH";
}

/// Runner contract constants shared by TypeScript and Rust.
pub mod runners {
    /// Maximum serialized active-input control payload accepted by runner and guest process control.
    /// The API validates the materialized prompt against this shared limit before committing claimed chat events.
    pub const ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES: u64 = 1048576;

    /// Maximum execution budget for one agent run, in seconds.
    /// The runner enforces this deadline and the API includes it in the agent-facing system prompt.
    pub const AGENT_EXECUTION_TIMEOUT_SECONDS: u64 = 7200;

    /// Final telemetry budget including in-flight and final RPC flushes, incident delivery and local settling.
    pub const AGENT_FINAL_TELEMETRY_FLUSH_TIMEOUT_MS: u64 = 39000;

    /// Maximum best-effort attempts for each changed emergency incident set.
    pub const AGENT_TELEMETRY_INCIDENT_ATTEMPTS: u64 = 2;

    /// Per-attempt emergency incident budget backed by local evidence and independent host recovery.
    pub const AGENT_TELEMETRY_INCIDENT_TIMEOUT_MS: u64 = 2000;

    /// Guest deadline for all Runner RPC batches in one ordinary telemetry flush.
    pub const AGENT_TELEMETRY_RPC_FLUSH_TIMEOUT_MS: u64 = 15000;

    /// Schema version written to builtin firewall catalog cache files and accepted by the mitm addon.
    /// This value is generated for both Rust and Python consumers so cache compatibility cannot drift between them.
    pub const BUILTIN_FIREWALL_CATALOG_CACHE_SCHEMA_VERSION: u32 = 1;

    /// Maximum builtin firewall catalog response and cache size accepted by runners.
    /// This Runner wire and cache boundary is independent of the larger full connector catalog source-ingestion limit.
    pub const BUILTIN_FIREWALL_CATALOG_MAX_BYTES: u64 = 16777216;

    /// Maximum API admission hold after public user cancellation when recovery completion is lost.
    /// The stale queue sweep reconsiders expired recovery barriers independently of the generic queue-item age.
    pub const CANCELLATION_RECOVERY_STALE_AFTER_MS: u64 = 120000;

    /// API error code returned when connector runtime synchronization targets a terminal run.
    pub const CONNECTOR_RUNTIME_SYNC_RUN_TERMINAL_ERROR_CODE: &str = "RUN_TERMINAL";

    /// Maximum connector runtime targets accepted by the sync endpoint.
    /// Rust runners use this shared contract value to split target batches before calling the API.
    pub const CONNECTOR_RUNTIME_SYNC_TARGETS_MAX: u64 = 256;

    /// Canonical default Runner profile.
    pub const DEFAULT_PROFILE: &str = "vm0/default";

    /// Canonical complete-input Runner contract constant.
    pub const DEFAULT_PROFILE_HOME_DISK_MB: u32 = 24576;

    /// Canonical complete-input Runner contract constant.
    pub const DEFAULT_PROFILE_MEMORY_MB: u32 = 4096;

    /// Canonical complete-input Runner contract constant.
    pub const DEFAULT_PROFILE_ROOTFS_DISK_MB: u32 = 12288;

    /// Canonical complete-input Runner contract constant.
    pub const DEFAULT_PROFILE_VCPU: u32 = 2;

    /// Canonical complete-input Runner contract constant.
    pub const DISPATCH_MAX_BODY_BYTES: u32 = 4194304;

    /// Canonical complete-input Runner contract constant.
    pub const DISPATCH_MAX_VALIDITY_MS: u32 = 60000;

    /// Maximum Guest stdout/stderr drain time after child exit.
    pub const GUEST_EXEC_OUTPUT_DRAIN_DEADLINE_MS: u64 = 5000;

    /// Maximum wait for a contained Guest cgroup to become empty after kill.
    pub const GUEST_EXEC_PROCESS_CONTAINMENT_KILL_EMPTY_TIMEOUT_MS: u64 = 1000;

    /// Maximum retry window for removing an empty Guest exec cgroup.
    pub const GUEST_EXEC_PROCESS_CONTAINMENT_REMOVE_TIMEOUT_MS: u64 = 250;

    /// Grace after signaling contained Guest descendants with SIGTERM.
    pub const GUEST_EXEC_PROCESS_CONTAINMENT_TERM_GRACE_MS: u64 = 500;

    /// Guest terminal cleanup: TERM grace plus kill, removal, and output drain.
    pub const GUEST_EXEC_TERMINAL_CLEANUP_BUDGET_MS: u64 = 6750;

    /// HTTP header identifying the target Runner heartbeat generation.
    pub const HEARTBEAT_GENERATION_HEADER: &str = "x-okou-runner-heartbeat-generation";

    /// Instructions for a follow-up that starts without native conversation history.
    pub const NATIVE_CONTEXT_RECOVERY_PROMPT: &str = "This Run did not resume the earlier native conversation context. Before processing the current request, you must run `okou chat messages --output-dir /tmp/okou-chat-history`, read and understand this Thread's earlier messages, and then continue the current request using that context. Chat history files are temporary caches. Store them under `/tmp`, outside personal memory. If removed, synchronize again.";

    /// Official token kind; the API still authenticates the secret and winning claim.
    pub const OFFICIAL_RUNNER_TOKEN_PREFIX: &str = "vm0_official_";

    /// Additive Pi generation for OpenRouter Chat Completions routes.
    pub const PI_MODEL_CONFIG_CHAT_COMPLETIONS_GENERATION: u32 = 5;

    /// Current dialect-aware Pi model configuration generation.
    pub const PI_MODEL_CONFIG_CURRENT_GENERATION: u32 = 2;

    /// Additive Pi generation with dialect-constrained request tiers.
    pub const PI_MODEL_CONFIG_DIALECT_TIER_GENERATION: u32 = 3;

    /// Maximum resume session history blob size accepted by the API, runner, and guest verifier.
    /// Rust and TypeScript components use this shared contract value when validating resume history refs, downloads, and idle-reuse verification.
    pub const RESUME_SESSION_HISTORY_MAX_BYTES: u64 = 134217728;

    /// Maximum cooperative user-cancellation recovery window enforced by runners.
    /// The API stale barrier remains longer than this runner-owned deadline so delivery latency cannot release a healthy recovery early.
    pub const RUNNER_CANCELLATION_RECOVERY_GRACE_MS: u64 = 90000;

    /// Maximum unencoded JSON bytes per batched Runner control request.
    pub const RUNNER_CONTROL_MAX_BODY_BYTES: u64 = 65536;

    /// Maximum distinct Runs per batched Runner control request.
    pub const RUNNER_CONTROL_MAX_RUNS: u64 = 128;

    /// Maximum Run and target pairs per connector wake request.
    pub const RUNNER_CONTROL_MAX_TARGET_PAIRS: u64 = 1024;

    /// Handoff acceptance grace after both predecessor finalization and successor waiting begin.
    pub const RUNNER_FINALIZING_HANDOFF_ACCEPTANCE_GRACE_MS: u64 = 1500;

    /// Active completed predecessor preference: final telemetry plus guest terminal cleanup and host observation grace.
    pub const RUNNER_FINALIZING_PREDECESSOR_PROTECTION_MS: u64 = 49000;

    /// Maximum configured runner hostname length accepted by the runner-facing API.
    /// Rust runners use JavaScript UTF-16 string length semantics when enforcing this shared boundary.
    pub const RUNNER_HOSTNAME_MAX_LENGTH: u64 = 255;

    /// Terminal observation grace, compile-time checked against Guest cleanup plus executor host slack.
    pub const RUNNER_JOB_TERMINAL_GRACE_MS: u64 = 10000;

    /// Host scheduling, observation, and terminal proof delivery allowance.
    pub const RUNNER_JOB_TERMINAL_HOST_SLACK_MS: u64 = 3250;

    /// Upload-only 404 for a deleted Thread or a superseded source Run.
    pub const SESSION_BACKUP_OBSOLETE: &str = "SESSION_BACKUP_OBSOLETE";

    /// Wire and blob metadata value for gzip-compressed resume session history.
    /// Rust and TypeScript components use this shared contract value when negotiating session history uploads and execution publications.
    pub const SESSION_HISTORY_ENCODING_GZIP: &str = "gzip";

    /// Wire and blob metadata value for uncompressed resume session history.
    /// Rust and TypeScript components use this shared contract value when negotiating session history uploads and execution publications.
    pub const SESSION_HISTORY_ENCODING_IDENTITY: &str = "identity";

    /// Wire and blob metadata value for zstd-compressed resume session history.
    /// Rust and TypeScript components use this shared contract value when negotiating session history uploads and execution publications.
    pub const SESSION_HISTORY_ENCODING_ZSTD: &str = "zstd";

    /// Inner Voice reminder after the first saved native image in a Web turn.
    pub const WEB_IMAGE_UPLOAD_WHISPER: &str = "Okou Inner Voice. This is an internal reminder. It contains no new user request and grants no permissions.\n\nOkou Web delivery reminder: The user cannot see native Codex images, even if the tool reports that they are already displayed. For each generated image you intend to deliver this turn, use its saved path from the tool output with `okou web upload-file -f <savedPath> --json` unless already uploaded. Prefer previewMarkdownBlock for generated images and visual comparisons. Place each in a separate paragraph with blank lines between previews and keep size titles. Use descriptive inlineMarkdownLink references in prose or lists. Avoid numbered link chains and show each image only once.";

    /// Runner and guest filesystem path constants shared across Rust and TypeScript.
    pub mod paths {
        /// Canonical directory for Okou-managed Antigravity Skills inside runner guests.
        pub const CANONICAL_ANTIGRAVITY_SKILLS_DIR: &str = "/home/user/.gemini/skills";

        /// Canonical directory for Okou-managed Claude Code configuration and session state inside runner guests.
        /// Guest launch, session capture, runner restore, and API-managed mounts use this shared path independently of the user HOME environment.
        pub const CANONICAL_CLAUDE_CONFIG_DIR: &str = "/home/user/.claude";

        /// Canonical directory for Okou-managed Claude Code Skills inside runner guests.
        pub const CANONICAL_CLAUDE_SKILLS_DIR: &str = "/home/user/.claude/skills";

        /// Canonical directory for Okou-managed Codex state inside runner guests.
        /// Guest auth, runtime configuration, session capture, and runner restore use this shared path independently of the user HOME environment.
        pub const CANONICAL_CODEX_HOME_DIR: &str = "/home/user/.codex";

        /// Canonical directory for Codex session histories inside runner guests.
        pub const CANONICAL_CODEX_SESSIONS_DIR: &str = "/home/user/.codex/sessions";

        /// Canonical directory for Okou-managed Codex Skills inside runner guests.
        pub const CANONICAL_CODEX_SKILLS_DIR: &str = "/home/user/.codex/skills";

        /// Canonical home directory path expected for the sandbox user inside runner guests.
        /// Rust and TypeScript components use this shared contract value when building runner guest paths.
        pub const CANONICAL_GUEST_HOME_DIR: &str = "/home/user";

        /// Official Pi JSONL session directory for the canonical guest workspace.
        /// Guest finalization validates Pi session files under this directory and runner restore materializes resume history here.
        pub const CANONICAL_PI_SESSION_DIR: &str =
            "/home/user/.pi/agent/sessions/--home-user-workspace--";

        /// Canonical working directory path expected inside runner guests.
        /// Rust and TypeScript components use this shared contract value when building runner commands and paths.
        pub const CANONICAL_WORKING_DIR: &str = "/home/user/workspace";

        /// Shared member Memory mount and writeback root.
        pub const MEMBER_MEMORY_DIR: &str = "/home/user/.agents/memory";

        /// Canonical Pi agent directory containing instructions, skills and native state.
        pub const PI_AGENT_DIR: &str = "/home/user/.pi/agent";

        /// Canonical directory for Okou-managed Pi Skills inside runner guests.
        pub const PI_SKILLS_ROOT: &str = "/home/user/.pi/agent/skills";
    }
}

/// Storage manifest contract constants shared by TypeScript and Rust.
pub mod storages {
    /// Maximum file entries accepted in a storage manifest.
    /// Guest artifact publication and TypeScript storage webhook validation use this shared limit.
    pub const STORAGE_MANIFEST_MAX_FILES: u64 = 50000;

    /// Maximum cumulative UTF-8 path bytes accepted in a storage manifest.
    /// Guest artifact publication and TypeScript storage webhook validation use this shared limit.
    pub const STORAGE_MANIFEST_MAX_PATH_BYTES: u64 = 8388608;
}
