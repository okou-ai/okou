import { command, computed, state, type State } from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { feedContract } from "@okouai/api-contracts/client/feed";
import type {
  Suggestion,
  SuggestionFeedbackRequest,
  ActiveFeedItem,
} from "@okouai/api-contracts/contracts/feed";
import { TEXT_TOAST_ACTION, toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
import {
  captureSuggestionCard,
  type SuggestionImpression,
  type SuggestionFeedbackKind as FeedbackKind,
} from "../../lib/posthog.ts";
import { accept } from "../../lib/accept.ts";

import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { searchParams$ } from "../route.ts";
import { onDomEventFn, onRef, resetSignal } from "../utils.ts";
import { createDraftSignals } from "./chat-draft.ts";
import { createPlatformEventEntry } from "./platform-feed-events.ts";
import {
  activeSuggestionImpression$,
  setActiveSuggestionImpression$,
  createForYouReadRef,
  forYouPageSummary$,
  forYouFeedVersion$,
} from "./for-you-sources.ts";

type SuggestionMutation =
  | {
      readonly type: "feedback";
      readonly request: SuggestionFeedbackRequest;
      readonly impression: SuggestionImpression;
      readonly kind: FeedbackKind;
    }
  | { readonly type: "consume"; readonly optionId: string };

function createSuggestionImpression(item: Suggestion) {
  // The mounted card and its actions share one impression.
  const show$ = command(({ get, set }) => {
    const previous = get(activeSuggestionImpression$);
    if (previous?.suggestion_id === item.id) {
      return previous;
    }
    const impression = {
      suggestion_id: item.id,
      impression_id: crypto.randomUUID(),
    };
    const ids = item.content.options.map((option) => {
      return option.id;
    });
    set(setActiveSuggestionImpression$, impression);
    captureSuggestionCard({
      eventName: "suggestion_card_shown",
      properties: { ...impression, option_ids: ids, option_count: ids.length },
    });
    return impression;
  });
  return { show$, readOnRef$: createForYouReadRef(item.id, show$) };
}

function createSuggestionEntry(
  item: Suggestion,
  processedItemIds$: State<readonly string[]>,
) {
  const hidden$ = computed((get) => {
    return get(processedItemIds$).includes(item.id);
  });
  const hide$ = command(({ get, set }) => {
    if (get(hidden$)) {
      return;
    }
    set(processedItemIds$, (ids) => {
      return [...ids, item.id];
    });
  });
  const mutations$ = state<readonly SuggestionMutation[]>([]);
  const acknowledged$ = state(0);
  const result$ = state<Promise<void> | undefined>(undefined);
  // The server no longer offers this card, so nothing was recorded for it and
  // its remaining writes have no target. None of them is sent or retried.
  const unavailable$ = state(false);
  // Each card has its own ordered outbox. A reason or Undo must follow its
  // feedback, while another card can save independently. Keep the accepted
  // prefix so an explicit retry reuses the remaining request identities.
  const persist$ = command(async ({ get, set }, signal: AbortSignal) => {
    const mutations = get(mutations$);
    for (
      let index = get(acknowledged$);
      index < mutations.length && !get(unavailable$);
      index++
    ) {
      signal.throwIfAborted();
      const mutation = mutations[index];
      const client = get(apiClient$)(feedContract);
      if (mutation.type === "feedback") {
        const { kind } = mutation.request;
        // A first response conflicts once the card has left the pool: a
        // background check consumed or withdrew it, or another session
        // handled it. Undo and a reason target that recorded response.
        const result = await accept(
          client.feedback({
            params: { id: item.id },
            body: {
              ...mutation.request,
              snapshot: item.consumeToken ? item : undefined,
            },
            fetchOptions: { signal },
          }),
          kind === "undo" || kind === "reason" ? [200] : [200, 409],
          signal,
        );
        if (result.status === 409) {
          set(unavailable$, true);
        } else {
          captureSuggestionCard(
            {
              eventName: "suggestion_card_feedback_recorded",
              properties: {
                ...mutation.impression,
                feedback_kind: mutation.kind,
                operation: kind === "undo" ? "undo" : "apply",
              },
            },
            mutation.request.id,
          );
        }
      } else {
        // The cached option has already prepared a draft. Another session
        // consuming the card does not invalidate that member-owned draft.
        await accept(
          client.consume({
            params: { id: item.id },
            body: {
              optionId: mutation.optionId,
              snapshot: item.consumeToken ? item : undefined,
            },
            fetchOptions: { signal },
          }),
          [200, 409],
          signal,
        );
      }
      set(acknowledged$, index + 1);
    }
  });
  const continue$ = command(
    async (
      { set },
      previous: Promise<void> | undefined,
      signal: AbortSignal,
    ) => {
      await previous;
      signal.throwIfAborted();
      await set(persist$, signal);
    },
  );
  const enqueue$ = command(
    ({ get, set }, mutation: SuggestionMutation, signal: AbortSignal) => {
      set(mutations$, (mutations) => {
        return [...mutations, mutation];
      });
      const result = set(continue$, get(result$), signal);
      set(result$, result);
      return result;
    },
  );
  const retry$ = command(({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const result = set(persist$, signal);
    set(result$, result);
    return result;
  });
  // A chosen action is sent from this card's own unsaved draft, so the
  // workspace composer is neither read nor replaced.
  const optionDraft = createDraftSignals();
  // The chosen action's send, whose progress and failure its sent row shows.
  const sending$ = state<Promise<void> | undefined>(undefined);
  return {
    item,
    ...createSuggestionImpression(item),
    hidden$,
    hide$,
    unavailable$: computed((get) => {
      return get(unavailable$);
    }),
    result$: computed((get) => {
      return get(result$);
    }),
    enqueue$,
    retry$,
    optionDraft,
    sending$: computed((get) => {
      return get(sending$);
    }),
    trackSend$: command(({ set }, sending: Promise<void>) => {
      set(sending$, sending);
    }),
  };
}
export type AgentSuggestionEntry = ReturnType<typeof createSuggestionEntry>;

interface SuggestionFeedbackOutcome {
  readonly type: "feedback";
  readonly id: string;
  readonly undoId: string;
  readonly impression: SuggestionImpression;
  readonly kind: FeedbackKind;
}
interface SuggestionSentOutcome {
  readonly type: "sent";
  /** Null until the new thread is published. */
  readonly threadId: string | null;
}
type SuggestionOutcome = SuggestionFeedbackOutcome | SuggestionSentOutcome;

interface SettledSuggestion {
  readonly entry: AgentSuggestionEntry;
  readonly outcome: SuggestionOutcome;
}

/** A member can start a custom response while only the summary card is available. */
export interface SuggestionDirectionSession {
  readonly entry: AgentSuggestionEntry;
  readonly impression: SuggestionImpression;
}
export type ForYouEntry =
  AgentSuggestionEntry | ReturnType<typeof createPlatformEventEntry>;

function createFeedPage(
  apiClient: ApiClientFactory,
  entryFor: (item: ActiveFeedItem) => ForYouEntry,
  target: string | null,
) {
  const client = apiClient(feedContract);
  async function read(signal?: AbortSignal) {
    const result = await accept(
      client.list({ query: { creditExpiry: "1" }, fetchOptions: { signal } }),
      [200, 403],
      signal,
      { showErrorToast: false },
    );
    signal?.throwIfAborted();
    const cards: ActiveFeedItem[] = [];
    if (result.status === 200) {
      cards.push(...result.body.items);
      for (const { position, item } of result.body.creditExpiryReminders ??
        []) {
        cards.splice(position, 0, item);
      }
    }
    return cards.map(entryFor);
  }
  const readImmediately$ = state(Boolean(target));
  const list$ = computed(async (get) => {
    if (!get(readImmediately$) && !(await get(forYouPageSummary$))?.firstItem) {
      return undefined;
    }
    return read();
  });
  // A failed explicit refresh (e.g. a withdrawn card) leaves the last
  // complete page available to the member while offering Retry.
  const refreshed$ = state<readonly ForYouEntry[] | undefined>(undefined);
  const request$ = state<Promise<void> | undefined>(undefined);
  const resetRead$ = resetSignal();
  const refresh$ = command(async ({ set }, signal: AbortSignal) => {
    const cards = await read(signal);
    signal.throwIfAborted();
    set(refreshed$, cards);
  });
  const reload$ = command(({ set }, signal: AbortSignal) => {
    const load = set(refresh$, set(resetRead$, signal));
    set(request$, load);
    return load;
  });
  return {
    list$,
    refreshed$: computed((get) => {
      return get(refreshed$);
    }),
    request$: computed((get) => {
      return get(request$);
    }),
    reload$,
    skipSummaryWait$: command(({ set }) => {
      set(readImmediately$, true);
    }),
  };
}

function createSuggestionHistory(processedItemIds$: State<readonly string[]>) {
  const settled$ = state<readonly SettledSuggestion[]>([]);
  const restored$ = state<readonly AgentSuggestionEntry[]>([]);
  const settle$ = command(
    ({ get, set }, entry: AgentSuggestionEntry, outcome: SuggestionOutcome) => {
      set(entry.hide$);
      set(restored$, (entries) => {
        return entries.filter((candidate) => {
          return candidate !== entry;
        });
      });
      set(settled$, [
        ...get(settled$).filter((candidate) => {
          return candidate.entry !== entry;
        }),
        { entry, outcome },
      ]);
    },
  );
  const linkThread$ = command(
    ({ get, set }, entry: AgentSuggestionEntry, threadId: string) => {
      const outcome: SuggestionOutcome = { type: "sent", threadId };
      set(
        settled$,
        get(settled$).map((candidate) => {
          return candidate.entry === entry ? { entry, outcome } : candidate;
        }),
      );
    },
  );
  const closeSettled$ = command(({ get, set }, entry: AgentSuggestionEntry) => {
    set(
      settled$,
      get(settled$).filter((candidate) => {
        return candidate.entry !== entry;
      }),
    );
  });
  const restore$ = command(({ get, set }, entry: AgentSuggestionEntry) => {
    if (
      !get(settled$).some((candidate) => {
        return candidate.entry === entry;
      })
    ) {
      return;
    }
    set(processedItemIds$, (ids) => {
      return ids.filter((id) => {
        return id !== entry.item.id;
      });
    });
    set(restored$, (entries) => {
      return [...entries, entry];
    });
    set(closeSettled$, entry);
  });
  return {
    settled$: computed((get) => {
      return get(settled$);
    }),
    restored$: computed((get) => {
      return get(restored$);
    }),
    settle$,
    linkThread$,
    closeSettled$,
    restore$,
  };
}

function createSuggestionSession() {
  const initialPreview$ = state<ForYouEntry | null | undefined>(undefined);
  const direction$ = state<SuggestionDirectionSession | null>(null);
  const processedItemIds$ = state<readonly string[]>([]);

  // Like sidebar thread signals, the preview and the page share item signals.
  // Never replace a draft or a signed action with a newer server revision.
  const entries = new Map<string, ForYouEntry>();
  function entryFor(item: ActiveFeedItem): ForYouEntry {
    const existing = entries.get(item.id);
    if (existing && existing.item.updatedAt === item.updatedAt) {
      if (
        item.type === "suggestion" &&
        existing.item.type === "suggestion" &&
        existing.item.consumeToken === item.consumeToken
      ) {
        return existing;
      }
      if (item.type === "event" && "dismissed$" in existing) {
        // Keep the read receipt and dismissal while refreshing event details.
        return { ...existing, item };
      }
    }
    const entry =
      item.type === "suggestion"
        ? createSuggestionEntry(item, processedItemIds$)
        : createPlatformEventEntry(item, processedItemIds$);
    entries.set(item.id, entry);
    return entry;
  }

  function previewFor(
    firstItem: ActiveFeedItem | null | undefined,
    target: string | null,
  ) {
    if (target && firstItem?.id !== target) {
      return undefined;
    }
    return firstItem ? entryFor(firstItem) : null;
  }

  // Each delivery owns one lazy page query. Reading a card refreshes the
  // summary badge but must not restart a pending list or replace its result.
  const page$ = computed((get) => {
    get(forYouFeedVersion$);
    const target = get(searchParams$).get("suggestion");
    return createFeedPage(get(apiClient$), entryFor, target);
  });
  return {
    initialPreview$: computed((get) => {
      return get(initialPreview$);
    }),
    capturePreview$: command(
      (
        { set },
        firstItem: ActiveFeedItem | null | undefined,
        target: string | null,
      ) => {
        set(initialPreview$, previewFor(firstItem, target));
      },
    ),
    direction$: computed((get) => {
      return get(direction$);
    }),
    setDirection$: command(
      ({ set }, direction: SuggestionDirectionSession | null) => {
        set(direction$, direction);
      },
    ),
    processedItemIds$: computed((get) => {
      return get(processedItemIds$);
    }),
    ...createSuggestionHistory(processedItemIds$),
    previewFor,
    page$,
  };
}

const visit$ = state<{
  owner: string | null;
  session: ReturnType<typeof createSuggestionSession>;
} | null>(null);
export const startSuggestionSession$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const session = createSuggestionSession();
    set(visit$, { owner: get(authenticatedSessionKey$), session });
    signal.addEventListener(
      "abort",
      () => {
        set(visit$, null);
      },
      { once: true },
    );
  },
);

export const suggestionSession$ = computed((get) => {
  const visit = get(visit$);
  return visit?.owner === get(authenticatedSessionKey$) ? visit.session : null;
});
export const forYouReflection$ = computed(async (get) => {
  if (
    !get(suggestionSession$) ||
    !(await get(featureSwitches$))[FeatureSwitchKey.ForYouReflection]
  ) {
    return null;
  }
  const client = get(apiClient$)(feedContract);
  const response = await accept(client.reflection(), [200], undefined, {
    showErrorToast: false,
  });
  return response.body;
});

export const suggestionDirectionSession$ = computed((get) => {
  const session = get(suggestionSession$);
  const current = session && get(session.direction$);
  if (!current) {
    return null;
  }
  return {
    itemId: current.entry.item.id,
    isCurrent(candidate: SuggestionDirectionSession) {
      return current === candidate;
    },
  };
});
export const setSuggestionDirectionSession$ = command(
  ({ get, set }, direction: SuggestionDirectionSession | null) => {
    const session = get(suggestionSession$);
    if (session) {
      set(session.setDirection$, direction);
    }
  },
);
export const suggestionDirectionItemId$ = computed((get) => {
  return get(suggestionDirectionSession$)?.itemId ?? null;
});

export const focusSuggestionTitleOnRef$ = onRef<HTMLHeadingElement>(
  command((_context, title: HTMLHeadingElement) => {
    title.focus({ preventScroll: true });
  }),
);

export const reloadSuggestionSession$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const session = get(suggestionSession$);
    return session
      ? set(get(session.page$).reload$, signal)
      : Promise.resolve();
  },
);

const SUGGESTION_UNAVAILABLE_TOAST_ID = "agent-suggestion-unavailable";
/**
 * A card that has left the pool leaves the visit with a short notice rather
 * than the API's conflict, and the visit reads the pool again so the cards
 * that left with it go too. Cards the member acted on keep their rows and
 * writes; newly offered cards follow the loaded ones.
 */
const refreshAfterUnavailableSuggestion$ = command(
  async (
    { get, set },
    entry: AgentSuggestionEntry,
    pageSignal: AbortSignal,
  ) => {
    if (!get(entry.unavailable$)) {
      return;
    }
    pageSignal.throwIfAborted();
    // Cards found gone together share one notice.
    toast.info(
      i18n.t(($) => {
        return $.chat.agentSuggestions.unavailable;
      }),
      { id: SUGGESTION_UNAVAILABLE_TOAST_ID },
    );
    await set(reloadSuggestionSession$, pageSignal);
  },
);

/** Sends a card's unsaved writes again with their original identities. */
export const retryAgentSuggestion$ = command(
  async (
    { set },
    entry: AgentSuggestionEntry,
    rootSignal: AbortSignal,
    pageSignal: AbortSignal,
  ) => {
    pageSignal.throwIfAborted();
    await set(entry.retry$, rootSignal);
    await set(refreshAfterUnavailableSuggestion$, entry, pageSignal);
    pageSignal.throwIfAborted();
  },
);

/** Records how a card was handled and removes it from the waiting stack. */
export const settleAgentSuggestion$ = command(
  (
    { get, set },
    entry: AgentSuggestionEntry,
    outcome: SuggestionOutcome,
    pageSignal: AbortSignal,
  ) => {
    // A later visit has its own cards; this card is no longer on screen.
    if (pageSignal.aborted) {
      return;
    }
    const session = get(suggestionSession$);
    if (!session) {
      return;
    }
    if (get(activeSuggestionImpression$)?.suggestion_id === entry.item.id) {
      set(setActiveSuggestionImpression$, null);
    }
    set(session.settle$, entry, outcome);
  },
);

/** Links a sent card's row to the thread its send published. */
export const linkAgentSuggestionThread$ = command(
  ({ get, set }, entry: AgentSuggestionEntry, threadId: string) => {
    const session = get(suggestionSession$);
    if (session) {
      set(session.linkThread$, entry, threadId);
    }
  },
);

/** Returns a handled card to its original place among the waiting cards. */
export const restoreAgentSuggestion$ = command(
  ({ get, set }, entry: AgentSuggestionEntry) => {
    const session = get(suggestionSession$);
    if (session) {
      set(session.restore$, entry);
    }
  },
);

function settledFeedback(
  settled: readonly SettledSuggestion[],
  entry: AgentSuggestionEntry,
): SuggestionFeedbackOutcome | null {
  const found = settled.find((candidate) => {
    return candidate.entry === entry;
  });
  return found?.outcome.type === "feedback" ? found.outcome : null;
}

/** Clears a handled card from the list; the card stays handled. */
export const closeSettledSuggestion$ = command(
  ({ get, set }, entry: AgentSuggestionEntry) => {
    const session = get(suggestionSession$);
    if (session) {
      set(session.closeSettled$, entry);
    }
  },
);
const submitAgentSuggestionFeedback$ = command(
  async (
    { get, set },
    entry: AgentSuggestionEntry,
    kind: FeedbackKind,
    rootSignal: AbortSignal,
    pageSignal: AbortSignal,
  ) => {
    pageSignal.throwIfAborted();
    if (get(entry.hidden$)) {
      return;
    }
    const impression = set(entry.show$);
    const id = crypto.randomUUID();
    set(
      settleAgentSuggestion$,
      entry,
      {
        type: "feedback",
        id,
        undoId: crypto.randomUUID(),
        impression,
        kind,
      },
      pageSignal,
    );
    await set(
      entry.enqueue$,
      {
        type: "feedback",
        impression,
        kind,
        request: {
          id,
          kind,
          targetId: null,
          note: "",
        },
      },
      rootSignal,
    );
    await set(refreshAfterUnavailableSuggestion$, entry, pageSignal);
    pageSignal.throwIfAborted();
  },
);
const undoSuggestionFeedback$ = command(
  async (
    { get, set },
    entry: AgentSuggestionEntry,
    rootSignal: AbortSignal,
    pageSignal: AbortSignal,
  ) => {
    pageSignal.throwIfAborted();
    const session = get(suggestionSession$);
    const feedback = session && settledFeedback(get(session.settled$), entry);
    if (!feedback) {
      return;
    }
    set(restoreAgentSuggestion$, entry);
    await set(
      entry.enqueue$,
      {
        type: "feedback",
        impression: feedback.impression,
        kind: feedback.kind,
        request: {
          id: feedback.undoId,
          kind: "undo",
          targetId: feedback.id,
          note: "",
        },
      },
      rootSignal,
    );
  },
);

/** Handling a card offers Undo without keeping its content in the stack. */
export const submitSuggestionFeedbackWithUndo$ = command(
  async (
    { get, set },
    entry: AgentSuggestionEntry,
    kind: FeedbackKind,
    rootSignal: AbortSignal,
    signal: AbortSignal,
  ) => {
    const session = get(suggestionSession$);
    if (!session) {
      return;
    }
    await set(submitAgentSuggestionFeedback$, entry, kind, rootSignal, signal);
    signal.throwIfAborted();
    if (
      get(entry.unavailable$) ||
      !settledFeedback(get(session.settled$), entry)
    ) {
      return;
    }
    const messages = i18n.t(
      ($) => {
        return $.chat.agentSuggestions;
      },
      { returnObjects: true },
    );
    const message = {
      dismissed: messages.dismissRecorded,
      already_done: messages.doneRecorded,
      not_planned: messages.wontDoRecorded,
      later: messages.laterRecorded,
      less_like_this: messages.lessRecorded,
    }[kind];
    toast.success(message, {
      ...TEXT_TOAST_ACTION,
      id: "suggestion-feedback",
      action: {
        label: messages.undoFeedback,
        onClick: onDomEventFn(async () => {
          signal.throwIfAborted();
          await set(undoSuggestionFeedback$, entry, rootSignal, signal);
        }),
      },
    });
  },
);
