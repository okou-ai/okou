import {
  reverificationExpected$,
  reverifyWithPrompt$,
} from "../../reverification.ts";
import {
  authorizationWindowFeatures,
  requestAuthorizationWindow$,
  type AuthorizationWindowAccount,
  type AuthorizationWindowRequest,
} from "./authorization-window.ts";
import { command, computed, state } from "ccstate";
import { openIsolatedWindow } from "@okouai/ui";
import {
  authorizeDesktopConnector,
  connectorStartHeaders,
} from "../../connectors-page/desktop-connector-authorization.ts";
import { toast } from "@okouai/ui/components/ui/sonner";

import { accept } from "../../../lib/accept.ts";
import { now } from "../../../lib/time.ts";
import type { ConnectorDeviceAuthStartOptions } from "@okouai/connectors/connector-config";
import {
  connectorAuthMethodIdSchema,
  type ConnectorAuthMethodId,
  type ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import {
  builtinConnectorOpenIdStartContract,
  builtinConnectorOauthStartContract,
  builtinConnectorAutomaticContract,
  builtinConnectorExternalCodeSessionContract,
  builtinConnectorManualGrantContract,
  builtinConnectorNoAuthGrantContract,
  builtinConnectorOauthDeviceAuthSessionContract,
} from "@okouai/api-contracts/client/connectors";
import { builtinConnectorAutomaticResponseSchema } from "@okouai/api-contracts/validators/connectors";

import {
  builtinConnectorOauthDeviceAuthSessionPollResponseSchema,
  builtinConnectorExternalCodeSessionCompleteResponseSchema,
  connectorCompletedOperationResponseSchema,
  type BuiltinConnectorOauthDeviceAuthSessionPollResponse,
} from "@okouai/api-contracts/contracts/connector-schemas";
import type {
  PublicConnectorCatalogAuthMethodDetail,
  PublicConnectorCatalogIcon,
  PublicConnectorCatalogConnectItem,
} from "@okouai/api-contracts/contracts/connector-catalog";
import {
  connectorCatalogItemForSlug,
  createDebouncedConnectorKeyword,
  relatedConnectorCatalog,
  withConnectorCompletion,
  withMemberAccount,
  withBuiltinConnectorDefaults,
} from "../../external/connectors.ts";
import { replaceSearchParams$, searchParams$ } from "../../route.ts";
import { apiClient$, type ApiClientFactory } from "../../api-client.ts";
import { resetSignal, waitLoopUntil, settle } from "../../utils.ts";
import { waitAblyPayloadLoopUntil$ } from "../../realtime.ts";

import { connectedConnectorTargetKeys$ } from "../connector-accounts.ts";
import { sanitizeTokenInputRecord } from "./token-input.ts";
import { IN_VITEST } from "../../../env.ts";
import { connectorRedirectingPath } from "../../connectors-page/connector-redirecting.ts";
import { isConnectorChangedPayloadFor } from "../../connector-change.ts";
import { i18n } from "../../../i18n/index.ts";
import {
  connectorDirectoryCustomScope$,
  connectorsScope$,
  openConnectorDirectoryScope$,
} from "./connector-directory-route.ts";
import type {
  PlatformConnectorCatalogConnectItem,
  PlatformConnectorConnectionStatus,
  PlatformConnectorAccountMutationIntent,
  PlatformConnectorCatalogStatusItem,
} from "../../connector-domain.ts";
import {
  readConnectorAccount$,
  readConnectorAccountPage,
  readConnectorOAuthCompletion,
  readConnectorAccountCompletion,
  resolveDefaultConnectorAccountMutation,
  requireSameConnectorAccount,
  ConnectorConnectionError,
} from "./connector-accounts.ts";

type PostConnectOptions = {
  readonly connectorLabel?: string;
  readonly account: PlatformConnectorAccountMutationIntent;
  readonly useDefaultConnectorProjection?: boolean;
};
type BrowserAuthPostConnectOptions = PostConnectOptions & {
  readonly connectorIcon: PublicConnectorCatalogIcon;
  /** Names the account if the authorization window waits for a click. */
  readonly displayAccount?: AuthorizationWindowAccount;
  /** Mail and Drive name an exact account without loading its permission state. */
  readonly recoveryConnector?: PublicConnectorCatalogConnectItem;
};

/** The initiating surface must finish its work under the same attempt. */
export interface ConfirmedConnectorConnection {
  readonly attemptSignal: AbortSignal;
  readonly connectionId: string;
}

const resolveConnectorPostConnectOptions$ = command(
  async (
    { get, set },
    connectorSlug: ConnectorSlug,
    options: PostConnectOptions,
    beforePrompt: (() => void) | null,
    signal: AbortSignal,
  ): Promise<PostConnectOptions | null> => {
    if (!(await set(reverifyWithPrompt$, beforePrompt, signal))) {
      return null;
    }
    if (!options.useDefaultConnectorProjection) {
      return options;
    }
    const account = await resolveDefaultConnectorAccountMutation(
      get(apiClient$),
      { kind: "builtin", connectorSlug },
      signal,
    );
    signal.throwIfAborted();
    requireSameConnectorAccount(options.account, account);
    return options;
  },
);

// ---------------------------------------------------------------------------
// Derived state
// ---------------------------------------------------------------------------

const HOUR_MS = 60 * 60 * 1000;
const DAY_MS = 24 * HOUR_MS;

type BrowserAuthGrantKind = "auth-code" | "openid-auth" | "automatic";

type ConnectorCatalogBrowserAuthMethodDetail =
  PublicConnectorCatalogAuthMethodDetail & {
    readonly grantKind: BrowserAuthGrantKind;
  };

type ConnectorStatusDirectConnectMethod =
  | {
      readonly kind: "browser-auth";
      readonly authMethod: PublicConnectorCatalogAuthMethodDetail;
    }
  | {
      readonly kind: "no-auth";
      readonly authMethod: ConnectorAuthMethodId;
    };

export function manualGrantInputValuesForMethod(
  method: Pick<PublicConnectorCatalogAuthMethodDetail, "manualFields">,
  values: Readonly<Record<string, string>>,
): Record<string, string> {
  return Object.fromEntries(
    method.manualFields.flatMap((field) => {
      const value = values[field.id];
      return value === undefined ? [] : ([[field.id, value]] as const);
    }),
  );
}

type ConnectorStatusGrantKind =
  PublicConnectorCatalogAuthMethodDetail["grantKind"];

function isBrowserAuthGrantKind(
  grantKind: ConnectorStatusGrantKind,
): grantKind is BrowserAuthGrantKind {
  return (
    grantKind === "auth-code" ||
    grantKind === "openid-auth" ||
    grantKind === "automatic"
  );
}

export function getOnlyAvailableCatalogBrowserAuthMethodDetail(connector: {
  readonly authMethods: readonly PublicConnectorCatalogAuthMethodDetail[];
  readonly singleAuthCodeAuthMethodId: ConnectorAuthMethodId | null;
}): ConnectorCatalogBrowserAuthMethodDetail | null {
  const [method] = connector.authMethods;
  if (
    connector.authMethods.length !== 1 ||
    !method ||
    !isBrowserAuthGrantKind(method.grantKind)
  ) {
    return null;
  }
  if (
    method.grantKind === "auth-code" &&
    connector.singleAuthCodeAuthMethodId !== method.id
  ) {
    return null;
  }
  return { ...method, grantKind: method.grantKind };
}

export function getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail(
  connector: PlatformConnectorCatalogConnectItem,
): PublicConnectorCatalogAuthMethodDetail | null {
  const method = getOnlyAvailableCatalogBrowserAuthMethodDetail(connector);
  if (!method || !method.id) {
    return null;
  }
  return method.grantKind === "auth-code" &&
    !connectorAuthMethodIdSchema.safeParse(method.id).success
    ? null
    : method;
}

export function getBuiltinConnectorStatusDirectConnectMethod(
  connector: PlatformConnectorCatalogConnectItem,
  reconnectAuthMethod: ConnectorAuthMethodId | undefined = connector.connection
    ?.authMethod,
): ConnectorStatusDirectConnectMethod | null {
  if (
    connector.scopeMismatch ||
    connector.connectNotice ||
    connector.slug === "mercury"
  ) {
    return null;
  }
  if (reconnectAuthMethod !== undefined) {
    const method = connector.authMethods.find((candidate) => {
      return candidate.id === reconnectAuthMethod;
    });
    if (!method || method.manualFields.length || method.startOptions.length) {
      return null;
    }
    if (isBrowserAuthGrantKind(method.grantKind)) {
      return { kind: "browser-auth", authMethod: method };
    }
    return method.grantKind === "none"
      ? { kind: "no-auth", authMethod: method.id }
      : null;
  }
  const [method] = connector.authMethods;
  if (
    connector.authMethods.length !== 1 ||
    !method ||
    method.manualFields.length ||
    method.startOptions.length
  ) {
    return null;
  }
  const browser =
    getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail(connector);
  if (browser) {
    return { kind: "browser-auth", authMethod: browser };
  }
  if (method.grantKind !== "none") {
    return null;
  }
  const id = connectorAuthMethodIdSchema.safeParse(method.id);
  return id.success ? { kind: "no-auth", authMethod: id.data } : null;
}

function connectorTokenExpiresAtMs(
  connector: PlatformConnectorCatalogConnectItem,
): number | null {
  if (!connector.tokenExpiresAt) {
    return null;
  }
  const value = Date.parse(connector.tokenExpiresAt);
  return Number.isFinite(value) ? value : null;
}

export function builtinConnectorCurrentConnectionStatus(
  connector: PlatformConnectorCatalogConnectItem,
  nowMs = now(),
): PlatformConnectorConnectionStatus | "unavailable" {
  if (connector.connectionStatus === undefined) {
    return "unavailable";
  }
  if (connector.connectionStatus === "not-connected") {
    return "not-connected";
  }
  const tokenExpiresAtMs = connectorTokenExpiresAtMs(connector);
  if (
    connector.connectionStatus !== "reconnect-required" &&
    tokenExpiresAtMs !== null &&
    connector.authMethodSupportsRefresh === undefined
  ) {
    return "unavailable";
  }
  if (
    connector.authMethodSupportsRefresh === false &&
    tokenExpiresAtMs !== null &&
    tokenExpiresAtMs <= nowMs
  ) {
    return "reconnect-required";
  }
  return connector.connectionStatus;
}

export function builtinConnectorExpiryCountdownText(
  connector: PlatformConnectorCatalogConnectItem,
): string | null {
  const nowMs = now();
  if (
    builtinConnectorCurrentConnectionStatus(connector, nowMs) !== "connected" ||
    connector.authMethodSupportsRefresh !== false
  ) {
    return null;
  }
  const tokenExpiresAtMs = connectorTokenExpiresAtMs(connector);
  if (tokenExpiresAtMs === null) {
    return null;
  }
  const remainingMs = tokenExpiresAtMs - nowMs;
  if (remainingMs >= DAY_MS) {
    return i18n.t(
      ($) => {
        return $.connectors.expiration.inDays;
      },
      { count: Math.ceil(remainingMs / DAY_MS) },
    );
  }
  if (remainingMs < HOUR_MS) {
    return i18n.t(($) => {
      return $.connectors.expiration.lessThanHour;
    });
  }
  return i18n.t(
    ($) => {
      return $.connectors.expiration.inHours;
    },
    { count: Math.ceil(remainingMs / HOUR_MS) },
  );
}

function matchesAnyText(needle: string, values: readonly string[]): boolean {
  return values.some((value) => {
    return value.toLowerCase().includes(needle);
  });
}

/**
 * Case-insensitive substring match across label and slug.
 * Returns true when `search` is empty, so callers can use it directly as a filter.
 */
export function matchesConnectorSearch(
  search: string,
  connector: Pick<PlatformConnectorCatalogStatusItem, "slug" | "label">,
): boolean {
  const needle = search.trim().toLowerCase();
  return !needle || matchesAnyText(needle, [connector.label, connector.slug]);
}

// ---------------------------------------------------------------------------
// Search filter
// ---------------------------------------------------------------------------

const CONNECTORS_SEARCH_PARAM = "keywords";
const CONNECTORS_CATEGORY_PARAM = "category";

export const connectorsSearch$ = computed((get) => {
  return get(searchParams$).get(CONNECTORS_SEARCH_PARAM) ?? "";
});

/**
 * The category being browsed, or null for the shelf view. Category is the only
 * dimension that organises four thousand connectors, so it lives in the URL
 * next to the search keyword rather than in component state.
 */
export const connectorsCategoryFilter$ = computed((get): string | null => {
  if (get(connectorDirectoryCustomScope$)) {
    return null;
  }
  return get(searchParams$).get(CONNECTORS_CATEGORY_PARAM) ?? null;
});

export const setConnectorsCategoryFilter$ = command(
  ({ set }, value: string | null) => {
    set(
      openConnectorDirectoryScope$,
      value ? { kind: "category", category: value } : { kind: "all" },
    );
  },
);

const connectorsSearchDebounce = createDebouncedConnectorKeyword();
const debouncedConnectorsSearch$ =
  connectorsSearchDebounce.debouncedFor(connectorsSearch$);

export const connectorCatalogDiscovery$ = relatedConnectorCatalog(
  debouncedConnectorsSearch$,
  connectorsCategoryFilter$,
);

export const relatedCatalogItems$ = computed(async (get) => {
  const { connectors } = await get(connectorCatalogDiscovery$);
  const items = connectors.map(withConnectorCompletion);
  // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
  const read = await settle(get(connectedConnectorTargetKeys$));
  // An unavailable status read leaves metadata browsable in provider order.
  if (!read.ok) {
    return items;
  }
  const connectedTargets = read.value;
  // Sort connected connectors to the top of the list
  items.sort((a, b) => {
    return (
      Number(connectedTargets.has(`builtin:${b.slug}`)) -
      Number(connectedTargets.has(`builtin:${a.slug}`))
    );
  });

  return items;
});

export const filteredConnectorCatalogItems$ = computed(async (get) => {
  const keyword = get(connectorsSearch$);
  const category = get(connectorsCategoryFilter$);
  const scope = get(connectorsScope$);

  const relatedCatalogItems = await get(relatedCatalogItems$);
  const connectedTargets =
    scope === "connected" ? await get(connectedConnectorTargetKeys$) : null;
  return relatedCatalogItems.filter((connector) => {
    if (!matchesConnectorSearch(keyword, connector)) {
      return false;
    }
    if (category !== null && connector.category !== category) {
      return false;
    }
    // The connected scope is membership, not a filter: whatever else is
    // chosen, it only ever shows what this workspace has already connected.
    if (
      scope === "connected" &&
      !connectedTargets?.has(`builtin:${connector.slug}`)
    ) {
      return false;
    }
    return true;
  });
});

export const setConnectorsSearch$ = command(
  ({ get, set }, value: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const normalized = value.trim() ? value : "";
    if (normalized === get(connectorsSearch$)) {
      return;
    }
    const params = new URLSearchParams(get(searchParams$));
    if (normalized) {
      params.set(CONNECTORS_SEARCH_PARAM, normalized);
      set(connectorsSearchDebounce.scheduleKeyword$, normalized, signal);
    } else {
      params.delete(CONNECTORS_SEARCH_PARAM);
      set(connectorsSearchDebounce.cancel$);
    }
    set(replaceSearchParams$, params);
  },
);

// ---------------------------------------------------------------------------
// Selected connector for connect modal
// ---------------------------------------------------------------------------

const internalSelectedConnectorSlug$ = state<ConnectorSlug | null>(null);

type ActiveConnectorOAuthDeviceAuthState = {
  readonly connectorSlug: ConnectorSlug;
  readonly authMethod: ConnectorAuthMethodId;
  readonly approval: {
    readonly userCode: string;
    readonly verificationUri: string;
    readonly verificationUriComplete?: string;
  };
  readonly errorMessage: string | null;
};

type ActiveConnectorExternalCodeState = {
  readonly connectorSlug: ConnectorSlug;
  readonly authMethod: ConnectorAuthMethodId;
  readonly sessionId: string;
  readonly sessionToken: string;
  readonly authorizationUrl: string;
  readonly expiresAtMs: number;
  readonly code: string;
  readonly errorMessage: string | null;
  readonly account: PlatformConnectorAccountMutationIntent;
};

export type BuiltinConnectorOAuthDeviceAuthState =
  | {
      readonly status: "idle";
      readonly connectorSlug: ConnectorSlug | null;
    }
  | (ActiveConnectorOAuthDeviceAuthState & {
      readonly status: "pending";
    })
  | {
      readonly status: "denied" | "expired" | "error";
      readonly connectorSlug: ConnectorSlug;
      readonly authMethod: ConnectorAuthMethodId;
      readonly message: string;
    };

export type BuiltinConnectorExternalCodeState =
  | {
      readonly status: "idle";
      readonly connectorSlug: ConnectorSlug | null;
    }
  | (ActiveConnectorExternalCodeState & {
      readonly status: "pending";
    })
  | {
      readonly status: "expired" | "error";
      readonly connectorSlug: ConnectorSlug;
      readonly authMethod: ConnectorAuthMethodId;
      readonly message: string;
    };

function idleCodeFlowState(connectorSlug: ConnectorSlug | null = null): {
  readonly status: "idle";
  readonly connectorSlug: ConnectorSlug | null;
} {
  return { status: "idle", connectorSlug };
}

function isPendingCodeFlow<
  State extends
    | { readonly status: "idle" | "denied" | "expired" | "error" }
    | {
        readonly status: "pending";
        readonly connectorSlug: ConnectorSlug;
        readonly authMethod: ConnectorAuthMethodId;
      },
>(
  current: State,
  connectorSlug: ConnectorSlug,
  authMethod: ConnectorAuthMethodId,
): current is Extract<State, { readonly status: "pending" }> {
  return (
    current.status === "pending" &&
    current.connectorSlug === connectorSlug &&
    current.authMethod === authMethod
  );
}

const internalConnectorOAuthDeviceAuthState$ =
  state<BuiltinConnectorOAuthDeviceAuthState>(idleCodeFlowState());

const internalConnectorExternalCodeState$ =
  state<BuiltinConnectorExternalCodeState>(idleCodeFlowState());
const resetConnectorOAuthDeviceAuthFlowSignal$ = resetSignal();
const resetConnectorExternalCodeFlowSignal$ = resetSignal();
const connectorOAuthDeviceAuthStartOptionValues$ = state<
  Record<string, Record<string, string>>
>({});

export const selectedBuiltinConnectorSlug$ = computed((get) => {
  return get(internalSelectedConnectorSlug$);
});
const selectedDefinition$ = connectorCatalogItemForSlug(
  selectedBuiltinConnectorSlug$,
);
const selectedDefaults$ = withBuiltinConnectorDefaults(
  computed(async (get) => {
    const item = await get(selectedDefinition$);
    return item ? [item] : [];
  }),
);
export const selectedBuiltinConnectorCatalogItem$ = computed(async (get) => {
  return (await get(selectedDefaults$))[0] ?? null;
});
export const setSelectedBuiltinConnectorSlug$ = command(
  ({ get, set }, connectorSlug: ConnectorSlug | null) => {
    if (connectorSlug) {
      set(resetBuiltinManualGrantForm$, connectorSlug);
    }
    set(internalSelectedConnectorSlug$, connectorSlug);
    if (
      connectorSlug !==
      get(internalConnectorOAuthDeviceAuthState$).connectorSlug
    ) {
      set(resetConnectorOAuthDeviceAuthFlowSignal$);
      set(
        internalConnectorOAuthDeviceAuthState$,
        idleCodeFlowState(connectorSlug),
      );
    }
    if (
      connectorSlug !== get(internalConnectorExternalCodeState$).connectorSlug
    ) {
      set(resetConnectorExternalCodeFlowSignal$);
      set(
        internalConnectorExternalCodeState$,
        idleCodeFlowState(connectorSlug),
      );
    }
  },
);

export const builtinConnectorOAuthDeviceAuthState$ = computed((get) => {
  return get(internalConnectorOAuthDeviceAuthState$);
});

export const builtinConnectorExternalCodeState$ = computed((get) => {
  return get(internalConnectorExternalCodeState$);
});

function connectorOAuthDeviceAuthStartOptionsKey(
  connectorSlug: ConnectorSlug,
  authMethod: ConnectorAuthMethodId,
): string {
  return `${connectorSlug}:${authMethod}`;
}

export const builtinConnectorOAuthDeviceAuthStartOptionValuesFor$ = computed(
  (get) => {
    const values = get(connectorOAuthDeviceAuthStartOptionValues$);
    return (
      connectorSlug: ConnectorSlug,
      authMethod: ConnectorAuthMethodId,
    ) => {
      return (
        values[
          connectorOAuthDeviceAuthStartOptionsKey(connectorSlug, authMethod)
        ] ?? {}
      );
    };
  },
);

export const setBuiltinConnectorOAuthDeviceAuthStartOptionValue$ = command(
  (
    { get, set },
    args: {
      readonly connectorSlug: ConnectorSlug;
      readonly authMethod: ConnectorAuthMethodId;
      readonly name: string;
      readonly value: string;
    },
  ) => {
    const key = connectorOAuthDeviceAuthStartOptionsKey(
      args.connectorSlug,
      args.authMethod,
    );
    const current = get(connectorOAuthDeviceAuthStartOptionValues$);
    set(connectorOAuthDeviceAuthStartOptionValues$, {
      ...current,
      [key]: {
        ...current[key],
        [args.name]: args.value,
      },
    });
  },
);

// ---------------------------------------------------------------------------
// Manual grant form state (used by connector connection dialogs)
// ---------------------------------------------------------------------------

type MethodDrafts = Record<ConnectorAuthMethodId, Record<string, string>>;
const manualGrantFormValues$ = state<Record<ConnectorSlug, MethodDrafts>>({});
export const setBuiltinManualGrantFormValue$ = command(
  (
    { get, set },
    connectorSlug: ConnectorSlug,
    authMethod: ConnectorAuthMethodId,
    name: string,
    value: string,
  ) => {
    const current = get(manualGrantFormValues$);
    const methods = current[connectorSlug];
    set(manualGrantFormValues$, {
      ...current,
      [connectorSlug]: {
        ...methods,
        [authMethod]: { ...methods?.[authMethod], [name]: value },
      },
    });
  },
);

export const resetBuiltinManualGrantForm$ = command(
  ({ get, set }, connectorSlug: ConnectorSlug) => {
    const current = get(manualGrantFormValues$);
    const updated = { ...current };
    delete updated[connectorSlug];
    set(manualGrantFormValues$, updated);
  },
);

export const builtinManualGrantFormValuesFor$ = computed((get) => {
  const values = get(manualGrantFormValues$);
  return (connectorSlug: ConnectorSlug, authMethod: ConnectorAuthMethodId) => {
    return values[connectorSlug]?.[authMethod] ?? {};
  };
});

async function readCompletedBuiltinConnectorAccount(
  createClient: ApiClientFactory,
  connectorSlug: ConnectorSlug,
  connectionId: string,
  account: PlatformConnectorAccountMutationIntent,
  signal: AbortSignal,
): Promise<boolean> {
  if (account.intent === "reconnect" && account.connectionId !== connectionId) {
    throw new ConnectorConnectionError(
      "Connector account response identity mismatch.",
    );
  }
  return await readConnectorAccountCompletion(
    createClient,
    { kind: "builtin", connectorSlug },
    connectionId,
    signal,
  );
}

/** A default-projection attempt must land on the connected default account. */
async function isConnectedDefaultBuiltinAccount(
  createClient: ApiClientFactory,
  connectorSlug: ConnectorSlug,
  expected: { readonly connectionId: string; readonly authMethod: string },
  signal: AbortSignal,
): Promise<boolean> {
  const page = await readConnectorAccountPage(
    createClient,
    { kind: "builtin", connectorSlug },
    signal,
    { includeBuiltinScopeMismatch: true },
  );
  signal.throwIfAborted();
  const account = page.defaultConnection;
  return (
    account?.id === expected.connectionId &&
    account.authMethod === expected.authMethod &&
    account.scopeMismatch !== true &&
    account.connectionStatus === "connected"
  );
}

const resetBuiltinConnectorConnectionSignal$ = resetSignal();

interface GrantParams {
  readonly connectorSlug: ConnectorSlug;
  readonly authMethod: ConnectorAuthMethodId;
  readonly options: PostConnectOptions;
}

/** Both direct grants require the exact operated account before reporting success. */
const grantConnector$ = command(
  async (
    { get, set },
    args: GrantParams,
    grant:
      | { readonly kind: "manual"; readonly values: Record<string, string> }
      | { readonly kind: "no-auth" },
    parentSignal: AbortSignal,
  ): Promise<ConfirmedConnectorConnection | false> => {
    const { connectorSlug, authMethod } = args;
    const signal = set(resetBuiltinConnectorConnectionSignal$, parentSignal);
    const options = await set(
      resolveConnectorPostConnectOptions$,
      connectorSlug,
      args.options,
      null,
      signal,
    );
    signal.throwIfAborted();
    if (!options) {
      return false;
    }
    const createClient = get(apiClient$);
    const request = {
      params: { connectorSlug },
      body: { account: options.account, authMethod },
    };
    const result =
      grant.kind === "no-auth"
        ? await accept(
            createClient(builtinConnectorNoAuthGrantContract).connect({
              ...request,
              fetchOptions: { signal },
            }),
            [200],
          )
        : await accept(
            createClient(builtinConnectorManualGrantContract).connect({
              ...request,
              fetchOptions: { signal },
              body: {
                ...request.body,
                values: sanitizeTokenInputRecord(grant.values),
              },
            }),
            [200],
          );
    signal.throwIfAborted();
    const { connectionId } = connectorCompletedOperationResponseSchema.parse(
      result.body,
    );
    if (
      !(await readCompletedBuiltinConnectorAccount(
        createClient,
        connectorSlug,
        connectionId,
        options.account,
        signal,
      ))
    ) {
      return false;
    }
    signal.throwIfAborted();
    const label = options.connectorLabel ?? connectorSlug;
    toast.success(
      grant.kind === "no-auth"
        ? i18n.t(
            ($) => {
              return $.connectors.toasts.enabledSuccessfully;
            },
            { connector: label },
          )
        : i18n.t(
            ($) => {
              return $.connectors.toasts.connectedSuccessfully;
            },
            { connector: label },
          ),
      {
        id: `connector-connected-${connectorSlug}`,
      },
    );
    signal.throwIfAborted();
    return { connectionId, attemptSignal: signal };
  },
);

export const submitBuiltinManualGrant$ = command(
  (
    { set },
    args: GrantParams & { readonly inputValues: Record<string, string> },
    signal: AbortSignal,
  ) => {
    return set(
      grantConnector$,
      args,
      { kind: "manual", values: args.inputValues },
      signal,
    );
  },
);

export const connectBuiltinConnectorNoAuth$ = command(
  ({ set }, args: GrantParams, signal: AbortSignal) => {
    return set(grantConnector$, args, { kind: "no-auth" }, signal);
  },
);

const finishCodeConnection$ = command(
  (
    { set },
    connectorSlug: ConnectorSlug,
    options: PostConnectOptions,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    toast.success(
      i18n.t(
        ($) => {
          return $.connectors.toasts.connected;
        },
        { connector: options.connectorLabel ?? connectorSlug },
      ),
      {
        id: `connector-connected-${connectorSlug}`,
      },
    );
    set(internalSelectedConnectorSlug$, null);
  },
);

export const builtinPollingOAuthDeviceAuthSlug$ = computed((get) => {
  const current = get(internalConnectorOAuthDeviceAuthState$);
  return current.status === "pending" ? current.connectorSlug : null;
});

function secondsToMilliseconds(value: number): number {
  return Math.max(0, value * 1000);
}

// ---------------------------------------------------------------------------
// OAuth device authorization flow state
// ---------------------------------------------------------------------------

const OAUTH_DEVICE_AUTH_MIN_POLL_INTERVAL_MS = 1000;

type DeviceAuthParams = GrantParams & {
  readonly startOptions?: ConnectorDeviceAuthStartOptions;
};

function getOAuthDeviceAuthTerminalMessage(
  result: Extract<
    BuiltinConnectorOauthDeviceAuthSessionPollResponse,
    { readonly status: "denied" | "expired" | "error" }
  >,
): string {
  if (result.errorMessage) {
    return result.errorMessage;
  }
  switch (result.status) {
    case "denied": {
      return i18n.t(($) => {
        return $.connectors.connectDialog.errors.denied;
      });
    }
    case "expired": {
      return i18n.t(($) => {
        return $.connectors.connectDialog.errors.expired;
      });
    }
    case "error": {
      return i18n.t(($) => {
        return $.connectors.connectDialog.errors.failed;
      });
    }
  }
}

export const clearBuiltinConnectorOAuthDeviceAuth$ = command(({ set }) => {
  set(resetConnectorOAuthDeviceAuthFlowSignal$);
  set(internalConnectorOAuthDeviceAuthState$, idleCodeFlowState());
});

export const openBuiltinConnectorOAuthDeviceAuthVerificationPage$ = command(
  (
    { get, set },
    connectorSlug: ConnectorSlug,
    authMethod: ConnectorAuthMethodId,
  ): boolean => {
    const current = get(internalConnectorOAuthDeviceAuthState$);
    if (!isPendingCodeFlow(current, connectorSlug, authMethod)) {
      return false;
    }

    const verificationUrl =
      current.approval.verificationUriComplete ??
      current.approval.verificationUri;
    if (window.okouDesktop?.connector) {
      window.open(verificationUrl, "_blank", "noopener,noreferrer");
      set(internalConnectorOAuthDeviceAuthState$, {
        ...current,
        errorMessage: null,
      });
      return true;
    }
    const verification = openIsolatedWindow();
    if (verification.kind !== "opened") {
      set(internalConnectorOAuthDeviceAuthState$, {
        ...current,
        errorMessage: i18n.t(($) => {
          return $.connectors.connectDialog.errors.verificationOpen;
        }),
      });
      return false;
    }

    verification.window.location.href = verificationUrl;
    set(internalConnectorOAuthDeviceAuthState$, {
      ...current,
      errorMessage: null,
    });
    return true;
  },
);

const startDeviceAuthorization$ = command(
  async ({ get, set }, args: DeviceAuthParams, signal: AbortSignal) => {
    const { connectorSlug, authMethod, startOptions } = args;
    const client = get(apiClient$)(
      builtinConnectorOauthDeviceAuthSessionContract,
    );
    const options = await set(
      resolveConnectorPostConnectOptions$,
      connectorSlug,
      args.options,
      null,
      signal,
    );
    signal.throwIfAborted();
    if (!options) {
      return null;
    }
    const { body: session } = await accept(
      client.create({
        params: { connectorSlug },
        body: {
          account: options.account,
          authMethod,
          ...(startOptions && Object.keys(startOptions).length > 0
            ? { options: startOptions }
            : {}),
        },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    return { client, options, session };
  },
);

export const connectBuiltinConnectorOAuthDeviceAuth$ = command(
  async (
    { get, set },
    args: DeviceAuthParams,
    parentSignal: AbortSignal,
  ): Promise<ConfirmedConnectorConnection | false> => {
    const { connectorSlug, authMethod } = args;
    const signal = set(resetConnectorOAuthDeviceAuthFlowSignal$, parentSignal);
    set(
      internalConnectorOAuthDeviceAuthState$,
      idleCodeFlowState(connectorSlug),
    );
    const started = await set(startDeviceAuthorization$, args, signal);
    signal.throwIfAborted();
    if (!started) {
      return false;
    }
    const { client, options, session } = started;
    const expiresAt = now() + secondsToMilliseconds(session.expiresIn);
    const approval = {
      userCode: session.userCode,
      verificationUri: session.verificationUri,
      verificationUriComplete: session.verificationUriComplete,
    };
    set(internalConnectorOAuthDeviceAuthState$, {
      status: "pending",
      connectorSlug,
      authMethod,
      approval,
      errorMessage: null,
    });

    const expire = () => {
      set(internalConnectorOAuthDeviceAuthState$, {
        status: "expired",
        connectorSlug,
        authMethod,
        message: i18n.t(($) => {
          return $.connectors.connectDialog.errors.expired;
        }),
      });
      return true;
    };
    // The polling owner is aborted on replacement, connector change and close.
    // Only the code and verification page belong in the visible dialog.
    let connected: ConfirmedConnectorConnection | false = false;
    await waitLoopUntil(
      async (loopSignal) => {
        if (now() >= expiresAt) {
          return expire();
        }
        const response = await accept(
          client.poll({
            params: { connectorSlug, sessionId: session.sessionId },
            body: { sessionToken: session.sessionToken },
            fetchOptions: { signal: loopSignal },
          }),
          [200],
        );
        loopSignal.throwIfAborted();
        const result =
          builtinConnectorOauthDeviceAuthSessionPollResponseSchema.parse(
            response.body,
          );
        if (result.status === "complete") {
          const { connectionId } = result;
          if (
            await readCompletedBuiltinConnectorAccount(
              get(apiClient$),
              connectorSlug,
              connectionId,
              options.account,
              loopSignal,
            )
          ) {
            loopSignal.throwIfAborted();
            set(finishCodeConnection$, connectorSlug, options, loopSignal);
            loopSignal.throwIfAborted();
            set(internalConnectorOAuthDeviceAuthState$, idleCodeFlowState());
            connected = { connectionId, attemptSignal: signal };
          }
          return true;
        }
        if (result.status !== "pending") {
          set(internalConnectorOAuthDeviceAuthState$, {
            status: result.status,
            connectorSlug,
            authMethod,
            message: getOAuthDeviceAuthTerminalMessage(result),
          });
          return true;
        }
        const current = get(internalConnectorOAuthDeviceAuthState$);
        if (current.status === "pending" && current.errorMessage !== null) {
          set(internalConnectorOAuthDeviceAuthState$, {
            ...current,
            errorMessage: null,
          });
        }
        const remaining = expiresAt - now();
        if (remaining <= 0) {
          return expire();
        }
        const interval = Math.max(
          secondsToMilliseconds(result.interval),
          OAUTH_DEVICE_AUTH_MIN_POLL_INTERVAL_MS,
        );
        return { nextIntervalMs: Math.min(interval, remaining) };
      },
      0,
      signal,
    ).finally(() => {
      // A late rejection may arrive after a new code is already on screen.
      const current = get(internalConnectorOAuthDeviceAuthState$);
      if (current.status === "pending" && current.approval === approval) {
        set(
          internalConnectorOAuthDeviceAuthState$,
          idleCodeFlowState(connectorSlug),
        );
      }
    });
    signal.throwIfAborted();
    return connected;
  },
);

type ConnectConnectorExternalCodeParams = {
  readonly connectorSlug: ConnectorSlug;
  readonly authMethod: ConnectorAuthMethodId;
  readonly account: PlatformConnectorAccountMutationIntent;
};

export const clearBuiltinConnectorExternalCode$ = command(({ set }) => {
  set(resetConnectorExternalCodeFlowSignal$);
  set(internalConnectorExternalCodeState$, idleCodeFlowState());
});

export const cancelBuiltinConnectorConnection$ = command(
  ({ set }, connectorSlug?: ConnectorSlug, close?: () => void) => {
    if (connectorSlug) {
      set(resetBuiltinManualGrantForm$, connectorSlug);
    }
    set(resetBuiltinConnectorConnectionSignal$);
    set(clearBuiltinConnectorOAuthDeviceAuth$);
    set(clearBuiltinConnectorExternalCode$);
    close?.();
  },
);

export const setBuiltinConnectorExternalCodeAuthorizationCode$ = command(
  (
    { get, set },
    args: {
      readonly connectorSlug: ConnectorSlug;
      readonly authMethod: ConnectorAuthMethodId;
      readonly code: string;
    },
  ) => {
    const current = get(internalConnectorExternalCodeState$);
    if (!isPendingCodeFlow(current, args.connectorSlug, args.authMethod)) {
      return false;
    }
    set(internalConnectorExternalCodeState$, {
      ...current,
      code: args.code,
      errorMessage: null,
    });
    return true;
  },
);

export const openBuiltinConnectorExternalCodeAuthorizationPage$ = command(
  (
    { get, set },
    connectorSlug: ConnectorSlug,
    authMethod: ConnectorAuthMethodId,
  ): boolean => {
    const current = get(internalConnectorExternalCodeState$);
    if (!isPendingCodeFlow(current, connectorSlug, authMethod)) {
      return false;
    }

    window.open(current.authorizationUrl, "_blank", "noopener,noreferrer");

    set(internalConnectorExternalCodeState$, {
      ...current,
      errorMessage: null,
    });
    return true;
  },
);

export const connectBuiltinConnectorExternalCode$ = command(
  async (
    { get, set },
    args: ConnectConnectorExternalCodeParams,
    parentSignal: AbortSignal,
  ) => {
    const { connectorSlug, authMethod } = args;
    const signal = set(resetConnectorExternalCodeFlowSignal$, parentSignal);
    set(internalConnectorExternalCodeState$, idleCodeFlowState(connectorSlug));
    const client = get(apiClient$)(builtinConnectorExternalCodeSessionContract);
    const options = await set(
      resolveConnectorPostConnectOptions$,
      connectorSlug,
      args,
      null,
      signal,
    );
    signal.throwIfAborted();
    if (!options) {
      return;
    }
    const { body } = await accept(
      client.create({
        params: { connectorSlug },
        body: { account: options.account, authMethod },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    set(internalConnectorExternalCodeState$, {
      status: "pending",
      connectorSlug,
      authMethod,
      sessionId: body.sessionId,
      sessionToken: body.sessionToken,
      authorizationUrl: body.authorizationUrl,
      expiresAtMs: now() + secondsToMilliseconds(body.expiresIn),
      code: "",
      errorMessage: null,
      account: options.account,
    });
  },
);

export const completeBuiltinConnectorExternalCode$ = command(
  async (
    { get, set },
    args: GrantParams,
    parentSignal: AbortSignal,
  ): Promise<ConfirmedConnectorConnection | false> => {
    const { connectorSlug, authMethod, options } = args;
    const current = get(internalConnectorExternalCodeState$);
    if (!isPendingCodeFlow(current, connectorSlug, authMethod)) {
      return false;
    }
    if (now() > current.expiresAtMs) {
      set(internalConnectorExternalCodeState$, {
        status: "expired",
        connectorSlug,
        authMethod,
        message: i18n.t(($) => {
          return $.connectors.connectDialog.errors.expired;
        }),
      });
      return false;
    }

    const code = current.code.trim();
    if (!code) {
      set(internalConnectorExternalCodeState$, {
        ...current,
        errorMessage: i18n.t(
          ($) => {
            return $.connectors.connectDialog.errors.codeRequired;
          },
          { connector: options.connectorLabel ?? connectorSlug },
        ),
      });
      return false;
    }

    set(internalConnectorExternalCodeState$, {
      ...current,
      code,
      errorMessage: null,
    });

    const signal = set(resetConnectorExternalCodeFlowSignal$, parentSignal);
    const createClient = get(apiClient$);
    const client = createClient(builtinConnectorExternalCodeSessionContract);
    const completeResult = await accept(
      client.complete({
        params: { connectorSlug, sessionId: current.sessionId },
        body: {
          sessionToken: current.sessionToken,
          code,
        },
        fetchOptions: { signal },
      }),
      [200, 400],
    );
    signal.throwIfAborted();
    const latest = get(internalConnectorExternalCodeState$);
    if (latest.status !== "pending") {
      return false;
    }

    if (completeResult.status === 400) {
      set(internalConnectorExternalCodeState$, {
        ...latest,
        errorMessage: completeResult.body.error.message,
      });
      return false;
    }

    const { connectionId } =
      builtinConnectorExternalCodeSessionCompleteResponseSchema.parse(
        completeResult.body,
      );
    if (
      !(await readCompletedBuiltinConnectorAccount(
        createClient,
        connectorSlug,
        connectionId,
        current.account,
        signal,
      ))
    ) {
      return false;
    }
    set(finishCodeConnection$, connectorSlug, options, signal);
    signal.throwIfAborted();
    set(internalConnectorExternalCodeState$, idleCodeFlowState());
    return { connectionId, attemptSignal: signal };
  },
);

// ---------------------------------------------------------------------------
// Standalone mode detection
// ---------------------------------------------------------------------------

/**
 * Returns true when the app is running as an installed PWA (standalone display mode).
 * In standalone mode, window.open() with popup features is blocked by iOS Safari.
 */
export function isStandaloneMode(): boolean {
  return window.matchMedia("(display-mode: standalone)").matches;
}

const OAUTH_AUTH_CODE_POPUP_CLOSED_POLL_MS = IN_VITEST ? 10 : 250;

async function waitForOAuthAuthCodePopupClosed(
  authWindow: Pick<Window, "closed">,
  signal: AbortSignal,
): Promise<"popupClosed"> {
  signal.throwIfAborted();

  await waitLoopUntil(
    () => {
      return authWindow.closed;
    },
    OAUTH_AUTH_CODE_POPUP_CLOSED_POLL_MS,
    signal,
  );
  signal.throwIfAborted();
  return "popupClosed";
}

const resetOAuthAuthCodeWaitSignal$ = resetSignal();

interface BrowserAttempt {
  readonly connectorSlug: ConnectorSlug;
  readonly account: PlatformConnectorAccountMutationIntent;
  readonly oauthAttemptId: string;
}

const activeAuthorization$ = state<{
  readonly attempt: BrowserAttempt;
  readonly connectionId: string | null;
} | null>(null);

// Realtime delivers one change at a time. Only a receipt for this attempt
// can settle the wait, even when a different account changes in another tab.
const onActiveConnectorChanged$ = command(
  async ({ get, set }, payload: unknown, signal: AbortSignal) => {
    const active = get(activeAuthorization$);
    if (
      !active ||
      !isConnectorChangedPayloadFor(payload, active.attempt.connectorSlug)
    ) {
      return false;
    }
    const { attempt } = active;
    const connectionId = await readConnectorOAuthCompletion(
      get(apiClient$),
      { kind: "builtin", connectorSlug: attempt.connectorSlug },
      attempt.account,
      attempt.oauthAttemptId,
      signal,
    );
    signal.throwIfAborted();
    if (connectionId === null) {
      return false;
    }
    set(activeAuthorization$, { attempt, connectionId });
    return true;
  },
);

const waitForConnectorAuthorization$ = command(
  async (
    { get, set },
    attempt: BrowserAttempt,
    authWindow: Window | null,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const waitSignal = set(resetOAuthAuthCodeWaitSignal$, signal);
    set(activeAuthorization$, { attempt, connectionId: null });
    const changed = set(
      waitAblyPayloadLoopUntil$,
      {
        scope: "member",
        topic: "connector:changed",
        loopCommand$: onActiveConnectorChanged$,
      },
      waitSignal,
    );
    const wait =
      authWindow === null
        ? changed
        : Promise.race([
            changed,
            waitForOAuthAuthCodePopupClosed(authWindow, waitSignal),
          ]);
    let connectionId: string | null = null;
    const outcome = await wait.finally(() => {
      const active = get(activeAuthorization$);
      if (active?.attempt === attempt) {
        connectionId = active.connectionId;
        set(activeAuthorization$, null);
        set(resetOAuthAuthCodeWaitSignal$, signal);
      }
    });
    signal.throwIfAborted();
    // The popup may close before the change notification arrives.
    if (outcome === "popupClosed" && connectionId === null) {
      return await readConnectorOAuthCompletion(
        get(apiClient$),
        { kind: "builtin", connectorSlug: attempt.connectorSlug },
        attempt.account,
        attempt.oauthAttemptId,
        signal,
      );
    }
    return connectionId;
  },
);

// ---------------------------------------------------------------------------
// Connect command
// ---------------------------------------------------------------------------

interface BrowserGrantParams {
  readonly connectorSlug: ConnectorSlug;
  readonly method: PublicConnectorCatalogAuthMethodDetail;
  readonly options: BrowserAuthPostConnectOptions;
}

const startConnectorBrowserAuthorization$ = command(
  async (
    { get, set },
    args: BrowserGrantParams,
    beforePrompt: () => void,
    signal: AbortSignal,
  ) => {
    if (!isBrowserAuthGrantKind(args.method.grantKind)) {
      throw new Error(
        `${args.connectorSlug}/${args.method.id} does not support browser authorization`,
      );
    }
    const options = await set(
      resolveConnectorPostConnectOptions$,
      args.connectorSlug,
      args.options,
      beforePrompt,
      signal,
    );
    signal.throwIfAborted();
    if (!options) {
      return null;
    }
    const body = {
      account: options.account,
      authMethod: args.method.id,
      completion: { mode: "web" as const },
    };
    const request = {
      params: { connectorSlug: args.connectorSlug },
      extraHeaders: connectorStartHeaders(),
      body,
    };
    if (args.method.grantKind === "automatic") {
      const result = await accept(
        get(apiClient$)(builtinConnectorAutomaticContract, {
          apiBase: "api",
        }).start({ ...request, fetchOptions: { signal } }),
        [200],
      );
      signal.throwIfAborted();
      return {
        options,
        body: builtinConnectorAutomaticResponseSchema.parse(result.body),
      };
    }
    if (args.method.grantKind === "openid-auth") {
      const result = await accept(
        get(apiClient$)(builtinConnectorOpenIdStartContract, {
          apiBase: "api",
        }).start({ ...request, fetchOptions: { signal } }),
        [200],
      );
      signal.throwIfAborted();
      return { options, body: result.body };
    }
    const result = await accept(
      get(apiClient$)(builtinConnectorOauthStartContract).start({
        ...request,
        fetchOptions: { signal },
        body: { ...body, callbackTarget: "app" },
      }),
      [200],
    );
    signal.throwIfAborted();
    return { options, body: result.body };
  },
);

function builtinAuthorizationWindowRequest(
  redirect: {
    readonly label: string;
    readonly icon: PublicConnectorCatalogIcon;
  },
  standalone: boolean,
  details: Pick<AuthorizationWindowRequest, "reconnect" | "account" | "url">,
): AuthorizationWindowRequest {
  return {
    connector: { kind: "builtin", label: redirect.label, icon: redirect.icon },
    standalone,
    ...details,
  };
}

function openBuiltinAuthorizationWindow(
  redirect: Parameters<typeof connectorRedirectingPath>[0],
  standalone: boolean,
) {
  const opened = openIsolatedWindow(authorizationWindowFeatures(standalone));
  if (opened.kind === "opened") {
    opened.window.location.href = new URL(
      connectorRedirectingPath(redirect),
      window.location.origin,
    ).href;
  }
  return opened;
}

const reviewRecoveryAccount$ = command(
  async (
    { set },
    { connectorSlug, method, options }: BrowserGrantParams,
    redirect: Parameters<typeof connectorRedirectingPath>[0],
    beforePrompt: () => void,
    signal: AbortSignal,
  ) => {
    const { recoveryConnector, account } = options;
    if (!recoveryConnector || account.intent !== "reconnect") {
      return null;
    }
    const selected = await set(
      readConnectorAccount$,
      {
        target: { kind: "builtin", connectorSlug },
        connectionId: account.connectionId,
      },
      signal,
    );
    if (
      selected.id !== account.connectionId ||
      selected.authMethod !== method.id
    ) {
      throw new ConnectorConnectionError(
        i18n.t(($) => {
          return $.connectors.accounts.setupUnavailable;
        }),
      );
    }
    const review = withMemberAccount(recoveryConnector, selected);
    if (!review.scopeDiff$ && !review.connectNotice) {
      return { account: selected };
    }
    beforePrompt();
    const outcome = await set(
      requestAuthorizationWindow$,
      {
        ...builtinAuthorizationWindowRequest(redirect, isStandaloneMode(), {
          reconnect: true,
          account: selected,
          url: new URL(
            connectorRedirectingPath(redirect),
            window.location.origin,
          ).href,
        }),
        review,
      },
      signal,
    );
    return { account: selected, outcome };
  },
);

const launchBuiltinConnectorAuthorization$ = command(
  async ({ get, set }, args: BrowserGrantParams, signal: AbortSignal) => {
    const { connectorSlug } = args;
    const standalone = isStandaloneMode();
    const desktop = window.okouDesktop?.connector;
    const redirect = {
      connectorSlug,
      label: args.options.connectorLabel ?? connectorSlug,
      icon: args.options.connectorIcon,
    };
    // Open synchronously in the user gesture. An identity prompt renders on
    // this page, so when one is expected the window waits for a click in the
    // dialog that follows it instead.
    const initial =
      desktop ||
      get(reverificationExpected$) ||
      (args.options.account.intent === "reconnect" &&
        args.options.recoveryConnector?.connectNotice)
        ? null
        : openBuiltinAuthorizationWindow(redirect, standalone);
    // Only an installed PWA can continue in-page after a blocked popup.
    // Otherwise offer the same authorization from a fresh click.
    let useSameTab = standalone && initial?.kind === "blocked";
    let authWindow = initial?.kind === "opened" ? initial.window : null;
    const closeWindow = () => {
      authWindow?.close();
    };
    signal.addEventListener("abort", closeWindow, { once: true });
    const beforePrompt = () => {
      closeWindow();
      authWindow = null;
      useSameTab = false;
    };

    let handedOff = false;
    const launch = async () => {
      const recovery = args.options.recoveryConnector
        ? await set(
            reviewRecoveryAccount$,
            args,
            redirect,
            beforePrompt,
            signal,
          )
        : null;
      signal.throwIfAborted();
      const reviewed = recovery?.outcome;
      if (reviewed) {
        if (
          reviewed.kind === "dismissed" ||
          (reviewed.kind === "blocked" && !standalone)
        ) {
          return null;
        }
        authWindow = reviewed.kind === "opened" ? reviewed.window : null;
        useSameTab = reviewed.kind === "blocked";
      }
      const started = await set(
        startConnectorBrowserAuthorization$,
        args,
        beforePrompt,
        signal,
      );
      signal.throwIfAborted();
      if (!started) {
        return null;
      }
      const { options, body } = started;
      if (("result" in body && body.result === "connected") || desktop) {
        signal.removeEventListener("abort", closeWindow);
        closeWindow();
      } else if (authWindow) {
        authWindow.location.href = body.authorizationUrl;
      } else if (useSameTab) {
        window.location.href = body.authorizationUrl;
      } else {
        const outcome = await set(
          requestAuthorizationWindow$,
          builtinAuthorizationWindowRequest(redirect, standalone, {
            reconnect: options.account.intent === "reconnect",
            account: args.options.displayAccount ?? recovery?.account ?? null,
            url: body.authorizationUrl,
          }),
          signal,
        );
        if (outcome.kind === "opened") {
          authWindow = outcome.window;
        } else if (outcome.kind === "blocked" && standalone) {
          window.location.href = body.authorizationUrl;
        } else {
          return null;
        }
      }
      handedOff = true;
      return { options, body, authWindow };
    };
    return await launch().finally(() => {
      if (authWindow && !handedOff) {
        if (signal.aborted) {
          closeWindow();
        } else {
          signal.removeEventListener("abort", closeWindow);
          authWindow.location.href = connectorRedirectingPath({
            ...redirect,
            status: "error",
          });
        }
      }
    });
  },
);

export const connectBuiltinConnectorOAuthAuthCode$ = command(
  async (
    { get, set },
    args: BrowserGrantParams,
    parentSignal: AbortSignal,
  ): Promise<ConfirmedConnectorConnection | false> => {
    const { connectorSlug, method } = args;
    const signal = set(resetBuiltinConnectorConnectionSignal$, parentSignal);
    signal.throwIfAborted();
    const launched = await set(
      launchBuiltinConnectorAuthorization$,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (!launched) {
      return false;
    }
    const { options, body, authWindow } = launched;

    let connectionId: string | null;
    if ("result" in body && body.result === "connected") {
      connectionId = body.connectionId;
    } else if (window.okouDesktop?.connector) {
      connectionId = await authorizeDesktopConnector(
        get(apiClient$),
        body,
        { kind: "builtin", connectorSlug },
        options.account,
        signal,
      );
    } else {
      connectionId = await set(
        waitForConnectorAuthorization$,
        {
          connectorSlug,
          account: options.account,
          oauthAttemptId: body.oauthAttemptId,
        },
        authWindow,
        signal,
      );
    }
    signal.throwIfAborted();
    if (
      connectionId === null ||
      !(await readCompletedBuiltinConnectorAccount(
        get(apiClient$),
        connectorSlug,
        connectionId,
        options.account,
        signal,
      ))
    ) {
      return false;
    }
    signal.throwIfAborted();
    if (
      options.useDefaultConnectorProjection &&
      !(await isConnectedDefaultBuiltinAccount(
        get(apiClient$),
        connectorSlug,
        { connectionId, authMethod: method.id },
        signal,
      ))
    ) {
      return false;
    }
    set(internalSelectedConnectorSlug$, null);
    return { connectionId, attemptSignal: signal };
  },
);

/** The calling card has already resolved both the account and a single input-free method. */
export const connectBuiltinDirectly$ = command(
  (
    { set },
    connector: PlatformConnectorCatalogConnectItem,
    direct: ConnectorStatusDirectConnectMethod,
    accountOptions: PostConnectOptions,
    signal: AbortSignal,
  ) => {
    const options = { ...accountOptions, connectorLabel: connector.label };
    const connectorSlug = connector.slug;
    return direct.kind === "browser-auth"
      ? set(
          connectBuiltinConnectorOAuthAuthCode$,
          {
            connectorSlug,
            method: direct.authMethod,
            options: {
              ...options,
              connectorIcon: connector.icon,
              displayAccount: connector.connection ?? undefined,
            },
          },
          signal,
        )
      : set(
          connectBuiltinConnectorNoAuth$,
          { connectorSlug, authMethod: direct.authMethod, options },
          signal,
        );
  },
);
