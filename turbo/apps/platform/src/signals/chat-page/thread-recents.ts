import { command, computed, state } from "ccstate";
import { array, iso, object, string } from "zod";
import { nowDate } from "../../lib/time.ts";
import { currentWorkspaceIdentity$ } from "../auth.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { localStorageSignals } from "../external/local-storage.ts";
import {
  bindWorkspaceResize,
  createResizeMask,
} from "../okou-page/unified-chat-workspace.ts";
import {
  deletedProjectIds$,
  unarchivedProjects$,
} from "../projects/projects.ts";
import { jsonParseOr, onRef, resetSignal } from "../utils.ts";
import { eventDrivenChatThreads$ } from "./chat-thread-event-sourcing.ts";

const DEFAULT_ROWS = 3;
const MAX_ROWS = 6;
const ROW_HEIGHT = 32;
const visitsSchema = array(object({ id: string(), openedAt: iso.datetime() }));

function visits(value: string | null) {
  const parsed = visitsSchema.safeParse(
    jsonParseOr<unknown>(value ?? "[]", null),
  );
  return parsed.success ? parsed.data : [];
}

const visitStorage$ = computed(async (get) => {
  const owner = await get(currentWorkspaceIdentity$);
  return owner
    ? localStorageSignals(`thread-recents:${owner.orgId}:${owner.userId}`)
    : null;
});

// Record successful primary visits only. Background activity and the side pane
// must never change this order. Keep one extra slot for the open chat.
export const recordThreadVisit$ = command(
  async ({ get, set }, id: string, signal: AbortSignal) => {
    const storage = await get(visitStorage$);
    signal.throwIfAborted();
    if (!storage) {
      return;
    }
    const previous = visits(set(storage.readFresh$)).filter((visit) => {
      return visit.id !== id;
    });
    const visit = { id, openedAt: nowDate().toISOString() };
    set(storage.set$, JSON.stringify([visit, ...previous.slice(0, MAX_ROWS)]));
  },
);

export const recentThreads$ = computed(async (get) => {
  const storage = await get(visitStorage$);
  const history = storage ? visits(get(storage.get$)) : [];
  const current = get(currentChatThreadId$);
  const projects = get(unarchivedProjects$);
  const deleted = get(deletedProjectIds$);
  const threads = get(eventDrivenChatThreads$);
  return history
    .flatMap(({ id, openedAt }) => {
      if (id === current) {
        return [];
      }
      const thread = threads.find((item) => {
        return item.id === id;
      });
      if (!thread || thread.archived) {
        return [];
      }
      const project = projects.find((item) => {
        return item.id === thread.projectId;
      });
      if (thread.projectId && !project && !deleted.has(thread.projectId)) {
        return [];
      }
      return [{ id, openedAt, title: thread.title, project }];
    })
    .slice(0, MAX_ROWS);
});

const preferredRows$ = state(DEFAULT_ROWS);
const expanded$ = state(true);
const dragRows$ = state<number | null>(null);
const drag$ = resetSignal();
const availableRows$ = state(MAX_ROWS);

// Reserve room for the column header, pinned actions, and main list on short
// windows. Never clip a link or leave it focusable outside the visible rows.
export const recentsPanelRef$ = onRef(
  command(({ set }, element: HTMLElement, signal: AbortSignal) => {
    function measure() {
      const height = element.parentElement?.clientHeight;
      if (height) {
        set(
          availableRows$,
          Math.max(1, Math.floor((height - 320) / ROW_HEIGHT)),
        );
      }
    }
    measure();
    window.addEventListener("resize", measure, { signal });
  }),
);

export const recentsResizing$ = computed((get) => {
  return get(dragRows$) !== null;
});
export const recentsLimit$ = computed((get) => {
  return Math.min(MAX_ROWS, get(availableRows$));
});
export const recentsCount$ = computed((get) => {
  const count = get(dragRows$) ?? (get(expanded$) ? get(preferredRows$) : 0);
  return Math.min(count, get(recentsLimit$));
});
export const expandRecents$ = command(({ set }, open: boolean) => {
  set(expanded$, open);
});
export const resetRecents$ = command(({ set }) => {
  set(preferredRows$, DEFAULT_ROWS);
  set(expanded$, true);
});
export const resizeRecents$ = command(
  (
    { get, set },
    handle: HTMLDivElement,
    {
      pointerId,
      startY,
      initial,
      limit,
    }: {
      pointerId: number;
      startY: number;
      initial: number;
      limit: number;
    },
    owner: AbortSignal,
  ) => {
    const signal = set(drag$, owner);
    const mask = createResizeMask("data-recents-resize-mask");
    mask.style.cursor = "row-resize";
    handle.setPointerCapture(pointerId);
    set(dragRows$, initial);
    bindWorkspaceResize(
      {
        handle,
        pointerId,
        mask,
        axis: "y",
        onMove(y) {
          const rows = initial + Math.round((startY - y) / ROW_HEIGHT);
          set(dragRows$, Math.max(0, Math.min(rows, limit)));
        },
        finish() {
          const rows = get(recentsCount$);
          if (rows !== initial) {
            set(expanded$, rows > 0);
            if (rows > 0) {
              set(preferredRows$, rows);
            }
          }
          set(drag$);
        },
        onAbort() {
          set(dragRows$, null);
        },
      },
      signal,
    );
  },
);
