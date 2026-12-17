import { chatThreadMutation } from "@okouai/db/operations/chat-thread-mutation";
import { boolean, object, string } from "zod";
import {
  pgTimestampWithoutTimezoneToDateSchema,
  parseRawRows,
} from "../../lib/db-raw-rows";
import { writeDb$ } from "../external/db";
import { chatEventAppendResultSchema } from "./chat-event-append.service";
import { command } from "ccstate";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, isNotNull, sql, type SQL } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";

import { publishChatThreadReadCursorUpdatedSafely } from "../external/realtime";
import { nowDate } from "../../lib/time";
import { assistantEventIdForRunEvent } from "./assistant-event-id";
import { chatEventsInsertSql } from "./chat-event.service";

import { chatThreadOrganizationCondition } from "./chat-thread-organization.service";

const EXT_MIMETYPE_MAP: Readonly<Record<string, string>> = {
  png: "image/png",
  jpg: "image/jpeg",
  jpeg: "image/jpeg",
  gif: "image/gif",
  webp: "image/webp",
  avif: "image/avif",
  svg: "image/svg+xml",
  mp4: "video/mp4",
  webm: "video/webm",
  mov: "video/quicktime",
  aac: "audio/aac",
  flac: "audio/flac",
  m4a: "audio/mp4",
  mp3: "audio/mpeg",
  mpga: "audio/mpeg",
  oga: "audio/ogg",
  ogg: "audio/ogg",
  opus: "audio/opus",
  wav: "audio/wav",
  pdf: "application/pdf",
  txt: "text/plain",
  csv: "text/csv",
  md: "text/markdown",
  html: "text/html",
  htm: "text/html",
  har: "application/json",
  json: "application/json",
};

type InsertAssistantEventItem =
  | {
      readonly eventType: "output.message";
      readonly runEventSequenceNumber: number;
      readonly content: string;
      readonly runEventId: string;
    }
  | {
      readonly eventType: "output.error";
      readonly runEventSequenceNumber: number;
      readonly error: string;
      readonly runEventId: string;
    };

export interface InsertAssistantEventsInput {
  readonly runId: string;
  readonly threadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly items: readonly InsertAssistantEventItem[];
}

export function inferMimetype(filename: string): string {
  const ext = filename.split(".").pop()?.toLowerCase();
  return ext
    ? (EXT_MIMETYPE_MAP[ext] ?? "application/octet-stream")
    : "application/octet-stream";
}

/**
 * Supplies the organization the caller already authorized for this thread, so
 * the sort event does not rediscover it. The predicates only re-prove that
 * same scope; they must not narrow which threads the caller could already
 * touch.
 */
interface AuthorizedChatThreadTouchScope {
  readonly userId: string;
  readonly orgId: string;
}

interface ChatThreadTouchOptions {
  readonly touchedAt?: Date;
  readonly eventId?: string;
  readonly authorizedScope?: AuthorizedChatThreadTouchScope;
  /** Retain the authorized scope on the UPDATE itself. */
  readonly orgId?: string;
  /**
   * Set only for a completed or failed run's terminal marker: that marker makes
   * the thread unread, so an archived thread also returns to the default
   * sidebar list. Cancellation is user-initiated and leaves it archived.
   */
  readonly unarchive?: boolean;
  /** External notification delivery consumes unread state for the whole thread. */
  readonly markRead?: boolean;
  /**
   * Monotonic Run terminal marker timestamp (`run.completed`, `run.failed`, or
   * `run.cancelled`). Rides on the same single-row UPDATE as `lastMessageAt`.
   */
  readonly terminalAt?: Date;
  readonly userId?: string;
}

const touchedThread = object({
  userId: string(),
  orgId: string(),
  hidden: boolean(),
  hadUnread: boolean(),
  lastReadAt: pgTimestampWithoutTimezoneToDateSchema.nullable(),
});

function chatThreadTouchSetValues(
  touchedAt: Date,
  options: ChatThreadTouchOptions,
  previouslyArchived: SQL,
) {
  return {
    lastMessageAt: sql`GREATEST(${chatThreads.lastMessageAt}, ${touchedAt.toISOString()}::timestamp)`,
    ...(options.terminalAt
      ? {
          lastTerminalAt: sql`GREATEST(${chatThreads.lastTerminalAt}, ${options.terminalAt.toISOString()}::timestamp)`,
        }
      : {}),
    ...(options.markRead
      ? {
          lastReadAt: sql`GREATEST(${chatThreads.lastReadAt}, ${chatThreads.lastMessageAt}, ${touchedAt.toISOString()}::timestamp)`,
        }
      : {}),
    ...(options.unarchive
      ? {
          archived: sql`CASE WHEN NOT ${previouslyArchived} OR ${chatThreads.muted} THEN ${chatThreads.archived} ELSE false END`,
        }
      : {}),
  };
}

/** The input has already committed. Its sidebar update and all applicable
 * list events now succeed or roll back as one statement. */
export const touchChatThreadLastMessageAtIndependently$ = command(
  async (
    { set },
    threadId: string,
    options: ChatThreadTouchOptions,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const touchedAt = options.touchedAt ?? nowDate();
    const userId = options.authorizedScope?.userId ?? options.userId;
    const orgId = options.authorizedScope?.orgId ?? options.orgId;
    // Direct sends need only the target row. Terminal callbacks also
    // compare pre-update unread or archive state in the same statement.
    const previous = alias(chatThreads, "previous_chat_thread");
    const comparePrevious = options.unarchive || options.markRead;
    const mutation = chatThreadMutation({
      kind: "update",
      name: "touched",
      set: chatThreadTouchSetValues(
        touchedAt,
        options,
        sql`${previous.archived}`,
      ),
      from: comparePrevious ? previous : undefined,
      where: sql`${and(
        eq(chatThreads.id, threadId),
        comparePrevious ? eq(previous.id, chatThreads.id) : undefined,
        userId === undefined ? undefined : eq(chatThreads.userId, userId),
        orgId === undefined
          ? undefined
          : chatThreadOrganizationCondition(orgId),
      )}`,
      extraReturning: comparePrevious
        ? sql`${previous.archived} AS was_archived,
        (${previous.lastReadAt} IS NULL OR ${previous.lastReadAt}<${previous.lastMessageAt}) AS had_unread`
        : undefined,
      events: [
        {
          kind: "sort_touched",
          eventId: options.eventId,
          createdAt: touchedAt,
          visibleOnly: true,
        },
        ...(options.unarchive
          ? [{ kind: "unarchived" as const, onUnarchive: true }]
          : []),
      ],
    });
    if (!options.markRead) {
      await set(writeDb$).execute(
        sql`WITH ${mutation.sql} SELECT id FROM touched`,
      );
      signal.throwIfAborted();
      return;
    }
    const [thread] = parseRawRows(
      touchedThread,
      await set(writeDb$).execute(sql`WITH ${mutation.sql}
      SELECT user_id AS "userId",org_id AS "orgId",hidden,had_unread AS "hadUnread",last_read_at::text AS "lastReadAt" FROM touched`),
    );
    signal.throwIfAborted();
    if (thread && !thread.hidden && thread.lastReadAt && thread.hadUnread) {
      await publishChatThreadReadCursorUpdatedSafely(
        { userId: thread.userId, orgId: thread.orgId },
        { threadId, lastReadAt: thread.lastReadAt.toISOString() },
      );
      signal.throwIfAborted();
    }
  },
);

interface AppendAssistantEventRowsResult {
  readonly insertedRowCount: number;
  readonly syncThroughSeqId: number | undefined;
  readonly shouldAttemptFirstAssistantEventClaim: boolean;
}

export const appendAssistantEventRows$ = command(
  async (
    { set },
    args: InsertAssistantEventsInput,
    signal: AbortSignal,
  ): Promise<AppendAssistantEventRowsResult> => {
    signal.throwIfAborted();
    const database = set(writeDb$);
    if (args.items.length === 0) {
      return {
        insertedRowCount: 0,
        syncThroughSeqId: undefined,
        shouldAttemptFirstAssistantEventClaim: false,
      };
    }

    const [run] = await database
      .select({
        apiStartedAt: activeAgentRuns.apiStartedAt,
        firstAssistantEventAcknowledgedAt:
          activeAgentRuns.firstAssistantEventAcknowledgedAt,
      })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          isNotNull(activeAgentRuns.triggerSource),
        ),
      )
      .limit(1);
    signal.throwIfAborted();

    const insertedRows = parseRawRows(
      chatEventAppendResultSchema,
      await database.execute(
        chatEventsInsertSql(
          args.items.map((item) => {
            const eventIdentity = {
              id: assistantEventIdForRunEvent(args.runId, item.runEventId),
              chatThreadId: args.threadId,
              runId: args.runId,
              runEventSequenceNumber: item.runEventSequenceNumber,
              runEventId: item.runEventId,
            };
            if (item.eventType === "output.message") {
              return {
                ...eventIdentity,
                eventType: item.eventType,
                content: item.content,
              };
            }
            return {
              ...eventIdentity,
              eventType: item.eventType,
              content: null,
              error: item.error,
            };
          }),
        ),
      ),
    );
    signal.throwIfAborted();

    const syncThroughSeqId = insertedRows.reduce<number | undefined>(
      (max, row) => {
        return max === undefined || row.seqId > max ? row.seqId : max;
      },
      undefined,
    );

    return {
      insertedRowCount: insertedRows.length,
      syncThroughSeqId,
      shouldAttemptFirstAssistantEventClaim:
        run !== undefined &&
        run.apiStartedAt !== null &&
        run.firstAssistantEventAcknowledgedAt === null,
    };
  },
);
