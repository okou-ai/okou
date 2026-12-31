import {
  chatConnectorAccessContract,
  type MemberConnectorOverviewEntry,
} from "@okouai/api-contracts/contracts/chat-connector-access";
import {
  connectorAccountsContract,
  type ConnectorAccountConnection,
  type ConnectorAccountInspectionResult,
  type ConnectorAccountSelection,
} from "@okouai/api-contracts/contracts/connector-accounts";
import {
  connectorSyncContract,
  type ConnectorSyncPage,
  type PermissionDirectoryRow,
} from "@okouai/api-contracts/contracts/connector-sync";
import { mockedClerk } from "../../__tests__/mock-auth.ts";
import type { TestContext } from "../../signals/__tests__/test-helpers.ts";

interface Policy {
  connectionId: string;
  allowed: boolean;
  expiresAt: string | null;
}

export function connectorSnapshot(
  accounts: readonly ConnectorAccountConnection[],
  grants: PermissionDirectoryRow[] = [],
  policies: readonly Policy[] = [],
): ConnectorSyncPage {
  const userId = mockedClerk.user?.id;
  const orgId = mockedClerk.organization?.id;
  if (!userId || !orgId) {
    throw new Error("A connector snapshot requires a workspace");
  }
  const upserts = accounts.flatMap((row) => {
    if (row.target.kind !== "builtin") {
      return [];
    }
    const policy = policies.find((item) => item.connectionId === row.id);
    return [
      {
        id: row.id,
        connectorSlug: row.target.connectorSlug,
        authMethod: row.authMethod,
        displayName: row.displayName,
        externalEmail: row.externalEmail,
        externalId: row.externalId,
        externalUsername: row.externalUsername,
        isDefault: row.isDefault,
        needsReconnect: row.connectionStatus === "reconnect-required",
        reconnectReason: row.reconnectReason,
        chatAccessAllowed: policy?.allowed ?? true,
        chatAccessExpiresAt: policy?.expiresAt ?? null,
        createdAt: row.createdAt,
        updatedAt: row.updatedAt,
      },
    ];
  });
  return {
    userId,
    orgId,
    accounts: { throughSeq: upserts.length, reset: true, upserts, deletes: [] },
    permissions: {
      throughSeq: grants.length,
      reset: true,
      upserts: grants,
      deletes: [],
    },
  };
}

export function inspectAccounts(
  accounts: readonly ConnectorAccountConnection[],
  selections: readonly ConnectorAccountSelection[],
): ConnectorAccountInspectionResult[] {
  return selections.map(({ connectionId, target }) => {
    const row = accounts.find((candidate) => candidate.id === connectionId);
    if (
      !row ||
      row.target.kind !== "builtin" ||
      target.kind !== "builtin" ||
      target.connectorSlug !== row.target.connectorSlug
    ) {
      return { kind: "unavailable", connectionId, target };
    }
    return {
      kind: "available",
      connectionId,
      target,
      authMethod: row.authMethod,
      displayName: row.displayName,
      externalId: row.externalId,
      externalUsername: row.externalUsername,
      externalEmail: row.externalEmail,
      connectionStatus: row.connectionStatus,
      reconnectReason: row.reconnectReason,
      missingRequiredFields: row.missingRequiredFields,
      configuredFieldKeys: row.configuredFieldKeys,
      setup: {
        oauthScopes: row.oauthScopes,
        tokenExpiresAt: row.tokenExpiresAt,
        scopeMismatch: row.scopeMismatch,
      },
    };
  });
}

export function mockAccountDirectory(
  context: TestContext,
  readAccounts: () =>
    | readonly ConnectorAccountConnection[]
    | Promise<readonly ConnectorAccountConnection[]>,
  readPolicies?: () => readonly Policy[],
  grants?: () => PermissionDirectoryRow[],
) {
  let previous: ConnectorSyncPage | undefined;
  context.mocks.api(connectorSyncContract.read, async ({ respond, query }) => {
    const page = connectorSnapshot(
      await readAccounts(),
      grants?.(),
      readPolicies?.(),
    );
    const last = previous;
    previous = page;
    for (const key of ["accounts", "permissions"] as const) {
      const before = last?.[key];
      if (before) {
        page[key].throughSeq =
          before.throughSeq +
          Number(
            JSON.stringify(before.upserts) !==
              JSON.stringify(page[key].upserts),
          );
      }
    }
    return respond(200, {
      ...page,
      accounts:
        query.accountsSince === page.accounts.throughSeq
          ? { ...page.accounts, reset: false, upserts: [] }
          : page.accounts,
      permissions:
        query.permissionsSince === page.permissions.throughSeq
          ? { ...page.permissions, reset: false, upserts: [] }
          : page.permissions,
    });
  });
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    async ({ respond }) => {
      const custom = new Map<string, MemberConnectorOverviewEntry>();
      for (const row of await readAccounts()) {
        const { target } = row;
        if (target.kind !== "custom") {
          continue;
        }
        const key = target.customConnectorId;
        const entry: MemberConnectorOverviewEntry = custom.get(key) ?? {
          target,
          label: "Custom connector",
          icon: null,
          hasPermissions: true,
          integrationManaged: false,
          accounts: [],
        };
        entry.accounts.push({
          connectionId: row.id,
          displayName: row.displayName,
          authMethod: row.authMethod,
          externalId: row.externalId,
          externalUsername: row.externalUsername,
          externalEmail: row.externalEmail,
          enabled: true,
        });
        custom.set(key, entry);
      }
      return respond(200, [...custom.values()]);
    },
  );
  context.mocks.api(
    connectorAccountsContract.inspect,
    async ({ body, respond }) => {
      return respond(200, {
        results: inspectAccounts(await readAccounts(), body.selections),
      });
    },
  );
}
