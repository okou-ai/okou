import {
  chatThreadDraftArtifactTransforms,
  threadComposerDraftArtifactTransforms,
} from "@okouai/api-contracts/client-transforms/artifact-mention-drafts";
import { computed } from "ccstate";
import { chatThreadDraftContract } from "@okouai/api-contracts/contracts/chat-threads";

import {
  realtimeDrafts$,
  realtimeDraft,
} from "../services/realtime-draft.service";
import { organizationAuthContext$ } from "../auth/auth-context";
import { chatThreadNotFound } from "../../lib/error";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf } from "../context/request";
import { chatThreadDraft } from "../services/chat-thread.service";
import type { RouteEntry } from "../route-entry";

function getThreadDraft(
  route:
    | typeof chatThreadDraftContract.get
    | typeof chatThreadDraftContract.readComposer,
) {
  const legacyMemberDraft = route === chatThreadDraftContract.get;
  return computed(async (get) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(route));
    if (await get(realtimeDrafts$)) {
      const draft = await get(
        realtimeDraft({
          threadId: params.id,
          legacyMemberDraft,
          orgId: auth.orgId,
          userId: auth.userId,
        }),
      );
      if (!draft && !legacyMemberDraft) {
        return chatThreadNotFound();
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
