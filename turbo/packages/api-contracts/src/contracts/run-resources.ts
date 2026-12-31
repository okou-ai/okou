import { object, url, uuid, enum as zEnum } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { templateGuidanceBundleSchema } from "./template-guidance-bundle";

// The download body is strict in existing CLIs. Keep the template kind out of it.
export const TEMPLATE_KIND_HEADER = "x-okou-template-kind";

const c = initContract();
const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  500: apiErrorSchema,
};

export const runResourcesContract = c.router({
  artifact: {
    method: "GET",
    path: "/api/run-resources/artifacts/:artifactId",
    headers: authHeadersSchema,
    pathParams: object({ artifactId: uuid() }),
    responses: { 200: object({ reference: url() }), ...errors },
  },
  template: {
    method: "GET",
    path: "/api/run-resources/templates/:kind/:templateId",
    headers: authHeadersSchema,
    pathParams: object({
      kind: zEnum(["custom", "presentation"]),
      templateId: uuid(),
    }),
    responses: {
      200: templateGuidanceBundleSchema.extend({ downloadUrl: url() }),
      ...errors,
    },
  },
});
