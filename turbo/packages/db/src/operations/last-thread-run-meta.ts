import { isNotNull, sql, type SQL } from "drizzle-orm";
import { activeAgentRuns } from "../schema/active-agent-run";
import { lastThreadRunMeta } from "../schema/last-thread-run-meta";

/**
 * Record the latest terminal Run's activity and Runner placement for each affected
 * Chat Thread inside the owning terminal transition statement.
 *
 * `condition` selects `active_agent_runs` rows. This runs as a sibling
 * data-modifying CTE whose snapshot still sees each Run's active row, even when
 * the same statement releases that slot. The active row has no completion time,
 * so the transition supplies its explicit `completedAt` timestamp. Thread
 * deletion detaches the Thread's active rows before deleting the Thread.
 */
export function upsertLastThreadRunMetaSql(args: {
  readonly condition: SQL;
  readonly completedAt: Date;
  readonly finalActivityFollows?: boolean;
}): SQL {
  // A lost fire-and-forget request must not leave provisional tasks on a
  // finished chat. Native plans already have an authoritative snapshot.
  const activity = args.finalActivityFollows
    ? sql`CASE WHEN ${activeAgentRuns.activity} #> '{plan,steps,0}' IS NOT NULL
        THEN ${activeAgentRuns.activity} END`
    : activeAgentRuns.activity;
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
    last_run_id, user_id, org_id, activity,
    runner_group,
    runner_profile,
    runner_id,
    runner_heartbeat_generation,
    runner_hostname,
    completed_at,
    updated_at
  )
  SELECT DISTINCT ON (${activeAgentRuns.chatThreadId})
    ${activeAgentRuns.chatThreadId},
    ${activeAgentRuns.runId},
    ${activeAgentRuns.userId},
    ${activeAgentRuns.orgId},
    ${activity},
    ${activeAgentRuns.runnerGroup},
    ${activeAgentRuns.launchSnapshot}->>'runnerProfile',
    ${activeAgentRuns.runnerId},
    ${activeAgentRuns.runnerHeartbeatGeneration},
    ${activeAgentRuns.runnerHostname},
    ${completedAtParam}::timestamp,
    ${updatedAtParam}::timestamp
  FROM ${activeAgentRuns}
  WHERE ${args.condition}
    AND ${isNotNull(activeAgentRuns.chatThreadId)}
  ORDER BY ${activeAgentRuns.chatThreadId}, ${activeAgentRuns.createdAt} DESC, ${activeAgentRuns.runId} DESC
  ON CONFLICT (chat_thread_id) DO UPDATE SET
    last_run_id = EXCLUDED.last_run_id,
    user_id = EXCLUDED.user_id,
    org_id = EXCLUDED.org_id,
    activity = EXCLUDED.activity,
    runner_group = EXCLUDED.runner_group,
    runner_profile = EXCLUDED.runner_profile,
    runner_id = EXCLUDED.runner_id,
    runner_heartbeat_generation = EXCLUDED.runner_heartbeat_generation,
    runner_hostname = EXCLUDED.runner_hostname,
    completed_at = EXCLUDED.completed_at,
    updated_at = EXCLUDED.updated_at
  RETURNING chat_thread_id AS "chatThreadId"`;
}
