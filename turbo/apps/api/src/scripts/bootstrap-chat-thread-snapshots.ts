/**
 * Run once after atomic thread writers have drained their predecessors, before
 * enabling replay-only compaction. Run without --apply to count missing or
 * pre-atomic baselines. Pass --user-id and --org-id together to repair one
 * snapshot, including a missing or corrupt object. Never invoked by the cron.
 */
import { parseArgs } from "node:util";
import { createStore } from "ccstate";
import { sql } from "drizzle-orm";
import { object, string, uuid, type output } from "zod";
import { chatThreadSnapshotArchiveSchema } from "@okouai/api-contracts/contracts/chat-threads";
import { replayChatThreadEvents } from "@okouai/core/chat-thread-event-replay";
import { db, closeDbPool } from "../lib/db";
import { parseRawRows, pgInt8ToSafeIntegerSchema } from "../lib/db-raw-rows";
import { closeS3Clients } from "../lib/s3-client";
import { onRejection } from "../signals/utils";
import { isIncrementalChatThreadSnapshot } from "../signals/services/chat-thread-snapshot-object";
import { storeChatThreadSnapshot$ } from "../signals/services/chat-thread-snapshot-publication.service";

const scope = object({
  userId: string(),
  orgId: string(),
  objectKey: string().nullable(),
  contentDigest: string().nullable(),
  updatedAt: string().nullable(),
  latestEventId: uuid().nullable(),
  latestEventSeqId: pgInt8ToSafeIntegerSchema.nullable(),
});
const capture = chatThreadSnapshotArchiveSchema.extend({
  id: uuid().nullable(),
  seq: pgInt8ToSafeIntegerSchema.nullable(),
});

const { values } = parseArgs({
  options: {
    apply: { type: "boolean" },
    "user-id": { type: "string" },
    "org-id": { type: "string" },
  },
});
const userId = values["user-id"];
const orgId = values["org-id"];
if (
  (userId === undefined) !== (orgId === undefined) ||
  userId === "" ||
  orgId === ""
) {
  throw new Error("Specify both --user-id and --org-id for a targeted repair");
}

async function publishBaseline(row: output<typeof scope>) {
  const store = createStore();
  // Read the projection and its event fence in one PostgreSQL statement.
  // A retained head may be ahead of every event still present after GC.
  const [base] = parseRawRows(
    capture,
    await db().execute(sql`
        WITH latest AS (
          SELECT id, seq_id FROM chat_thread_events
          WHERE user_id = ${row.userId} AND org_id = ${row.orgId}
          ORDER BY seq_id DESC LIMIT 1
        )
        SELECT (SELECT id FROM latest) AS id, (SELECT seq_id FROM latest) AS seq,
          coalesce(jsonb_agg(jsonb_build_object(
            'id', id, 'projectId', project_id, 'title', title, 'sortAt', last_message_at,
            'createdAt', created_at, 'updatedAt', updated_at, 'pinnedAt', pinned_at,
            'pinOrder', pin_order, 'archived', archived, 'muted', muted, 'hasDraft', has_draft,
            'renamedAt', renamed_at, 'selectedModel', selected_model,
            'modelSettings', model_settings, 'workspace', workspace,
            'serviceTier', CASE WHEN codex_service_tier = 'fast' THEN 'priority' ELSE codex_service_tier END
          )), '[]'::jsonb) AS "chatThreads"
        FROM chat_threads WHERE user_id = ${row.userId} AND org_id = ${row.orgId} AND NOT hidden`),
  );
  if (!base) {
    throw new Error("Missing chat thread baseline");
  }
  const newer = (base.seq ?? 0) > (row.latestEventSeqId ?? 0);
  const written = await store.set(
    storeChatThreadSnapshot$,
    {
      userId: row.userId,
      orgId: row.orgId,
      previous:
        row.updatedAt === null ? null : { ...row, updatedAt: row.updatedAt },
      latestEventId: newer ? base.id : row.latestEventId,
      latestSeqId: newer ? base.seq : row.latestEventSeqId,
    },
    replayChatThreadEvents(base.chatThreads, []),
    null,
    AbortSignal.timeout(60_000),
  );
  if (!written) {
    throw new Error("Chat thread snapshot changed during baseline capture");
  }
}

async function bootstrap() {
  const database = db();
  let cursor: { userId: string; orgId: string } | undefined;
  let required = 0;
  let published = 0;
  for (;;) {
    const filter =
      userId !== undefined
        ? sql`user_id = ${userId} AND org_id = ${orgId}`
        : cursor
          ? sql`(user_id, org_id) > (${cursor.userId}, ${cursor.orgId})`
          : sql`true`;
    const rows = parseRawRows(
      scope,
      await database.execute(sql`
      WITH owners AS (
        SELECT user_id, org_id FROM chat_thread_snapshots WHERE ${filter}
        UNION
        SELECT user_id, org_id FROM chat_threads WHERE ${filter}
        UNION
        SELECT user_id, org_id FROM chat_thread_event_sequences WHERE ${filter}
        ORDER BY user_id, org_id LIMIT 500
      )
      SELECT o.user_id AS "userId", o.org_id AS "orgId", s.object_key AS "objectKey",
        s.content_digest AS "contentDigest", s.updated_at::text AS "updatedAt",
        s.latest_event_id AS "latestEventId", s.latest_event_seq_id AS "latestEventSeqId"
      FROM owners o LEFT JOIN chat_thread_snapshots s USING (user_id, org_id)
      ORDER BY o.user_id, o.org_id`),
    );
    if (!rows.length) {
      break;
    }
    for (const row of rows) {
      cursor = row;
      if (
        userId === undefined &&
        row.objectKey &&
        row.contentDigest &&
        isIncrementalChatThreadSnapshot(row.objectKey, row.userId, row.orgId)
      ) {
        continue;
      }
      required++;
      if (!values.apply) {
        continue;
      }
      await publishBaseline(row);
      published++;
    }
    if (userId !== undefined || rows.length < 500) {
      break;
    }
  }
  if (userId !== undefined && required === 0) {
    throw new Error("Unknown chat thread scope");
  }
  process.stdout.write(JSON.stringify({ required, published }) + "\n");
}

async function close() {
  closeS3Clients();
  await closeDbPool();
}

await onRejection(bootstrap(), close);
await close();
