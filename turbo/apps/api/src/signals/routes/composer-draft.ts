import { composerDraftArtifactTransforms } from "@okouai/api-contracts/client-transforms/artifact-mention-drafts";
import { readStoredDraftMessage } from "@okouai/api-contracts/validators/chat-threads";
import { command } from "ccstate";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { composerDrafts } from "@okouai/db/schema/composer-draft";
import { and, eq } from "drizzle-orm";

import {
  realtimeDrafts$,
  realtimeDraft,
  commitDraft$,
  patchIosComposerDraft$,
} from "../services/realtime-draft.service";
import { rememberIosDraft$ } from "../services/ios-composer-draft.service";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import { nowDate } from "../../lib/time";
import { badRequestMessage, notFound } from "../../lib/error";
import { canWriteProjectReferences } from "../services/project-reference.service";
import type { RouteEntry } from "../route-entry";

const getComposerDraft$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (await get(realtimeDrafts$)) {
    const draft = await get(
      realtimeDraft({ threadId: null, orgId: auth.orgId, userId: auth.userId }),
    );
    signal.throwIfAborted();
    if (!draft) {
      return notFound("Draft unavailable");
    }
    set(rememberIosDraft$, draft.sync);
    return { status: 200 as const, body: draft };
  }
  const [draft] = await get(db$)
    .select({
      draftUserMessage: composerDrafts.draftUserMessage,
      draftAttachments: composerDrafts.draftAttachments,
    })
    .from(composerDrafts)
    .where(
      and(
        eq(composerDrafts.userId, auth.userId),
        eq(composerDrafts.orgId, auth.orgId),
      ),
    )
    .limit(1);
  signal.throwIfAborted();

  return {
    status: 200 as const,
    body: {
      draftUserMessage: readStoredDraftMessage(draft?.draftUserMessage),
      draftAttachments: draft?.draftAttachments ?? null,
    },
  };
});

const syncComposerDraft$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const result = await get(bodyResultOf(composerDraftContract.sync));
    signal.throwIfAborted();
    if (!result.ok) {
      return result.response;
    }
    if (!(await get(realtimeDrafts$))) {
      return badRequestMessage("Reload the draft before editing");
    }
    signal.throwIfAborted();
    if (
      !canWriteProjectReferences(
        get(organizationAuthContext$),
        result.data.draftUserMessage,
      )
    ) {
      return notFound("Projects unavailable");
    }
    return set(commitDraft$, { threadId: null }, result.data, signal);
  },
);

const patchComposerDraft$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);

    const bodyResult = await get(bodyResultOf(composerDraftContract.patch));
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    if (!canWriteProjectReferences(auth, bodyResult.data.draftUserMessage)) {
      return notFound("Projects unavailable");
    }
    signal.throwIfAborted();

    if (await get(realtimeDrafts$)) {
      return set(patchIosComposerDraft$, null, bodyResult.data, signal);
    }
    if (bodyResult.data.sync || bodyResult.data.sent) {
      return badRequestMessage("Reload the draft before editing");
    }
    signal.throwIfAborted();
    const draftAttachments = bodyResult.data.draftAttachments ?? null;
    const draftUserMessage = bodyResult.data.draftUserMessage;
    const writeDb = set(writeDb$);
    const updatedAt = nowDate();
    const keyPredicate = and(
      eq(composerDrafts.userId, auth.userId),
      eq(composerDrafts.orgId, auth.orgId),
    );
    if (
      !draftUserMessage &&
      !(draftAttachments && draftAttachments.length > 0)
    ) {
      await writeDb.delete(composerDrafts).where(keyPredicate);
    } else {
      await writeDb
        .insert(composerDrafts)
        .values({
          userId: auth.userId,
          orgId: auth.orgId,
          draftUserMessage,
          draftAttachments,
          updatedAt,
        })
        .onConflictDoUpdate({
          target: [composerDrafts.userId, composerDrafts.orgId],
          set: {
            draftUserMessage,
            draftAttachments,
            updatedAt,
            draftYdoc: null,
            draftRevision: 0,
            draftEpoch: 0,
          },
        });
    }
    signal.throwIfAborted();

    return { status: 204 as const, body: undefined };
  },
);

const auth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;

export const composerDraftRoutes: readonly RouteEntry[] = [
  {
    route: composerDraftContract.get,
    handler: authRoute(auth, getComposerDraft$),
    responseTransforms: composerDraftArtifactTransforms,
  },
  {
    route: composerDraftContract.sync,
    handler: authRoute(auth, syncComposerDraft$),
  },
  {
    route: composerDraftContract.patch,
    handler: authRoute(auth, patchComposerDraft$),
  },
];
