import { command, computed, state } from "ccstate";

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
  const mounted$ = state<ReadonlySet<string> | null>(EMPTY_ITEMS);
  const measure$ = command(({ get, set }) => {
    const layout = get(layout$);
    if (!layout) {
      return;
    }
    const { viewport, items } = layout;
    const { top, bottom, height } = viewport.getBoundingClientRect();
    if (!height) {
      // There is no window to measure when the layout has no extent.
      set(mounted$, null);
      return;
    }
    const start = firstArtifactPast(items, "bottom", top - height / 2);
    const end = firstArtifactPast(items, "top", bottom + height / 2);
    const nearby = items.slice(start, end).map((item) => {
      return item.dataset.artifactId!;
    });
    const mounted = get(mounted$);
    if (
      mounted &&
      nearby.every((id) => {
        return mounted.has(id);
      })
    ) {
      return;
    }
    // Keep visited controls mounted so scrolling cannot tear down a live menu.
    set(mounted$, new Set([...(mounted ?? EMPTY_ITEMS), ...nearby]));
  });
  return {
    mountedDetails$: computed((get) => {
      return get(mounted$);
    }),
    reset$: command(({ set }) => {
      set(mounted$, EMPTY_ITEMS);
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
    observe$: command(
      (
        { get, set },
        content: HTMLElement,
        viewport: HTMLElement,
        signal: AbortSignal,
      ) => {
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
            }
          },
          { once: true },
        );
      },
    ),
  };
}
