import { command, computed, state, type Computed } from "ccstate";
import { searchParams$ } from "../route.ts";
import { onRef } from "../utils.ts";
import { getSuggestionExpiresAt } from "@okouai/api-contracts/validators/suggestions";
import {
  captureForYouSummary$,
  clearForYouVisit$,
  forYouFeedVersion$,
  forYouPageSummary$,
} from "./for-you-sources.ts";
import { now } from "../../lib/time.ts";
import {
  startSuggestionSession$,
  suggestionSession$,
  type ForYouEntry,
} from "./agent-suggestion-session.ts";

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.result.suggestions[].unavailable$
function createDeck(entries: readonly ForYouEntry[], complete: boolean) {
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.suggestions[].unavailable$
  return computed((get) => {
    const session = get(suggestionSession$);
    if (!session) {
      return {
        cards: [],
        settled: [],
        remainingIds: undefined,
        suggestions: [],
      };
    }
    const editing = get(session.direction$)?.entry;
    const processed = get(session.processedItemIds$);
    const settled = get(session.settled$).filter(({ entry }) => {
      return !get(entry.unavailable$);
    });
    const byId = new Map<string, ForYouEntry>();
    for (const entry of entries) {
      byId.set(entry.item.id, entry);
    }
    for (const entry of get(session.restored$)) {
      byId.set(entry.item.id, entry);
    }
    if (editing) {
      byId.set(editing.item.id, editing);
    }
    const sorted = [...byId.values()].sort((left, right) => {
      return (
        right.item.priority - left.item.priority ||
        left.item.createdAt.localeCompare(right.item.createdAt) ||
        left.item.id.localeCompare(right.item.id)
      );
    });
    const selectedId = get(searchParams$).get("suggestion") ?? editing?.item.id;
    const start = Math.max(
      0,
      sorted.findIndex((entry) => {
        return entry.item.id === selectedId;
      }),
    );
    const ordered = [...sorted.slice(start), ...sorted.slice(0, start)];
    const suggestions = new Map(
      // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].unavailable$
      settled.map(({ entry }) => {
        return [entry.item.id, entry] as const;
      }),
    );
    for (const entry of sorted) {
      if ("unavailable$" in entry && !suggestions.has(entry.item.id)) {
        suggestions.set(entry.item.id, entry);
      }
    }
    const cards = ordered
      .filter((entry) => {
        if (processed.includes(entry.item.id)) {
          return false;
        }
        return (
          "dismissed$" in entry ||
          (!get(entry.unavailable$) &&
            getSuggestionExpiresAt(entry.item) > now())
        );
      })
      // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.entry.unavailable$
      .map((entry) => {
        return "dismissed$" in entry
          ? { kind: "event" as const, entry, outcome: null }
          : { kind: "suggestion" as const, entry, outcome: null };
      });
    const events = sorted.filter((entry) => {
      return "dismissed$" in entry;
    });
    const handled = [
      ...events
        .filter((entry) => {
          return get(entry.dismissed$);
        })
        .map((entry) => {
          return {
            kind: "event" as const,
            entry,
            outcome: { type: "dismissed" as const },
          };
        }),
      // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.entry.unavailable$
      ...settled.map((item) => {
        return { ...item, kind: "suggestion" as const };
      }),
    ].sort((left, right) => {
      return (
        processed.indexOf(left.entry.item.id) -
        processed.indexOf(right.entry.item.id)
      );
    });
    return {
      cards,
      remainingIds: complete
        ? cards.map((card) => {
            return card.entry.item.id;
          })
        : undefined,
      settled: handled,
      suggestions: [...suggestions.values()],
    };
  });
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.result.suggestions[].unavailable$
function previewDeck(entry: ForYouEntry | null | undefined) {
  return createDeck(entry ? [entry] : [], entry === null);
}

// useLastResolved first subscribes after mount. Use the sidebar's resolved
// summary for that first render without blocking navigation on a network read.
export const snapshotForYouSummary$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const session = get(suggestionSession$);
    if (!session) {
      return;
    }
    const page = get(session.page$);
    const { summary } = set(captureForYouSummary$);
    const [cached] = await Promise.allSettled([
      Promise.race([summary, undefined]),
    ]);
    signal.throwIfAborted();
    if (
      cached.status === "fulfilled" &&
      cached.value &&
      get(forYouPageSummary$) === summary
    ) {
      const target = get(searchParams$).get("suggestion");
      set(
        session.initialPreview$,
        session.previewFor(cached.value.firstItem, target),
      );
      return;
    }
    // A delivery can interrupt navigation. Do not queue a direct list read
    // behind an in-flight refresh or a failed summary.
    if (get(forYouFeedVersion$) > 0 || cached.status === "rejected") {
      set(page.readImmediately$, true);
    }
  },
);

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.result.suggestions[].unavailable$
export const initialForYouDeck$ = computed((get) => {
  const session = get(suggestionSession$);
  return previewDeck(session ? get(session.initialPreview$) : undefined);
});

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.session.initialPreview$
export const forYouPreview$ = computed(async (get) => {
  const session = get(suggestionSession$);
  const target = get(searchParams$).get("suggestion");
  const summary = await get(forYouPageSummary$);
  return {
    session,
    deck$: previewDeck(session?.previewFor(summary?.firstItem, target)),
  };
});
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.session.initialPreview$
export const forYouList$ = computed(async (get) => {
  const session = get(suggestionSession$);
  if (!session) {
    return { session, deck$: undefined };
  }
  const page = get(session.page$);
  // Retain a successful retry just like the first list when a new delivery
  // replaces this page and its request state.
  const entries = get(page.refreshed$) ?? (await get(page.list$));
  return { session, deck$: entries && createDeck(entries, true) };
});

export type ForYouDeck =
  ReturnType<typeof createDeck> extends Computed<infer Value> ? Value : never;

interface CardClick {
  readonly id: string;
  readonly x: number;
  readonly y: number;
}

const lastCardClick$ = state<CardClick | null>(null);

/** Only a repeated pointer click at the departed card's action is unsafe. */
const guardForYouCardClicks$ = command(
  ({ get, set }, card: HTMLElement, signal: AbortSignal) => {
    const session = get(suggestionSession$);
    if (!session) {
      return;
    }
    const processed = get(session.processedItemIds$);
    const id = card.dataset.itemId;
    if (!id) {
      return;
    }
    const last = get(lastCardClick$);
    let previous = last && processed.includes(last.id) ? last : null;
    // Start at the reveal. Acknowledgement can take a network round trip.
    const appearedAt = performance.now();
    card.addEventListener(
      "click",
      (event) => {
        if (
          !(event.target instanceof Element) ||
          !event.target.closest("button, a[href]")
        ) {
          return;
        }
        // A keyboard or accessibility activation targets a named control.
        // Pointer click counts can restart at one when the target changes.
        if (
          previous &&
          event.detail > 0 &&
          (event.detail > 1 || performance.now() - appearedAt < 500) &&
          Math.hypot(event.clientX - previous.x, event.clientY - previous.y) <=
            8
        ) {
          event.preventDefault();
          event.stopPropagation();
          return;
        }
        previous = null;
        set(
          lastCardClick$,
          event.detail > 0 ? { id, x: event.clientX, y: event.clientY } : null,
        );
      },
      { capture: true, signal },
    );
  },
);

/**
 * A handled card stays mounted after it is thrown off the deck, so Undo brings
 * the same element back. It carries the mark that it left on itself.
 */
export const markForYouCardHandledOnRef$ = onRef<HTMLElement>(
  command((_, card: HTMLElement) => {
    card.dataset.forYouHandled = "";
  }),
);

function isLeaving(card: Element) {
  return card.getAnimations().some((animation) => {
    return (
      "animationName" in animation &&
      animation.animationName === "card-fly-out" &&
      animation.playState === "running"
    );
  });
}

/**
 * A card that becomes the one in hand either rises from the stack, as the
 * handled card above it flies off, or returns to the top after Undo. The
 * motion itself is the card's CSS, keyed off the `data-for-you-settle` mark
 * until it ends.
 */
const settleForYouCard$ = command(
  (_, card: HTMLElement, signal: AbortSignal) => {
    const returning = "forYouHandled" in card.dataset;
    delete card.dataset.forYouHandled;
    if (card.getAnimations().length > 0) {
      return;
    }
    const leaving = [
      ...(card.parentElement?.querySelectorAll(
        ':scope > [data-slot="suggestion-stack-card"]',
      ) ?? []),
    ].some((other) => {
      return other !== card && isLeaving(other);
    });
    if (!returning && !leaving) {
      return;
    }
    card.dataset.forYouSettle = returning ? "return" : "rise";
    const clear = () => {
      delete card.dataset.forYouSettle;
    };
    card.addEventListener(
      "animationend",
      (event) => {
        if (event.target === card) {
          clear();
        }
      },
      { signal },
    );
    signal.addEventListener("abort", clear, { once: true });
  },
);

/** The card in hand guards repeated clicks and settles into place. */
export const settleForYouCardOnRef$ = onRef<HTMLElement>(
  command(({ set }, card: HTMLElement, signal: AbortSignal) => {
    set(guardForYouCardClicks$, card, signal);
    set(settleForYouCard$, card, signal);
  }),
);

export const setupForYouCards$ = command(({ set }, signal: AbortSignal) => {
  set(startSuggestionSession$, signal);
  set(lastCardClick$, null);
  signal.addEventListener(
    "abort",
    () => {
      set(lastCardClick$, null);
      set(clearForYouVisit$);
    },
    { once: true },
  );
});
