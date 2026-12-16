import { onlyServiceRoutes } from "@okouai/connectors/connector-catalog/artifacts/mcp-endpoint";
import { personalPermissionCondition } from "./connector-tool-policy";
import { customConnectorVisibleTo } from "./custom-connector-access";
import type {
  ApplyConnectorPermissions,
  ConnectorPermissions,
} from "@okouai/api-contracts/contracts/connector-permissions";
import { eligiblePresets } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { deriveConnectorCatalogFirewallPermissions } from "@okouai/connectors/connector-catalog/artifacts/relationships";
import { UNKNOWN_PERMISSION_GRANT } from "@okouai/connectors/firewall-types";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { connectors } from "@okouai/db/runtime/connector";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { orgCustomConnectorOauthConfigs } from "@okouai/db/schema/org-custom-connector-oauth-config";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { command, computed, type Computed } from "ccstate";
import { and, asc, eq, exists, gt, inArray, isNull, or } from "drizzle-orm";
import { object, uuid } from "zod";

import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishConnectorPermissionUpdatedSafely } from "../external/realtime";
import { publishConnectorRuntimeSyncWakeups$ } from "./connector-runtime-wakeup.service";
import {
  connectorAccessAccountOwner,
  type ConnectorAccessOwner,
} from "./connector-access-owner";
import {
  connectorCatalogCurrentWhere,
  connectorRuntimeSlugSelectionReadPlan,
  connectorRuntimeSlugSelectionFromRows,
} from "./connector-catalog-slug-source.service";
import {
  customConnectorPermissionBundleDependencySlug,
  loadCustomConnectorPermissionBundle,
} from "./custom-connector-permission-bundle.service";
import { effectiveCustomConnectorPermissionBundleRef } from "./feishu-custom-connector-permissions";
import {
  connectorPermissionGrantOwner,
  connectorPermissionMutationSql,
} from "./connector-permissions-sql";

/** Only explicit member rules are stored; the catalog supplies default policies. */
export function connectorPermissions(
  scope$: Computed<
    ConnectorAccessOwner | null | Promise<ConnectorAccessOwner | null>
  >,
) {
  return computed(async (get): Promise<ConnectorPermissions | null> => {
    const owner = await get(scope$);
    if (!owner) {
      return null;
    }
    const db = get(db$);
    const [account] = await db
      .select({ id: connectors.id })
      .from(connectors)
      .where(connectorAccessAccountOwner(owner))
      .limit(1);
    if (!account) {
      return null;
    }
    const at = nowDate();
    // An expired personal name stays editable until reset. A catalog preset
    // simply returns to its default when its override expires.
    const personal =
      owner.target.kind === "builtin"
        ? exists(
            db
              .select({ slug: connectorCatalogEntries.slug })
              .from(connectorCatalog)
              .innerJoin(
                connectorCatalogEntries,
                eq(connectorCatalogEntries.hash, connectorCatalog.hash),
              )
              .where(
                and(
                  connectorCatalogCurrentWhere(),
                  eq(connectorCatalogEntries.slug, owner.target.connectorSlug),
                  personalPermissionCondition,
                ),
              ),
          )
        : undefined;
    const rows = await db
      .select({
        permission: connectorPermissionGrants.permission,
        action: connectorPermissionGrants.action,
        expiresAt: connectorPermissionGrants.expiresAt,
      })
      .from(connectorPermissionGrants)
      .where(
        and(
          connectorPermissionGrantOwner(owner),
          or(
            isNull(connectorPermissionGrants.expiresAt),
            gt(connectorPermissionGrants.expiresAt, at),
            personal,
          ),
        ),
      )
      .orderBy(asc(connectorPermissionGrants.permission));
    return {
      target: owner.target,
      grants: rows.map((row) => {
        if (row.expiresAt && row.expiresAt <= at) {
          return {
            permission: row.permission,
            action: "deny" as const,
            expiresAt: null,
          };
        }
        return {
          ...row,
          expiresAt: row.expiresAt?.toISOString() ?? null,
        };
      }),
    };
  });
}

const customPermissionNames$ = command(
  async ({ get }, owner: ConnectorAccessOwner, signal: AbortSignal) => {
    if (owner.target.kind !== "custom") {
      return undefined;
    }
    const db = get(db$);
    const [definition] = await db
      .select({
        slug: orgCustomConnectors.slug,
        authMode: orgCustomConnectors.authMode,
        prefixTemplates: orgCustomConnectors.prefixTemplates,
        permissionBundleRef: orgCustomConnectors.permissionBundleRef,
        oauthProviderAdapter: orgCustomConnectorOauthConfigs.providerAdapter,
      })
      .from(orgCustomConnectors)
      .leftJoin(
        orgCustomConnectorOauthConfigs,
        and(
          eq(
            orgCustomConnectorOauthConfigs.connectorId,
            orgCustomConnectors.id,
          ),
          eq(orgCustomConnectorOauthConfigs.orgId, orgCustomConnectors.orgId),
        ),
      )
      .where(
        and(
          eq(orgCustomConnectors.orgId, owner.orgId),
          customConnectorVisibleTo(owner.userId),
          eq(orgCustomConnectors.id, owner.target.customConnectorId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    const permissionBundleRef = definition
      ? effectiveCustomConnectorPermissionBundleRef(definition)
      : null;
    if (!permissionBundleRef) {
      return new Set([UNKNOWN_PERMISSION_GRANT]);
    }
    const slug =
      customConnectorPermissionBundleDependencySlug(permissionBundleRef);
    const catalogPlan = connectorRuntimeSlugSelectionReadPlan({
      connectorSlugs: slug === null ? [] : [slug],
    });
    const snapshot = connectorRuntimeSlugSelectionFromRows(
      catalogPlan.selection,
      await db
        .select(catalogPlan.columns)
        .from(connectorCatalog)
        .leftJoin(connectorCatalogEntries, catalogPlan.join)
        .where(connectorCatalogCurrentWhere()),
    );
    signal.throwIfAborted();
    const bundle = await loadCustomConnectorPermissionBundle({
      catalog: snapshot.serverFirewalls,
      ref: permissionBundleRef,
    });
    signal.throwIfAborted();
    return new Set([
      UNKNOWN_PERMISSION_GRANT,
      ...(bundle?.permissionNames ?? []),
    ]);
  },
);

const builtinPermissionNames$ = command(
  async (
    { get },
    owner: ConnectorAccessOwner,
    apply: ApplyConnectorPermissions,
    signal: AbortSignal,
  ) => {
    if (owner.target.kind !== "builtin") {
      return undefined;
    }
    const slug = owner.target.connectorSlug;
    const db = get(db$);
    const [entry] = await db
      .select({
        firewall: connectorCatalogEntries.firewall,
        mcp: connectorCatalogEntries.mcp,
      })
      .from(connectorCatalog)
      .innerJoin(
        connectorCatalogEntries,
        and(
          eq(connectorCatalogEntries.hash, connectorCatalog.hash),
          eq(connectorCatalogEntries.slug, slug),
        ),
      )
      .where(connectorCatalogCurrentWhere());
    signal.throwIfAborted();
    const firewall = entry?.firewall;
    if (!firewall) {
      return undefined;
    }
    const servicesOnly = onlyServiceRoutes(entry.mcp ?? undefined);
    if (servicesOnly && firewall.kind !== "mcp") {
      return new Set<string>();
    }
    if (firewall.kind === "none") {
      return new Set([UNKNOWN_PERMISSION_GRANT]);
    }
    if (firewall.kind !== "mcp") {
      return new Set(
        deriveConnectorCatalogFirewallPermissions(firewall.config.apis)
          .map(({ name }) => {
            return name;
          })
          .concat(UNKNOWN_PERMISSION_GRANT),
      );
    }
    const names = new Set(
      eligiblePresets(slug, firewall).map(([name]) => {
        return name;
      }),
    );
    if (firewall.http && !servicesOnly) {
      names.add(UNKNOWN_PERMISSION_GRANT);
    }
    // Only a confirmed request can introduce a custom name. A reset removes
    // that name from both the editor and the set of editable permissions.
    const custom = apply.grants.flatMap(({ permission }) => {
      return names.has(permission) ||
        permission === UNKNOWN_PERMISSION_GRANT ||
        Object.hasOwn(firewall.permissions, permission)
        ? []
        : [permission];
    });
    if (custom.length) {
      const existing = await db
        .select({ name: connectorPermissionGrants.permission })
        .from(connectorPermissionGrants)
        .where(
          and(
            connectorPermissionGrantOwner(owner),
            inArray(connectorPermissionGrants.permission, custom),
          ),
        );
      signal.throwIfAborted();
      for (const { name } of existing) {
        names.add(name);
      }
    }
    return names;
  },
);

export const applyConnectorPermissions$ = command(
  async (
    { set },
    owner: ConnectorAccessOwner,
    apply: ApplyConnectorPermissions,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const [account] = await db
      .select({ id: connectors.id })
      .from(connectors)
      .where(connectorAccessAccountOwner(owner))
      .limit(1);
    signal.throwIfAborted();
    if (!account) {
      return "not_found" as const;
    }
    if (apply.grants.length) {
      const names =
        owner.target.kind === "builtin"
          ? await set(builtinPermissionNames$, owner, apply, signal)
          : await set(customPermissionNames$, owner, signal);
      signal.throwIfAborted();
      if (
        apply.grants.some(({ permission }) => {
          return !names?.has(permission);
        })
      ) {
        return "Unknown connector permission";
      }
    }
    const rows = parseRawRows(
      object({ id: uuid() }),
      await db.execute(connectorPermissionMutationSql(owner, apply, nowDate())),
    );
    signal.throwIfAborted();
    return rows.length > 0 ? ("updated" as const) : ("not_found" as const);
  },
);

// Settings and tool approvals can change the same HTTP rule on a running agent.
export const publishConnectorPermissionChanges$ = command(
  async ({ set }, owner: ConnectorAccessOwner, signal: AbortSignal) => {
    await set(
      publishConnectorRuntimeSyncWakeups$,
      { scope: owner, targets: [owner.target] },
      signal,
    );
    await publishConnectorPermissionUpdatedSafely(owner.userId);
    signal.throwIfAborted();
  },
);
