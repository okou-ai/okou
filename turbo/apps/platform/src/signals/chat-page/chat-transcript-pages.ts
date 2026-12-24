import type { ChatThreadRowSignals } from "./chat-thread-rows.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
import { equalArrays } from "../../lib/equality.ts";
import { onRef, waitForAnimationFrame } from "../utils.ts";
import type { ChatEventGroup } from "./chat-event.ts";
import { isRenderableAssistantEvent } from "./chat-event-display.ts";
import type { ThreadScrollPosition } from "./chat-thread-scroll.ts";

// Measure whole stretches of natural-flow rows, including their gaps and folded
// work. An event can have no DOM of its own. Keep each run in a single page.
const GROUPS_PER_PAGE = 8;
const MIN_VIRTUAL_GROUPS = 20;
const ESTIMATED_GROUP_HEIGHT = 144;

interface TranscriptPage {
  readonly key: string;
  readonly start: number;
  readonly end: number;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.groups[].question.grant.duration$
function transcriptPages(groups: readonly ChatEventGroup[]) {
  const pages: TranscriptPage[] = [];
  const pageByEvent = new Map<string, number>();
  let start = 0;
  for (let i = 0; i < groups.length; i++) {
    const group = groups[i]!;
    const first = group.events[0];
    if (
      i - start >= GROUPS_PER_PAGE &&
      (group.role === "user" || groups[i - 1]?.role === "assistant") &&
      first &&
      !first.isQueued &&
      !(
        first.runId &&
        groups[i - 1]!.events.some((event) => {
          return event.runId === first.runId;
        })
      )
    ) {
      pages.push({ key: groups[start]!.beginEventId, start, end: i });
      start = i;
    }
    pageByEvent.set(group.beginEventId, pages.length);
    for (const event of group.events) {
      pageByEvent.set(event.id, pages.length);
    }
  }
  pages.push({ key: groups[start]!.beginEventId, start, end: groups.length });
  return { pages, pageByEvent, groups };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.sizes$
function createPageMeasurements() {
  const sizes$ = state({ width: 0, heights: new Map<string, number>() });
  const container$ = state<HTMLElement | null>(null);
  const containerOnRef$ = onRef(
    command(({ get, set }, element: HTMLElement, signal: AbortSignal) => {
      set(container$, element);
      signal.addEventListener(
        "abort",
        () => {
          if (get(container$) === element) {
            set(container$, null);
          }
        },
        { once: true },
      );
    }),
  );
  // React detaches a page ref before removing its DOM. Capture the final
  // natural-flow height while it is still available for its spacer.
  const pageOnRef$ = onRef(
    command(({ get, set }, page: HTMLElement, signal: AbortSignal) => {
      signal.addEventListener(
        "abort",
        () => {
          const key = page.dataset.transcriptPage;
          const { width, height } = page.getBoundingClientRect();
          if (
            !key ||
            !width ||
            !page.closest<HTMLElement>("[data-scroll-container]")?.clientHeight
          ) {
            return;
          }
          const previous = get(sizes$);
          const heights = new Map(
            previous.width === width ? previous.heights : [],
          );
          heights.set(key, height);
          set(sizes$, { width, heights });
        },
        { once: true },
      );
    }),
  );
  return { sizes$, container$, containerOnRef$, pageOnRef$ };
}

function positionAtOffset(
  index: ReturnType<typeof transcriptPages>,
  offsets: readonly number[],
  offset: number,
): ThreadScrollPosition | null {
  const pageIndex =
    offsets.findIndex((end) => {
      return end > offset;
    }) - 1;
  const page = index.pages[pageIndex];
  if (!page) {
    return null;
  }
  const fraction =
    (offset - offsets[pageIndex]!) /
    (offsets[pageIndex + 1]! - offsets[pageIndex]!);
  const approximate = Math.min(
    page.end - 1,
    page.start + Math.floor(fraction * (page.end - page.start)),
  );
  const groups = index.groups;
  for (let i = approximate; i >= page.start; i--) {
    const group = groups[i]!;
    const anchor =
      group.role === "user"
        ? group.events.find((event) => {
            return !event.isQueued;
          })
        : group.events.find(isRenderableAssistantEvent);
    if (anchor) {
      return { targetEventId: anchor.id, viewportOffsetTop: 0 };
    }
  }
  return {
    targetEventId: groups[page.start]!.beginEventId,
    viewportOffsetTop: 0,
  };
}

interface PageCoverage {
  readonly center: string;
  readonly before: number;
  readonly after: number;
}

export function visibleTranscriptSpacer(
  viewport: HTMLElement,
): "before" | "after" | null {
  const bounds = viewport.getBoundingClientRect();
  for (const spacer of viewport.querySelectorAll<HTMLElement>(
    "[data-transcript-spacer]",
  )) {
    const rect = spacer.getBoundingClientRect();
    if (
      rect.height > 0 &&
      rect.top < bounds.bottom - 1 &&
      rect.bottom > bounds.top + 1
    ) {
      return spacer.dataset.transcriptSpacer === "before" ? "before" : "after";
    }
  }
  return null;
}

function pageRange(
  index: ReturnType<typeof transcriptPages> | null,
  target: ThreadScrollPosition | null,
  coverage: PageCoverage | null,
) {
  if (!index) {
    return null;
  }
  const { pages, pageByEvent } = index;

  const center =
    (target && pageByEvent.get(target.targetEventId)) ?? pages.length - 1;
  const key = pages[center]!.key;
  const extra = coverage?.center === key ? coverage : null;
  const first = Math.max(0, center - 1 - (extra?.before ?? 0));
  const last = Math.min(pages.length - 1, center + 1 + (extra?.after ?? 0));
  return {
    center: key,
    first,
    last,
    start: pages[first]!.start,
    end: pages[last]!.end,
  };
}

function offsetInsideSpacer(
  spacer: HTMLElement,
  viewportTop: number,
  viewportHeight: number,
): number | null {
  const rect = spacer.getBoundingClientRect();
  if (!rect.height || viewportTop >= rect.bottom) {
    return null;
  }
  if (
    viewportTop < rect.top &&
    (spacer.dataset.transcriptSpacer !== "before" ||
      rect.top >= viewportTop + viewportHeight)
  ) {
    return null;
  }
  return Math.max(0, viewportTop - rect.top);
}

interface MountedTranscript {
  index: ReturnType<typeof transcriptPages>;
  first: number;
  last: number;
  rows: ChatThreadRowSignals[][];
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.layout$.result.rows[][].model$.result.group.question.grant.duration$
function createPageGeometry(
  mounted$: Computed<MountedTranscript | null>,
  sizes$: ReturnType<typeof createPageMeasurements>["sizes$"],
) {
  const offsets$ = computed((get) => {
    const offsets = [0];
    const sizes = get(sizes$);
    for (const page of get(mounted$)?.index.pages ?? []) {
      const size =
        sizes.heights.get(page.key) ??
        (page.end - page.start) * ESTIMATED_GROUP_HEIGHT;
      offsets.push(offsets[offsets.length - 1]! + size);
    }
    return offsets;
  });
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.rows[][].model$.result.group.question.grant.duration$
  const layout$ = computed((get) => {
    const range = get(mounted$);
    if (!range) {
      return null;
    }
    const index = range.index;
    const offsets = get(offsets$);
    return {
      pages: index.pages.slice(range.first, range.last + 1),
      rows: range.rows,
      first: range.first,
      before: offsets[range.first]!,
      after: offsets[index.pages.length]! - offsets[range.last + 1]!,
    };
  });
  // Ordinary scrolling captures a mounted event. A thumb drag can land
  // entirely inside a spacer; use its estimated coordinate to open a page
  // directly without walking or preparing the intervening history.
  const positionInSpacer$ = command(
    ({ get }, viewport: HTMLElement): ThreadScrollPosition | null => {
      const layout = get(layout$);
      if (!layout || !viewport.clientHeight) {
        return null;
      }
      const top = viewport.getBoundingClientRect().top;
      for (const spacer of viewport.querySelectorAll<HTMLElement>(
        "[data-transcript-spacer]",
      )) {
        const localOffset = offsetInsideSpacer(
          spacer,
          top,
          viewport.clientHeight,
        );
        if (localOffset === null) {
          continue;
        }
        const offsets = get(offsets$);
        const index = get(mounted$)!.index;
        const start =
          spacer.dataset.transcriptSpacer === "before"
            ? 0
            : layout.first + layout.pages.length;
        const offset = offsets[start]! + localOffset;
        return positionAtOffset(index, offsets, offset);
      }
      return null;
    },
  );
  return { layout$, positionInSpacer$ };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.measurements.sizes$
export function createTranscriptWindow(
  groups$: Computed<ChatEventGroup[]>,
  position$: Computed<ThreadScrollPosition | null>,
) {
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.groups[].question.grant.duration$
  const index$ = computed((get) => {
    const groups = get(groups$);
    return groups.length < MIN_VIRTUAL_GROUPS ? null : transcriptPages(groups);
  });
  // Reuse the page lookup even for a folded event with no mounted row.
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.question.grant.duration$
  const groupForEvent$ = command(({ get }, eventId: string) => {
    const index = get(index$);
    const page = index?.pages[index.pageByEvent.get(eventId) ?? -1];
    if (index && !page) {
      return undefined;
    }
    const groups = get(groups$);
    const candidates = page ? groups.slice(page.start, page.end) : groups;
    return candidates.find((group) => {
      return group.events.some((event) => {
        return event.id === eventId;
      });
    });
  });
  const coverage$ = state<PageCoverage | null>(null);
  const range$ = computed((get) => {
    return pageRange(get(index$), get(position$), get(coverage$));
  });
  const hasLaterReply$ = computed((get) => {
    const range = get(range$);
    if (!range) {
      return false;
    }
    const groups = get(groups$);
    for (let index = groups.length - 1; index >= range.end; index--) {
      const group = groups[index]!;
      if (
        group.role === "assistant" &&
        (group.events.length === 0 ||
          group.events.some(isRenderableAssistantEvent))
      ) {
        return true;
      }
    }
    return false;
  });
  const measurements = createPageMeasurements();
  const fillViewport$ = command(({ get, set }) => {
    const viewport = get(measurements.container$)?.closest<HTMLElement>(
      "[data-scroll-container]",
    );
    const range = get(range$);
    const side = viewport && visibleTranscriptSpacer(viewport);
    if (!range || !side) {
      return false;
    }
    if (
      side === "before" ? range.start === 0 : range.end === get(groups$).length
    ) {
      return false;
    }
    const prior = get(coverage$);
    const coverage =
      prior?.center === range.center
        ? prior
        : { center: range.center, before: 0, after: 0 };
    set(coverage$, { ...coverage, [side]: coverage[side] + 1 });
    return true;
  });
  return {
    index$,
    groupForEvent$,
    range$,
    hasLaterReply$,
    fillViewport$,
    measurements,
  };
}

// WebKit can shift a retained message even when it supports overflow-anchor.
// Measure the shift that remains after the browser lays out the new pages.
function anchorInPageWindow(
  container: HTMLElement | null,
  position: ThreadScrollPosition | null,
) {
  if (!container) {
    return null;
  }
  const viewport = container.closest<HTMLElement>("[data-scroll-container]");
  const anchors = Array.from(
    container.querySelectorAll<HTMLElement>(
      "[data-chat-scroll-anchor-event-id]",
    ),
  );
  // At the bottom there is no saved reading position. Keep the last message
  // in place if the first retained bubble loses its stacked spacing.
  const anchor = position
    ? anchors.find((node) => {
        return node.dataset.chatScrollAnchorEventId === position.targetEventId;
      })
    : anchors.at(-1);
  if (!viewport || !anchor || !viewport.clientHeight) {
    return null;
  }
  const viewportOffset = () => {
    return (
      anchor.getBoundingClientRect().top - viewport.getBoundingClientRect().top
    );
  };
  const offset = viewportOffset();
  return (current: ThreadScrollPosition | null) => {
    if (!viewport.contains(anchor) || !viewport.clientHeight) {
      return;
    }
    // A deferred commit can change scrollTop through anchoring or clamping.
    // Only a newer reading position records movement by the reader.
    const target =
      current && current !== position ? current.viewportOffsetTop : offset;
    const delta = viewportOffset() - target;
    if (Math.abs(delta) >= 1) {
      viewport.scrollTop += delta;
    }
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.layout$.result.rows[][].model$.result.group.question.grant.duration$
export function createTranscriptPages(
  window: ReturnType<typeof createTranscriptWindow>,
  visibleRows$: Computed<readonly ChatThreadRowSignals[]>,
  syncVisibleRows$: Command<void, []>,
  position$: Computed<ThreadScrollPosition | null>,
) {
  const { index$, range$, fillViewport$, measurements } = window;
  // Until the next window's signal objects are ready, the existing rows
  // still determine both the pages on screen and their surrounding spacers.
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.index.groups[].question.grant.duration$
  const mounted$ = computed((get): MountedTranscript | null => {
    const index = get(index$);
    if (!index) {
      return null;
    }
    const byPage = new Map<number, ChatThreadRowSignals[]>();
    for (const row of get(visibleRows$)) {
      const page = index.pageByEvent.get(get(row.model$).group.beginEventId);
      if (page !== undefined) {
        const rows = byPage.get(page);
        if (rows) {
          rows.push(row);
        } else {
          byPage.set(page, [row]);
        }
      }
    }
    if (!byPage.size) {
      return null;
    }
    const first = Math.min(...byPage.keys());
    const last = Math.max(...byPage.keys());
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].model$.result.group.question.grant.duration$
    const rows = index.pages.slice(first, last + 1).map((_, i) => {
      return byPage.get(first + i) ?? [];
    });
    return { index, first, last, rows };
  });
  const tailMounted$ = computed((get) => {
    const mounted = get(mounted$);
    return !mounted || mounted.last === mounted.index.pages.length - 1;
  });
  const awaitingAnchor$ = computed((get) => {
    const target = get(position$);
    const index = get(index$);
    if (!target || !index) {
      return false;
    }
    const mounted = get(mounted$);
    const page = index.pageByEvent.get(target.targetEventId);
    return (
      page !== undefined &&
      (!mounted || page < mounted.first || page > mounted.last)
    );
  });
  const rangePrepared$ = computed((get) => {
    const mounted = get(mounted$);
    const range = get(range$);
    return (
      !!mounted &&
      !!range &&
      mounted.first === range.first &&
      mounted.last === range.last
    );
  });
  const { layout$, positionInSpacer$ } = createPageGeometry(
    mounted$,
    measurements.sizes$,
  );
  const publishRows$ = command(async ({ get, set }, signal: AbortSignal) => {
    const previous = get(mounted$);
    const next = get(range$);
    const container = get(measurements.container$);
    const position = get(position$);
    const restore =
      previous && next && previous.first !== next.first
        ? anchorInPageWindow(container, position)
        : null;
    set(syncVisibleRows$);
    if (!restore || !container) {
      return;
    }
    const first = get(layout$)?.pages[0]?.key;
    if (!first || first === previous?.index.pages[previous.first]?.key) {
      return;
    }
    // Let subscribers publish the prepared rows before the browser starts
    // another input task. A deferred render can still land on a later frame.
    await Promise.resolve();
    signal.throwIfAborted();
    for (let frame = 0; frame <= 2; frame++) {
      const current = get(position$);
      if (
        current?.targetEventId !== position?.targetEventId ||
        get(measurements.container$) !== container
      ) {
        return;
      }
      if (
        container.querySelector<HTMLElement>("[data-transcript-page]")?.dataset
          .transcriptPage === first
      ) {
        restore(current);
        return;
      }
      if (frame < 2) {
        await waitForAnimationFrame(signal);
        signal.throwIfAborted();
      }
    }
  });
  return {
    range$,
    rangePrepared$,
    publishRows$,
    awaitingAnchor$,
    tailMounted$,
    fillViewport$,
    layout$,
    containerOnRef$: measurements.containerOnRef$,
    pageOnRef$: measurements.pageOnRef$,
    positionInSpacer$,
  };
}

export type TranscriptPages = ReturnType<typeof createTranscriptPages>;

type TranscriptLayout = ReturnType<TranscriptPages["layout$"]["read"]>;

// The list owns page geometry and row order. Each row subscribes to its own
// model, so streaming text can change while the same row stays in place.
export function sameTranscriptLayout(
  previous: TranscriptLayout,
  next: TranscriptLayout,
): boolean {
  if (previous === next) {
    return true;
  }
  if (!previous || !next) {
    return false;
  }
  return (
    previous.first === next.first &&
    previous.before === next.before &&
    previous.after === next.after &&
    equalArrays(previous.pages, next.pages, (a, b) => {
      return a.key === b.key && a.start === b.start && a.end === b.end;
    }) &&
    equalArrays(previous.rows, next.rows, (a, b) => {
      return equalArrays(a, b);
    })
  );
}
