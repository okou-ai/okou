import { computed, type Computed } from "ccstate";
import type { MemberConnectorOverviewEntry } from "@okouai/api-contracts/contracts/chat-connector-access";
import {
  connectorAccountTargetKey,
  connectorAccountTargetSchema,
  type ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorAuthMethodIdSchema } from "@okouai/api-contracts/contracts/connector-identity";
import type { ConnectedConnectors } from "@okouai/api-contracts/contracts/connected-connectors";
import { connectors } from "@okouai/db/runtime/connector";
import { and, asc, eq, isNotNull } from "drizzle-orm";

import { db$ } from "../external/db";
import { connectorAccessAccountOwner } from "./connector-access-owner";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";

interface MemberOverviewOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly target?: ConnectorAccountTarget;
  readonly directorySlugs?: readonly string[];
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
        owner.directorySlugs
          ? isNotNull(connectors.customConnectorId)
          : undefined,
      );
}

type ConnectedConnectorBriefs = Pick<
  ConnectedConnectors,
  "builtinConnectors" | "customConnectors"
>;

function connectorEntries(
  connected: ConnectedConnectorBriefs,
  directory: boolean,
) {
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
        ...(directory
          ? { integrationManaged: connector.integrationManaged }
          : {}),
        icon: null,
        hasPermissions: false,
      };
    }),
  ];
}

export function memberConnectorOverview(
  owner$: Computed<MemberOverviewOwner>,
  connected$: Computed<Promise<ConnectedConnectorBriefs>>,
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
      const target = connectorAccountTargetSchema.safeParse(
        connectorSlug !== null
          ? { kind: "builtin", connectorSlug }
          : { kind: "custom", customConnectorId },
      );
      const method = connectorAuthMethodIdSchema.safeParse(authMethod);
      if (!target.success || !method.success) {
        continue;
      }
      const key = connectorAccountTargetKey(target.data);
      const group = accounts.get(key) ?? [];
      group.push({ ...row, authMethod: method.data });
      accounts.set(key, group);
    }
    return connectorEntries(connected, owner.directorySlugs !== undefined).map(
      (entry) => {
        return {
          ...entry,
          accounts: accounts.get(connectorAccountTargetKey(entry.target)) ?? [],
        };
      },
    );
  });
}
