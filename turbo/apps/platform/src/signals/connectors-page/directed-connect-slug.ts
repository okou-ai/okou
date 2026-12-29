import { i18n } from "../../i18n/index.ts";
import { createThreadConnectorSignals } from "../chat-page/thread-connector-signals.ts";
import { command, computed, state } from "ccstate";
import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  connectorSlugSchema,
  type ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import {
  customConnectorSlugSchema,
  isIntegrationManagedCustomConnector,
  customConnectorManagedStatusSchema,
} from "@okouai/api-contracts/validators/custom-connectors";
import type { CustomConnectorSlug } from "@okouai/api-contracts/contracts/custom-connectors";
import { uuid } from "zod";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { pathParams$, pathname$, searchParams$ } from "../route.ts";
import {
  createCustomReconnectConnectorSignals,
  customReconnectConnectorId,
} from "../chat-page/connector-action-block.ts";
import {
  resetBuiltinManualGrantForm$,
  connectBuiltinDirectly$,
  getBuiltinConnectorStatusDirectConnectMethod,
} from "../okou-page/settings/connectors.ts";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import {
  defaultBuiltinConnectorAccountOptions,
  type ConnectorAccountMutationOptions,
} from "../okou-page/settings/connector-account-dialogs.ts";
import { completeDirectedConnectorAction$ } from "./directed-connector-callback.ts";
import { routeChatActionCallback$ } from "../chat-page/action-callback.ts";
import {
  connectorCatalogItemForSlug,
  withMemberAccount,
  builtinConnectorsReloadVersion$,
} from "../external/connectors.ts";
import {
  customConnectors$,
  resetCustomConnectorConnectInput$,
} from "../okou-page/settings/custom-connectors.ts";
import { createConnectorAccountListSignals } from "../okou-page/connector-accounts.ts";
import { readConnectorAccountPage } from "../okou-page/settings/connector-accounts.ts";

const directedConnectAccounts = createConnectorAccountListSignals({
  includeBuiltinScopeMismatch: true,
  refreshVersion$: builtinConnectorsReloadVersion$,
});
const directedConnectAccounts$ = directedConnectAccounts.accounts$;
export const reloadDirectedConnectAccounts$ = directedConnectAccounts.reload$;

/** The standalone connect route owns only the account target it displays. */
export const initializeDirectedConnectAccounts$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(directedConnectAccounts.clearTarget$);
    signal.addEventListener("abort", () => {
      set(directedConnectAccounts.clearTarget$);
    });
    if (get(directedConnectAccountTarget$).kind !== "default") {
      const custom = get(directedCustomReconnect$);
      if (custom) {
        set(custom.subscribe$, signal);
      }
      return;
    }
    const builtinSlug = get(directedConnectSlug$);
    if (builtinSlug) {
      set(
        directedConnectAccounts.setTarget$,
        { kind: "builtin", connectorSlug: builtinSlug },
        signal,
      );
      return;
    }
    const customSlug = get(directedConnectCustomSlug$);
    if (!customSlug) {
      return;
    }
    const connectors = await get(customConnectors$);
    signal.throwIfAborted();
    const connector = connectors.find((candidate) => {
      return candidate.slug === customSlug;
    });
    if (connector && !isIntegrationManagedCustomConnector(connector)) {
      set(
        directedConnectAccounts.setTarget$,
        { kind: "custom", customConnectorId: connector.id },
        signal,
      );
    }
  },
);

function parseDirectedSlug<T>(
  params: Partial<Record<string, string | string[]>> | null | undefined,
  schema: {
    safeParse: (
      value: unknown,
    ) => { success: true; data: T } | { success: false };
  },
): T | null {
  const connectorSlug = params?.connectorSlug;
  const parsed = schema.safeParse(
    typeof connectorSlug === "string" ? connectorSlug.toLowerCase() : null,
  );
  return parsed.success ? parsed.data : null;
}

/**
 * Connector slug extracted from `/connectors/:connectorSlug/connect` route params.
 */
export const directedConnectSlug$ = computed((get): ConnectorSlug | null => {
  return parseDirectedSlug(get(pathParams$), connectorSlugSchema);
});

/** The catalog entry of the connector the page is directed at. */
const directedConnectCatalogItem$ =
  connectorCatalogItemForSlug(directedConnectSlug$);

export const directedConnectCustomSlug$ = computed(
  (get): CustomConnectorSlug | null => {
    return parseDirectedSlug(get(pathParams$), customConnectorSlugSchema);
  },
);

export const directedCustomConnector$ = computed(async (get) => {
  const slug = get(directedConnectCustomSlug$);
  const connector = (await get(customConnectors$)).find((candidate) => {
    return candidate.slug === slug;
  });
  if (!connector) {
    return null;
  }
  if (isIntegrationManagedCustomConnector(connector)) {
    return {
      connector,
      account: null,
      connected: customConnectorManagedStatusSchema.parse(connector).connected,
    };
  }
  const page = await get(directedConnectAccounts$);
  if (
    !page.available ||
    (!page.defaultConnection && page.connections.length > 0)
  ) {
    return null;
  }
  const account = page.defaultConnection;
  return {
    connector,
    account,
    connected: account?.connectionStatus === "connected",
  };
});

type DirectedConnectAccountTarget =
  | { readonly kind: "default" }
  | { readonly kind: "invalid" }
  | { readonly kind: "exact"; readonly connectionId: string };

export const directedConnectAccountTarget$ = computed(
  (get): DirectedConnectAccountTarget => {
    const connectionId = get(pathParams$)?.connectionId;
    if (connectionId === undefined) {
      return { kind: "default" };
    }
    const parsed = uuid().safeParse(connectionId);
    return parsed.success
      ? { kind: "exact", connectionId: parsed.data }
      : { kind: "invalid" };
  },
);

export const directedCustomReconnect$ = computed((get) => {
  const selector = get(pathParams$)?.connectorSlug;
  const customConnectorId = customReconnectConnectorId(
    typeof selector === "string" ? selector : undefined,
  );
  const target = get(directedConnectAccountTarget$);
  if (!customConnectorId || target.kind !== "exact") {
    return null;
  }
  const shared = createThreadConnectorSignals();
  const signals = createCustomReconnectConnectorSignals(
    {
      kind: "custom-reconnect",
      customConnectorId,
      connectionId: target.connectionId.toLowerCase(),
      originalUrl: `${get(pathname$)}?${get(searchParams$)}`,
      ...get(routeChatActionCallback$),
    },
    shared,
  );
  return { ...signals, subscribe$: shared.subscribe$ };
});

const directedConnectExactAccount$ = computed(
  async (get): Promise<ConnectorAccountConnection | null> => {
    const target = get(directedConnectAccountTarget$);
    const connectorSlug = get(directedConnectSlug$);
    if (target.kind !== "exact" || !connectorSlug) {
      return null;
    }
    get(builtinConnectorsReloadVersion$);
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).connection({
        params: { connectionId: target.connectionId },
        query: { kind: "builtin", connectorSlug },
      }),
      [200, 404],
    );
    return result.status === 200 &&
      result.body.id === target.connectionId.toLowerCase() &&
      result.body.target.kind === "builtin" &&
      result.body.target.connectorSlug === connectorSlug
      ? result.body
      : null;
  },
);

/** Keep the projected account and its lazy scope review bound to this link. */
export const directedConnector$ = computed(async (get) => {
  const target = get(directedConnectAccountTarget$);
  const [item, account, page] = await Promise.all([
    get(directedConnectCatalogItem$),
    get(directedConnectExactAccount$),
    target.kind === "default" ? get(directedConnectAccounts$) : null,
  ]);
  if (
    !item ||
    target.kind === "invalid" ||
    (target.kind === "exact" && !account) ||
    (page &&
      (!page.available ||
        (!page.defaultConnection && page.connections.length > 0)))
  ) {
    return null;
  }
  const connector = withMemberAccount(item, account ?? page?.defaultConnection);
  const options = account
    ? { account: { intent: "reconnect" as const, connectionId: account.id } }
    : defaultBuiltinConnectorAccountOptions(connector);
  return options ? { item: connector, accountOptions: options } : null;
});

export const continueConnectedConnector$ = command(
  async (
    { get, set },
    slug: ConnectorSlug,
    connectionId: string,
    signal: AbortSignal,
  ) => {
    const callback = get(routeChatActionCallback$);
    const accounts = await readConnectorAccountPage(
      get(apiClient$),
      { kind: "builtin", connectorSlug: slug },
      signal,
      { includeBuiltinScopeMismatch: true },
    );
    signal.throwIfAborted();
    if (accounts.defaultConnection?.id !== connectionId) {
      throw new Error(
        i18n.t(($) => {
          return $.connectors.accounts.defaultChanged;
        }),
      );
    }
    if (
      accounts.defaultConnection.connectionStatus !== "connected" ||
      accounts.defaultConnection.scopeMismatch
    ) {
      throw new Error("The default account still needs attention.");
    }
    await set(completeDirectedConnectorAction$, callback, signal);
  },
);

interface DirectedConnectTarget {
  readonly connectorSlug: ConnectorSlug;
  readonly connectionId?: string;
}

interface DirectedConnectCustomTarget {
  readonly connectorSlug: CustomConnectorSlug;
  readonly connectionId?: string;
}

type DirectedConnectModalKey = DirectedConnectTarget & {
  readonly signal: AbortSignal;
};

type DirectedConnectCustomDialogKey = DirectedConnectCustomTarget & {
  readonly signal: AbortSignal;
};

const internalDirectedConnectModalKey$ = state<DirectedConnectModalKey | null>(
  null,
);
const internalDirectedConnectCustomDialogKey$ =
  state<DirectedConnectCustomDialogKey | null>(null);
export const directedConnectModalKey$ = computed((get) => {
  return get(internalDirectedConnectModalKey$);
});
export const directedConnectCustomDialogKey$ = computed((get) => {
  return get(internalDirectedConnectCustomDialogKey$);
});
export const setDirectedConnectModalKey$ = command(
  ({ set }, key: DirectedConnectTarget | null, signal: AbortSignal) => {
    if (key) {
      set(resetBuiltinManualGrantForm$, key.connectorSlug);
    }
    set(internalDirectedConnectModalKey$, key ? { ...key, signal } : null);
  },
);
export const setDirectedConnectCustomDialogKey$ = command(
  ({ set }, key: DirectedConnectCustomTarget | null, signal: AbortSignal) => {
    if (key) {
      set(resetCustomConnectorConnectInput$);
    }
    set(
      internalDirectedConnectCustomDialogKey$,
      key ? { ...key, signal } : null,
    );
  },
);

/** Launch the selected account's connection and await its chat continuation. */
export const connectDirectedConnector$ = command(
  async (
    { get, set },
    item: PlatformConnectorCatalogStatusItem,
    accountOptions: ConnectorAccountMutationOptions,
    signal: AbortSignal,
  ): Promise<void> => {
    const callback = get(routeChatActionCallback$);
    const direct = getBuiltinConnectorStatusDirectConnectMethod(item);
    if (!direct) {
      set(
        setDirectedConnectModalKey$,
        { connectorSlug: item.slug, connectionId: item.connection?.id },
        signal,
      );
      return;
    }
    const result = await set(
      connectBuiltinDirectly$,
      item,
      direct,
      accountOptions,
      signal,
    );
    if (result) {
      const { attemptSignal } = result;
      attemptSignal.throwIfAborted();
      await set(completeDirectedConnectorAction$, callback, attemptSignal);
      signal.throwIfAborted();
      attemptSignal.throwIfAborted();
    }
  },
);
