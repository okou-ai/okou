import { computed, type Computed } from "ccstate";
import type {
  ChatConnectorOverviewEntry,
  MemberConnectorOverviewEntry,
} from "@okouai/api-contracts/contracts/chat-connector-access";
import {
  connectorAccountTargetKey,
  connectorAccountTargetSchema,
  type ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorAuthMethodIdSchema } from "@okouai/api-contracts/contracts/connector-identity";
import type { ConnectedConnectors } from "@okouai/api-contracts/contracts/connected-connectors";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { connectors } from "@okouai/db/runtime/connector";
import { chatThreadConnectorSelections } from "@okouai/db/schema/chat-thread-connector-selection";
import { and, asc, eq, sql } from "drizzle-orm";

import { db$ } from "../external/db";
import { connectorAccessAccountOwner } from "./connector-access-owner";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";

interface MemberOverviewOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly target?: ConnectorAccountTarget;
}

interface OverviewOwner extends MemberOverviewOwner {
  readonly threadId?: string;
}

function accountColumns() {
  return {
    connectionId: connectors.id,
    connectorSlug: connectors.connectorSlug,
    customConnectorId: connectors.customConnectorId,
    displayName: connectors.displayName,
    authMethod: connectors.authMethod,
    externalId: connectors.externalId,
    externalUsername: connectors.externalUsername,
    externalEmail: connectors.externalEmail,
    enabled: memberConnectorAccountAllowedSql(),
  };
}

function accountOwner(owner: MemberOverviewOwner) {
  return owner.target
    ? connectorAccessAccountOwner({ ...owner, target: owner.target })
    : and(
        eq(connectors.orgId, owner.orgId),
        eq(connectors.userId, owner.userId),
      );
}

function accountTargetKey(
  connectorSlug: string | null,
  customConnectorId: string | null,
) {
  return connectorAccountTargetKey(
    connectorAccountTargetSchema.parse(
      connectorSlug !== null
        ? { kind: "builtin", connectorSlug }
        : { kind: "custom", customConnectorId },
    ),
  );
}

function connectorEntries(connected: ConnectedConnectors) {
  return [
    ...connected.builtinConnectors.map((connector) => {
      return {
        target: { kind: "builtin" as const, connectorSlug: connector.slug },
        label: connector.label,
        icon: connector.icon,
        hasPermissions: connector.hasPermissions,
      };
    }),
    ...connected.customConnectors.map((connector) => {
      return {
        target: { kind: "custom" as const, customConnectorId: connector.id },
        label: connector.displayName,
        icon: null,
        hasPermissions: false,
      };
    }),
  ];
}

export function memberConnectorOverview(
  owner$: Computed<MemberOverviewOwner>,
  connected$: Computed<Promise<ConnectedConnectors>>,
) {
  return computed(async (get): Promise<MemberConnectorOverviewEntry[]> => {
    const owner = get(owner$);
    const [connected, rows] = await Promise.all([
      get(connected$),
      get(db$)
        .select(accountColumns())
        .from(connectors)
        .where(accountOwner(owner))
        .orderBy(asc(connectors.createdAt), asc(connectors.id)),
    ]);
    const accounts = new Map<
      string,
      MemberConnectorOverviewEntry["accounts"]
    >();
    for (const {
      connectorSlug,
      customConnectorId,
      authMethod,
      ...row
    } of rows) {
      const key = accountTargetKey(connectorSlug, customConnectorId);
      const group = accounts.get(key) ?? [];
      group.push({
        ...row,
        authMethod: connectorAuthMethodIdSchema.parse(authMethod),
      });
      accounts.set(key, group);
    }
    return connectorEntries(connected).map((entry) => {
      return {
        ...entry,
        accounts: accounts.get(connectorAccountTargetKey(entry.target)) ?? [],
      };
    });
  });
}

function overviewAccountRows(owner$: Computed<OverviewOwner>) {
  return computed(async (get) => {
    const owner = get(owner$);
    return await get(db$)
      .select({
        ...accountColumns(),
        isDefault: connectors.isDefault,
        selectedId: chatThreadConnectorSelections.connectorId,
      })
      .from(connectors)
      .leftJoin(
        chatThreadConnectorSelections,
        owner.threadId
          ? and(
              eq(chatThreadConnectorSelections.connectorId, connectors.id),
              eq(chatThreadConnectorSelections.chatThreadId, owner.threadId),
            )
          : sql`false`,
      )
      .where(accountOwner(owner))
      .orderBy(asc(connectors.createdAt), asc(connectors.id));
  });
}

/** Account identities and preferences only, without credential/setup projections. */
export function chatConnectorOverview(
  owner$: Computed<OverviewOwner>,
  connected$: Computed<Promise<ConnectedConnectors>>,
) {
  const rows$ = overviewAccountRows(owner$);
  const owned$ = computed(async (get) => {
    const owner = get(owner$);
    if (!owner.threadId) {
      return true;
    }
    const [thread] = await get(db$)
      .select({ id: chatThreads.id })
      .from(chatThreads)

      .where(
        and(
          eq(chatThreads.id, owner.threadId),
          eq(chatThreads.userId, owner.userId),
          eq(chatThreads.orgId, owner.orgId),
        ),
      )
      .limit(1);
    return thread !== undefined;
  });
  return computed(
    async (get): Promise<readonly ChatConnectorOverviewEntry[] | null> => {
      if (!(await get(owned$))) {
        return null;
      }
      const [connected, rows] = await Promise.all([
        get(connected$),
        get(rows$),
      ]);
      const groups = new Map<
        string,
        {
          accounts: ChatConnectorOverviewEntry["accounts"];
          selectedId: string | null;
        }
      >();
      for (const {
        connectorSlug,
        customConnectorId,
        selectedId,
        ...row
      } of rows) {
        const key = accountTargetKey(connectorSlug, customConnectorId);
        const group = groups.get(key) ?? { accounts: [], selectedId: null };
        group.accounts.push({
          ...row,
          defaultEnabled: row.enabled,
          overrideEnabled: null,
          authMethod: connectorAuthMethodIdSchema.parse(row.authMethod),
        });
        if (selectedId !== null) {
          group.selectedId = selectedId;
        }
        groups.set(key, group);
      }
      return connectorEntries(connected).map((entry) => {
        const group = groups.get(connectorAccountTargetKey(entry.target));
        const accounts = group?.accounts ?? [];
        const allowed = accounts.filter((account) => {
          return account.enabled;
        });
        const current =
          allowed.find((account) => {
            return account.connectionId === group?.selectedId;
          }) ??
          allowed.find((account) => {
            return account.isDefault;
          }) ??
          allowed[0];
        return {
          ...entry,
          accounts,
          currentConnectionId: current?.connectionId ?? null,
        };
      });
    },
  );
}
