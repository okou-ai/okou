import {
  chatEventRowSchema,
  type ChatEventRow,
} from "@okouai/api-contracts/contracts/chat-event-rows";
import { CURRENT_CHAT_EVENT_SCHEMA_VERSION } from "@okouai/api-contracts/contracts/chat-event-schema-version";
import { int, looseObject, string, type infer as zInfer } from "zod";

import { safeJsonParse } from "../signals/utils";

/**
 * Chat Event V9 transition code: adjacent Snapshot upgrades for immutable R2
 * objects written by a V8 API. Every V8 thread keeps its V8 pointer until the
 * snapshot cron (or a read-time refresh) publishes a V9 pointer beside it.
 *
 * Removed in Chat Event V9 Release 3 once every Snapshot pointer is V9 (all
 * chat_event_snapshots.archive_schema_version = 9) and pre-V9 APIs have left
 * the production rollback window.
 */
export const PREVIOUS_CHAT_EVENT_SNAPSHOT_SCHEMA_VERSION = 8;

/** Snapshot versions a V9 API may read during the V8 -> V9 transition. */
export const READABLE_CHAT_EVENT_SNAPSHOT_SCHEMA_VERSIONS = [
  CURRENT_CHAT_EVENT_SCHEMA_VERSION,
  PREVIOUS_CHAT_EVENT_SNAPSHOT_SCHEMA_VERSION,
] as const;

/** Lenient stored-row shape; the strict V9 schema validates the output. */
const storedSnapshotRowSchema = looseObject({
  id: string(),
  chatThreadId: string(),
  seqId: int(),
  eventType: string(),
});

type StoredSnapshotRow = zInfer<typeof storedSnapshotRowSchema>;

/**
 * V8 -> V9: drop retired `output.followups` rows; keep the remaining 12 event
 * types and all fields unchanged.
 */
function upgradeV8SnapshotRows(
  rows: readonly StoredSnapshotRow[],
): readonly StoredSnapshotRow[] {
  return rows.filter((row) => {
    return row.eventType !== "output.followups";
  });
}

/**
 * Every schema bump that can preserve historical data registers its adjacent
 * Snapshot upgrade here before the new version ships.
 */
function adjacentSnapshotUpgrade(
  sourceVersion: number,
):
  | ((rows: readonly StoredSnapshotRow[]) => readonly StoredSnapshotRow[])
  | undefined {
  switch (sourceVersion) {
    case 8: {
      return upgradeV8SnapshotRows;
    }
    default: {
      return undefined;
    }
  }
}

function decodeStoredSnapshotRows(body: Buffer): readonly StoredSnapshotRow[] {
  const text = body.toString("utf8");
  if (text.length === 0) {
    return [];
  }
  if (!text.endsWith("\n")) {
    throw new Error("Chat Event snapshot must be newline-delimited JSON");
  }
  return text
    .slice(0, -1)
    .split("\n")
    .map((line) => {
      const parsed = safeJsonParse(line);
      if (parsed === undefined) {
        throw new Error("Chat Event snapshot contains invalid JSON");
      }
      return storedSnapshotRowSchema.parse(parsed);
    });
}

function encodeChatEventSnapshotBody(rows: readonly ChatEventRow[]): Buffer {
  return Buffer.from(
    rows
      .map((row) => {
        return `${JSON.stringify(row)}\n`;
      })
      .join(""),
  );
}

/**
 * Upgrade an older stored Snapshot prefix to the current V9 row contract. The
 * source rows are parsed leniently; every surviving row must satisfy the
 * strict V9 row schema. Callers keep the source pointer's physical coverage
 * and append PostgreSQL rows after it, which are already current.
 */
export function upgradeChatEventSnapshotBody(
  body: Buffer,
  sourceVersion: number,
): {
  readonly body: Buffer;
  readonly rows: readonly ChatEventRow[];
  /** Last stored row before the upgrade; it pairs with the source pointer. */
  readonly sourceTerminal: {
    readonly id: string | null;
    readonly seqId: number;
  };
} {
  if (sourceVersion > CURRENT_CHAT_EVENT_SCHEMA_VERSION) {
    throw new Error("Chat Event Snapshot is newer than this API");
  }
  let rows = decodeStoredSnapshotRows(body);
  const storedTerminal = rows.at(-1);
  const sourceTerminal = {
    id: storedTerminal?.id ?? null,
    seqId: storedTerminal?.seqId ?? 0,
  };
  for (
    let version = sourceVersion;
    version < CURRENT_CHAT_EVENT_SCHEMA_VERSION;
    version += 1
  ) {
    const upgrade = adjacentSnapshotUpgrade(version);
    if (upgrade === undefined) {
      throw new Error(
        `Missing Chat Event Snapshot upgrade from V${version.toString()} to V${(version + 1).toString()}`,
      );
    }
    rows = upgrade(rows);
  }
  const current = rows.map((row) => {
    return chatEventRowSchema.parse(row);
  });
  return {
    body:
      sourceVersion === CURRENT_CHAT_EVENT_SCHEMA_VERSION
        ? body
        : encodeChatEventSnapshotBody(current),
    rows: current,
    sourceTerminal,
  };
}
