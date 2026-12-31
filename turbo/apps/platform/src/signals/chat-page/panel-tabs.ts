import { i18n } from "../../i18n/index.ts";
import { command, computed, state } from "ccstate";
import { currentWorkflowDetail$ } from "../workflows-page/workflows-signals.ts";
import { automationEventTarget$ } from "../workflows-page/workflow-automation-event.ts";
import { currentWorkspaceIdentity$ } from "../auth.ts";
import { artifactCatalogSidebar } from "../artifacts-page/artifact-catalog-instance.ts";
import {
  readPanelTabs,
  writePanelTab,
  type PanelTab,
} from "../external/panel-tab-store.ts";
import { sharedThreadPreview$ } from "../okou-page/workspace-directory-panel.ts";
import {
  isNodeTab,
  isPanel,
  panelPath,
  type PanelType,
} from "../panel-routes.ts";
import { computerCatalog$ } from "../remote-device-directory.ts";
import { panelRouteParams$, panelRouter } from "../route.ts";
import { currentRightThread$ } from "./chat-thread-pane-state.ts";
import {
  imageGallery$,
  imageLocation$,
  selectGalleryEntry,
} from "./image-panel.ts";
import { panelCollapsed$, panelSession$ } from "./panel-location.ts";
import { toolAttachment$, toolPanel$ } from "./tool-panel.ts";

export function panelTabId(params: URLSearchParams) {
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
  if (!get(panelSession$) || !isPanel(icon)) {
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
    const thread = get(currentRightThread$);
    return thread ? get(thread.threadMeta$)?.title : undefined;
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
  // A failed preview can still offer the other tabs and a close button.
  const [saved, name] = await Promise.allSettled([
    get(savedPanelTabs$),
    current ? get(panelTitle$) : undefined,
  ]);
  if (saved.status === "rejected") {
    throw saved.reason;
  }
  const tabs: PanelTab[] = [...saved.value];
  if (!current) {
    return { tabs, active: null };
  }
  const index = tabs.findIndex((tab) => {
    return tab.id === current.id;
  });
  const title =
    (name.status === "fulfilled" && name.value) ||
    tabs[index]?.title ||
    panelLabel(current.icon);
  const active = { ...current, title };
  // The current URL always wins over the stored snapshot, at the same position.
  tabs[index === -1 ? tabs.length : index] = active;
  return { tabs, active };
});

export const hiddenPanelCount$ = computed(async (get) => {
  const folded = get(panelCollapsed$);
  const { active, tabs } = await get(panelTabs$);
  return tabs.length - (active && !folded ? 1 : 0);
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
    const keep =
      !closing &&
      (folding || folded || get(panelRouteParams$).get("pnl_pinned") === "1");
    set(
      persist$,
      active.id,
      keep ? { ...active, title: get(panelTitle$) } : null,
    );
  },
);

export const activatePanelTab$ = command(({ set }, tab: PanelTab) => {
  set(panelRouter.navigate$, new URLSearchParams(tab.query), "restore");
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
  ({ get, set }, id: string, neighbor: PanelTab, trigger: HTMLElement) => {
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
    if (get(activePanelTab$)?.id === id) {
      set(panelRouter.navigate$, new URLSearchParams(neighbor.query), "close");
    } else {
      set(persist$, id, null);
    }
  },
);
