import { chatThreadMutation } from "@okouai/db/operations/chat-thread-mutation";
import { synchronizeUserPushBadge$ } from "../services/push-notifications.service";
import { organizationAuthContext$ } from "../auth/auth-context";
import { writeDb$ } from "../external/db";
import { chatThreadOrganizationPredicate } from "../services/chat-thread-organization.service";
import { waitUntil } from "../context/wait-until";
import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { chatThreadMarkUnreadContract } from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreads } from "@okouai/db/runtime/chat-thread";

import { authRoute } from "../auth/auth-route";
import { pathParamsOf } from "../context/request";
import { publishChatThreadReadCursorUpdatedSafely$ } from "../external/realtime";
import { notFound } from "../../lib/error";
import type { RouteEntry } from "../route-entry";

const markUnreadInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadMarkUnreadContract.markUnread));
  signal.throwIfAborted();

  const writeDb = set(writeDb$);

  const { rowCount } = await writeDb.execute(
    chatThreadMutation({
      kind: "runtime",
      set: { lastReadAt: null },
      where: sql`${and(
        eq(chatThreads.id, params.id),
        eq(chatThreads.userId, auth.userId),
        chatThreadOrganizationPredicate(auth.orgId),
      )}`,
    }),
  );
  signal.throwIfAborted();
  if (!rowCount) {
    return notFound("Chat thread not found");
  }
  waitUntil(
    "sync_push_badge",
    set(synchronizeUserPushBadge$, auth.userId, new AbortController().signal),
  );
  await set(
    publishChatThreadReadCursorUpdatedSafely$,
    { userId: auth.userId, orgId: auth.orgId },
    {
      threadId: params.id,
      lastReadAt: null,
    },
  );
  signal.throwIfAborted();

  return {
    status: 200 as const,
    body: {
      lastReadAt: null,
    },
  };
});

export const chatThreadMarkUnreadRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadMarkUnreadContract.markUnread,
    handler: authRoute({ requireOrganization: true }, markUnreadInner$),
  },
];
