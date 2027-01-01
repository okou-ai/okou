import { composerDraftArtifactTransforms } from "@okouai/api-contracts/client-transforms/artifact-mention-drafts";
import { command } from "ccstate";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";

import {
  realtimeDraft,
  commitDraft$,
  patchIosComposerDraft$,
} from "../services/realtime-draft.service";
import { rememberIosDraft$ } from "../services/ios-composer-draft.service";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { notFound } from "../../lib/error";
import type { RouteEntry } from "../route-entry";

const getComposerDraft$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const draft = await get(
    realtimeDraft({ threadId: null, orgId: auth.orgId, userId: auth.userId }),
  );
  signal.throwIfAborted();
  if (!draft) {
    return notFound("Draft unavailable");
  }
  set(rememberIosDraft$, draft.sync);
  return { status: 200 as const, body: draft };
});

const syncComposerDraft$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const result = await get(bodyResultOf(composerDraftContract.sync));
    signal.throwIfAborted();
    if (!result.ok) {
      return result.response;
    }
    return set(commitDraft$, { threadId: null }, result.data, signal);
  },
);

const patchComposerDraft$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const bodyResult = await get(bodyResultOf(composerDraftContract.patch));
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    return set(patchIosComposerDraft$, null, bodyResult.data, signal);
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
