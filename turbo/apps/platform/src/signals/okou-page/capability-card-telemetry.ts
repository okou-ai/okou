import { command, state } from "ccstate";
import { animationFrame } from "signal-timers";
import {
  captureCapabilityCard,
  type CapabilityAction,
  type CapabilityCard,
  type CapabilitySurface,
} from "../../lib/posthog.ts";
import { mainStylesheetLoaded$ } from "../app-skeleton.ts";
import { onRef } from "../utils.ts";

// On narrow screens the grid stacks. A mounted card can still be below the
// scrollport, which itself extends behind the composer.
function inView(
  element: HTMLElement,
  viewport: HTMLElement,
  footer: Element,
): boolean {
  const rect = element.getBoundingClientRect();
  const bounds = viewport.getBoundingClientRect();
  const bottom = footer.getBoundingClientRect().top;
  return (
    rect.width > 0 &&
    rect.height > 0 &&
    rect.left < Math.min(bounds.right, window.innerWidth) &&
    rect.right > Math.max(bounds.left, 0) &&
    rect.top < Math.min(bounds.bottom, bottom, window.innerHeight) &&
    rect.bottom > Math.max(bounds.top, 0)
  );
}

function createCard(surface: CapabilitySurface, card: CapabilityCard) {
  const impression$ = state<string | null>(null);
  const show$ = command(({ get, set }) => {
    const shown = get(impression$);
    if (shown) {
      return shown;
    }
    const id = crypto.randomUUID();
    set(impression$, id);
    captureCapabilityCard({ surface, card, impression_id: id });
    return id;
  });
  const ref$ = onRef(
    command(async ({ get, set }, element: HTMLElement, signal: AbortSignal) => {
      const viewport = element.closest("main");
      const footer = viewport?.parentElement?.querySelector(
        ":scope > [data-chat-composer]",
      );
      if (!viewport || !footer) {
        throw new Error("Capability cards require a scrollport and composer");
      }
      signal.addEventListener(
        "abort",
        () => {
          set(impression$, null);
        },
        { once: true },
      );
      const styled = await get(mainStylesheetLoaded$);
      signal.throwIfAborted();
      if (!styled) {
        return;
      }
      const check = () => {
        if (
          !document.hidden &&
          !get(impression$) &&
          inView(element, viewport, footer)
        ) {
          set(show$);
        }
      };
      animationFrame(check, { signal });
      viewport.addEventListener("scroll", check, { passive: true, signal });
      window.addEventListener("resize", check, { signal });
      document.addEventListener("visibilitychange", check, { signal });
    }),
  );
  const click$ = command(({ set }, action: CapabilityAction) => {
    // A click can beat the first frame or the scroll event that reveals a card.
    const id = set(show$);
    captureCapabilityCard({ surface, card, impression_id: id, action });
  });
  return { ref$, click$ };
}

export function createCapabilityCards(surface: CapabilitySurface) {
  return {
    build: createCard(surface, "build"),
    search: createCard(surface, "find_people"),
    research: createCard(surface, "research"),
    create: createCard(surface, "create"),
    workflow: createCard(surface, "workflow"),
  };
}
