import { command, computed, state } from "ccstate";
import { localStorageSignals } from "../external/local-storage.ts";
import {
  bindWorkspaceResize,
  createResizeMask,
} from "./unified-chat-workspace.ts";
import { CHAT_THREAD_VIRTUAL_ROW_HEIGHT } from "./sidebar-state.ts";
import { onDomEventFn, onRef, resetSignal } from "../utils.ts";

export const SIDEBAR_AGENT_ROW_HEIGHT = CHAT_THREAD_VIRTUAL_ROW_HEIGHT;
export const SIDEBAR_AGENT_LIST_PADDING = 12;
export const SIDEBAR_AGENT_DEFAULT_ROWS = 3;
const SIDEBAR_AGENT_MAX_ROWS = 8;
const SIDEBAR_DEVICES_MIN_HEIGHT = 220;

const rowsStorage = localStorageSignals("workspace-agents-rows");
const dragRows$ = state<number | null>(null);
const drag$ = resetSignal();
const availableRows$ = state(SIDEBAR_AGENT_MAX_ROWS);
const agentSearchFocused$ = state(false);

export const sidebarAgentSearchFocused$ = computed((get) => {
  return get(agentSearchFocused$);
});
export const setSidebarAgentSearchFocused$ = command(
  ({ set }, focused: boolean) => {
    set(agentSearchFocused$, focused);
  },
);

function parseStoredRows(raw: string | null): number | null {
  if (raw === null || raw.trim() === "") {
    return null;
  }
  const value = Number(raw);
  return Number.isInteger(value) && value >= 0 ? value : null;
}

export const sidebarAgentsMaxRows$ = computed((get) => {
  return Math.min(SIDEBAR_AGENT_MAX_ROWS, get(availableRows$));
});

export const sidebarAgentsRows$ = computed((get) => {
  const limit = get(sidebarAgentsMaxRows$);
  const dragging = get(dragRows$);
  if (dragging !== null) {
    return Math.max(0, Math.min(dragging, limit));
  }
  const stored = parseStoredRows(get(rowsStorage.get$));
  const preferred = stored ?? SIDEBAR_AGENT_DEFAULT_ROWS;
  return Math.max(0, Math.min(preferred, limit));
});

export const sidebarAgentsSplitRef$ = onRef(
  command(({ set }, element: HTMLElement, signal: AbortSignal) => {
    function measure() {
      const height = element.clientHeight;
      if (height) {
        set(
          availableRows$,
          Math.max(
            1,
            Math.floor(
              (height - SIDEBAR_DEVICES_MIN_HEIGHT) / SIDEBAR_AGENT_ROW_HEIGHT,
            ),
          ),
        );
      }
    }
    measure();
    window.addEventListener("resize", onDomEventFn(measure), { signal });
    signal.addEventListener(
      "abort",
      () => {
        set(agentSearchFocused$, false);
      },
      { once: true },
    );
  }),
);

export const resetSidebarAgentsRows$ = command(({ set }) => {
  set(rowsStorage.set$, String(SIDEBAR_AGENT_DEFAULT_ROWS));
});

export const keySidebarAgentsRows$ = command(({ get, set }, key: string) => {
  const rows = get(sidebarAgentsRows$);
  const limit = get(sidebarAgentsMaxRows$);
  const next = new Map([
    ["ArrowUp", rows - 1],
    ["ArrowDown", rows + 1],
    ["Home", 0],
    ["End", limit],
  ]).get(key);
  if (next === undefined) {
    return false;
  }
  const clamped = Math.max(0, Math.min(next, limit));
  if (clamped !== rows) {
    set(rowsStorage.set$, String(clamped));
  }
  return true;
});

export const resizeSidebarAgents$ = command(
  (
    { get, set },
    handle: HTMLDivElement,
    {
      pointerId,
      startY,
    }: {
      pointerId: number;
      startY: number;
    },
    owner: AbortSignal,
  ) => {
    const initial = get(sidebarAgentsRows$);
    const limit = get(sidebarAgentsMaxRows$);
    const signal = set(drag$, owner);
    const mask = createResizeMask("data-sidebar-agents-resize-mask");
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
          const rows =
            initial + Math.round((y - startY) / SIDEBAR_AGENT_ROW_HEIGHT);
          set(dragRows$, Math.max(0, Math.min(rows, limit)));
        },
        finish() {
          const rows = get(dragRows$);
          set(drag$);
          if (rows !== null && rows !== initial) {
            set(rowsStorage.set$, String(rows));
          }
        },
        onAbort() {
          set(dragRows$, null);
        },
      },
      signal,
    );
  },
);
