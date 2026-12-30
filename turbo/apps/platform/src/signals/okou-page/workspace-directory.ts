import { command, computed, state } from "ccstate";
import { isIntegrationManagedCustomConnector } from "@okouai/api-contracts/validators/custom-connectors";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { authenticatedSessionKey$ } from "../auth.ts";
import { activeRoute$ } from "../active-route.ts";
import { createArtifactCatalogSignals } from "../artifacts-page/create-artifact-catalog-signals.ts";
import { openThreadRemote$ } from "../chat-page/panel-coordinator.ts";
import { panelParams } from "../chat-page/panel-location.ts";
import { prepareNarrowPanelScroll$ } from "../chat-page/chat-layout.ts";
import {
  connectorCatalogStatusBySlug$,
  subscribeBuiltinConnectorChanges$,
  withBuiltinConnectorDefaults,
} from "../external/connectors.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import {
  panelSearchParams$,
  sidebarSection$,
  updatePanelParams$,
} from "../route.ts";
import { onRef } from "../utils.ts";
import { setSidebarDrawerOpen$ } from "./nav.ts";
import {
  customConnectors$,
  openCustomConnectorCreateDialog$,
} from "./settings/custom-connectors.ts";
import {
  workspaceSidebar$,
  type SidebarSection,
} from "./workspace-sidebar-mode.ts";

export type DirectoryFilter =
  | "all"
  | "connected"
  | "attention"
  | "available"
  | "online"
  | "offline"
  | "today"
  | "yesterday"
  | "earlier";
interface DirectoryState {
  readonly search: string;
  readonly filter: DirectoryFilter;
  readonly offset: number;
  readonly limit: number;
}
type Directories = Partial<Record<SidebarSection, DirectoryState>>;
const empty: DirectoryState = Object.freeze({
  search: "",
  filter: "all",
  offset: 0,
  limit: 50,
});
const snapshot$ = state<{ owner: string | null; entries: Directories } | null>(
  null,
);
const directories$ = computed((get): Directories => {
  const snapshot = get(snapshot$);
  return snapshot?.owner === get(authenticatedSessionKey$)
    ? snapshot.entries
    : {};
});
const directory$ = computed((get) => {
  return get(directories$)[get(sidebarSection$)] ?? empty;
});

export const directorySearch$ = computed((get) => {
  return get(directory$).search;
});
export const connectorLimit$ = computed((get) => {
  return get(directory$).limit;
});
export const directoryFilter$ = computed((get) => {
  return get(directory$).filter;
});

export const sidebarCatalog = createArtifactCatalogSignals();

export const editDirectory$ = command(
  ({ get, set }, change: Partial<DirectoryState>) => {
    const section = get(sidebarSection$);
    const current = get(directory$);
    const entries = get(directories$);
    const entry =
      change.search !== undefined || change.filter !== undefined
        ? { ...current, limit: 50, offset: 0, ...change }
        : { ...current, ...change };
    set(snapshot$, {
      owner: get(authenticatedSessionKey$),
      entries: { ...entries, [section]: entry },
    });
  },
);

export const searchDirectory$ = command(
  async ({ get, set }, search: string, signal: AbortSignal) => {
    set(editDirectory$, { search });
    if (get(sidebarSection$) === "artifacts") {
      await set(sidebarCatalog.setSearch$, search, signal);
    }
  },
);

export const restoreDirectoryScroll$ = onRef(
  command(({ get }, element: HTMLDivElement, _signal: AbortSignal) => {
    element.scrollTop = get(directory$).offset;
  }),
);

// A mounted directory owns only its subscription. Its preview and pending
// authorization are allowed to outlive this particular list.
export const mountDirectory$ = onRef(
  command(({ get, set }, _element: HTMLDivElement, signal: AbortSignal) => {
    const section = get(sidebarSection$);
    if (section === "connectors" && get(activeRoute$) !== "connectors") {
      set(subscribeBuiltinConnectorChanges$, signal);
    }
    if (section === "artifacts") {
      const search = get(directory$).search;
      // Reuse this member's loaded pages on return. A pending debounced
      // query may have been interrupted by a page navigation.
      if (get(sidebarCatalog.appliedSearch$) !== search) {
        set(sidebarCatalog.initializeQuery$, {
          favoritesEnabled: false,
          kind: null,
          category: null,
          direction: "desc",
          search,
        });
      }
      if (get(activeRoute$) !== "artifacts") {
        set(
          setAblyInvalidationLoop$,
          {
            scope: "member",
            topic: artifactChangedTopic,
            invalidations: [sidebarCatalog.reload$],
          },
          signal,
        );
      }
    }
  }),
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
    if (!get(workspaceSidebar$)) {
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
  if (!get(workspaceSidebar$)) {
    return null;
  }
  const params = get(panelSearchParams$);
  const type = params.get("pnl_type");
  return type === "connector" || type === "device" || type === "sharedThread"
    ? type
    : null;
});
