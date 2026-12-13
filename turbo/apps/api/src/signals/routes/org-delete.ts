import { command } from "ccstate";
import { orgDeleteContract } from "@okouai/api-contracts/contracts/org-routes";

import { organizationAuthContext$ } from "../auth/auth-context";
import { bindAuth } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { deleteOrg$ } from "../services/org-data.service";
import type { RouteEntry } from "../route-entry";

const deleteBody$ = bodyResultOf(orgDeleteContract.delete);

const deleteInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const body = await get(deleteBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }

  const result = await set(
    deleteOrg$,
    {
      orgId: auth.orgId,
      callerRole: auth.orgRole,
    },
    signal,
  );
  signal.throwIfAborted();

  if ("status" in result) {
    return result;
  }

  return { status: 200 as const, body: result };
});

const deleteRoute = bindAuth({
  requireOrganization: true,
  missingOrganizationStatus: 401,
  // Deleting a workspace is a session-only action. Sandbox and agent
  // tokens are already refused because this route declares no
  // requiredCapability, so this closes the remaining hole: a CLI PAT.
  accept: ["session"],
});

export const orgDeleteRoutes: readonly RouteEntry[] = [
  deleteRoute(orgDeleteContract.delete, deleteInner$),
];
