import { retiredIosWalletPolls } from "@okouai/api-contracts/contracts/retired-ios-approvals";
import { command } from "ccstate";
import { httpError, resourceUnavailable } from "../../lib/error";
import { clerkSessionAuth$ } from "../auth/clerk-session";
import { authorization$, cookie$, setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";

const unavailable = resourceUnavailable("Wallet approval unavailable");

export const retiredIosApprovalRoutes: readonly RouteEntry[] =
  retiredIosWalletPolls.map(({ route }) => {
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
        const body = await get(bodyResultOf(route));
        signal.throwIfAborted();
        return body.ok ? unavailable : body.response;
      }),
    };
  });
