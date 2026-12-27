import { command, computed, state } from "ccstate";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";

const target$ = state<{ kind: "builtin"; connectorSlug: ConnectorSlug } | null>(
  null,
);

export const managedConnectorAccessTarget$ = computed((get) => {
  return get(target$);
});

export const managedConnectorAccessSlug$ = computed((get) => {
  return get(target$)?.connectorSlug ?? null;
});

export const openConnectorAccessManagement$ = command(
  ({ set }, connectorSlug: ConnectorSlug, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(target$, { kind: "builtin", connectorSlug });
  },
);

export const closeConnectorAccessManagement$ = command(({ set }) => {
  set(target$, null);
});
