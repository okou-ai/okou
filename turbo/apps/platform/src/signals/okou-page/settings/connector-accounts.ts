import { reverify$, expandsAccess } from "../../reverification.ts";
import { command, computed, state } from "ccstate";
import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import type { ConnectorAccountPolicyChoice } from "@okouai/api-contracts/contracts/chat-connector-access";

import { onRef, resetSignal } from "../../utils.ts";
import { reloadUserConnectedConnectors$ } from "../connector-overview.ts";
import {
  builtinConnectorAccountProjectionVersion$,
  customConnectorAccountProjectionVersion$,
  invalidateConnectorAccountProjection$,
} from "../connector-account-projection.ts";
import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import { connectorAccountConnectionSchema } from "@okouai/api-contracts/validators/connector-accounts";
import type {
  ConnectorAccountConnection,
  ConnectorAccountMutationIntent,
  ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";

import { accept } from "../../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../../api-client.ts";
import type { PlatformConnectorAccountMutationIntent } from "../../connector-domain.ts";
import type { CustomConnectorAccountMutationIntent } from "./connector-account-dialogs.ts";
import {
  connectorAccountTargetKey,
  createConnectorAccountListSignals,
} from "../connector-accounts.ts";

/** Read one target only when an account surface or mutation needs its facts. */
export async function readConnectorAccountPage(
  createClient: ApiClientFactory,
  target: ConnectorAccountTarget,
  signal: AbortSignal,
  options: {
    readonly includeBuiltinScopeMismatch?: boolean;
    readonly limit?: number;
  } = {},
) {
  const result = await accept(
    createClient(connectorAccountsContract).connections({
      query: {
        ...target,
        // The API returns the default separately. One row also detects saved accounts without a default.
        limit: options.limit ?? 1,
        ...(target.kind === "builtin" && options.includeBuiltinScopeMismatch
          ? { includeScopeMismatch: "true" as const }
          : {}),
      },
      fetchOptions: { signal },
    }),
    [200],
    signal,
  );
  return result.body;
}

/** Local connection requirements, distinct from HTTP request failures. */
export class ConnectorConnectionError extends Error {}

/** Completion validates canonical facts for the exact operated account. */
export async function readConnectorAccountCompletion(
  createClient: ApiClientFactory,
  target: ConnectorAccountTarget,
  connectionId: string,
  signal: AbortSignal,
): Promise<boolean> {
  const result = await accept(
    createClient(connectorAccountsContract).connection({
      params: { connectionId },
      query: target,
      fetchOptions: { signal },
    }),
    [200],
    signal,
  );
  signal.throwIfAborted();
  const parsed = connectorAccountConnectionSchema.safeParse(result.body);
  if (
    !parsed.success ||
    parsed.data.id !== connectionId ||
    connectorAccountTargetKey(parsed.data.target) !==
      connectorAccountTargetKey(target)
  ) {
    throw new ConnectorConnectionError(
      "Connector account setup information is unavailable.",
    );
  }
  const account = parsed.data;
  if (account.connectionStatus === "connected") {
    return true;
  }
  if (
    account.reconnectReason === "configuration_incomplete" ||
    account.reconnectReason === "configuration_invalid"
  ) {
    throw new ConnectorConnectionError(
      "This account needs additional setup. Review its connector settings and try again.",
    );
  }
  return false;
}

export async function resolveDefaultConnectorAccountMutation(
  createClient: ApiClientFactory,
  target: ConnectorAccountTarget,
  signal: AbortSignal,
): Promise<ConnectorAccountMutationIntent> {
  const page = await readConnectorAccountPage(createClient, target, signal);
  signal.throwIfAborted();
  if (page.defaultConnection) {
    return {
      intent: "reconnect",
      connectionId: page.defaultConnection.id,
    };
  }
  if (page.connections.length > 0) {
    throw new ConnectorConnectionError(
      "This connector has saved accounts but no default. Choose an account in Connectors settings.",
    );
  }
  return { intent: "add" };
}

export async function resolveCustomConnectorAccountMutation(
  createClient: ApiClientFactory,
  customConnectorId: string,
  account: CustomConnectorAccountMutationIntent,
  signal: AbortSignal,
): Promise<ConnectorAccountMutationIntent> {
  return account.intent === "default"
    ? await resolveDefaultConnectorAccountMutation(
        createClient,
        { kind: "custom", customConnectorId },
        signal,
      )
    : account;
}

export async function readConnectorOAuthCompletion(
  createClient: ApiClientFactory,
  target: ConnectorAccountTarget,
  account: PlatformConnectorAccountMutationIntent,
  attemptId: string,
  signal: AbortSignal,
): Promise<string | null> {
  const result = await accept(
    createClient(connectorAccountsContract).oauthCompletion({
      params: { attemptId },
      query: target,
      fetchOptions: { signal },
    }),
    [200, 404],
  );
  if (
    result.status === 404 ||
    (account.intent === "reconnect" &&
      result.body.connectionId !== account.connectionId)
  ) {
    return null;
  }
  return result.body.connectionId;
}

export const settingsConnectorAccounts = createConnectorAccountListSignals({
  includeBuiltinScopeMismatch: true,
});

function accountAccessRequests(
  target: ConnectorAccountTarget,
  signal: AbortSignal,
) {
  return {
    readPolicies: (client: ApiClientFactory) => {
      return accept(
        client(chatConnectorAccessContract).accountPolicies({
          query: target,
          fetchOptions: { signal },
        }),
        [200],
        signal,
        { showErrorToast: false },
      );
    },
  };
}

export function createConnectorAccountAccessSettingsSignals(
  target: ConnectorAccountTarget,
) {
  const request$ = state<ReturnType<typeof accountAccessRequests> | null>(null);
  const resetOwner$ = resetSignal();
  const policies$ = computed(async (get) => {
    const request = get(request$);
    if (!request) {
      return null;
    }
    get(
      target.kind === "builtin"
        ? builtinConnectorAccountProjectionVersion$
        : customConnectorAccountProjectionVersion$,
    );
    return (await request.readPolicies(get(apiClient$))).body;
  });
  const open$ = command(({ set }, signal: AbortSignal) => {
    set(request$, accountAccessRequests(target, set(resetOwner$, signal)));
  });
  const close$ = command(({ set }) => {
    set(resetOwner$);
    set(request$, null);
  });
  const updatePolicy$ = command(
    async (
      { get, set },
      connectionId: string,
      policy: ConnectorAccountPolicyChoice,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      if (policy !== "deny") {
        const current = (await get(policies$))?.find((item) => {
          return item.connectionId === connectionId;
        });
        signal.throwIfAborted();
        const duration = {
          "allow-1h": "1h",
          "allow-24h": "24h",
          "allow-7d": "7d",
          "allow-always": "always",
        } as const;
        if (
          expandsAccess(
            current?.enabled
              ? { action: "allow", expiresAt: current.expiresAt }
              : undefined,
            duration[policy],
          )
        ) {
          await set(reverify$, signal);
        }
      }
      // A committed policy must refresh the Chat's cached overview even if
      // the account manager closes while the response is in flight.
      await accept(
        get(apiClient$)(chatConnectorAccessContract).updateAccountPolicy({
          params: { connectionId },
          body: { target, policy },
          fetchOptions: { signal },
        }),
        [200],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      set(invalidateConnectorAccountProjection$, target);
    },
  );
  return { policies$, open$, close$, updatePolicy$ };
}

export const readConnectorAccount$ = command(
  async (
    { get },
    args: {
      readonly target: ConnectorAccountTarget;
      readonly connectionId: string;
    },
    signal: AbortSignal,
  ): Promise<ConnectorAccountConnection> => {
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).connection({
        params: { connectionId: args.connectionId },
        query: args.target,
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    return result.body;
  },
);

export const renameConnectorAccount$ = command(
  async (
    { get, set },
    args: {
      readonly target: ConnectorAccountTarget;
      readonly connectionId: string;
      readonly displayName: string | null;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    await accept(
      get(apiClient$)(connectorAccountsContract).rename({
        params: { connectionId: args.connectionId },
        body: { target: args.target, displayName: args.displayName },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    set(settingsConnectorAccounts.reload$, signal);
  },
);

export const connectorAccountDeletionImpact$ = command(
  async (
    { get },
    args: {
      readonly target: ConnectorAccountTarget;
      readonly connectionId: string;
    },
    signal: AbortSignal,
  ) => {
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).deletionImpact({
        params: { connectionId: args.connectionId },
        query: args.target,
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    return result.body;
  },
);

export const deleteConnectorAccount$ = command(
  async (
    { get, set },
    args: {
      readonly target: ConnectorAccountTarget;
      readonly connectionId: string;
    },
    signal: AbortSignal,
  ) => {
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).delete({
        params: { connectionId: args.connectionId },
        body: { target: args.target },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    set(settingsConnectorAccounts.reload$, signal);
    set(invalidateConnectorAccountProjection$, args.target);
    set(reloadUserConnectedConnectors$);
    return result.body;
  },
);

export const connectorAccountSetup = createConnectorAccountListSignals();
export const connectorAccountSetupRef$ = onRef(
  command(({ set }, element: HTMLDivElement, signal: AbortSignal) => {
    const customConnectorId = element.dataset.accountSetupCustomId;
    if (!customConnectorId) {
      return;
    }
    set(
      connectorAccountSetup.setTarget$,
      { kind: "custom", customConnectorId },
      signal,
    );
    signal.addEventListener("abort", () => {
      set(connectorAccountSetup.clearTarget$);
    });
  }),
);
