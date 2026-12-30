import { command, computed } from "ccstate";
import { isIntegrationManagedCustomConnector } from "@okouai/api-contracts/validators/custom-connectors";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { workspaceModeEnabled$ } from "../external/feature-switch.ts";
import { reloadCatalog$ } from "../artifacts-page/artifact-catalog-reload.ts";
import { activeRoute$ } from "../active-route.ts";
import {
  createArtifactDirectory,
  ARTIFACT_CATALOG_SEARCH_DEBOUNCE_MS,
} from "../artifacts-page/create-artifact-catalog-signals.ts";
import { openThreadRemote$ } from "../chat-page/panel-coordinator.ts";
import { panelParams } from "../chat-page/panel-location.ts";
import { prepareNarrowPanelScroll$ } from "../chat-page/chat-layout.ts";
import {
  connectorCatalogStatusBySlug$,
  createDebouncedCatalogKeyword,
  subscribeBuiltinConnectorChanges$,
  withBuiltinConnectorDefaults,
} from "../external/connectors.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import {
  panelSearchParams$,
  sidebarSection$,
  sidebarSearchParams$,
  replaceSidebarParams$,
  updatePanelParams$,
} from "../route.ts";
import { onDomEventFn } from "../utils.ts";
import {
  hasDrawerTrigger,
  showChatSidebar$,
  sidebarDrawerOpen$,
  setSidebarDrawerOpen$,
} from "./nav.ts";
import {
  customConnectors$,
  openCustomConnectorCreateDialog$,
} from "./settings/custom-connectors.ts";
import {
  desktopWorkspaceMode$,
  type SidebarSection,
} from "./workspace-sidebar-mode.ts";

export const directoryFilters = {
  connectors: ["all", "connected", "attention", "available", "custom"],
  devices: ["all", "online", "offline"],
  artifacts: ["all", "favorites", "today", "yesterday", "earlier"],
} as const satisfies Record<
  Exclude<SidebarSection, "chats">,
  readonly string[]
>;

type DirectoryFilter =
  (typeof directoryFilters)[keyof typeof directoryFilters][number];

export const directorySearch$ = computed((get) => {
  return get(sidebarSearchParams$).get("sb_search") ?? "";
});
export const connectorLimit$ = computed((get) => {
  const limit = Number(get(sidebarSearchParams$).get("sb_limit"));
  return Number.isSafeInteger(limit) && limit > 0 ? limit : 50;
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
  return get(sidebarSearchParams$).get("sb_category");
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
    params.delete("sb_limit");
    if (key === "sb_category") {
      params.delete("sb_tab");
      if (params.get("sb_filter") === "custom") {
        params.delete("sb_filter");
      }
    }
    if (key === "sb_filter" && value === "custom") {
      params.delete("sb_category");
    }
    if (!value || value === "all") {
      params.delete(key);
    } else {
      params.set(key, value);
    }
    set(replaceSidebarParams$, params);
  },
);

export const filterDirectory$ = command(({ set }, filter: DirectoryFilter) => {
  set(setDirectoryOption$, "sb_filter", filter);
});

export const showMoreConnectors$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(sidebarSearchParams$));
  params.set("sb_limit", String(get(connectorLimit$) + 50));
  set(replaceSidebarParams$, params);
});

const artifactSearch = createDebouncedCatalogKeyword(
  ARTIFACT_CATALOG_SEARCH_DEBOUNCE_MS,
);
const artifactKeyword$ = computed((get) => {
  return get(sidebarSection$) === "artifacts"
    ? get(directorySearch$).trim()
    : "";
});
export const sidebarCatalog = createArtifactDirectory(
  artifactSearch.debouncedFor(artifactKeyword$),
  {
    category$: directoryCategory$,
    ascending$: directoryAscending$,
    favorites$: computed((get) => {
      return get(directoryFilter$) === "favorites";
    }),
    kind$: computed((get) => {
      return get(sidebarSearchParams$).get("sb_tab");
    }),
  },
);

export const searchDirectory$ = command(
  ({ get, set }, search: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const params = new URLSearchParams(get(sidebarSearchParams$));
    params.delete("sb_limit");
    if (search) {
      params.set("sb_search", search);
    } else {
      params.delete("sb_search");
    }
    if (get(sidebarSection$) === "artifacts") {
      if (search.trim()) {
        set(artifactSearch.scheduleKeyword$, search.trim(), signal);
      } else {
        set(artifactSearch.cancel$);
      }
    }
    set(replaceSidebarParams$, params);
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

// The workspace keeps both directories fresh even while the other one is
// visible. Full directory pages already own their corresponding subscription.
export const setupWorkspaceSidebar$ = command(
  ({ get, set }, signal: AbortSignal) => {
    if (!get(workspaceModeEnabled$)) {
      return;
    }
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
    const route = get(activeRoute$);
    if (route !== "connectors") {
      set(subscribeBuiltinConnectorChanges$, signal);
    }
    if (route !== "artifacts") {
      set(
        setAblyInvalidationLoop$,
        {
          scope: "member",
          topic: artifactChangedTopic,
          invalidations: [reloadCatalog$],
        },
        signal,
      );
    }
  },
);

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

type Resource =
  | { type: "connector"; connectorSlug: string }
  | { type: "connector"; customConnectorId: string }
  | { type: "device"; deviceId: string }
  | { type: "dashboard"; connectionId: string }
  | {
      type: "artifact" | "sharedThread";
      artifactId: string;
      artifactSource?: "favorite";
    };

export const openDirectoryResource$ = command(
  ({ get, set }, resource: Resource) => {
    if (!get(workspaceModeEnabled$)) {
      return;
    }
    set(setSidebarDrawerOpen$, false);
    if (resource.type === "dashboard") {
      set(openThreadRemote$, undefined, resource);
      return;
    }
    set(prepareNarrowPanelScroll$);
    set(updatePanelParams$, panelParams(resource));
  },
);

const previewCreatedConnector$ = command(
  ({ set }, customConnectorId: string) => {
    set(openDirectoryResource$, { type: "connector", customConnectorId });
  },
);

export const createSidebarConnector$ = command(({ set }) => {
  set(setSidebarDrawerOpen$, false);
  set(openCustomConnectorCreateDialog$, previewCreatedConnector$);
});

export const directoryPanel$ = computed((get) => {
  if (!get(workspaceModeEnabled$)) {
    return null;
  }
  const params = get(panelSearchParams$);
  const type = params.get("pnl_type");
  return type === "connector" || type === "device" || type === "sharedThread"
    ? type
    : null;
});
