import {
  resetRemoteSetup$,
  setRemoteNetworkPicker$,
} from "../../remote-control-setup.ts";
import { command, computed, state } from "ccstate";
import { pathname$, searchParams$, updateSearchParams$ } from "../../route.ts";
import { onRef } from "../../utils.ts";

/**
 * Which list the connectors page is showing. Discovery, connected accounts,
 * remote connections, private network configurations, and custom connectors
 * each have their own controls. Discovery is the default for a new visit.
 */
export type ConnectorsScope =
  "discover" | "connected" | "custom" | "remote-control" | "private-network";

const CONNECTORS_SCOPE_PARAM = "scope";

export const connectorsScope$ = computed((get): ConnectorsScope => {
  const raw = get(searchParams$).get(CONNECTORS_SCOPE_PARAM);
  if (
    raw === "connected" ||
    raw === "custom" ||
    raw === "remote-control" ||
    raw === "private-network"
  ) {
    return raw;
  }
  return "discover";
});

/** Custom is a scope of its own rather than a destination inside the catalog. */
export const connectorDirectoryCustomScope$ = computed((get) => {
  return get(connectorsScope$) === "custom";
});

export const setConnectorsScope$ = command(
  ({ get, set }, value: ConnectorsScope) => {
    set(resetRemoteSetup$);
    set(setRemoteNetworkPicker$, false);
    const params = new URLSearchParams(get(searchParams$));
    if (value === "discover") {
      params.delete(CONNECTORS_SCOPE_PARAM);
    } else {
      params.set(CONNECTORS_SCOPE_PARAM, value);
    }
    if (value !== "remote-control") {
      params.delete("type");
    }
    // Every other control belongs to the scope that was just left: a category
    // means nothing among the connectors you already have, and an agent means
    // nothing in a catalog of four thousand.
    params.delete("setup");
    params.delete("remoteDevice");
    params.delete("connectionSearch");
    params.delete("remoteResource");
    params.delete("returnNetwork");
    params.delete("remoteView");
    params.delete("networkConnections");
    params.delete("keywords");
    params.delete("category");
    params.delete("connection");
    params.delete("editCustomConnector");
    set(updateSearchParams$, params);
  },
);

type DirectoryScope =
  | { readonly kind: "all" }
  | { readonly kind: "custom" }
  | { readonly kind: "category"; readonly category: string };

const createdConnectorId$ = state<string | null>(null);

export const openConnectorDirectoryScope$ = command(
  ({ get, set }, scope: DirectoryScope) => {
    const params = new URLSearchParams(get(searchParams$));
    params.delete("connection");
    params.delete("editCustomConnector");
    params.delete(CONNECTORS_SCOPE_PARAM);
    params.delete("type");
    params.delete("category");
    if (scope.kind === "custom") {
      params.set(CONNECTORS_SCOPE_PARAM, "custom");
    } else if (scope.kind === "category") {
      params.set("category", scope.category);
    }
    set(createdConnectorId$, null);
    set(updateSearchParams$, params);
  },
);

export const showCreatedDirectoryConnector$ = command(
  ({ get, set }, connectorId: string) => {
    const params = new URLSearchParams(get(searchParams$));
    params.set(CONNECTORS_SCOPE_PARAM, "custom");
    params.delete("type");
    params.delete("category");
    params.delete("keywords");
    params.delete("connection");
    params.delete("editCustomConnector");
    set(createdConnectorId$, connectorId);
    set(updateSearchParams$, params);
  },
);

export const focusCreatedDirectoryConnector$ = onRef(
  command(({ get, set }, element: HTMLDivElement, _signal: AbortSignal) => {
    if (
      get(pathname$) === "/connectors" &&
      element.dataset.customConnectorId === get(createdConnectorId$)
    ) {
      element.scrollIntoView({ block: "nearest" });
      element.focus({ preventScroll: true });
      set(createdConnectorId$, null);
    }
  }),
);
