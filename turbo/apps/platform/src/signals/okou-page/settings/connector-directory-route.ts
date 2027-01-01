import { command, computed, state } from "ccstate";
import { createDevicePresenceScope } from "../../computer-presence.ts";
import {
  pageRouter,
  pathname$,
  searchParams$,
  updateSearchParams$,
} from "../../route.ts";
import { onRef, resetSignal } from "../../utils.ts";

type RemoteAccessScope = "remote-control";
type ConnectorsScope = "discover" | "connected" | "custom" | RemoteAccessScope;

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

function connectorsScopeSearchParams(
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
    "connectorPermissions",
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

export const computersPagePresence = createDevicePresenceScope();

const pagePresenceScope$ = resetSignal();
const pagePresenceActive$ = state(false);

export const syncComputersPagePresence$ = command(
  ({ get, set }, parent: AbortSignal | undefined) => {
    if (
      !parent ||
      parent.aborted ||
      !isRemoteAccessScope(get(connectorsScope$))
    ) {
      set(pagePresenceScope$);
      set(pagePresenceActive$, false);
      return;
    }
    if (get(pagePresenceActive$)) {
      return;
    }
    const signal = set(pagePresenceScope$, parent);
    set(pagePresenceActive$, true);
    signal.addEventListener(
      "abort",
      () => {
        set(pagePresenceActive$, false);
      },
      { once: true },
    );
    set(computersPagePresence.start$, signal);
  },
);

export const setConnectorsScope$ = command(
  ({ get, set }, value: ConnectorsScope) => {
    const params = connectorsScopeSearchParams(get(searchParams$), value);
    set(updateSearchParams$, params);
    set(syncComputersPagePresence$, set(pageRouter.readSignal$));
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
    set(syncComputersPagePresence$, set(pageRouter.readSignal$));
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
    set(syncComputersPagePresence$, set(pageRouter.readSignal$));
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
