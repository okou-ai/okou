import { onRef } from "../utils.ts";
import { command, computed, state } from "ccstate";

export const ARTIFACT_LIBRARY_VIEWPORT_ID = "artifact-library-viewport";

export function artifactLibraryViewport() {
  return document.getElementById(ARTIFACT_LIBRARY_VIEWPORT_ID);
}

function firstArtifactPast(
  items: readonly HTMLElement[],
  edge: "top" | "bottom",
  limit: number,
): number {
  let lower = 0;
  let upper = items.length;
  while (lower < upper) {
    const middle = Math.floor((lower + upper) / 2);
    if (items[middle]!.getBoundingClientRect()[edge] <= limit) {
      lower = middle + 1;
    } else {
      upper = middle;
    }
  }
  return lower;
}

const EMPTY_ITEMS: ReadonlySet<string> = new Set();

interface ArtifactLibraryLayout {
  readonly content: HTMLElement;
  readonly viewport: HTMLElement;
  readonly items: readonly HTMLElement[];
}

/** Keep every card's geometry, and mount its controls and cover on approach. */
export function createArtifactLibraryViewport() {
  const layout$ = state<ArtifactLibraryLayout | null>(null);
  const mounted$ = state<ReadonlySet<string>>(EMPTY_ITEMS);
  const measure$ = command(({ get, set }) => {
    const layout = get(layout$);
    if (!layout) {
      return;
    }
    const { viewport, items } = layout;
    const { top, bottom, height } = viewport.getBoundingClientRect();
    if (!height) {
      // A preview can hide the viewport on narrow screens. Keep the existing window.
      return;
    }
    const start = firstArtifactPast(items, "bottom", top - height / 2);
    const end = firstArtifactPast(items, "top", bottom + height / 2);
    const nearby = items.slice(start, end).map((item) => {
      return item.dataset.artifactId!;
    });
    const mounted = get(mounted$);
    if (
      nearby.every((id) => {
        return mounted.has(id);
      })
    ) {
      return;
    }
    // Keep visited controls mounted so scrolling cannot tear down a live menu.
    set(mounted$, new Set([...mounted, ...nearby]));
  });
  return {
    mountedDetails$: computed((get) => {
      return get(mounted$);
    }),
    contentCommitted$: command(({ set }, content: HTMLDivElement | null) => {
      const viewport = content?.closest<HTMLElement>(
        '[data-slot="scroll-area-viewport"]',
      );
      if (content && viewport) {
        set(layout$, {
          content,
          viewport,
          items: Array.from(
            content.querySelectorAll<HTMLElement>("[data-artifact-id]"),
          ),
        });
        set(measure$);
      }
    }),
    contentRef$: onRef(
      command(({ get, set }, content: HTMLDivElement, signal: AbortSignal) => {
        const viewport = content.closest<HTMLElement>(
          '[data-slot="scroll-area-viewport"]',
        );
        if (!viewport) {
          return;
        }
        const target = content.dataset.artifactScrollTarget;
        if (
          !target ||
          !content.querySelector(`[data-artifact-id="${CSS.escape(target)}"]`)
        ) {
          viewport.scrollTop = 0;
        }
        const measure = () => {
          set(measure$);
        };
        viewport.addEventListener("scroll", measure, { passive: true, signal });
        window.addEventListener("resize", measure, { signal });
        signal.addEventListener(
          "abort",
          () => {
            if (get(layout$)?.content === content) {
              set(layout$, null);
              set(mounted$, EMPTY_ITEMS);
            }
          },
          { once: true },
        );
      }),
    ),
  };
}
