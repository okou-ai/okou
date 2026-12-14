import { command } from "ccstate";
import { desktopChatSignInTicketContract } from "@okouai/api-contracts/contracts/desktop-chat-sign-in-ticket";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { clerk$ } from "../external/clerk";
import { env } from "../../lib/env";
import { now } from "../../lib/time";
import type { RouteEntry } from "../route-entry";

// PROTOTYPE, do not merge. Validates the Desktop shell -> Electron login
// handoff on PR previews: the shell presents its own Clerk session token and
// receives a single-use ticket that the Electron child consumes.
const TICKET_TTL_SECONDS = 60;

const NOT_FOUND = {
  status: 404 as const,
  body: { error: { message: "Not found", code: "NOT_FOUND" } },
};

const createDesktopChatSignInTicket$ = command(
  async ({ get }, signal: AbortSignal) => {
    if (env("ENV") === "production") {
      return NOT_FOUND;
    }
    const auth = get(organizationAuthContext$);
    const signInToken = await get(clerk$).signInTokens.createSignInToken({
      userId: auth.userId,
      orgId: auth.orgId,
      expiresInSeconds: TICKET_TTL_SECONDS,
    });
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        ticket: signInToken.token,
        expiresAt: now() + TICKET_TTL_SECONDS * 1000,
      },
    };
  },
);

export const desktopChatSignInTicketRoutes: readonly RouteEntry[] = [
  {
    route: desktopChatSignInTicketContract.create,
    handler: authRoute(
      { accept: ["session"], requireOrganization: true },
      createDesktopChatSignInTicket$,
    ),
  },
];
