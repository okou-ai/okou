import type { MailDraft } from "@okouai/api-contracts/contracts/mail";
import { updatePanelParams$ } from "../route.ts";
import { registerActiveChatEventSignals$ } from "./chat-event-signal-registry.ts";
import { createThreadMailSignals } from "./thread-mail.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { command, computed, state } from "ccstate";

import { onRef, resetSignal } from "../utils.ts";
import {
  createMailDraftCardSignalsRegistry,
  createMailWriteState,
  type MailDraftSignals,
} from "./mail-draft.ts";
import {
  createMailDraftBatchCardSignalsRegistry,
  type MailDraftBatchSignals,
} from "./mail-draft-batch.ts";
import { threadMailLocation$ } from "./thread-mail-location.ts";

export type MailPanelTarget =
  | { type: "batch-preview"; threadId: string; signals: MailDraftBatchSignals }
  | { type: "email-batch"; threadId: string; signals: MailDraftBatchSignals }
  | {
      type: "email-draft";
      threadId: string;
      signals: MailDraftSignals;
      fromMailList?: boolean;
      fromMailBatchId?: string;
    };

const panelWrites$ = computed((get) => {
  get(authenticatedSessionKey$);
  return createMailWriteState();
});

// The panel can open before the transcript exists. Its registry subscribes to
// credential and connector notices for this panel lifetime only.
const owner$ = state<string | null>(null);
const resources$ = computed((get) => {
  const writes = get(panelWrites$);
  const id = get(owner$);
  if (id === null) {
    return null;
  }
  const drafts = createMailDraftCardSignalsRegistry(id || undefined, writes);
  return {
    drafts,
    batches: createMailDraftBatchCardSignalsRegistry(
      id || undefined,
      drafts,
      resumePendingPanel$,
    ),
  };
});

// Preserve an in-flight bulk send across Back / Forward. Only the URL opens it.
const listOwner$ = state<string | null>(null);
const list$ = computed((get) => {
  const writes = get(panelWrites$);
  const threadId = get(listOwner$);
  return threadId
    ? {
        threadId,
        mail: createThreadMailSignals(
          threadId,
          createMailDraftCardSignalsRegistry(threadId, writes),
        ),
      }
    : null;
});
export const mailListPanel$ = computed((get) => {
  const location = get(threadMailLocation$);
  return location?.view === "list" && location.threadId === get(listOwner$)
    ? get(list$)
    : null;
});
export const mailPanelTarget$ = computed((get): MailPanelTarget | null => {
  const location = get(threadMailLocation$);
  const resources = get(resources$);
  if (
    !resources ||
    !location ||
    location.threadId !== get(owner$) ||
    location.view === "list"
  ) {
    return null;
  }
  const { threadId } = location;
  const batchId =
    location.view === "batch" ? location.batchId : location.fromBatchId;
  const batch =
    batchId &&
    get(resources.batches.values$).find((b) => {
      return b.batchId === batchId;
    });
  // The toolbar is local. Only expose the review or an individual draft
  // after the batch has supplied its authorized members.
  if (batch && !get(batch.memberDrafts$).length) {
    return { type: "batch-preview", threadId, signals: batch };
  }
  if (location.view === "batch") {
    return batch ? { type: "email-batch", threadId, signals: batch } : null;
  }
  if (
    batchId &&
    (!batch ||
      !get(batch.memberDrafts$).some((draft) => {
        return draft.mailDraftId === location.mailDraftId;
      }))
  ) {
    return null;
  }
  const signals = get(resources.drafts.values$).find((draft) => {
    return draft.mailDraftId === location.mailDraftId;
  });
  return signals
    ? {
        type: "email-draft",
        threadId,
        signals,
        fromMailBatchId: batchId,
        fromMailList: location.fromList,
      }
    : null;
});

// Refresh only while the list is visible, including when no transcript is mounted.
const refreshMailList$ = command(({ get, set }) => {
  const list = get(mailListPanel$);
  if (list) {
    set(list.mail.refresh$);
  }
  return Promise.resolve();
});

export const setupMailPanel$ = command(({ get, set }, signal: AbortSignal) => {
  const location = get(threadMailLocation$);
  if (!location) {
    return;
  }
  if (location.view === "list") {
    set(listOwner$, location.threadId);
    set(
      registerActiveChatEventSignals$,
      location.threadId,
      refreshMailList$,
      signal,
    );
    const list = get(mailListPanel$);
    if (list) {
      signal.addEventListener(
        "abort",
        () => {
          if (!get(list.mail.running$)) {
            set(list.mail.cancel$);
          }
        },
        { once: true },
      );
      set(list.mail.refresh$);
    }
    return;
  }
  signal.throwIfAborted();
  // Revalidate after a gap in Ably coverage without losing an uncertain-send
  // lock when switching between single and batch review.
  set(owner$, location.threadId);
  const resources = get(resources$);
  if (resources) {
    for (const draft of get(resources.drafts.values$)) {
      set(draft.reloadDraft$);
    }
    for (const batch of get(resources.batches.values$)) {
      set(batch.reloadBatch$);
    }
  }
});

// A notice can replace a pending URL restore. The panel owns the new
// selection, so a late response cannot start a stream for the old batch.
const resumePendingPanel$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const target = get(mailPanelTarget$);
    if (!target || target.type === "batch-preview") {
      await set(selectMailPanel$, false, signal);
    }
  },
);
const resetMailSelection$ = resetSignal();
export const selectMailPanel$ = command(
  async ({ get, set }, switching: boolean, signal: AbortSignal) => {
    const location = get(threadMailLocation$);
    const resources = get(resources$);
    if (!resources || !location || location.view === "list") {
      return;
    }
    const selection = set(resetMailSelection$, signal);
    const batchId =
      location.view === "batch" ? location.batchId : location.fromBatchId;
    if (batchId) {
      const batch = set(resources.batches.register$, batchId);
      if (switching) {
        set(batch.reloadBatch$);
      }
      set(resources.batches.subscribe$, signal);
      // A pending confirmation belongs to this selection, even when the
      // draft registry survives to retain the outcome of a provider write.
      selection.addEventListener(
        "abort",
        () => {
          if (!get(batch.running$)) {
            set(batch.cancel$);
          }
        },
        { once: true },
      );
      await set(batch.preparePanel$, location.view === "batch", selection);
      signal.throwIfAborted();
      selection.throwIfAborted();
      const target = get(mailPanelTarget$);
      if (target?.type === "email-draft") {
        if (switching) {
          set(target.signals.reloadDraft$);
        }
        set(target.signals.openDetails$, selection);
      }
      return;
    }
    if (location.view === "detail") {
      const { mailDraftId } = location;
      const href = "/mail/drafts/" + mailDraftId;
      const draft = set(resources.drafts.register$, {
        mailDraftId,
        href,
        originalUrl: new URL(href, window.location.origin).href,
      });
      if (switching) {
        set(draft.reloadDraft$);
      }
      set(resources.drafts.subscribe$, signal);
      set(draft.openDetails$, selection);
    }
  },
);

export const backLinkRef$ = onRef(
  command((_context, element: HTMLAnchorElement, _signal: AbortSignal) => {
    element.focus({ preventScroll: true });
  }),
);
export const closeMailPanel$ = command(({ set }) => {
  set(updatePanelParams$, new URLSearchParams());
});
export const deleteMailDraft$ = command(
  async (
    { get, set },
    draft: MailDraftSignals,
    visibleDraft: MailDraft,
    signal: AbortSignal,
  ) => {
    if (!(await set(draft.delete$, visibleDraft, signal))) {
      return;
    }
    signal.throwIfAborted();
    if (get(mailPanelTarget$)?.signals === draft) {
      set(closeMailPanel$);
    }
  },
);
