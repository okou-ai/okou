import { literal, object, union } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { featureGuidesContract } from "./feature-guides";
import { onboardingStatusResponseSchema } from "./onboarding";
import { orgResponseSchema } from "./orgs";
import { userPreferencesContract } from "./user-preferences";

const c = initContract();

export const appBootstrapContract = c.router({
  get: {
    method: "GET",
    path: "/api/bootstrap",
    headers: authHeadersSchema,
    responses: {
      200: object({
        org: orgResponseSchema.nullable(),
        onboarding: onboardingStatusResponseSchema,
        preferences: union([
          object({
            status: literal(200),
            body: userPreferencesContract.get.responses[200],
          }),
          object({
            status: literal(409),
            body: userPreferencesContract.get.responses[409],
          }),
        ]),
        featureGuide: featureGuidesContract.current.responses[200],
      }),
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Prefetch workspace data for the signed-in App shell",
  },
});
