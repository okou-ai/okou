import { createHash } from "node:crypto";
import { promisify } from "node:util";
import { gunzip } from "node:zlib";

import { chatEventFromRow } from "@okouai/api-contracts/contracts/chat-event-row-projection";
import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import { CURRENT_CHAT_EVENT_SCHEMA_VERSION } from "@okouai/api-contracts/contracts/chat-event-schema-version";
import {
  groupSemanticChatEvents,
  semanticChatEventsFromChatEvents,
} from "@okouai/api-contracts/contracts/chat-event-semantics";
import { revokedChatEventIds } from "@okouai/api-contracts/contracts/chat-events";
import { command } from "ccstate";
import { and, asc, eq, gt, inArray, sql } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatEventSnapshots } from "@okouai/db/schema/chat-event-snapshot";
import { chatThreads } from "@okouai/db/runtime/chat-thread";

import { db$ } from "../external/db";
import { env } from "../../lib/env";
import { downloadS3Buffer } from "../external/s3";
import {
  decodeChatEventSnapshotBody,
  validateChatEventSnapshotRows,
} from "./chat-event-snapshot-body.service";
import {
  chatEventRowFromDbRow,
  chatEventRowSelection,
} from "./chat-event-row-read.service";

const gunzipAsync = promisify(gunzip);

/** Shared-thread reader: capture the SQL snapshot before downloading immutable bytes. */
const readSharedThreadChatEventHistory$ = command(
  async (
    { get },
    chatThreadId: string,
    signal: AbortSignal,
  ): Promise<readonly ChatEventRow[]> => {
    const db = get(db$);
    const thread = db
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(eq(chatThreads.id, chatThreadId))
      .limit(1)
      .as("shared_history_thread");
    const head = db
      .select({
        lastSeqId: chatEventSnapshots.lastSeqId,
        terminalSeqId: chatEventSnapshots.terminalSeqId,
        terminalEventId: chatEventSnapshots.terminalEventId,
        objectKey: chatEventSnapshots.objectKey,
      })
      .from(chatEventSnapshots)
      .where(
        and(
          eq(chatEventSnapshots.chatThreadId, thread.id),
          eq(
            chatEventSnapshots.archiveSchemaVersion,
            CURRENT_CHAT_EVENT_SCHEMA_VERSION,
          ),
        ),
      )
      .limit(1)
      .as("shared_history_head");
    const tail = db
      .select(chatEventRowSelection())
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.chatThreadId, thread.id),
          gt(chatEvents.seqId, sql`coalesce(${head.lastSeqId}, 0)`),
        ),
      )
      .as("shared_history_tail");
    // The real parent and both optional children share one statement snapshot.
    // Capture the entire tail, including gaps, before any immutable-object I/O.
    const rows = await db
      .select({
        head: { ...head._.selectedFields },
        row: { ...tail._.selectedFields },
      })
      .from(thread)
      .leftJoinLateral(head, sql`true`)
      .leftJoinLateral(tail, sql`true`)
      .orderBy(asc(tail.seqId));
    signal.throwIfAborted();
    const capturedHead = rows[0]?.head;
    if (
      capturedHead &&
      (capturedHead.lastSeqId <= 0 ||
        capturedHead.objectKey.trim().length === 0)
    ) {
      throw new Error("Chat event snapshot head is not reusable");
    }
    const captured = {
      head: capturedHead,
      tail: rows.flatMap(({ row }) => {
        return row === null ? [] : [chatEventRowFromDbRow(row)];
      }),
    };
    if (!captured.head) {
      return captured.tail;
    }
    const compressed = await get(
      downloadS3Buffer(
        env("R2_USER_STORAGES_BUCKET_NAME"),
        captured.head.objectKey,
      ),
    );
    signal.throwIfAborted();
    if (
      createHash("sha256").update(compressed).digest("hex") !==
      snapshotObjectDigest(captured.head.objectKey)
    ) {
      throw new Error("Chat event snapshot checksum is invalid");
    }
    const decompressed = await gunzipAsync(compressed);
    signal.throwIfAborted();
    // Archived rows use PostgreSQL's lowercase UUIDs. Requests can use either case.
    const snapshot = decodeSnapshotRows(
      decompressed,
      chatThreadId.toLowerCase(),
      captured.head.lastSeqId,
      {
        eventId: captured.head.terminalEventId,
        seqId: captured.head.terminalSeqId,
      },
    );
    return [...snapshot, ...captured.tail];
  },
);

const revoker = alias(chatEvents, "revoker");

// Only a Run's last selected answer and the confirmations after it can
// change places. Earlier answers already have a later answer in the selection.
function replyAndFollowUpPositions(rows: readonly ChatEventRow[]) {
  const positions = new Map<string, number[]>();
  for (const [index, { runId, eventType, revokesEventId }] of rows.entries()) {
    if (runId === null) {
      continue;
    }
    if (eventType === "output.message") {
      positions.set(runId, [index]);
    } else if (eventType === "input.prompt" && revokesEventId !== null) {
      positions.get(runId)?.push(index);
    }
  }
  for (const [runId, indices] of positions) {
    if (indices.length === 1) {
      positions.delete(runId);
    }
  }
  return positions;
}

function selectSharedEvents(
  history: readonly ChatEventRow[],
  selectedEventIds: readonly string[],
) {
  const revoked = revokedChatEventIds(history);
  const requested = new Set(
    selectedEventIds.map((id) => {
      return id.toLowerCase();
    }),
  );
  // After retention a live event can reuse an archived ID. Match the
  // newest occurrence, as Web and the next snapshot publication do.
  const rows: ChatEventRow[] = [];
  for (let i = history.length - 1; i >= 0; i--) {
    const row = history[i]!;
    if (requested.delete(row.id) && !revoked.has(row.id)) {
      rows.push(row);
    }
  }
  rows.reverse();
  const positions = replyAndFollowUpPositions(rows);
  if (positions.size === 0) {
    return rows;
  }

  // The original submission, completion and even the true last answer can
  // all be outside the selection. Use Web's transcript order, but fill only
  // the selected positions of each Run so unrelated messages stay in place.
  const selected = new Map<
    number,
    { row: ChatEventRow; slots: ArrayIterator<number> }
  >();
  for (const indices of positions.values()) {
    const slots = indices.values();
    for (const index of indices) {
      const row = rows[index]!;
      selected.set(row.seqId, { row, slots });
    }
  }
  const semantic = semanticChatEventsFromChatEvents(
    history.map(chatEventFromRow),
  );
  for (const group of groupSemanticChatEvents(semantic).activeGroups) {
    for (const { event } of group.events) {
      const match = selected.get(event.seqId);
      if (match) {
        rows[match.slots.next().value!] = match.row;
      }
    }
  }
  return rows;
}

export const readSelectedThreadEvents$ = command(
  async (
    { get, set },
    {
      threadId,
      selectedEventIds,
    }: {
      readonly threadId: string;
      readonly selectedEventIds: readonly string[];
    },
    signal: AbortSignal,
  ) => {
    // A revocation can be outside the selection. Each event has at most one
    // revoker, so this join preserves the count used to detect missing rows.
    const selected = await get(db$)
      .select({ row: chatEventRowSelection(), revokedBy: revoker.id })
      .from(chatEvents)
      .leftJoin(revoker, eq(revoker.revokesEventId, chatEvents.id))
      .where(
        and(
          eq(chatEvents.chatThreadId, threadId),
          inArray(chatEvents.id, [...selectedEventIds]),
        ),
      )
      .orderBy(asc(chatEvents.seqId));
    signal.throwIfAborted();
    if (selected.length === selectedEventIds.length) {
      const rows = selected.flatMap(({ row, revokedBy }) => {
        return revokedBy === null ? [chatEventRowFromDbRow(row)] : [];
      });
      if (replyAndFollowUpPositions(rows).size === 0) {
        return rows;
      }
    }

    const history = await set(
      readSharedThreadChatEventHistory$,
      threadId,
      signal,
    );
    signal.throwIfAborted();
    return selectSharedEvents(history, selectedEventIds);
  },
);

function decodeSnapshotRows(
  body: Buffer,
  chatThreadId: string,
  lastSeqId: number,
  terminalCursor: {
    readonly eventId: string | null;
    readonly seqId: number | null;
  },
): readonly ChatEventRow[] {
  const rows = decodeChatEventSnapshotBody(body);
  validateChatEventSnapshotRows(rows);
  let previousSeqId: number | null = null;
  for (const row of rows) {
    if (
      row.chatThreadId !== chatThreadId ||
      (previousSeqId !== null && row.seqId <= previousSeqId) ||
      row.seqId > lastSeqId
    ) {
      throw new Error("Chat event snapshot ordering metadata is invalid");
    }
    previousSeqId = row.seqId;
  }
  const storedTerminal = {
    id: rows.at(-1)?.id ?? null,
    seqId: rows.at(-1)?.seqId ?? 0,
  };
  if (
    terminalCursor.seqId !== null &&
    (storedTerminal.id !== terminalCursor.eventId ||
      storedTerminal.seqId !== terminalCursor.seqId)
  ) {
    throw new Error("Chat event snapshot terminal metadata is invalid");
  }
  return rows;
}

function snapshotObjectDigest(objectKey: string): string {
  const digest = /-([0-9a-f]{64})\.ndjson\.gz$/u.exec(objectKey)?.[1];
  if (digest === undefined) {
    throw new Error("Chat event snapshot object key is invalid");
  }
  return digest;
}
