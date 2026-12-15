import { customConnectorVisibleTo } from "./custom-connector-access";
import type {
  ApplyConnectorPermissions,
  ConnectorPermissions,
} from "@okouai/api-contracts/contracts/connector-permissions";
import { productAllowsTool } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import {
  currentToolRoute$,
  presetServer,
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
import { and, asc, eq, gt, isNull, isNotNull, or } from "drizzle-orm";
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
          view.kind === "tools"
            ? isNotNull(connectorPermissionGrants.toolOrigin)
            : isNull(connectorPermissionGrants.toolOrigin),
          or(
            isNull(connectorPermissionGrants.expiresAt),
            gt(connectorPermissionGrants.expiresAt, at),
            view.kind === "tools"
              ? eq(connectorPermissionGrants.toolOrigin, "personal")
              : undefined,
          ),
        ),
      )
      .orderBy(asc(connectorPermissionGrants.permission));
    return {
      target: owner.target,
      ...(view.kind === "tools" ? { toolRevision: view.revision } : {}),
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

export interface VerifiedToolApproval extends ToolOwner {
  readonly name: string;
  readonly server: string;
  readonly schema: string;
  readonly nextRevision: string;
  readonly answeredAt: Date;
  readonly catalogHash: string;
  readonly binding: string;
}
type ToolPermissionOwner = ConnectorAccessOwner & {
  verifiedTool?: VerifiedToolApproval;
};
type ExistingTool = {
  name: string;
  server: string | null;
  origin: "preset" | "personal" | null;
  schema: string | null;
};

function storedToolMetadata(
  old: ExistingTool | undefined,
  approved: VerifiedToolApproval | undefined,
  preset: string | undefined,
) {
  const origin =
    old?.origin ?? (preset ? ("preset" as const) : ("personal" as const));
  return { origin, schema: old?.schema ?? approved?.schema ?? null };
}
function resolveToolGrant(
  view: ToolView,
  name: string,
  old: ExistingTool | undefined,
  approved: VerifiedToolApproval | undefined,
) {
  const preset = presetServer(view.policy, name);
  const server = preset ?? old?.server ?? approved?.server;
  if (
    !server ||
    !Object.hasOwn(view.policy.servers, server) ||
    (old && old.server !== server) ||
    (approved && approved.server !== server)
  ) {
    return null;
  }
  if (!preset && old?.origin !== "personal" && !approved) {
    return null;
  }
  return { server, ...storedToolMetadata(old, approved, preset) };
}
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
    const rules = await db
      .select({
        name: connectorPermissionGrants.permission,
        server: connectorPermissionGrants.toolServer,
        origin: connectorPermissionGrants.toolOrigin,
        schema: connectorPermissionGrants.toolSchema,
      })
      .from(connectorPermissionGrants)
      .where(
        and(
          connectorPermissionGrantOwner(owner),
          isNotNull(connectorPermissionGrants.toolOrigin),
        ),
      );
    signal.throwIfAborted();
    const byName = new Map(
      rules.map((row) => {
        return [row.name, row];
      }),
    );
    const metadata = new Map<
      string,
      NonNullable<ReturnType<typeof resolveToolGrant>>
    >();
    for (const grant of apply.grants) {
      const name = grant.permission;
      if (!productAllowsTool(owner.target.connectorSlug, name)) {
        return "Unknown connector permission";
      }
      const approved =
        verified?.name === name && grant.action === "allow"
          ? verified
          : undefined;
      const resolved = resolveToolGrant(view, name, byName.get(name), approved);
      if (!resolved) {
        return "Unknown connector permission";
      }
      metadata.set(name, resolved);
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
            metadata,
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
