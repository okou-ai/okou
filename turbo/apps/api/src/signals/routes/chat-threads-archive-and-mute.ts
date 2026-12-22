import { badRequestMessage, notFound } from "../../lib/error";
import { command } from "ccstate";
import {
  chatThreadArchiveContract,
  chatThreadMuteContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf, queryOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import {
  publishChatIndicatorsChangedSafely$,
  publishThreadListChanged$,
} from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import { updateOwnedChatThreadWithEvent$ } from "../services/chat-thread-owned-update.service";
import { synchronizeUserPushBadge$ } from "../services/push-notifications.service";

const changes = [
  { route: chatThreadArchiveContract.archive, patch: { archived: true } },
  { route: chatThreadArchiveContract.unarchive, patch: { archived: false } },
  { route: chatThreadMuteContract.mute, patch: { muted: true } },
  { route: chatThreadMuteContract.unmute, patch: { muted: false } },
] as const;

export const chatThreadArchiveAndMuteRoutes: readonly RouteEntry[] =
  changes.map(({ route, patch }) => {
    const changesMute = "muted" in patch;
    const update$ = command(async ({ get, set }, signal: AbortSignal) => {
      const { userId, orgId } = get(organizationAuthContext$);
      const { id } = get(pathParamsOf(route));
      const eventId = get(queryOf(route))?.eventId;
      const written = await set(
        updateOwnedChatThreadWithEvent$,
        {
          userId,
          orgId,
          threadId: id,
          set: patch,
          event: changesMute
            ? { kind: "sort_touched", muted: patch.muted, eventId }
            : { kind: patch.archived ? "archived" : "unarchived", eventId },
        },
        signal,
      );
      signal.throwIfAborted();
      if (written === "conflict") {
        return badRequestMessage("Thread event ID is already in use");
      }
      if (!written) {
        return notFound("Chat thread not found");
      }

      waitUntil(
        "sync_push_badge",
        set(synchronizeUserPushBadge$, userId, new AbortController().signal),
      );
      await set(publishThreadListChanged$, { userId, orgId });
      signal.throwIfAborted();
      // Unread indicators exclude muted threads.
      if (changesMute) {
        await set(publishChatIndicatorsChangedSafely$, { userId, orgId });
        signal.throwIfAborted();
      }
      return { status: 204 as const, body: undefined };
    });

    return {
      route,
      handler: authRoute(
        {
          requireOrganization: true,
          missingOrganizationStatus: 401,
          requiredCapability: "chat-thread:write",
        },
        update$,
      ),
    };
  });
