import { boolean, iso, number, object } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();
const count = number().int().nonnegative();

/** Remove with the legacy Workflow bundle migration in #52042. */
export const staffLegacyWorkflowBundleBackfillContract = c.router({
  progress: {
    method: "GET",
    path: "/api/staff/legacy-workflow-bundle-backfill/progress",
    headers: authHeadersSchema,
    responses: {
      200: object({
        discoveryComplete: boolean(),
        undiscovered: count,
        pending: count,
        running: count,
        migrated: count,
        canonical: count,
        deleted: count,
        retryable: count,
        failed: count,
        lastActivity: iso.datetime().nullable(),
        // Based on nominal cron capacity. Null when drained or blocked by failures.
        estimatedCompletionAt: iso.datetime().nullable(),
      }),
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Read staff-only legacy Workflow bundle migration progress",
  },
});
