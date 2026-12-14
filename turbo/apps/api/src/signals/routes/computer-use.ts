import { command } from "ccstate";
import { computerUseHostsContract } from "@okouai/api-contracts/contracts/computer-use";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { listComputerUseHosts$ } from "../services/computer-use.service";
import { computerUseSessionHostRoutes } from "./computer-use-session-hosts";
import type { RouteEntry } from "../route-entry";

const hostsListInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const body = await set(
    listComputerUseHosts$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      ...(auth.tokenType === "agent" ? { deviceRunId: auth.runId } : {}),
    },
    signal,
  );
  signal.throwIfAborted();
  return { status: 200 as const, body };
});

const computerUseAuthOptions = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

const computerUseHostListAuthOptions = {
  ...computerUseAuthOptions,
  requiredCapability: "computer-use:write",
} as const;

export const computerUseRoutes: readonly RouteEntry[] = [
  ...computerUseSessionHostRoutes,
  {
    route: computerUseHostsContract.list,
    handler: authRoute(computerUseHostListAuthOptions, hostsListInner$),
  },
];
