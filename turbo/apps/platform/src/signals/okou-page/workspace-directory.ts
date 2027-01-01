import { createDevicePresenceScope } from "../computer-presence.ts";
import { agentLauncher } from "../agent-launcher.ts";
import { customOverview$ } from "./connector-overview.ts";
import {
  localConnectorAccounts$,
  usingConnectorDirectory$,
} from "../connector-directory.ts";
import type { ConnectorDirectoryRow } from "@okouai/api-contracts/contracts/connector-sync";
import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import { connectorAccountTargetKey } from "@okouai/api-contracts/validators/connector-accounts";
import { customConnectorAccountProjectionVersion$ } from "./connector-account-projection.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { command, computed, state } from "ccstate";
import { timeout } from "signal-timers";
import { now } from "../../lib/time.ts";
import { isIntegrationManagedCustomConnector } from "@okouai/api-contracts/validators/custom-connectors";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { workspaceModeEnabled$ } from "../external/feature-switch.ts";
import { reloadCatalog$ } from "../artifacts-page/artifact-catalog-reload.ts";
import {
  createArtifactDirectory,
  catalogCategories,
} from "../artifacts-page/create-artifact-catalog-signals.ts";
import { directoryDeviceTabs$ } from "../chat-page/panel-tabs.ts";
import { expandWorkspacePanel$ } from "../chat-page/panel-coordinator.ts";
import { panelParams } from "../chat-page/panel-location.ts";
import { prepareNarrowPanelScroll$ } from "../chat-page/chat-layout.ts";
import {
  builtinConnectorsReloadVersion$,
  connectorCatalogStatusBySlug$,
  subscribeBuiltinConnectorChanges$,
  withBuiltinConnectorDefaults,
} from "../external/connectors.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import {
  panelSearchParams$,
  sidebarSection$,
  sidebarSearchParams$,
  updateSidebarSearchParams$,
  navigatePanel$,
} from "../route.ts";
import { onDomEventFn, onRef } from "../utils.ts";
import {
  hasDrawerTrigger,
  showChatSidebar$,
  sidebarDrawerOpen$,
  setSidebarDrawerOpen$,
} from "./nav.ts";
import {
  customConnectors$,
  openCustomConnectorCreateDialog$,
  setCustomConnectorCreateField$,
} from "./settings/custom-connectors.ts";
import {
  desktopWorkspaceMode$,
  type SidebarNavigationDirection,
  type SidebarSection,
} from "./workspace-sidebar-mode.ts";

// Follow the rendered filter and group order, skipping headers and row menus.
// The open panel marks its row with aria-current. Keep focus in the editor.
function stepRows(selector: string, direction: SidebarNavigationDirection) {
  const rows = Array.from(
    document.querySelectorAll<HTMLButtonElement>(selector),
  );
  const current = rows.findIndex((row) => {
    return row.getAttribute("aria-current") === "true";
  });
  const step = direction === "next" ? 1 : -1;
  const target =
    current === -1 ? rows.at(step === 1 ? 0 : -1) : rows[current + step];
  target?.scrollIntoView({ block: "nearest" });
  target?.click();
}

function selectDirectoryRow(
  section: "devices" | "artifacts",
  direction: SidebarNavigationDirection,
) {
  if (section === "devices") {
    const activeAgent = document.querySelector<HTMLButtonElement>(
      '[data-workspace-sidebar="devices"] [data-sidebar-agents] button[data-directory-item][aria-current="true"]',
    );
    const scope = activeAgent
      ? "[data-sidebar-agents]"
      : "[data-sidebar-devices]";
    stepRows(
      `[data-workspace-sidebar="devices"] ${scope} button[data-directory-item]:not(:disabled)`,
      direction,
    );
    return;
  }
  stepRows(
    `[data-workspace-sidebar="${section}"] button[data-directory-item]:not(:disabled)`,
    direction,
  );
}

export const selectAdjacentDevice$ = command(
  (_, direction: SidebarNavigationDirection) => {
    selectDirectoryRow("devices", direction);
  },
);

export const selectAdjacentArtifact$ = command(
  (_, direction: SidebarNavigationDirection) => {
    selectDirectoryRow("artifacts", direction);
  },
);

export const directoryFilters = {
  connectors: ["all", "connected", "attention", "custom"],
  devices: [
    "all",
    "mine",
    "shared",
    "online",
    "offline",
    "unpaired",
    "updates",
  ],
  artifacts: [
    "all",
    "today",
    "yesterday",
    "earlier",
    "favorites",
    "shared-thread",
  ],
} as const satisfies Record<
  Exclude<SidebarSection, "chats">,
  readonly string[]
>;

type DirectoryFilter =
  (typeof directoryFilters)[keyof typeof directoryFilters][number];

// A visible grant can expire without a directory update. Only its marker
// owns a timer, so hiding the list or replacing the grant cancels the wakeup.
const lastDeviceExpiry$ = state(0);
export const deviceAccessExpiry$ = computed((get) => {
  return get(lastDeviceExpiry$);
});

export const mountDeviceExpiry$ = onRef(
  command(({ set }, marker: HTMLElement, signal: AbortSignal) => {
    const expiresAt = Date.parse(marker.dataset.expiresAt!);
    function schedule() {
      const remaining = expiresAt - now();
      if (remaining <= 0) {
        set(lastDeviceExpiry$, expiresAt);
        return;
      }
      // 30-day grants exceed the maximum browser timeout.
      timeout(schedule, Math.min(remaining, 2_147_483_647), { signal });
    }
    schedule();
  }),
);

export const directorySearch$ = computed((get) => {
  return get(sidebarSearchParams$).get("sb_search") ?? "";
});
export const directoryFilter$ = computed((get): DirectoryFilter => {
  const section = get(sidebarSection$);
  if (section === "chats" || section === "workflows") {
    return "all";
  }
  const value = get(sidebarSearchParams$).get("sb_filter");
  return (
    directoryFilters[section].find((filter) => {
      return filter === value;
    }) ?? "all"
  );
});

export const directoryCategory$ = computed((get) => {
  const params = get(sidebarSearchParams$);
  const category = params.get("sb_category");
  if (category || get(sidebarSection$) !== "artifacts") {
    return category;
  }
  // Existing workspace links store an artifact type as their only filter.
  const filter = params.get("sb_filter");
  return (
    catalogCategories.find((item) => {
      return item === filter;
    }) ?? null
  );
});

export const directoryAscending$ = computed((get) => {
  return get(sidebarSearchParams$).get("sb_direction") === "asc";
});

export const setDirectoryOption$ = command(
  (
    { get, set },
    key: "sb_filter" | "sb_category" | "sb_direction",
    value: string | null,
  ) => {
    const params = new URLSearchParams(get(sidebarSearchParams$));
    if (key === "sb_category") {
      params.delete("sb_tab");
      const filter = get(directoryFilter$);
      if (
        filter === "custom" ||
        filter === "shared-thread" ||
        filter === "all"
      ) {
        params.delete("sb_filter");
      }
    }
    if (
      key === "sb_filter" &&
      (value === "custom" || value === "shared-thread" || value === "all")
    ) {
      params.delete("sb_tab");
      params.delete("sb_category");
    }
    if (!value || value === "all") {
      params.delete(key);
    } else {
      params.set(key, value);
    }
    set(updateSidebarSearchParams$, params);
  },
);

export const filterDirectory$ = command(({ set }, filter: DirectoryFilter) => {
  set(setDirectoryOption$, "sb_filter", filter);
});

const artifactKeyword$ = computed((get) => {
  return get(sidebarSection$) === "artifacts"
    ? get(directorySearch$).trim()
    : "";
});
export const sidebarCatalog = createArtifactDirectory(artifactKeyword$, {
  category$: directoryCategory$,
  ascending$: directoryAscending$,
  favorites$: computed((get) => {
    return get(directoryFilter$) === "favorites";
  }),
  kind$: computed((get) => {
    return get(directoryFilter$) === "shared-thread"
      ? "shared-thread"
      : get(sidebarSearchParams$).get("sb_tab");
  }),
});

export const searchDirectory$ = command(
  ({ get, set }, search: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const params = new URLSearchParams(get(sidebarSearchParams$));
    if (search) {
      params.set("sb_search", search);
    } else {
      params.delete("sb_search");
    }
    set(updateSidebarSearchParams$, params);
  },
);

// A directory link can change just sb_type on Home. Reveal the destination
// on navigation, never on a filter edit or a panel update.
export const revealHomeDirectory$ = command(
  ({ get, set }, signal: AbortSignal) => {
    if (
      get(sidebarSection$) !== "chats" &&
      get(desktopWorkspaceMode$) &&
      !get(panelSearchParams$).size
    ) {
      set(showChatSidebar$, signal);
    }
  },
);

export const deviceSidebarPresence = createDevicePresenceScope();

// The sidebar outlives page visits. Keep both catalogs current even while
// a different directory is selected.
export const setupWorkspaceSidebar$ = command(
  ({ get, set }, signal: AbortSignal) => {
    if (!get(workspaceModeEnabled$)) {
      return;
    }
    if (get(sidebarSection$) === "devices") {
      set(deviceSidebarPresence.start$, signal);
    }
    signal.addEventListener(
      "abort",
      () => {
        set(agentLauncher.closeDirectory$);
      },
      { once: true },
    );
    // Dismiss the modal and release focus if its trigger is no longer available.
    window.addEventListener(
      "resize",
      onDomEventFn(() => {
        if (get(sidebarDrawerOpen$) && !hasDrawerTrigger()) {
          set(setSidebarDrawerOpen$, false);
        }
      }),
      { signal },
    );
    set(subscribeBuiltinConnectorChanges$, signal);
    set(
      setAblyInvalidationLoop$,
      {
        scope: "member",
        topic: artifactChangedTopic,
        invalidations: [reloadCatalog$],
      },
      signal,
    );
  },
);

const legacyDirectoryOverview$ = computed(async (get) => {
  get(builtinConnectorsReloadVersion$);
  get(customConnectorAccountProjectionVersion$);
  const { body } = await accept(
    get(apiClient$)(chatConnectorAccessContract).memberOverview({ query: {} }),
    [200],
  );
  return body;
});
// Read display identities in one request. Membership and permission checks
// still use the account inventory, never the label displayed on a row.
export const directoryAccounts$ = computed(async (get) => {
  const body = get(usingConnectorDirectory$)
    ? await get(customOverview$)
    : await get(legacyDirectoryOverview$);
  return new Map(
    body.map(({ target, accounts }) => {
      return [connectorAccountTargetKey(target), accounts];
    }),
  );
});

export const builtinDirectoryAccounts$ = computed(async (get) => {
  const localAccounts = await get(localConnectorAccounts$);
  if (!localAccounts) {
    return await get(directoryAccounts$);
  }
  const groups = new Map<string, ConnectorDirectoryRow[]>();
  const rows = [...localAccounts].sort((a, b) => {
    return a.createdAt.localeCompare(b.createdAt) || a.id.localeCompare(b.id);
  });
  for (const row of rows) {
    const key = "builtin:" + row.connectorSlug;
    const group = groups.get(key) ?? [];
    group.push(row);
    groups.set(key, group);
  }
  return groups;
});

export const sidebarBuiltins$ = computed(async (get) => {
  const catalog = await get(connectorCatalogStatusBySlug$);
  return [...catalog.values()];
});

// Only inspect saved account defaults when the user asks about account health.
const checkedDefaults$ = withBuiltinConnectorDefaults(sidebarBuiltins$);
export const sidebarConnectorList$ = computed(async (get) => {
  if (get(directoryFilter$) !== "attention") {
    return get(sidebarBuiltins$);
  }
  const connectors = await get(checkedDefaults$);
  return connectors.filter((connector) => {
    return (
      connector.connectionStatus === "reconnect-required" ||
      connector.scopeMismatch
    );
  });
});

export const sidebarCustomConnectors$ = computed(async (get) => {
  const connectors = await get(customConnectors$);
  return connectors.filter((connector) => {
    return !isIntegrationManagedCustomConnector(connector);
  });
});

export type DirectoryResource =
  | { type: "node"; deviceId: string }
  | {
      type: "artifact" | "sharedThread";
      artifactId: string;
      artifactSource?: "favorite";
    };

export const openDirectoryResource$ = command(
  async ({ get, set }, resource: DirectoryResource, signal: AbortSignal) => {
    if (!get(workspaceModeEnabled$)) {
      return;
    }
    set(setSidebarDrawerOpen$, false);
    if (resource.type === "node") {
      if (
        get(desktopWorkspaceMode$) &&
        get(panelSearchParams$).get("pnl_deviceId") === resource.deviceId
      ) {
        set(expandWorkspacePanel$);
        return;
      }
      // All computers share one panel tab. Switching computers replaces it.
      if (
        get(desktopWorkspaceMode$) &&
        get(panelSearchParams$).get("pnl_type") !== "node"
      ) {
        const params = get(panelSearchParams$);
        const snapshot = get(directoryDeviceTabs$);
        const tab = (await snapshot).get(resource.deviceId);
        signal.throwIfAborted();
        if (
          snapshot !== get(directoryDeviceTabs$) ||
          params !== get(panelSearchParams$)
        ) {
          return;
        }
        if (tab) {
          set(prepareNarrowPanelScroll$);
          set(navigatePanel$, new URLSearchParams(tab.query));
          return;
        }
      }
    }
    set(prepareNarrowPanelScroll$);
    set(navigatePanel$, panelParams(resource));
  },
);

export const createSidebarConnector$ = command(({ set }, name: string) => {
  set(setSidebarDrawerOpen$, false);
  set(openCustomConnectorCreateDialog$, "workspace");
  if (name.trim()) {
    set(setCustomConnectorCreateField$, "displayName", name.trim());
  }
});

export const directoryPanel$ = computed((get) => {
  if (!get(workspaceModeEnabled$)) {
    return null;
  }
  const params = get(panelSearchParams$);
  const type = params.get("pnl_type");
  return type === "sharedThread" || type === "skill" ? type : null;
});
