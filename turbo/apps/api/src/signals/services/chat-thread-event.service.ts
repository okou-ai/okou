import { db$ } from "../external/db";
import { randomUUID } from "node:crypto";
import {
  modelSettingsPatchSchema,
  modelSettingsSchema,
  type ModelSettings,
  type ModelSettingsPatch,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { and, asc, eq, gt, notExists, sql, type SQL } from "drizzle-orm";
import { alias, unionAll } from "drizzle-orm/pg-core";
import { chatThreadWorkspaceSchema } from "@okouai/api-contracts/validators/chat-threads";
import type {
  ChatThreadEvent,
  ChatThreadServiceTier,
  ChatThreadWorkspace,
  CodexServiceTier,
} from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  chatThreadEventSequences,
  chatThreadEvents,
  type ChatThreadEventKind,
} from "@okouai/db/schema/chat-thread-event";
import { chatThreadSnapshots } from "@okouai/db/schema/chat-thread-snapshot";

import { computed } from "ccstate";

const CHAT_THREAD_EVENTS_PAGE_SIZE = 1000;
const cursorChatThreadEvent = alias(
  chatThreadEvents,
  "cursor_chat_thread_event",
);
const pageChatThreadEvent = alias(chatThreadEvents, "page_chat_thread_event");

interface ChatThreadEventAppend {
  readonly projectId?: string | null;
  readonly kind: ChatThreadEventKind;
  readonly userId: string;
  readonly orgId?: string | null;
  readonly chatThreadId: string;
  readonly eventId?: string;
  readonly title?: string | null;
  readonly pinOrder?: string | null;
  readonly muted?: boolean;
  readonly hidden?: boolean;
  readonly selectedModel?: string | null;
  readonly modelSettings?: ModelSettings;
  readonly modelSettingsPatch?: ModelSettingsPatch;
  readonly serviceTier?: ChatThreadServiceTier | null;
  readonly workspace?: ChatThreadWorkspace | null;
  readonly createdAt?: Date;
}

function chatThreadIdentitySql(chatThreadId: string | SQL): SQL {
  return typeof chatThreadId === "string"
    ? sql`${sql.param(chatThreadId)}`
    : chatThreadId;
}

function initialThreadEventPlan(
  kind: ChatThreadEventKind,
  eventId: string | undefined,
  archived: boolean | undefined,
) {
  const id = eventId ?? randomUUID();
  if (!archived) {
    return {
      count: 1,
      id: sql`${id}::uuid`,
      kind: sql`${kind}::chat_thread_event_kind`,
      sequence: sql`last_seq_id`,
      source: sql.empty(),
    };
  }
  if (kind !== "created") {
    throw new Error("Only a created thread can be initially archived");
  }
  return {
    count: 2,
    id: sql`CASE WHEN initial_event.ordinal = 0 THEN ${id}::uuid ELSE ${randomUUID()}::uuid END`,
    kind: sql`CASE WHEN initial_event.ordinal = 0 THEN 'created'::chat_thread_event_kind ELSE 'archived'::chat_thread_event_kind END`,
    sequence: sql`last_seq_id - 1 + initial_event.ordinal`,
    source: sql`CROSS JOIN (VALUES (0), (1)) AS initial_event(ordinal)`,
  };
}

/** Pure writes for a creation owner that publishes other rows in the same statement. */
export function chatThreadEventInsertPlan(
  args: Omit<ChatThreadEventAppend, "chatThreadId"> & {
    /** Publish a creation and its archive in the same ordered event batch. */
    readonly initiallyArchived?: boolean;
    readonly chatThreadId: string | SQL;
  },
  source?: {
    readonly gate: SQL;
    readonly reservationSource?: SQL;
  },
) {
  const event = initialThreadEventPlan(
    args.kind,
    args.eventId,
    args.initiallyArchived,
  );
  const eventCount = event.count;
  const reservationSource =
    source?.reservationSource ?? sql.identifier("reserved");
  const chatThreadId: SQL = chatThreadIdentitySql(args.chatThreadId);
  const orgId =
    typeof args.orgId === "string"
      ? sql`${args.orgId}`
      : sql`(SELECT ${chatThreads.orgId} FROM ${chatThreads}
          WHERE ${chatThreads.id} = ${chatThreadId}::uuid AND ${chatThreads.userId} = ${args.userId})`;
  const reservationInput = source
    ? sql`SELECT ${args.userId}, ${orgId}, ${eventCount} WHERE ${source.gate}`
    : sql`VALUES (${args.userId}, ${orgId}, ${eventCount})`;
  const reservation = sql`INSERT INTO ${chatThreadEventSequences} (user_id, org_id, last_seq_id)
      ${reservationInput}
      ON CONFLICT (user_id, org_id) DO UPDATE
      SET last_seq_id = ${chatThreadEventSequences.lastSeqId} + ${eventCount}
      RETURNING last_seq_id`;
  const insertion = sql`INSERT INTO ${chatThreadEvents} (
      id, user_id, org_id, seq_id, chat_thread_id, kind, project_id,
      title,
      pin_order, muted, hidden, selected_model, model_settings, model_settings_patch,
      service_tier, workspace, created_at
    ) SELECT
      ${event.id},
      ${args.userId}, ${orgId}, ${event.sequence},
      ${chatThreadId}::uuid, ${event.kind},
      ${args.projectId ?? null}::uuid,
      ${args.title ?? null}, ${args.pinOrder ?? null}, ${args.muted ?? null}, ${args.hidden ?? null},
      ${args.selectedModel ?? null},
      ${args.modelSettings === undefined ? null : JSON.stringify(args.modelSettings)}::jsonb,
      ${args.modelSettingsPatch === undefined ? null : JSON.stringify(args.modelSettingsPatch)}::jsonb,
      ${args.serviceTier ?? null},
      ${args.workspace === undefined || args.workspace === null ? null : JSON.stringify(args.workspace)}::jsonb,
      COALESCE(${args.createdAt ? args.createdAt.toISOString() : null}::timestamp, timezone('UTC', now()))
    FROM ${reservationSource} ${event.source}
    ON CONFLICT (id) DO NOTHING
    RETURNING id`;
  return { reservation, insertion };
}

/** Pure statement preparation; the owning command executes and commits it. */
export function chatThreadEventInsertSql(
  args: Parameters<typeof chatThreadEventInsertPlan>[0],
  source?: {
    readonly cte: SQL;
    readonly gate: SQL;
    readonly result?: SQL;
  },
) {
  const plan = chatThreadEventInsertPlan(args, source);
  const beforeReservation = source ? sql`${source.cte},` : sql.empty();
  const reservation = sql`reserved AS (${plan.reservation})`;
  const insertion = plan.insertion;
  if (source?.result !== undefined) {
    return sql`WITH ${beforeReservation} ${reservation}, inserted AS (${insertion}) ${source.result}`;
  }
  return sql`WITH ${beforeReservation} ${reservation} ${insertion}`;
}

const chatThreadSnapshotPointerSelection = {
  objectKey: chatThreadSnapshots.objectKey,
  latestEventId: chatThreadSnapshots.latestEventId,
  latestSeqId: chatThreadSnapshots.latestEventSeqId,
} as const;

/** The same pointer columns, with the scope and fence needed by compaction. */
export function chatThreadSnapshotHeadSelection() {
  return {
    userId: chatThreadSnapshots.userId,
    orgId: chatThreadSnapshots.orgId,
    latestEventId: chatThreadSnapshotPointerSelection.latestEventId,
    latestEventSeqId: chatThreadSnapshotPointerSelection.latestSeqId,
    objectKey: chatThreadSnapshotPointerSelection.objectKey,
    contentDigest: chatThreadSnapshots.contentDigest,
    updatedAt: chatThreadSnapshots.updatedAt,
  };
}

/**
 * Returns the caller's R2 snapshot pointer, or null when the scope has no
 * snapshot row yet (compaction only publishes scopes that own chat threads).
 */
export function getChatThreadSnapshot(args: {
  readonly userId: string;
  readonly orgId: string;
}) {
  return computed(
    async (
      get,
    ): Promise<{
      readonly objectKey: string;
      readonly latestEventId: string | null;
      readonly latestSeqId: number | null;
    } | null> => {
      const [snapshot] = await get(db$)
        .select(chatThreadSnapshotPointerSelection)
        .from(chatThreadSnapshots)
        .where(
          and(
            eq(chatThreadSnapshots.userId, args.userId),
            eq(chatThreadSnapshots.orgId, args.orgId),
          ),
        )
        .limit(1);
      if (!snapshot) {
        return null;
      }
      if (!snapshot.objectKey) {
        // The R2 backfill drained every legacy JSONB row (#36375) and compaction
        // only publishes rows with an object key.
        throw new Error("Chat thread snapshot row has no R2 object key");
      }
      return {
        objectKey: snapshot.objectKey,
        latestEventId: snapshot.latestEventId,
        latestSeqId: snapshot.latestSeqId,
      };
    },
  );
}

type ChatThreadEventRow = {
  readonly id: string;
  readonly seqId: number;
  readonly kind: ChatThreadEventKind;
  readonly projectId: string | null;
  readonly chatThreadId: string;
  readonly title: string | null;
  readonly pinOrder: string | null;
  readonly muted: boolean | null;
  readonly hidden: boolean | null;
  readonly selectedModel: string | null;
  readonly modelSettings: ModelSettings | null;
  readonly modelSettingsPatch: ModelSettingsPatch | null;
  readonly serviceTier: ChatThreadServiceTier | "ultrafast" | null;
  readonly workspace: ChatThreadWorkspace | null;
  readonly createdAt: Date;
};

const chatThreadEventSelection = Object.freeze({
  id: chatThreadEvents.id,
  seqId: chatThreadEvents.seqId,
  kind: chatThreadEvents.kind,
  projectId: chatThreadEvents.projectId,
  chatThreadId: chatThreadEvents.chatThreadId,
  title: chatThreadEvents.title,
  pinOrder: chatThreadEvents.pinOrder,
  muted: chatThreadEvents.muted,
  hidden: chatThreadEvents.hidden,
  selectedModel: chatThreadEvents.selectedModel,
  modelSettings: chatThreadEvents.modelSettings,
  modelSettingsPatch: chatThreadEvents.modelSettingsPatch,
  serviceTier: chatThreadEvents.serviceTier,
  workspace: chatThreadEvents.workspace,
  createdAt: chatThreadEvents.createdAt,
});

const pageChatThreadEventSelection = Object.freeze({
  id: pageChatThreadEvent.id,
  seqId: pageChatThreadEvent.seqId,
  kind: pageChatThreadEvent.kind,
  projectId: pageChatThreadEvent.projectId,
  chatThreadId: pageChatThreadEvent.chatThreadId,
  title: pageChatThreadEvent.title,
  pinOrder: pageChatThreadEvent.pinOrder,
  muted: pageChatThreadEvent.muted,
  hidden: pageChatThreadEvent.hidden,
  selectedModel: pageChatThreadEvent.selectedModel,
  modelSettings: pageChatThreadEvent.modelSettings,
  modelSettingsPatch: pageChatThreadEvent.modelSettingsPatch,
  serviceTier: pageChatThreadEvent.serviceTier,
  workspace: pageChatThreadEvent.workspace,
  createdAt: pageChatThreadEvent.createdAt,
});

export function chatThreadServiceTierFromCodex(
  codexServiceTier: CodexServiceTier | null,
): ChatThreadServiceTier | null {
  return codexServiceTier === "fast" ? "priority" : (codexServiceTier ?? null);
}

function toApiChatThreadEvent(row: ChatThreadEventRow): ChatThreadEvent {
  const event: Omit<ChatThreadEvent, "kind" | "projectId"> = {
    id: row.id,
    seqId: row.seqId,
    chatThreadId: row.chatThreadId,
    title: row.title,
    pinOrder: row.pinOrder,
    ...(row.muted === null ? {} : { muted: row.muted }),
    ...(row.hidden === null ? {} : { hidden: row.hidden }),
    selectedModel: row.selectedModel,
    ...(row.modelSettings === null
      ? {}
      : { modelSettings: modelSettingsSchema.parse(row.modelSettings) }),
    ...(row.modelSettingsPatch === null
      ? {}
      : {
          modelSettingsPatch: modelSettingsPatchSchema.parse(
            row.modelSettingsPatch,
          ),
        }),
    serviceTier: row.serviceTier,
    computerUseHostId: null,
    cloudBrowserEnabled: true,
    createdAt: row.createdAt.toISOString(),
  };
  if (row.kind === "created") {
    return {
      ...event,
      kind: "created",
      projectId: row.projectId,
      workspace: chatThreadWorkspaceSchema.nullable().parse(row.workspace),
    };
  }
  if (row.kind === "project_updated") {
    return { ...event, kind: "project_updated", projectId: row.projectId };
  }
  if (row.kind === "workspace_updated") {
    return {
      ...event,
      kind: "sort_touched",
      workspace: chatThreadWorkspaceSchema.nullable().parse(row.workspace),
    };
  }
  return {
    ...event,
    kind: row.kind === "agent_reassigned" ? "sort_touched" : row.kind,
  };
}

function chatThreadEventRowsAfterCursor(args: {
  readonly userId: string;
  readonly orgId: string;
  readonly sinceSeqId: number;
}) {
  return computed(
    async (get): Promise<readonly ChatThreadEventRow[] | null> => {
      const db = get(db$);
      const validCursor = db.$with("valid_cursor").as(
        unionAll(
          db
            .select({ seqId: cursorChatThreadEvent.seqId })
            .from(cursorChatThreadEvent)
            .where(
              and(
                eq(cursorChatThreadEvent.userId, args.userId),
                eq(cursorChatThreadEvent.orgId, args.orgId),
                eq(cursorChatThreadEvent.seqId, args.sinceSeqId),
                // Snapshot advancement must not invalidate retained event cursors.
                // Exclude only the exact watermark so the union branches stay disjoint.
                notExists(
                  db
                    .select({ userId: chatThreadSnapshots.userId })
                    .from(chatThreadSnapshots)
                    .where(
                      and(
                        eq(chatThreadSnapshots.userId, args.userId),
                        eq(chatThreadSnapshots.orgId, args.orgId),
                        eq(
                          chatThreadSnapshots.latestEventSeqId,
                          args.sinceSeqId,
                        ),
                      ),
                    ),
                ),
              ),
            ),
          db
            .select({
              seqId: sql`${chatThreadSnapshots.latestEventSeqId}`
                .mapWith(chatThreadEvents.seqId)
                .as("seq_id"),
            })
            .from(chatThreadSnapshots)
            .where(
              and(
                eq(chatThreadSnapshots.userId, args.userId),
                eq(chatThreadSnapshots.orgId, args.orgId),
                eq(chatThreadSnapshots.latestEventSeqId, args.sinceSeqId),
              ),
            ),
        ),
      );

      // Validation and page selection share one statement snapshot so a cursor
      // cannot cross an append or compaction boundary between the two checks.
      const cursorRows = await db
        .with(validCursor)
        .select({ event: pageChatThreadEventSelection })
        .from(validCursor)
        .leftJoin(
          pageChatThreadEvent,
          and(
            eq(pageChatThreadEvent.userId, args.userId),
            eq(pageChatThreadEvent.orgId, args.orgId),
            gt(pageChatThreadEvent.seqId, validCursor.seqId),
          ),
        )
        .orderBy(asc(pageChatThreadEvent.seqId))
        .limit(CHAT_THREAD_EVENTS_PAGE_SIZE + 1);
      if (cursorRows.length === 0) {
        return null;
      }
      return cursorRows.flatMap((row) => {
        return row.event ? [row.event] : [];
      });
    },
  );
}

export function getChatThreadEventsSince(args: {
  readonly userId: string;
  readonly orgId: string;
  readonly sinceSeqId?: number;
}) {
  const cursorRows$ =
    args.sinceSeqId === undefined
      ? null
      : chatThreadEventRowsAfterCursor({
          userId: args.userId,
          orgId: args.orgId,
          sinceSeqId: args.sinceSeqId,
        });
  return computed(
    async (
      get,
    ): Promise<
      | {
          readonly kind: "ok";
          readonly events: readonly ChatThreadEvent[];
          readonly hasMore: boolean;
        }
      | { readonly kind: "expired" }
    > => {
      const db = get(db$);
      let rows: readonly ChatThreadEventRow[];
      if (cursorRows$ !== null) {
        const cursorRows = await get(cursorRows$);
        if (cursorRows === null) {
          return { kind: "expired" };
        }
        rows = cursorRows;
      } else {
        rows = await db
          .select(chatThreadEventSelection)
          .from(chatThreadEvents)
          .where(
            and(
              eq(chatThreadEvents.userId, args.userId),
              eq(chatThreadEvents.orgId, args.orgId),
            ),
          )
          .orderBy(asc(chatThreadEvents.seqId))
          .limit(CHAT_THREAD_EVENTS_PAGE_SIZE + 1);
      }

      return {
        kind: "ok",
        events: rows
          .slice(0, CHAT_THREAD_EVENTS_PAGE_SIZE)
          .map(toApiChatThreadEvent),
        hasMore: rows.length > CHAT_THREAD_EVENTS_PAGE_SIZE,
      };
    },
  );
}
