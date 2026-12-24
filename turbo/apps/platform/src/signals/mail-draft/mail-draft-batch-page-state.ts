import { parseMailDraftBatchRefParams } from "@okouai/core/mail-draft-batch";
import { computed } from "ccstate";

import { createMailDraftBatchSignals } from "../chat-page/mail-draft-batch.ts";
import {
  createMailDraftCardSignalsRegistry,
  standaloneMailReads$,
} from "../chat-page/mail-draft.ts";
import { hash$, searchParams$ } from "../route.ts";

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.memberDrafts$.result[].gmailAttachments.files$
export const mailDraftBatchPageSignals$ = computed((get) => {
  const batchId = parseMailDraftBatchRefParams(get(searchParams$), get(hash$));
  if (batchId === null) {
    return null;
  }
  const drafts = createMailDraftCardSignalsRegistry(undefined);
  return createMailDraftBatchSignals(
    batchId,
    undefined,
    drafts,
    standaloneMailReads$,
  );
});
