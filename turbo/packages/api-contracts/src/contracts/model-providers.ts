import {
  array,
  boolean,
  literal,
  number,
  object,
  record,
  string,
  url,
  uuid,
  enum as zEnum,
  unknown as zUnknown,
  type infer as zInfer,
} from "zod";

import { runModelIdSchema } from "./run-model-id";
import {
  modelProviderTypeSchema,
  publishedModelProviderTypeSchema,
  type ModelProviderFramework,
  type ModelProviderType,
} from "./model-provider-types";
export {
  isBuiltInModelProviderType,
  isPersonalSubscriptionProviderType,
  modelProviderTypeSchema,
  publishedModelProviderTypeSchema,
} from "./model-provider-types";
export type {
  BuiltInModelProviderType,
  ModelProviderFramework,
  ModelProviderType,
  PersonalSubscriptionProviderType,
} from "./model-provider-types";

export const modelProviderCodexRuntimeConfigSchema = object({
  providerId: string().regex(/^[A-Za-z0-9_-]+$/),
  name: string().min(1),
  baseUrl: url(),
  envKey: string().regex(/^[A-Za-z_][A-Za-z0-9_]*$/),
  requiresOpenaiAuth: boolean().optional(),
  wireApi: literal("responses"),
  supportsWebsockets: boolean(),
  modelCatalog: record(string(), zUnknown()).optional(),
});

export type ModelProviderCodexRuntimeConfig = zInfer<
  typeof modelProviderCodexRuntimeConfigSchema
>;

/**
 * A run model ID on the wire. The global model catalog (served by
 * `GET /api/model-catalog`) is the authority; the API validates and resolves
 * the ID against it, so clients can pass catalog models this package does
 * not list.
 */
export { runModelIdSchema };

export const modelProviderCredentialScopeSchema = zEnum(["org", "member"]);

export type ModelProviderCredentialScope = zInfer<
  typeof modelProviderCredentialScopeSchema
>;

const publishedFrameworkSchema = zEnum(["claude-code", "codex"]);
export const modelProviderFrameworkSchema = zEnum([
  ...publishedFrameworkSchema.options,
  "grok",
]);

export const MODEL_PROVIDER_LABELS = {
  "claude-code-oauth-token": "Claude Code (OAuth Token)",
  "openrouter-codex": "OpenRouter (Codex)",
  "codex-oauth-token": "ChatGPT (Codex)",
  antigravity: "Google AI",
  grok: "Grok",
  "built-in": "Built-in model",
} as const satisfies Record<ModelProviderType, string>;

export function getModelProviderPresentationLabel(
  type: ModelProviderType,
): string {
  return MODEL_PROVIDER_LABELS[type];
}

const MODEL_PROVIDER_FRAMEWORKS = {
  "claude-code-oauth-token": "claude-code",
  "openrouter-codex": "codex",
  "codex-oauth-token": "codex",
  // Existing account responses use this value. Launch uses the native agy harness.
  antigravity: "claude-code",
  grok: "grok",
  "built-in": "codex",
} as const satisfies Record<ModelProviderType, ModelProviderFramework>;

/**
 * Get framework for a model provider type
 */
export function getFrameworkForType<T extends ModelProviderType>(type: T) {
  return MODEL_PROVIDER_FRAMEWORKS[type];
}

export const modelProviderSubscriptionUsageWindowSchema = object({
  usedPercent: number().nullable(),
  remainingPercent: number().nullable(),
  resetAt: string().nullable(),
  windowSeconds: number().nullable(),
});

export const modelProviderSubscriptionModelUsageWindowSchema =
  modelProviderSubscriptionUsageWindowSchema.extend({
    key: string().min(1),
    label: string().min(1),
  });

export const modelProviderSubscriptionUsageSchema = object({
  fiveHour: modelProviderSubscriptionUsageWindowSchema.nullable(),
  weekly: modelProviderSubscriptionUsageWindowSchema.nullable(),
  monthly: modelProviderSubscriptionUsageWindowSchema.nullable().optional(),
  modelWindows: array(
    modelProviderSubscriptionModelUsageWindowSchema,
  ).optional(),
});

export const modelProviderSubscriptionCreditsSchema = object({
  balance: number().nonnegative().nullable(),
  unlimited: boolean(),
});

export const modelProviderResponseSchema = object({
  id: uuid(),
  // Present for concrete personal subscription accounts. `id` is the exact
  // credential identity pinned to a run, while `modelProviderId` is the
  // logical model route retained for compatibility with existing settings.
  modelProviderId: uuid().optional(),
  isActive: boolean().optional(),
  hideAccountIdentity: boolean().optional(),
  type: modelProviderTypeSchema,
  framework: modelProviderFrameworkSchema,
  createdAt: string(),
  updatedAt: string(),
  // OAuth account metadata populated by provider-specific connect flows. Other
  // provider types omit these.
  accountEmail: string().nullable().optional(),
  accountLabel: string().optional(),
  workspaceName: string().nullable().optional(),
  planType: string().nullable().optional(),
  // Subscription quota metadata. Providers omit these until an upstream source
  // exposes the reset cadence or next reset timestamp.
  subscriptionResetPeriod: string().nullable().optional(),
  subscriptionNextResetAt: string().nullable().optional(),
  subscriptionUsage: modelProviderSubscriptionUsageSchema.nullable().optional(),
  // The original observation when a measured window has elapsed. Display
  // estimates must stay separate from live usage and reset eligibility.
  subscriptionUsageBeforeReset: modelProviderSubscriptionUsageSchema
    .extend({ observedAt: string() })
    .optional(),
  // ISO-8601 time of the last observed usage. Null when no windows are available.
  subscriptionUsageCachedAt: string().nullable().optional(),
  // Last observed provider credits, separate from Okou credits and reset entitlements.
  // Omitted when unsupported; null means no balance is available.
  subscriptionCredits: modelProviderSubscriptionCreditsSchema
    .nullable()
    .optional(),
  // A provider capability, independent of the currently available reset credits.
  subscriptionResetSupported: boolean().optional(),
  subscriptionResetCredits: number().int().nonnegative().nullable().optional(),
  // Soonest expiry among the reset credits the account can still redeem. Null
  // when nothing expires, and also when the upstream detail read degraded to a
  // bare count, so the UI must treat it as decoration on top of the count.
  subscriptionResetCreditsNextExpiresAt: string().nullable().optional(),
  // OAuth refresh state. `needsReconnect` flips to true when the firewall's
  // refresh attempt fails (written on the model_provider_accounts row).
  // `lastRefreshErrorCode` carries the typed code from `ChatgptRefreshError`
  // (e.g. `refresh_token_expired`) so the UI can render an actionable
  // re-connect message. Both fields are always emitted for OAuth-typed
  // providers; non-OAuth types default to false / null.
  needsReconnect: boolean(),
  lastRefreshErrorCode: string().nullable(),
});

export type ModelProviderResponse = zInfer<typeof modelProviderResponseSchema>;

// Installed clients decode the provider and framework on these responses
// with closed enums. Account management can precede execution support.
export const publishedModelProviderResponseSchema = modelProviderResponseSchema
  .omit({ accountLabel: true })
  .extend({
    type: publishedModelProviderTypeSchema,
    framework: publishedFrameworkSchema,
  });
export type PublishedModelProviderResponse = zInfer<
  typeof publishedModelProviderResponseSchema
>;

/**
 * List model providers response
 */
export const modelProviderListResponseSchema = object({
  modelProviders: array(modelProviderResponseSchema),
});

export type ModelProviderListResponse = zInfer<
  typeof modelProviderListResponseSchema
>;

/**
 * Connect or update a personal subscription.
 *
 * Claude Code sends its OAuth token as `secret`. Antigravity sends its OAuth
 * refresh token as `secret`. Codex sends `authMethod: "auth_json"` with
 * `secrets.CODEX_AUTH_JSON`.
 */
export const upsertModelProviderRequestSchema = object({
  type: zEnum(["claude-code-oauth-token", "codex-oauth-token", "antigravity"]),
  secret: string().min(1).optional(),
  authMethod: string().optional(),
  secrets: record(string(), string()).optional(),
});

export type UpsertModelProviderRequest = zInfer<
  typeof upsertModelProviderRequestSchema
>;

/**
 * Upsert response includes created flag
 */
export const upsertModelProviderResponseSchema = object({
  provider: publishedModelProviderResponseSchema,
  created: boolean(),
});

export const availableRunModelSchema = object({
  /** Null is Auto; any other value is a selectable personal subscription model. */
  model: runModelIdSchema.nullable(),
  modelLabel: string(),
  modelProviderId: uuid().nullable(),
  // Present on member subscription models projected from the subscription
  // catalog; absent on Auto.
  subscriptionOptions: object({
    efforts: array(
      zEnum([
        "low",
        "medium",
        "high",
        "xhigh",
        "extra",
        "max",
        "ultra",
        "ultracode",
      ]),
    ),
    serviceTier: zEnum(["priority"]).nullable(),
    ultrafastAvailable: boolean().optional(),
  }).optional(),
  // Caller-specific, response-only routing. A candidate has not captured a
  // concrete subscription account for a run.
  memberEffective: object({
    providerType: modelProviderTypeSchema,
    runtimeProviderType: modelProviderTypeSchema.nullable(),
    credentialScope: modelProviderCredentialScopeSchema,
    availability: zEnum(["available", "reconnect_required", "plan_restricted"]),
    accountSelection: zEnum(["capture_required", "not_applicable"]),
  }),
});

export type AvailableRunModel = zInfer<typeof availableRunModelSchema>;

export const availableRunModelsResponseSchema = object({
  models: array(availableRunModelSchema),
});

export type AvailableRunModelsResponse = zInfer<
  typeof availableRunModelsResponseSchema
>;
