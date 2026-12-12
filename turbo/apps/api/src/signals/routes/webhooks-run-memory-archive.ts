import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import { webhookMemoryArchiveContract } from "@okouai/api-contracts/contracts/webhooks";
import { command } from "ccstate";
import { verifyFirewallToken } from "../auth/tokens";
import { authorization$, setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { readCommittedMemoryArchive$ } from "../services/runner-memory-warm.service";

const readPublishedMemoryArchive$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const authorization = get(authorization$);
    const auth = authorization?.startsWith("Bearer ")
      ? verifyFirewallToken(authorization.slice("Bearer ".length))
      : null;
    if (!auth) {
      return createErrorResponse(
        "UNAUTHORIZED",
        "Invalid host Run authorization",
      );
    }

    set(setResHeader$, "Cache-Control", "private, no-store");
    const archive = await set(readCommittedMemoryArchive$, auth, signal);
    return { status: 200 as const, body: archive ? { archive } : {} };
  },
);

export const webhooksRunMemoryArchiveRoutes: readonly RouteEntry[] = [
  {
    route: webhookMemoryArchiveContract.read,
    handler: readPublishedMemoryArchive$,
  },
];
