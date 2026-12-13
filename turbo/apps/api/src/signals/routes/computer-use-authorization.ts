import { command, computed } from "ccstate";
import { computerUseAuthorizationRequestsContract } from "@okouai/api-contracts/contracts/computer-use";
import { COMPUTER_USE_REMOTE_DEVICE_GUIDANCE } from "@okouai/api-contracts/contracts/errors";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { badRequestMessage, notFound } from "../../lib/error";
import type { RouteEntry } from "../route-entry";

const createBody$ = bodyResultOf(
  computerUseAuthorizationRequestsContract.create,
);

const computerUseAuthorizationAuthOptions = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

const computerUseAuthorizationCreateAuthOptions = {
  ...computerUseAuthorizationAuthOptions,
  acceptAnySandboxCapability: true,
  accept: ["agent", "sandbox"],
} as const;

// Surfaces: existing runner / sandbox (POST /create) and old web/app -> API
// (GET / PATCH, retained in ios-routes.ts). Keep DB-free 409/404 responses
// until pre-cutover runs finish draining and replacement Web/iOS builds are
// live with client-version floors excluding pre-cutover builds (#55971).
const createAuthorizationRequestInner$ = command(
  async ({ get }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const body = await get(createBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    if (auth.tokenType !== "agent" && auth.tokenType !== "sandbox") {
      return badRequestMessage(
        "Computer Use authorization requires a run token",
      );
    }
    return {
      status: 409 as const,
      body: {
        error: {
          code: "REMOTE_DEVICE_ACCESS_REQUIRED",
          message: `${COMPUTER_USE_REMOTE_DEVICE_GUIDANCE} If the current Run lacks computer-use:write, start a new Run.`,
        },
      },
    };
  },
);

const unavailable$ = computed(() => {
  return notFound("Computer Use authorization request not found");
});

export const computerUseAuthorizationRoutes: readonly RouteEntry[] = [
  {
    route: computerUseAuthorizationRequestsContract.create,
    handler: authRoute(
      computerUseAuthorizationCreateAuthOptions,
      createAuthorizationRequestInner$,
    ),
  },
  {
    route: computerUseAuthorizationRequestsContract.get,
    handler: authRoute(computerUseAuthorizationAuthOptions, unavailable$),
  },
  {
    route: computerUseAuthorizationRequestsContract.apply,
    handler: authRoute(computerUseAuthorizationAuthOptions, unavailable$),
  },
];
