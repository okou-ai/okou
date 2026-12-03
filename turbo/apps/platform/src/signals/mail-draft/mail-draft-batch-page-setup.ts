import { command } from "ccstate";
import { createElement } from "react";

import { i18n } from "../../i18n/index.ts";
import { MailDraftBatchPage } from "../../views/mail-draft/mail-draft-batch-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import {
  mailDraftBatchPageSignals$,
  prepareMailDraftBatchPage$,
} from "./mail-draft-batch-page-state.ts";

export const setupMailDraftBatchPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    await set(prepareMailDraftBatchPage$, signal);
    signal.throwIfAborted();
    const signals = get(mailDraftBatchPageSignals$);
    set(
      updatePage$,
      createElement(MailDraftBatchPage, { key: signals?.href, signals }),
      "standalone",
    );
    set(
      updateDocumentTitle$,
      signals?.title ??
        i18n.t(($) => {
          return $.chat.mail.email;
        }),
    );
    await set(hideAppSkeleton$, signal);
    signal.throwIfAborted();
    if (signals) {
      await set(signals.initializeSelection$, signal);
      signal.throwIfAborted();
    }
  },
);
