import {
  array,
  number,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { imageModelPreferenceFields } from "./image-models";
import {
  modelSettingsSchema,
  reasoningEffortSchema,
} from "./model-reasoning-effort";
import { runModelIdSchema } from "./run-model-id";

const c = initContract();

export const v2ModelProviderSchema = zEnum([
  "built-in",
  "claude",
  "codex",
  "antigravity",
]);
export type V2ModelProvider = zInfer<typeof v2ModelProviderSchema>;

export const v2ModelAvailabilitySchema = zEnum([
  "available",
  "reconnect_required",
  "plan_restricted",
]);
export type V2ModelAvailability = zInfer<typeof v2ModelAvailabilitySchema>;

export const v2ModelTierSchema = zEnum(["priority", "ultrafast"]);
export type V2ModelTier = zInfer<typeof v2ModelTierSchema>;

export const v2ModelItemSchema = object({
  id: runModelIdSchema,
  name: string(),
  provider: v2ModelProviderSchema,
  /**
   * Short display label for compact controls such as the composer trigger.
   * Rollout fallback (surface: new web/app -> old API): optional only while an
   * API build predating `shortName` may still serve or remain a rollback target;
   * make required after that API is no longer serving or retained for rollback.
   */
  shortName: string().optional(),
  /** Defaults to "available" when omitted. */
  availability: v2ModelAvailabilitySchema.optional(),
  /** Final selectable reasoning efforts for the caller's execution route. */
  efforts: array(reasoningEffortSchema).optional(),
  defaultEffort: reasoningEffortSchema.optional(),
  /** Supported service tiers for this model and caller. */
  tiers: array(v2ModelTierSchema).optional(),
  /** ChatGPT Fast usage multiplier when the priority tier is supported. */
  fastMultiplier: number().positive().optional(),
});
export type V2ModelItem = zInfer<typeof v2ModelItemSchema>;

export const v2ModelPreferenceSchema = object({
  selectedModel: runModelIdSchema.nullable(),
  serviceTier: zEnum(["priority"]).nullable(),
  modelSettings: modelSettingsSchema.default({}),
  ...imageModelPreferenceFields,
  updatedAt: string().nullable().optional(),
});
export type V2ModelPreference = zInfer<typeof v2ModelPreferenceSchema>;

export const v2ModelsResponseSchema = object({
  preference: v2ModelPreferenceSchema,
  models: array(v2ModelItemSchema),
});
export type V2ModelsResponse = zInfer<typeof v2ModelsResponseSchema>;

export {
  isV2ModelAvailable,
  isV2ModelConfigurable,
  subscriptionTypeToV2ModelProvider,
  v2ModelAvailability,
  v2ModelProviderToSubscriptionType,
  v2ModelSupportsTier,
} from "./v2-model-helpers";

export const modelsV2Contract = c.router({
  list: {
    method: "GET",
    path: "/api/v2/models",
    headers: authHeadersSchema,
    responses: {
      200: v2ModelsResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "List available models, narrowed capabilities, and current model preferences",
  },
});

export type ModelsV2Contract = typeof modelsV2Contract;
