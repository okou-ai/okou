import { command } from "ccstate";
import { and, desc, eq, inArray } from "drizzle-orm";
import { auditEvents } from "@okouai/db/schema/audit-event";
import { connectors } from "@okouai/db/runtime/connector";
import type { NetworkLogEntry } from "@okouai/api-contracts/contracts/runs";
import { writeDb$ } from "../external/db";

interface AuditOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly runId: string;
  readonly threadId: string | null;
}
interface AccountSnapshot {
  readonly accountId: string;
  readonly connectorSlug: string | null;
  readonly customConnectorId: string | null;
  readonly displayName: string | null;
}
function requestAuditValues(
  owner: AuditOwner,
  row: NetworkLogEntry,
  accounts: ReadonlyMap<string, AccountSnapshot>,
): (typeof auditEvents.$inferInsert)[] {
  const account = row.firewall_source_id
    ? accounts.get(row.firewall_source_id)
    : undefined;
  const occurredAt = new Date(row.timestamp);
  if (!account || !Number.isFinite(occurredAt.getTime())) {
    return [];
  }
  const outcome =
    row.action === "DENY" || row.action === "BLOCK"
      ? "denied"
      : row.status !== undefined && row.status >= 200 && row.status < 400
        ? "success"
        : "failure";
  return [
    {
      ...owner,
      ...account,
      type: "connector",
      action: "request.completed",
      outcome,
      actorType: "agent",
      actorUserId: owner.userId,
      source: "runner.network",
      sourceEventId: `${owner.runId}:network:${row.audit_event_id}`,
      occurredAt,
      details: {
        displayName: account.displayName,
        ...(row.host ? { host: row.host } : {}),
        ...(row.method ? { method: row.method } : {}),
        ...(row.firewall_permission
          ? { permission: row.firewall_permission }
          : {}),
        ...(row.status !== undefined ? { status: row.status } : {}),
        ...(outcome !== "success"
          ? {
              reason:
                outcome === "denied"
                  ? "policy_or_credential_blocked"
                  : "request_failed",
            }
          : {}),
      },
    },
  ];
}

/** New Runner rows carry stable event and exact account identities. Old rows stay telemetry-only. */
export const recordConnectorRequestAudit$ = command(
  async (
    { set },
    owner: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string;
      readonly threadId: string | null;
    },
    entries: readonly NetworkLogEntry[],
  ) => {
    const rows = entries.filter((row) => {
      return (
        row.type === "http" && row.audit_event_id && row.firewall_source_id
      );
    });
    if (rows.length === 0) {
      return;
    }
    const ids = [
      ...new Set(
        rows.flatMap((row) => {
          return row.firewall_source_id ? [row.firewall_source_id] : [];
        }),
      ),
    ];
    const db = set(writeDb$);
    const accounts = await db
      .select({
        accountId: connectors.id,
        connectorSlug: connectors.connectorSlug,
        customConnectorId: connectors.customConnectorId,
        displayName: connectors.displayName,
      })
      .from(connectors)
      .where(
        and(
          eq(connectors.orgId, owner.orgId),
          eq(connectors.userId, owner.userId),
          inArray(connectors.id, ids),
        ),
      );
    const byId = new Map(
      accounts.map((account) => {
        return [account.accountId, account];
      }),
    );
    const missing = ids.filter((id) => {
      return !byId.has(id);
    });
    if (missing.length > 0) {
      // A completed call can be uploaded after the account has been disconnected.
      const history = await db
        .selectDistinctOn([auditEvents.accountId], {
          accountId: auditEvents.accountId,
          connectorSlug: auditEvents.connectorSlug,
          customConnectorId: auditEvents.customConnectorId,
          details: auditEvents.details,
        })
        .from(auditEvents)
        .where(
          and(
            eq(auditEvents.orgId, owner.orgId),
            eq(auditEvents.userId, owner.userId),
            eq(auditEvents.type, "connector"),
            inArray(auditEvents.accountId, missing),
          ),
        )
        .orderBy(auditEvents.accountId, desc(auditEvents.sequence));
      for (const row of history) {
        if (row.accountId) {
          byId.set(row.accountId, {
            ...row,
            accountId: row.accountId,
            displayName: row.details.displayName ?? null,
          });
        }
      }
    }
    const values = rows.flatMap((row) => {
      return requestAuditValues(owner, row, byId);
    });
    for (let offset = 0; offset < values.length; offset += 500) {
      await db
        .insert(auditEvents)
        .values(values.slice(offset, offset + 500))
        .onConflictDoNothing({
          target: [
            auditEvents.orgId,
            auditEvents.userId,
            auditEvents.sourceEventId,
          ],
        });
    }
  },
);
