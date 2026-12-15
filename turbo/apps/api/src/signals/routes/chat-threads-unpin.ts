import { command } from "ccstate";
import { chatThreadUnpinContract } from "@okouai/api-contracts/contracts/chat-threads";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf, queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { applyOwnedChatThreadPinUpdate$ } from "./chat-threads-pin";

const unpinInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadUnpinContract.unpin));
  const query = get(queryOf(chatThreadUnpinContract.unpin));
  signal.throwIfAborted();

  return await set(
    applyOwnedChatThreadPinUpdate$,
    {
      userId: auth.userId,
      orgId: auth.orgId,
      threadId: params.id,
      set: { pinnedAt: null, pinOrder: null },
      event: {
        kind: "unpinned",
        eventId: query?.eventId,
      },
    },
    signal,
  );
});

export const chatThreadUnpinRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadUnpinContract.unpin,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      unpinInner$,
    ),
  },
];
