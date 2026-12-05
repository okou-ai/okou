import { computed } from "ccstate";
import { logsByIdContract } from "@okouai/api-contracts/contracts/logs";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf } from "../context/request";
import { notFound } from "../../lib/error";
import { logDetail } from "../services/logs.service";
import type { RouteEntry } from "../route-entry";

const runReadAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "agent-run:read",
} as const;

const logNotFound = notFound("Log not found");

const getLogByIdInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(logsByIdContract.getById));
  const detail = await get(
    logDetail({
      runId: params.id,
      userId: auth.userId,
      orgId: auth.orgId,
    }),
  );
  if (!detail) {
    return logNotFound;
  }
  return { status: 200 as const, body: detail };
});

export const logsRoutes: readonly RouteEntry[] = [
  {
    route: logsByIdContract.getById,
    handler: authRoute(runReadAuth, getLogByIdInner$),
  },
];
