import {
  connectorSyncContract,
  type ConnectorSyncPage,
} from "@okouai/api-contracts/contracts/connector-sync";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

export function mockGatedConnectorSync(context: TestContext) {
  context.mocks.api(connectorSyncContract.read, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Sync unavailable" },
    });
  });
}

export function mockConnectorDirectory(
  context: TestContext,
  owner: Pick<ConnectorSyncPage, "userId" | "orgId">,
  connectorSlug: string,
) {
  const first = {
    id: crypto.randomUUID(),
    connectorSlug,
    displayName: "Personal identity",
    externalEmail: null,
    externalUsername: null,
    externalId: null,
    authMethod: "oauth",
    isDefault: true,
    needsReconnect: false,
    reconnectReason: null,
    chatAccessAllowed: true,
    chatAccessExpiresAt: null,
    createdAt: "2026-01-01",
    updatedAt: "2026-01-01",
  };
  const second = {
    ...first,
    id: crypto.randomUUID(),
    displayName: "Work identity",
    isDefault: false,
    createdAt: "2026-01-02",
  };
  const grant = {
    id: crypto.randomUUID(),
    connectorSlug,
    permission: "read",
    action: "allow" as const,
    expiresAt: null,
  };
  const cursors: [number | undefined, number | undefined][] = [];
  const state = {
    accountIds: [first.id, second.id],
    cursors,
    removed: false,
    renamed: false,
    revoked: false,
    wait: Promise.resolve(),
  };
  context.mocks.api(connectorSyncContract.read, async ({ query, respond }) => {
    cursors.push([query.accountsSince, query.permissionsSince]);
    await state.wait;
    const full = query.accountsSince === undefined;
    const initial = query.permissionsSince === undefined;
    const personal = state.renamed
      ? { ...first, displayName: "Renamed identity" }
      : first;
    const work = { ...second, isDefault: state.removed };
    const changed = Number(query.accountsSince) === 2;
    const upserts = [];
    if (!state.removed && (full || (changed && state.renamed))) {
      upserts.push(personal);
    }
    if (full || (changed && state.removed)) {
      upserts.push(work);
    }
    return respond(200, {
      ...owner,
      accounts: {
        throughSeq: state.removed || state.renamed ? 3 : 2,
        reset: full,
        upserts,
        deletes: state.removed && changed ? [first.id] : [],
      },
      permissions: {
        throughSeq: state.revoked ? 2 : 1,
        reset: initial,
        upserts: initial && !state.revoked ? [grant] : [],
        deletes:
          state.revoked && Number(query.permissionsSince) === 1
            ? [grant.id]
            : [],
      },
    });
  });
  return state;
}
