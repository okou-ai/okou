import type { SuggestionImpression } from "../../lib/posthog.ts";
import { command, computed, state } from "ccstate";
import { feedContract } from "@okouai/api-contracts/client/feed";
import type { FeedSources } from "@okouai/api-contracts/contracts/feed";
import { accept } from "../../lib/accept.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { searchParams$ } from "../route.ts";

const feedVersion$ = state(0);
export const forYouTarget$ = computed((get) => {
  return get(searchParams$).get("suggestion");
});

// A visit and the sidebar initially share this read. After a read receipt
// only the badge needs a new query, even if the list is still loading.
function createSummaryQuery() {
  const summary$ = computed(async (get) => {
    const owner = get(authenticatedSessionKey$);
    const result = await accept(
      get(apiClient$)(feedContract).summary(),
      [200],
      undefined,
      { showErrorToast: false },
    );
    return { owner, ...result.body };
  });
  return summary$;
}
type SummaryQuery = ReturnType<typeof createSummaryQuery>;
const sidebarQuery$ = state(createSummaryQuery());
const visitQuery$ = state<SummaryQuery | null>(null);
export const forYouSummary$ = computed(async (get) => {
  const query$ = get(sidebarQuery$);
  return { query$, ...(await get(query$)) };
});
export const forYouPageSummary$ = computed((get) => {
  const query$ = get(visitQuery$);
  return query$ ? get(query$) : undefined;
});

// Hand off only the result visible at navigation. The sidebar can retain a
// previous badge during refresh, but a stale card must never start a visit.
type Summary = Awaited<ReturnType<typeof forYouSummary$.read>>;
const navigation$ = state<Summary | "failed" | undefined>(undefined);
export const prepareForYouVisit$ = command(
  ({ set }, summary: Summary | "failed" | undefined) => {
    set(navigation$, summary);
  },
);
export const captureForYouSummary$ = command(({ get, set }) => {
  const query$ = get(sidebarQuery$);
  set(visitQuery$, query$);
  const summary = get(navigation$);
  set(navigation$, undefined);
  if (summary === "failed") {
    return summary;
  }
  return summary?.query$ === query$ &&
    summary.owner === get(authenticatedSessionKey$)
    ? summary.firstItem
    : undefined;
});

// A new session has not received a delivery, even if the previous one did.
export const resetForYouFeedVersion$ = command(({ set }) => {
  set(feedVersion$, 0);
  set(navigation$, undefined);
});

const invalidateSummary$ = command(({ set }) => {
  set(sidebarQuery$, createSummaryQuery());
});

export const forYouSources$ = computed(async (get) => {
  get(authenticatedSessionKey$);
  get(feedVersion$);
  const result = await accept(
    get(apiClient$)(feedContract).sources(),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return result.body;
});

// Marking a card read only changes the badge. Deliveries change the deck.
export const forYouFeedVersion$ = computed((get) => {
  return get(feedVersion$);
});

export const reloadForYouSources$ = command(({ get, set }) => {
  set(feedVersion$, (version) => {
    return version + 1;
  });
  set(invalidateSummary$);
  if (get(visitQuery$)) {
    set(visitQuery$, get(sidebarQuery$));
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
  set(visitQuery$, null);
  set(impression$, null);
});

export const markForYouCardRead$ = command(
  async ({ get, set }, id: string, signal: AbortSignal) => {
    signal.throwIfAborted();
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
    set(invalidateSummary$);
  },
);
