import {
  array,
  boolean,
  enum as zEnum,
  literal,
  object,
  record,
  string,
  type infer as zInfer,
} from "zod";

import { initContract, authHeadersSchema } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

export const featureSwitchesResponseSchema = object({
  switches: record(string(), boolean()),
  effectiveSwitches: record(string(), boolean()),
});

export type FeatureSwitchesResponse = zInfer<
  typeof featureSwitchesResponseSchema
>;

export const enabledFeatureSwitchesResponseSchema = object({
  enabled: array(string()),
});

export type EnabledFeatureSwitchesResponse = zInfer<
  typeof enabledFeatureSwitchesResponseSchema
>;

export const featureSwitchRolloutStageSchema = zEnum([
  "released",
  "beta",
  "alpha",
  "internal",
]);

export type FeatureSwitchRolloutStageContract = zInfer<
  typeof featureSwitchRolloutStageSchema
>;

export const labFeatureSwitchItemSchema = object({
  key: string(),
  enabled: boolean(),
  maintainer: string(),
  description: string(),
  rolloutStage: featureSwitchRolloutStageSchema,
});

export type LabFeatureSwitchItem = zInfer<typeof labFeatureSwitchItemSchema>;

export const labFeatureSwitchesResponseSchema = object({
  items: array(labFeatureSwitchItemSchema),
});

export type LabFeatureSwitchesResponse = zInfer<
  typeof labFeatureSwitchesResponseSchema
>;

export const updateFeatureSwitchesRequestSchema = object({
  switches: record(string(), boolean()),
});

export type UpdateFeatureSwitchesRequest = zInfer<
  typeof updateFeatureSwitchesRequestSchema
>;

/**
 * Feature switches contract for /api/feature-switches
 *
 * GET /api/feature-switches/enabled: Lightweight read returning only enabled switch keys.
 * GET /api/feature-switches/lab: Full Lab catalog (visible keys, states, descriptions, maintainers, rollout stages).
 * GET /api/feature-switches: Legacy read retained for older installed clients.
 * POST /api/feature-switches: Update feature switch overrides (merge strategy). Some switches may be
 * stored at org scope.
 * DELETE /api/feature-switches: Remove current user's overrides plus org-scoped overrides controlled
 * by this endpoint.
 */
export const featureSwitchesContract = c.router({
  enabled: {
    method: "GET",
    path: "/api/feature-switches/enabled",
    headers: authHeadersSchema,
    responses: {
      200: enabledFeatureSwitchesResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Get enabled feature switch keys",
  },
  lab: {
    method: "GET",
    path: "/api/feature-switches/lab",
    headers: authHeadersSchema,
    responses: {
      200: labFeatureSwitchesResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Get Lab feature switch catalog and states",
  },
  get: {
    method: "GET",
    path: "/api/feature-switches",
    headers: authHeadersSchema,
    responses: {
      200: featureSwitchesResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Get feature switch overrides",
  },
  update: {
    method: "POST",
    path: "/api/feature-switches",
    headers: authHeadersSchema,
    body: updateFeatureSwitchesRequestSchema,
    responses: {
      200: featureSwitchesResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Update feature switch overrides",
  },
  delete: {
    method: "DELETE",
    path: "/api/feature-switches",
    headers: authHeadersSchema,
    body: c.noBody(),
    responses: {
      200: object({ deleted: literal(true) }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Delete feature switch overrides",
  },
});

export type FeatureSwitchesContract = typeof featureSwitchesContract;
