import { cardCallbackIds } from "./card-callback-ids.ts";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { uuid } from "zod";
import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { isConnectorChangedPayloadFor } from "../connector-change.ts";
import { setAblyPayloadLoop$ } from "../realtime.ts";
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
import {
  connectorCatalogItemBySlug,
  withMemberAccount,
} from "../external/connectors.ts";
import {
  connectBuiltinConnectorNoAuth$,
  connectBuiltinConnectorOAuthAuthCode$,
  builtinConnectorCurrentConnectionStatus,
  getBuiltinConnectorStatusDirectConnectMethod,
  resetBuiltinManualGrantForm$,
} from "../okou-page/settings/connectors.ts";
import {
  customConnectors$,
  connectCustomConnectorAuthorization$,
  resetCustomConnectorConnectInput$,
} from "../okou-page/settings/custom-connectors.ts";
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
    readonly connector$: Computed<Promise<CustomConnectorResponse | null>>;
  };

export type ConnectorSignals =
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
  readonly recordConnection$: Command<void, [CustomConnectorResponse, boolean]>;
  readonly finishConnection$: FinishConnection;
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

export const closeChatConnectorActionConnectDialog$ = command(({ set }) => {
  set(activeChatConnectorActionState$, null);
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

  const match = url.pathname.match(
    /^\/connectors\/([^/]+)\/(authorize|connect|reconnect\/([^/]+))$/u,
  );
  if (!match) {
    return { status: "unrelated" };
  }
  const connectorSlug = match?.[1]?.toLowerCase();
  const action = match?.[2];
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

function createConnectorContinuation(
  descriptor: ConnectorActionDescriptorBase,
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
  return { continued$, finishConnection$ };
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

export const completeCustomConnectorChatAction$ = command(
  async (
    { get, set },
    active: ActiveCustomConnectorAction,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    if (get(activeChatConnectorActionState$) !== active) {
      return;
    }
    const connector = (await get(customConnectors$)).find((candidate) => {
      return candidate.slug === active.connectorSlug;
    });
    signal.throwIfAborted();
    if (!connector) {
      throw new Error("This connector is no longer available.");
    }
    const accountPage = isIntegrationManagedCustomConnector(connector)
      ? null
      : await readConnectorAccountPage(
          get(apiClient$),
          { kind: "custom", customConnectorId: connector.id },
          signal,
        );
    signal.throwIfAborted();
    if (get(activeChatConnectorActionState$) !== active) {
      return;
    }
    const connected = accountPage
      ? accountPage.defaultConnection?.connectionStatus === "connected"
      : customConnectorManagedStatusSchema.parse(connector).connected;
    set(active.recordConnection$, connector, connected);
    signal.throwIfAborted();
    if (get(activeChatConnectorActionState$) !== active) {
      return;
    }
    if (!connected) {
      throw new Error(
        "The default account still needs attention. Review its accounts in Connectors settings.",
      );
    }
    await set(active.finishConnection$, signal);
  },
);

export const completeCatalogConnectorChatAction$ = command(
  async (
    { get, set },
    active: ActiveCatalogConnectorAction,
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
    requireCompletedCatalogAccount(item);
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
  return status !== "unavailable" && status !== "reconnect-required";
}

function requireCompletedCatalogAccount(
  item: PlatformConnectorCatalogStatusItem | null,
): void {
  if (!isConnectedCatalogAccount(item)) {
    throw new Error(
      "The default account still needs attention. Review its accounts in Connectors settings.",
    );
  }
}

function createCatalogConnectorActivation(
  descriptor: CatalogConnectorActionDescriptor,
  readAccount$: ReadCatalogAccountCommand,
  finishConnection$: FinishConnection,
): CatalogConnectorSignals["activate$"] {
  return command(async ({ set }, signal: AbortSignal) => {
    const connector = await set(readAccount$, undefined, signal);
    signal.throwIfAborted();
    if (!connector) {
      return;
    }
    if (builtinConnectorCurrentConnectionStatus(connector) === "unavailable") {
      throw new Error("Connector account metadata is unavailable.");
    }
    if (isConnectedCatalogAccount(connector)) {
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

    const directConnectMethod = getBuiltinConnectorStatusDirectConnectMethod(
      connector,
      accountOptions.account.intent === "reconnect"
        ? connector.connection?.authMethod
        : undefined,
    );
    if (!directConnectMethod) {
      set(resetBuiltinManualGrantForm$, connector.slug);
      set(activeChatConnectorActionState$, {
        ...descriptor,
        catalogItem: connector,
        readAccount$,
        finishConnection$,
      });
      return;
    }

    const connectOptions = {
      connectorLabel: connector.label,
      connectorIcon: connector.icon,
      ...accountOptions,
    };
    const connectionCompleted =
      directConnectMethod.kind === "browser-auth"
        ? await set(
            connectBuiltinConnectorOAuthAuthCode$,
            {
              connectorSlug: descriptor.connectorSlug,
              method: directConnectMethod.authMethod,
              options: connectOptions,
            },
            signal,
          )
        : await set(
            connectBuiltinConnectorNoAuth$,
            {
              connectorSlug: descriptor.connectorSlug,
              authMethod: directConnectMethod.authMethod,
              options: connectOptions,
            },
            signal,
          );
    if (connectionCompleted) {
      const current = await set(readAccount$, undefined, signal);
      signal.throwIfAborted();
      requireCompletedCatalogAccount(current);
      await set(finishConnection$, signal);
    }
  });
}

interface SharedBuiltinConnectorReaders {
  readonly slugRevision: (slug: ConnectorSlug) => State<number>;
  readonly catalogItem: (
    slug: ConnectorSlug,
  ) => Computed<Promise<PlatformConnectorCatalogStatusItem | null>>;
}

function createCatalogConnectorSignals(
  descriptor: CatalogConnectorActionDescriptor,
  shared: SharedBuiltinConnectorReaders,
): CatalogConnectorSignals {
  const definition$ = connectorCatalogItemBySlug(descriptor.connectorSlug);
  const catalogItem$ = shared.catalogItem(descriptor.connectorSlug);
  const readAccount$ = command(
    async (
      { get },
      expectedAction: ActiveCatalogConnectorAction | undefined,
      signal: AbortSignal,
    ) => {
      const definition = await get(definition$);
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
  shared: SharedBuiltinConnectorReaders,
): ExactReconnectConnectorSignals {
  const catalogItem$ = connectorCatalogItemBySlug(descriptor.connectorSlug);
  const revision$ = shared.slugRevision(descriptor.connectorSlug);
  const status$ = computed(async (get) => {
    get(revision$);
    const catalogItem = await get(catalogItem$);
    if (!catalogItem) {
      return { kind: "unavailable" as const };
    }
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).connection({
        params: { connectionId: descriptor.connectionId },
        query: { kind: "builtin", connectorSlug: descriptor.connectorSlug },
      }),
      [200, 404],
    );
    if (result.status === 404) {
      return { kind: "unavailable" as const };
    }
    const account = result.body;
    if (
      account.id.toLowerCase() !== descriptor.connectionId.toLowerCase() ||
      account.target.kind !== "builtin" ||
      account.target.connectorSlug !== descriptor.connectorSlug ||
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
      connector: catalogItem,
    };
  });

  const activate$ = command(async ({ get, set }, signal: AbortSignal) => {
    set(revision$, (revision) => {
      return revision + 1;
    });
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
      status.account.authMethod,
    );
    if (directConnectMethod?.kind === "browser-auth") {
      const result = await set(
        connectBuiltinConnectorOAuthAuthCode$,
        {
          connectorSlug: descriptor.connectorSlug,
          method: directConnectMethod.authMethod,
          options: {
            account: { intent: "reconnect", connectionId: status.account.id },
            connectorLabel: status.connector.label,
            connectorIcon: status.connector.icon,
          },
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
    set(activeChatConnectorActionState$, {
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
): CustomReconnectConnectorSignals {
  const revision$ = state(0);
  const status$ = computed(async (get) => {
    get(revision$);
    const connector = (await get(customConnectors$)).find((candidate) => {
      return candidate.id.toLowerCase() === descriptor.customConnectorId;
    });
    if (!connector || isIntegrationManagedCustomConnector(connector)) {
      return { kind: "unavailable" as const };
    }
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).connection({
        params: { connectionId: descriptor.connectionId },
        query: { kind: "custom", customConnectorId: connector.id },
      }),
      [200, 404],
    );
    if (
      result.status === 404 ||
      result.body.id.toLowerCase() !== descriptor.connectionId ||
      result.body.target.kind !== "custom" ||
      result.body.target.customConnectorId.toLowerCase() !==
        descriptor.customConnectorId
    ) {
      return { kind: "unavailable" as const };
    }
    return { kind: "ready" as const, account: result.body, connector };
  });
  const { finishConnection$ } = createConnectorContinuation(descriptor);
  const activate$ = command(async ({ get, set }, signal: AbortSignal) => {
    set(revision$, (revision) => {
      return revision + 1;
    });
    const status = await get(status$);
    signal.throwIfAborted();
    if (status.kind !== "ready") {
      return;
    }
    const { account, connector } = status;
    if (connector.authMode === "oauth" || connector.authMode === "automatic") {
      const result = await set(
        connectCustomConnectorAuthorization$,
        {
          id: connector.id,
          account: { intent: "reconnect", connectionId: account.id },
        },
        signal,
      );
      if (result) {
        result.attemptSignal.throwIfAborted();
        await set(finishConnection$, result.attemptSignal);
      }
      return;
    }
    set(resetCustomConnectorConnectInput$);
    const active = { ...descriptor, connector, account, finishConnection$ };
    set(activeChatConnectorActionState$, active);
    signal.addEventListener(
      "abort",
      () => {
        if (get(activeChatConnectorActionState$) === active) {
          set(activeChatConnectorActionState$, null);
        }
      },
      { once: true },
    );
  });
  return { ...descriptor, status$, activate$ };
}

function createCustomConnectorSignals(
  descriptor: CustomConnectorActionDescriptor,
): CustomConnectorSignals {
  const verifiedDefault$ = state<{
    readonly connector: CustomConnectorResponse;
    readonly connected: boolean;
  } | null>(null);
  const recordConnection$ = command(
    ({ set }, connector: CustomConnectorResponse, connected: boolean) => {
      set(verifiedDefault$, { connector, connected });
    },
  );
  const connector$ = computed(async (get) => {
    const connectors = await get(customConnectors$);
    return (
      connectors.find((connector) => {
        return connector.slug === descriptor.connectorSlug;
      }) ?? null
    );
  });

  const connected$ = computed(async (get): Promise<boolean> => {
    const connector = await get(connector$);
    if (!connector) {
      return false;
    }
    const verified = get(verifiedDefault$);
    if (verified?.connector === connector) {
      return verified.connected;
    }
    return isIntegrationManagedCustomConnector(connector)
      ? customConnectorManagedStatusSchema.parse(connector).connected
      : false;
  });

  const { complete$, finishConnection$ } = createConnectionCompletion(
    descriptor,
    connected$,
  );

  const completeDirectAuthorization$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      const connector = await get(connector$);
      signal.throwIfAborted();
      if (!connector) {
        throw new Error("This connector is no longer available.");
      }
      const accountPage = isIntegrationManagedCustomConnector(connector)
        ? null
        : await readConnectorAccountPage(
            get(apiClient$),
            { kind: "custom", customConnectorId: connector.id },
            signal,
          );
      signal.throwIfAborted();
      const connected = accountPage
        ? accountPage.defaultConnection?.connectionStatus === "connected"
        : customConnectorManagedStatusSchema.parse(connector).connected;
      set(recordConnection$, connector, connected);
      if (!connected) {
        throw new Error(
          "The default account still needs attention. Review its accounts in Connectors settings.",
        );
      }
      await set(finishConnection$, signal);
    },
  );

  const activate$ = command(async ({ get, set }, signal: AbortSignal) => {
    const connector = await get(connector$);
    signal.throwIfAborted();
    if (!connector) {
      return;
    }
    const accountPage = isIntegrationManagedCustomConnector(connector)
      ? null
      : await readConnectorAccountPage(
          get(apiClient$),
          { kind: "custom", customConnectorId: connector.id },
          signal,
        );
    signal.throwIfAborted();
    const connected = accountPage
      ? accountPage.defaultConnection?.connectionStatus === "connected"
      : await get(connected$);
    signal.throwIfAborted();
    if (accountPage) {
      set(verifiedDefault$, { connector, connected });
    }
    if (connected) {
      await set(finishConnection$, signal);
      return;
    }

    if (connector.authMode === "oauth" || connector.authMode === "automatic") {
      const accountOptions = defaultCustomConnectorAccountOptions(connector);
      if (!accountOptions) {
        return;
      }
      const result = await set(
        connectCustomConnectorAuthorization$,
        {
          id: connector.id,
          account: accountOptions.account,
        },
        signal,
      );
      if (result) {
        result.attemptSignal.throwIfAborted();
        await set(completeDirectAuthorization$, result.attemptSignal);
      }
      return;
    }

    set(resetCustomConnectorConnectInput$);
    set(activeChatConnectorActionState$, {
      ...descriptor,
      recordConnection$,
      finishConnection$,
    });
  });

  return {
    ...descriptor,
    connector$,
    connected$,
    complete$,
    activate$,
  };
}

function createConnectorSignals(
  descriptor: ConnectorActionDescriptor,
  shared: SharedBuiltinConnectorReaders,
): ConnectorSignals {
  switch (descriptor.kind) {
    case "catalog": {
      return createCatalogConnectorSignals(descriptor, shared);
    }
    case "catalog-reconnect": {
      return createExactReconnectConnectorSignals(descriptor, shared);
    }
    case "custom-reconnect": {
      return createCustomReconnectConnectorSignals(descriptor);
    }
    case "custom": {
      return createCustomConnectorSignals(descriptor);
    }
  }
}

export function createConnectorCardSignalsRegistry(
  receipts$: CardInputReceipts,
): ConnectorCardSignalsRegistry {
  const revisionsBySlug = new Map<ConnectorSlug, State<number>>();
  const catalogItemsBySlug = new Map<
    ConnectorSlug,
    Computed<Promise<PlatformConnectorCatalogStatusItem | null>>
  >();
  const shared: SharedBuiltinConnectorReaders = {
    slugRevision(slug) {
      let revision$ = revisionsBySlug.get(slug);
      if (!revision$) {
        revision$ = state(0);
        revisionsBySlug.set(slug, revision$);
      }
      return revision$;
    },
    catalogItem(slug) {
      let catalogItem$ = catalogItemsBySlug.get(slug);
      if (!catalogItem$) {
        const definition$ = connectorCatalogItemBySlug(slug);
        const revision$ = shared.slugRevision(slug);
        catalogItem$ = computed(async (get) => {
          get(revision$);
          const definition = await get(definition$);
          if (!definition) {
            return null;
          }
          const result = await accept(
            get(apiClient$)(connectorAccountsContract).connections({
              query: {
                kind: "builtin",
                connectorSlug: slug,
                limit: 1,
                includeScopeMismatch: "true",
              },
            }),
            [200],
          );
          return withMemberAccount(definition, result.body.defaultConnection);
        });
        catalogItemsBySlug.set(slug, catalogItem$);
      }
      return catalogItem$;
    },
  };
  const receive$ = command(({ set }, payload: unknown): boolean => {
    for (const [slug, revision$] of revisionsBySlug) {
      if (isConnectorChangedPayloadFor(payload, slug)) {
        set(revision$, (revision) => {
          return revision + 1;
        });
      }
    }
    return false;
  });
  const subscribed$ = state(false);
  const registry = createCardSignalsRegistry(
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
  const subscribe$ = command(({ get, set }, signal: AbortSignal): void => {
    signal.throwIfAborted();
    if (revisionsBySlug.size === 0 || get(subscribed$)) {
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
      { topic: "connector:changed", loopCommand$: receive$ },
      signal,
    );
  });
  return { ...registry, subscribe$ };
}
