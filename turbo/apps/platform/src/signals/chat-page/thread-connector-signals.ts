import { command, computed, state } from "ccstate";
import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type { ConnectorAccountTarget } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorAccountTargetKey } from "@okouai/api-contracts/validators/connector-accounts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { connectorChangeTarget } from "../connector-change.ts";
import { connectorCatalogItemBySlug } from "../external/connectors.ts";
import { setAblyPayloadLoop$ } from "../realtime.ts";

function createTargetSignals(target: ConnectorAccountTarget) {
  const reloadVersion$ = state(0);
  const invalidate$ = command(({ set }) => {
    set(reloadVersion$, (version) => {
      return version + 1;
    });
  });
  const definition$ =
    target.kind === "builtin"
      ? connectorCatalogItemBySlug(target.connectorSlug, reloadVersion$)
      : undefined;

  function createConnectionSignals(connectionId: string) {
    const connection$ = computed(async (get) => {
      get(reloadVersion$);
      const result = await accept(
        get(apiClient$)(connectorAccountsContract).connection({
          params: { connectionId },
          query: target,
        }),
        [200, 404],
      );
      if (
        result.status === 404 ||
        result.body.id.toLowerCase() !== connectionId ||
        connectorAccountTargetKey(result.body.target).toLowerCase() !==
          connectorAccountTargetKey(target).toLowerCase()
      ) {
        return null;
      }
      return result.body;
    });
    return { connection$ };
  }

  const connections = new Map<
    string,
    ReturnType<typeof createConnectionSignals>
  >();
  function connection(id: string) {
    const key = id.toLowerCase();
    let signals = connections.get(key);
    if (!signals) {
      signals = createConnectionSignals(key);
      connections.set(key, signals);
    }
    return signals;
  }
  return {
    reload$: computed((get) => {
      return get(reloadVersion$);
    }),
    invalidate$,
    definition$,
    connection,
  };
}

// Only card registration creates entries. Notifications never create readers
// for connectors that this thread has not used.
export function createThreadConnectorSignals() {
  const targets = new Map<string, ReturnType<typeof createTargetSignals>>();
  function target(value: ConnectorAccountTarget) {
    const key = connectorAccountTargetKey(value).toLowerCase();
    let signals = targets.get(key);
    if (!signals) {
      signals = createTargetSignals(value);
      targets.set(key, signals);
    }
    return signals;
  }
  const changed$ = command(({ set }, payload: unknown) => {
    const value = connectorChangeTarget(payload);
    const signals =
      value && targets.get(connectorAccountTargetKey(value).toLowerCase());
    if (signals) {
      set(signals.invalidate$);
    }
    return false;
  });
  const subscribed$ = state(false);
  const subscribe$ = command(({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (targets.size === 0 || get(subscribed$)) {
      return;
    }
    set(subscribed$, true);
    signal.addEventListener(
      "abort",
      () => {
        set(subscribed$, false);
      },
      { once: true },
    );
    set(
      setAblyPayloadLoop$,
      { scope: "member", topic: "connector:changed", loopCommand$: changed$ },
      signal,
    );
  });
  return { target, subscribe$ };
}

export type ThreadConnectorSignals = ReturnType<
  typeof createThreadConnectorSignals
>;
