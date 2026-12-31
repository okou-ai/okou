import {
  retiredIosApprovals,
  retiredIosWalletPolls,
} from "@okouai/api-contracts/contracts/retired-ios-approvals";
import { command } from "ccstate";
import { httpError, notFound, resourceUnavailable } from "../../lib/error";
import { clerkSessionAuth$ } from "../auth/clerk-session";
import { authorization$, cookie$, setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";

const missing = notFound("Approval not found");
const unavailable = resourceUnavailable("Wallet approval unavailable");

function retiredRoute(
  route: (
    typeof retiredIosApprovals | typeof retiredIosWalletPolls
  )[number]["route"],
  response: typeof missing | typeof unavailable,
): RouteEntry {
  return {
    route,
    handler: command(async ({ get, set }, signal: AbortSignal) => {
      set(setResHeader$, "Cache-Control", "no-store");
      // Use session verification only. Resolving other credential types can
      // look up tokens and update their last-used timestamps.
      const session =
        get(authorization$)?.startsWith("Bearer ") || get(cookie$)
          ? await get(clerkSessionAuth$)
          : null;
      signal.throwIfAborted();
      if (!session?.orgId) {
        return httpError(401, "UNAUTHORIZED", "Not authenticated");
      }
      if (route.method === "POST") {
        const body = await get(bodyResultOf(route));
        signal.throwIfAborted();
        if (!body.ok) {
          return body.response;
        }
      }
      return response;
    }),
  };
}

export const retiredIosApprovalRoutes: readonly RouteEntry[] = [
  ...retiredIosApprovals.map(({ route }) => {
    return retiredRoute(route, missing);
  }),
  ...retiredIosWalletPolls.map(({ route }) => {
    return retiredRoute(route, unavailable);
  }),
];
