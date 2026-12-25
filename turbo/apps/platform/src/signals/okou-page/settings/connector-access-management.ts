import { command, computed, state } from "ccstate";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { createConnectorPermissionsSignals } from "./connector-permissions.ts";

const managedConnectorAccessSlugState$ = state<ConnectorSlug | null>(null);

export const managedConnectorAccessSlug$ = computed((get) => {
  return get(managedConnectorAccessSlugState$);
});

export const openConnectorAccessManagement$ = command(
  ({ get, set }, connectorSlug: ConnectorSlug, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(closeConnectorAccessManagement$);
    set(managedConnectorAccessSlugState$, connectorSlug);
    const next = get(managedConnectorAccessSignals$);
    if (next) {
      set(next.open$, signal);
    }
  },
);

export const closeConnectorAccessManagement$ = command(({ get, set }) => {
  const current = get(managedConnectorAccessSignals$);
  if (current) {
    set(current.close$);
  }
  set(managedConnectorAccessSlugState$, null);
});

export const managedConnectorAccessSignals$ = computed((get) => {
  const connectorSlug = get(managedConnectorAccessSlug$);
  return connectorSlug
    ? createConnectorPermissionsSignals(
        { target: { kind: "builtin", connectorSlug }, label: connectorSlug },
        closeConnectorAccessManagement$,
      )
    : null;
});
