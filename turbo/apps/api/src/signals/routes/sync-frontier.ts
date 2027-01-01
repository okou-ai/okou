import { syncFrontierContract } from "@okouai/api-contracts/contracts/sync-frontier";
import { command } from "ccstate";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { readSyncFrontier$ } from "../services/sync-frontier.service";

const read$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const { userId, orgId } = get(organizationAuthContext$);
  const query = get(queryOf(syncFrontierContract.read));
  const body = await set(readSyncFrontier$, { userId, orgId }, query, signal);
  signal.throwIfAborted();
  return { status: 200 as const, body };
});

export const syncFrontierRoutes: readonly RouteEntry[] = [
  {
    route: syncFrontierContract.read,
    handler: authRoute(
      {
        accept: ["session"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
      },
      read$,
    ),
  },
];
