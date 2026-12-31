import {
  connectorMutation,
  connectorPermissionMutation,
} from "./connector-mutation";
import { command } from "ccstate";
import { and, eq, sql, type SQL } from "drizzle-orm";
import { object, uuid } from "zod";
import { connectors } from "@okouai/db/runtime/connector";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import type { ChatAction } from "@okouai/api-contracts/contracts/chat-actions";
import {
  computerAccessHours,
  type ComputerAccessDuration,
} from "@okouai/api-contracts/validators/computer-access";
import { parseRawRows } from "../../lib/db-raw-rows";
import { db$, writeDb$ } from "../external/db";
import {
  auditDetailsSql,
  auditEventSql,
  connectorAccountAuditSql,
} from "./audit-event-sql";
import { connectorAccessAccountOwner } from "./connector-access-owner";
import {
  builtinPermissionRules$,
  publishConnectorPermissionChanges$,
} from "./connector-permissions.service";
import { synchronizeChatConnectorAutomationAccounts$ } from "./chat-connector-automation-accounts.service";
import type { ActionOwner, ActionWrite } from "./chat-action-continuation";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";
import { publishConnectorAccountAccessChangedSafely$ } from "../external/realtime";

type Permission = Extract<ChatAction, { actionType: "connector.permission" }>;
type Account = Extract<ChatAction, { actionType: "connector.account" }>;
function builtin(owner: ActionOwner, connectorSlug: string) {
  return {
    orgId: owner.orgId,
    userId: owner.userId,
    target: { kind: "builtin" as const, connectorSlug },
  };
}
export const checkPermissions$ = command(
  async (
    { get, set },
    owner: ActionOwner,
    { arguments: { items } }: Permission,
    signal: AbortSignal,
  ) => {
    const slugs = new Set(
      items.map((i) => {
        return i.connectorSlug;
      }),
    );
    for (const slug of slugs) {
      const scoped = builtin(owner, slug);
      const [account] = await get(db$)
        .select({ id: connectors.id })
        .from(connectors)
        .where(
          and(
            connectorAccessAccountOwner(scoped),
            eq(connectors.needsReconnect, false),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      if (!account) {
        return false;
      }
      const rules = await set(builtinPermissionRules$, scoped, signal);
      signal.throwIfAborted();
      if (
        items.some((i) => {
          return i.connectorSlug === slug && !rules?.presets?.has(i.permission);
        })
      ) {
        return false;
      }
    }
    return true;
  },
);
export function accountGuard(owner: ActionOwner, request: Account) {
  const { connectionId, target } = request.arguments;
  return and(
    connectorAccessAccountOwner({ ...owner, target }),
    eq(connectors.id, connectionId),
    eq(connectors.needsReconnect, false),
  );
}
function expiry(duration: ComputerAccessDuration) {
  const hours = computerAccessHours[duration];
  return hours === null
    ? sql`NULL::timestamp`
    : sql`timezone('UTC',statement_timestamp())+${hours}::int*interval '1 hour'`;
}
function accountGrant(
  owner: ActionOwner,
  request: Account,
  write: ActionWrite,
  expires: SQL,
) {
  const guard = accountGuard(owner, request);
  const facts = sql`jsonb_build_object('existingAccount',EXISTS(SELECT 1 FROM ${connectors} WHERE ${guard} AND ${memberConnectorAccountAllowedSql()}),'grantUntil',to_char(${expires},'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'))`;
  return sql`WITH claimed AS (${write.claim(sql`EXISTS (SELECT 1 FROM ${connectors} WHERE ${guard})`, facts)}),
 saved AS (
 UPDATE ${connectors} SET chat_access_allowed=true,chat_access_expires_at=${expires},updated_at=timezone('UTC',statement_timestamp())
 WHERE ${guard} AND EXISTS (SELECT 1 FROM claimed) AND NOT (${memberConnectorAccountAllowedSql()})
 RETURNING ${connectorMutation()} AS stream_seq, ${connectorAccountAuditSql("account.access_changed")} AS audit_id
 )${write.continuation} SELECT id FROM claimed`;
}
function permissionGrant(
  owner: ActionOwner,
  request: Permission,
  write: ActionWrite,
  expires: SQL,
) {
  const values = request.arguments.items.map((i) => {
    return sql`(${i.connectorSlug}::varchar,${i.permission}::varchar)`;
  });
  const resource = sql`NOT EXISTS (SELECT 1 FROM requested r WHERE NOT EXISTS (
  SELECT 1 FROM ${connectors} WHERE ${connectors.orgId}=${owner.orgId} AND ${connectors.userId}=${owner.userId}
  AND ${connectors.connectorSlug}=r.slug AND NOT ${connectors.needsReconnect}))`;
  const audit = auditEventSql({
    orgId: owner.orgId,
    userId: owner.userId,
    type: "connector",
    action: "permission.changed",
    connectorSlug: grants.connectorSlug,
    details: auditDetailsSql({
      permissions: sql`jsonb_build_array(jsonb_build_object('permission',${grants.permission},'action','allow','expiresAt',to_char(${grants.expiresAt},'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')))`,
    }),
  });
  const facts = sql`jsonb_build_object('grantUntil',to_char(${expires},'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),'retained', ARRAY(
   SELECT r.slug || ' · ' || r.permission FROM requested r JOIN ${grants} g
   ON g.connector_slug=r.slug AND g.permission=r.permission
   WHERE g.org_id=${owner.orgId} AND g.user_id=${owner.userId} AND g.action='allow'
   AND (g.expires_at IS NULL OR g.expires_at > timezone('UTC',statement_timestamp()))
   ORDER BY r.slug,r.permission))`;
  return sql`WITH requested(slug,permission) AS (VALUES ${sql.join(values, sql`, `)}),
 claimed AS (${write.claim(resource, facts)}),
 saved AS (INSERT INTO ${grants} (org_id,user_id,connector_slug,permission,action,expires_at)
 SELECT ${owner.orgId},${owner.userId},slug,permission,'allow',${expires}
 FROM requested CROSS JOIN claimed ORDER BY slug,permission
 ON CONFLICT (org_id,user_id,connector_slug,permission) WHERE connector_slug IS NOT NULL
 DO UPDATE SET action='allow',expires_at=excluded.expires_at
 WHERE ${grants.action}<>'allow' OR ${grants.expiresAt}<=timezone('UTC',statement_timestamp())
 RETURNING ${connectorPermissionMutation()} AS stream_seq, ${audit} AS audit_id)
 ${write.continuation} SELECT id FROM claimed`;
}
export const commitConnectorGrant$ = command(
  async (
    { set },
    owner: ActionOwner,
    request: Permission | Account,
    {
      write,
      duration,
    }: { write: ActionWrite; duration: ComputerAccessDuration },
    signal: AbortSignal,
  ) => {
    const expires = expiry(duration);
    const statement =
      request.actionType === "connector.account"
        ? accountGrant(owner, request, write, expires)
        : permissionGrant(owner, request, write, expires);
    const [saved] = parseRawRows(
      object({ id: uuid() }),
      await set(writeDb$).execute(statement),
    );
    signal.throwIfAborted();
    if (!saved) {
      return false;
    }
    if (request.actionType === "connector.account") {
      await set(
        synchronizeChatConnectorAutomationAccounts$,
        { ...owner, target: request.arguments.target },
        signal,
      );
      signal.throwIfAborted();
      await set(publishConnectorAccountAccessChangedSafely$, owner);
    } else {
      for (const slug of new Set(
        request.arguments.items.map((i) => {
          return i.connectorSlug;
        }),
      )) {
        await set(
          publishConnectorPermissionChanges$,
          builtin(owner, slug),
          signal,
        );
        signal.throwIfAborted();
      }
    }
    return true;
  },
);
