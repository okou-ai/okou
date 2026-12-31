import {
  localAccountPolicies,
  localConnectorAccounts$,
} from "../connector-directory.ts";
import { inspectBuiltinAccounts } from "../builtin-account-setup.ts";
import { command, computed, state, type State } from "ccstate";
import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type { ConnectorAccountTarget } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorAccountTargetKey } from "@okouai/api-contracts/validators/connector-accounts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { connectorChangeTarget } from "../connector-change.ts";
import {
  connectorCatalogItemBySlug,
  withMemberAccount,
} from "../external/connectors.ts";
import { setAblyLoop$, setAblyPayloadLoop$ } from "../realtime.ts";

function targetDefaultAccount(
  target: ConnectorAccountTarget,
  reloadVersion$: State<number>,
) {
  return computed(async (get) => {
    get(reloadVersion$);
    if (target.kind === "builtin") {
      const local = await get(localConnectorAccounts$);
      if (local) {
        const rows = local.filter((row) => {
          return row.connectorSlug === target.connectorSlug;
        });
        const current = rows.find((row) => {
          return row.isDefault;
        });
        if (!current) {
          return rows.length ? undefined : null;
        }
        const checked = await inspectBuiltinAccounts(get(apiClient$), [
          current,
        ]);
        if (checked) {
          return checked.get(current.id);
        }
      }
    }
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).connections({
        query: {
          ...target,
          limit: 1,
          ...(target.kind === "builtin"
            ? { includeScopeMismatch: "true" as const }
            : {}),
        },
      }),
      [200, 404],
    );
    // A missing target or a list without a default cannot be treated as a first connection.
    if (
      result.status === 404 ||
      (!result.body.defaultConnection && result.body.connections.length > 0)
    ) {
      return undefined;
    }
    return result.body.defaultConnection;
  });
}

function createTargetSignals(
  target: ConnectorAccountTarget,
  accessReload$: State<number>,
) {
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
  const defaultAccount$ = targetDefaultAccount(target, reloadVersion$);
  const catalogItem$ = computed(async (get) => {
    const definition = definition$ && (await get(definition$));
    if (!definition) {
      return null;
    }
    const account = await get(defaultAccount$);
    return account === undefined
      ? null
      : withMemberAccount(definition, account);
  });
  const policies$ = computed(async (get) => {
    get(reloadVersion$);
    get(accessReload$);
    if (target.kind === "builtin") {
      const localAccounts = await get(localConnectorAccounts$);
      if (localAccounts) {
        return new Map(
          localAccountPolicies(localAccounts, target.connectorSlug).map(
            (policy) => {
              return [policy.connectionId, policy.enabled] as const;
            },
          ),
        );
      }
    }
    const result = await accept(
      get(apiClient$)(chatConnectorAccessContract).accountPolicies({
        query: target,
      }),
      [200, 404],
    );
    return new Map(
      result.status === 200
        ? result.body.map((policy) => {
            return [policy.connectionId.toLowerCase(), policy.enabled] as const;
          })
        : [],
    );
  });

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
    const allowed$ = computed(async (get) => {
      return (await get(policies$)).get(connectionId);
    });
    return { connection$, allowed$ };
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
    defaultAccount$,
    definition$,
    catalogItem$,
    connection,
  };
}

// Only card registration creates entries. Notifications never create readers
// for connectors that this thread has not used.
export function createThreadConnectorSignals() {
  const targets = new Map<string, ReturnType<typeof createTargetSignals>>();
  const accessReload$ = state(0);
  function target(value: ConnectorAccountTarget) {
    const key = connectorAccountTargetKey(value).toLowerCase();
    let signals = targets.get(key);
    if (!signals) {
      signals = createTargetSignals(value, accessReload$);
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
  const accessChanged$ = command(({ set }) => {
    set(accessReload$, (version) => {
      return version + 1;
    });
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
  const subscribeAccess$ = command(({ set }, signal: AbortSignal) => {
    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: "connectorAccountAccessChanged",
        loopCommand$: accessChanged$,
      },
      signal,
    );
  });
  return { target, subscribe$, subscribeAccess$ };
}

export type ThreadConnectorSignals = ReturnType<
  typeof createThreadConnectorSignals
>;
