import { command, computed, state } from "ccstate";
import type { ConnectorAccountTarget } from "@okouai/api-contracts/contracts/connector-accounts";
import { onRef } from "../utils.ts";
import { createConnectorAccountListSignals } from "./connector-accounts.ts";
import { createChatConnectorOverviewSignals } from "./chat-connector-overview.ts";
import {
  createConnectorPermissionsSignals,
  type ConnectorPermissionsTarget,
} from "./settings/connector-permissions.ts";
import { createChatConnectorAccountManagerSignals } from "./chat-connector-account-manager.ts";
import { createConnectorAccountAccessSettingsSignals } from "./settings/connector-accounts.ts";
import { pageSignal$ } from "../page-signal.ts";

interface ChatPermissionsTarget extends ConnectorPermissionsTarget {
  readonly trigger?: HTMLElement;
}

export interface ChatConnectorMenuTarget {
  readonly target: ConnectorAccountTarget;
  readonly label: string;
  readonly hasPermissions: boolean;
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

function createConnectionsPanel(
  cache: ReturnType<typeof createChatConnectorOverviewSignals>,
  closeTarget$: ReturnType<typeof createAccountPanelSignals>["closeTarget$"],
) {
  const search$ = state("");
  const deviceId$ = state<string | null>(null);
  const showAll$ = state(false);
  const searchConnections$ = command(({ set }, value: string) => {
    set(closeTarget$);
    set(deviceId$, null);
    set(showAll$, false);
    set(search$, value);
  });
  return {
    search$: computed((get) => {
      return get(search$);
    }),
    deviceId$: computed((get) => {
      return get(deviceId$);
    }),
    searchConnections$,
    showAll$: computed((get) => {
      return get(showAll$);
    }),
    expandDevices$: command(({ set }) => {
      set(showAll$, true);
    }),
    toggleDevice$: command(({ get, set }, id: string) => {
      set(deviceId$, get(deviceId$) === id ? null : id);
    }),
    mount$: onRef(
      command(({ set }, _element: HTMLElement, signal: AbortSignal) => {
        set(cache.open$, signal);
        signal.addEventListener("abort", () => {
          set(searchConnections$, "");
        });
      }),
    ),
  };
}

/** Opening the composer's connector menu owns its member account reads. */
export function createChatConnectorAccessSignals() {
  const permissions$ = state<ChatPermissionsTarget | null>(null);
  const permissionSignals$ = computed((get) => {
    const entry = get(permissions$);
    return entry
      ? createConnectorPermissionsSignals(entry, closePermissions$)
      : null;
  });
  const setPermissions$ = command(
    ({ get, set }, target: ChatPermissionsTarget | null) => {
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
  const cache = createChatConnectorOverviewSignals();
  const open$ = command(({ set }, parentSignal: AbortSignal) => {
    set(cache.open$, parentSignal);
  });
  const close$ = command(({ set }) => {
    set(closeTarget$);
  });
  return {
    panel: createConnectionsPanel(cache, closeTarget$),
    overview$: cache.entries$,
    accountManager: createChatConnectorAccountManagerSignals(),
    notifications$: cache.notifications$,
    list,
    open$,
    close$,
    openTarget$,
    closeTarget$,
    reload$: cache.reload$,
    targetRevision: cache.targetRevision,
    retry$: cache.retry$,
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
