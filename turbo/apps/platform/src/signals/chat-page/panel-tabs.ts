import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { desktopWorkspaceMode$ } from "../okou-page/workspace-sidebar-mode.ts";
import { i18n } from "../../i18n/index.ts";
import { command, computed, state } from "ccstate";
import { TEXT_TOAST_ACTION, toast } from "@okouai/ui/components/ui/sonner";
import { onDomEventFn } from "../utils.ts";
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
import {
  isNodeTab,
  isPanel,
  panelPath,
  type PanelType,
} from "../panel-routes.ts";
import { computerCatalog$ } from "../remote-device-directory.ts";
import { panelRouteParams$, panelRouter } from "../route.ts";
import { chatThreadMetaMap$ } from "./chat-thread-event-sourcing.ts";
import { currentRightThread$ } from "./chat-thread-pane-state.ts";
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
  if (isNodeTab(type)) {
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
  const params = get(panelRouteParams$);
  const icon = params.get("pnl_type");
  if (!get(panelSession$) || !isPanel(icon) || icon === "start") {
    return null;
  }
  const query = new URLSearchParams(params);
  query.delete("pnl_fullscreen");
  query.delete("pnl_collapsed");
  return { id: panelTabId(params), icon, query: query.toString() };
});

// The tab strip can still be showing the last saved rows when the user
// switches back. Base UI ignores clicks on the tab marked as selected.
export const activePanelTabId$ = computed((get) => {
  return get(activePanelTab$)?.id;
});

function panelLabel(type: PanelType) {
  return i18n.t(($) => {
    if (isNodeTab(type)) {
      return $.remoteDevices.usage.computer;
    }
    switch (type) {
      case "skill": {
        return $.workflows.common.workflow;
      }
      case "start": {
        return $.appShell.panelStart.sidebarTitle;
      }
      case "device": {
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

const chatPanelTitle$ = computed((get) => {
  const id = get(panelRouter.searchParams$).get("pnl_threadId");
  if (!id) {
    return undefined;
  }
  const thread = get(currentRightThread$);
  // The sidebar already knows the title before the chat pane mounts.
  return thread?.threadId === id
    ? get(thread.threadMeta$)?.title
    : get(chatThreadMetaMap$).get(id)?.title;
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
  if (type === "chat") {
    return get(chatPanelTitle$);
  }
  if (type === "device" || isNodeTab(type)) {
    const id = params.get("pnl_connectionId");
    return (await get(computerCatalog$)).find((device) => {
      return (
        device.id === params.get("pnl_deviceId") ||
        device.connections.some((connection) => {
          return connection.id === id;
        })
      );
    })?.displayName;
  }
  return undefined;
});

const pending$ = state<Promise<void> | undefined>(undefined);
export const panelTabWrite$ = computed((get) => {
  return get(pending$);
});
const savedPanelTabs$ = computed(async (get) => {
  const pending = get(pending$);
  const owner = await get(currentWorkspaceIdentity$);
  await pending;
  return owner ? await readPanelTabs(owner) : [];
});

// Publish the active resource and the corresponding saved rows together.
// Mixing a restored URL with the previous rows can remove a focused tab
// while IndexedDB is still saving the one we just left.
export const panelTabs$ = computed(async (get) => {
  const current = get(activePanelTab$);
  const main = get(currentChatThreadId$);
  // A failed preview can still offer the other tabs and a close button.
  const [saved, name] = await Promise.allSettled([
    get(savedPanelTabs$),
    current ? get(panelTitle$) : undefined,
  ]);
  if (saved.status === "rejected") {
    throw saved.reason;
  }
  const stored = saved.value.filter((tab) => {
    // The guide is an empty state. A chat already in the main pane cannot
    // also own a second composer in this pane.
    return (
      tab.icon !== "start" &&
      !(
        main &&
        tab.icon === "chat" &&
        new URLSearchParams(tab.query).get("pnl_threadId") === main
      )
    );
  });
  // Only saved rows have activity timestamps. The live URL always comes first.
  const recent: PanelTab[] = stored
    .filter((tab) => {
      return tab.id !== current?.id;
    })
    .sort((a, b) => {
      return (b.lastActive ?? b.opened) - (a.lastActive ?? a.opened);
    });
  const tabs: PanelTab[] = stored;
  if (!current) {
    return { tabs, recent, active: null };
  }
  const index = tabs.findIndex((tab) => {
    return tab.id === current.id;
  });
  const title =
    (name.status === "fulfilled" && name.value) ||
    tabs[index]?.title ||
    panelLabel(current.icon);
  const active = { ...current, title, opened: tabs[index]?.opened };
  // The current URL always wins over the stored snapshot, at the same position.
  tabs[index === -1 ? tabs.length : index] = active;
  recent.unshift(active);
  return { tabs, recent, active };
});

// Keep the rail stable. Only the all-tabs picker follows recency.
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
      const id = new URLSearchParams(tab.query).get("pnl_connectionId");
      if (id && isNodeTab(tab.icon)) {
        devices.set(id, tab);
      }
    }
  }
  return devices;
});

// Order writes across rapid switches even if a departing title is still loading.
async function saveTab(
  owner: Promise<{ userId: string; orgId: string } | null>,
  pending: Promise<void> | undefined,
  id: string,
  tab: Snapshot | null,
) {
  const [identity, [title]] = await Promise.all([
    owner,
    Promise.allSettled([tab?.title, pending]),
  ]);
  if (!identity) {
    return;
  }
  const name = title.status === "fulfilled" && title.value;
  await writePanelTab(
    identity,
    id,
    tab ? { ...tab, title: name || panelLabel(tab.icon) } : null,
  );
}

type Snapshot = Omit<PanelTab, "title"> & {
  title: Promise<string | null | undefined>;
};

const persist$ = command(({ get, set }, id: string, tab: Snapshot | null) => {
  const write = saveTab(get(currentWorkspaceIdentity$), get(pending$), id, tab);
  set(pending$, write);
});

// Save the first tab too, even if the user leaves without switching.
export const rememberPanelTab$ = command(({ get, set }) => {
  const active = get(activePanelTab$);
  if (active && get(desktopWorkspaceMode$)) {
    set(persist$, active.id, { ...active, title: get(panelTitle$) });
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
      active.id,
      closing ? null : { ...active, title: get(panelTitle$) },
    );
  },
);

export const activatePanelTab$ = command(({ set }, tab: PanelTab) => {
  set(panelRouter.navigate$, new URLSearchParams(tab.query));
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

export const closePanelTab$ = command(
  (
    { get, set },
    tab: PanelTab,
    neighbor: PanelTab | undefined,
    trigger: HTMLElement,
  ) => {
    const { id } = tab;
    const session = get(authenticatedSessionKey$);
    const selected = get(activePanelTab$)?.id === id;
    const folded = get(panelCollapsed$);
    // When the last pair becomes a single view the entire strip disappears.
    // Move keyboard focus before React removes its owner.
    const list = trigger.closest('[role="tablist"]');
    if (list && trigger.matches(":focus-visible")) {
      const tabs = Array.from(
        list.querySelectorAll<HTMLElement>('[role="tab"]'),
      );
      const index = tabs.findIndex((item) => {
        return item.dataset.tabId === id;
      });
      const target =
        tabs.length > 2
          ? (tabs[index + 1] ?? tabs[index - 1])
          : list.closest<HTMLElement>('[data-sidebar-layout-owner="panel"]');
      target?.focus({ preventScroll: true });
    }
    if (selected) {
      const next = new URLSearchParams(neighbor?.query);
      if (neighbor && folded) {
        next.set("pnl_collapsed", "1");
      }
      set(panelRouter.navigate$, next, "close");
    } else {
      set(persist$, id, null);
    }
    toast.success(
      i18n.t(
        ($) => {
          return $.appShell.panelTabClosed;
        },
        { title: tab.title },
      ),
      {
        ...TEXT_TOAST_ACTION,
        id: "panel-tab-closed",
        action: {
          label: i18n.t(($) => {
            return $.chat.toasts.undo;
          }),
          onClick: onDomEventFn(async () => {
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
            set(persist$, id, { ...tab, title: Promise.resolve(tab.title) });
            const inChat =
              tab.icon === "chat" &&
              new URLSearchParams(tab.query).get("pnl_threadId") ===
                get(currentChatThreadId$);
            if (
              selected &&
              !folded &&
              !inChat &&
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
  },
);
