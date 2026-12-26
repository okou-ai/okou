import { command } from "ccstate";
import { createElement } from "react";

import { i18n } from "../../i18n/index.ts";
import { MailDraftBatchPage } from "../../views/mail-draft/mail-draft-batch-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { mailDraftBatchPageSignals$ } from "./mail-draft-batch-page-state.ts";

export const setupMailDraftBatchPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const signals = get(mailDraftBatchPageSignals$);
    let stored = null;
    if (signals) {
      stored = await set(signals.preparePanel$, true, signal);
      signal.throwIfAborted();
    }
    set(
      updatePage$,
      createElement(MailDraftBatchPage, {
        key: stored ? signals?.href : undefined,
        signals,
        available: stored !== null,
      }),
      "standalone",
    );
    set(
      updateDocumentTitle$,
      stored?.title ??
        i18n.t(($) => {
          return $.chat.mail.email;
        }),
    );
    await set(hideAppSkeleton$, signal);
    signal.throwIfAborted();
  },
);
