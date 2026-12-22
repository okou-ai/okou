import type { ModelSettingsPatch } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import {
  chatThreadMutation,
  type ThreadListEvent,
  type ThreadUpdateValues,
} from "@okouai/db/operations/chat-thread-mutation";
import { chatThreadEvents } from "@okouai/db/schema/chat-thread-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { sql, type SQL } from "drizzle-orm";
import { command } from "ccstate";
import { writeDb$ } from "../external/db";
import { settle } from "../utils";
import { isUniqueViolation } from "../../lib/pg-errors";

/** Merge ordinary preference data against the actual UPDATE target, not a pre-read map. */
export function metadataModelSettingsPatchSql(patch: ModelSettingsPatch): SQL {
  return sql`jsonb_set(
    ${chatThreads.modelSettings}, ARRAY[${patch.model}]::text[],
    COALESCE(${chatThreads.modelSettings} -> ${patch.model}, '{}'::jsonb)
      || jsonb_build_object('effort', ${patch.effort}::text), true
  )`;
}

interface ClientUpdate {
  readonly userId: string;
  readonly orgId: string;
  readonly threadId: string;
  readonly set: ThreadUpdateValues;
  readonly where: SQL;
  readonly events: readonly ThreadListEvent[];
}

// Read a committed receipt only AFTER a unique violation rolled back the
// whole statement. A concurrent winner may be absent from its initial snapshot.
// Do not reapply an older edit over a later one, even when the payload matches.
function receiptSql(input: ClientUpdate) {
  const [event, tier] = input.events;
  if (!event || (!event.eventId && !tier?.eventId)) {
    return;
  }
  const paired = tier
    ? sql`JOIN ${chatThreadEvents} AS b
    ON b.user_id=a.user_id AND b.org_id=a.org_id AND b.chat_thread_id=a.chat_thread_id
    AND b.seq_id=a.seq_id+1 AND b.created_at=a.created_at AND b.kind='service_tier_updated'
    ${tier.eventId ? sql`AND b.id=${tier.eventId}::uuid` : sql.empty()}
    ${input.set.codexServiceTier === undefined ? sql.empty() : sql`AND b.service_tier IS NOT DISTINCT FROM ${input.set.codexServiceTier === "fast" ? "priority" : input.set.codexServiceTier}::text`}`
    : sql.empty();
  return sql`SELECT a.id FROM ${chatThreadEvents} AS a ${paired}
    WHERE a.user_id=${input.userId} AND a.org_id=${input.orgId}
    AND a.chat_thread_id=${input.threadId}::uuid AND a.kind=${event.kind}::chat_thread_event_kind
    ${event.eventId ? sql`AND a.id=${event.eventId}::uuid` : sql.empty()}
    AND a.title IS NOT DISTINCT FROM ${input.set.title ?? null}::text
    AND a.pin_order IS NOT DISTINCT FROM ${event.pinOrder ?? null}::text
    AND a.muted IS NOT DISTINCT FROM ${event.muted ?? null}::boolean
    AND a.has_draft IS NULL
    AND a.hidden IS NULL
    AND a.workspace IS NOT DISTINCT FROM ${input.set.workspace ? JSON.stringify(input.set.workspace) : null}::jsonb
    AND a.selected_model IS NOT DISTINCT FROM ${input.set.selectedModel ?? null}::text
    AND a.model_settings_patch IS NOT DISTINCT FROM ${event.modelSettingsPatch ? JSON.stringify(event.modelSettingsPatch) : null}::jsonb`;
}

export const commitClientThreadUpdate$ = command(
  async ({ set }, input: ClientUpdate, signal: AbortSignal) => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const mutation = chatThreadMutation({
      kind: "update",
      name: "updated",
      set: input.set,
      where: input.where,
      events: input.events,
    });
    const result = await settle(
      (async () => {
        const { rowCount } = await db.execute(
          sql`WITH ${mutation.sql} SELECT id FROM updated`,
        );
        return rowCount === 1;
      })(),
      signal,
    );
    signal.throwIfAborted();
    if (result.ok) {
      return result.value;
    }
    if (!isUniqueViolation(result.error, "chat_thread_events_pkey")) {
      throw result.error;
    }
    const receipt = receiptSql(input);
    if (!receipt) {
      throw result.error;
    }
    const { rowCount } = await db.execute(receipt);
    signal.throwIfAborted();
    return rowCount === 1 ? true : ("conflict" as const);
  },
);
