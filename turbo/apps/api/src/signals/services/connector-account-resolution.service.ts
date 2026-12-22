import {
  connectorAccountTargetKey,
  type ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { connectors } from "@okouai/db/runtime/connector";
import type { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { and, eq, inArray, isNotNull, or, type SQL } from "drizzle-orm";

import { logger } from "../../lib/log";
import type { ReadonlyDb } from "../external/db";

const L = logger("connector-account-resolution");

export type ConnectorAccountSelectionMode =
  | { readonly kind: "exact"; readonly sourceId: string }
  | { readonly kind: "default" };

export interface ConnectorAccountResolutionRequest {
  readonly target: ConnectorAccountTarget;
  readonly selection: ConnectorAccountSelectionMode;
}

interface ResolvedConnectorAccount {
  readonly authMethod: string;
  readonly automaticAuthType: "none" | "oauth" | null;
  readonly connectorId: string;
  readonly needsReconnect?: boolean;
  readonly storageVersion: number;
  readonly target: ConnectorAccountTarget;
  readonly tokenExpiresAt?: Date | null;
}

type ConnectorAccountResolution =
  | {
      readonly kind: "resolved";
      readonly account: ResolvedConnectorAccount;
    }
  | { readonly kind: "missing" }
  | { readonly kind: "mismatch" }
  | { readonly kind: "missing-default" }
  | { readonly kind: "ambiguous" };

interface ConnectorAccountIdentityRow {
  readonly authMethod: string;
  readonly automaticAuthType: "none" | "oauth" | null;
  readonly connectorId: string;
  readonly connectorSlug: string | null;
  readonly customConnectorId: string | null;
  readonly needsReconnect?: boolean;
  readonly storageVersion: number;
  readonly tokenExpiresAt?: Date | null;
}

export { connectorAccountTargetKey };

export function connectorAccountTargetFromRow(
  row: Pick<ConnectorAccountIdentityRow, "connectorSlug" | "customConnectorId">,
): ConnectorAccountTarget {
  if (row.connectorSlug !== null && row.customConnectorId === null) {
    return { kind: "builtin", connectorSlug: row.connectorSlug };
  }
  if (row.customConnectorId !== null && row.connectorSlug === null) {
    return { kind: "custom", customConnectorId: row.customConnectorId };
  }
  throw new Error("Expected exactly one connector account target");
}

function selectionModesMatch(
  left: ConnectorAccountSelectionMode,
  right: ConnectorAccountSelectionMode,
): boolean {
  return (
    left.kind === right.kind &&
    (left.kind !== "exact" ||
      (right.kind === "exact" && left.sourceId === right.sourceId))
  );
}

function normalizeRequests(
  requests: readonly ConnectorAccountResolutionRequest[],
): ReadonlyMap<string, ConnectorAccountResolutionRequest> {
  const normalized = new Map<string, ConnectorAccountResolutionRequest>();
  for (const request of requests) {
    const key = connectorAccountTargetKey(request.target);
    const existing = normalized.get(key);
    if (
      existing &&
      !selectionModesMatch(existing.selection, request.selection)
    ) {
      throw new Error(
        "Conflicting connector account selections for one target",
      );
    }
    normalized.set(key, request);
  }
  return normalized;
}

export function connectorAccountTargetCondition(
  targets: readonly ConnectorAccountTarget[],
  table: typeof connectors | typeof connectorPermissionGrants = connectors,
): SQL | undefined {
  const connectorSlugs = targets.flatMap((target) => {
    return target.kind === "builtin" ? [target.connectorSlug] : [];
  });
  const customConnectorIds = targets.flatMap((target) => {
    return target.kind === "custom" ? [target.customConnectorId] : [];
  });
  return or(
    connectorSlugs.length > 0
      ? and(
          isNotNull(table.connectorSlug),
          inArray(table.connectorSlug, connectorSlugs),
        )
      : undefined,
    customConnectorIds.length > 0
      ? and(
          isNotNull(table.customConnectorId),
          inArray(table.customConnectorId, customConnectorIds),
        )
      : undefined,
  );
}

function identitySelection() {
  return {
    authMethod: connectors.authMethod,
    automaticAuthType: connectors.automaticAuthType,
    connectorId: connectors.id,
    connectorSlug: connectors.connectorSlug,
    customConnectorId: connectors.customConnectorId,
    needsReconnect: connectors.needsReconnect,
    storageVersion: connectors.storageVersion,
    tokenExpiresAt: connectors.tokenExpiresAt,
  };
}

export function connectorAccountResolutionReadPlan(args: {
  readonly orgId: string;
  readonly userId: string;
  readonly requests: readonly ConnectorAccountResolutionRequest[];
}) {
  const requests = [...normalizeRequests(args.requests).values()];
  const sourceIds = requests.flatMap((request) => {
    return request.selection.kind === "exact"
      ? [request.selection.sourceId]
      : [];
  });
  const targets = requests.flatMap((request) => {
    return request.selection.kind === "default" ? [request.target] : [];
  });
  return {
    requests,
    columns: identitySelection(),
    exactWhere:
      sourceIds.length > 0
        ? and(
            eq(connectors.orgId, args.orgId),
            eq(connectors.userId, args.userId),
            inArray(connectors.id, sourceIds),
          )
        : undefined,
    defaultWhere:
      targets.length > 0
        ? and(
            eq(connectors.orgId, args.orgId),
            eq(connectors.userId, args.userId),
            eq(connectors.isDefault, true),
            connectorAccountTargetCondition(targets),
          )
        : undefined,
  };
}

function rowsByTarget(
  rows: readonly ConnectorAccountIdentityRow[],
): ReadonlyMap<string, readonly ConnectorAccountIdentityRow[]> {
  const grouped = new Map<string, ConnectorAccountIdentityRow[]>();
  for (const row of rows) {
    const key = connectorAccountTargetKey(connectorAccountTargetFromRow(row));
    const values = grouped.get(key) ?? [];
    values.push(row);
    grouped.set(key, values);
  }
  return grouped;
}

function resolved(
  row: ConnectorAccountIdentityRow,
): ConnectorAccountResolution {
  return {
    kind: "resolved",
    account: {
      authMethod: row.authMethod,
      automaticAuthType: row.automaticAuthType,
      connectorId: row.connectorId,
      ...(row.needsReconnect !== undefined
        ? { needsReconnect: row.needsReconnect }
        : {}),
      storageVersion: row.storageVersion,
      target: connectorAccountTargetFromRow(row),
      ...(row.tokenExpiresAt !== undefined
        ? { tokenExpiresAt: row.tokenExpiresAt }
        : {}),
    },
  };
}

export async function readConnectorAccountResolutions(
  db: ReadonlyDb,
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly requests: readonly ConnectorAccountResolutionRequest[];
  },
): Promise<ReadonlyMap<string, ConnectorAccountResolution>> {
  const plan = connectorAccountResolutionReadPlan(args);
  if (plan.requests.length === 0) {
    return new Map();
  }
  const [exactRows, defaultRows] = await Promise.all([
    plan.exactWhere
      ? db.select(plan.columns).from(connectors).where(plan.exactWhere)
      : [],
    plan.defaultWhere
      ? db.select(plan.columns).from(connectors).where(plan.defaultWhere)
      : [],
  ]);
  return connectorAccountResolutionsFromRows({
    requests: plan.requests,
    exactRows,
    defaultRows,
  });
}

export function connectorAccountResolutionsFromRows(args: {
  readonly requests: readonly ConnectorAccountResolutionRequest[];
  readonly exactRows: readonly ConnectorAccountIdentityRow[];
  readonly defaultRows: readonly ConnectorAccountIdentityRow[];
}): ReadonlyMap<string, ConnectorAccountResolution> {
  const requests = normalizeRequests(args.requests);
  if (requests.size === 0) {
    return new Map();
  }
  const normalizedRequests = [...requests.values()];
  const { exactRows, defaultRows } = args;
  const exactById = new Map(
    exactRows.map((row) => {
      return [row.connectorId, row] as const;
    }),
  );
  const defaultByTarget = rowsByTarget(defaultRows);
  const resolutions = new Map<string, ConnectorAccountResolution>();
  for (const [key, request] of requests) {
    if (request.selection.kind === "exact") {
      const row = exactById.get(request.selection.sourceId);
      resolutions.set(
        key,
        !row
          ? { kind: "missing" }
          : connectorAccountTargetKey(connectorAccountTargetFromRow(row)) ===
              key
            ? resolved(row)
            : { kind: "mismatch" },
      );
      continue;
    }
    const rows = defaultByTarget.get(key);
    if (!rows || rows.length === 0) {
      resolutions.set(key, { kind: "missing-default" });
    } else if (rows.length > 1) {
      resolutions.set(key, { kind: "ambiguous" });
    } else {
      const [row] = rows;
      if (!row) {
        throw new Error("Expected one resolved connector account");
      }
      resolutions.set(key, resolved(row));
    }
  }
  const outcomeCounts = {
    resolved: 0,
    missing: 0,
    mismatch: 0,
    missingDefault: 0,
    ambiguous: 0,
  };
  for (const resolution of resolutions.values()) {
    switch (resolution.kind) {
      case "resolved": {
        outcomeCounts.resolved += 1;
        break;
      }
      case "missing": {
        outcomeCounts.missing += 1;
        break;
      }
      case "mismatch": {
        outcomeCounts.mismatch += 1;
        break;
      }
      case "missing-default": {
        outcomeCounts.missingDefault += 1;
        break;
      }
      case "ambiguous": {
        outcomeCounts.ambiguous += 1;
        break;
      }
    }
  }
  L.debug("Resolved connector accounts", {
    requestCount: requests.size,
    exactRequestCount: normalizedRequests.filter((request) => {
      return request.selection.kind === "exact";
    }).length,
    defaultRequestCount: normalizedRequests.filter((request) => {
      return request.selection.kind === "default";
    }).length,
    ...outcomeCounts,
  });
  return resolutions;
}

export function resolvedConnectorAccountIdsByTarget(
  resolutions: ReadonlyMap<string, ConnectorAccountResolution>,
): ReadonlyMap<string, string> {
  const resolved = new Map<string, string>();
  for (const [targetKey, resolution] of resolutions) {
    if (resolution.kind === "resolved") {
      resolved.set(targetKey, resolution.account.connectorId);
    }
  }
  return resolved;
}
