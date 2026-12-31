import { previewConnectorAuthorization$ } from "../services/connector-oauth-confirmation.service";
import { reconcileAccountBoundAutomationWatches$ } from "../services/automation-event-watch-lifecycle.service";
import { command, computed } from "ccstate";
import {
  connectorAccountTargetKey,
  connectorAccountsContract,
  type ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";

import { badRequestMessage, notFound } from "../../lib/error";
import { isForeignKeyViolation } from "../../lib/pg-errors";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { writeDb$ } from "../external/db";
import { setResHeader$ } from "../context/hono";
import { connectorOAuthCompletionReceipt } from "../services/connector-oauth-completion.service";
import type { RouteEntry } from "../route-entry";
import { settle } from "../utils";
import {
  connectorAccount,
  connectorAccountDeletionImpact,
  connectorAccountsForTarget,
  isConnectorAccountDefaultConflict,
  connectorAccountsByIds,
  renameConnectorAccount$,
  setDefaultConnectorAccount$,
} from "../services/connector-account-lifecycle.service";
import { wakeConnectorRuntimes$ } from "../services/connector-runtime-wakeup.service";
import {
  builtinConnectorScopeDiff,
  deleteBuiltinConnectorAccountAndPublish$,
} from "../services/connector-data.service";
import { deleteCustomConnectorAccountAndPublish$ } from "../services/custom-connector.service";
import { connectorAccountProxy$ } from "./connector-account-proxy";

function targetFromQuery(
  query: ConnectorAccountTarget,
): ConnectorAccountTarget {
  return query.kind === "builtin"
    ? { kind: "builtin", connectorSlug: query.connectorSlug }
    : { kind: "custom", customConnectorId: query.customConnectorId };
}

const oauthCompletionScope$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const { attemptId } = get(
    pathParamsOf(connectorAccountsContract.oauthCompletion),
  );
  const target = get(queryOf(connectorAccountsContract.oauthCompletion));
  return {
    orgId: auth.orgId,
    userId: auth.userId,
    attemptId,
    target: targetFromQuery(target),
  };
});

const oauthCompletionReceipt$ = connectorOAuthCompletionReceipt(
  oauthCompletionScope$,
);

const oauthCompletionAccountScope$ = computed(async (get) => {
  const scope = get(oauthCompletionScope$);
  const completion = await get(oauthCompletionReceipt$);
  return completion
    ? { ...scope, connectionId: completion.connectionId }
    : null;
});
const oauthCompletionAccount$ = connectorAccount(oauthCompletionAccountScope$, {
  includeIntegrationManaged: true,
});

const oauthCompletionInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    get(oauthCompletionScope$);
    set(setResHeader$, "Cache-Control", "no-store");
    const completion = await get(oauthCompletionReceipt$);
    signal.throwIfAborted();
    if (!completion) {
      return notFound("OAuth completion not found");
    }
    const account = await get(oauthCompletionAccount$);
    signal.throwIfAborted();
    return account
      ? { status: 200 as const, body: completion }
      : notFound("OAuth completion not found");
  },
);

const inspectionScope$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const body = await get(bodyResultOf(connectorAccountsContract.inspect));
  return body.ok
    ? {
        orgId: auth.orgId,
        userId: auth.userId,
        connectionIds: body.data.selections.map((selection) => {
          return selection.connectionId;
        }),
      }
    : null;
});
const inspectedAccounts$ = connectorAccountsByIds(inspectionScope$, {
  includeIntegrationManaged: true,
});

const inspectedSetup$ = connectorAccountsByIds(inspectionScope$, {
  includeIntegrationManaged: true,
  scopeCheckFor: organizationAuthContext$,
});

const inspectInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(connectorAccountsContract.inspect));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const pendingAuthorization = body.data.oauthAttemptId
    ? await set(
        previewConnectorAuthorization$,
        body.data.oauthAttemptId,
        signal,
      )
    : undefined;
  signal.throwIfAborted();
  const includeSetup =
    get(queryOf(connectorAccountsContract.inspect)).includeSetup === "true";
  const accounts = await get(
    includeSetup ? inspectedSetup$ : inspectedAccounts$,
  );
  signal.throwIfAborted();
  const includeReconnectAction =
    get(queryOf(connectorAccountsContract.inspect)).includeReconnectAction ===
    "true";
  const accountsById = new Map(
    accounts.map((account) => {
      return [account.id, account];
    }),
  );
  return {
    status: 200 as const,
    body: {
      pendingAuthorization,
      results: body.data.selections.map((selection) => {
        const account = accountsById.get(selection.connectionId);
        if (
          !account ||
          connectorAccountTargetKey(account.target) !==
            connectorAccountTargetKey(selection.target)
        ) {
          return { kind: "unavailable" as const, ...selection };
        }
        return {
          kind: "available" as const,
          connectionId: account.id,
          target: account.target,
          authMethod: account.authMethod,
          displayName: account.displayName,
          externalId: account.externalId,
          externalUsername: account.externalUsername,
          externalEmail: account.externalEmail,
          connectionStatus: account.connectionStatus,
          reconnectReason: account.reconnectReason,
          ...(includeReconnectAction &&
          account.target.kind === "custom" &&
          account.connectionStatus === "reconnect-required"
            ? { supportsReconnectCard: true as const }
            : {}),
          missingRequiredFields: account.missingRequiredFields,
          configuredFieldKeys: account.configuredFieldKeys,
          ...(includeSetup && account.target.kind === "builtin"
            ? {
                setup: {
                  scopeMismatch: account.scopeMismatch,
                  tokenExpiresAt: account.tokenExpiresAt,
                  oauthScopes: account.oauthScopes,
                },
              }
            : {}),
        };
      }),
    },
  };
});

const connectionsScope$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const query = get(queryOf(connectorAccountsContract.connections));
  return {
    orgId: auth.orgId,
    userId: auth.userId,
    target: targetFromQuery(query),
    limit: query.limit,
    ...(query.cursor ? { cursor: query.cursor } : {}),
    ...(query.search ? { search: query.search } : {}),
    ...(query.kind === "builtin" && query.includeScopeMismatch === "true"
      ? { includeScopeMismatch: true as const }
      : {}),
  };
});
const accountsForTarget$ = connectorAccountsForTarget(connectionsScope$);

const connectionsInner$ = computed(async (get) => {
  const result = await get(accountsForTarget$);
  if (result.kind === "invalid-cursor") {
    return badRequestMessage("Invalid connector account cursor");
  }
  if (result.kind === "missing") {
    return notFound("Connector target not found");
  }
  return {
    status: 200 as const,
    body: {
      connections: [...result.connections],
      nextCursor: result.nextCursor,
      defaultConnection: result.defaultConnection,
    },
  };
});

const connectionScope$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(connectorAccountsContract.connection));
  const query = get(queryOf(connectorAccountsContract.connection));
  return {
    orgId: auth.orgId,
    userId: auth.userId,
    target: targetFromQuery(query),
    connectionId: params.connectionId,
  };
});
const account$ = connectorAccount(connectionScope$, {
  scopeCheckFor: connectionScope$,
  includeIntegrationManaged: true,
});

const connectionInner$ = computed(async (get) => {
  const account = await get(account$);
  return account
    ? { status: 200 as const, body: account }
    : notFound("Connector account not found");
});

const scopeDiffScope$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(connectorAccountsContract.scopeDiff));
  const query = get(queryOf(connectorAccountsContract.scopeDiff));
  return {
    orgId: auth.orgId,
    userId: auth.userId,
    connectorSlug: query.connectorSlug,
    connectorId: params.connectionId,
  };
});
const scopeDiff$ = builtinConnectorScopeDiff(scopeDiffScope$);

const scopeDiffInner$ = computed(async (get) => {
  const diff = await get(scopeDiff$);
  return diff
    ? { status: 200 as const, body: diff }
    : notFound("Connector account not found");
});

const renameAccountScope$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(connectorAccountsContract.rename));
  const body = await get(bodyResultOf(connectorAccountsContract.rename));
  return body.ok
    ? {
        orgId: auth.orgId,
        userId: auth.userId,
        target: body.data.target,
        connectionId: params.connectionId,
      }
    : null;
});
const renameAccount$ = connectorAccount(renameAccountScope$);

const renameInner$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<unknown> => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(connectorAccountsContract.rename));
    const body = await get(bodyResultOf(connectorAccountsContract.rename));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const request = {
      orgId: auth.orgId,
      userId: auth.userId,
      target: body.data.target,
      connectionId: params.connectionId,
    };
    const existing = await get(renameAccount$);
    signal.throwIfAborted();
    if (!existing) {
      return notFound("Connector account not found");
    }
    const updatedAt = await set(renameConnectorAccount$, {
      ...request,
      displayName: body.data.displayName,
    });
    signal.throwIfAborted();
    if (!updatedAt) {
      return notFound("Connector account not found");
    }
    return {
      status: 200 as const,
      body: {
        ...existing,
        displayName: body.data.displayName,
        updatedAt: updatedAt.toISOString(),
      },
    };
  },
);
const defaultAccountScope$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(connectorAccountsContract.setDefault));
  const body = await get(bodyResultOf(connectorAccountsContract.setDefault));
  return body.ok
    ? {
        orgId: auth.orgId,
        userId: auth.userId,
        target: body.data.target,
        connectionId: params.connectionId,
      }
    : null;
});
const defaultAccount$ = connectorAccount(defaultAccountScope$);

const setDefaultInner$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<unknown> => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(connectorAccountsContract.setDefault));
    const body = await get(bodyResultOf(connectorAccountsContract.setDefault));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const request = {
      orgId: auth.orgId,
      userId: auth.userId,
      target: body.data.target,
      connectionId: params.connectionId,
    };
    const existing = await get(defaultAccount$);
    signal.throwIfAborted();
    if (!existing) {
      return notFound("Connector account not found");
    }
    set(writeDb$);
    const updatedAt = await set(setDefaultConnectorAccount$, request, signal);
    if (updatedAt instanceof Date) {
      await set(
        wakeConnectorRuntimes$,
        {
          scope: { orgId: auth.orgId, userId: auth.userId },
          targets: [body.data.target],
        },
        signal,
      );
    }
    signal.throwIfAborted();
    if (updatedAt === "conflict") {
      return badRequestMessage("Another default change won; please save again");
    }
    if (!updatedAt) {
      return notFound("Connector account not found");
    }
    if (body.data.target.kind === "builtin") {
      await set(
        reconcileAccountBoundAutomationWatches$,
        {
          orgId: auth.orgId,
          userId: auth.userId,
          connectorSlug: body.data.target.connectorSlug,
        },
        signal,
      );
    }

    return {
      status: 200 as const,
      body: {
        ...existing,
        isDefault: true,
        updatedAt: updatedAt.toISOString(),
      },
    };
  },
);

const deletionImpactScope$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(connectorAccountsContract.deletionImpact));
  const query = get(queryOf(connectorAccountsContract.deletionImpact));
  return {
    orgId: auth.orgId,
    userId: auth.userId,
    target: targetFromQuery(query),
    connectionId: params.connectionId,
  };
});
const deletionImpactAccount$ = connectorAccount(deletionImpactScope$);
const accountDeletionImpact$ =
  connectorAccountDeletionImpact(deletionImpactScope$);

const deletionImpactInner$ = computed(async (get) => {
  const request = get(deletionImpactScope$);
  if (!(await get(deletionImpactAccount$))) {
    return notFound("Connector account not found");
  }
  const impact = await get(accountDeletionImpact$);
  if (!impact) {
    return notFound("Connector account not found");
  }
  return {
    status: 200 as const,
    body: { connectionId: request.connectionId, ...impact },
  };
});

const deleteAccountScope$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(connectorAccountsContract.delete));
  const body = await get(bodyResultOf(connectorAccountsContract.delete));
  return body.ok
    ? {
        orgId: auth.orgId,
        userId: auth.userId,
        target: body.data.target,
        connectionId: params.connectionId,
      }
    : null;
});
const deleteAccount$ = connectorAccount(deleteAccountScope$);

const deleteInner$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<unknown> => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(connectorAccountsContract.delete));
    const body = await get(bodyResultOf(connectorAccountsContract.delete));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    if (!(await get(deleteAccount$))) {
      return notFound("Connector account not found");
    }
    const deletion =
      body.data.target.kind === "builtin"
        ? await settle(
            set(
              deleteBuiltinConnectorAccountAndPublish$,
              {
                orgId: auth.orgId,
                userId: auth.userId,
                connectorSlug: body.data.target.connectorSlug,
                sourceId: params.connectionId,
              },
              signal,
            ),
          )
        : await settle(
            set(
              deleteCustomConnectorAccountAndPublish$,
              {
                orgId: auth.orgId,
                userId: auth.userId,
                connectorId: body.data.target.customConnectorId,
                memberConnectorId: params.connectionId,
              },
              signal,
            ),
          );
    signal.throwIfAborted();
    if (!deletion.ok) {
      if (
        body.data.target.kind === "custom" &&
        isForeignKeyViolation(
          deletion.error,
          "fk_chat_thread_connector_selections_custom_connector",
        )
      ) {
        return badRequestMessage(
          "Connector account selection changed during deletion; refresh and try again",
        );
      }
      if (isConnectorAccountDefaultConflict(deletion.error)) {
        return badRequestMessage(
          "Another default change won; please delete again",
        );
      }
      throw deletion.error;
    }
    const result = deletion.value;
    if (result === "missing") {
      return notFound("Connector account not found");
    }
    if (result.kind === "missing" || result.kind === "managed") {
      return notFound("Connector account not found");
    }
    return {
      status: 200 as const,
      body: {
        deletedConnectionId: params.connectionId,
        resolvedSelectionCount: result.resolvedSelectionCount,
        promotedDefaultConnectionId: result.promotedDefaultConnectionId,
      },
    };
  },
);

const accountAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  agentAccess: true,
} as const;

export const connectorAccountRoutes: readonly RouteEntry[] = [
  ...[
    connectorAccountsContract.proxyGet,
    connectorAccountsContract.proxyPost,
    connectorAccountsContract.proxyPut,
    connectorAccountsContract.proxyPatch,
    connectorAccountsContract.proxyDelete,
  ].map((route) => {
    return { route, handler: connectorAccountProxy$ };
  }),
  {
    route: connectorAccountsContract.oauthCompletion,
    handler: authRoute(accountAuth, oauthCompletionInner$),
  },
  {
    route: connectorAccountsContract.inspect,
    handler: authRoute(accountAuth, inspectInner$),
  },
  {
    route: connectorAccountsContract.connections,
    handler: authRoute(accountAuth, connectionsInner$),
  },
  {
    route: connectorAccountsContract.scopeDiff,
    handler: authRoute(accountAuth, scopeDiffInner$),
  },
  {
    route: connectorAccountsContract.connection,
    handler: authRoute(accountAuth, connectionInner$),
  },
  {
    route: connectorAccountsContract.rename,
    handler: authRoute(accountAuth, renameInner$),
  },
  {
    route: connectorAccountsContract.setDefault,
    handler: authRoute(accountAuth, setDefaultInner$),
  },
  {
    route: connectorAccountsContract.deletionImpact,
    handler: authRoute(accountAuth, deletionImpactInner$),
  },
  {
    route: connectorAccountsContract.delete,
    handler: authRoute(accountAuth, deleteInner$),
  },
];
