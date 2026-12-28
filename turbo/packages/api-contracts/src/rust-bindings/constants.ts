import { MODEL_PROVIDER_ENV_PLACEHOLDERS } from "../contracts/model-provider-env-placeholders";
import {
  ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR,
  ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR,
} from "../contracts/paid-tools";
import {
  CLIENT_REQUEST_ID_HEADER,
  CLIENT_SESSION_ID_HEADER,
  CLIENT_TYPE_APP,
  CLIENT_TYPE_CLI,
  CLIENT_TYPE_DESKTOP,
  CLIENT_TYPE_GUEST_AGENT,
  CLIENT_TYPE_HEADER,
  CLIENT_TYPE_MITM_ADDON,
  CLIENT_TYPE_RUNNER,
  CLIENT_VERSION_HEADER,
} from "../contracts/client-headers";
import { WEB_IMAGE_UPLOAD_WHISPER } from "../contracts/inner-voice";
import { NATIVE_CONTEXT_RECOVERY_PROMPT } from "../contracts/native-context-recovery";
import {
  ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES,
  AGENT_EXECUTION_TIMEOUT_SECONDS,
  AGENT_TELEMETRY_RPC_FLUSH_TIMEOUT_MS,
  AGENT_TELEMETRY_INCIDENT_ATTEMPTS,
  AGENT_TELEMETRY_INCIDENT_TIMEOUT_MS,
  AGENT_FINAL_TELEMETRY_FLUSH_TIMEOUT_MS,
  RUNNER_FINALIZING_HANDOFF_ACCEPTANCE_GRACE_MS,
  RUNNER_FINALIZING_PREDECESSOR_PROTECTION_MS,
  RUNNER_JOB_TERMINAL_GRACE_MS,
  RUNNER_JOB_TERMINAL_HOST_SLACK_MS,
  GUEST_EXEC_OUTPUT_DRAIN_DEADLINE_MS,
  GUEST_EXEC_PROCESS_CONTAINMENT_KILL_EMPTY_TIMEOUT_MS,
  GUEST_EXEC_PROCESS_CONTAINMENT_REMOVE_TIMEOUT_MS,
  GUEST_EXEC_PROCESS_CONTAINMENT_TERM_GRACE_MS,
  GUEST_EXEC_TERMINAL_CLEANUP_BUDGET_MS,
  BUILTIN_FIREWALL_CATALOG_CACHE_SCHEMA_VERSION,
  BUILTIN_FIREWALL_CATALOG_MAX_BYTES,
  MEMBER_MEMORY_DIR,
  CANONICAL_ANTIGRAVITY_SKILLS_DIR,
  CANONICAL_CLAUDE_CONFIG_DIR,
  CANONICAL_CLAUDE_SKILLS_DIR,
  CANONICAL_CODEX_HOME_DIR,
  CANONICAL_CODEX_SESSIONS_DIR,
  CANONICAL_CODEX_SKILLS_DIR,
  CANONICAL_GUEST_HOME_DIR,
  CANONICAL_PI_SESSION_DIR,
  PI_AGENT_DIR,
  PI_SKILLS_ROOT,
  CANONICAL_WORKING_DIR,
  CANCELLATION_RECOVERY_STALE_AFTER_MS,
  CONNECTOR_RUNTIME_SYNC_TARGETS_MAX,
  CONNECTOR_RUNTIME_SYNC_RUN_TERMINAL_ERROR_CODE,
  PI_MODEL_CONFIG_CURRENT_GENERATION,
  PI_MODEL_CONFIG_DIALECT_TIER_GENERATION,
  PI_MODEL_CONFIG_CHAT_COMPLETIONS_GENERATION,
  RESUME_SESSION_HISTORY_MAX_BYTES,
  RUNNER_CANCELLATION_RECOVERY_GRACE_MS,
  RUNNER_HOSTNAME_MAX_LENGTH,
  OFFICIAL_RUNNER_TOKEN_PREFIX,
  SESSION_HISTORY_ENCODING_GZIP,
  SESSION_HISTORY_ENCODING_IDENTITY,
  SESSION_HISTORY_ENCODING_ZSTD,
} from "../contracts/runners";
import { RUNNER_HEARTBEAT_GENERATION_HEADER } from "../contracts/runner-primitives";
import { SESSION_BACKUP_OBSOLETE } from "../contracts/runner-session-backups";
import {
  STORAGE_MANIFEST_MAX_FILES,
  STORAGE_MANIFEST_MAX_PATH_BYTES,
} from "../contracts/storages";
import { DATA_ROUTER_REQUEST_BODY_MAX_BYTES } from "../contracts/data-router";
import {
  DEFAULT_RUNNER_PROFILE,
  DEFAULT_RUNNER_PROFILE_VCPU,
  DEFAULT_RUNNER_PROFILE_MEMORY_MB,
  DEFAULT_RUNNER_PROFILE_ROOTFS_DISK_MB,
  DEFAULT_RUNNER_PROFILE_HOME_DISK_MB,
  RUNNER_DISPATCH_MAX_BODY_BYTES,
  RUNNER_DISPATCH_MAX_VALIDITY_MS,
} from "../contracts/runner-dispatch";
import {
  RUNNER_CONTROL_MAX_BODY_BYTES,
  RUNNER_CONTROL_MAX_RUNS,
  RUNNER_CONTROL_MAX_TARGET_PAIRS,
} from "../contracts/runner-control";

export type RustConstantValue =
  | {
      readonly kind: "string";
      readonly value: string;
    }
  | {
      readonly kind: "u32";
      readonly value: number;
    }
  | {
      readonly kind: "u64";
      readonly value: number;
    };

export interface RustConstantBinding {
  readonly rustModulePath: readonly string[];
  readonly rustConstName: string;
  readonly value: RustConstantValue;
  readonly rustDoc: readonly string[];
}

export interface RustConstantModuleDoc {
  readonly rustModulePath: readonly string[];
  readonly rustDoc: readonly string[];
}

const modelProviderEnvPlaceholderModule = [
  "model_provider_env",
  "placeholders",
] as const;
const clientHeadersModule = ["client", "headers"] as const;
const clientTypesModule = ["client", "types"] as const;
const paidToolsModule = ["paid_tools"] as const;
const runnerPathsModule = ["runners", "paths"] as const;
const storagesModule = ["storages"] as const;

export const rustConstantRootDoc = [
  "Generated Rust constants for `@okouai/api-contracts`.",
  "Do not edit by hand; regenerate with `cd turbo && pnpm -F @okouai/api-contracts generate:rust`.",
  "These constants are shared TypeScript/Rust contract values.",
  "Token-shaped placeholder values in this module are fake marker bytes, not secrets.",
] as const;

export const rustConstantModuleDocs = [
  {
    rustModulePath: ["data_router"],
    rustDoc: ["Data Router contract constants shared with the Runner addon."],
  },
  {
    rustModulePath: ["model_provider_env"],
    rustDoc: [
      "Model-provider environment contract constants shared by TypeScript and Rust.",
    ],
  },
  {
    rustModulePath: modelProviderEnvPlaceholderModule,
    rustDoc: [
      "Fake model-provider environment placeholder marker values.",
      "These values are not secrets and are not usable credentials.",
    ],
  },
  {
    rustModulePath: ["client"],
    rustDoc: [
      "Client request contract constants shared by TypeScript and Rust.",
    ],
  },
  {
    rustModulePath: clientHeadersModule,
    rustDoc: [
      "HTTP header names used to identify platform clients in API request logs.",
    ],
  },
  {
    rustModulePath: clientTypesModule,
    rustDoc: [
      "Client type values used to identify platform API request originators.",
    ],
  },
  {
    rustModulePath: paidToolsModule,
    rustDoc: [
      "Paid-tool environment contract constants shared by TypeScript and Rust.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustDoc: ["Runner contract constants shared by TypeScript and Rust."],
  },
  {
    rustModulePath: runnerPathsModule,
    rustDoc: [
      "Runner and guest filesystem path constants shared across Rust and TypeScript.",
    ],
  },
  {
    rustModulePath: storagesModule,
    rustDoc: [
      "Storage manifest contract constants shared by TypeScript and Rust.",
    ],
  },
] satisfies readonly RustConstantModuleDoc[];

function placeholderRustDoc(name: string): readonly string[] {
  return [
    `Fake marker bytes for the \`${name}\` placeholder.`,
    "This value is not a secret and must not be treated as a usable credential.",
  ];
}

function rustString(value: string): RustConstantValue {
  return { kind: "string", value };
}

function rustU32(value: number): RustConstantValue {
  return { kind: "u32", value };
}

function rustU64(value: number): RustConstantValue {
  return { kind: "u64", value };
}

export const rustConstantBindings = [
  ...(
    [
      ["DEFAULT_PROFILE_VCPU", DEFAULT_RUNNER_PROFILE_VCPU],
      ["DEFAULT_PROFILE_MEMORY_MB", DEFAULT_RUNNER_PROFILE_MEMORY_MB],
      ["DEFAULT_PROFILE_ROOTFS_DISK_MB", DEFAULT_RUNNER_PROFILE_ROOTFS_DISK_MB],
      ["DEFAULT_PROFILE_HOME_DISK_MB", DEFAULT_RUNNER_PROFILE_HOME_DISK_MB],
      ["DISPATCH_MAX_BODY_BYTES", RUNNER_DISPATCH_MAX_BODY_BYTES],
      ["DISPATCH_MAX_VALIDITY_MS", RUNNER_DISPATCH_MAX_VALIDITY_MS],
    ] as const
  ).map(([name, value]) => {
    return {
      rustModulePath: ["runners"],
      rustConstName: name,
      value: rustU32(value),
      rustDoc: ["Canonical complete-input Runner contract constant."],
    };
  }),
  {
    rustModulePath: ["runners"],
    rustConstName: "DEFAULT_PROFILE",
    value: rustString(DEFAULT_RUNNER_PROFILE),
    rustDoc: ["Canonical default Runner profile."],
  },
  {
    rustModulePath: ["data_router"],
    rustConstName: "DATA_ROUTER_REQUEST_BODY_MAX_BYTES",
    value: rustU64(DATA_ROUTER_REQUEST_BODY_MAX_BYTES),
    rustDoc: ["Maximum raw request-body bytes accepted by Data Router."],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "OFFICIAL_RUNNER_TOKEN_PREFIX",
    value: { kind: "string", value: OFFICIAL_RUNNER_TOKEN_PREFIX },
    rustDoc: [
      "Official token kind; the API still authenticates the secret and winning claim.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "HEARTBEAT_GENERATION_HEADER",
    value: rustString(RUNNER_HEARTBEAT_GENERATION_HEADER),
    rustDoc: [
      "HTTP header identifying the target Runner heartbeat generation.",
    ],
  },
  {
    rustModulePath: clientHeadersModule,
    rustConstName: "CLIENT_VERSION_HEADER",
    value: rustString(CLIENT_VERSION_HEADER),
    rustDoc: [
      "HTTP header carrying the sending platform client component version.",
    ],
  },
  {
    rustModulePath: clientHeadersModule,
    rustConstName: "CLIENT_TYPE_HEADER",
    value: rustString(CLIENT_TYPE_HEADER),
    rustDoc: [
      "HTTP header carrying the sending platform client component type.",
    ],
  },
  {
    rustModulePath: clientHeadersModule,
    rustConstName: "CLIENT_SESSION_ID_HEADER",
    value: rustString(CLIENT_SESSION_ID_HEADER),
    rustDoc: [
      "HTTP header carrying the sending platform client session identifier.",
    ],
  },
  {
    rustModulePath: clientHeadersModule,
    rustConstName: "CLIENT_REQUEST_ID_HEADER",
    value: rustString(CLIENT_REQUEST_ID_HEADER),
    rustDoc: [
      "HTTP header carrying the per-request platform client request identifier.",
    ],
  },
  {
    rustModulePath: clientTypesModule,
    rustConstName: "CLIENT_TYPE_APP",
    value: rustString(CLIENT_TYPE_APP),
    rustDoc: ["Client type value for the platform web app."],
  },
  {
    rustModulePath: clientTypesModule,
    rustConstName: "CLIENT_TYPE_CLI",
    value: rustString(CLIENT_TYPE_CLI),
    rustDoc: ["Client type value for the CLI."],
  },
  {
    rustModulePath: clientTypesModule,
    rustConstName: "CLIENT_TYPE_DESKTOP",
    value: rustString(CLIENT_TYPE_DESKTOP),
    rustDoc: ["Client type value for the desktop client."],
  },
  {
    rustModulePath: clientTypesModule,
    rustConstName: "CLIENT_TYPE_GUEST_AGENT",
    value: rustString(CLIENT_TYPE_GUEST_AGENT),
    rustDoc: ["Client type value for the guest agent."],
  },
  {
    rustModulePath: clientTypesModule,
    rustConstName: "CLIENT_TYPE_MITM_ADDON",
    value: rustString(CLIENT_TYPE_MITM_ADDON),
    rustDoc: ["Client type value for the mitmproxy addon."],
  },
  {
    rustModulePath: clientTypesModule,
    rustConstName: "CLIENT_TYPE_RUNNER",
    value: rustString(CLIENT_TYPE_RUNNER),
    rustDoc: ["Client type value for the runner."],
  },
  {
    rustModulePath: paidToolsModule,
    rustConstName: "ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR",
    value: rustString(ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR),
    rustDoc: ["Trusted environment opt-in for Codex-native image generation."],
  },
  {
    rustModulePath: paidToolsModule,
    rustConstName: "ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR",
    value: rustString(ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR),
    rustDoc: ["Trusted environment opt-in for framework-native Web Search."],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "WEB_IMAGE_UPLOAD_WHISPER",
    value: rustString(WEB_IMAGE_UPLOAD_WHISPER),
    rustDoc: [
      "Inner Voice reminder after the first saved native image in a Web turn.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "NATIVE_CONTEXT_RECOVERY_PROMPT",
    value: rustString(NATIVE_CONTEXT_RECOVERY_PROMPT),
    rustDoc: [
      "Instructions for a follow-up that starts without native conversation history.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES",
    value: rustU64(ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES),
    rustDoc: [
      "Maximum serialized active-input control payload accepted by runner and guest process control.",
      "The API validates the materialized prompt against this shared limit before committing claimed chat events.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "AGENT_EXECUTION_TIMEOUT_SECONDS",
    value: rustU64(AGENT_EXECUTION_TIMEOUT_SECONDS),
    rustDoc: [
      "Maximum execution budget for one agent run, in seconds.",
      "The runner enforces this deadline and the API includes it in the agent-facing system prompt.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "AGENT_TELEMETRY_RPC_FLUSH_TIMEOUT_MS",
    value: rustU64(AGENT_TELEMETRY_RPC_FLUSH_TIMEOUT_MS),
    rustDoc: [
      "Guest deadline for all Runner RPC batches in one ordinary telemetry flush.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "AGENT_TELEMETRY_INCIDENT_ATTEMPTS",
    value: rustU64(AGENT_TELEMETRY_INCIDENT_ATTEMPTS),
    rustDoc: [
      "Maximum best-effort attempts for each changed emergency incident set.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "AGENT_TELEMETRY_INCIDENT_TIMEOUT_MS",
    value: rustU64(AGENT_TELEMETRY_INCIDENT_TIMEOUT_MS),
    rustDoc: [
      "Per-attempt emergency incident budget backed by local evidence and independent host recovery.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "AGENT_FINAL_TELEMETRY_FLUSH_TIMEOUT_MS",
    value: rustU64(AGENT_FINAL_TELEMETRY_FLUSH_TIMEOUT_MS),
    rustDoc: [
      "Final telemetry budget including in-flight and final RPC flushes, incident delivery and local settling.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "RUNNER_FINALIZING_PREDECESSOR_PROTECTION_MS",
    value: rustU64(RUNNER_FINALIZING_PREDECESSOR_PROTECTION_MS),
    rustDoc: [
      "Active completed predecessor preference: final telemetry plus guest terminal cleanup and host observation grace.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "RUNNER_JOB_TERMINAL_GRACE_MS",
    value: rustU64(RUNNER_JOB_TERMINAL_GRACE_MS),
    rustDoc: [
      "Terminal observation grace, compile-time checked against Guest cleanup plus executor host slack.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "RUNNER_JOB_TERMINAL_HOST_SLACK_MS",
    value: rustU64(RUNNER_JOB_TERMINAL_HOST_SLACK_MS),
    rustDoc: [
      "Host scheduling, observation, and terminal proof delivery allowance.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "GUEST_EXEC_OUTPUT_DRAIN_DEADLINE_MS",
    value: rustU64(GUEST_EXEC_OUTPUT_DRAIN_DEADLINE_MS),
    rustDoc: ["Maximum Guest stdout/stderr drain time after child exit."],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "GUEST_EXEC_PROCESS_CONTAINMENT_KILL_EMPTY_TIMEOUT_MS",
    value: rustU64(GUEST_EXEC_PROCESS_CONTAINMENT_KILL_EMPTY_TIMEOUT_MS),
    rustDoc: [
      "Maximum wait for a contained Guest cgroup to become empty after kill.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "GUEST_EXEC_PROCESS_CONTAINMENT_REMOVE_TIMEOUT_MS",
    value: rustU64(GUEST_EXEC_PROCESS_CONTAINMENT_REMOVE_TIMEOUT_MS),
    rustDoc: ["Maximum retry window for removing an empty Guest exec cgroup."],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "GUEST_EXEC_PROCESS_CONTAINMENT_TERM_GRACE_MS",
    value: rustU64(GUEST_EXEC_PROCESS_CONTAINMENT_TERM_GRACE_MS),
    rustDoc: [
      "Grace after signaling contained Guest descendants with SIGTERM.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "GUEST_EXEC_TERMINAL_CLEANUP_BUDGET_MS",
    value: rustU64(GUEST_EXEC_TERMINAL_CLEANUP_BUDGET_MS),
    rustDoc: [
      "Guest terminal cleanup: TERM grace plus kill, removal, and output drain.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "RUNNER_FINALIZING_HANDOFF_ACCEPTANCE_GRACE_MS",
    value: rustU64(RUNNER_FINALIZING_HANDOFF_ACCEPTANCE_GRACE_MS),
    rustDoc: [
      "Handoff acceptance grace after both predecessor finalization and successor waiting begin.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "BUILTIN_FIREWALL_CATALOG_CACHE_SCHEMA_VERSION",
    value: rustU32(BUILTIN_FIREWALL_CATALOG_CACHE_SCHEMA_VERSION),
    rustDoc: [
      "Schema version written to builtin firewall catalog cache files and accepted by the mitm addon.",
      "This value is generated for both Rust and Python consumers so cache compatibility cannot drift between them.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "BUILTIN_FIREWALL_CATALOG_MAX_BYTES",
    value: rustU64(BUILTIN_FIREWALL_CATALOG_MAX_BYTES),
    rustDoc: [
      "Maximum builtin firewall catalog response and cache size accepted by runners.",
      "This Runner wire and cache boundary is independent of the larger full connector catalog source-ingestion limit.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "RUNNER_CONTROL_MAX_BODY_BYTES",
    value: rustU64(RUNNER_CONTROL_MAX_BODY_BYTES),
    rustDoc: [
      "Maximum unencoded JSON bytes per batched Runner control request.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "RUNNER_CONTROL_MAX_RUNS",
    value: rustU64(RUNNER_CONTROL_MAX_RUNS),
    rustDoc: ["Maximum distinct Runs per batched Runner control request."],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "RUNNER_CONTROL_MAX_TARGET_PAIRS",
    value: rustU64(RUNNER_CONTROL_MAX_TARGET_PAIRS),
    rustDoc: ["Maximum Run and target pairs per connector wake request."],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "CONNECTOR_RUNTIME_SYNC_TARGETS_MAX",
    value: rustU64(CONNECTOR_RUNTIME_SYNC_TARGETS_MAX),
    rustDoc: [
      "Maximum connector runtime targets accepted by the sync endpoint.",
      "Rust runners use this shared contract value to split target batches before calling the API.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "CONNECTOR_RUNTIME_SYNC_RUN_TERMINAL_ERROR_CODE",
    value: rustString(CONNECTOR_RUNTIME_SYNC_RUN_TERMINAL_ERROR_CODE),
    rustDoc: [
      "API error code returned when connector runtime synchronization targets a terminal run.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "SESSION_BACKUP_OBSOLETE",
    value: rustString(SESSION_BACKUP_OBSOLETE),
    rustDoc: [
      "Upload-only 404 for a deleted Thread or a superseded source Run.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "PI_MODEL_CONFIG_CURRENT_GENERATION",
    value: rustU32(PI_MODEL_CONFIG_CURRENT_GENERATION),
    rustDoc: ["Current dialect-aware Pi model configuration generation."],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "PI_MODEL_CONFIG_DIALECT_TIER_GENERATION",
    value: rustU32(PI_MODEL_CONFIG_DIALECT_TIER_GENERATION),
    rustDoc: ["Additive Pi generation with dialect-constrained request tiers."],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "PI_MODEL_CONFIG_CHAT_COMPLETIONS_GENERATION",
    value: rustU32(PI_MODEL_CONFIG_CHAT_COMPLETIONS_GENERATION),
    rustDoc: ["Additive Pi generation for OpenRouter Chat Completions routes."],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "RESUME_SESSION_HISTORY_MAX_BYTES",
    value: rustU64(RESUME_SESSION_HISTORY_MAX_BYTES),
    rustDoc: [
      "Maximum resume session history blob size accepted by the API, runner, and guest verifier.",
      "Rust and TypeScript components use this shared contract value when validating resume history refs, downloads, and idle-reuse verification.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "RUNNER_CANCELLATION_RECOVERY_GRACE_MS",
    value: rustU64(RUNNER_CANCELLATION_RECOVERY_GRACE_MS),
    rustDoc: [
      "Maximum cooperative user-cancellation recovery window enforced by runners.",
      "The API stale barrier remains longer than this runner-owned deadline so delivery latency cannot release a healthy recovery early.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "CANCELLATION_RECOVERY_STALE_AFTER_MS",
    value: rustU64(CANCELLATION_RECOVERY_STALE_AFTER_MS),
    rustDoc: [
      "Maximum API admission hold after public user cancellation when recovery completion is lost.",
      "The stale queue sweep reconsiders expired recovery barriers independently of the generic queue-item age.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "RUNNER_HOSTNAME_MAX_LENGTH",
    value: rustU64(RUNNER_HOSTNAME_MAX_LENGTH),
    rustDoc: [
      "Maximum configured runner hostname length accepted by the runner-facing API.",
      "Rust runners use JavaScript UTF-16 string length semantics when enforcing this shared boundary.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "SESSION_HISTORY_ENCODING_GZIP",
    value: rustString(SESSION_HISTORY_ENCODING_GZIP),
    rustDoc: [
      "Wire and blob metadata value for gzip-compressed resume session history.",
      "Rust and TypeScript components use this shared contract value when negotiating session history uploads and execution publications.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "SESSION_HISTORY_ENCODING_IDENTITY",
    value: rustString(SESSION_HISTORY_ENCODING_IDENTITY),
    rustDoc: [
      "Wire and blob metadata value for uncompressed resume session history.",
      "Rust and TypeScript components use this shared contract value when negotiating session history uploads and execution publications.",
    ],
  },
  {
    rustModulePath: ["runners"],
    rustConstName: "SESSION_HISTORY_ENCODING_ZSTD",
    value: rustString(SESSION_HISTORY_ENCODING_ZSTD),
    rustDoc: [
      "Wire and blob metadata value for zstd-compressed resume session history.",
      "Rust and TypeScript components use this shared contract value when negotiating session history uploads and execution publications.",
    ],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "CANONICAL_GUEST_HOME_DIR",
    value: rustString(CANONICAL_GUEST_HOME_DIR),
    rustDoc: [
      "Canonical home directory path expected for the sandbox user inside runner guests.",
      "Rust and TypeScript components use this shared contract value when building runner guest paths.",
    ],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "CANONICAL_ANTIGRAVITY_SKILLS_DIR",
    value: rustString(CANONICAL_ANTIGRAVITY_SKILLS_DIR),
    rustDoc: [
      "Canonical directory for Okou-managed Antigravity Skills inside runner guests.",
    ],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "CANONICAL_CLAUDE_SKILLS_DIR",
    value: rustString(CANONICAL_CLAUDE_SKILLS_DIR),
    rustDoc: [
      "Canonical directory for Okou-managed Claude Code Skills inside runner guests.",
    ],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "CANONICAL_CODEX_SKILLS_DIR",
    value: rustString(CANONICAL_CODEX_SKILLS_DIR),
    rustDoc: [
      "Canonical directory for Okou-managed Codex Skills inside runner guests.",
    ],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "PI_SKILLS_ROOT",
    value: rustString(PI_SKILLS_ROOT),
    rustDoc: [
      "Canonical directory for Okou-managed Pi Skills inside runner guests.",
    ],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "CANONICAL_CLAUDE_CONFIG_DIR",
    value: rustString(CANONICAL_CLAUDE_CONFIG_DIR),
    rustDoc: [
      "Canonical directory for Okou-managed Claude Code configuration and session state inside runner guests.",
      "Guest launch, session capture, runner restore, and API-managed mounts use this shared path independently of the user HOME environment.",
    ],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "CANONICAL_CODEX_HOME_DIR",
    value: rustString(CANONICAL_CODEX_HOME_DIR),
    rustDoc: [
      "Canonical directory for Okou-managed Codex state inside runner guests.",
      "Guest auth, runtime configuration, session capture, and runner restore use this shared path independently of the user HOME environment.",
    ],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "CANONICAL_CODEX_SESSIONS_DIR",
    value: rustString(CANONICAL_CODEX_SESSIONS_DIR),
    rustDoc: [
      "Canonical directory for Codex session histories inside runner guests.",
    ],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "CANONICAL_WORKING_DIR",
    value: rustString(CANONICAL_WORKING_DIR),
    rustDoc: [
      "Canonical working directory path expected inside runner guests.",
      "Rust and TypeScript components use this shared contract value when building runner commands and paths.",
    ],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "PI_AGENT_DIR",
    value: rustString(PI_AGENT_DIR),
    rustDoc: [
      "Canonical Pi agent directory containing instructions, skills and native state.",
    ],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "MEMBER_MEMORY_DIR",
    value: rustString(MEMBER_MEMORY_DIR),
    rustDoc: ["Shared member Memory mount and writeback root."],
  },
  {
    rustModulePath: runnerPathsModule,
    rustConstName: "CANONICAL_PI_SESSION_DIR",
    value: rustString(CANONICAL_PI_SESSION_DIR),
    rustDoc: [
      "Official Pi JSONL session directory for the canonical guest workspace.",
      "Guest finalization validates Pi session files under this directory and runner restore materializes resume history here.",
    ],
  },
  {
    rustModulePath: storagesModule,
    rustConstName: "STORAGE_MANIFEST_MAX_FILES",
    value: rustU64(STORAGE_MANIFEST_MAX_FILES),
    rustDoc: [
      "Maximum file entries accepted in a storage manifest.",
      "Guest artifact publication and TypeScript storage webhook validation use this shared limit.",
    ],
  },
  {
    rustModulePath: storagesModule,
    rustConstName: "STORAGE_MANIFEST_MAX_PATH_BYTES",
    value: rustU64(STORAGE_MANIFEST_MAX_PATH_BYTES),
    rustDoc: [
      "Maximum cumulative UTF-8 path bytes accepted in a storage manifest.",
      "Guest artifact publication and TypeScript storage webhook validation use this shared limit.",
    ],
  },
  ...Object.entries(MODEL_PROVIDER_ENV_PLACEHOLDERS).map(([name, value]) => {
    return {
      rustModulePath: modelProviderEnvPlaceholderModule,
      rustConstName: name,
      value: rustString(value),
      rustDoc: placeholderRustDoc(name),
    };
  }),
] satisfies readonly RustConstantBinding[];
