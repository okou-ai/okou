import { object, string, uuid, type infer as zInfer } from "zod";

import { initContract, authHeadersSchema } from "./base";
import { apiErrorSchema } from "./errors";
import {
  activityDetailSchema,
  logStatusSchema,
  triggerSourceSchema,
} from "../validators/logs";

export { triggerSourceSchema } from "../validators/logs";

const c = initContract();

export type TriggerSource = zInfer<typeof triggerSourceSchema>;

/**
 * Log detail response schema
 */
const logDetailSchema = activityDetailSchema;

/**
 * Logs by ID contract
 * GET /api/logs/:id
 */
export const logsByIdContract = c.router({
  getById: {
    method: "GET",
    path: "/api/logs/:id",
    headers: authHeadersSchema,
    pathParams: object({
      id: string().check(uuid("Invalid log ID")),
    }),
    responses: {
      200: logDetailSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Get agent run log details by ID",
  },
});

// Contract type exports
export type LogsByIdContract = typeof logsByIdContract;

// Schema exports for reuse
export { logStatusSchema, logDetailSchema };

// Inferred type exports
export type LogStatus = zInfer<typeof logStatusSchema>;
export type LogDetail = zInfer<typeof logDetailSchema>;
