import { MAX_VOICE_CLIPS } from "./voice-clips";
import { executionContentBundlesSchema } from "./content-bundle";
import {
  array,
  boolean,
  coerce,
  discriminatedUnion,
  iso,
  literal,
  number,
  object,
  record,
  string,
  union,
  url,
  uuid,
  enum as zEnum,
  ZodIssueCode,
  type RefinementCtx,
  type infer as zInfer,
} from "zod";
import { MIN_EPOCH_MS_TIMESTAMP } from "./api-start-time";
import {
  executionFirewallInlineEntrySchema,
  executionFirewallsSchema,
  firewallApiSchema,
  networkPoliciesSchema,
  networkPolicySchema,
  runnerBuiltinFirewallSchema,
} from "@okouai/connectors/firewall-contracts";
import { authHeadersSchema, initContract } from "./base";
import { connectorSlugSchema } from "./connector-identity";
import { apiErrorSchema } from "./errors";
import { modelProviderCodexRuntimeConfigSchema } from "./model-providers";
import {
  CANONICAL_GUEST_HOME_DIR,
  CANONICAL_WORKING_DIR,
  runnerGroupSchema,
  runnerHeartbeatGenerationSchema,
  runnerHostnameSchema,
} from "./runner-primitives";

export {
  MIN_EPOCH_MS_TIMESTAMP,
  elapsedSinceApiStartMs,
} from "./api-start-time";

export { BUILTIN_FIREWALL_CATALOG_MAX_BYTES } from "@okouai/connectors/connector-catalog/contracts";

export {
  CANONICAL_GUEST_HOME_DIR,
  CANONICAL_WORKING_DIR,
  homeReuseResultSchema,
  OFFICIAL_RUNNER_TOKEN_PREFIX,
  RUNNER_HOSTNAME_MAX_LENGTH,
  RUNNER_VERSION_MAX_LENGTH,
  runnerGroupSchema,
  runnerHeartbeatGenerationSchema,
  runnerHostnameSchema,
  runnerVersionSchema,
  sandboxReuseResultSchema,
  sandboxStartupPathSchema,
  type HomeReuseResult,
  type SandboxReuseResult,
  type SandboxStartupPath,
} from "./runner-primitives";

const c = initContract();

const apiStartTimeSchema = number().int().min(MIN_EPOCH_MS_TIMESTAMP);

export const CANONICAL_CLAUDE_CONFIG_DIR = `${CANONICAL_GUEST_HOME_DIR}/.claude`;
export const CANONICAL_CLAUDE_SKILLS_DIR = `${CANONICAL_CLAUDE_CONFIG_DIR}/skills`;
export const CANONICAL_ANTIGRAVITY_SKILLS_DIR = `${CANONICAL_GUEST_HOME_DIR}/.gemini/skills`;
export const CANONICAL_CODEX_HOME_DIR = `${CANONICAL_GUEST_HOME_DIR}/.codex`;
export const CANONICAL_CODEX_SKILLS_DIR = `${CANONICAL_CODEX_HOME_DIR}/skills`;
export const CANONICAL_CODEX_SESSIONS_DIR = `${CANONICAL_CODEX_HOME_DIR}/sessions`;
const CANONICAL_CLAUDE_PROJECT_NAME = CANONICAL_WORKING_DIR.replace(
  /^\//,
  "",
).replace(/\//g, "-");
export const CANONICAL_CLAUDE_MEMORY_MOUNT_PATH = `${CANONICAL_CLAUDE_CONFIG_DIR}/projects/-${CANONICAL_CLAUDE_PROJECT_NAME}/memory`;
export const CANONICAL_CODEX_MEMORY_MOUNT_PATH = `${CANONICAL_CODEX_HOME_DIR}/memories`;
export const CANONICAL_ANTIGRAVITY_MEMORY_MOUNT_PATH = `${CANONICAL_GUEST_HOME_DIR}/.gemini/memory`;
export const PI_AGENT_DIR = `${CANONICAL_GUEST_HOME_DIR}/.pi/agent`;
export const CANONICAL_PI_MEMORY_MOUNT_PATH = `${PI_AGENT_DIR}/memory`;
export const CANONICAL_PI_SESSION_DIR = `${PI_AGENT_DIR}/sessions/--home-user-workspace--`;
// Shared resume history size contract. Rust consumers import the generated
// binding from `api_contracts::generated::constants`.
export const RESUME_SESSION_HISTORY_MAX_BYTES = 128 * 1024 * 1024;
export const ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES = 1024 * 1024;
// Shared by the runner's enforced deadline and the agent-facing system prompt
// so the documented execution budget cannot drift from runtime behavior.
export const AGENT_EXECUTION_TIMEOUT_SECONDS = 2 * 60 * 60;
// Keep telemetry's nested deadlines in one source for the API and generated
// Rust consumers. HTTP includes API/transport headroom beyond downstream ingest.
export const AGENT_TELEMETRY_INGEST_TIMEOUT_MS = 10_000;
export const AGENT_TELEMETRY_HTTP_TIMEOUT_MS =
  AGENT_TELEMETRY_INGEST_TIMEOUT_MS + 5_000;
// Emergency evidence is persisted locally and independently recovered by the
// host, so its best-effort delivery keeps a shorter per-attempt allowance.
export const AGENT_TELEMETRY_INCIDENT_ATTEMPTS = 2;
export const AGENT_TELEMETRY_INCIDENT_TIMEOUT_MS = 2_000;
// Final shutdown may await an in-flight periodic request before its final pass.
// The aggregate cap also includes incident delivery and local position writes.
export const AGENT_FINAL_TELEMETRY_FLUSH_TIMEOUT_MS =
  2 *
    (AGENT_TELEMETRY_HTTP_TIMEOUT_MS +
      AGENT_TELEMETRY_INCIDENT_ATTEMPTS * AGENT_TELEMETRY_INCIDENT_TIMEOUT_MS) +
  1_000;
// Terminal cleanup is shared with Guest exec; keep each phase in the sum so
// predecessor waiting follows the same allowance as the actual cleanup path.
export const GUEST_EXEC_PROCESS_CONTAINMENT_TERM_GRACE_MS = 500;
export const GUEST_EXEC_PROCESS_CONTAINMENT_KILL_EMPTY_TIMEOUT_MS = 1_000;
export const GUEST_EXEC_PROCESS_CONTAINMENT_REMOVE_TIMEOUT_MS = 250;
export const GUEST_EXEC_OUTPUT_DRAIN_DEADLINE_MS = 5_000;
export const GUEST_EXEC_TERMINAL_CLEANUP_BUDGET_MS =
  GUEST_EXEC_PROCESS_CONTAINMENT_TERM_GRACE_MS +
  GUEST_EXEC_PROCESS_CONTAINMENT_KILL_EMPTY_TIMEOUT_MS +
  GUEST_EXEC_PROCESS_CONTAINMENT_REMOVE_TIMEOUT_MS +
  GUEST_EXEC_OUTPUT_DRAIN_DEADLINE_MS;
export const RUNNER_JOB_TERMINAL_HOST_SLACK_MS = 3_250;
export const RUNNER_JOB_TERMINAL_GRACE_MS =
  GUEST_EXEC_TERMINAL_CLEANUP_BUDGET_MS + RUNNER_JOB_TERMINAL_HOST_SLACK_MS;
// A completed exact producer can retain its home until Guest exit is observed.
// This dedicated window does not extend ordinary home/idle routing preference.
export const RUNNER_FINALIZING_PREDECESSOR_PROTECTION_MS =
  AGENT_FINAL_TELEMETRY_FLUSH_TIMEOUT_MS + RUNNER_JOB_TERMINAL_GRACE_MS;
// Separate stage: acceptance after both host finalization and successor waiting
// have begun. Accepted handoff readiness is not limited by this grace.
export const RUNNER_FINALIZING_HANDOFF_ACCEPTANCE_GRACE_MS = 1_500;
export const SESSION_HISTORY_ENCODING_IDENTITY = "identity";
export const SESSION_HISTORY_ENCODING_GZIP = "gzip";
export const SESSION_HISTORY_ENCODING_ZSTD = "zstd";
export const CONNECTOR_RUNTIME_SYNC_TARGETS_MAX = 256;
export const CONNECTOR_RUNTIME_SYNC_RUN_TERMINAL_ERROR_CODE = "RUN_TERMINAL";
export const RUNNER_CANCELLATION_RECOVERY_GRACE_MS = 90_000;
export const CANCELLATION_RECOVERY_STALE_AFTER_MS =
  RUNNER_CANCELLATION_RECOVERY_GRACE_MS + 30_000;
export const BUILTIN_FIREWALL_CATALOG_CACHE_SCHEMA_VERSION = 1;
// Existing versioned writers stay on generation 2 until their activation slice.
export const PI_MODEL_CONFIG_CURRENT_GENERATION = 2;
export const PI_MODEL_CONFIG_DIALECT_TIER_GENERATION = 3;
// Generation 4 was the retired native carrier; Chat Completions uses 5.
export const PI_MODEL_CONFIG_CHAT_COMPLETIONS_GENERATION = 5;

const runnerProcessIdentitySchema = object({
  runnerId: uuid(),
  heartbeatGeneration: runnerHeartbeatGenerationSchema,
}).strict();

/**
 * Advisory ordering for eligible serving processes. A definite refusal lets
 * the sender select another process with compatible local resources.
 */
export const runnerPreferenceSchema = union([
  object({
    kind: literal("preference"),
    runnerIdentity: runnerProcessIdentitySchema,
    tier: zEnum(["exactSandbox", "finalizingPredecessor"]),
    expiresAt: iso.datetime({ offset: true }),
    predecessorRunId: uuid(),
  }).strict(),
  object({
    kind: literal("preference"),
    runnerIdentity: runnerProcessIdentitySchema,
    tier: literal("predecessorHome"),
    predecessorRunId: uuid(),
    expiresAt: iso.datetime({ offset: true }),
    home: discriminatedUnion("evidence", [
      object({ evidence: literal("advertised") }).strict(),
      object({
        evidence: literal("expected"),
        homeWaitUntil: iso.datetime({ offset: true }),
      }).strict(),
      object({
        evidence: literal("location"),
        homeWaitUntil: iso.datetime({ offset: true }).optional(),
      }).strict(),
    ]),
  }).strict(),
  object({
    kind: literal("preference"),
    runnerIdentity: runnerProcessIdentitySchema,
    tier: zEnum(["reusableSandbox", "homeCache"]),
    expiresAt: iso.datetime({ offset: true }),
  }).strict(),
  object({
    kind: literal("noPreference"),
    reason: zEnum(["noReuseKey", "expired", "noViableHolder", "lookupError"]),
  }).strict(),
]);

const runnerProfileListSchema = array(string());

const networkPolicyRefreshSchema = object({
  nextRefreshAt: iso.datetime({ offset: true }),
});

const networkPolicyRefreshesSchema = record(
  string(),
  networkPolicyRefreshSchema,
);

export const connectorRuntimeBuiltinTargetSchema = object({
  kind: literal("builtin"),
  connectorSlug: connectorSlugSchema,
});

export const connectorRuntimeCustomTargetSchema = object({
  kind: literal("custom"),
  customConnectorId: uuid(),
});

export const connectorRuntimeTargetSchema = discriminatedUnion("kind", [
  connectorRuntimeBuiltinTargetSchema,
  connectorRuntimeCustomTargetSchema,
]);

export const connectorRuntimeCustomTargetRegistrationSchema =
  connectorRuntimeCustomTargetSchema.extend({
    baseUrlVars: record(string(), string()),
    sourceId: uuid().optional(),
  });

export const connectorRuntimeBuiltinTargetRegistrationSchema =
  connectorRuntimeBuiltinTargetSchema.extend({
    baseUrlVars: record(string(), string()).optional(),
    sourceId: uuid().optional(),
  });

export const connectorRuntimeTargetRegistrationSchema = discriminatedUnion(
  "kind",
  [
    connectorRuntimeBuiltinTargetRegistrationSchema,
    connectorRuntimeCustomTargetRegistrationSchema,
  ],
);

export function connectorRuntimeTargetKey(
  target:
    | zInfer<typeof connectorRuntimeTargetSchema>
    | zInfer<typeof connectorRuntimeTargetRegistrationSchema>,
): string {
  return target.kind === "builtin"
    ? `builtin:${target.connectorSlug}`
    : `custom:${target.customConnectorId}`;
}

function uniqueConnectorRuntimeTargets(
  targets: readonly zInfer<typeof connectorRuntimeTargetRegistrationSchema>[],
  context: RefinementCtx,
): void {
  const seen = new Set<string>();
  for (const [index, target] of targets.entries()) {
    const key = connectorRuntimeTargetKey(target);
    if (seen.has(key)) {
      context.addIssue({
        code: "custom",
        path: [index],
        message: "Connector runtime targets must be unique",
      });
      continue;
    }
    seen.add(key);
  }
}

export const connectorRuntimeTargetsSchema = array(
  connectorRuntimeTargetRegistrationSchema,
).superRefine(uniqueConnectorRuntimeTargets);

export const agentRunConnectorDiagnosticRegistrationPayloadSchema = object({
  version: literal(1),
  targets: connectorRuntimeTargetsSchema,
}).strict();

const connectorRuntimeSyncTargetsSchema = connectorRuntimeTargetsSchema
  .min(1)
  .max(CONNECTOR_RUNTIME_SYNC_TARGETS_MAX);

export const connectorRuntimeCustomUnresolvedReasonSchema = zEnum([
  "permission-bundle-unavailable",
  "runtime-configuration-unavailable",
]);

export const connectorRuntimeBuiltinAbsentReasonSchema = literal(
  "connector-unavailable",
);

export const connectorRuntimeCustomAbsentReasonSchema = literal(
  "connector-unavailable",
);

const connectorRuntimeResultBaseSchema = object({
  nextSyncAt: iso.datetime({ offset: true }).optional(),
});

// Explicit account replacement; ordinary policy refreshes omit this binding.
export const connectorRuntimeAccountBindingSchema = object({
  connectionId: uuid(),
  baseUrlVars: record(string(), string()),
});

export const connectorRuntimeBuiltinAvailableResultSchema =
  connectorRuntimeResultBaseSchema.extend({
    target: connectorRuntimeBuiltinTargetSchema,
    state: literal("available"),
    networkPolicy: networkPolicySchema,
    accountBinding: connectorRuntimeAccountBindingSchema.optional(),
  });

export const connectorRuntimeBuiltinUnresolvedResultSchema =
  connectorRuntimeResultBaseSchema.extend({
    target: connectorRuntimeBuiltinTargetSchema,
    state: literal("unresolved"),
    reason: literal("connector-unavailable"),
  });

export const connectorRuntimeBuiltinAbsentResultSchema =
  connectorRuntimeResultBaseSchema.extend({
    target: connectorRuntimeBuiltinTargetSchema,
    state: literal("absent"),
    reason: connectorRuntimeBuiltinAbsentReasonSchema,
  });

export const connectorRuntimeCustomAvailableResultSchema =
  connectorRuntimeResultBaseSchema.extend({
    target: connectorRuntimeCustomTargetSchema,
    state: literal("available"),
    firewall: executionFirewallInlineEntrySchema.extend({
      customConnectorId: uuid(),
      firewall: executionFirewallInlineEntrySchema.shape.firewall.extend({
        apis: array(
          firewallApiSchema.extend({
            id: string().min(1),
          }),
        ),
      }),
    }),
    networkPolicy: networkPolicySchema,
    baseUrlVars: record(string(), string()),
    accountBinding: connectorRuntimeAccountBindingSchema.optional(),
  });

export const connectorRuntimeCustomUnresolvedResultSchema =
  connectorRuntimeResultBaseSchema.extend({
    target: connectorRuntimeCustomTargetSchema,
    state: literal("unresolved"),
    reason: connectorRuntimeCustomUnresolvedReasonSchema,
  });

export const connectorRuntimeCustomAbsentResultSchema =
  connectorRuntimeResultBaseSchema.extend({
    target: connectorRuntimeCustomTargetSchema,
    state: literal("absent"),
    reason: connectorRuntimeCustomAbsentReasonSchema,
  });

export const connectorRuntimeSyncResultSchema = union([
  connectorRuntimeBuiltinAvailableResultSchema,
  connectorRuntimeBuiltinUnresolvedResultSchema,
  connectorRuntimeBuiltinAbsentResultSchema,
  connectorRuntimeCustomAvailableResultSchema,
  connectorRuntimeCustomUnresolvedResultSchema,
  connectorRuntimeCustomAbsentResultSchema,
]);
const runnerBuiltinFirewallNameSchema = string()
  .min(1)
  .max(128)
  .regex(/^(?:[a-z0-9][a-z0-9-]*|model-provider:[a-z0-9][a-z0-9-]*)$/);
const runnerBuiltinFirewallCatalogResponseSchema = object({
  catalogDigest: string().regex(/^sha256:[a-f0-9]{64}$/),
  catalogVersion: string().min(1),
  firewalls: record(
    runnerBuiltinFirewallNameSchema,
    runnerBuiltinFirewallSchema,
  ),
});

/**
 * Default profile when none is specified.
 * Native profile defaults are generated from this contract and runner-dispatch.
 */
export const DEFAULT_PROFILE = "vm0/default";

export const heldSandboxStateSchema = object({
  reuseKey: string(),
  lastCompletedAt: iso.datetime({ offset: true }),
  reusableSandbox: object({
    profile: string(),
    sourceRunId: uuid(),
  }),
});

export const activeReuseProducerSchema = object({
  runId: uuid(),
  reuseKey: string(),
  profile: string(),
});

export const heldHomeStateSchema = object({
  reuseKey: string(),
  lastCompletedAt: iso.datetime({ offset: true }),
  homeCaches: array(
    object({
      profile: string(),
      homeAffinityVersion: literal(1),
      sourceRunId: uuid(),
    }),
  )
    .min(1)
    .max(8),
});

const archiveSizeSchema = number().int().min(1).max(Number.MAX_SAFE_INTEGER);

// Optional internal artifact publication behavior for a missing artifact root. Absence
// is equivalent to "fail".
export const artifactMissingRootPolicySchema = zEnum([
  "fail",
  "preserveParentVersion",
]);

export const startupMemoryInputSchema = object({
  storageId: string(),
  versionId: string(),
  archiveUrl: string().optional(),
  archiveSize: archiveSizeSchema.optional(),
  empty: boolean().optional(),
  missingRootPolicy: artifactMissingRootPolicySchema.optional(),
})
  .refine((memory) => {
    return (
      memory.empty === true ||
      (memory.archiveUrl !== undefined && memory.archiveSize !== undefined)
    );
  })
  .nullable();

const startupInputsSchema = object({
  memory: startupMemoryInputSchema,
  contentBundles: executionContentBundlesSchema,
});

/** Retained native files are disposable; Chat remains the recovery source. */
export const nativeContinuationSchema = object({
  sessionId: string()
    .min(1)
    .max(255)
    .regex(/^[A-Za-z0-9_-]+$/)
    .nullable(),
  generationRunId: uuid().nullable(),
  /** Enabled only when native context could not resume, before CLI start. */
  recoveryPrompt: string().min(1).max(4096).nullable(),
})
  .strict()
  .superRefine((native, context) => {
    if ((native.sessionId === null) !== (native.generationRunId === null)) {
      context.addIssue({
        code: "custom",
        path: ["generationRunId"],
        message: "Native identity requires its producing Run",
      });
    }
  });
export type NativeContinuation = zInfer<typeof nativeContinuationSchema>;

export const secretConnectorMetadataSchema = object({
  sourceType: zEnum(["connector", "model-provider", "platform-secret"]),
  sourceUserId: string().optional(),
  // Exact credential owner for sources that support multiple credentials.
  // Older runner payloads omit this and retain the singleton lookup path.
  sourceId: uuid().optional(),
  metadataKey: string().optional(),
});

// Keyed by the same firewall auth secret env aliases as secretConnectorMap.
export const secretConnectorMetadataMapSchema = record(
  string(),
  secretConnectorMetadataSchema,
);

export const PI_SKILLS_ROOT = `${PI_AGENT_DIR}/skills`;

const piResourceSnapshotAgentsFilesSchema = array(
  object({
    path: string().startsWith("/"),
    content: string(),
  })
    .strict()
    .readonly(),
).readonly();

const piResourceSnapshotSkillsSchema = array(
  object({
    name: string().min(1),
    description: string().min(1),
    filePath: string().startsWith("/"),
    baseDir: string().startsWith("/"),
    scope: zEnum(["user", "project", "temporary"]),
    disableModelInvocation: boolean(),
  })
    .strict()
    .readonly(),
).readonly();

export const piResourceSnapshotSchema = object({
  schemaVersion: literal(1),
  agentsFiles: piResourceSnapshotAgentsFilesSchema,
  skills: piResourceSnapshotSkillsSchema,
})
  .strict()
  .readonly();

const piApiKeyCredentialSecretNameSchema = zEnum(["OPENROUTER_API_KEY"]);

const piModelCredentialBindingSchema = discriminatedUnion("kind", [
  object({
    kind: literal("api-key"),
    environment: zEnum(["OPENAI_API_KEY"]),
    secretName: piApiKeyCredentialSecretNameSchema,
  })
    .strict()
    .readonly(),
]);

/**
 * Shared strict route invariants. Generations are separate wire contracts;
 * adding a reader must not move existing writers to a newer generation.
 */
const piModelConfigVersionedSchema = object({
  schemaVersion: union([
    literal(PI_MODEL_CONFIG_CURRENT_GENERATION),
    literal(PI_MODEL_CONFIG_DIALECT_TIER_GENERATION),
  ]),
  dialect: zEnum(["openai-responses"]),
  transport: literal("sse"),
  provider: zEnum(["openrouter"]),
  baseUrl: url(),
  model: string().min(1).max(512),
  catalogModel: string().min(1).max(512).optional(),
  thinkingLevel: zEnum([
    "off",
    "minimal",
    "low",
    "medium",
    "high",
    "xhigh",
    "max",
  ]).optional(),
  serviceTier: zEnum(["priority"]).optional(),
  credentialBindings: array(piModelCredentialBindingSchema).length(1),
}).strict();

export const piModelConfigV2Schema = piModelConfigVersionedSchema
  .safeExtend({
    schemaVersion: literal(PI_MODEL_CONFIG_CURRENT_GENERATION),
    serviceTier: zEnum(["priority"]).optional(),
  })
  .readonly();

/** Additive reader capability only; route writers activate separately in #31803. */
export const piModelConfigV3Schema = discriminatedUnion("dialect", [
  piModelConfigVersionedSchema.safeExtend({
    schemaVersion: literal(PI_MODEL_CONFIG_DIALECT_TIER_GENERATION),
    dialect: literal("openai-responses"),
    transport: zEnum(["sse"]),
    provider: zEnum(["openrouter"]),
    serviceTier: zEnum(["priority"]).optional(),
  }),
]).readonly();

/**
 * OpenRouter Chat Completions route. It has one public API-key binding and no
 * request service tier; an OpenRouter Preset owns reasoning and routing policy.
 */
export const piModelConfigV5Schema = object({
  schemaVersion: literal(PI_MODEL_CONFIG_CHAT_COMPLETIONS_GENERATION),
  dialect: literal("openai-completions"),
  transport: literal("sse"),
  provider: literal("openrouter"),
  baseUrl: url(),
  model: string().min(1).max(512),
  catalogModel: string().min(1).max(512).optional(),
  thinkingLevel: zEnum([
    "off",
    "minimal",
    "low",
    "medium",
    "high",
    "xhigh",
    "max",
  ]).optional(),
  credentialBindings: array(piModelCredentialBindingSchema)
    .length(1)
    .refine((bindings) => {
      return bindings[0]?.kind === "api-key";
    }, "Chat Completions requires exactly one API-key binding"),
})
  .strict()
  .readonly();

export const piModelConfigSchema = union([
  piModelConfigV2Schema,
  piModelConfigV3Schema,
  piModelConfigV5Schema,
]);

/**
 * Version marker for the sandbox Pi launch contract. Runtime resources are
 * discovered from Pi's canonical filesystem locations by the official loader.
 */
export const piLaunchConfigSchema = object({
  schemaVersion: literal(2),
})
  .strict()
  .readonly();

/**
 * Private launch payload the guest-agent writes for its Pi CLI child.
 *
 * Prompt-sized inputs travel through this file instead of the child's argv or
 * environment. See `crates/guest-contracts/src/env.rs`
 * (`PI_LAUNCH_PAYLOAD_FILE_ENV`) for the writer side of this contract.
 */
export const piLaunchPayloadSchema = object({
  schemaVersion: literal(1),
  appendSystemPrompt: string().nullable(),
  launchConfig: piLaunchConfigSchema,
})
  .strict()
  .readonly();

function requireCompletePiFields(
  context: {
    readonly cliAgentType?: unknown;
    readonly piSessionId?: unknown;
    readonly piLaunchConfig?: unknown;
    readonly piModelConfig?: unknown;
  },
  refinement: RefinementCtx,
  requiredFields: readonly (
    "piSessionId" | "piLaunchConfig" | "piModelConfig"
  )[] = ["piSessionId", "piLaunchConfig", "piModelConfig"],
): void {
  const expectsPi = context.cliAgentType === "pi";
  for (const field of [
    "piSessionId",
    "piLaunchConfig",
    "piModelConfig",
  ] as const) {
    const fieldPresent = context[field] !== undefined;
    if (!expectsPi && fieldPresent) {
      refinement.addIssue({
        code: "custom",
        path: [field],
        message: `${field} requires cliAgentType pi`,
      });
    } else if (expectsPi && requiredFields.includes(field) && !fieldPresent) {
      refinement.addIssue({
        code: "custom",
        path: [field],
        message: `${field} is required for cliAgentType pi`,
      });
    }
  }
}

export const integrationHeartbeatTypeSchema = zEnum([
  "telegram",
  "agentphone",
  "wechat",
  "discord",
]);

export const integrationHeartbeatConfigSchema = object({
  type: integrationHeartbeatTypeSchema,
  intervalSeconds: number().int().min(3).max(10),
});

/**
 * Complete API-owned runtime preparation, assembled before direct dispatch.
 */
const preparedExecutionContextObjectSchema = object({
  memory: startupMemoryInputSchema,
  environment: record(string(), string()).nullable(),
  platformEnvironment: record(string(), string()),
  // Connector-owned runtime vars used by proxy/firewall template resolution.
  // Original Run vars travel in the admitted launch and merge during execution preparation.
  vars: record(string(), string()).nullable(),
  nativeContinuation: nativeContinuationSchema,
  // Maps firewall auth secret env aliases (the `NAME` in `${{ secrets.NAME }}`) to
  // their connector or provider owner. Keys are env aliases, not storage secret names.
  secretConnectorMap: record(string(), string()).nullable(),
  // Same keys as secretConnectorMap; adds source details when the owner alone
  // is not enough to locate access storage (for example, personal model providers).
  secretConnectorMetadataMap: secretConnectorMetadataMapSchema.nullable(),
  // Preview evaluation escape hatch: bypass preview mock CLIs and use the real
  // agent runtime.
  realAgentInPreview: boolean().optional(),
  // Capture HTTP header names, selected safe header values, request bodies, and response bodies
  // in network logs
  captureNetworkBodies: boolean().optional(),
  // Static evaluation of FeatureSwitchKey.OkouDebug captured at run admission.
  debugRun: boolean(),
  // Static external-channel typing heartbeat schedule for runs with typing targets.
  integrationHeartbeat: integrationHeartbeatConfigSchema.nullable().optional(),
  // Dispatch timestamp for E2E timing metrics, as Unix epoch milliseconds
  apiStartTime: apiStartTimeSchema.optional(),
  // Firewall entries for proxy-side token replacement. Built-ins stay compact;
  // org custom connectors use inline firewall bodies.
  firewalls: executionFirewallsSchema,
  // Per-firewall network policies: which permissions are granted + unknownPolicy
  networkPolicies: networkPoliciesSchema,
  // Captured decisions used by runtime consumers.
  // They must match the admitted token, prompt and connector account choices.
  featureFlags: record(string(), boolean()),
  billableFirewalls: array(string()),
  // Provider the proxy reports model token usage under: a Built-in route's
  // `usage_pricing` provider (possibly an alias of the actual model), else the
  // catalog model id. Billing eligibility is decided from API-owned run context.
  modelUsageProvider: string().optional(),
  // Total-input threshold (input + cache read + cache creation) at which
  // `modelUsageProvider` usage bills the `.long_context` categories, captured
  // by the API from the run's Built-in route
  // (`model_routes.long_context_min_total_input_tokens`). `0` explicitly marks
  // a single-tier route. Without a usable positive captured threshold, the
  // addon selects the base tier; it does not reconstruct a threshold. This
  // is not supported pre-catalog pricing compatibility; see
  // docs/deployment-compatibility.md for deployment order and rollback limits.
  modelUsageLongContextMinTotalInputTokens: number()
    .int()
    .nonnegative()
    .optional(),
  // API-owned Codex provider/runtime metadata forwarded through the runner.
  codexRuntimeConfig: modelProviderCodexRuntimeConfigSchema
    .nullable()
    .optional(),
  // Pi session identity and pinned route reconstructed from the accepted Run.
  piSessionId: uuid().optional(),
  piModelConfig: piModelConfigSchema.optional(),
  cliAgentType: string(),
  // Effective authorized targets reconstructed from admitted bindings.
  connectorRuntimeTargets: connectorRuntimeTargetsSchema,
  piLaunchConfig: piLaunchConfigSchema.optional(),
  // Current preference and product default.
  userTimezone: string().optional(),
  disallowedTools: array(string()),
});

export const preparedExecutionContextSchema =
  preparedExecutionContextObjectSchema.superRefine(requireCompletePiFields);

const voiceInputSchema = object({
  fileIds: array(uuid()).min(1).max(MAX_VOICE_CLIPS),
  transcribePrompt: string().min(1),
});

export type VoiceInput = zInfer<typeof voiceInputSchema>;

/**
 * Complete execution context sent directly to the selected Runner.
 *
 * This is the canonical producer schema. The runner's `ExecutionContext` is a
 * tolerant consumer projection and intentionally does not mirror every field.
 * See `crates/runner-types/src/types.rs`.
 */
const executionContextObjectSchema = object({
  startupInputs: startupInputsSchema,
  // Chat execution telemetry context.
  isFirstRun: boolean().optional(),
  subscriptionUsageIdentity: object({
    userId: string(),
    orgId: string(),
    providerType: string().optional(),
    accountId: string().optional(),
  }),
  runId: uuid(),
  reuseKey: string().nullable().optional(),
  prompt: string(),
  voice: voiceInputSchema.optional(),
  appendSystemPrompt: string().nullable(),
  vars: record(string(), string()).nullable(),
  sandboxToken: string(),
  // Host-only resolver authority. Never export into Guest env/config/masking.
  firewallToken: string().min(1),
  environment: record(string(), string()).nullable(),
  platformEnvironment: record(string(), string()),
  nativeContinuation: nativeContinuationSchema,
  // Maps firewall auth secret env aliases (the `NAME` in `${{ secrets.NAME }}`) to
  // their connector or provider owner. Keys are env aliases, not storage secret names.
  secretConnectorMap: record(string(), string()).nullable().optional(),
  // Same keys as secretConnectorMap; adds source details when the owner alone
  // is not enough to locate access storage (for example, personal model providers).
  secretConnectorMetadataMap: secretConnectorMetadataMapSchema
    .nullable()
    .optional(),
  cliAgentType: string(),
  // Preview evaluation escape hatch: bypass preview mock CLIs and use the real
  // agent runtime.
  realAgentInPreview: boolean().optional(),
  // Capture HTTP header names, selected safe header values, request bodies, and response bodies
  // in network logs
  captureNetworkBodies: boolean().optional(),
  // Static evaluation of FeatureSwitchKey.OkouDebug captured at run admission.
  debugRun: boolean(),
  // Static external-channel typing heartbeat schedule for runs with typing targets.
  integrationHeartbeat: integrationHeartbeatConfigSchema.nullable().optional(),
  // Dispatch timestamp for E2E timing metrics, as Unix epoch milliseconds
  apiStartTime: apiStartTimeSchema.optional(),
  // User's timezone preference (IANA format, e.g., "Asia/Shanghai")
  userTimezone: string().optional(),
  // Firewall entries for proxy-side token replacement. Built-ins stay compact;
  // org custom connectors use inline firewall bodies.
  firewalls: executionFirewallsSchema.optional(),
  // Per-firewall network policies: which permissions are granted + unknownPolicy
  networkPolicies: networkPoliciesSchema.optional(),
  // Per-connector runtime network policy refresh deadlines. Used by runners to refresh
  // active sandbox policy when temporary allow grants expire.
  networkPolicyRefreshes: networkPolicyRefreshesSchema.optional(),
  // Stable connector targets pinned for this run. The runner owns this list
  // after dispatch independently of whether each target is currently available.
  connectorRuntimeTargets: connectorRuntimeTargetsSchema,
  // Tools to disable in Claude CLI (passed as --disallowed-tools)
  disallowedTools: array(string()).optional(),
  // Feature flags evaluated at job creation time (all switch states for user/org)
  featureFlags: record(string(), boolean()).optional(),
  billableFirewalls: array(string()).optional(),
  // Provider the proxy reports model token usage under: a Built-in route's
  // `usage_pricing` provider (possibly an alias of the actual model), else the
  // catalog model id. Billing eligibility is decided from API-owned run context.
  modelUsageProvider: string().optional(),
  // Total-input threshold (input + cache read + cache creation) at which
  // `modelUsageProvider` usage bills the `.long_context` categories, captured
  // by the API from the run's Built-in route
  // (`model_routes.long_context_min_total_input_tokens`). `0` explicitly marks
  // a single-tier route. Without a usable positive captured threshold, the
  // addon selects the base tier; it does not reconstruct a threshold. This
  // is not supported pre-catalog pricing compatibility; see
  // docs/deployment-compatibility.md for deployment order and rollback limits.
  modelUsageLongContextMinTotalInputTokens: number()
    .int()
    .nonnegative()
    .optional(),
  // API-owned Codex provider/runtime metadata forwarded through the runner.
  codexRuntimeConfig: modelProviderCodexRuntimeConfigSchema
    .nullable()
    .optional(),
  piSessionId: uuid().optional(),
  piLaunchConfig: piLaunchConfigSchema.optional(),
  piModelConfig: piModelConfigSchema.optional(),
});

export const executionContextSchema = executionContextObjectSchema.superRefine(
  (context, refinement) => {
    const piFields = [
      context.piSessionId,
      context.piLaunchConfig,
      context.piModelConfig,
    ];
    const expectsPi = context.cliAgentType === "pi";
    const hasMissingPiField = piFields.some((field) => {
      return field === undefined;
    });
    const hasPiField = piFields.some((field) => {
      return field !== undefined;
    });
    if (expectsPi && hasMissingPiField) {
      refinement.addIssue({
        code: "custom",
        path: ["piSessionId"],
        message:
          "Pi execution requires session, launch config, and model config",
      });
    } else if (!expectsPi && hasPiField) {
      refinement.addIssue({
        code: "custom",
        path: ["piSessionId"],
        message: "Pi execution fields require cliAgentType pi",
      });
    }
  },
);

export const runnerCancellationModeSchema = zEnum(["cooperative", "hard"]);
export type RunnerCancellationMode = zInfer<
  typeof runnerCancellationModeSchema
>;

const runCancellationIdentitySchema = object({
  protocolVersion: literal(1),
  runId: uuid(),
});

export const runnerCancellationResponseSchema = discriminatedUnion("state", [
  runCancellationIdentitySchema
    .extend({
      state: literal("present"),
      mode: runnerCancellationModeSchema.nullable(),
    })
    .strict(),
  runCancellationIdentitySchema.extend({ state: literal("gone") }).strict(),
  runCancellationIdentitySchema
    .extend({ state: literal("unavailable") })
    .strict(),
]);
export type RunnerCancellationResponse = zInfer<
  typeof runnerCancellationResponseSchema
>;

export const runnersCancellationContract = c.router({
  get: {
    method: "GET",
    path: "/api/runners/runs/:runId/cancellation",
    headers: authHeadersSchema,
    pathParams: object({ runId: uuid() }),
    query: object({
      runnerGroup: runnerGroupSchema,
      runnerId: uuid(),
      heartbeatGeneration: coerce
        .number()
        .pipe(runnerHeartbeatGenerationSchema),
    }).strict(),
    responses: {
      200: runnerCancellationResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Read the stop intent or confirmed absence of an executing Run",
  },
});

export const STEERED_INPUT_ALREADY_CONSUMED_ERROR_CODE =
  "INPUT_ALREADY_CONSUMED";
export const STEERED_INPUT_RUN_NOT_RUNNING_ERROR_CODE = "RUN_NOT_RUNNING";

export const runnerNextSteerableInputResponseSchema = object({
  input: object({
    eventId: uuid(),
    prompt: string().min(1),
    voice: voiceInputSchema.optional(),
  }).nullable(),
});

export const runnerSteeredInputResponseSchema = object({
  outcome: literal("steered"),
});

/**
 * Read the next steerable prompt or `input.budget` targeting the running run,
 * then declare it steered. The replacement retains the source event type and
 * carries the run ID. Both authenticate with the run's sandbox token.
 */
export const runnersSteerContract = c.router({
  next: {
    method: "GET",
    path: "/api/runners/runs/:runId/steerable-inputs/next",
    headers: authHeadersSchema,
    pathParams: object({
      runId: uuid(),
    }),
    responses: {
      200: runnerNextSteerableInputResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "Read the next prompt or run-targeted budget a running run may steer",
  },
  steered: {
    method: "POST",
    path: "/api/runners/runs/:runId/steerable-inputs/:eventId/steered",
    headers: authHeadersSchema,
    pathParams: object({
      runId: uuid(),
      eventId: uuid(),
    }),
    body: object({}),
    responses: {
      200: runnerSteeredInputResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema.extend({
        error: apiErrorSchema.shape.error.extend({
          code: zEnum([
            STEERED_INPUT_ALREADY_CONSUMED_ERROR_CODE,
            STEERED_INPUT_RUN_NOT_RUNNING_ERROR_CODE,
          ]),
        }),
      }),
      500: apiErrorSchema,
    },
    summary: "Declare a prompt or run-targeted budget steered into a run",
  },
});

export const runnersConnectorRuntimeSyncContract = c.router({
  sync: {
    method: "POST",
    path: "/api/runners/runs/:runId/connector-runtime/sync",
    headers: authHeadersSchema,
    pathParams: object({
      runId: uuid(),
    }),
    body: object({
      targets: connectorRuntimeSyncTargetsSchema,
    }),
    responses: {
      200: object({
        results: array(connectorRuntimeSyncResultSchema),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema.extend({
        error: apiErrorSchema.shape.error.extend({
          code: literal(CONNECTOR_RUNTIME_SYNC_RUN_TERMINAL_ERROR_CODE),
        }),
      }),
      500: apiErrorSchema,
    },
    summary: "Sync active run connector runtime targets",
  },
});

const rfc3339UtcTimestampSchema = string().regex(
  /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z$/u,
);

export const runnerSubscriptionUsageProviderTypeSchema =
  literal("codex-oauth-token");

export const runnerSubscriptionUsageClaimRequestSchema = object({
  providerType: runnerSubscriptionUsageProviderTypeSchema,
  accountId: uuid(),
}).strict();

export const runnerSubscriptionUsageSkipReasonSchema = zEnum([
  "fresh",
  "cooldown",
  "in_progress",
]);

export const runnerSubscriptionUsageStopReasonSchema = zEnum([
  "feature_disabled",
  "run_inactive",
  "provider_mismatch",
  "account_mismatch",
  "account_unavailable",
  "needs_reconnect",
  "credentials_unavailable",
]);

export const runnerSubscriptionUsageClaimResponseSchema = discriminatedUnion(
  "action",
  [
    object({
      action: literal("collect"),
      readId: uuid(),
      providerType: runnerSubscriptionUsageProviderTypeSchema,
      excludeResetCreditDetails: literal(true),
      timeoutMs: number().int().min(1000).max(60_000),
      expiresAtMs: number().int().positive().max(Number.MAX_SAFE_INTEGER),
    }).strict(),
    object({
      action: literal("skip"),
      reason: runnerSubscriptionUsageSkipReasonSchema,
      nextCheckAtMs: number().int().positive().max(Number.MAX_SAFE_INTEGER),
    }).strict(),
    object({
      action: literal("stop"),
      reason: runnerSubscriptionUsageStopReasonSchema,
    }).strict(),
  ],
);

export const runnerSubscriptionUsageGuestWindowSchema = object({
  usedPercent: number().min(0).max(100).nullable(),
  remainingPercent: number().min(0).max(100).nullable(),
  resetAt: rfc3339UtcTimestampSchema.nullable(),
  windowSeconds: number().int().positive().nullable(),
}).strict();

export const runnerSubscriptionUsageGuestWindowsSchema = object({
  fiveHour: runnerSubscriptionUsageGuestWindowSchema.nullable(),
  weekly: runnerSubscriptionUsageGuestWindowSchema.nullable(),
}).strict();

export const runnerSubscriptionUsageGuestCreditsSchema = object({
  balance: number().nonnegative().nullable(),
  unlimited: boolean(),
}).strict();

export const runnerSubscriptionUsageGuestResetCreditsSchema = object({
  availableCount: number().int().nonnegative().nullable(),
  nextExpiresAt: rfc3339UtcTimestampSchema.nullable(),
  detailsStatus: zEnum(["fetched", "excluded", "unavailable"]),
}).strict();

export const runnerSubscriptionUsageGuestSnapshotSchema = object({
  planType: string().min(1).max(64).nullable(),
  usage: runnerSubscriptionUsageGuestWindowsSchema.nullable(),
  credits: runnerSubscriptionUsageGuestCreditsSchema.nullable(),
  resetCredits: runnerSubscriptionUsageGuestResetCreditsSchema.nullable(),
}).strict();

export const runnerSubscriptionUsageGuestFailureCodeSchema = zEnum([
  "invalid_request",
  "setup_failed",
  "spawn_failed",
  "timeout",
  "cancelled",
  "output_limit_exceeded",
  "protocol_error",
  "child_exited",
  "upstream_auth",
  "upstream_rate_limited",
  "upstream_unavailable",
  "upstream_error",
  "rpc_error",
]);

export const runnerSubscriptionUsageGuestFailureSchema = object({
  code: runnerSubscriptionUsageGuestFailureCodeSchema,
  upstreamStatus: number().int().min(100).max(599).nullable(),
}).strict();

export const runnerSubscriptionUsageGuestResultSchema = object({
  provider: literal("codex"),
  status: zEnum(["ok", "error"]),
  snapshot: runnerSubscriptionUsageGuestSnapshotSchema.nullable(),
  failure: runnerSubscriptionUsageGuestFailureSchema.nullable(),
}).strict();

export const runnerSubscriptionUsageCorroboratedWindowSchema = object({
  usedPercent: number().min(0).max(100).nullable().optional(),
  limitWindowSeconds: number().int().positive().nullable().optional(),
  resetAtEpochSeconds: number().int().nonnegative().nullable().optional(),
  resetAfterSeconds: number().int().nonnegative().nullable().optional(),
}).strict();

export const runnerSubscriptionUsageCorroboratedCreditsSchema = object({
  unlimited: boolean(),
  balance: number().nonnegative().nullable(),
}).strict();

export const runnerSubscriptionUsageCorroboratedBodySchema = object({
  planType: string().min(1).max(64).nullable().optional(),
  primaryWindow: runnerSubscriptionUsageCorroboratedWindowSchema
    .nullable()
    .optional(),
  secondaryWindow: runnerSubscriptionUsageCorroboratedWindowSchema
    .nullable()
    .optional(),
  credits: runnerSubscriptionUsageCorroboratedCreditsSchema
    .nullable()
    .optional(),
  resetCreditsAvailableCount: number()
    .int()
    .nonnegative()
    .nullable()
    .optional(),
}).strict();

export const runnerSubscriptionUsageHostObservationSchema = object({
  observedAtMs: number().int().positive().max(Number.MAX_SAFE_INTEGER),
  httpStatus: number().int().min(100).max(599),
  bodyVerified: boolean(),
  body: runnerSubscriptionUsageCorroboratedBodySchema.nullable().optional(),
}).strict();

export const runnerSubscriptionUsagePublishOutcomeSchema = zEnum([
  "collected",
  "cancelled",
  "failed",
]);

export const runnerSubscriptionUsagePublishRequestSchema = object({
  readId: uuid(),
  providerType: runnerSubscriptionUsageProviderTypeSchema,
  accountId: uuid(),
  outcome: runnerSubscriptionUsagePublishOutcomeSchema,
  guestResult: runnerSubscriptionUsageGuestResultSchema.nullable().optional(),
  hostObservation: runnerSubscriptionUsageHostObservationSchema
    .nullable()
    .optional(),
}).strict();

export const runnerSubscriptionUsagePublishReasonSchema = zEnum([
  "published",
  "published_display_only",
  "cancelled",
  "auth_rejected",
  "failed",
  "missing_corroboration",
  "forged_mismatch",
  "invalid_guest_result",
  "claim_not_owned",
  "run_inactive",
  "feature_disabled",
  "account_unavailable",
]);

export const runnerSubscriptionUsagePublishResponseSchema = object({
  published: boolean(),
  reason: runnerSubscriptionUsagePublishReasonSchema,
  nextCheckAtMs: number().int().positive().max(Number.MAX_SAFE_INTEGER),
}).strict();

export const runnersSubscriptionUsageContract = c.router({
  claim: {
    method: "POST",
    path: "/api/runners/runs/:runId/subscription-usage/claim",
    headers: authHeadersSchema,
    pathParams: object({
      runId: uuid(),
    }),
    body: runnerSubscriptionUsageClaimRequestSchema,
    responses: {
      200: runnerSubscriptionUsageClaimResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "Claim a running-sandbox subscription usage read lease for an active run",
  },
  publish: {
    method: "POST",
    path: "/api/runners/runs/:runId/subscription-usage/publish",
    headers: authHeadersSchema,
    pathParams: object({
      runId: uuid(),
    }),
    body: runnerSubscriptionUsagePublishRequestSchema,
    responses: {
      200: runnerSubscriptionUsagePublishResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "Publish a host-corroborated running-sandbox subscription usage outcome",
  },
});

export const runnersBuiltinFirewallCatalogContract = c.router({
  get: {
    method: "GET",
    path: "/api/runners/builtin-firewalls",
    headers: authHeadersSchema.extend({
      "if-none-match": string().optional(),
    }),
    responses: {
      200: runnerBuiltinFirewallCatalogResponseSchema,
      304: c.noBody(),
      401: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Get the complete builtin firewall catalog for runners",
  },
});

const MAX_HEARTBEAT_HOME_CACHES = 4096;

/**
 * Runner heartbeat body — periodic state report from each runner
 */
export const heartbeatBodySchema = object({
  runnerId: uuid(),
  // Advisory locality, using the selected process identity.
  runnerHostname: runnerHostnameSchema.optional(),
  group: runnerGroupSchema,
  snapshotGeneration: runnerHeartbeatGenerationSchema,
  snapshotSequence: number().int().positive().max(Number.MAX_SAFE_INTEGER),
  totalVcpu: number().int().nonnegative(),
  totalMemoryMb: number().int().nonnegative(),
  maxConcurrent: number().int().nonnegative(),
  allocatedVcpu: number().int().nonnegative(),
  allocatedMemoryMb: number().int().nonnegative(),
  runningCount: number().int().nonnegative(),
  admittableProfiles: runnerProfileListSchema,
  heldSandboxStates: array(heldSandboxStateSchema).max(1024),
  heldHomeStates: array(heldHomeStateSchema).max(MAX_HEARTBEAT_HOME_CACHES),
  activeReuseProducers: array(activeReuseProducerSchema).max(1024),
  ingressServiceActive: boolean(),
  mode: zEnum(["starting", "running", "draining", "stopping"]),
}).superRefine((heartbeat, ctx) => {
  const homeCacheCount = heartbeat.heldHomeStates.reduce((count, state) => {
    return count + state.homeCaches.length;
  }, 0);
  if (homeCacheCount > MAX_HEARTBEAT_HOME_CACHES) {
    ctx.addIssue({
      code: ZodIssueCode.custom,
      path: ["heldHomeStates"],
      message: `heartbeat may contain at most ${MAX_HEARTBEAT_HOME_CACHES} home caches`,
    });
  }
});

/**
 * Runners heartbeat contract - POST /api/runners/heartbeat
 * Periodic state report from runners for capacity tracking and dispatch
 */
export const runnersHeartbeatContract = c.router({
  heartbeat: {
    method: "POST",
    path: "/api/runners/heartbeat",
    headers: authHeadersSchema,
    body: heartbeatBodySchema,
    responses: {
      200: object({ ok: literal(true) }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Report runner heartbeat with capacity and state",
  },
});
export type RunnersSteerContract = typeof runnersSteerContract;
export type RunnersConnectorRuntimeSyncContract =
  typeof runnersConnectorRuntimeSyncContract;
export type RunnersSubscriptionUsageContract =
  typeof runnersSubscriptionUsageContract;
export type RunnerSubscriptionUsageClaimRequest = zInfer<
  typeof runnerSubscriptionUsageClaimRequestSchema
>;
export type RunnerSubscriptionUsageClaimResponse = zInfer<
  typeof runnerSubscriptionUsageClaimResponseSchema
>;
export type RunnerSubscriptionUsageGuestResult = zInfer<
  typeof runnerSubscriptionUsageGuestResultSchema
>;
export type RunnerSubscriptionUsageGuestSnapshot = zInfer<
  typeof runnerSubscriptionUsageGuestSnapshotSchema
>;
export type RunnerSubscriptionUsageGuestWindow = zInfer<
  typeof runnerSubscriptionUsageGuestWindowSchema
>;
export type RunnerSubscriptionUsageCorroboratedWindow = zInfer<
  typeof runnerSubscriptionUsageCorroboratedWindowSchema
>;
export type RunnerSubscriptionUsageCorroboratedBody = zInfer<
  typeof runnerSubscriptionUsageCorroboratedBodySchema
>;
export type RunnerSubscriptionUsageHostObservation = zInfer<
  typeof runnerSubscriptionUsageHostObservationSchema
>;
export type RunnerSubscriptionUsagePublishRequest = zInfer<
  typeof runnerSubscriptionUsagePublishRequestSchema
>;
export type RunnerSubscriptionUsagePublishResponse = zInfer<
  typeof runnerSubscriptionUsagePublishResponseSchema
>;
export type RunnersHeartbeatContract = typeof runnersHeartbeatContract;
export type RunnersBuiltinFirewallCatalogContract =
  typeof runnersBuiltinFirewallCatalogContract;
export type RunnerPreference = zInfer<typeof runnerPreferenceSchema>;
export type ActiveReuseProducer = zInfer<typeof activeReuseProducerSchema>;
export type HeldSandboxState = zInfer<typeof heldSandboxStateSchema>;
export type HeldHomeState = zInfer<typeof heldHomeStateSchema>;
export type ExecutionContext = zInfer<typeof executionContextSchema>;
export type PreparedExecutionContext = zInfer<
  typeof preparedExecutionContextSchema
>;
export type PiModelConfig = zInfer<typeof piModelConfigSchema>;
export type PiModelConfigV2 = zInfer<typeof piModelConfigV2Schema>;
export type PiModelConfigV3 = zInfer<typeof piModelConfigV3Schema>;
export type PiModelConfigV5 = zInfer<typeof piModelConfigV5Schema>;
export type PiModelCredentialBinding = zInfer<
  typeof piModelCredentialBindingSchema
>;
export type PiLaunchConfig = zInfer<typeof piLaunchConfigSchema>;
export type PiResourceSnapshot = zInfer<typeof piResourceSnapshotSchema>;
export type PiLaunchPayload = zInfer<typeof piLaunchPayloadSchema>;
export type NetworkPolicyRefresh = zInfer<typeof networkPolicyRefreshSchema>;
export type ConnectorRuntimeTarget = zInfer<
  typeof connectorRuntimeTargetSchema
>;
export type ConnectorRuntimeTargetRegistration = zInfer<
  typeof connectorRuntimeTargetRegistrationSchema
>;
export type AgentRunConnectorDiagnosticRegistrationPayload = zInfer<
  typeof agentRunConnectorDiagnosticRegistrationPayloadSchema
>;
export type ConnectorRuntimeCustomUnresolvedReason = zInfer<
  typeof connectorRuntimeCustomUnresolvedReasonSchema
>;
export type ConnectorRuntimeCustomAbsentReason = zInfer<
  typeof connectorRuntimeCustomAbsentReasonSchema
>;
export type ConnectorRuntimeSyncResult = zInfer<
  typeof connectorRuntimeSyncResultSchema
>;
export type RunnerBuiltinFirewallCatalogResponse = zInfer<
  typeof runnerBuiltinFirewallCatalogResponseSchema
>;
export type SecretConnectorMetadata = zInfer<
  typeof secretConnectorMetadataSchema
>;
export type StartupMemoryInput = zInfer<typeof startupMemoryInputSchema>;
export type IntegrationHeartbeatType = zInfer<
  typeof integrationHeartbeatTypeSchema
>;
export type IntegrationHeartbeatConfig = zInfer<
  typeof integrationHeartbeatConfigSchema
>;
