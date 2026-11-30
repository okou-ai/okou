import { staffLegacyWorkflowBundleBackfillContract } from "@okouai/api-contracts/contracts/staff-legacy-workflow-bundle-backfill";
import { isStaffOrg } from "@okouai/core/staff-org";
import { command } from "ccstate";
import { resourceUnavailable } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { readWorkflowBundleBackfillProgress$ } from "../services/legacy-workflow-bundle-backfill-state.service";
import { WORKFLOW_BUNDLE_BACKFILL_BATCH_SIZE } from "../services/legacy-workflow-bundle-backfill.service";

const progress$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const { orgId } = get(organizationAuthContext$);
  if (!isStaffOrg(orgId)) {
    return resourceUnavailable(
      "Only staff can view Workflow migration progress",
    );
  }
  const progress = await set(readWorkflowBundleBackfillProgress$, signal);
  const remaining =
    progress.undiscovered +
    progress.pending +
    progress.running +
    progress.retryable;
  const estimatedCompletionAt =
    progress.failed > 0 || remaining === 0
      ? null
      : new Date(
          nowDate().getTime() +
            Math.ceil(remaining / WORKFLOW_BUNDLE_BACKFILL_BATCH_SIZE) * 60_000,
        ).toISOString();
  return {
    status: 200 as const,
    body: { ...progress, estimatedCompletionAt },
  };
});

export const staffLegacyWorkflowBundleBackfillRoutes: readonly RouteEntry[] = [
  {
    route: staffLegacyWorkflowBundleBackfillContract.progress,
    handler: authRoute(
      {
        accept: ["session"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
      },
      progress$,
    ),
  },
];
