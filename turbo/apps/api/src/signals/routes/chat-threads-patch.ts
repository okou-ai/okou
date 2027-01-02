import { command } from "ccstate";
import {
  chatThreadByIdContract,
  chatThreadDraftContract,
} from "@okouai/api-contracts/contracts/chat-threads";

import {
  commitDraft$,
  patchIosComposerDraft$,
} from "../services/realtime-draft.service";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { badRequestMessage } from "../../lib/error";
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
    const params = get(pathParamsOf(route));

    const bodyResult = await get(bodyResultOf(route));
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    if (route === chatThreadDraftContract.saveComposer) {
      return set(patchIosComposerDraft$, params.id, bodyResult.data, signal);
    }
    if (route.method !== "PUT") {
      return badRequestMessage("Reload the draft before editing");
    }
    return set(
      commitDraft$,
      { threadId: params.id, legacyMemberDraft },
      bodyResult.data,
      signal,
    );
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
