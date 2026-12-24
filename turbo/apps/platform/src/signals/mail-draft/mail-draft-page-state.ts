import { parseTrustedPlatformLink } from "../chat-page/trusted-platform-url.ts";
import { command, computed } from "ccstate";

import {
  createMailDraftSignals,
  parseMailDraftUrl,
} from "../chat-page/mail-draft.ts";
import { pathParams$ } from "../route.ts";

export const retryMailReview$ = command(() => {
  location.reload();
});

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.gmailAttachments.files$
export const mailDraftPageSignals$ = computed((get) => {
  const mailDraftId = String(get(pathParams$)?.mailDraftId ?? "");
  const link = parseTrustedPlatformLink(`/mail/drafts/${mailDraftId}`);
  const descriptor = link && parseMailDraftUrl(link);
  return descriptor ? createMailDraftSignals(descriptor) : null;
});
