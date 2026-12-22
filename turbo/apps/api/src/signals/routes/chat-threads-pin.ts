import { command, type Command } from "ccstate";
import { chatThreadPinContract } from "@okouai/api-contracts/contracts/chat-threads";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf, queryOf } from "../context/request";
import { publishThreadListChanged$ } from "../external/realtime";
import { isChatThreadPinOrder } from "@okouai/core/chat-thread-pin-order";
import { badRequestMessage, notFound } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { updateOwnedChatThreadWithEvent$ } from "../services/chat-thread-owned-update.service";
import type { RouteEntry } from "../route-entry";

type OwnedChatThreadPinUpdate =
  typeof updateOwnedChatThreadWithEvent$ extends Command<
    unknown,
    [infer Args, AbortSignal]
  >
    ? Args
    : never;

export const applyOwnedChatThreadPinUpdate$ = command(
  async ({ set }, args: OwnedChatThreadPinUpdate, signal: AbortSignal) => {
    const written = await set(updateOwnedChatThreadWithEvent$, args, signal);
    signal.throwIfAborted();
    if (written === "conflict") {
      return badRequestMessage("Thread event ID is already in use");
    }
    if (!written) {
      return notFound("Chat thread not found");
    }
    await set(publishThreadListChanged$, {
      userId: args.userId,
      orgId: args.orgId,
    });
    signal.throwIfAborted();
    return { status: 204 as const, body: undefined };
  },
);

const pinInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadPinContract.pin));
  const query = get(queryOf(chatThreadPinContract.pin));
  signal.throwIfAborted();

  if (query?.pinOrder !== undefined && !isChatThreadPinOrder(query.pinOrder)) {
    return badRequestMessage("Invalid pin order");
  }
  const pinOrder = query?.pinOrder ?? null;
  const pinnedAt = nowDate();
  return await set(
    applyOwnedChatThreadPinUpdate$,
    {
      userId: auth.userId,
      orgId: auth.orgId,
      threadId: params.id,
      set: { pinnedAt, pinOrder },
      event: {
        kind: "pinned",
        eventId: query?.eventId,
        pinOrder,
        createdAt: pinnedAt,
      },
    },
    signal,
  );
});

export const chatThreadPinRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadPinContract.pin,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      pinInner$,
    ),
  },
];
