import {
  array,
  boolean,
  object,
  string,
  uuid,
  type infer as zInfer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import {
  modelProviderResponseSchema,
  modelProviderSubscriptionUsageSchema,
} from "./model-providers";

const c = initContract();

const grokUsage = modelProviderSubscriptionUsageSchema
  .pick({ weekly: true, monthly: true })
  .partial({ weekly: true });

// The session-only preview can also be served by an identity-only API.
const grokAccount = object({
  id: uuid(),
  label: string(),
  isActive: boolean(),
  needsReconnect: boolean().optional(),
  planType: string().nullable().optional(),
  subscriptionUsage: grokUsage.nullable().optional(),
  subscriptionUsageCachedAt: string().nullable().optional(),
  subscriptionUsageBeforeReset: grokUsage
    .extend({ observedAt: string() })
    .optional(),
});
export type GrokAccount = zInfer<typeof grokAccount>;

export const thirdPartySubscriptionsMainContract = c.router({
  list: {
    method: "GET",
    path: "/api/me/3rd-party-subscriptions",
    headers: authHeadersSchema,
    query: object({
      refresh: string()
        .describe(
          "Deprecated. Ignored for compatibility. Usage comes from the latest Run observation.",
        )
        .optional(),
    }),
    responses: {
      200: object({
        subscriptions: array(modelProviderResponseSchema),
        grokAccounts: array(grokAccount).optional(),
      }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "List the requesting user's personal third-party subscriptions",
  },
});
