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
import { modelProviderResponseSchema } from "./model-providers";

const c = initContract();

// An identity in the preview has no runnable framework or verified plan.
const grokAccount = object({
  id: uuid(),
  label: string(),
  isActive: boolean(),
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

export type ThirdPartySubscriptionsMainContract =
  typeof thirdPartySubscriptionsMainContract;
