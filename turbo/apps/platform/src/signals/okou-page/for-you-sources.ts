import type { SuggestionImpression } from "../../lib/posthog.ts";
import { command, computed, state, type Command } from "ccstate";
import { feedContract } from "@okouai/api-contracts/client/feed";
import type { FeedSources } from "@okouai/api-contracts/contracts/feed";
import { discardApiBootstrapResponse } from "../api-client-base.ts";
import { accept } from "../../lib/accept.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { createDeferredPromise, onRef } from "../utils.ts";

const sourceState$ = computed((get) => {
  get(authenticatedSessionKey$);
  const version$ = state(0);
  const summaryVersion$ = state(0);
  const invalidateSummary$ = command(({ set }) => {
    set(summaryVersion$, (version) => {
      return version + 1;
    });
  });
  return {
    version$: computed((get) => {
      return get(version$);
    }),
    summaryVersion$: computed((get) => {
      return get(summaryVersion$);
    }),
    invalidateSummary$,
    invalidateFeed$: command(({ set }) => {
      set(version$, (version) => {
        return version + 1;
      });
      set(invalidateSummary$);
    }),
  };
});

export const forYouSources$ = computed(async (get) => {
  get(get(sourceState$).version$);
  const result = await accept(
    get(apiClient$)(feedContract).sources(),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return result.body;
});

async function readSummary(client: ApiClientFactory) {
  const result = await accept(
    client(feedContract).summary({ query: { creditExpiry: "1" } }),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return {
    ...result.body,
    firstItem: result.body.firstCreditExpiryReminder ?? result.body.firstItem,
  };
}

// Only a completed sidebar response can populate the first frame. Keep its
// snapshot with the corresponding read so a late response cannot seed a
// newer visit, delivery or session. The request itself still rejects.
const sidebarSummary$ = computed((get) => {
  get(get(sourceState$).summaryVersion$);
  const client = get(apiClient$);
  let cached: Awaited<ReturnType<typeof readSummary>> | undefined;
  let pending = true;
  const read = async () => {
    using _pending = {
      [Symbol.dispose]() {
        pending = false;
      },
    };
    cached = await readSummary(client);
    return cached;
  };
  const summary = read();
  return {
    summary,
    snapshot() {
      return { cached, pending };
    },
  };
});
export const forYouSummary$ = computed((get) => {
  return get(sidebarSummary$).summary;
});

// Capture one summary request per visit or delivery. Reading a card can
// change the sidebar badge without changing this snapshot.
type Summary = ReturnType<typeof forYouSummary$.read>;
const snapshot$ = state<{ owner: string | null; summary: Summary } | null>(
  null,
);
export const forYouPageSummary$ = computed((get) => {
  const snapshot = get(snapshot$);
  return snapshot?.owner === get(authenticatedSessionKey$)
    ? snapshot.summary
    : undefined;
});
export const captureForYouSummary$ = command(({ get, set }) => {
  const { summary, snapshot } = get(sidebarSummary$);
  set(snapshot$, { owner: get(authenticatedSessionKey$), summary });
  return snapshot();
});

// Marking a card read only changes the badge. Deliveries change the deck.
export const forYouFeedVersion$ = computed((get) => {
  return get(get(sourceState$).version$);
});

export const reloadForYouSources$ = command(({ get, set }) => {
  // A feed change can arrive before the chat list reads its Worker summary.
  discardApiBootstrapResponse(
    feedContract.summary.method,
    `${feedContract.summary.path}?creditExpiry=1`,
  );
  set(get(sourceState$).invalidateFeed$);
  if (get(forYouPageSummary$)) {
    set(captureForYouSummary$);
  }
});

/** Notifications can arrive while the mobile chat list is off screen. */
export const subscribeForYouSources$ = command(
  ({ set }, signal: AbortSignal) => {
    set(
      setAblyInvalidationLoop$,
      {
        scope: "credential",
        topic: "agentSuggestionsChanged",
        invalidations: [reloadForYouSources$],
      },
      signal,
    );
  },
);

export const updateForYouSource$ = command(
  async (
    { get, set },
    source: keyof FeedSources,
    enabled: boolean,
    signal: AbortSignal,
  ) => {
    await accept(
      get(apiClient$)(feedContract).updateSources({
        body: { [source]: enabled },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    set(reloadForYouSources$);
    await get(forYouSources$);
    signal.throwIfAborted();
  },
);

// The page can replace its feed entry while the same logical card stays active.
const impression$ = state<SuggestionImpression | null>(null);
export const activeSuggestionImpression$ = computed((get) => {
  return get(impression$);
});
export const setActiveSuggestionImpression$ = command(
  ({ set }, impression: SuggestionImpression | null) => {
    set(impression$, impression);
  },
);
export const clearForYouVisit$ = command(({ set }) => {
  set(snapshot$, null);
  set(impression$, null);
});

export function createForYouReadRef(
  id: string,
  show$?: Command<SuggestionImpression, []>,
) {
  return onRef(
    command(
      async ({ get, set }, _element: HTMLElement, signal: AbortSignal) => {
        signal.throwIfAborted();
        if (show$) {
          set(show$);
        } else {
          set(impression$, null);
        }
        if (document.hidden) {
          const visible = createDeferredPromise<void>(signal);
          const onVisibilityChange = () => {
            if (!document.hidden) {
              document.removeEventListener(
                "visibilitychange",
                onVisibilityChange,
              );
              visible.resolve();
            }
          };
          document.addEventListener("visibilitychange", onVisibilityChange, {
            signal,
          });
          await visible.promise;
          signal.throwIfAborted();
        }
        // Only the active, mounted card receives this ref. Reading never chooses
        // an option, dismisses a card or marks the rest of the stack as read.
        await accept(
          get(apiClient$)(feedContract).markRead({
            params: { id },
            fetchOptions: { signal },
          }),
          [200, 404],
          signal,
          { showErrorToast: false },
        );
        signal.throwIfAborted();
        set(get(sourceState$).invalidateSummary$);
      },
    ),
  );
}
