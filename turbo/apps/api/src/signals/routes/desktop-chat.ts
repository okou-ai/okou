import { command } from "ccstate";
import { desktopChatContract } from "@okouai/api-contracts/contracts/desktop-chat";
import {
  CLIENT_TYPE_DESKTOP,
  CLIENT_TYPE_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { singleton } from "../../lib/singleton";
import { now } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { sessionWithoutBrowserParty$ } from "../auth/clerk-session";
import { request$, setResHeader$ } from "../context/hono";
import {
  clerk$,
  issueDesktopChatTicket,
  verifyClerkComputerUseMembership,
} from "../external/clerk";
import type { RouteEntry } from "../route-entry";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import { settle } from "../utils";

const denied = {
  status: 403,
  body: { error: { code: "FORBIDDEN", message: "Desktop chat unavailable" } },
} as const;

// Coalesce bursts from a crashing shell within a worker. Clerk also limits
// sign-in token issuance independently of this short, bounded cooldown.
const cooldown = singleton(() => {
  return new Map<string, number>();
});
function admit(sessionId: string) {
  const entries = cooldown();
  const time = now();
  for (const [key, until] of entries) {
    if (until > time) {
      break;
    }
    entries.delete(key);
  }
  if (entries.has(sessionId) || entries.size >= 4096) {
    return false;
  }
  entries.set(sessionId, time + 5000);
  return true;
}

const ticket$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const request = get(request$);
  const auth = get(organizationAuthContext$);
  // Desktop headers are advisory. Reject browser-issued JWTs even if
  // forwarded as a Bearer token outside the original browser.
  if (
    auth.tokenType !== "session" ||
    !auth.sessionId ||
    request.header(CLIENT_TYPE_HEADER) !== CLIENT_TYPE_DESKTOP ||
    !request.header("authorization")?.startsWith("Bearer ") ||
    request.header("origin") !== undefined ||
    !(await get(sessionWithoutBrowserParty$))
  ) {
    return denied;
  }

  const { userId, orgId, sessionId } = auth;
  const context = await set(
    loadUserFeatureSwitchContext$,
    orgId,
    userId,
    signal,
  );
  if (!isFeatureEnabled(FeatureSwitchKey.DesktopWebChat, context)) {
    return denied;
  }
  signal.throwIfAborted();
  if (!admit(sessionId)) {
    set(setResHeader$, "Retry-After", "5");
    return {
      status: 429 as const,
      body: { error: { code: "RATE_LIMITED", message: "Try again later" } },
    };
  }
  const sessions = get(clerk$).sessions;
  const result = await settle(
    (async () => {
      const session = await sessions.getSession(sessionId, undefined, signal);
      if (
        session.id !== sessionId ||
        session.userId !== userId ||
        session.status !== "active" ||
        session.expireAt <= now() ||
        session.lastActiveOrganizationId !== orgId ||
        !(await verifyClerkComputerUseMembership({ userId, orgId }, signal))
      ) {
        return denied;
      }
      signal.throwIfAborted();
      const ticket = await issueDesktopChatTicket(userId, orgId);
      return { status: 200 as const, body: { ticket } };
    })(),
    signal,
  );
  signal.throwIfAborted();
  if (!result.ok) {
    return {
      status: 503 as const,
      body: { error: { code: "UNAVAILABLE", message: "Unable to start chat" } },
    };
  }
  return result.value;
});

export const desktopChatRoutes: readonly RouteEntry[] = [
  {
    route: desktopChatContract.ticket,
    handler: authRoute(
      {
        accept: ["session"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
      },
      ticket$,
    ),
  },
];
