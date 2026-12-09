import { command, computed, state, type Computed } from "ccstate";
import { searchParams$ } from "../route.ts";
import { onRef } from "../utils.ts";
import {
  agentSuggestionListItems$,
  forYouVisitSnapshot$,
  settledFeedOrder$,
  suggestionDirectionItemId$,
} from "./agent-suggestion-session.ts";

/**
 * One card is in hand at a time; the next follows only once it is handled. A
 * link to a card starts the deck there.
 */
export const forYouDeck$ = computed((get) => {
  const snapshot = get(forYouVisitSnapshot$);
  const entries = snapshot?.entries ?? [];
  const suggestions = get(agentSuggestionListItems$);
  const events = entries.filter((entry) => {
    return "dismissed$" in entry;
  });
  const items = [
    ...events.map((entry) => {
      return {
        kind: "event" as const,
        entry,
        outcome: get(entry.dismissed$) ? { type: "dismissed" as const } : null,
      };
    }),
    ...suggestions.map((item) => {
      return { ...item, kind: "suggestion" as const };
    }),
  ];
  const selectedId =
    get(searchParams$).get("suggestion") ?? get(suggestionDirectionItemId$);
  const start = Math.max(
    0,
    entries.findIndex((entry) => {
      return entry.item.id === selectedId;
    }),
  );
  const waiting = new Map(
    items
      .filter(({ outcome }) => {
        return outcome === null;
      })
      .map((item) => {
        return [item.entry, item];
      }),
  );
  const cardFor = (entry: (typeof entries)[number]) => {
    const item = waiting.get(entry);
    return item ? [item] : [];
  };
  const cards = [...entries.slice(start), ...entries.slice(0, start)].flatMap(
    cardFor,
  );
  const settledOrder = get(settledFeedOrder$);
  return {
    cards,
    remainingIds:
      snapshot?.source === "list"
        ? entries
            .filter((entry) => {
              return waiting.has(entry);
            })
            .map((entry) => {
              return entry.item.id;
            })
        : undefined,
    settled: items
      .filter(({ outcome }) => {
        return outcome !== null;
      })
      .sort((left, right) => {
        return (
          settledOrder.indexOf(left.entry.item.id) -
          settledOrder.indexOf(right.entry.item.id)
        );
      }),
  };
});

export type ForYouDeck =
  typeof forYouDeck$ extends Computed<infer Value> ? Value : never;
interface CardClick {
  readonly id: string;
  readonly x: number;
  readonly y: number;
}

const lastCardClick$ = state<CardClick | null>(null);

/** Only a repeated pointer click at the departed card's action is unsafe. */
const guardForYouCardClicks$ = command(
  ({ get, set }, card: HTMLElement, signal: AbortSignal) => {
    const { cards, settled } = get(forYouDeck$);
    const id = cards[0]?.entry.item.id;
    if (!id) {
      return;
    }
    const last = get(lastCardClick$);
    let previous = settled.some(({ entry }) => {
      return entry.item.id === last?.id;
    })
      ? last
      : null;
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
  set(lastCardClick$, null);
  signal.addEventListener(
    "abort",
    () => {
      set(lastCardClick$, null);
    },
    { once: true },
  );
});
