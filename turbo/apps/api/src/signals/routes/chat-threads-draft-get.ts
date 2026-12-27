import {
  chatThreadDraftArtifactTransforms,
  threadComposerDraftArtifactTransforms,
} from "@okouai/api-contracts/client-transforms/artifact-mention-drafts";
import { command } from "ccstate";
import { chatThreadDraftContract } from "@okouai/api-contracts/contracts/chat-threads";

import {
  realtimeDrafts$,
  realtimeDraft,
} from "../services/realtime-draft.service";
import { rememberIosDraft$ } from "../services/ios-composer-draft.service";
import { organizationAuthContext$ } from "../auth/auth-context";
import { chatThreadNotFound } from "../../lib/error";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf, queryOf } from "../context/request";
import { chatThreadDraft } from "../services/chat-thread.service";
import type { RouteEntry } from "../route-entry";

function getThreadDraft(
  route:
    | typeof chatThreadDraftContract.get
    | typeof chatThreadDraftContract.readComposer,
) {
  const legacyMemberDraft = route === chatThreadDraftContract.get;
  return command(async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(route));
    if (await get(realtimeDrafts$)) {
      const replacementId = legacyMemberDraft
        ? get(queryOf(chatThreadDraftContract.get))?.replacementId
        : undefined;
      const draft = await get(
        realtimeDraft(
          {
            threadId: params.id,
            legacyMemberDraft,
            orgId: auth.orgId,
            userId: auth.userId,
          },
          replacementId,
        ),
      );
      signal.throwIfAborted();
      if (!legacyMemberDraft) {
        if (!draft) {
          return chatThreadNotFound();
        }
        set(rememberIosDraft$, draft.sync);
      }
      return {
        status: 200 as const,
        body: draft ?? { draftUserMessage: null, draftAttachments: null },
      };
    }
    const draft = await get(
      chatThreadDraft({
        threadId: params.id,
        orgId: auth.orgId,
        userId: auth.userId,
        legacyMemberDraft,
      }),
    );
    signal.throwIfAborted();
    if (!draft && !legacyMemberDraft) {
      return chatThreadNotFound();
    }
    return {
      status: 200 as const,
      body: draft ?? { draftUserMessage: null, draftAttachments: null },
    };
  });
}

export const chatThreadDraftGetRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadDraftContract.get,
    handler: authRoute(
      { requireOrganization: true },
      getThreadDraft(chatThreadDraftContract.get),
    ),
    responseTransforms: chatThreadDraftArtifactTransforms,
  },
  {
    route: chatThreadDraftContract.readComposer,
    handler: authRoute(
      { requireOrganization: true },
      getThreadDraft(chatThreadDraftContract.readComposer),
    ),
    responseTransforms: threadComposerDraftArtifactTransforms,
  },
];
