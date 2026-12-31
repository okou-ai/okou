import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { desktopWorkspaceMode$ } from "../okou-page/workspace-sidebar-mode.ts";
import { i18n } from "../../i18n/index.ts";
import { now } from "../../lib/time.ts";
import { command, computed, state } from "ccstate";
import { TEXT_TOAST_ACTION, toast } from "@okouai/ui/components/ui/sonner";
import { focusAfterTabClose } from "../view-router.ts";
import { onDomEventFn } from "../utils.ts";
import { catalogComputers$ } from "../agent-catalog.ts";
import {
  authenticatedSessionKey$,
  currentWorkspaceIdentity$,
} from "../auth.ts";
import { currentWorkflowDetail$ } from "../workflows-page/workflows-signals.ts";
import { automationEventTarget$ } from "../workflows-page/workflow-automation-event.ts";
import { artifactCatalogSidebar } from "../artifacts-page/artifact-catalog-instance.ts";
import {
  readPanelTabs,
  writePanelTab,
  type PanelTab,
} from "../external/panel-tab-store.ts";
import { sidebarViewport } from "../remote-viewport.ts";
import {
  directoryFullscreen$,
  sharedThreadPreview$,
} from "../okou-page/workspace-directory-panel.ts";
import { isPanel, panelPath, type PanelType } from "../panel-routes.ts";
import { remoteDeviceDirectory$ } from "../remote-device-directory.ts";
import { panelRouter, sideChatId } from "../route.ts";
import { artifactTitles$ } from "../artifacts-page/owned-artifacts.ts";
import { savedComputers$ } from "../owned-computers.ts";
import { chatThreadMetaMap$ } from "./chat-thread-event-sourcing.ts";
import {
  imageFullscreen$,
  imageGallery$,
  imageLocation$,
  selectGalleryEntry,
} from "./image-panel.ts";
import {
  panelCollapsed$,
  panelGuideAvailable$,
  panelSession$,
} from "./panel-location.ts";
import { toolAttachment$, toolPanel$ } from "./tool-panel.ts";

// Fullscreen tools render their own controls outside the split frame.
export const panelFullscreen$ = computed((get) => {
  const type = get(panelRouter.searchParams$).get("pnl_type");
  if (type === "node") {
    return get(sidebarViewport.active$);
  }
  if (type === "image") {
    return get(imageFullscreen$);
  }
  if (get(artifactCatalogSidebar.open$)) {
    return get(artifactCatalogSidebar.fullscreen$);
  }
  const tool = get(toolPanel$);
  return tool ? get(tool.panel.fullscreen$) : get(directoryFullscreen$);
});

function panelTabId(params: URLSearchParams) {
  const path = panelPath(params);
  if (path?.type === "node") {
    return "node";
  }
  // Selecting a draft can reuse the thread's mail runtime.
  const draft =
    path?.type === "mail"
      ? params.get("pnl_mailId")
      : path?.type === "mail-batch"
        ? params.get("pnl_batchId")
        : null;
  return JSON.stringify([path, draft]);
}

const activePanelTab$ = computed((get) => {
  const params = get(panelRouter.searchParams$);
  const icon = params.get("pnl_type");
  if (!get(panelSession$) || !isPanel(icon) || icon === "start") {
    return null;
  }
  return { id: panelTabId(params), icon, query: params.toString() };
});

function panelLabel(type: PanelType) {
  return i18n.t(($) => {
    switch (type) {
      case "skill": {
        return $.workflows.common.workflow;
      }
      case "start": {
        return $.appShell.panelStart.sidebarTitle;
      }
      case "node": {
        return $.remoteDevices.usage.computer;
      }
      case "sharedThread": {
        return $.artifacts.kinds.sharedConversation;
      }
      case "image": {
        return $.artifacts.kinds.image;
      }
      case "chat": {
        return $.chat.documentTitle;
      }
      case "mail": {
        return $.chat.mail.email;
      }
      case "mails": {
        return $.chat.mail.manager.title;
      }
      case "mail-batch": {
        return $.chat.mail.manager.title;
      }
      case "browser": {
        return $.browserSession.title;
      }
      case "artifacts": {
        return $.artifacts.title;
      }
      case "artifact": {
        return $.artifacts.sidebar.singularTitle;
      }
      case "attachment": {
        return $.artifacts.kinds.file;
      }
      case "computers": {
        return $.computers.settings;
      }
      case "automations": {
        return $.chat.automations.title;
      }
      case "queue": {
        return $.queue.purchase.title;
      }
    }
  });
}

// The workspace already has these names, including for inactive tabs.
const panelDirectoryTitle$ = computed((get) => {
  const artifacts = get(artifactTitles$);
  const threads = get(chatThreadMetaMap$);
  const computers = get(savedComputers$);
  return (tab: Pick<PanelTab, "icon" | "query">) => {
    const params = new URLSearchParams(tab.query);
    if (tab.icon === "artifact" || tab.icon === "sharedThread") {
      return artifacts.get(params.get("pnl_artifactId") ?? "");
    }
    if (tab.icon === "chat") {
      return threads.get(params.get("pnl_threadId") ?? "")?.title;
    }
    if (tab.icon === "node") {
      const id = params.get("pnl_deviceId");
      return computers.find((device) => {
        return device.id === id;
      })?.displayName;
    }
    return undefined;
  };
});

const workflowTitle$ = computed(async (get) => {
  if (get(automationEventTarget$)) {
    return undefined;
  }
  const detail = await get(currentWorkflowDetail$);
  return detail?.displayName ?? detail?.name;
});

const panelTitle$ = computed(async (get) => {
  const params = get(panelRouter.searchParams$);
  const type = params.get("pnl_type");
  if (type === "skill") {
    return get(workflowTitle$);
  }
  if (type === "artifact") {
    const tools = get(toolPanel$);
    return (
      await get(
        tools?.panel.artifactCatalog.selectedArtifactDetail$ ??
          artifactCatalogSidebar.detail$,
      )
    )?.title;
  }
  if (type === "sharedThread") {
    return (await get(sharedThreadPreview$))?.title;
  }
  if (type === "attachment") {
    return (await get(toolAttachment$))?.filename;
  }
  if (type === "image") {
    const location = get(imageLocation$);
    const gallery = await get(imageGallery$);
    return location && gallery
      ? selectGalleryEntry(gallery, location.imageId).current?.filename
      : undefined;
  }
  if (type === "node") {
    const id = params.get("pnl_deviceId");
    return (await get(remoteDeviceDirectory$)).find((device) => {
      return device.id === id;
    })?.displayName;
  }
  return undefined;
});

type Row = PanelTab & { readonly opened: number; readonly lastActive?: number };

interface Session {
  readonly key: string;
  readonly list: Promise<readonly Row[]>;
  readonly pending: Promise<readonly Row[]>;
}

const session$ = state<Session | null>(null);
export const panelTabWrite$ = computed((get) => {
  return get(session$)?.pending;
});
const currentSession$ = computed((get) => {
  const session = get(session$);
  return session?.key === get(authenticatedSessionKey$) ? session : null;
});

const savedPanelTabs$ = computed(async (get) => {
  const session = get(currentSession$);
  if (session) {
    return session.list;
  }
  const owner = await get(currentWorkspaceIdentity$);
  return owner ? await readPanelTabs(owner) : [];
});

// The selected filename can change within a gallery. Never associate an
// earlier response with a new URL, even when both visits use one tab.
export const panelDetailTitle$ = computed(async (get) => {
  const active = get(activePanelTab$);
  if (!active || get(panelDirectoryTitle$)(active)) {
    return undefined;
  }
  return { query: active.query, title: await get(panelTitle$) };
});

export const savedPanelTitles$ = computed(async (get) => {
  const saved = await get(currentSession$)?.pending;
  return new Map(
    saved?.map((tab) => {
      return [tab.query, tab.title];
    }),
  );
});

// The strip, picker and keyboard close all name the same resource. A detail
// result only applies to the selection that requested it.
export const panelTabName$ = computed((get) => {
  const directoryTitle = get(panelDirectoryTitle$);
  return (
    tab: PanelTab,
    detail: Awaited<ReturnType<typeof panelDetailTitle$.read>>,
    saved?: ReadonlyMap<string, string>,
  ) => {
    const title =
      directoryTitle(tab) ||
      (detail?.query === tab.query && detail.title) ||
      saved?.get(tab.query) ||
      tab.title;
    return { ...tab, title };
  };
});

// A conversation can own only one composer. Check again on activation
// because a menu can still show the last list while navigation settles.
function canRestore(tab: PanelTab, main: string | null) {
  return (
    isPanel(tab.icon) &&
    tab.icon !== "start" &&
    (!main || sideChatId(new URLSearchParams(tab.query)) !== main)
  );
}

// Publish the URL and list together so a new selection always has a tab.
// Preview metadata and pending writes do not gate a visit.
export const panelTabs$ = computed(async (get) => {
  const current = get(activePanelTab$);
  const main = get(currentChatThreadId$);
  const saved = await get(savedPanelTabs$);
  const tabs: PanelTab[] = [];
  const recent: Row[] = [];
  let active: PanelTab | null = null;
  for (const tab of saved) {
    if (!canRestore(tab, main)) {
      continue;
    }
    if (current?.id === tab.id) {
      active = { ...tab, ...current };
      tabs.push(active);
    } else {
      tabs.push(tab);
      recent.push(tab);
    }
  }
  // Browser history can change the URL before the visit is recorded.
  if (current && !active) {
    active = { ...current, title: panelLabel(current.icon) };
    tabs.push(active);
  }
  recent.sort((a, b) => {
    return (b.lastActive ?? b.opened) - (a.lastActive ?? a.opened);
  });
  return { tabs, active, recent: active ? [active, ...recent] : recent };
});

export type PanelTabState = "blocked" | "working";
type AgentStates = ReadonlyMap<string, PanelTabState>;

// Reuse the sidebar's live agent list. A tab never opens its own connection.
export const agentStates$ = computed((get): AgentStates => {
  const states = new Map<string, PanelTabState>();
  for (const { id, reading } of get(catalogComputers$)) {
    if (typeof reading === "string") {
      continue;
    }
    for (const { state } of reading) {
      if (
        state === "blocked" ||
        (state === "working" && states.get(id) !== "blocked")
      ) {
        states.set(id, state);
      }
    }
  }
  return states;
});

export function panelTabState(tab: PanelTab, states: AgentStates) {
  const id = new URLSearchParams(tab.query).get("pnl_deviceId");
  return tab.icon === "node" && id ? states.get(id) : undefined;
}

// Keep the row stable. Only the all-tabs picker follows recency.
const search$ = state("");
export const panelTabSearch$ = computed((get) => {
  return get(search$);
});
export const setPanelTabSearch$ = command(({ set }, query: string) => {
  set(search$, query);
});

export const directoryDeviceTabs$ = computed(async (get) => {
  const devices = new Map<string, PanelTab>();
  if (get(desktopWorkspaceMode$)) {
    for (const tab of await get(savedPanelTabs$)) {
      const id = new URLSearchParams(tab.query).get("pnl_deviceId");
      if (id && tab.icon === "node") {
        devices.set(id, tab);
      }
    }
  }
  return devices;
});

type Change =
  | { type: "visit"; tab: Omit<PanelTab, "title"> }
  | { type: "close"; id: string }
  | { type: "undo"; tab: PanelTab };

function applyChange(
  previous: readonly Row[],
  change: Change,
  time: number,
  title?: string | null,
) {
  if (change.type === "close") {
    const tabs = previous.filter((row) => {
      return row.id !== change.id;
    });
    return { tabs, id: change.id, row: null };
  }
  const { tab } = change;
  const tabs = [...previous];
  const index = tabs.findIndex((entry) => {
    return entry.id === tab.id;
  });
  const saved = tabs[index];
  const row = {
    ...tab,
    title:
      (change.type === "undo" ? change.tab.title : title) ||
      (saved?.query === tab.query && saved.title) ||
      panelLabel(tab.icon),
    opened: saved?.opened ?? tab.opened ?? time,
    lastActive: time,
  };
  if (saved) {
    tabs[index] = row;
  } else {
    tabs.push(row);
    // Undo restores the original position.
    if (tab.opened !== undefined) {
      tabs.sort((a, b) => {
        return a.opened - b.opened;
      });
    }
  }
  return { tabs, id: tab.id, row };
}

// Like the main tabs, project visits against the visible list and serialize
// storage changes against the committed list. A failed write is reported by
// the shell. The next change can recover from the last committed rows.
async function changeTabs(
  owner: Promise<{ userId: string; orgId: string } | null>,
  previous: Promise<readonly Row[]>,
  change: Change,
  time: number,
  update: {
    mode: "project" | "save";
    title: string | null | undefined | Promise<string | null | undefined>;
  },
) {
  const [identity, [prior, name]] = await Promise.all([
    owner,
    Promise.allSettled([previous, update.title]),
  ]);
  if (!identity) {
    throw new DOMException("Workspace changed", "AbortError");
  }
  const base =
    prior.status === "fulfilled" ? prior.value : await readPanelTabs(identity);
  const { tabs, id, row } = applyChange(
    base,
    change,
    time,
    name.status === "fulfilled" ? name.value : undefined,
  );
  if (update.mode === "save") {
    await writePanelTab(identity, id, row, time);
  }
  return tabs;
}

const lastInteraction$ = state(0);
const persist$ = command(({ get, set }, change: Change) => {
  const key = get(authenticatedSessionKey$);
  if (!key) {
    return;
  }
  const time = Math.max(now(), get(lastInteraction$) + 1);
  set(lastInteraction$, time);
  const rows = get(savedPanelTabs$);
  const prior = get(currentSession$)?.pending ?? rows;
  const title =
    change.type === "visit" ? get(panelDirectoryTitle$)(change.tab) : undefined;
  const owner = get(currentWorkspaceIdentity$);
  const pending = changeTabs(owner, prior, change, time, {
    mode: "save",
    title: change.type === "visit" ? title || get(panelTitle$) : undefined,
  });
  // A visit can appear immediately. Close and Undo need the committed order.
  const list =
    change.type === "visit"
      ? changeTabs(owner, rows, change, time, { mode: "project", title })
      : pending;
  set(session$, { key, list, pending });
});

// Save the first tab too, even if the user leaves without switching.
export const rememberPanelTab$ = command(({ get, set }) => {
  const active = get(activePanelTab$);
  if (active && get(desktopWorkspaceMode$)) {
    set(persist$, { type: "visit", tab: active });
  }
});

export const beforePanelChange$ = command(
  ({ get, set }, next: URLSearchParams, closing: boolean) => {
    const active = get(activePanelTab$);
    if (!active) {
      return;
    }
    const leaving = panelTabId(next) !== active.id;
    const folded = get(panelCollapsed$);
    const folding = !leaving && !folded && next.get("pnl_collapsed") === "1";
    if (!leaving && !folding) {
      return;
    }
    set(
      persist$,
      closing
        ? { type: "close", id: active.id }
        : { type: "visit", tab: active },
    );
  },
);

export const activatePanelTab$ = command(({ get, set }, tab: PanelTab) => {
  if (canRestore(tab, get(currentChatThreadId$))) {
    set(panelRouter.navigate$, new URLSearchParams(tab.query));
  }
});

export const switchPanelTab$ = command(
  async ({ get, set }, direction: "prev" | "next", signal: AbortSignal) => {
    const snapshot = get(panelTabs$);
    const { active, tabs } = await snapshot;
    signal.throwIfAborted();
    // A click or another shortcut can change the list while its saved tabs load.
    if (get(panelTabs$) !== snapshot || !tabs.length) {
      return;
    }
    if (!active || get(panelCollapsed$)) {
      const index = direction === "prev" ? 0 : tabs.length - 1;
      set(activatePanelTab$, tabs[index]);
      return;
    }
    if (tabs.length > 1) {
      const step = direction === "prev" ? -1 : 1;
      const index = (tabs.indexOf(active) + step + tabs.length) % tabs.length;
      set(activatePanelTab$, tabs[index]);
    }
  },
);

const closeNotice$ = state<string | number | null>(null);

export const closePanelTab$ = command(
  async (
    { get, set },
    tab: PanelTab,
    trigger: HTMLElement,
    signal: AbortSignal,
  ) => {
    const { id } = tab;
    const session = get(authenticatedSessionKey$);
    const active = get(activePanelTab$);
    const selected = active?.id === id;
    const folded = get(panelCollapsed$);
    let neighbor: PanelTab | undefined;
    if (selected) {
      // A preceding close may still be writing to IndexedDB while the
      // menu and strip render their last resolved list.
      for (;;) {
        const snapshot = get(panelTabs$);
        const { tabs } = await snapshot;
        signal.throwIfAborted();
        if (
          session !== get(authenticatedSessionKey$) ||
          get(activePanelTab$) !== active
        ) {
          return;
        }
        if (get(panelTabs$) !== snapshot) {
          continue;
        }
        const index = tabs.findIndex((row) => {
          return row.id === id;
        });
        neighbor = tabs[index + 1] ?? tabs[index - 1];
        focusAfterTabClose(id, trigger, {
          count: tabs.length,
          neighborId: neighbor?.id,
        });
        break;
      }
      const next = new URLSearchParams(neighbor?.query);
      if (neighbor && folded) {
        next.set("pnl_collapsed", "1");
      }
      set(panelRouter.navigate$, next, "close");
    } else {
      focusAfterTabClose(id, trigger);
      set(persist$, { type: "close", id });
    }
    // Reusing an exiting toast also removes the new Undo when its animation ends.
    const previous = get(closeNotice$);
    if (previous !== null) {
      toast.dismiss(previous);
    }
    const notice = toast.success(
      i18n.t(
        ($) => {
          return $.appShell.panelTabClosed;
        },
        { title: tab.title },
      ),
      {
        ...TEXT_TOAST_ACTION,
        action: {
          label: i18n.t(($) => {
            return $.chat.toasts.undo;
          }),
          onClick: onDomEventFn(async () => {
            if (get(closeNotice$) !== notice) {
              return;
            }
            set(closeNotice$, null);
            // Never replace a newer selection or bring a tab into another workspace.
            const saved = get(savedPanelTabs$);
            const rows = await saved;
            if (
              session !== get(authenticatedSessionKey$) ||
              saved !== get(savedPanelTabs$) ||
              rows.some((row) => {
                return row.id === id;
              })
            ) {
              return;
            }
            set(persist$, { type: "undo", tab });
            if (
              selected &&
              !folded &&
              get(panelGuideAvailable$) &&
              get(activePanelTab$)?.id === neighbor?.id &&
              !get(panelCollapsed$)
            ) {
              set(activatePanelTab$, tab);
            }
          }),
        },
      },
    );
    set(closeNotice$, notice);
  },
);

export const canCloseActivePanelTab$ = computed((get) => {
  return !!get(activePanelTab$) && !get(panelCollapsed$);
});

export const closeActivePanelTab$ = command(
  async ({ get, set }, target: EventTarget | null, signal: AbortSignal) => {
    const snapshot = get(panelTabs$);
    // A failed preview must still be closable. Only the close notification
    // needs the detail name, never the tab selection.
    const [selection, detail] = await Promise.allSettled([
      snapshot,
      get(panelDetailTitle$),
    ]);
    signal.throwIfAborted();
    if (selection.status === "rejected") {
      throw selection.reason;
    }
    const { active } = selection.value;
    if (!active || snapshot !== get(panelTabs$) || get(panelCollapsed$)) {
      return;
    }
    const tab = get(panelTabName$)(
      active,
      detail.status === "fulfilled" ? detail.value : undefined,
    );
    // Only transfer focus when the shortcut came from the panel tab strip.
    const trigger =
      target instanceof HTMLElement && target.closest("[data-panel-tab-row]")
        ? target
        : document.body;
    await set(closePanelTab$, tab, trigger, signal);
  },
);

export const closeOtherPanelTabs$ = command(
  async ({ get, set }, tab: PanelTab, signal: AbortSignal) => {
    const { tabs } = await get(panelTabs$);
    signal.throwIfAborted();
    if (get(activePanelTab$)?.id !== tab.id) {
      set(activatePanelTab$, tab);
    }
    // Leaving a tab saves it, so remove the others afterwards.
    for (const { id } of tabs) {
      if (id !== tab.id) {
        set(persist$, { type: "close", id });
      }
    }
  },
);
