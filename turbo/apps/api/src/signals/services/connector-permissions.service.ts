import { customConnectorVisibleTo } from "./custom-connector-access";
import type {
  ApplyConnectorPermissions,
  ConnectorPermissions,
} from "@okouai/api-contracts/contracts/connector-permissions";
import { productAllowsTool } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import {
  currentToolRoute$,
  toolRulesWhere,
  routeForOwner,
} from "./connector-tool-policy";
import type { ToolOwner, ToolView } from "./connector-tool-route";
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
import { and, asc, eq, gt, isNull, inArray, or } from "drizzle-orm";
import { object, uuid } from "zod";

import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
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
  const route$ = routeForOwner(
    computed(async (get) => {
      const owner = await get(scope$);
      return owner?.target.kind === "builtin"
        ? { ...owner, slug: owner.target.connectorSlug }
        : null;
    }),
  );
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
    const view = await get(route$);
    if (view.kind === "unavailable") {
      return null;
    }
    const at = nowDate();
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
          eq(
            connectorPermissionGrants.permissionType,
            view.kind === "tools" ? "tool" : "http",
          ),
          view.kind === "http"
            ? or(
                isNull(connectorPermissionGrants.expiresAt),
                gt(connectorPermissionGrants.expiresAt, at),
              )
            : undefined,
        ),
      )
      .orderBy(asc(connectorPermissionGrants.permission));
    return {
      target: owner.target,
      ...(view.kind === "tools" ? { toolRevision: view.revision } : {}),
      grants: rows.flatMap((row) => {
        if (row.expiresAt && row.expiresAt <= at) {
          // Expired presets resume their current default. Keep other tool names visible.
          if (
            view.kind !== "tools" ||
            Object.hasOwn(view.policy.tools, row.permission)
          ) {
            return [];
          }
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

export interface VerifiedToolApproval extends ToolOwner {
  readonly name: string;
  readonly nextRevision: string;
  readonly answeredAt: Date;
  readonly catalogHash: string;
  readonly binding: string;
}
type ToolPermissionOwner = ConnectorAccessOwner & {
  verifiedTool?: VerifiedToolApproval;
};
const applyToolPermissions$ = command(
  async (
    { set },
    owner: ToolPermissionOwner,
    apply: ApplyConnectorPermissions,
    view: ToolView,
    signal: AbortSignal,
  ) => {
    const verified = owner.verifiedTool;
    if (
      owner.target.kind !== "builtin" ||
      (verified &&
        (verified.orgId !== owner.orgId ||
          verified.userId !== owner.userId ||
          verified.slug !== owner.target.connectorSlug ||
          verified.catalogHash !== view.catalogHash ||
          verified.binding !== view.binding))
    ) {
      return "Approval expired";
    }
    const db = set(writeDb$);
    const slug = owner.target.connectorSlug;
    const unknown: string[] = [];
    for (const { permission, action } of apply.grants) {
      if (!productAllowsTool(slug, permission)) {
        return "Unknown connector permission";
      }
      if (
        !Object.hasOwn(view.policy.tools, permission) &&
        !(verified?.name === permission && action === "allow")
      ) {
        unknown.push(permission);
      }
    }
    // Only a verified call may introduce a new name. An HTTP grant with the
    // same name cannot make an unknown tool editable.
    if (unknown.length) {
      const existing = await db
        .select({ name: connectorPermissionGrants.permission })
        .from(connectorPermissionGrants)
        .where(
          and(
            toolRulesWhere({ orgId: owner.orgId, userId: owner.userId, slug }),
            inArray(connectorPermissionGrants.permission, unknown),
          ),
        );
      signal.throwIfAborted();
      if (existing.length !== unknown.length) {
        return "Unknown connector permission";
      }
    }
    const result = parseRawRows(
      object({ id: uuid() }),
      await db.execute(
        connectorPermissionMutationSql(
          owner,
          apply,
          verified?.answeredAt ?? nowDate(),
          {
            view,
            nextRevision: verified?.nextRevision,
          },
        ),
      ),
    );
    signal.throwIfAborted();
    return result.length
      ? ("updated" as const)
      : "Permission settings changed. Reload before saving.";
  },
);

export const applyConnectorPermissions$ = command(
  async (
    { set },
    owner: ToolPermissionOwner,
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
    if (owner.target.kind === "builtin") {
      const key = {
        orgId: owner.orgId,
        userId: owner.userId,
        slug: owner.target.connectorSlug,
      };
      const view = await set(currentToolRoute$, key);
      signal.throwIfAborted();
      if (
        view.kind === "unavailable" ||
        apply.toolRevision !==
          (view.kind === "tools" ? view.revision : undefined)
      ) {
        return "Permission settings changed. Reload before saving.";
      }
      if (view.kind === "tools") {
        return set(applyToolPermissions$, owner, apply, view, signal);
      }
    }
    const [definition] =
      owner.target.kind === "custom"
        ? await db
            .select({
              slug: orgCustomConnectors.slug,
              authMode: orgCustomConnectors.authMode,
              prefixTemplates: orgCustomConnectors.prefixTemplates,
              permissionBundleRef: orgCustomConnectors.permissionBundleRef,
              oauthProviderAdapter:
                orgCustomConnectorOauthConfigs.providerAdapter,
            })
            .from(orgCustomConnectors)
            .leftJoin(
              orgCustomConnectorOauthConfigs,
              and(
                eq(
                  orgCustomConnectorOauthConfigs.connectorId,
                  orgCustomConnectors.id,
                ),
                eq(
                  orgCustomConnectorOauthConfigs.orgId,
                  orgCustomConnectors.orgId,
                ),
              ),
            )
            .where(
              and(
                eq(orgCustomConnectors.orgId, owner.orgId),
                customConnectorVisibleTo(owner.userId),
                eq(orgCustomConnectors.id, owner.target.customConnectorId),
              ),
            )
            .limit(1)
        : [];
    signal.throwIfAborted();
    const permissionBundleRef = definition
      ? effectiveCustomConnectorPermissionBundleRef(definition)
      : null;
    const slug =
      owner.target.kind === "builtin"
        ? owner.target.connectorSlug
        : permissionBundleRef
          ? customConnectorPermissionBundleDependencySlug(permissionBundleRef)
          : null;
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
    const names =
      owner.target.kind === "builtin"
        ? (
            await snapshot.serverFirewalls.loadPermissionIndex(
              owner.target.connectorSlug,
            )
          )?.permissionNames
        : permissionBundleRef
          ? (
              await loadCustomConnectorPermissionBundle({
                catalog: snapshot.serverFirewalls,
                ref: permissionBundleRef,
              })
            )?.permissionNames
          : undefined;
    signal.throwIfAborted();
    if (
      apply.grants.some((grant) => {
        return (
          grant.permission !== UNKNOWN_PERMISSION_GRANT &&
          !names?.has(grant.permission)
        );
      })
    ) {
      return "Unknown connector permission";
    }
    const rows = parseRawRows(
      object({ id: uuid() }),
      await db.execute(connectorPermissionMutationSql(owner, apply, nowDate())),
    );
    signal.throwIfAborted();
    return rows.length > 0 ? ("updated" as const) : ("not_found" as const);
  },
);
