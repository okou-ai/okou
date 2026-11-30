import { staffLegacyWorkflowBundleBackfillContract } from "@okouai/api-contracts/contracts/staff-legacy-workflow-bundle-backfill";
import { isStaffOrg } from "@okouai/core/staff-org";
import { command } from "ccstate";
import { env } from "../../lib/env";
import { resourceUnavailable } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { readWorkflowBundleBackfillProgress$ } from "../services/legacy-workflow-bundle-backfill-state.service";

const progress$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const { orgId } = get(organizationAuthContext$);
  if (!isStaffOrg(orgId)) {
    return resourceUnavailable(
      "Only staff can view Workflow migration progress",
    );
  }
  const progress = await set(readWorkflowBundleBackfillProgress$, signal);
  return {
    status: 200 as const,
    body: {
      enabled: env("LEGACY_WORKFLOW_BUNDLE_BACKFILL_ENABLED") === "true",
      ...progress,
    },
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
