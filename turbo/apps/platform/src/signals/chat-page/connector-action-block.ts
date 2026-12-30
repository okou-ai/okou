import { i18n } from "../../i18n/index.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
import { uuid } from "zod";
import type { ThreadConnectorSignals } from "./thread-connector-signals.ts";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import { resetSignal } from "../utils.ts";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type {
  CustomConnectorSlug,
  CustomConnectorResponse,
} from "@okouai/api-contracts/contracts/custom-connectors";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import { builtinConnectorCurrentConnectionStatus } from "../okou-page/settings/connectors.ts";
import {
  customConnectors$,
  canConnectCustomDirectly,
  connectCustomConnectorDirectly$,
  resetCustomConnectorConnectInput$,
} from "../okou-page/settings/custom-connectors.ts";
import {
  recordedCardCallback$,
  runChatActionCallback$,
  type ChatActionCallback,
} from "./action-callback.ts";

interface ConnectorActionDescriptorBase extends ChatActionCallback {
  readonly originalUrl: string;
}

export interface CatalogConnectorActionDescriptor extends ConnectorActionDescriptorBase {
  readonly kind: "catalog";
  readonly connectorSlug: ConnectorSlug;
}

export interface ExactReconnectConnectorActionDescriptor extends ConnectorActionDescriptorBase {
  readonly kind: "catalog-reconnect";
  readonly connectorSlug: ConnectorSlug;
  readonly connectionId: string;
}

export interface CustomReconnectConnectorActionDescriptor extends ConnectorActionDescriptorBase {
  readonly kind: "custom-reconnect";
  readonly customConnectorId: string;
  readonly connectionId: string;
}

export interface CustomConnectorActionDescriptor extends ConnectorActionDescriptorBase {
  readonly kind: "custom";
  readonly connectorSlug: CustomConnectorSlug;
}

export type ConnectorActionDescriptor =
  | CatalogConnectorActionDescriptor
  | ExactReconnectConnectorActionDescriptor
  | CustomReconnectConnectorActionDescriptor
  | CustomConnectorActionDescriptor;

interface ConnectorSignalState {
  readonly connected$: Computed<Promise<boolean>>;
  readonly complete$: Computed<Promise<boolean>>;
  readonly activate$: Command<Promise<void>, [AbortSignal]>;
}

export type CatalogConnectorSignals = CatalogConnectorActionDescriptor &
  ConnectorSignalState & {
    readonly catalogItem$: Computed<
      Promise<PlatformConnectorCatalogStatusItem | null>
    >;
  };

export type ReconnectConnectorStatus<
  Definition = PlatformConnectorCatalogStatusItem | CustomConnectorResponse,
> =
  | { readonly kind: "unavailable" }
  | {
      readonly kind: "ready";
      readonly account: ConnectorAccountConnection;
      readonly connector: Definition;
    };

export type ExactReconnectConnectorSignals =
  ExactReconnectConnectorActionDescriptor & {
    readonly status$: Computed<
      Promise<ReconnectConnectorStatus<PlatformConnectorCatalogStatusItem>>
    >;
    readonly activate$: Command<Promise<void>, [AbortSignal]>;
  };

export type CustomReconnectConnectorSignals =
  CustomReconnectConnectorActionDescriptor & {
    readonly status$: Computed<
      Promise<ReconnectConnectorStatus<CustomConnectorResponse>>
    >;
    readonly activate$: Command<Promise<void>, [AbortSignal]>;
  };

export type CustomConnectorSignals = CustomConnectorActionDescriptor &
  ConnectorSignalState & {
    readonly status$: Computed<
      Promise<{
        readonly connector: CustomConnectorResponse;
        readonly account: ConnectorAccountConnection | null;
        readonly connected: boolean;
      } | null>
    >;
  };

export type ConnectorSignals =
  | CatalogConnectorSignals
  | ExactReconnectConnectorSignals
  | CustomReconnectConnectorSignals
  | CustomConnectorSignals;

type ActiveExactReconnectConnectorAction =
  ExactReconnectConnectorActionDescriptor & {
    readonly catalogItem: PlatformConnectorCatalogStatusItem;
    readonly account: ConnectorAccountConnection;
  };

export type ActiveCustomReconnectAction =
  CustomReconnectConnectorActionDescriptor & {
    readonly account: ConnectorAccountConnection;
    readonly connector: CustomConnectorResponse;
    readonly finishConnection$: FinishConnection;
  };

type ActiveCustomConnectorAction = CustomConnectorActionDescriptor & {
  readonly connector: CustomConnectorResponse;
  readonly account: ConnectorAccountConnection | null;
  readonly completeConnection$: Command<
    Promise<void>,
    [string, ActiveCustomConnectorAction | undefined, AbortSignal]
  >;
};

type FinishConnection = Command<Promise<void>, [AbortSignal]>;

type ReadCatalogAccountCommand = Command<
  Promise<PlatformConnectorCatalogStatusItem | null>,
  [ActiveCatalogConnectorAction | undefined, AbortSignal]
>;

type ActiveCatalogConnectorAction = CatalogConnectorActionDescriptor & {
  readonly catalogItem: PlatformConnectorCatalogStatusItem;
  readonly readAccount$: ReadCatalogAccountCommand;
  readonly finishConnection$: FinishConnection;
};

type ActiveChatConnectorAction =
  | ActiveCatalogConnectorAction
  | ActiveExactReconnectConnectorAction
  | ActiveCustomReconnectAction
  | ActiveCustomConnectorAction;

const activeChatConnectorActionState$ = state<ActiveChatConnectorAction | null>(
  null,
);

export const activeChatConnectorAction$ = computed((get) => {
  return get(activeChatConnectorActionState$);
});

const resetConnectorDialog$ = resetSignal();
const setActiveChatConnectorAction$ = command(
  (
    { set },
    action: ActiveChatConnectorAction | null,
    owner?: AbortSignal,
  ): void => {
    const dialog = set(resetConnectorDialog$);
    set(activeChatConnectorActionState$, action);
    owner?.addEventListener(
      "abort",
      () => {
        set(setActiveChatConnectorAction$, null);
      },
      { once: true, signal: dialog },
    );
  },
);

export const closeChatConnectorActionConnectDialog$ = command(({ set }) => {
  set(setActiveChatConnectorAction$, null);
});

export function customReconnectConnectorId(
  selector: string | undefined,
): string | null {
  if (!selector?.startsWith("custom:")) {
    return null;
  }
  const id = uuid().safeParse(selector.slice("custom:".length));
  return id.success ? id.data.toLowerCase() : null;
}

const runConnectorActionCallback$ = command(
  async (
    { set },
    descriptor: ConnectorActionDescriptor,
    signal: AbortSignal,
  ): Promise<void> => {
    if (!descriptor.callbackPrompt || !descriptor.threadId) {
      return;
    }
    if (await set(recordedCardCallback$, descriptor, signal)) {
      return;
    }
    await set(
      runChatActionCallback$,
      {
        threadId: descriptor.threadId,
        callbackPrompt: descriptor.callbackPrompt,
        callbackIds: descriptor.callbackIds,
      },
      signal,
    );
  },
);

export function createConnectorContinuation(
  descriptor: ConnectorActionDescriptorBase,
  currentTurn$?: Computed<boolean>,
) {
  const continued$ = state(false);
  const callbackIds = descriptor.callbackIds ?? {
    clientEventId: crypto.randomUUID(),
    chatThreadSortEventId: crypto.randomUUID(),
  };
  const finishConnection$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      if (
        get(continued$) ||
        !descriptor.threadId ||
        !descriptor.callbackPrompt
      ) {
        return;
      }
      if (await set(recordedCardCallback$, descriptor, signal)) {
        set(continued$, true);
        return;
      }
      // A newer turn can supersede a pending integration while its receipt loads.
      signal.throwIfAborted();
      if (currentTurn$ && !get(currentTurn$)) {
        return;
      }
      await set(
        runChatActionCallback$,
        {
          threadId: descriptor.threadId,
          callbackPrompt: descriptor.callbackPrompt,
          callbackIds,
        },
        signal,
      );
      signal.throwIfAborted();
      set(continued$, true);
    },
  );
  return {
    continued$: computed((get) => {
      return get(continued$);
    }),
    finishConnection$,
  };
}

export const completeExactReconnectChatAction$ = command(
  async (
    { get, set },
    active: ActiveExactReconnectConnectorAction | ActiveCustomReconnectAction,
    connectionId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    // A late connection response must not continue a dialog the user closed
    // or a previous attempt with the same link that they have since reopened.
    if (get(activeChatConnectorActionState$) !== active) {
      return;
    }
    if (connectionId !== active.account.id) {
      throw new Error("Reconnected a different connector account");
    }
    if (active.kind === "custom-reconnect") {
      await set(active.finishConnection$, signal);
    } else {
      await set(runConnectorActionCallback$, active, signal);
    }
  },
);

export const completeCatalogConnectorChatAction$ = command(
  async (
    { get, set },
    active: ActiveCatalogConnectorAction,
    connectionId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    if (get(activeChatConnectorActionState$) !== active) {
      return;
    }
    const item = await set(active.readAccount$, active, signal);
    signal.throwIfAborted();
    if (get(activeChatConnectorActionState$) !== active) {
      return;
    }
    requireCompletedCatalogAccount(item, connectionId);
    await set(active.finishConnection$, signal);
  },
);

function isConnectedCatalogAccount(
  item: PlatformConnectorCatalogStatusItem | null,
): boolean {
  if (!item?.connected) {
    return false;
  }
  const status = builtinConnectorCurrentConnectionStatus(item);
  return status === "connected";
}

function requireCompletedCatalogAccount(
  item: PlatformConnectorCatalogStatusItem | null,
  expectedId: string | undefined,
): void {
  if (item?.connection?.id !== expectedId) {
    throw new Error(
      i18n.t(($) => {
        return $.connectors.accounts.defaultChanged;
      }),
    );
  }
  if (!isConnectedCatalogAccount(item)) {
    throw new Error(
      "The default account still needs attention. Review its accounts in Connectors settings.",
    );
  }
}

/** The inline card and its standalone link verify the same account and authorization attempt. */
export function createCustomReconnectConnectorSignals(
  descriptor: CustomReconnectConnectorActionDescriptor,
  shared: ThreadConnectorSignals,
): CustomReconnectConnectorSignals {
  const targetSignals = shared.target({
    kind: "custom",
    customConnectorId: descriptor.customConnectorId,
  });
  const { connection$ } = targetSignals.connection(descriptor.connectionId);
  const status$ = computed(async (get) => {
    const connector = (await get(customConnectors$)).find((candidate) => {
      return candidate.id.toLowerCase() === descriptor.customConnectorId;
    });
    if (!connector) {
      return { kind: "unavailable" as const };
    }
    const account = await get(connection$);
    return account
      ? { kind: "ready" as const, account, connector }
      : { kind: "unavailable" as const };
  });
  const { finishConnection$ } = createConnectorContinuation(descriptor);
  const activate$ = command(async ({ get, set }, signal: AbortSignal) => {
    const status = await get(status$);
    signal.throwIfAborted();
    if (status.kind !== "ready") {
      return;
    }
    const { account, connector } = status;
    if (canConnectCustomDirectly(connector)) {
      const result = await set(
        connectCustomConnectorDirectly$,
        {
          connector,
          account: { intent: "reconnect", connectionId: account.id },
          displayAccount: account,
        },
        signal,
      );
      if (result) {
        result.attemptSignal.throwIfAborted();
        set(targetSignals.invalidate$);
        await set(finishConnection$, result.attemptSignal);
      }
      return;
    }
    set(resetCustomConnectorConnectInput$);
    set(
      setActiveChatConnectorAction$,
      { ...descriptor, connector, account, finishConnection$ },
      signal,
    );
  });
  return { ...descriptor, status$, activate$ };
}
