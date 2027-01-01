import { synchronizeUserPushBadge$ } from "../services/push-notifications.service";
import { requestIO } from "../context/request-io";
import { command, computed } from "ccstate";
import { chatThreadMarkReadContract } from "@okouai/api-contracts/contracts/chat-threads";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf, queryOf } from "../context/request";
import { publishChatThreadReadCursorUpdatedSafely$ } from "../external/realtime";
import { badRequestMessage, notFound } from "../../lib/error";
import {
  advanceChatThreadReadCursors$,
  createChatThreadReadPreparation,
  readArchivedTerminalWatermark$,
} from "../services/chat-thread-read-state-query";
import type { RouteEntry } from "../route-entry";

const markReadQuery$ = queryOf(chatThreadMarkReadContract.markRead);
const markReadPreparation$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadMarkReadContract.markRead));
  const { throughEventId } = get(markReadQuery$);
  return get(
    createChatThreadReadPreparation({
      threadId: params.id,
      userId: auth.userId,
      orgId: auth.orgId,
      throughEventId,
    }),
  );
});

const markReadInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  const prepared = await get(markReadPreparation$);
  signal.throwIfAborted();
  if (!prepared) {
    return notFound("Chat thread not found");
  }

  const { threadId, userId, orgId } = prepared;
  const { throughEventId } = get(markReadQuery$);
  const bounded = throughEventId !== undefined;
  const terminal =
    bounded && prepared.watermark === undefined
      ? await set(
          readArchivedTerminalWatermark$,
          { threadId, throughEventId },
          signal,
        )
      : prepared;
  signal.throwIfAborted();
  const { watermark, overlapsLaterTerminal } = terminal ?? {};
  if (bounded) {
    if (watermark === undefined) {
      return notFound("Read boundary not found");
    }
    if (overlapsLaterTerminal) {
      return badRequestMessage("Read boundary overlaps a later terminal event");
    }
  }

  const advanced =
    watermark !== undefined &&
    (prepared.lastReadAt === null || watermark > prepared.lastReadAt) &&
    (
      await set(
        advanceChatThreadReadCursors$,
        { userId, orgId, cursors: [{ threadId, watermark }] },
        signal,
      )
    ).length > 0;
  signal.throwIfAborted();
  const lastReadAt =
    (advanced || bounded ? watermark : prepared.lastReadAt)?.toISOString() ??
    null;

  if (advanced) {
    // Read-state invalidation only. Thread-list shape is unchanged, and every
    // matching tab receives the user-org signal directly.
    requestIO().hint(
      set(synchronizeUserPushBadge$, userId, new AbortController().signal),
    );
    await set(
      publishChatThreadReadCursorUpdatedSafely$,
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
