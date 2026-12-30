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
  connectors: ["all", "connected", "attention", "available"],
  devices: ["all", "online", "offline"],
  artifacts: ["all", "today", "yesterday", "earlier"],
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
  if (section === "chats") {
    return "all";
  }
  const value = get(sidebarSearchParams$).get("sb_filter");
  return (
    directoryFilters[section].find((filter) => {
      return filter === value;
    }) ?? "all"
  );
});

export const filterDirectory$ = command(
  ({ get, set }, filter: DirectoryFilter) => {
    const params = new URLSearchParams(get(sidebarSearchParams$));
    params.delete("sb_limit");
    if (filter === "all") {
      params.delete("sb_filter");
    } else {
      params.set("sb_filter", filter);
    }
    set(replaceSidebarParams$, params);
  },
);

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

const sidebarBuiltins$ = computed(async (get) => {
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
  | { type: "artifact" | "sharedThread"; artifactId: string };

export const openDirectoryResource$ = command(
  ({ get, set }, resource: Resource) => {
    if (!get(desktopWorkspaceMode$)) {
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
  if (!get(desktopWorkspaceMode$)) {
    return null;
  }
  const params = get(panelSearchParams$);
  const type = params.get("pnl_type");
  return type === "connector" || type === "device" || type === "sharedThread"
    ? type
    : null;
});
