import { isNotNull, sql, type SQL } from "drizzle-orm";
import { agentRuns } from "../runtime/agent-run";
import { lastThreadRunMeta } from "../schema/last-thread-run-meta";

/**
 * Record the latest terminal Run's Runner placement metadata for each affected
 * Chat Thread inside the owning terminal transition statement.
 *
 * Like `captureBillingRunTerminalSql`, this runs as a sibling data-modifying
 * CTE whose snapshot still sees each Run's preceding row, so the transition
 * supplies its explicit `completedAt` timestamp while preserving any earlier
 * `completed_at` via `COALESCE`.
 */
export function upsertLastThreadRunMetaSql(args: {
  readonly condition: SQL;
  readonly completedAt: Date;
}): SQL {
  const completedAtParam = sql.param(
    args.completedAt,
    lastThreadRunMeta.completedAt,
  );
  const updatedAtParam = sql.param(
    args.completedAt,
    lastThreadRunMeta.updatedAt,
  );
  return sql`INSERT INTO ${lastThreadRunMeta} (
    chat_thread_id,
    last_run_id,
    runner_group,
    runner_profile,
    runner_id,
    runner_heartbeat_generation,
    runner_hostname,
    completed_at,
    updated_at
  )
  SELECT DISTINCT ON (${agentRuns.chatThreadId})
    ${agentRuns.chatThreadId},
    ${agentRuns.id},
    ${agentRuns.runnerGroup},
    ${agentRuns.launchSnapshot}->>'runnerProfile',
    ${agentRuns.runnerId},
    ${agentRuns.runnerHeartbeatGeneration},
    ${agentRuns.runnerHostname},
    COALESCE(${agentRuns.completedAt}, ${completedAtParam}::timestamp),
    ${updatedAtParam}::timestamp
  FROM ${agentRuns}
  WHERE ${args.condition}
    AND ${isNotNull(agentRuns.chatThreadId)}
  ORDER BY ${agentRuns.chatThreadId}, ${agentRuns.createdAt} DESC, ${agentRuns.id} DESC
  ON CONFLICT (chat_thread_id) DO UPDATE SET
    last_run_id = EXCLUDED.last_run_id,
    runner_group = EXCLUDED.runner_group,
    runner_profile = EXCLUDED.runner_profile,
    runner_id = EXCLUDED.runner_id,
    runner_heartbeat_generation = EXCLUDED.runner_heartbeat_generation,
    runner_hostname = EXCLUDED.runner_hostname,
    completed_at = EXCLUDED.completed_at,
    updated_at = EXCLUDED.updated_at
  RETURNING chat_thread_id AS "chatThreadId"`;
}
