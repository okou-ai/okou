import { command, computed, state } from "ccstate";
import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type {
  ConnectorAccountConnection,
  ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { onRef, resetSignal } from "../utils.ts";
import {
  connectorAccountTargetKey,
  createConnectorAccountListSignals,
} from "./connector-accounts.ts";
import { createChatConnectorOverviewSignals } from "./chat-connector-overview.ts";
import {
  createConnectorPermissionsSignals,
  type ConnectorPermissionsTarget,
} from "./settings/connector-permissions.ts";
import { createChatConnectorAccountManagerSignals } from "./chat-connector-account-manager.ts";
import { createConnectorAccountAccessSettingsSignals } from "./settings/connector-accounts.ts";
import { pageSignal$ } from "../page-signal.ts";

export interface ChatConnectorMenuTarget {
  readonly target: ConnectorAccountTarget;
  readonly label: string;
  readonly hasPermissions: boolean;
}

function accountAccessRequests(signal: AbortSignal) {
  return {
    connection: (
      client: ApiClientFactory,
      target: ConnectorAccountTarget,
      connectionId: string,
    ) => {
      return accept(
        client(connectorAccountsContract).connection({
          params: { connectionId },
          query: target,
          fetchOptions: { signal },
        }),
        [200, 404],
        signal,
      );
    },
  };
}

function createAccountPanelSignals(
  list: ReturnType<typeof createConnectorAccountListSignals>,
) {
  const target$ = state<ChatConnectorMenuTarget | null>(null);
  const policySettings$ = computed((get) => {
    const target = get(target$);
    return target
      ? createConnectorAccountAccessSettingsSignals(target.target)
      : null;
  });
  const closeTarget$ = command(({ get, set }) => {
    const settings = get(policySettings$);
    if (settings) {
      set(settings.close$);
    }
    set(target$, null);
    set(list.clearTarget$);
  });
  // A connector removed by an overview refresh releases its account list.
  const openRowRef$ = onRef<HTMLButtonElement>(
    command(({ get, set }, _row, signal: AbortSignal) => {
      const target = get(target$);
      signal.addEventListener("abort", () => {
        if (target && get(target$) === target) {
          set(closeTarget$);
        }
      });
    }),
  );
  const anchor$ = state<{ getBoundingClientRect(): DOMRect } | undefined>(
    undefined,
  );
  const openTarget$ = command(
    (
      { get, set },
      target: ChatConnectorMenuTarget,
      rect: DOMRect | undefined,
      signal: AbortSignal,
    ) => {
      const previous = get(policySettings$);
      if (previous) {
        set(previous.close$);
      }
      // Pin the panel to its opening position while the connector list scrolls.
      set(
        anchor$,
        rect
          ? {
              getBoundingClientRect() {
                return rect;
              },
            }
          : undefined,
      );
      set(target$, target);
      const settings = get(policySettings$);
      if (settings) {
        set(settings.open$, signal);
      }
      set(list.setTarget$, target.target, signal);
    },
  );
  return {
    target$,
    anchor$,
    openTarget$,
    closeTarget$,
    openRowRef$,
    policySettings$,
    policies$: computed(async (get) => {
      const settings = get(policySettings$);
      return settings ? await get(settings.policies$) : null;
    }),
  };
}

/** One composer's Chat preferences; opening the menu owns its account reads. */
export function createChatConnectorAccessSignals(threadId?: string) {
  const requests$ = state<ReturnType<typeof accountAccessRequests> | null>(
    null,
  );
  const resetOwner$ = resetSignal();
  const permissions$ = state<ConnectorPermissionsTarget | null>(null);
  const permissionSignals$ = computed((get) => {
    const entry = get(permissions$);
    return entry
      ? createConnectorPermissionsSignals(entry, closePermissions$)
      : null;
  });
  const setPermissions$ = command(
    ({ get, set }, target: ConnectorPermissionsTarget | null) => {
      const current = get(permissionSignals$);
      if (current) {
        set(current.close$);
      }
      set(permissions$, target);
      const next = get(permissionSignals$);
      if (next) {
        set(next.open$, get(pageSignal$));
      }
    },
  );
  const closePermissions$ = command(({ set }) => {
    set(setPermissions$, null);
  });
  const list = createConnectorAccountListSignals();
  const {
    target$,
    anchor$,
    openTarget$,
    closeTarget$,
    openRowRef$,
    policySettings$,
    policies$,
  } = createAccountPanelSignals(list);
  const cache = createChatConnectorOverviewSignals(threadId);
  const active$ = computed(async (get) => {
    const target = get(target$);
    if (!target) {
      return null;
    }
    return (
      (await get(cache.entries$)).find((entry) => {
        return (
          connectorAccountTargetKey(entry.target) ===
          connectorAccountTargetKey(target.target)
        );
      }) ?? null
    );
  });
  const open$ = command(({ set }, parentSignal: AbortSignal) => {
    set(requests$, accountAccessRequests(set(resetOwner$, parentSignal)));
    set(cache.open$, parentSignal);
  });
  const close$ = command(({ set }) => {
    set(resetOwner$);
    set(requests$, null);
    set(closeTarget$);
  });
  const current$ = computed(
    async (get): Promise<ConnectorAccountConnection | null> => {
      const requests = get(requests$);
      const active = await get(active$);
      if (!requests || !active?.currentConnectionId) {
        return null;
      }
      const page = await get(list.accounts$);
      const found = page.connections.find((account) => {
        return account.id === active.currentConnectionId;
      });
      if (found) {
        return found;
      }
      const result = await requests.connection(
        get(apiClient$),
        active.target,
        active.currentConnectionId,
      );
      return result.status === 200 ? result.body : null;
    },
  );
  return {
    overview$: cache.entries$,
    accountManager: createChatConnectorAccountManagerSignals(),
    notifications$: cache.notifications$,
    active$,
    list,
    open$,
    close$,
    openTarget$,
    closeTarget$,
    reload$: cache.reload$,
    targetRevision: cache.targetRevision,
    retry$: cache.retry$,
    current$,
    openRowRef$,
    policySettings$,
    policies$,
    anchor$: computed((get) => {
      return get(anchor$);
    }),
    target$: computed((get) => {
      return get(target$);
    }),
    permissions$: computed((get) => {
      return get(permissions$);
    }),
    permissionSignals$,
    setPermissions$,
  };
}
