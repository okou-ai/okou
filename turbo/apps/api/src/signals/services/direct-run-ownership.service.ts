import { db$, writeDb$ } from "../external/db";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { command } from "ccstate";
import {
  and,
  count,
  eq,
  exists,
  gte,
  isNull,
  sql,
  type SQL,
} from "drizzle-orm";
import { PgDialect, QueryBuilder } from "drizzle-orm/pg-core";
import { pgIntegerDecoder } from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import type { UnacceptedRunOwner } from "./agent-run-terminal-transition.service";

export interface DirectRunTarget extends UnacceptedRunOwner {
  readonly hostname: string;
}

interface DirectRunOwnerSelection {
  readonly runId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly target: DirectRunTarget;
  readonly previous: UnacceptedRunOwner | null;
}

/** Retired-table dual-write; the active owner row decides the transition. */
function directRunDualWriteSql(args: DirectRunOwnerSelection, at: Date): SQL {
  return new PgDialect().buildUpdateQuery({
    table: agentRuns,
    set: {
      status: sql.param("running", agentRuns.status),
      startedAt: args.previous
        ? sql`${agentRuns.startedAt}`
        : sql.param(at, agentRuns.startedAt),
      runnerId: sql.param(args.target.runnerId, agentRuns.runnerId),
      runnerHeartbeatGeneration: sql.param(
        args.target.heartbeatGeneration,
        agentRuns.runnerHeartbeatGeneration,
      ),
      runnerHostname: sql.param(args.target.hostname, agentRuns.runnerHostname),
      cancellationRecoveryCompleted: sql.param(
        false,
        agentRuns.cancellationRecoveryCompleted,
      ),
    },
    joins: [],
    where: and(
      eq(agentRuns.id, args.runId),
      eq(agentRuns.userId, args.userId),
      eq(agentRuns.orgId, args.orgId),
      eq(agentRuns.status, args.previous ? "running" : "pending"),
      args.previous
        ? and(
            eq(agentRuns.runnerId, args.previous.runnerId),
            eq(
              agentRuns.runnerHeartbeatGeneration,
              args.previous.heartbeatGeneration,
            ),
          )
        : and(
            isNull(agentRuns.runnerId),
            isNull(agentRuns.runnerHeartbeatGeneration),
          ),
      exists(
        new QueryBuilder()
          .select({ runId: activeAgentRuns.runId })
          .from(activeAgentRuns)
          .where(
            and(
              eq(activeAgentRuns.runId, agentRuns.id),
              eq(activeAgentRuns.userId, args.userId),
              eq(activeAgentRuns.orgId, args.orgId),
            ),
          ),
      ),
    ),
    returning: [{ path: ["id"], field: agentRuns.id }],
  });
}

/** Run -> active owner -> Thread follows the existing terminal lock order. */
export const selectDirectRunOwner$ = command(
  async (
    { set },
    args: DirectRunOwnerSelection,
    signal: AbortSignal,
  ): Promise<boolean> => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const at = nowDate();
    const changed = db
      .$with("direct_selected_run", {})
      .as(directRunDualWriteSql(args, at));
    // The Run dual-write keeps the existing Run -> active owner lock order; the
    // active owner row alone decides the transition.
    const slot = db.$with("direct_selected_owner").as(
      db
        .update(activeAgentRuns)
        .set({
          lastHeartbeatAt: at,
          status: "running",
          startedAt: args.previous ? sql`${activeAgentRuns.startedAt}` : at,
          runnerId: args.target.runnerId,
          runnerHeartbeatGeneration: args.target.heartbeatGeneration,
          runnerHostname: args.target.hostname,
          cancellationRecoveryCompleted: false,
        })
        .where(
          and(
            eq(activeAgentRuns.runId, args.runId),
            eq(activeAgentRuns.userId, args.userId),
            eq(activeAgentRuns.orgId, args.orgId),
            eq(activeAgentRuns.status, args.previous ? "running" : "pending"),
            args.previous
              ? and(
                  eq(activeAgentRuns.runnerId, args.previous.runnerId),
                  eq(
                    activeAgentRuns.runnerHeartbeatGeneration,
                    args.previous.heartbeatGeneration,
                  ),
                )
              : and(
                  isNull(activeAgentRuns.runnerId),
                  isNull(activeAgentRuns.runnerHeartbeatGeneration),
                ),
            gte(sql`(SELECT ${count()} FROM direct_selected_run)`, 0),
          ),
        )
        .returning({
          runId: activeAgentRuns.runId,
          userId: activeAgentRuns.userId,
          orgId: activeAgentRuns.orgId,
          chatThreadId: activeAgentRuns.chatThreadId,
        }),
    );
    const thread = db.$with("direct_started_thread").as(
      db
        .update(chatThreads)
        .set({
          framework: null,
          frameworkSessionId: null,
          frameworkSessionRunId: args.runId,
        })
        .from(slot)
        .where(
          and(
            sql`${args.previous === null}`,
            eq(chatThreads.id, slot.chatThreadId),
            eq(chatThreads.userId, slot.userId),
            eq(chatThreads.orgId, slot.orgId),
          ),
        )
        .returning({ id: chatThreads.id }),
    );
    const [row] = await db
      .with(changed, slot, thread)
      .select({
        // An invariant failure rolls back the whole statement, not just its result.
        guard:
          sql`(CASE WHEN ${args.previous === null} AND ${thread.id} IS NULL THEN '__DIRECT_RUN_OWNER__' ELSE '0' END)::integer`.mapWith(
            pgIntegerDecoder,
          ),
      })
      .from(slot)
      .leftJoin(thread, eq(thread.id, slot.chatThreadId));
    if (signal.aborted) {
      // The caller needs a successful receipt for diagnostics even on abort.
      if (row !== undefined) {
        return true;
      }
      signal.throwIfAborted();
    }
    return row !== undefined;
  },
);

/** Read the Run's current owner while its active row exists. */
export const readDirectRunState$ = command(
  async ({ get }, runId: string, signal: AbortSignal) => {
    const [run] = await get(db$)
      .select({
        status: activeAgentRuns.status,
        runnerId: activeAgentRuns.runnerId,
        heartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
      })
      .from(activeAgentRuns)
      .where(eq(activeAgentRuns.runId, runId));
    signal.throwIfAborted();
    return run;
  },
);
