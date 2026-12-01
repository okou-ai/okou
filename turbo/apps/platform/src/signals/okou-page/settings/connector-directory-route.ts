import {
  clearRemoteSetupParams,
  resetRemoteSetup$,
} from "../../remote-control-setup.ts";
import { clearRemoteNetworkParams } from "../../remote-network-location.ts";
import { command, computed, state } from "ccstate";
import { pathname$, searchParams$, updateSearchParams$ } from "../../route.ts";
import { onRef } from "../../utils.ts";

export type RemoteAccessScope =
  "remote-control" | "private-network" | "credentials";
export type ConnectorsScope =
  "discover" | "connected" | "custom" | RemoteAccessScope;

export function isRemoteAccessScope(
  scope: ConnectorsScope,
): scope is RemoteAccessScope {
  return (
    scope === "remote-control" ||
    scope === "private-network" ||
    scope === "credentials"
  );
}

const CONNECTORS_SCOPE_PARAM = "scope";

export const connectorsScope$ = computed((get): ConnectorsScope => {
  const params = get(searchParams$);
  const raw = params.get(CONNECTORS_SCOPE_PARAM);
  if (
    raw === "remote-control" &&
    params.get("remoteView") === "credentials" &&
    !params.has("setup") &&
    !params.has("remoteResource")
  ) {
    return "credentials";
  }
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

/** The three Remote access sections retain their existing shareable URLs. */
export function connectorsScopeSearchParams(
  current: URLSearchParams,
  scope: ConnectorsScope,
) {
  const params = new URLSearchParams(current);
  clearRemoteSetupParams(params);
  clearRemoteNetworkParams(params);
  for (const key of [
    "type",
    "setup",
    "remoteDevice",
    "connectionSearch",
    "remoteResource",
    "returnNetwork",
    "remoteView",
    "remoteCredential",
    "networkConnections",
    "keywords",
    "category",
    "connection",
    "editCustomConnector",
  ]) {
    params.delete(key);
  }
  if (scope === "discover") {
    params.delete(CONNECTORS_SCOPE_PARAM);
  } else if (scope === "credentials") {
    params.set(CONNECTORS_SCOPE_PARAM, "remote-control");
    params.set("remoteView", "credentials");
  } else {
    params.set(CONNECTORS_SCOPE_PARAM, scope);
  }
  return params;
}

export const setConnectorsScope$ = command(
  ({ get, set }, value: ConnectorsScope) => {
    const params = connectorsScopeSearchParams(get(searchParams$), value);
    set(resetRemoteSetup$);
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
