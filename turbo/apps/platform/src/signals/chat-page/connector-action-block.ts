import { i18n } from "../../i18n/index.ts";
import { cardCallbackIds } from "./card-callback-ids.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
import { uuid } from "zod";
import type { ThreadConnectorSignals } from "./thread-connector-signals.ts";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import { resetSignal } from "../utils.ts";
import { apiClient$ } from "../api-client.ts";
import {
  connectorSlugSchema,
  type ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import {
  customConnectorSlugSchema,
  isIntegrationManagedCustomConnector,
  customConnectorManagedStatusSchema,
} from "@okouai/api-contracts/validators/custom-connectors";
import type {
  CustomConnectorSlug,
  CustomConnectorResponse,
} from "@okouai/api-contracts/contracts/custom-connectors";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import { withMemberAccount } from "../external/connectors.ts";
import {
  connectBuiltinDirectly$,
  builtinConnectorCurrentConnectionStatus,
  getBuiltinConnectorStatusDirectConnectMethod,
  resetBuiltinManualGrantForm$,
} from "../okou-page/settings/connectors.ts";
import {
  customConnectors$,
  canConnectCustomDirectly,
  connectCustomConnectorDirectly$,
  resetCustomConnectorConnectInput$,
} from "../okou-page/settings/custom-connectors.ts";
import { readPendingAuthorization } from "../connectors-page/connector-authorization.ts";
import { ROUTES } from "../route-paths.ts";
import { resolvePlatformOriginForTarget } from "../api-base.ts";
import {
  defaultBuiltinConnectorAccountOptions,
  defaultCustomConnectorAccountOptions,
} from "../okou-page/settings/connector-account-dialogs.ts";
import { readConnectorAccountPage } from "../okou-page/settings/connector-accounts.ts";
import {
  chatActionCallbackFromUrl,
  recordedCardCallback$,
  type CardInputReceipts,
  withCardReceipt,
  runChatActionCallback$,
  type ChatActionCallback,
} from "./action-callback.ts";
import {
  chatActionIdMatches,
  type ChatActionContext,
  type ChatActionParseResult,
} from "./chat-action-context.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";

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

interface ConnectorConfirmationDescriptor extends ConnectorActionDescriptorBase {
  readonly kind: "oauth-confirmation";
  readonly attemptId: string;
}

export type ConnectorActionDescriptor =
  | ConnectorConfirmationDescriptor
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

export type ConnectorConfirmationSignals = ConnectorConfirmationDescriptor & {
  readonly icon$: Computed<
    Promise<ConnectorSlug | CustomConnectorResponse | null>
  >;
};

export type ConnectorSignals =
  | ConnectorConfirmationSignals
  | CatalogConnectorSignals
  | ExactReconnectConnectorSignals
  | CustomReconnectConnectorSignals
  | CustomConnectorSignals;

type ConnectorCardSignalsRegistry = CardSignalsRegistry<
  ConnectorActionDescriptor,
  ConnectorSignals
>;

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

function parseConnectorActionCallback(
  url: URL,
  context: ChatActionContext,
): ChatActionCallback | null {
  const threadId = url.searchParams.get("threadId");
  if (!threadId || !chatActionIdMatches(threadId, context.threadId)) {
    return null;
  }
  return url.searchParams.has("callbackPrompt")
    ? chatActionCallbackFromUrl(url, context)
    : { threadId: null, callbackPrompt: null };
}

export function customReconnectConnectorId(
  selector: string | undefined,
): string | null {
  if (!selector?.startsWith("custom:")) {
    return null;
  }
  const id = uuid().safeParse(selector.slice("custom:".length));
  return id.success ? id.data.toLowerCase() : null;
}

// The confirmation page owns this attempt. A default connection cannot fulfill it.
function parseConnectorConfirmation(
  url: URL,
  value: string,
  context: ChatActionContext | undefined,
): ChatActionParseResult<ConnectorConfirmationDescriptor> {
  // A document-relative href would resolve against the chat path on click.
  if (
    url.username ||
    url.password ||
    (!value.startsWith("/") && !URL.canParse(value))
  ) {
    return { status: "unrelated" };
  }
  const attempt = uuid().safeParse(url.searchParams.get("attemptId"));
  if (!context || url.hash || url.searchParams.size !== 1 || !attempt.success) {
    return { status: "invalid", originalUrl: value };
  }
  return {
    status: "valid",
    descriptor: {
      kind: "oauth-confirmation",
      attemptId: attempt.data,
      originalUrl: value,
      threadId: null,
      callbackPrompt: null,
    },
  };
}

export function parseConnectorActionUrl(
  value: string,
  context: ChatActionContext | undefined,
): ChatActionParseResult<ConnectorActionDescriptor> {
  const appOrigin = window.location.origin;
  const canonicalAppOrigin = resolvePlatformOriginForTarget("app");
  if (!URL.canParse(value, appOrigin)) {
    return { status: "unrelated" };
  }
  const url = new URL(value, appOrigin);
  if (url.origin !== appOrigin && url.origin !== canonicalAppOrigin) {
    return { status: "unrelated" };
  }

  if (url.pathname === ROUTES.connectorOAuthConfirm) {
    return parseConnectorConfirmation(url, value, context);
  }

  const match = url.pathname.match(
    /^\/connectors\/([^/]+)\/(authorize|connect|reconnect\/([^/]+))$/u,
  );
  if (!match) {
    return { status: "unrelated" };
  }
  const connectorSlug = match[1]?.toLowerCase();
  const action = match[2];
  const callback = context ? parseConnectorActionCallback(url, context) : null;
  if (!callback) {
    return { status: "invalid", originalUrl: value };
  }
  const parsedCatalogSlug = connectorSlugSchema.safeParse(connectorSlug);
  const connectionId = match[3];
  if (connectionId !== undefined) {
    const parsedConnectionId = uuid().safeParse(connectionId);
    const customConnectorId = customReconnectConnectorId(connectorSlug);
    if (parsedConnectionId.success && customConnectorId) {
      return {
        status: "valid",
        descriptor: {
          kind: "custom-reconnect",
          customConnectorId,
          connectionId: parsedConnectionId.data.toLowerCase(),
          originalUrl: value,
          ...callback,
        },
      };
    }
    if (!parsedCatalogSlug.success || !parsedConnectionId.success) {
      return { status: "invalid", originalUrl: value };
    }
    return {
      status: "valid",
      descriptor: {
        kind: "catalog-reconnect",
        connectorSlug: parsedCatalogSlug.data,
        callbackIds: callback.callbackPrompt
          ? cardCallbackIds(context, value, "connector")
          : undefined,
        connectionId: parsedConnectionId.data,
        originalUrl: value,
        ...callback,
      },
    };
  }
  if (parsedCatalogSlug.success) {
    return {
      status: "valid",
      descriptor: {
        kind: "catalog",
        connectorSlug: parsedCatalogSlug.data,
        callbackIds: callback.callbackPrompt
          ? cardCallbackIds(context, value, "connector")
          : undefined,
        originalUrl: value,
        ...callback,
      },
    };
  }

  const parsedCustomSlug = customConnectorSlugSchema.safeParse(connectorSlug);
  if (!parsedCustomSlug.success || action !== "connect") {
    return { status: "invalid", originalUrl: value };
  }
  return {
    status: "valid",
    descriptor: {
      kind: "custom",
      connectorSlug: parsedCustomSlug.data,
      originalUrl: value,
      ...callback,
    },
  };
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

function createConnectionCompletion(
  descriptor: ConnectorActionDescriptorBase,
  connected$: Computed<Promise<boolean>>,
) {
  const { continued$, finishConnection$ } =
    createConnectorContinuation(descriptor);
  const complete$ = computed(async (get) => {
    const continued = get(continued$);
    return (await get(connected$)) && (!descriptor.callbackPrompt || continued);
  });
  return { complete$, finishConnection$ };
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

function createCatalogConnectorActivation(
  descriptor: CatalogConnectorActionDescriptor,
  catalogItem$: CatalogConnectorSignals["catalogItem$"],
  readAccount$: ReadCatalogAccountCommand,
  finishConnection$: FinishConnection,
): CatalogConnectorSignals["activate$"] {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const connector = await get(catalogItem$);
    signal.throwIfAborted();
    if (!connector) {
      return;
    }
    if (builtinConnectorCurrentConnectionStatus(connector) === "unavailable") {
      throw new Error("Connector account metadata is unavailable.");
    }
    if (isConnectedCatalogAccount(connector)) {
      const current = await set(readAccount$, undefined, signal);
      signal.throwIfAborted();
      requireCompletedCatalogAccount(current, connector.connection?.id);
      await set(finishConnection$, signal);
      return;
    }

    if (await set(recordedCardCallback$, descriptor, signal)) {
      return;
    }
    const accountOptions = defaultBuiltinConnectorAccountOptions(connector);
    if (!accountOptions) {
      return;
    }

    const directConnectMethod =
      getBuiltinConnectorStatusDirectConnectMethod(connector);
    if (!directConnectMethod) {
      set(resetBuiltinManualGrantForm$, connector.slug);
      set(setActiveChatConnectorAction$, {
        ...descriptor,
        catalogItem: connector,
        readAccount$,
        finishConnection$,
      });
      return;
    }

    const connectionCompleted = await set(
      connectBuiltinDirectly$,
      connector,
      directConnectMethod,
      accountOptions,
      signal,
    );
    if (connectionCompleted) {
      const current = await set(readAccount$, undefined, signal);
      signal.throwIfAborted();
      requireCompletedCatalogAccount(current, connectionCompleted.connectionId);
      await set(finishConnection$, connectionCompleted.attemptSignal);
    }
  });
}

function createCatalogConnectorSignals(
  descriptor: CatalogConnectorActionDescriptor,
  shared: ThreadConnectorSignals,
): CatalogConnectorSignals {
  const { definition$, catalogItem$ } = shared.target({
    kind: "builtin",
    connectorSlug: descriptor.connectorSlug,
  });
  const readAccount$ = command(
    async (
      { get },
      expectedAction: ActiveCatalogConnectorAction | undefined,
      signal: AbortSignal,
    ) => {
      const definition = definition$ && (await get(definition$));
      signal.throwIfAborted();
      if (!definition) {
        return null;
      }
      const accounts = await readConnectorAccountPage(
        get(apiClient$),
        { kind: "builtin", connectorSlug: descriptor.connectorSlug },
        signal,
        { includeBuiltinScopeMismatch: true },
      );
      signal.throwIfAborted();
      if (
        expectedAction &&
        get(activeChatConnectorActionState$) !== expectedAction
      ) {
        return null;
      }
      return withMemberAccount(definition, accounts.defaultConnection);
    },
  );

  const connected$ = computed(async (get): Promise<boolean> => {
    return isConnectedCatalogAccount(await get(catalogItem$));
  });
  const { complete$, finishConnection$ } = createConnectionCompletion(
    descriptor,
    connected$,
  );
  const activate$ = createCatalogConnectorActivation(
    descriptor,
    catalogItem$,
    readAccount$,
    finishConnection$,
  );

  return {
    ...descriptor,
    catalogItem$,
    connected$,
    complete$,
    activate$,
  };
}

function createExactReconnectConnectorSignals(
  descriptor: ExactReconnectConnectorActionDescriptor,
  shared: ThreadConnectorSignals,
): ExactReconnectConnectorSignals {
  const { definition$, connection } = shared.target({
    kind: "builtin",
    connectorSlug: descriptor.connectorSlug,
  });
  const { connection$ } = connection(descriptor.connectionId);
  const status$ = computed(async (get) => {
    const catalogItem = definition$ && (await get(definition$));
    if (!catalogItem) {
      return { kind: "unavailable" as const };
    }
    const account = await get(connection$);
    if (
      !account ||
      !catalogItem.authMethods.some((method) => {
        return (
          method.id === account.authMethod && method.grantKind !== "managed"
        );
      })
    ) {
      return { kind: "unavailable" as const };
    }
    return {
      kind: "ready" as const,
      account,
      connector: withMemberAccount(catalogItem, account),
    };
  });

  const activate$ = command(async ({ get, set }, signal: AbortSignal) => {
    const status = await get(status$);
    signal.throwIfAborted();
    if (status.kind !== "ready") {
      return;
    }
    if (await set(recordedCardCallback$, descriptor, signal)) {
      return;
    }
    const directConnectMethod = getBuiltinConnectorStatusDirectConnectMethod(
      status.connector,
    );
    if (directConnectMethod) {
      const result = await set(
        connectBuiltinDirectly$,
        status.connector,
        directConnectMethod,
        {
          account: { intent: "reconnect", connectionId: status.account.id },
        },
        signal,
      );
      if (result) {
        const { attemptSignal } = result;
        attemptSignal.throwIfAborted();
        await set(runConnectorActionCallback$, descriptor, attemptSignal);
        signal.throwIfAborted();
        attemptSignal.throwIfAborted();
      }
      return;
    }
    set(resetBuiltinManualGrantForm$, descriptor.connectorSlug);
    set(setActiveChatConnectorAction$, {
      ...descriptor,
      catalogItem: status.connector,
      account: status.account,
    });
  });

  return {
    ...descriptor,
    status$,
    activate$,
  };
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

function createCustomConnectorSignals(
  descriptor: CustomConnectorActionDescriptor,
  shared: ThreadConnectorSignals,
): CustomConnectorSignals {
  const status$ = computed(async (get) => {
    const connector = (await get(customConnectors$)).find((candidate) => {
      return candidate.slug === descriptor.connectorSlug;
    });
    if (!connector) {
      return null;
    }
    if (isIntegrationManagedCustomConnector(connector)) {
      const { connected, connectedAccountId } =
        customConnectorManagedStatusSchema.parse(connector);
      return {
        connector,
        account: null,
        connected,
        connectionId: connectedAccountId,
      };
    }
    const target = shared.target({
      kind: "custom",
      customConnectorId: connector.id,
    });
    const account = await get(target.defaultAccount$);
    return account === undefined
      ? null
      : {
          connector,
          account,
          connectionId: account?.id,
          connected: account?.connectionStatus === "connected",
        };
  });
  const connected$ = computed(async (get) => {
    return (await get(status$))?.connected ?? false;
  });
  const { complete$, finishConnection$ } = createConnectionCompletion(
    descriptor,
    connected$,
  );
  const completeConnection$ = command(
    async (
      { get, set },
      connectionId: string,
      active: ActiveCustomConnectorAction | undefined,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      const status = await get(status$);
      signal.throwIfAborted();
      if (
        !status ||
        (active && get(activeChatConnectorActionState$) !== active)
      ) {
        return;
      }
      const { connector } = status;
      if (!isIntegrationManagedCustomConnector(connector)) {
        set(
          shared.target({ kind: "custom", customConnectorId: connector.id })
            .invalidate$,
        );
      }
      const current = await get(status$);
      signal.throwIfAborted();
      if (active && get(activeChatConnectorActionState$) !== active) {
        return;
      }
      if (!current?.connected || current.connectionId !== connectionId) {
        throw new Error(
          i18n.t(($) => {
            return $.connectors.accounts.defaultChanged;
          }),
        );
      }
      await set(finishConnection$, signal);
    },
  );
  const activate$ = command(async ({ get, set }, signal: AbortSignal) => {
    const status = await get(status$);
    signal.throwIfAborted();
    if (!status) {
      return;
    }
    const { connector, account, connected } = status;
    if (connected) {
      const id = status.connectionId;
      if (id) {
        await set(completeConnection$, id, undefined, signal);
      }
      return;
    }
    if (canConnectCustomDirectly(connector)) {
      const options = defaultCustomConnectorAccountOptions(connector, account);
      if (!options) {
        return;
      }
      const result = await set(
        connectCustomConnectorDirectly$,
        {
          connector,
          account: options.account,
          displayAccount: account ?? undefined,
        },
        signal,
      );
      if (result) {
        await set(
          completeConnection$,
          result.connectionId,
          undefined,
          result.attemptSignal,
        );
      }
      return;
    }
    set(resetCustomConnectorConnectInput$);
    set(
      setActiveChatConnectorAction$,
      { ...descriptor, connector, account, completeConnection$ },
      signal,
    );
  });
  return { ...descriptor, status$, connected$, complete$, activate$ };
}

function createConnectorSignals(
  descriptor: ConnectorActionDescriptor,
  shared: ThreadConnectorSignals,
): ConnectorSignals {
  switch (descriptor.kind) {
    case "oauth-confirmation": {
      const icon$ = computed(async (get) => {
        const pending = await readPendingAuthorization(
          get(apiClient$),
          descriptor.attemptId,
        );
        const target = pending?.target;
        if (!target) {
          return null;
        }
        if (target.kind === "builtin") {
          return target.connectorSlug;
        }
        const custom = await get(customConnectors$);
        return (
          custom.find((connector) => {
            return connector.id === target.customConnectorId;
          }) ?? null
        );
      });
      return { ...descriptor, icon$ };
    }
    case "catalog": {
      return createCatalogConnectorSignals(descriptor, shared);
    }
    case "catalog-reconnect": {
      return createExactReconnectConnectorSignals(descriptor, shared);
    }
    case "custom-reconnect": {
      return createCustomReconnectConnectorSignals(descriptor, shared);
    }
    case "custom": {
      return createCustomConnectorSignals(descriptor, shared);
    }
  }
}

export function createConnectorCardSignalsRegistry(
  shared: ThreadConnectorSignals,
  receipts$: CardInputReceipts,
): ConnectorCardSignalsRegistry {
  return createCardSignalsRegistry(
    (descriptor: ConnectorActionDescriptor) => {
      return descriptor.callbackIds?.clientEventId ?? descriptor.originalUrl;
    },
    (descriptor) => {
      return createConnectorSignals(
        withCardReceipt(descriptor, receipts$),
        shared,
      );
    },
  );
}
