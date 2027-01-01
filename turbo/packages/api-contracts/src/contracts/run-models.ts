import { array } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import {
  availableRunModelSchema,
  availableRunModelsResponseSchema,
  publishedModelProviderTypeSchema,
} from "./model-providers";

const c = initContract();
/** @deprecated Use `modelsV2Contract.list` (`GET /api/v2/models`) for clients. Retained for legacy installed native apps. */
export const runModelsMainContract = c.router({
  list: {
    method: "GET",
    path: "/api/run-models",
    headers: authHeadersSchema,
    responses: {
      200: availableRunModelsResponseSchema.extend({
        models: array(
          availableRunModelSchema.extend({
            memberEffective:
              availableRunModelSchema.shape.memberEffective.extend({
                providerType: publishedModelProviderTypeSchema,
                runtimeProviderType:
                  publishedModelProviderTypeSchema.nullable(),
              }),
          }),
        ),
      }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "List Auto and the member's personal subscription models",
  },
});
