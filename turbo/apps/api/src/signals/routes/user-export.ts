import { command, computed } from "ccstate";
import { userExportContract } from "@okouai/api-contracts/contracts/user-export";

import { authContext$, organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import type { RouteEntry } from "../route-entry";
import {
  startUserExport$,
  toUserExportStartResponse,
  userExportStatus,
} from "../services/user-export.service";

const getUserExportInner$ = computed(async (get) => {
  const auth = get(authContext$);
  const body = await get(userExportStatus(auth.userId));

  return { status: 200 as const, body };
});

const postUserExportInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    signal.throwIfAborted();

    const result = await set(
      startUserExport$,
      { userId: auth.userId, orgId: auth.orgId },
      signal,
    );
    signal.throwIfAborted();

    if (result.kind === "rate_limited") {
      return {
        status: 429 as const,
        body: {
          error: {
            code: "RATE_LIMITED",
            message: "Export already completed within the last 24 hours",
          },
        },
      };
    }

    return {
      status: 202 as const,
      body: toUserExportStartResponse(result),
    };
  },
);

export const userExportRoutes: readonly RouteEntry[] = [
  {
    route: userExportContract.get,
    handler: authRoute({}, getUserExportInner$),
  },
  {
    route: userExportContract.post,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      postUserExportInner$,
    ),
  },
];
