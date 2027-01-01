import {
  array,
  number,
  object,
  record,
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

export const publishedV2ModelProviderSchema = zEnum([
  "built-in",
  "claude",
  "codex",
  "antigravity",
]);
export type PublishedV2ModelProvider = zInfer<
  typeof publishedV2ModelProviderSchema
>;
export const v2ModelProviderSchema = zEnum([
  ...publishedV2ModelProviderSchema.options,
  "grok",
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
  /** Short display label for compact controls such as the composer trigger. */
  shortName: string(),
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
  /** Sandbox CLI details keyed by model provider, also used before linking a plan. */
  providerClis: record(
    string(),
    object({ name: string().min(1), version: string().min(1) }),
  ).optional(),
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
      // Prepare readers first. Installed Android and iOS model pickers still
      // decode the published provider enum strictly (#61895, #61896).
      200: v2ModelsResponseSchema.extend({
        models: array(
          v2ModelItemSchema.extend({
            provider: publishedV2ModelProviderSchema,
          }),
        ),
      }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "List available models, narrowed capabilities, and current model preferences",
  },
});
