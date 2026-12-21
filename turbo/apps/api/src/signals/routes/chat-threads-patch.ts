import { command } from "ccstate";
import {
  chatThreadByIdContract,
  chatThreadDraftContract,
} from "@okouai/api-contracts/contracts/chat-threads";

import {
  realtimeDrafts$,
  commitDraft$,
  patchIosComposerDraft$,
} from "../services/realtime-draft.service";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { updateChatThreadDraft$ } from "../services/chat-thread.service";
import { canWriteProjectReferences } from "../services/project-reference.service";
import { badRequestMessage, chatThreadNotFound } from "../../lib/error";
import type { RouteEntry } from "../route-entry";

function patchDraft(
  route:
    | typeof chatThreadByIdContract.patch
    | typeof chatThreadDraftContract.sync
    | typeof chatThreadDraftContract.syncComposer
    | typeof chatThreadDraftContract.saveComposer,
) {
  const legacyMemberDraft =
    route === chatThreadByIdContract.patch ||
    route === chatThreadDraftContract.sync;
  return command(async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(route));

    const bodyResult = await get(bodyResultOf(route));
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    if (!canWriteProjectReferences(auth, bodyResult.data.draftUserMessage)) {
      return badRequestMessage("Projects unavailable");
    }
    signal.throwIfAborted();
    const realtime = await get(realtimeDrafts$);
    signal.throwIfAborted();
    if (realtime && route === chatThreadDraftContract.saveComposer) {
      return set(patchIosComposerDraft$, params.id, bodyResult.data, signal);
    }
    if (realtime !== (route.method === "PUT")) {
      return badRequestMessage("Reload the draft before editing");
    }
    if (realtime) {
      return set(
        commitDraft$,
        { threadId: params.id, legacyMemberDraft },
        bodyResult.data,
        signal,
      );
    }
    if (bodyResult.data.sync || bodyResult.data.sent) {
      return badRequestMessage("Reload the draft before editing");
    }
    const saved = await set(
      updateChatThreadDraft$,
      {
        legacyMemberDraft,
        threadId: params.id,
        orgId: auth.orgId,
        userId: auth.userId,
        suggestionPreset: bodyResult.data.suggestionPreset,
        draftUserMessage: bodyResult.data.draftUserMessage ?? null,
        draftAttachments: bodyResult.data.draftAttachments ?? null,
      },
      signal,
    );
    signal.throwIfAborted();

    if (!saved && !legacyMemberDraft) {
      return chatThreadNotFound();
    }
    return { status: 204 as const, body: undefined };
  });
}

export const chatThreadPatchRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadDraftContract.sync,
    handler: authRoute(
      { requireOrganization: true },
      patchDraft(chatThreadDraftContract.sync),
    ),
  },
  {
    route: chatThreadDraftContract.syncComposer,
    handler: authRoute(
      { requireOrganization: true },
      patchDraft(chatThreadDraftContract.syncComposer),
    ),
  },
  {
    route: chatThreadByIdContract.patch,
    handler: authRoute(
      { requireOrganization: true },
      patchDraft(chatThreadByIdContract.patch),
    ),
  },
  {
    route: chatThreadDraftContract.saveComposer,
    handler: authRoute(
      { requireOrganization: true },
      patchDraft(chatThreadDraftContract.saveComposer),
    ),
  },
];
