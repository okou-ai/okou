import { randomUUID } from "node:crypto";
import { command } from "ccstate";
import {
  and,
  eq,
  exists,
  gt,
  inArray,
  isNull,
  lte,
  not,
  or,
  sql,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { object, uuid } from "zod";
import type { DesktopShellAuthorization } from "@okouai/api-contracts/contracts/desktop-shell-authorization";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { desktopShellAuthorizations } from "@okouai/db/schema/desktop-shell-authorization";
import { remoteDeviceMode } from "./remote-device-access";
import { computerUseCommands } from "@okouai/db/schema/computer-use-host";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { env } from "../../lib/env";
import { parseRawRows } from "../../lib/db-raw-rows";
import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishComputerUseAccessRevokedSafely } from "../external/realtime";
import {
  queuedShellCommandCondition,
  queuedShellAccessDeniedValues,
} from "./desktop-shell-grant";

const HOUR_MS = 60 * 60 * 1000;
type Owner = { readonly orgId: string; readonly userId: string };
type Row = typeof desktopShellAuthorizations.$inferSelect;

function shellHostSelected() {
  return sql`${chatThreads.computerUseHostId} IS NOT DISTINCT FROM ${computerUseHosts.id}`.mapWith(
    pgBooleanDecoder,
  );
}

function scope(owner: Owner, chatThreadId: string, computerUseHostId: string) {
  return and(
    eq(desktopShellAuthorizations.orgId, owner.orgId),
    eq(desktopShellAuthorizations.userId, owner.userId),
    eq(desktopShellAuthorizations.chatThreadId, chatThreadId),
    eq(desktopShellAuthorizations.computerUseHostId, computerUseHostId),
  );
}

function effectiveStatus(row: Row, now: Date): Row["status"] {
  if (row.status === "pending" && row.requestExpiresAt <= now) {
    return "expired";
  }
  if (
    row.status === "approved" &&
    row.grantExpiresAt !== null &&
    row.grantExpiresAt <= now
  ) {
    return "expired";
  }
  return row.status;
}

export const readDesktopShellAuthorization$ = command(
  async ({ get }, owner: Owner, id: string, signal: AbortSignal) => {
    const [context] = await get(db$)
      .select({
        row: desktopShellAuthorizations,
        computerName: computerUseHosts.displayName,
        hostAllowed: shellHostSelected(),
        sourceRunStatus: agentRuns.status,
        chatBusy: exists(
          new QueryBuilder()
            .select({ runId: activeAgentRuns.runId })
            .from(activeAgentRuns)
            .where(eq(activeAgentRuns.chatThreadId, chatThreads.id)),
        ).mapWith(pgBooleanDecoder),
      })
      .from(desktopShellAuthorizations)
      .innerJoin(
        chatThreads,
        and(
          eq(chatThreads.id, desktopShellAuthorizations.chatThreadId),
          eq(chatThreads.orgId, owner.orgId),
          eq(chatThreads.userId, owner.userId),
        ),
      )
      .innerJoin(
        computerUseHosts,
        and(
          eq(computerUseHosts.id, desktopShellAuthorizations.computerUseHostId),
          eq(computerUseHosts.orgId, owner.orgId),
          eq(computerUseHosts.userId, owner.userId),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .leftJoin(
        agentRuns,
        and(
          eq(agentRuns.id, desktopShellAuthorizations.requestedByRunId),
          eq(agentRuns.orgId, owner.orgId),
          eq(agentRuns.userId, owner.userId),
          eq(agentRuns.chatThreadId, chatThreads.id),
        ),
      )
      .where(
        and(
          eq(desktopShellAuthorizations.id, id),
          eq(desktopShellAuthorizations.orgId, owner.orgId),
          eq(desktopShellAuthorizations.userId, owner.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!context) {
      return null;
    }
    const { row, hostAllowed, sourceRunStatus, chatBusy } = context;
    const status = effectiveStatus(row, nowDate());
    const approvalBlockedReason: DesktopShellAuthorization["approvalBlockedReason"] =
      status !== "pending"
        ? null
        : sourceRunStatus === null
          ? "run_unavailable"
          : !["completed", "failed", "cancelled", "timeout"].includes(
                sourceRunStatus,
              )
            ? "run_active"
            : !hostAllowed
              ? "computer_changed"
              : chatBusy
                ? "chat_busy"
                : null;
    const authorization: DesktopShellAuthorization = {
      id: row.id,
      chatThreadId: row.chatThreadId,
      computerUseHostId: row.computerUseHostId,
      computerName: context.computerName,
      requestedByRunId: row.requestedByRunId,
      reason: row.reason,
      status,
      requestExpiresAt: row.requestExpiresAt.toISOString(),
      approvedAt: row.approvedAt?.toISOString() ?? null,
      grantExpiresAt: row.grantExpiresAt?.toISOString() ?? null,
      approvalBlockedReason,
      authorizationUrl: `${env("APP_URL")}/computer-use/shell/authorize/${row.id}`,
    };
    return { authorization };
  },
);

export const createDesktopShellAuthorization$ = command(
  async (
    { get, set },
    args: Owner & {
      readonly runId: string;
      readonly computerUseHostId: string;
      readonly reason: string;
    },
    signal: AbortSignal,
  ) => {
    const [run] = await get(db$)
      .select({ chatThreadId: chatThreads.id })
      .from(agentRuns)
      .innerJoin(
        chatThreads,
        and(
          eq(chatThreads.id, agentRuns.chatThreadId),
          eq(chatThreads.orgId, args.orgId),
          eq(chatThreads.userId, args.userId),
        ),
      )
      .innerJoin(
        computerUseHosts,
        and(
          eq(computerUseHosts.id, args.computerUseHostId),
          eq(computerUseHosts.orgId, args.orgId),
          eq(computerUseHosts.userId, args.userId),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .where(
        and(
          eq(agentRuns.id, args.runId),
          eq(agentRuns.orgId, args.orgId),
          eq(agentRuns.userId, args.userId),
          eq(agentRuns.triggerSource, "web"),
          shellHostSelected(),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!run) {
      return null;
    }
    const now = nowDate();
    const id = randomUUID();
    const predicate = scope(args, run.chatThreadId, args.computerUseHostId);
    const retired = set(writeDb$)
      .update(desktopShellAuthorizations)
      .set({ status: "expired", updatedAt: now })
      .where(
        and(
          predicate,
          or(
            and(
              eq(desktopShellAuthorizations.status, "pending"),
              lte(desktopShellAuthorizations.requestExpiresAt, now),
            ),
            and(
              eq(desktopShellAuthorizations.status, "approved"),
              lte(desktopShellAuthorizations.grantExpiresAt, now),
            ),
          ),
        ),
      )
      .returning({ id: desktopShellAuthorizations.id });
    const [created] = parseRawRows(
      object({ id: uuid() }),
      await set(writeDb$).execute(sql`
      WITH retired AS (${retired.getSQL()}), created AS (
        INSERT INTO ${desktopShellAuthorizations} (id, org_id, user_id, chat_thread_id, computer_use_host_id, requested_by_run_id, reason, status, request_expires_at, created_at, updated_at)
        SELECT ${id}::uuid, ${args.orgId}, ${args.userId}, ${run.chatThreadId}::uuid, ${args.computerUseHostId}::uuid, ${args.runId}::uuid, ${args.reason}, 'pending', ${new Date(now.getTime() + HOUR_MS).toISOString()}::timestamp, ${now.toISOString()}::timestamp, ${now.toISOString()}::timestamp
        FROM (SELECT count(*) FROM retired) AS retirement
        ON CONFLICT DO NOTHING RETURNING id
      ) SELECT id FROM created UNION ALL
      SELECT ${desktopShellAuthorizations.id} FROM ${desktopShellAuthorizations}
      WHERE ${predicate} AND (
        ${desktopShellAuthorizations.requestedByRunId} = ${args.runId}::uuid
        OR (${desktopShellAuthorizations.status} = 'pending' AND ${desktopShellAuthorizations.requestExpiresAt} > ${now.toISOString()}::timestamp)
        OR (${desktopShellAuthorizations.status} = 'approved' AND ${desktopShellAuthorizations.grantExpiresAt} > ${now.toISOString()}::timestamp)
      ) LIMIT 1
    `),
    );
    signal.throwIfAborted();
    return created?.id ?? null;
  },
);

type Context = NonNullable<
  Awaited<ReturnType<(typeof readDesktopShellAuthorization$)["write"]>>
>;

function pendingApprovalCondition(
  owner: Owner,
  authorization: DesktopShellAuthorization,
  now: Date,
) {
  return and(
    eq(desktopShellAuthorizations.id, authorization.id),
    scope(owner, authorization.chatThreadId, authorization.computerUseHostId),
    eq(desktopShellAuthorizations.status, "pending"),
    gt(desktopShellAuthorizations.requestExpiresAt, now),
    not(remoteDeviceMode(owner)),
    exists(
      new QueryBuilder()
        .select({ id: agentRuns.id })
        .from(agentRuns)
        .where(
          and(
            eq(agentRuns.id, desktopShellAuthorizations.requestedByRunId),
            eq(agentRuns.orgId, owner.orgId),
            eq(agentRuns.userId, owner.userId),
            eq(agentRuns.chatThreadId, authorization.chatThreadId),
            inArray(agentRuns.status, [
              "completed",
              "failed",
              "cancelled",
              "timeout",
            ]),
          ),
        ),
    ),
    exists(
      new QueryBuilder()
        .select({ id: chatThreads.id })
        .from(chatThreads)
        .innerJoin(
          computerUseHosts,
          eq(computerUseHosts.id, authorization.computerUseHostId),
        )
        .where(
          and(
            eq(chatThreads.id, authorization.chatThreadId),
            eq(chatThreads.userId, owner.userId),
            eq(chatThreads.orgId, owner.orgId),
            shellHostSelected(),
            eq(computerUseHosts.orgId, owner.orgId),
            eq(computerUseHosts.userId, owner.userId),
            isNull(computerUseHosts.revokedAt),
          ),
        ),
    ),
    not(
      exists(
        new QueryBuilder()
          .select({ runId: activeAgentRuns.runId })
          .from(activeAgentRuns)
          .where(eq(activeAgentRuns.chatThreadId, authorization.chatThreadId)),
      ),
    ),
  );
}

export const approveDesktopShellAuthorization$ = command(
  async ({ set }, owner: Owner, context: Context, signal: AbortSignal) => {
    const { authorization } = context;
    if (
      authorization.status !== "pending" ||
      authorization.approvalBlockedReason !== null
    ) {
      return { status: "conflict" as const };
    }
    const now = nowDate();
    const [approved] = await set(writeDb$)
      .update(desktopShellAuthorizations)
      .set({
        status: "approved",
        approvedAt: now,
        grantExpiresAt: new Date(now.getTime() + HOUR_MS),
        updatedAt: now,
      })
      .where(pendingApprovalCondition(owner, authorization, now))
      .returning({ id: desktopShellAuthorizations.id });
    signal.throwIfAborted();
    return { status: approved ? ("approved" as const) : ("conflict" as const) };
  },
);

export const retireDesktopShellAuthorization$ = command(
  async (
    { get, set },
    owner: Owner,
    id: string,
    action: "deny" | "revoke",
    signal: AbortSignal,
  ) => {
    const now = nowDate();
    const db = set(writeDb$);
    const retired = db
      .update(desktopShellAuthorizations)
      .set({ status: action === "deny" ? "denied" : "revoked", updatedAt: now })
      .where(
        and(
          eq(desktopShellAuthorizations.id, id),
          eq(desktopShellAuthorizations.orgId, owner.orgId),
          eq(desktopShellAuthorizations.userId, owner.userId),
          eq(
            desktopShellAuthorizations.status,
            action === "deny" ? "pending" : "approved",
          ),
        ),
      )
      .returning({
        id: desktopShellAuthorizations.id,
        computerUseHostId: desktopShellAuthorizations.computerUseHostId,
      });
    const failed = db
      .update(computerUseCommands)
      .set(queuedShellAccessDeniedValues(now))
      .where(
        and(
          eq(computerUseCommands.shellAuthorizationId, id),
          eq(computerUseCommands.orgId, owner.orgId),
          eq(computerUseCommands.userId, owner.userId),
          queuedShellCommandCondition(),
          sql`EXISTS (SELECT 1 FROM retired)`,
        ),
      );
    const retiredRows = parseRawRows(
      object({ id: uuid(), computer_use_host_id: uuid() }),
      await db.execute(
        sql`WITH retired AS (${retired.getSQL()}), failed AS (${failed.getSQL()}) SELECT id, computer_use_host_id FROM retired`,
      ),
    );
    signal.throwIfAborted();
    if (action === "revoke" && retiredRows[0]) {
      const [host] = await get(db$)
        .select({
          id: computerUseHosts.id,
          connectionGeneration: computerUseHosts.connectionGeneration,
        })
        .from(computerUseHosts)
        .where(
          and(
            eq(computerUseHosts.id, retiredRows[0].computer_use_host_id),
            eq(computerUseHosts.orgId, owner.orgId),
            eq(computerUseHosts.userId, owner.userId),
            eq(computerUseHosts.status, "online"),
            isNull(computerUseHosts.revokedAt),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      if (host) {
        publishComputerUseAccessRevokedSafely({
          userId: owner.userId,
          orgId: owner.orgId,
          hostId: host.id,
          connectionGeneration: host.connectionGeneration,
        });
      }
    }
    return retiredRows.length > 0;
  },
);
