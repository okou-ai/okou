import {
  literal,
  object,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import {
  modelProviderListResponseSchema,
  publishedModelProviderResponseSchema,
  upsertModelProviderRequestSchema,
  upsertModelProviderResponseSchema,
  publishedModelProviderTypeSchema,
} from "./model-providers";

const c = initContract();

export const resetPersonalModelProviderSubscriptionUsageRequestSchema = object({
  idempotencyKey: uuid(),
});

export const resetPersonalModelProviderSubscriptionUsageResponseSchema = object(
  {
    outcome: zEnum(["reset", "nothingToReset", "noCredit", "alreadyRedeemed"]),
  },
);

export type ResetPersonalModelProviderSubscriptionUsageResponse = zInfer<
  typeof resetPersonalModelProviderSubscriptionUsageResponseSchema
>;

/**
 * Personal (user-level) model providers main contract for /api/me/model-providers
 *
 * Personal-tier per Epic #11868: providers scoped to the authenticated user
 * within an org, no admin gate. List/upsert are gated on model-first provider
 * controls and return 404 when unavailable.
 *
 * GET: List the requesting user's personal model providers
 * POST: Create or update a personal model provider for the requesting user
 */
export const personalModelProvidersMainContract = c.router({
  list: {
    method: "GET",
    path: "/api/me/model-providers",
    headers: authHeadersSchema,
    responses: {
      200: modelProviderListResponseSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "List the requesting user's personal model providers",
  },
  upsert: {
    method: "POST",
    path: "/api/me/model-providers",
    headers: authHeadersSchema,
    body: upsertModelProviderRequestSchema,
    responses: {
      200: upsertModelProviderResponseSchema,
      201: upsertModelProviderResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary:
      "Create or update a personal model provider for the requesting user",
  },
});

/**
 * Personal model providers by type contract for /api/me/model-providers/:type
 *
 * DELETE: Delete one of the requesting user's personal model providers
 */
export const personalModelProvidersByTypeContract = c.router({
  delete: {
    method: "DELETE",
    path: "/api/me/model-providers/:type",
    headers: authHeadersSchema,
    pathParams: object({
      type: publishedModelProviderTypeSchema,
    }),
    responses: {
      204: c.noBody(),
      401: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Delete a personal model provider for the requesting user",
  },
  resetSubscriptionUsage: {
    method: "POST",
    path: "/api/me/model-providers/:type/subscription-reset",
    headers: authHeadersSchema,
    pathParams: object({
      type: publishedModelProviderTypeSchema,
    }),
    body: resetPersonalModelProviderSubscriptionUsageRequestSchema,
    responses: {
      200: resetPersonalModelProviderSubscriptionUsageResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Reset a personal model provider subscription usage window",
  },
});

/** Read one owned subscription and its last observed usage. */
export const personalSubscriptionsContract = c.router({
  get: {
    method: "GET",
    path: "/api/me/subscriptions/:id",
    headers: authHeadersSchema,
    pathParams: object({ id: uuid() }),
    responses: {
      200: publishedModelProviderResponseSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Read one personal subscription and its last observed usage",
  },
});

/** Concrete personal subscription account mutations. */
export const personalModelProviderAccountsByIdContract = c.router({
  // Settings reads the resulting account list. Unlike the installed POST
  // clients it does not need a provider-specific response to switch accounts.
  select: {
    method: "PUT",
    path: "/api/me/model-provider-accounts/:id/active",
    headers: authHeadersSchema,
    pathParams: object({ id: uuid() }),
    body: object({}),
    responses: {
      204: c.noBody(),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: object({ error: literal("Not found") }),
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Select the active personal subscription account",
  },
  activate: {
    method: "POST",
    path: "/api/me/model-provider-accounts/:id/activate",
    headers: authHeadersSchema,
    pathParams: object({ id: uuid() }),
    body: object({}),
    responses: {
      200: publishedModelProviderResponseSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Activate a personal subscription account",
  },
  delete: {
    method: "DELETE",
    path: "/api/me/model-provider-accounts/:id",
    headers: authHeadersSchema,
    pathParams: object({ id: uuid() }),
    responses: {
      204: c.noBody(),
      401: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Delete a personal subscription account",
  },
  resetSubscriptionUsage: {
    method: "POST",
    path: "/api/me/model-provider-accounts/:id/subscription-reset",
    headers: authHeadersSchema,
    pathParams: object({ id: uuid() }),
    body: resetPersonalModelProviderSubscriptionUsageRequestSchema,
    responses: {
      200: resetPersonalModelProviderSubscriptionUsageResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Reset one personal subscription account usage window",
  },
});
