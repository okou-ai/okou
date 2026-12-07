import { object, string, enum as zEnum, type infer as zInfer } from "zod";

import { initContract, authHeadersSchema } from "./base";
import { apiErrorSchema } from "./errors";
import { imageModelIdSchema, imageModelPreferenceFields } from "./image-models";
import { runModelIdSchema } from "./run-model-id";
import {
  modelSettingsPatchSchema,
  modelSettingsSchema,
} from "./model-reasoning-effort";

const c = initContract();
const defaultServiceTierSchema = zEnum(["priority"]).nullable();
// Installed clients may still send the retired ID. The API clears it on write.
// Remove after replacement clients are live and enforced floors exclude the
// old Web, iOS and Android request shapes (okou-ai/okou#44294).
const imageModelPreferenceInputSchema = zEnum([
  "gpt-image-1",
  ...imageModelIdSchema.options,
]);

export const userModelPreferenceResponseSchema = object({
  selectedModel: runModelIdSchema.nullable(),
  serviceTier: defaultServiceTierSchema,
  modelSettings: modelSettingsSchema.default({}),
  ...imageModelPreferenceFields,
  updatedAt: string().nullable(),
});

export type UserModelPreferenceResponse = zInfer<
  typeof userModelPreferenceResponseSchema
>;

export const updateUserModelPreferenceRequestSchema = object({
  selectedModel: runModelIdSchema.nullable(),
  serviceTier: defaultServiceTierSchema,
  /** Patch only the named model; omitted preserves every stored model setting. */
  modelSettingsPatch: modelSettingsPatchSchema.optional(),
  /**
   * Partial-update semantics, not a rollout fallback: absent means "leave it
   * alone" and null clears it, so a caller that only changes the run model
   * never blanks the image default.
   */
  selectedImageModel: imageModelPreferenceInputSchema.nullable().optional(),
});

export type UpdateUserModelPreferenceRequest = zInfer<
  typeof updateUserModelPreferenceRequestSchema
>;

export const imageModelPreferenceSchema = object({
  selectedImageModel: imageModelPreferenceInputSchema.nullable(),
}).strict();

export type ImageModelPreference = zInfer<typeof imageModelPreferenceSchema>;

export const userModelPreferenceContract = c.router({
  /** @deprecated Read preferences from `modelsV2Contract.list` (`GET /api/v2/models`). Retained for legacy installed native apps. */
  get: {
    method: "GET",
    path: "/api/user-model-preference",
    headers: authHeadersSchema,
    responses: {
      200: userModelPreferenceResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Get current user's model-first preference",
  },
  update: {
    method: "PUT",
    path: "/api/user-model-preference",
    headers: authHeadersSchema,
    body: updateUserModelPreferenceRequestSchema,
    responses: {
      200: userModelPreferenceResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Update current user's model-first preference",
  },
  updateImageModel: {
    method: "PATCH",
    path: "/api/user-model-preference",
    headers: authHeadersSchema,
    body: imageModelPreferenceSchema,
    responses: {
      200: userModelPreferenceResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "Update only the current workspace member's image generation model",
  },
});

export type UserModelPreferenceContract = typeof userModelPreferenceContract;
