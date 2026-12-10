import { auditEventSql, connectorAccountAuditSql } from "./audit-event-sql";
import type { ConnectorAccountTarget } from "@okouai/api-contracts/contracts/connector-accounts";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { connectors } from "@okouai/db/runtime/connector";
import { chatThreadConnectorSelections } from "@okouai/db/schema/chat-thread-connector-selection";
import { and, eq, sql } from "drizzle-orm";
import {
  connectorAccessAccountOwner,
  type ConnectorAccessOwner,
} from "./connector-access-owner";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";

export interface ChatConnectorAccessOwner extends ConnectorAccessOwner {
  readonly chatThreadId: string;
}

export function connectorAccessThreadOwner(owner: ChatConnectorAccessOwner) {
  return and(
    eq(chatThreads.id, owner.chatThreadId),
    eq(chatThreads.userId, owner.userId),
    eq(chatThreads.orgId, owner.orgId),
  );
}

export function connectorAccessSelectionTarget(target: ConnectorAccountTarget) {
  return target.kind === "builtin"
    ? eq(chatThreadConnectorSelections.connectorSlug, target.connectorSlug)
    : eq(
        chatThreadConnectorSelections.customConnectorId,
        target.customConnectorId,
      );
}

function selectionConflictTarget(target: ConnectorAccountTarget) {
  return target.kind === "builtin"
    ? sql`(chat_thread_id, connector_slug) WHERE connector_slug IS NOT NULL`
    : sql`(chat_thread_id, custom_connector_id) WHERE custom_connector_id IS NOT NULL`;
}

export function saveChatConnectorCurrentSql(
  owner: ChatConnectorAccessOwner,
  connectionId: string,
) {
  return sql`INSERT INTO ${chatThreadConnectorSelections} (chat_thread_id, connector_id, connector_slug, custom_connector_id)
    SELECT ${chatThreads.id}, ${connectors.id}, ${connectors.connectorSlug}, ${connectors.customConnectorId}
    FROM ${chatThreads}
    JOIN ${connectors} ON ${connectorAccessAccountOwner(owner)}
    WHERE ${connectorAccessThreadOwner(owner)} AND ${eq(connectors.id, connectionId)}
      AND ${memberConnectorAccountAllowedSql()}
    ON CONFLICT ${selectionConflictTarget(owner.target)} DO UPDATE SET connector_id = excluded.connector_id
    RETURNING connector_id, ${auditEventSql({
      ...owner,
      type: "connector",
      action: "account.selected",
      accountId: sql`connector_id`,
      connectorSlug:
        owner.target.kind === "builtin" ? owner.target.connectorSlug : null,
      customConnectorId:
        owner.target.kind === "custom" ? owner.target.customConnectorId : null,
      threadId: owner.chatThreadId,
    })} AS audit_event_id`;
}

export function approvalExpirySql(expiresAt: Date) {
  return sql`CASE
    WHEN ${connectors.chatAccessAllowed}
      THEN CASE WHEN ${connectors.chatAccessExpiresAt} IS NULL THEN NULL
        ELSE greatest(${connectors.chatAccessExpiresAt}, ${sql.param(expiresAt, connectors.chatAccessExpiresAt)}) END
    ELSE ${sql.param(expiresAt, connectors.chatAccessExpiresAt)}
  END`;
}

/** Compatibility for installed clients that verify the Chat selection. */
export function approveMemberConnectorAccountSql(
  owner: ChatConnectorAccessOwner,
  connectionId: string,
  at: Date,
  expiresAt: Date,
) {
  return sql`WITH approved AS (
    UPDATE ${connectors}
    SET chat_access_allowed = true,
        chat_access_expires_at = ${approvalExpirySql(expiresAt)},
        updated_at = ${sql.param(at, connectors.updatedAt)}
    FROM ${chatThreads}
    WHERE ${connectorAccessThreadOwner(owner)}
      AND ${connectorAccessAccountOwner(owner)}
      AND ${eq(connectors.id, connectionId)}
      AND (${connectors.chatAccessAllowed} IS DISTINCT FROM true
        OR ${connectors.chatAccessExpiresAt} IS DISTINCT FROM ${approvalExpirySql(expiresAt)})
    RETURNING ${chatThreads.id} AS thread_id, ${connectors.id} AS account_id,
      ${connectors.connectorSlug}, ${connectors.customConnectorId}, ${connectorAccountAuditSql("account.access_changed", { threadId: owner.chatThreadId })} AS audit_event_id
  ) INSERT INTO ${chatThreadConnectorSelections} (chat_thread_id, connector_id, connector_slug, custom_connector_id)
    SELECT thread_id, account_id, connector_slug, custom_connector_id FROM approved
    UNION ALL
    SELECT ${chatThreads.id}, ${connectors.id}, ${connectors.connectorSlug}, ${connectors.customConnectorId}
    FROM ${chatThreads} JOIN ${connectors} ON ${connectorAccessAccountOwner(owner)}
    WHERE ${connectorAccessThreadOwner(owner)} AND ${eq(connectors.id, connectionId)}
      AND NOT EXISTS (SELECT 1 FROM approved)
    ON CONFLICT ${selectionConflictTarget(owner.target)} DO UPDATE SET connector_id = excluded.connector_id
    RETURNING connector_id, ${auditEventSql({
      ...owner,
      type: "connector",
      action: "account.selected",
      accountId: sql`connector_id`,
      connectorSlug:
        owner.target.kind === "builtin" ? owner.target.connectorSlug : null,
      customConnectorId:
        owner.target.kind === "custom" ? owner.target.customConnectorId : null,
      threadId: owner.chatThreadId,
    })} AS audit_event_id`;
}
