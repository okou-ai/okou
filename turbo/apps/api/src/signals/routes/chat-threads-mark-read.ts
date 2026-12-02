import { synchronizeUserPushBadge$ } from "../services/push-notifications.service";
import { waitUntil } from "../context/wait-until";
import { command, computed } from "ccstate";
import { chatThreadMarkReadContract } from "@okouai/api-contracts/contracts/chat-threads";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf, queryOf } from "../context/request";
import { publishChatThreadReadCursorUpdatedSafely } from "../external/realtime";
import { badRequestMessage, notFound } from "../../lib/error";
import {
  advanceChatThreadReadCursors$,
  createChatThreadReadCursor,
  createChatThreadReadPreparation,
} from "../services/chat-thread-read-state-query";
import type { RouteEntry } from "../route-entry";

const markReadQuery$ = queryOf(chatThreadMarkReadContract.markRead);
const markReadScope$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadMarkReadContract.markRead));
  return { threadId: params.id, userId: auth.userId, orgId: auth.orgId };
});
const markReadPreparation$ = computed((get) => {
  const { throughEventId } = get(markReadQuery$);
  return get(
    createChatThreadReadPreparation({
      ...get(markReadScope$),
      throughEventId,
    }),
  );
});

function staleUnreadRevision() {
  return badRequestMessage(
    "The thread was marked unread after this confirmation",
  );
}

const markReadInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  const prepared = await get(markReadPreparation$);
  signal.throwIfAborted();
  if (!prepared) {
    return notFound("Chat thread not found");
  }

  const scope = get(markReadScope$);
  const { threadId, userId, orgId } = scope;
  const { watermark } = prepared;
  const unreadRevision = get(markReadQuery$).unreadRevision?.toLowerCase();
  if (unreadRevision !== undefined) {
    if (watermark === undefined) {
      return notFound("Read boundary not found");
    }
    if (prepared.unreadRevision !== unreadRevision) {
      return staleUnreadRevision();
    }
    if (prepared.overlapsLaterTerminal) {
      return badRequestMessage("Read boundary overlaps a later terminal event");
    }
  }

  let advanced = false;
  if (
    watermark !== undefined &&
    (prepared.lastReadAt === null || watermark > prepared.lastReadAt)
  ) {
    advanced =
      (
        await set(
          advanceChatThreadReadCursors$,
          { userId, orgId, cursors: [{ threadId, watermark }], unreadRevision },
          signal,
        )
      ).length > 0;
    if (!advanced && unreadRevision !== undefined) {
      // Distinguish a concurrent acknowledgement from a newer manual reset.
      const current = await get(createChatThreadReadCursor(scope));
      signal.throwIfAborted();
      if (!current) {
        return notFound("Chat thread not found");
      }
      if (current.unreadRevision !== unreadRevision) {
        return staleUnreadRevision();
      }
    }
  }
  signal.throwIfAborted();
  const lastReadAt =
    (advanced || unreadRevision !== undefined
      ? watermark
      : prepared.lastReadAt
    )?.toISOString() ?? null;

  if (advanced) {
    // Read-state invalidation only. Thread-list shape is unchanged, and every
    // matching tab receives the user-org signal directly.
    waitUntil(
      set(synchronizeUserPushBadge$, userId, new AbortController().signal),
    );
    await publishChatThreadReadCursorUpdatedSafely(
      { userId, orgId },
      { threadId, lastReadAt },
    );
    signal.throwIfAborted();
  }

  return {
    status: 200 as const,
    body: {
      lastReadAt,
    },
  };
});

export const chatThreadMarkReadRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadMarkReadContract.markRead,
    handler: authRoute(
      { requireOrganization: true, oauthScope: "okou:chat:read" },
      markReadInner$,
    ),
  },
];
