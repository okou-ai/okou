import type { ApiErrorResponse } from "@okouai/api-contracts/contracts/errors";
import {
  reverificationExpected$,
  reverify$,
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
import {
  normalizeConnectorIcon,
  type ConnectorIconError,
} from "../../../lib/normalize-connector-icon.ts";

import { toast } from "@okouai/ui/components/ui/sonner";

import {
  CUSTOM_CONNECTOR_AUTOMATIC_OAUTH_ERROR_CODES,
  isIntegrationManagedCustomConnector,
  customConnectorListResponseSchema,
  customConnectorResponseSchema,
  setCustomConnectorValuesResponseSchema,
  startCustomConnectorOAuth2ResponseSchema,
  customConnectorManagedStatusSchema,
} from "@okouai/api-contracts/validators/custom-connectors";
import type {
  CreateCustomConnectorBody,
  CustomConnectorValueInput,
  UpdateCustomConnectorBody,
  CustomConnectorResponse,
} from "@okouai/api-contracts/contracts/custom-connectors";
import {
  customConnectorByIdContract,
  customConnectorOAuth2Contract,
  customConnectorValuesContract,
  customConnectorsContract,
} from "@okouai/api-contracts/client/custom-connectors";
import { IN_VITEST } from "../../../env.ts";
import { i18n } from "../../../i18n/index.ts";
import { accept } from "../../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../../api-client.ts";
import { reloadUserConnectedConnectors$ } from "../connector-overview.ts";
import { customConnectorAccountProjectionVersion$ } from "../connector-account-projection.ts";
import { resetSignal, waitLoopUntil } from "../../utils.ts";
import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import type { PlatformConnectorAccountMutationIntent } from "../../connector-domain.ts";
import {
  resolveCustomConnectorAccountMutation,
  readConnectorOAuthCompletion,
  readConnectorAccountCompletion,
} from "./connector-accounts.ts";
import type { ConfirmedConnectorConnection } from "./connectors.ts";
import type {
  CustomConnectorAccountMutationIntent,
  CustomConnectorAccountMutationOptions,
} from "./connector-account-dialogs.ts";
import { showCreatedDirectoryConnector$ } from "./connector-directory-route.ts";
import {
  replaceSearchParams$,
  searchParams$,
  sidebarSection$,
} from "../../route.ts";

const internalReload$ = state(0);
export function canEditCustomConnector(connector: CustomConnectorResponse) {
  return (
    connector.access?.owner === true || connector.access?.mode === "editor"
  );
}

export type CustomConnectorAuthMethodType =
  "none" | "api" | "automatic" | "oauth2";

/**
 * List of org custom connectors with canonical connection status.
 * Cache-busted by `reloadCustomConnectors$`.
 */
export const customConnectors$ = computed(
  async (get): Promise<CustomConnectorResponse[]> => {
    get(internalReload$);
    get(customConnectorAccountProjectionVersion$);
    const createClient = get(apiClient$);
    const client = createClient(customConnectorsContract);
    const result = await accept(client.list(), [200]);
    return customConnectorListResponseSchema.parse(result.body).connectors;
  },
);

const bumpReload$ = command(({ set }) => {
  set(internalReload$, (v) => {
    return v + 1;
  });
  set(reloadUserConnectedConnectors$);
});

async function readCustomConnectorCompletion(
  createClient: ApiClientFactory,
  connector: CustomConnectorResponse | undefined,
  customConnectorId: string,
  connectionId: string,
  signal: AbortSignal,
): Promise<boolean> {
  signal.throwIfAborted();
  if (connector && isIntegrationManagedCustomConnector(connector)) {
    const status = customConnectorManagedStatusSchema.parse(connector);
    if (
      status.connected &&
      status.connectedAccountId?.toLowerCase() !== connectionId.toLowerCase()
    ) {
      throw new Error("Connector account response identity mismatch.");
    }
    return status.connected;
  }
  return await readConnectorAccountCompletion(
    createClient,
    { kind: "custom", customConnectorId },
    connectionId,
    signal,
  );
}

const finishCustomConnectorMutation$ = command(
  (
    { get, set },
    args: {
      readonly dialog: DialogState;
      readonly toastMessage: string;
      readonly saved?: CustomConnectorResponse;
      readonly form?: CustomConnectorCreateForm;
    },
  ) => {
    set(bumpReload$);
    toast.success(args.toastMessage);
    if (get(internalDialog$) !== args.dialog) {
      return;
    }
    const current = get(internalCreateForm$);
    if (args.form && current !== args.form) {
      // A subsequent save must update the connector just created, while
      // keeping edits made during the request in the form.
      if (args.saved && args.saved.kind === current.kind) {
        set(internalEditConfirmation$, null);
        set(internalDialog$, { kind: "edit", connector: args.saved });
      }
      return;
    }
    set(closeCustomConnectorDialog$);
    if (
      args.dialog.kind === "create" &&
      args.dialog.origin === "directory" &&
      args.saved
    ) {
      set(showCreatedDirectoryConnector$, args.saved.id);
    }
  },
);

const internalInvalidPrefix$ = state(false);
export const customConnectorInvalidPrefix$ = computed((get) => {
  return get(internalInvalidPrefix$);
});

const handleConnectorBadRequest$ = command(
  async (
    { get, set },
    result: { readonly status: 400; readonly body: ApiErrorResponse },
    dialog: DialogState,
    prefixes: string,
    signal: AbortSignal,
  ): Promise<null> => {
    // Other validation failures share BAD_REQUEST and still need the normal error path.
    if (
      result.body.error.code !== "BAD_REQUEST" ||
      !result.body.error.message.startsWith("Invalid prefix URL: ")
    ) {
      return await accept(Promise.resolve(result), [200, 201], signal);
    }
    if (
      get(internalDialog$) === dialog &&
      get(internalCreateForm$).prefixesRaw === prefixes
    ) {
      set(internalEditConfirmation$, null);
      set(internalInvalidPrefix$, true);
    }
    return null;
  },
);

export const createCustomConnector$ = command(
  async (
    { get, set },
    body: CreateCustomConnectorBody,
    signal: AbortSignal,
  ): Promise<CustomConnectorResponse | null> => {
    const dialog = get(internalDialog$);
    const form = get(internalCreateForm$);
    const prefixes = form.prefixesRaw;
    const result = await accept(
      get(apiClient$)(customConnectorsContract).create({
        body,
        fetchOptions: { signal },
      }),
      [201, 400],
      signal,
    );
    signal.throwIfAborted();
    if (result.status === 400) {
      return set(handleConnectorBadRequest$, result, dialog, prefixes, signal);
    }
    const connector = customConnectorResponseSchema.parse(result.body);
    set(finishCustomConnectorMutation$, {
      dialog,
      form,
      toastMessage: i18n.t(
        ($) => {
          return $.connectors.custom.toasts.created;
        },
        { connector: connector.displayName },
      ),
      saved: connector,
    });
    return connector;
  },
);

export const updateCustomConnector$ = command(
  async (
    { get, set },
    args: {
      readonly id: string;
      readonly body: UpdateCustomConnectorBody;
    },
    signal: AbortSignal,
  ): Promise<CustomConnectorResponse | null> => {
    const dialog = get(internalDialog$);
    const form = get(internalCreateForm$);
    const prefixes = form.prefixesRaw;
    const result = await accept(
      get(apiClient$)(customConnectorByIdContract).update({
        params: { id: args.id },
        body: args.body,
        fetchOptions: { signal },
      }),
      [200, 400],
      signal,
    );
    signal.throwIfAborted();
    if (result.status === 400) {
      return set(handleConnectorBadRequest$, result, dialog, prefixes, signal);
    }
    const connector = customConnectorResponseSchema.parse(result.body);
    set(finishCustomConnectorMutation$, {
      dialog,
      form,
      saved: connector,
      toastMessage: i18n.t(
        ($) => {
          return $.connectors.custom.toasts.updated;
        },
        { connector: connector.displayName },
      ),
    });
    return connector;
  },
);

export const deleteCustomConnector$ = command(
  async ({ get, set }, id: string, signal: AbortSignal): Promise<void> => {
    const dialog = get(internalDialog$);
    await accept(
      get(apiClient$)(customConnectorByIdContract).delete({
        params: { id },
        fetchOptions: { signal },
      }),
      [204],
    );
    signal.throwIfAborted();
    set(finishCustomConnectorMutation$, {
      dialog,
      toastMessage: i18n.t(($) => {
        return $.connectors.custom.toasts.deleted;
      }),
    });
  },
);

const setCustomConnectorValues$ = command(
  async (
    { get, set },
    args: {
      readonly id: string;
      readonly values: readonly CustomConnectorValueInput[];
      readonly account: PlatformConnectorAccountMutationIntent;
    },
    signal: AbortSignal,
  ): Promise<ConfirmedConnectorConnection | false> => {
    if (!(await set(reverify$, signal))) {
      return false;
    }
    const createClient = get(apiClient$);
    const client = createClient(customConnectorValuesContract);
    const result = await accept(
      client.set({
        params: { id: args.id },
        body: {
          account: args.account,
          values: [...args.values],
        },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    const connector = setCustomConnectorValuesResponseSchema.parse(result.body);
    set(bumpReload$);
    const connectionId = completedCustomConnectorAccountId(
      connector,
      args.account,
    );
    const connected = await readCustomConnectorCompletion(
      createClient,
      connector,
      args.id,
      connectionId,
      signal,
    );
    if (!connected) {
      return false;
    }
    signal.throwIfAborted();
    toast.success(
      i18n.t(($) => {
        return $.connectors.custom.toasts.connected;
      }),
    );
    return { connectionId, attemptSignal: signal };
  },
);

interface CustomConnectorAuthorizationArgs {
  readonly id: string;
  readonly account: CustomConnectorAccountMutationIntent;
  /** Names the account if the authorization window waits for a click. */
  readonly displayAccount?: AuthorizationWindowAccount;
}

function openCustomConnectorAuthorizationWindow() {
  const opened = openIsolatedWindow(authorizationWindowFeatures(false));
  return opened.kind === "opened" ? opened.window : null;
}

async function waitForCustomConnectorAuthorizationWindow(
  authWindow: Window,
  signal: AbortSignal,
) {
  await waitLoopUntil(
    () => {
      return authWindow.closed;
    },
    IN_VITEST ? 10 : 250,
    signal,
  );
  signal.throwIfAborted();
}

function completedCustomConnectorAccountId(
  receipt: {
    readonly connectionId: string;
  },
  account: PlatformConnectorAccountMutationIntent,
) {
  const connectionId = receipt.connectionId;
  if (account.intent === "reconnect" && connectionId !== account.connectionId) {
    throw new Error("Connector account response identity mismatch.");
  }
  return connectionId;
}

async function startCustomConnectorOAuth(
  createClient: ApiClientFactory,
  id: string,
  account: ConnectorAccountMutationIntent,
  signal: AbortSignal,
) {
  const result = await accept(
    createClient(customConnectorOAuth2Contract, {
      apiBase: "api",
    }).start({
      params: { id },
      extraHeaders: connectorStartHeaders(),
      body: { account, completion: { mode: "web" } },
      fetchOptions: { signal },
    }),
    [200],
    signal,
    {
      expectedErrors: {
        400: Object.values(CUSTOM_CONNECTOR_AUTOMATIC_OAUTH_ERROR_CODES).filter(
          (code) => {
            return (
              code !==
              CUSTOM_CONNECTOR_AUTOMATIC_OAUTH_ERROR_CODES.PROVIDER_UNAVAILABLE
            );
          },
        ),
        502: [
          CUSTOM_CONNECTOR_AUTOMATIC_OAUTH_ERROR_CODES.PROVIDER_UNAVAILABLE,
        ],
      },
    },
  );
  return startCustomConnectorOAuth2ResponseSchema.parse(result.body);
}

/** Resolves null when the user dismisses the dialog or the browser refuses the window. */
const requestCustomConnectorAuthorizationWindow$ = command(
  async (
    { get, set },
    request: Pick<
      AuthorizationWindowRequest,
      "reconnect" | "account" | "url"
    > & {
      readonly id: string;
    },
    signal: AbortSignal,
  ): Promise<Window | null> => {
    const connector = (await get(customConnectors$)).find((candidate) => {
      return candidate.id === request.id;
    });
    signal.throwIfAborted();
    if (!connector) {
      throw new Error("This connector is no longer available.");
    }
    const outcome = await set(
      requestAuthorizationWindow$,
      {
        connector: {
          kind: "custom",
          id: connector.id,
          label: connector.displayName,
          iconDataUrl: connector.iconDataUrl ?? null,
        },
        reconnect: request.reconnect,
        account: request.account,
        url: request.url,
        standalone: false,
      },
      signal,
    );
    return outcome.kind === "opened" ? outcome.window : null;
  },
);

const launchCustomConnectorAuthorization$ = command(
  async (
    { get, set },
    args: CustomConnectorAuthorizationArgs,
    signal: AbortSignal,
  ) => {
    // Open synchronously in the user gesture. An identity prompt renders on
    // this page, so when one is expected the window waits for a click in the
    // dialog that follows it instead.
    let authWindow =
      window.okouDesktop?.connector || get(reverificationExpected$)
        ? null
        : openCustomConnectorAuthorizationWindow();
    const closeWindow = () => {
      authWindow?.close();
    };
    signal.addEventListener("abort", closeWindow, { once: true });
    let navigated = false;
    const launch = async () => {
      const createClient = get(apiClient$);
      const account = await resolveCustomConnectorAccountMutation(
        createClient,
        args.id,
        args.account,
        signal,
      );
      signal.throwIfAborted();
      const verified = await set(
        reverifyWithPrompt$,
        () => {
          closeWindow();
          authWindow = null;
        },
        signal,
      );
      if (!verified) {
        return { kind: "dismissed" as const };
      }
      const startResult = await startCustomConnectorOAuth(
        createClient,
        args.id,
        account,
        signal,
      );
      signal.throwIfAborted();
      if (startResult.result === "connected") {
        return { kind: "connected" as const, startResult, account };
      }
      if (window.okouDesktop?.connector) {
        return { kind: "desktop" as const, startResult, account };
      }
      if (authWindow) {
        authWindow.location.href = startResult.authorizationUrl;
        navigated = true;
        return {
          kind: "authorization" as const,
          startResult,
          account,
          authWindow,
        };
      }
      const opened = await set(
        requestCustomConnectorAuthorizationWindow$,
        {
          id: args.id,
          reconnect: account.intent === "reconnect",
          account: args.displayAccount ?? null,
          url: startResult.authorizationUrl,
        },
        signal,
      );
      if (!opened) {
        return { kind: "dismissed" as const };
      }
      authWindow = opened;
      navigated = true;
      return {
        kind: "authorization" as const,
        startResult,
        account,
        authWindow: opened,
      };
    };
    return await launch().finally(() => {
      if (!navigated) {
        closeWindow();
      }
    });
  },
);

const authorizeCustomConnector$ = command(
  async (
    { get, set },
    args: CustomConnectorAuthorizationArgs,
    signal: AbortSignal,
  ): Promise<ConfirmedConnectorConnection | false> => {
    const launched = await set(
      launchCustomConnectorAuthorization$,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (launched.kind === "dismissed") {
      return false;
    }
    const { account } = launched;
    let connector: CustomConnectorResponse | undefined;
    let connectionId: string | null;
    if (launched.kind === "connected") {
      connector = launched.startResult.connector;
      connectionId = completedCustomConnectorAccountId(
        launched.startResult,
        account,
      );
      set(bumpReload$);
    } else {
      const target = { kind: "custom" as const, customConnectorId: args.id };
      if (launched.kind === "desktop") {
        connectionId = await authorizeDesktopConnector(
          get(apiClient$),
          launched.startResult,
          target,
          account,
          signal,
        );
        signal.throwIfAborted();
        if (connectionId === null) {
          return false;
        }
      } else {
        await waitForCustomConnectorAuthorizationWindow(
          launched.authWindow,
          signal,
        );
        connectionId = await readConnectorOAuthCompletion(
          get(apiClient$),
          target,
          account,
          launched.startResult.oauthAttemptId,
          signal,
        );
        signal.throwIfAborted();
      }
      set(bumpReload$);
      const connectors = await get(customConnectors$);
      signal.throwIfAborted();
      connector = connectors.find((candidate) => {
        return candidate.id === args.id;
      });
      if (connectionId === null) {
        return false;
      }
    }
    const connected = await readCustomConnectorCompletion(
      get(apiClient$),
      connector,
      args.id,
      connectionId,
      signal,
    );
    signal.throwIfAborted();
    return connected ? { connectionId, attemptSignal: signal } : false;
  },
);

// A new inline authorization supersedes another card. A dialog submission
// owns a separate lifetime. Explicit cancellation stops both.
const resetCustomConnectorAuthorizationSignal$ = resetSignal();
const resetCustomConnectorConnectionSignal$ = resetSignal();

export function canConnectCustomDirectly(connector: CustomConnectorResponse) {
  return (
    connector.authMode === "oauth" ||
    connector.authMode === "automatic" ||
    (connector.authMode === "none" && connector.fields.length === 0)
  );
}

export const connectCustomConnectorDirectly$ = command(
  (
    { set },
    args: Omit<CustomConnectorAuthorizationArgs, "id"> & {
      readonly connector: CustomConnectorResponse;
    },
    parentSignal: AbortSignal,
  ) => {
    if (args.connector.authMode === "none") {
      return set(
        submitCustomConnectorConnection$,
        {
          connector: args.connector,
          accountOptions: { account: args.account },
          values: [],
        },
        parentSignal,
      );
    }
    const signal = set(resetCustomConnectorAuthorizationSignal$, parentSignal);
    return set(
      authorizeCustomConnector$,
      { ...args, id: args.connector.id },
      signal,
    );
  },
);

export const cancelCustomConnectorConnection$ = command(({ set }) => {
  set(resetCustomConnectorAuthorizationSignal$);
  set(resetCustomConnectorConnectionSignal$);
  set(resetCustomConnectorConnectInput$);
});

export const submitCustomConnectorConnection$ = command(
  async (
    { get, set },
    args: {
      readonly connector: CustomConnectorResponse;
      readonly values: readonly CustomConnectorValueInput[];
      readonly accountOptions: CustomConnectorAccountMutationOptions;
    },
    parentSignal: AbortSignal,
  ) => {
    const signal = set(resetCustomConnectorConnectionSignal$, parentSignal);
    const { id, authMode } = args.connector;
    if (authMode === "oauth" || authMode === "automatic") {
      return await set(
        authorizeCustomConnector$,
        { id, account: args.accountOptions.account },
        signal,
      );
    }
    const account = await resolveCustomConnectorAccountMutation(
      get(apiClient$),
      id,
      args.accountOptions.account,
      signal,
    );
    signal.throwIfAborted();
    return await set(
      setCustomConnectorValues$,
      { id, values: args.values, account },
      signal,
    );
  },
);

// ---------------------------------------------------------------------------
// Settings page dialog state — tracks which dialog is open.
// ---------------------------------------------------------------------------

type DialogState =
  | { kind: "none" }
  | { kind: "create"; origin: "directory" | "workspace" }
  | { kind: "edit"; connector: CustomConnectorResponse }
  | { kind: "share"; connector: CustomConnectorResponse; mode: AccessMode }
  | { kind: "delete"; connector: CustomConnectorResponse };

type AccessMode = NonNullable<CustomConnectorResponse["access"]>["mode"];
const internalDialog$ = state<DialogState>({ kind: "none" });
export const openCustomConnectorShare$ = command(
  ({ set }, connector: CustomConnectorResponse) => {
    if (connector.access?.owner) {
      set(internalDialog$, {
        kind: "share",
        connector,
        mode: connector.access.mode,
      });
    }
  },
);
export const changeCustomConnectorAccess$ = command(
  ({ get, set }, mode: AccessMode) => {
    const dialog = get(internalDialog$);
    if (dialog.kind === "share" && dialog.connector.access?.owner) {
      set(internalDialog$, { ...dialog, mode });
    }
  },
);
export const saveCustomConnectorAccess$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const dialog = get(internalDialog$);
    if (
      dialog.kind !== "share" ||
      !dialog.connector.access?.owner ||
      dialog.connector.access.mode === dialog.mode
    ) {
      return;
    }
    await accept(
      get(apiClient$)(customConnectorByIdContract).share({
        params: { id: dialog.connector.id },
        body: { mode: dialog.mode },
        fetchOptions: { signal },
      }),
      [204],
    );
    signal.throwIfAborted();
    set(finishCustomConnectorMutation$, {
      dialog,
      toastMessage: i18n.t(($) => {
        return $.connectors.custom.sharing.saved;
      }),
    });
  },
);
const internalEditConfirmation$ = state<{
  readonly connector: CustomConnectorResponse;
  readonly body: UpdateCustomConnectorBody;
} | null>(null);

export const customConnectorDialog$ = computed((get) => {
  return get(internalDialog$);
});
export const customConnectorEditConfirmation$ = computed((get) => {
  return get(internalEditConfirmation$);
});
const resetIconSelection$ = resetSignal();

const openCustomConnectorFormDialog$ = command(
  (
    { set },
    dialog: Extract<DialogState, { kind: "create" | "edit" }>,
    form: CustomConnectorCreateForm,
  ) => {
    set(resetIconSelection$);
    set(internalInvalidPrefix$, false);
    set(internalCreateForm$, form);
    set(internalEditConfirmation$, null);
    set(internalDialog$, dialog);
  },
);

export const openCustomConnectorCreateDialog$ = command(
  ({ set }, origin: "directory" | "workspace" = "directory") => {
    set(
      openCustomConnectorFormDialog$,
      { kind: "create", origin },
      CREATE_FORM_DEFAULTS,
    );
  },
);
export const openCustomConnectorEditDialog$ = command(
  ({ set }, connector: CustomConnectorResponse) => {
    set(
      openCustomConnectorFormDialog$,
      { kind: "edit", connector },
      createFormFromConnector(connector),
    );
  },
);
export const openCustomConnectorEditConfirmationDialog$ = command(
  (
    { set },
    args: {
      readonly connector: CustomConnectorResponse;
      readonly body: UpdateCustomConnectorBody;
    },
  ) => {
    set(internalEditConfirmation$, args);
  },
);
export const closeCustomConnectorEditConfirmationDialog$ = command(
  ({ set }) => {
    set(internalEditConfirmation$, null);
  },
);
export const openCustomConnectorDeleteDialog$ = command(
  ({ set }, connector: CustomConnectorResponse) => {
    set(internalDialog$, { kind: "delete", connector });
  },
);
export const closeCustomConnectorDialog$ = command(({ get, set }) => {
  set(resetIconSelection$);
  set(internalEditConfirmation$, null);
  set(internalCreateForm$, CREATE_FORM_DEFAULTS);
  set(internalDialog$, { kind: "none" });
  const params = get(searchParams$);
  if (params.has("editCustomConnector")) {
    const next = new URLSearchParams(params);
    next.delete("editCustomConnector");
    set(replaceSearchParams$, next);
  }
});

export const openLinkedCustomConnector$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const params = get(searchParams$);
    const id = params.get("editCustomConnector");
    if (
      !id ||
      (params.get("scope") !== "custom" &&
        get(sidebarSection$) !== "connectors")
    ) {
      return;
    }
    const dialog = get(internalDialog$);
    const connectors = await get(customConnectors$);
    signal.throwIfAborted();
    if (
      get(internalDialog$) !== dialog ||
      get(searchParams$).get("editCustomConnector") !== id
    ) {
      return;
    }
    const connector = connectors.find((item) => {
      return item.id === id;
    });
    if (connector && canEditCustomConnector(connector)) {
      set(openCustomConnectorEditDialog$, connector);
    } else {
      toast.error(
        i18n.t(($) => {
          return $.connectors.custom.toasts.connectorMissing;
        }),
      );
    }
  },
);

// ---------------------------------------------------------------------------
// Create form state
// ---------------------------------------------------------------------------

export type CustomConnectorInjectionTarget = "header" | "query";

export interface CustomConnectorInjectionDraft {
  readonly id: string;
  readonly target: CustomConnectorInjectionTarget;
  readonly name: string;
  readonly valueTemplate: string;
}

export interface CustomConnectorCreateForm {
  kind: CustomConnectorResponse["kind"];
  displayName: string;
  iconDataUrl: string;
  prefixesRaw: string;
  mcpEndpoint: string;
  injections: readonly CustomConnectorInjectionDraft[];
  authMethodType: CustomConnectorAuthMethodType | null;
  oauthAuthorizationUrl: string;
  oauthTokenUrl: string;
  oauthScopesRaw: string;
  oauthClientAuthentication:
    "none" | "client_secret_basic" | "client_secret_post";
  oauthPkceMethod: "none" | "S256";
  oauthResource: string;
  oauthAudience: string;
  oauthAccessType: string;
  oauthPrompt: string;
  oauthClientId: string;
  oauthClientSecret: string;
}

type CustomConnectorOAuthCreateForm = Pick<
  CustomConnectorCreateForm,
  | "oauthAuthorizationUrl"
  | "oauthTokenUrl"
  | "oauthScopesRaw"
  | "oauthClientAuthentication"
  | "oauthPkceMethod"
  | "oauthResource"
  | "oauthAudience"
  | "oauthAccessType"
  | "oauthPrompt"
  | "oauthClientId"
  | "oauthClientSecret"
>;

const OAUTH_CREATE_FORM_DEFAULTS = {
  oauthAuthorizationUrl: "",
  oauthTokenUrl: "",
  oauthScopesRaw: "",
  oauthClientAuthentication: "client_secret_post",
  oauthPkceMethod: "S256",
  oauthResource: "",
  oauthAudience: "",
  oauthAccessType: "",
  oauthPrompt: "",
  oauthClientId: "",
  oauthClientSecret: "",
} as const satisfies CustomConnectorOAuthCreateForm;

const DEFAULT_HEADER_INJECTION = {
  id: "injection-0",
  target: "header",
  name: "Authorization",
  valueTemplate: "Bearer {{secret}}",
} as const satisfies CustomConnectorInjectionDraft;

const DEFAULT_QUERY_INJECTION_NAME = "api_key";
const DEFAULT_QUERY_INJECTION_TEMPLATE = "{{secret}}";
const SECRET_TEMPLATE_PLACEHOLDER_RE = /\{\{\s*secrets\.secret\s*\}\}/gu;

const CREATE_FORM_DEFAULTS = {
  kind: "http",
  displayName: "",
  iconDataUrl: "",
  prefixesRaw: "",
  mcpEndpoint: "",
  injections: [DEFAULT_HEADER_INJECTION],
  authMethodType: null,
  ...OAUTH_CREATE_FORM_DEFAULTS,
} as const satisfies CustomConnectorCreateForm;

const AUTH_METHOD_TYPE_BY_MODE = {
  none: "none",
  automatic: "automatic",
  oauth: "oauth2",
  manual: "api",
} as const satisfies Record<
  CustomConnectorResponse["authMode"],
  CustomConnectorAuthMethodType
>;

function oauthCreateFormFromConnector(
  connector: CustomConnectorResponse,
): CustomConnectorOAuthCreateForm {
  const oauthConfig = connector.oauthConfig;
  if (!oauthConfig) {
    return { ...OAUTH_CREATE_FORM_DEFAULTS };
  }
  const authorizationParams = oauthConfig.authorizationParams;
  return {
    oauthAuthorizationUrl: oauthConfig.authorizationUrl,
    oauthTokenUrl: oauthConfig.tokenUrl,
    oauthScopesRaw: oauthConfig.scopes.join("\n"),
    oauthClientAuthentication: oauthConfig.tokenEndpointAuthMethod,
    oauthPkceMethod: oauthConfig.pkceMethod,
    oauthResource: authorizationParams.resource ?? "",
    oauthAudience: authorizationParams.audience ?? "",
    oauthAccessType: authorizationParams.access_type ?? "",
    oauthPrompt: authorizationParams.prompt ?? "",
    oauthClientId: oauthConfig.clientId,
    oauthClientSecret: "",
  };
}

function injectionsFromConnector(
  connector: CustomConnectorResponse,
): readonly CustomConnectorInjectionDraft[] {
  if (connector.authMode !== "manual") {
    return CREATE_FORM_DEFAULTS.injections;
  }
  const headerRows: CustomConnectorInjectionDraft[] =
    connector.headerInjections.map((injection, index) => {
      return {
        id: `header-${index}`,
        target: "header",
        name: injection.name,
        valueTemplate: injection.valueTemplate.replaceAll(
          SECRET_TEMPLATE_PLACEHOLDER_RE,
          "{{secret}}",
        ),
      };
    });
  const queryRows: CustomConnectorInjectionDraft[] =
    connector.queryInjections.map((injection, index) => {
      return {
        id: `query-${index}`,
        target: "query",
        name: injection.name,
        valueTemplate: injection.valueTemplate.replaceAll(
          SECRET_TEMPLATE_PLACEHOLDER_RE,
          "{{secret}}",
        ),
      };
    });
  const combined = [...headerRows, ...queryRows];
  return combined.length > 0 ? combined : CREATE_FORM_DEFAULTS.injections;
}

function createFormFromConnector(
  connector: CustomConnectorResponse,
): CustomConnectorCreateForm {
  return {
    kind: connector.kind,
    displayName: connector.displayName,
    iconDataUrl: connector.iconDataUrl ?? "",
    prefixesRaw:
      connector.kind === "http" ? connector.prefixTemplates.join("\n") : "",
    mcpEndpoint: connector.kind === "mcp" ? connector.endpoint : "",
    injections: injectionsFromConnector(connector),
    authMethodType: AUTH_METHOD_TYPE_BY_MODE[connector.authMode],
    ...oauthCreateFormFromConnector(connector),
  };
}

const internalCreateForm$ =
  state<CustomConnectorCreateForm>(CREATE_FORM_DEFAULTS);
export const customConnectorCreateForm$ = computed((get) => {
  return get(internalCreateForm$);
});
export const selectCustomConnectorIcon$ = command(
  async (
    { get, set },
    file: File | null,
    parentSignal: AbortSignal,
  ): Promise<ConnectorIconError | null> => {
    const signal = set(resetIconSelection$, parentSignal);
    let iconDataUrl = "";
    if (file) {
      const result = await normalizeConnectorIcon(file, signal);
      signal.throwIfAborted();
      if ("error" in result) {
        return result.error;
      }
      iconDataUrl = result.dataUrl;
    }
    set(internalCreateForm$, { ...get(internalCreateForm$), iconDataUrl });
    return null;
  },
);
export const setCustomConnectorCreateField$ = command(
  (
    { get, set },
    field: Exclude<
      keyof CustomConnectorCreateForm,
      "authMethodType" | "kind" | "injections"
    >,
    value: string,
  ) => {
    if (field === "prefixesRaw") {
      set(internalInvalidPrefix$, false);
    }
    const next = { ...get(internalCreateForm$), [field]: value };
    if (field === "oauthClientAuthentication" && value === "none") {
      next.oauthPkceMethod = "S256";
      next.oauthClientSecret = "";
    }
    set(internalCreateForm$, next);
  },
);
export const addCustomConnectorInjection$ = command(({ get, set }) => {
  const form = get(internalCreateForm$);
  const next: CustomConnectorInjectionDraft = {
    id: crypto.randomUUID(),
    target: "header",
    name: "",
    valueTemplate: "",
  };
  set(internalCreateForm$, {
    ...form,
    injections: [...form.injections, next],
  });
});
export const updateCustomConnectorInjection$ = command(
  (
    { get, set },
    args: {
      readonly id: string;
      readonly patch: Partial<
        Pick<CustomConnectorInjectionDraft, "target" | "name" | "valueTemplate">
      >;
    },
  ) => {
    const form = get(internalCreateForm$);
    set(internalCreateForm$, {
      ...form,
      injections: form.injections.map((injection) => {
        if (injection.id !== args.id) {
          return injection;
        }
        const nextTarget = args.patch.target ?? injection.target;
        if (args.patch.target && args.patch.target !== injection.target) {
          if (
            nextTarget === "query" &&
            injection.name === DEFAULT_HEADER_INJECTION.name &&
            injection.valueTemplate === DEFAULT_HEADER_INJECTION.valueTemplate
          ) {
            return {
              ...injection,
              target: nextTarget,
              name: DEFAULT_QUERY_INJECTION_NAME,
              valueTemplate: DEFAULT_QUERY_INJECTION_TEMPLATE,
            };
          }
          if (
            nextTarget === "header" &&
            injection.name === DEFAULT_QUERY_INJECTION_NAME &&
            injection.valueTemplate === DEFAULT_QUERY_INJECTION_TEMPLATE
          ) {
            return {
              ...injection,
              target: nextTarget,
              name: DEFAULT_HEADER_INJECTION.name,
              valueTemplate: DEFAULT_HEADER_INJECTION.valueTemplate,
            };
          }
        }
        return {
          ...injection,
          ...args.patch,
        };
      }),
    });
  },
);
export const removeCustomConnectorInjection$ = command(
  ({ get, set }, id: string) => {
    const form = get(internalCreateForm$);
    if (form.injections.length <= 1) {
      return;
    }
    set(internalCreateForm$, {
      ...form,
      injections: form.injections.filter((injection) => {
        return injection.id !== id;
      }),
    });
  },
);
export const setCustomConnectorCreateKind$ = command(
  ({ get, set }, kind: CustomConnectorResponse["kind"]) => {
    const form = get(internalCreateForm$);
    const authMethodType =
      kind === "mcp" && form.authMethodType === null
        ? "automatic"
        : kind === "http" && form.authMethodType === "automatic"
          ? null
          : form.authMethodType;
    set(internalCreateForm$, { ...form, kind, authMethodType });
  },
);
export const selectCustomConnectorAuthMethod$ = command(
  ({ get, set }, type: CustomConnectorAuthMethodType) => {
    const form = get(internalCreateForm$);
    if (form.authMethodType !== type) {
      set(internalCreateForm$, { ...form, authMethodType: type });
    }
  },
);
// ---------------------------------------------------------------------------
// Connect form state
// ---------------------------------------------------------------------------

export interface CustomConnectorBasicAuthDraft {
  readonly username: string;
  readonly password: string;
}

interface CustomConnectorConnectForm {
  readonly values: Readonly<Record<string, string>>;
  readonly basicAuth: Readonly<Record<string, CustomConnectorBasicAuthDraft>>;
}

const CONNECT_FORM_DEFAULTS = {
  values: {},
  basicAuth: {},
} as const satisfies CustomConnectorConnectForm;

function encodeBasicAuthCredentials(
  username: string,
  password: string,
): string {
  const bytes = new TextEncoder().encode(`${username}:${password}`);
  let binary = "";
  for (const byte of bytes) {
    binary += String.fromCharCode(byte);
  }
  return btoa(binary);
}

const internalConnectForm$ = state<CustomConnectorConnectForm>(
  CONNECT_FORM_DEFAULTS,
);
export const customConnectorConnectForm$ = computed((get) => {
  return get(internalConnectForm$);
});
export const setCustomConnectorConnectField$ = command(
  ({ get, set }, args: { readonly key: string; readonly value: string }) => {
    const form = get(internalConnectForm$);
    const { [args.key]: _clearedBasicAuth, ...remainingBasicAuth } =
      form.basicAuth;
    set(internalConnectForm$, {
      values: { ...form.values, [args.key]: args.value },
      basicAuth: remainingBasicAuth,
    });
  },
);
export const setCustomConnectorBasicAuthField$ = command(
  (
    { get, set },
    args: {
      readonly key: string;
      readonly field: "username" | "password";
      readonly value: string;
    },
  ) => {
    const form = get(internalConnectForm$);
    const current = Object.hasOwn(form.basicAuth, args.key)
      ? form.basicAuth[args.key]
      : undefined;
    const nextDraft: CustomConnectorBasicAuthDraft = {
      username: current?.username ?? "",
      password: current?.password ?? "",
      [args.field]: args.value,
    };
    const encoded =
      nextDraft.username.includes(":") ||
      (nextDraft.username.length === 0 && nextDraft.password.length === 0)
        ? ""
        : encodeBasicAuthCredentials(nextDraft.username, nextDraft.password);
    set(internalConnectForm$, {
      values: { ...form.values, [args.key]: encoded },
      basicAuth: { ...form.basicAuth, [args.key]: nextDraft },
    });
  },
);
export const resetCustomConnectorConnectInput$ = command(({ set }) => {
  set(internalConnectForm$, CONNECT_FORM_DEFAULTS);
});
