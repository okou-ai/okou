import { command, computed, state } from "ccstate";
import { pathname$, searchParams$, updateSearchParams$ } from "../../route.ts";
import { onRef } from "../../utils.ts";

export type RemoteAccessScope = "remote-control";
export type ConnectorsScope =
  "discover" | "connected" | "custom" | RemoteAccessScope;

export function isRemoteAccessScope(
  scope: ConnectorsScope,
): scope is RemoteAccessScope {
  return scope === "remote-control";
}

const CONNECTORS_SCOPE_PARAM = "scope";

export const connectorsScope$ = computed((get): ConnectorsScope => {
  if (get(pathname$) === "/computers") {
    return "remote-control";
  }
  const params = get(searchParams$);
  const raw = params.get(CONNECTORS_SCOPE_PARAM);
  if (raw === "connected" || raw === "custom" || raw === "remote-control") {
    return raw;
  }
  return "discover";
});

/** Custom is a scope of its own rather than a destination inside the catalog. */
export const connectorDirectoryCustomScope$ = computed((get) => {
  return get(connectorsScope$) === "custom";
});

export function connectorsScopeSearchParams(
  current: URLSearchParams,
  scope: ConnectorsScope,
) {
  const params = new URLSearchParams(current);
  for (const key of [
    "type",
    "setup",
    "terminal",
    "desktop",
    "sidebar",
    "session",
    "remoteDevice",
    "connectionSearch",
    "remoteResource",
    "keywords",
    "category",
    "connection",
    "editCustomConnector",
  ]) {
    params.delete(key);
  }
  if (scope === "discover") {
    params.delete(CONNECTORS_SCOPE_PARAM);
  } else {
    params.set(CONNECTORS_SCOPE_PARAM, scope);
  }
  return params;
}

export const setConnectorsScope$ = command(
  ({ get, set }, value: ConnectorsScope) => {
    const params = connectorsScopeSearchParams(get(searchParams$), value);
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

// Translated labels and account counts can still overflow a compact toolbar.
export const revealRemoteScope$ = onRef(
  command((_context, element: HTMLElement, _signal: AbortSignal) => {
    element.scrollIntoView({ block: "nearest", inline: "nearest" });
  }),
);
