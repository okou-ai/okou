import {
  string,
  object,
  uuid,
  undefined as zUndefined,
  type infer as zInfer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { cancelRunResponseSchema, queueResponseSchema } from "./runs";
import { runContextResponseSchema } from "../validators/run-routes";
export {
  runContextResponseSchema,
  runContextStorageMountSchema,
  type RunContextStorageMount,
  type RunContextStorageMountKind,
  type RunContextStorageMountOutcome,
} from "../validators/run-routes";

const c = initContract();

/**
 * Agent runs cancel contract (POST /api/runs/:id/cancel)
 */
export const runsCancelContract = c.router({
  cancel: {
    method: "POST",
    path: "/api/runs/:id/cancel",
    headers: authHeadersSchema,
    pathParams: object({
      id: uuid("Run ID must be a valid UUID").toLowerCase(),
    }),
    body: zUndefined(),
    responses: {
      200: cancelRunResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Cancel a pending or running run",
  },
});

/**
 * Agent runs queue contract (GET /api/runs/queue)
 */
export const runsQueueContract = c.router({
  getQueue: {
    method: "GET",
    path: "/api/runs/queue",
    query: object({ computers: string().optional() }),
    headers: authHeadersSchema,
    responses: {
      200: queueResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Get org run queue status",
  },
});

// Inferred types from Zod schemas
export type RunContextResponse = zInfer<typeof runContextResponseSchema>;

// Type exports
export type RunsCancelContract = typeof runsCancelContract;
export type RunsQueueContract = typeof runsQueueContract;
