import { command, computed, state, type Computed } from "ccstate";
import { onRef, onDomEventFn } from "../utils.ts";
import { getSuggestionExpiresAt } from "@okouai/api-contracts/validators/suggestions";
import {
  captureForYouSummary$,
  clearForYouVisit$,
  forYouFeedVersion$,
  forYouTarget$,
  forYouPageSummary$,
  markForYouCardRead$,
  setActiveSuggestionImpression$,
} from "./for-you-sources.ts";
import { now } from "../../lib/time.ts";
import {
  startSuggestionSession$,
  suggestionSession$,
  type ForYouEntry,
} from "./agent-suggestion-session.ts";

function createDeck(
  resolve: () => { entries: readonly ForYouEntry[]; complete: boolean },
) {
  // Only a deck selected by the view can register entries in the visit's
  // draft map. A superseded summary or list may still finish in the background.
  const source$ = computed(resolve);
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
    const { entries, complete } = get(source$);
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
    const selectedId = get(forYouTarget$) ?? editing?.item.id;
    const start = Math.max(
      0,
      sorted.findIndex((entry) => {
        return entry.item.id === selectedId;
      }),
    );
    const ordered = [...sorted.slice(start), ...sorted.slice(0, start)];
    const suggestions = new Map(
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

function previewDeck(read: () => ForYouEntry | null | undefined) {
  return createDeck(() => {
    const entry = read();
    return { entries: entry ? [entry] : [], complete: entry === null };
  });
}

// Navigation already knows the sidebar's first card on a warm open.
export const snapshotForYouSummary$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const session = get(suggestionSession$);
    if (!session) {
      return;
    }
    signal.throwIfAborted();
    const first = set(captureForYouSummary$);
    if (first !== undefined && first !== "failed") {
      const target = get(forYouTarget$);
      set(session.capturePreview$, first, target);
      return;
    }
    // A delivery can interrupt navigation. Do not queue a direct list read
    // behind an in-flight refresh or a failed summary.
    if (get(forYouFeedVersion$) > 0 || first === "failed") {
      set(session.page.skipSummaryWait$);
    }
  },
);

export const initialForYouDeck$ = computed((get) => {
  const session = get(suggestionSession$);
  const entry = session ? get(session.initialPreview$) : undefined;
  return previewDeck(() => {
    return entry;
  });
});

export const forYouPreview$ = computed(async (get) => {
  const session = get(suggestionSession$);
  const target = get(forYouTarget$);
  const summary = await get(forYouPageSummary$);
  return {
    session,
    deck$: previewDeck(() => {
      return session?.previewFor(summary?.firstItem, target);
    }),
  };
});
export const forYouList$ = computed(async (get) => {
  const session = get(suggestionSession$);
  if (!session) {
    return { session, deck$: undefined };
  }
  const items = await get(session.page.list$);
  return {
    session,
    deck$:
      items &&
      createDeck(() => {
        return { entries: items.map(session.entryFor), complete: true };
      }),
  };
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

// Only the foreground card owns this ref. The card can stay in the DOM
// during its exit animation, so its active lifetime ends before unmount.
export const activateForYouCardOnRef$ = onRef<HTMLElement>(
  command(async ({ get, set }, card: HTMLElement, signal: AbortSignal) => {
    set(guardForYouCardClicks$, card, signal);
    set(settleForYouCard$, card, signal);
    const id = card.dataset.itemId;
    const entry = id && get(suggestionSession$)?.entryById(id);
    if (!entry) {
      return;
    }
    if ("show$" in entry) {
      set(entry.show$);
    } else {
      set(setActiveSuggestionImpression$, null);
    }

    // A background tab records the impression on activation but must leave
    // the card unread unless this same card is foregrounded.
    const owner = card.ownerDocument;
    if (!owner.hidden) {
      await set(markForYouCardRead$, entry.item.id, signal);
      return;
    }
    const visible = onDomEventFn(() => {
      if (owner.hidden || !card.isConnected || card.inert) {
        return;
      }
      owner.removeEventListener("visibilitychange", visible);
      return set(markForYouCardRead$, entry.item.id, signal);
    });
    owner.addEventListener("visibilitychange", visible, { signal });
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
