import {
  rawChatEventRowFromDbRow,
  ARCHIVE_ROW_CONTRACT_REVISION,
  LEGACY_ARCHIVE_OBJECT_KEY_PATTERN,
  isCurrentChatEventSnapshotObjectKey,
  isLegacyChatEventSnapshotObjectKey,
  snapshotArchivePageReadPlan,
  snapshotCandidateHead as currentSnapshot,
  snapshotCandidatePrevious as previousSnapshot,
  snapshotCandidateSelection,
} from "./chat-event-row-read.service";
import { createHash, randomUUID } from "node:crypto";
import { promisify } from "node:util";
import { gunzip, gzip } from "node:zlib";

import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import { CURRENT_CHAT_EVENT_SCHEMA_VERSION } from "@okouai/api-contracts/contracts/chat-event-schema-version";
import { command, computed, type Computed } from "ccstate";
import {
  and,
  asc,
  eq,
  gt,
  inArray,
  isNull,
  lt,
  lte,
  or,
  sql,
  type SQL,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { int, string, uuid, object as zObject } from "zod";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatEventSearchMessageWatermarks } from "@okouai/db/schema/chat-event-search";
import {
  chatEventSnapshotGcState,
  chatEventSnapshotScanState,
  chatEventSnapshots,
} from "@okouai/db/schema/chat-event-snapshot";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { userExportEntries } from "@okouai/db/schema/user-export-entry";

import {
  parseRawRows,
  pgInt8ToSafeIntegerSchema,
  pgTimestampWithoutTimezoneToDateSchema,
} from "../../lib/db-raw-rows";
import { env, optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { isForeignKeyViolation, isUniqueViolation } from "../../lib/pg-errors";
import { now, nowDate } from "../../lib/time";
import { db$, rawSqlReadDb$, writeDb$ } from "../external/db";
import {
  deleteS3Objects,
  downloadS3Buffer,
  listS3ObjectsPage,
  putImmutableS3Object,
  type S3Object,
  type S3DownloadFailureDiagnostics,
} from "../external/s3";
import {
  awaitWithSignal,
  isAbortError,
  settle,
  settleIncludingAbort,
} from "../utils";
import {
  NO_DUPLICATE_EVENT_ID_NORMALIZATION,
  prepareChatEventArchiveWithNormalizedIds,
  type DuplicateEventIdNormalizationStats,
} from "./chat-event-snapshot-duplicate-id-normalization";
import {
  ChatEventSnapshotProjectionError,
  decodeChatEventSnapshotBody,
  type ChatEventSnapshotProjectionSubstage,
  type ChatEventSnapshotProjectionVariant,
  validateChatEventSnapshotRows,
} from "./chat-event-snapshot-body.service";
import {
  PREVIOUS_CHAT_EVENT_SNAPSHOT_SCHEMA_VERSION,
  upgradeChatEventSnapshotBody,
} from "../../lib/chat-event-snapshot-upgrade";

const log = logger("api:cron:snapshot-chat-events");

interface ChatEventSnapshotStats {
  readonly snapshots: number;
  readonly archivedEvents: number;
  readonly selectedCandidates: number;
  readonly processedCandidates: number;
  readonly deferredCandidates: number;
  readonly unreadableParents: number;
  readonly skippedUnreadableHeads: number;
  readonly skippedUndecodableHeads: number;
  readonly skippedIncompleteHeads: number;
  readonly skippedFailedHeads: number;
  readonly skippedTimedOutHeads: number;
  readonly oldestCandidateAgeMs: number;
  readonly scanCursorAdvanced: boolean;
  readonly scanWrapped: boolean;
  readonly duplicateEventIdConflictThreads: number;
  readonly duplicateEventIdConflicts: number;
  readonly duplicateEventIdsRemapped: number;
  readonly duplicateEventReferencesRemapped: number;
  readonly r2ObjectsScanned: number;
  readonly r2ObjectsMeasured: number;
  readonly r2ObjectsDeleted: number;
  readonly r2BytesMeasured: number;
  readonly r2BytesDeleted: number;
  readonly r2GcShardsScanned: number;
  readonly r2GcSubpartitionedShards: number;
  readonly r2GcPagesScanned: number;
  readonly r2GcDeferred: boolean;
  readonly r2GcFailed: boolean;
}

interface SnapshotCandidate {
  readonly chatThreadId: string;
  readonly indexedSeqId: number;
  /** Selection timestamp; reported as the batch's archive lag. */
  readonly lastMessageAt: Date;
  readonly headId: string | null;
  readonly headLastSeqId: number | null;
  readonly headLastEventId: string | null;
  readonly headTerminalSeqId: number | null;
  readonly headTerminalEventId: string | null;
  readonly headObjectKey: string | null;
  readonly headArchiveSchemaVersion: number | null;
  /**
   * Chat Event V9 transition: the thread's V8 pointer, read only while no V9
   * head exists so the first V9 Snapshot upgrades the V8 prefix instead of
   * rebuilding from possibly reclaimed Raw Events. Removed in Release 3 once
   * every Snapshot pointer is V9 and pre-V9 APIs have left the rollback window.
   */
  readonly previous: SnapshotSourceMetadata | null;
}

/**
 * Version of the Chat Event row contract stored in Snapshot NDJSON. Bump it
 * whenever the row schema changes; object encoding remains gzip NDJSON.
 */
const ARCHIVE_CONTENT_TYPE = "application/x-ndjson";
const ARCHIVE_CONTENT_ENCODING = "gzip";
/** Object-key revision for snapshots validated after Phase B. */
const gzipAsync = promisify(gzip);
const gunzipAsync = promisify(gunzip);
/**
 * At the 10-minute cron cadence this cap permits 144k changed threads per day.
 * Normal traffic re-archives roughly 700 active threads per day, so the cap
 * leaves ample room for bursts while keeping each invocation bounded.
 */
const DEFAULT_THREAD_BATCH_SIZE = 1000;
const SNAPSHOT_THREAD_CONCURRENCY = 8;
const SNAPSHOT_THREAD_TIMEOUT_MS = 30 * 1000;
/**
 * Stop starting new thread work after two minutes. A final per-thread timeout
 * can extend the worker phase to 2.5 minutes, leaving half of the platform's
 * five-minute request window for candidate reads, GC, cursor CAS, and terminal
 * completion accounting.
 */
const SNAPSHOT_THREAD_START_BUDGET_MS = 2 * 60 * 1000;
const GLOBAL_SNAPSHOT_SCAN_SCOPE = "global";
const EVENT_PAGE_SIZE = 1000;
const R2_GC_GRACE_HOURS = 24 * 7;
const R2_GC_SHARDS_PER_RUN = 16;
const R2_GC_SHARD_COUNT = 16 ** 3;
const R2_GC_PAGE_SIZE = 1000;
const R2_GC_SLOT_MS = 10 * 60 * 1000;
const R2_GC_WORK_BUDGET_MS = 30 * 1000;
const SNAPSHOT_GC_DELETE_QUOTA = 1000;
type ArchiveEventRow = Pick<
  typeof chatEvents.$inferSelect,
  | "id"
  | "chatThreadId"
  | "runId"
  | "revokesEventId"
  | "eventType"
  | "payload"
  | "failureReason"
  | "contextType"
  | "contextId"
  | "runEventSequenceNumber"
  | "runEventId"
  | "seqId"
  | "createdAt"
>;

function chatEventSnapshotThreadBatchSize(): number {
  const raw = optionalEnv("CHAT_EVENT_SNAPSHOT_BATCH_SIZE");
  if (raw === undefined) {
    return DEFAULT_THREAD_BATCH_SIZE;
  }
  const parsed = Number(raw);
  if (!Number.isInteger(parsed) || parsed <= 0) {
    throw new Error(
      "CHAT_EVENT_SNAPSHOT_BATCH_SIZE must be a positive integer",
    );
  }
  return parsed;
}

function hoursBefore(now: Date, hours: number): Date {
  return new Date(now.getTime() - hours * 60 * 60 * 1000);
}

function encodeArchiveLine(line: ChatEventRow): Buffer {
  return Buffer.from(`${JSON.stringify(line)}\n`);
}

/**
 * One canonical archived chat event, one NDJSON line. Fields are listed
 * explicitly so a chat_events schema change cannot silently alter the durable
 * wire shape.
 */

function archiveLine(row: ArchiveEventRow): Buffer {
  return encodeArchiveLine(rawChatEventRowFromDbRow(row));
}

function sha256Hex(buffer: Buffer): string {
  return createHash("sha256").update(buffer).digest("hex");
}

function chatEventSnapshotObjectKey(
  chatThreadId: string,
  lastSeqId: number,
  contentSha256: string,
): string {
  return `chat-events/${chatThreadId}/${lastSeqId}-r${ARCHIVE_ROW_CONTRACT_REVISION.toString()}-${contentSha256}.ndjson.gz`;
}

interface CanonicalEventArchive {
  readonly lines: readonly Buffer[];
  readonly count: number;
  readonly lastPhysicalEventId: string | null;
  readonly lastRetainedEventId: string | null;
  readonly lastRetainedSeqId: number | null;
  readonly lastSeqId: number;
}

const readCanonicalEvents$ = command(
  async (
    { get },
    candidate: SnapshotCandidate,
    fromSeqId: number,
  ): Promise<CanonicalEventArchive> => {
    const db = get(db$);
    const lines: Buffer[] = [];
    let cursor = fromSeqId;
    let count = 0;
    let lastPhysicalEventId: string | null = null;
    let lastRetainedEventId: string | null = null;
    let lastRetainedSeqId: number | null = null;
    for (;;) {
      const plan = snapshotArchivePageReadPlan({
        threadId: candidate.chatThreadId,
        afterSeqId: cursor,
        throughSeqId: candidate.indexedSeqId,
        limit: EVENT_PAGE_SIZE,
      });
      const rows = await db
        .select(plan.columns)
        .from(chatEvents)
        .where(plan.condition)
        .orderBy(plan.order)
        .limit(plan.limit);
      for (const row of rows) {
        lastPhysicalEventId = row.id;
        lines.push(archiveLine(row));
        lastRetainedEventId = row.id;
        lastRetainedSeqId = row.seqId;
      }
      count += rows.length;
      const lastRow = rows[rows.length - 1];
      if (lastRow !== undefined) {
        cursor = lastRow.seqId;
      }
      if (rows.length < EVENT_PAGE_SIZE) {
        return {
          lines,
          count,
          lastPhysicalEventId,
          lastRetainedEventId,
          lastRetainedSeqId,
          lastSeqId: candidate.indexedSeqId,
        };
      }
    }
  },
);

interface SnapshotSource {
  readonly id: string;
  readonly lastSeqId: number;
  readonly lastEventId: string;
  readonly terminalSeqId: number | null;
  readonly terminalEventId: string | null;
  readonly objectKey: string;
  readonly schemaVersion: number;
}

type SnapshotSkipReason = "unreadable" | "undecodable" | "incomplete";
type SnapshotDecodeFailureClass =
  "checksum" | "gzip" | "raw_row" | "projection" | "prefix" | "terminal";

type SnapshotDownloadFailureClass =
  | "not_found"
  | "access_denied"
  | "throttled"
  | "upstream"
  | "timeout"
  | "transport"
  | "local_resource"
  | "body"
  | "unknown";

type SnapshotLocalResourceErrorCode = "EBUSY" | "EMFILE";

interface SnapshotDownloadFailure {
  readonly failureClass: SnapshotDownloadFailureClass;
  readonly failureCode?: SnapshotLocalResourceErrorCode;
  readonly downloadStage?: S3DownloadFailureDiagnostics["stage"];
  readonly providerStatus?: number;
  /** SDK attempts include the initial request; retries exclude it. */
  readonly providerAttempts?: number;
  readonly providerRetries?: number;
}

class SnapshotDecodeFailure extends Error {
  readonly failureClass: SnapshotDecodeFailureClass;
  readonly projectionSubstage: ChatEventSnapshotProjectionSubstage | undefined;
  readonly projectionVariant: ChatEventSnapshotProjectionVariant | undefined;

  constructor(
    failureClass: SnapshotDecodeFailureClass,
    projectionFailure?: ChatEventSnapshotProjectionError,
  ) {
    super("Chat Event Snapshot decode failed");
    this.name = "SnapshotDecodeFailure";
    this.failureClass = failureClass;
    this.projectionSubstage = projectionFailure?.projectionSubstage;
    this.projectionVariant = projectionFailure?.projectionVariant;
  }
}

type SnapshotSkippedResolution =
  | {
      readonly kind: "skipped";
      readonly reason: "incomplete";
    }
  | {
      readonly kind: "skipped";
      readonly reason: "unreadable";
      readonly downloadFailure: SnapshotDownloadFailure;
    }
  | {
      readonly kind: "skipped";
      readonly reason: "undecodable";
      readonly failureClass: SnapshotDecodeFailureClass;
      readonly projectionSubstage?: ChatEventSnapshotProjectionSubstage;
      readonly projectionVariant?: ChatEventSnapshotProjectionVariant;
    };

type SnapshotSourceResolution =
  | { readonly kind: "initial" }
  | { readonly kind: "reusable"; readonly source: SnapshotSource }
  | SnapshotSkippedResolution;

interface SnapshotSourceMetadata {
  readonly id: string;
  readonly lastSeqId: number | null;
  readonly lastEventId: string | null;
  readonly terminalSeqId: number | null;
  readonly terminalEventId: string | null;
  readonly objectKey: string | null;
  readonly schemaVersion: number | null;
}

function resolveSnapshotSource(
  source: SnapshotSourceMetadata | undefined,
): SnapshotSourceResolution {
  if (source === undefined) {
    return { kind: "initial" };
  }
  if (
    source.lastSeqId === null ||
    source.lastSeqId <= 0 ||
    source.lastEventId === null ||
    source.objectKey === null ||
    source.objectKey.trim().length === 0 ||
    source.schemaVersion === null
  ) {
    return { kind: "skipped", reason: "incomplete" };
  }
  if (!(
    (source.terminalSeqId === 0 && source.terminalEventId === null) ||
    (source.terminalSeqId !== null &&
      source.terminalSeqId > 0 &&
      source.terminalSeqId <= source.lastSeqId &&
      source.terminalEventId !== null)
  )) {
    return { kind: "skipped", reason: "incomplete" };
  }
  return {
    kind: "reusable",
    source: {
      id: source.id,
      lastSeqId: source.lastSeqId,
      lastEventId: source.lastEventId,
      terminalSeqId: source.terminalSeqId,
      terminalEventId: source.terminalEventId,
      objectKey: source.objectKey,
      schemaVersion: source.schemaVersion,
    },
  };
}

function candidateSourceResolution(
  candidate: SnapshotCandidate,
): SnapshotSourceResolution {
  if (candidate.headId === null && candidate.previous !== null) {
    // Chat Event V9 transition (removed in Release 3): upgrade the V8 prefix.
    return resolveSnapshotSource(candidate.previous);
  }
  return candidateHeadResolution(candidate);
}

function candidateHeadResolution(
  candidate: SnapshotCandidate,
): SnapshotSourceResolution {
  return resolveSnapshotSource(
    candidate.headId === null
      ? undefined
      : {
          id: candidate.headId,
          lastSeqId: candidate.headLastSeqId,
          lastEventId: candidate.headLastEventId,
          terminalSeqId: candidate.headTerminalSeqId,
          terminalEventId: candidate.headTerminalEventId,
          objectKey: candidate.headObjectKey,
          schemaVersion: candidate.headArchiveSchemaVersion,
        },
  );
}

function candidateCurrentSource(
  candidate: SnapshotCandidate,
): SnapshotSource | null {
  const resolved = candidateHeadResolution(candidate);
  if (resolved.kind === "initial") {
    return null;
  }
  if (resolved.kind === "skipped") {
    throw new Error("Chat Event Snapshot pointer is not reusable");
  }
  return resolved.source;
}

type SnapshotPrefixResolution =
  | {
      readonly kind: "reusable";
      readonly body: Buffer;
      readonly terminalSeqId: number;
      readonly terminalEventId: string | null;
    }
  | SnapshotSkippedResolution;

interface SnapshotPrefixArgs {
  readonly bucket: string;
  readonly chatThreadId: string;
  readonly source: SnapshotSource;
}

function validateSnapshotPrefixRows(
  rows: readonly ChatEventRow[],
  args: SnapshotPrefixArgs,
): void {
  for (const [index, row] of rows.entries()) {
    if (
      row.chatThreadId !== args.chatThreadId ||
      row.seqId > args.source.lastSeqId ||
      (index > 0 && row.seqId <= (rows[index - 1]?.seqId ?? 0))
    ) {
      throw new Error("Chat Event Snapshot body violates prefix ordering");
    }
  }
}

function validateSnapshotPrefixTerminal(
  args: SnapshotPrefixArgs,
  terminalSeqId: number,
  terminalEventId: string | null,
): void {
  if (
    args.source.terminalSeqId !== terminalSeqId ||
    args.source.terminalEventId !== terminalEventId
  ) {
    throw new Error(
      "Chat Event Snapshot body does not match its terminal cursor",
    );
  }
}

async function decodeSnapshotStage<T>(
  failureClass: SnapshotDecodeFailureClass,
  decode: () => T | Promise<T>,
): Promise<T> {
  const decoded = await settle(
    (async () => {
      return await decode();
    })(),
  );
  if (!decoded.ok) {
    throw new SnapshotDecodeFailure(
      failureClass,
      decoded.error instanceof ChatEventSnapshotProjectionError
        ? decoded.error
        : undefined,
    );
  }
  return decoded.value;
}

async function decodeSnapshotPrefix(
  compressed: Buffer,
  args: SnapshotPrefixArgs,
): Promise<{
  readonly body: Buffer;
  readonly terminalSeqId: number;
  readonly terminalEventId: string | null;
}> {
  const digest = /-([0-9a-f]{64})\.ndjson\.gz$/u.exec(
    args.source.objectKey,
  )?.[1];
  if (digest === undefined || sha256Hex(compressed) !== digest) {
    throw new SnapshotDecodeFailure("checksum");
  }
  const decompressed = await decodeSnapshotStage("gzip", async () => {
    return await gunzipAsync(compressed);
  });
  // Chat Event V9 transition (removed in Release 3): an older prefix is
  // upgraded in memory; its stored terminal row still pairs with the source pointer.
  const decoded = await decodeSnapshotStage("raw_row", () => {
    if (args.source.schemaVersion === CURRENT_CHAT_EVENT_SCHEMA_VERSION) {
      const rows = decodeChatEventSnapshotBody(decompressed);
      const stored = rows.at(-1);
      return {
        body: decompressed,
        rows,
        sourceTerminal: { id: stored?.id ?? null, seqId: stored?.seqId ?? 0 },
      };
    }
    return upgradeChatEventSnapshotBody(
      decompressed,
      args.source.schemaVersion,
    );
  });
  const decodedRows = decoded.rows;
  await decodeSnapshotStage("projection", () => {
    validateChatEventSnapshotRows(decodedRows);
  });
  await decodeSnapshotStage("prefix", () => {
    validateSnapshotPrefixRows(decodedRows, args);
  });
  await decodeSnapshotStage("terminal", () => {
    validateSnapshotPrefixTerminal(
      args,
      decoded.sourceTerminal.seqId,
      decoded.sourceTerminal.id,
    );
  });
  const terminal = decodedRows.at(-1);
  return {
    // Preserve stored bytes when already current; upgraded prefixes carry V9 bytes.
    body: decoded.body,
    terminalSeqId: terminal?.seqId ?? 0,
    terminalEventId: terminal?.id ?? null,
  };
}

function snapshotDownloadFailureClass(
  error: unknown,
  stage: S3DownloadFailureDiagnostics["stage"] | undefined,
  providerStatus: number | undefined,
): SnapshotDownloadFailureClass {
  const name =
    typeof error === "object" && error !== null && "name" in error
      ? error.name
      : undefined;
  const code =
    typeof error === "object" && error !== null && "code" in error
      ? error.code
      : undefined;
  if (
    providerStatus === 404 ||
    ["NoSuchKey", "NotFound"].some((allowed) => {
      return name === allowed;
    })
  ) {
    return "not_found";
  }
  if (
    providerStatus === 401 ||
    providerStatus === 403 ||
    [
      "AccessDenied",
      "InvalidAccessKeyId",
      "SignatureDoesNotMatch",
      "ExpiredToken",
      "InvalidToken",
    ].some((allowed) => {
      return name === allowed;
    })
  ) {
    return "access_denied";
  }
  if (
    providerStatus === 429 ||
    ["SlowDown", "Throttling", "ThrottlingException"].some((allowed) => {
      return name === allowed;
    })
  ) {
    return "throttled";
  }
  if (providerStatus !== undefined && providerStatus >= 500) {
    return "upstream";
  }
  if (
    ["TimeoutError", "RequestTimeout", "RequestTimeoutException"].some(
      (allowed) => {
        return name === allowed;
      },
    ) ||
    code === "ETIMEDOUT"
  ) {
    return "timeout";
  }
  if (
    [
      "ECONNRESET",
      "ECONNREFUSED",
      "ENOTFOUND",
      "EAI_AGAIN",
      "EPIPE",
      "UND_ERR_SOCKET",
    ].some((allowed) => {
      return code === allowed;
    })
  ) {
    return "transport";
  }
  return stage === "read_body" ? "body" : "unknown";
}

function snapshotLocalResourceErrorCode(
  error: unknown,
): SnapshotLocalResourceErrorCode | undefined {
  // SDK errors may wrap local failures. Bound both traversal and allocation;
  // unknown codes and causes outside this budget must remain unattributed.
  const maxNodes = 8;
  const pending: unknown[] = [error];
  const seen = new Set<object>();
  for (const current of pending) {
    if (typeof current !== "object" || current === null || seen.has(current)) {
      continue;
    }
    seen.add(current);
    if (
      "code" in current &&
      (current.code === "EBUSY" || current.code === "EMFILE")
    ) {
      return current.code;
    }
    if ("cause" in current && pending.length < maxNodes) {
      pending.push(current.cause);
    }
    if (current instanceof AggregateError) {
      const errors: readonly unknown[] = current.errors;
      pending.push(...errors.slice(0, maxNodes - pending.length));
    }
  }
  return undefined;
}

function snapshotDownloadFailure(
  error: unknown,
  diagnostics: S3DownloadFailureDiagnostics | undefined,
): SnapshotDownloadFailure {
  const status = diagnostics?.providerStatus;
  const attempts = diagnostics?.providerAttempts;
  const providerStatus =
    status !== undefined &&
    Number.isInteger(status) &&
    status >= 100 &&
    status <= 599
      ? status
      : undefined;
  // Bound diagnostic cardinality without inventing an exact count for outliers.
  const providerAttempts =
    attempts !== undefined &&
    Number.isInteger(attempts) &&
    attempts >= 1 &&
    attempts <= 100
      ? attempts
      : undefined;
  const failureClass = snapshotDownloadFailureClass(
    error,
    diagnostics?.stage,
    providerStatus,
  );
  const failureCode =
    failureClass === "unknown" || failureClass === "body"
      ? snapshotLocalResourceErrorCode(error)
      : undefined;
  return {
    failureClass: failureCode === undefined ? failureClass : "local_resource",
    ...(failureCode === undefined ? {} : { failureCode }),
    ...(diagnostics === undefined ? {} : { downloadStage: diagnostics.stage }),
    ...(providerStatus === undefined ? {} : { providerStatus }),
    ...(providerAttempts === undefined
      ? {}
      : { providerAttempts, providerRetries: providerAttempts - 1 }),
  };
}

function readSnapshotPrefix(
  args: SnapshotPrefixArgs,
  signal: AbortSignal,
): Computed<Promise<SnapshotPrefixResolution>> {
  return computed(async (get): Promise<SnapshotPrefixResolution> => {
    let failureDiagnostics: S3DownloadFailureDiagnostics | undefined;
    const downloaded = await settle(
      get(
        downloadS3Buffer(args.bucket, args.source.objectKey, {
          signal,
          onFailure: (diagnostics) => {
            failureDiagnostics = diagnostics;
          },
        }),
      ),
      signal,
    );
    if (!downloaded.ok) {
      return {
        kind: "skipped",
        reason: "unreadable",
        downloadFailure: snapshotDownloadFailure(
          downloaded.error,
          failureDiagnostics,
        ),
      };
    }
    const decoded = await settle(
      decodeSnapshotPrefix(downloaded.value, args),
      signal,
    );
    if (decoded.ok) {
      return { kind: "reusable", ...decoded.value };
    }
    if (!(decoded.error instanceof SnapshotDecodeFailure)) {
      throw decoded.error;
    }
    return {
      kind: "skipped",
      reason: "undecodable",
      failureClass: decoded.error.failureClass,
      ...(decoded.error.projectionSubstage === undefined ||
      decoded.error.projectionVariant === undefined
        ? {}
        : {
            projectionSubstage: decoded.error.projectionSubstage,
            projectionVariant: decoded.error.projectionVariant,
          }),
    };
  });
}

function exactSnapshotPointer(source: SnapshotSource) {
  return and(
    eq(chatEventSnapshots.id, source.id),
    eq(chatEventSnapshots.lastSeqId, source.lastSeqId),
    eq(chatEventSnapshots.lastEventId, source.lastEventId),
    source.terminalSeqId === null
      ? isNull(chatEventSnapshots.terminalSeqId)
      : eq(chatEventSnapshots.terminalSeqId, source.terminalSeqId),
    source.terminalEventId === null
      ? isNull(chatEventSnapshots.terminalEventId)
      : eq(chatEventSnapshots.terminalEventId, source.terminalEventId),
    eq(chatEventSnapshots.objectKey, source.objectKey),
    eq(chatEventSnapshots.archiveSchemaVersion, source.schemaVersion),
  );
}

/** Publish the current pointer only if its exact source is still current. */
const publishSnapshotVersion$ = command(async function publishSnapshotVersion(
  { set },
  candidate: SnapshotCandidate,
  source: SnapshotSource | null,
  pointer: {
    readonly lastSeqId: number;
    readonly lastEventId: string;
    readonly terminalSeqId: number;
    readonly terminalEventId: string | null;
    readonly objectKey: string;
  },
): Promise<boolean> {
  const db = set(writeDb$);
  const { lastSeqId, lastEventId, terminalSeqId, terminalEventId, objectKey } =
    pointer;
  const current = candidateCurrentSource(candidate);
  if (current !== null) {
    const updated = await db
      .update(chatEventSnapshots)
      .set({
        lastSeqId,
        lastEventId,
        terminalSeqId,
        terminalEventId,
        objectKey,
        createdAt: nowDate(),
      })
      .where(exactSnapshotPointer(current))
      .returning({ id: chatEventSnapshots.id });
    if (updated.length === 0) {
      return false;
    }
    return true;
  }

  if (source !== null) {
    // Chat Event V9 transition (removed in Release 3): insert the V9 pointer
    // beside the V8 pointer only while that exact V8 source still matches.
    const inserted = parseRawRows(
      zObject({ id: uuid() }),
      await db.execute(sql`
        INSERT INTO ${chatEventSnapshots} (
          chat_thread_id,
          last_seq_id,
          last_event_id,
          terminal_seq_id,
          terminal_event_id,
          archive_schema_version,
          object_key
        )
        SELECT
          ${candidate.chatThreadId}::uuid,
          ${lastSeqId}::bigint,
          ${lastEventId}::uuid,
          ${terminalSeqId}::bigint,
          ${terminalEventId}::uuid,
          ${CURRENT_CHAT_EVENT_SCHEMA_VERSION}::integer,
          ${objectKey}::text
        WHERE EXISTS (
          SELECT 1
          FROM ${chatEventSnapshots}
          WHERE ${exactSnapshotPointer(source)}
        )
        RETURNING id
      `),
    );
    return inserted.length > 0;
  }

  const [inserted] = await db
    .insert(chatEventSnapshots)
    .values({
      chatThreadId: candidate.chatThreadId,
      lastSeqId,
      lastEventId,
      terminalSeqId,
      terminalEventId,
      archiveSchemaVersion: CURRENT_CHAT_EVENT_SCHEMA_VERSION,
      objectKey,
    })
    .returning({ id: chatEventSnapshots.id });
  if (inserted === undefined) {
    return false;
  }
  return true;
});

interface ArchivedThread {
  readonly archivedEvents: number | null;
  readonly skippedHead: SnapshotSkipReason | null;
  readonly normalization: DuplicateEventIdNormalizationStats;
}

function skippedArchivedThread(
  resolution: SnapshotSkippedResolution,
): ArchivedThread {
  log.warn("Skipped Chat Event Snapshot pointer", {
    type: "chat_event_snapshot_head_skipped",
    reason: resolution.reason,
    ...(resolution.reason === "unreadable" ? resolution.downloadFailure : {}),
    ...(resolution.reason === "undecodable"
      ? {
          failureClass: resolution.failureClass,
          ...(resolution.projectionSubstage === undefined ||
          resolution.projectionVariant === undefined
            ? {}
            : {
                projectionSubstage: resolution.projectionSubstage,
                projectionVariant: resolution.projectionVariant,
              }),
        }
      : {}),
  });
  return {
    archivedEvents: null,
    skippedHead: resolution.reason,
    normalization: NO_DUPLICATE_EVENT_ID_NORMALIZATION,
  };
}

type ArchivePrefixResolution =
  | {
      readonly kind: "reusable";
      readonly source: SnapshotSource | null;
      readonly prefix: Buffer | null;
      readonly terminalSeqId: number;
      readonly terminalEventId: string | null;
    }
  | SnapshotSkippedResolution;

function resolveArchivePrefix(
  args: {
    readonly bucket: string;
    readonly candidate: SnapshotCandidate;
  },
  signal: AbortSignal,
): Computed<Promise<ArchivePrefixResolution>> {
  return computed(async (get): Promise<ArchivePrefixResolution> => {
    const sourceResolution = candidateSourceResolution(args.candidate);
    signal.throwIfAborted();
    if (sourceResolution.kind === "skipped") {
      return sourceResolution;
    }
    if (sourceResolution.kind === "initial") {
      return {
        kind: "reusable",
        source: null,
        prefix: null,
        terminalSeqId: 0,
        terminalEventId: null,
      };
    }
    const prefixResolution = await get(
      readSnapshotPrefix(
        {
          bucket: args.bucket,
          chatThreadId: args.candidate.chatThreadId,
          source: sourceResolution.source,
        },
        signal,
      ),
    );
    if (prefixResolution.kind === "skipped") {
      return prefixResolution;
    }
    return {
      kind: "reusable",
      source: sourceResolution.source,
      prefix: prefixResolution.body,
      terminalSeqId: prefixResolution.terminalSeqId,
      terminalEventId: prefixResolution.terminalEventId,
    };
  });
}

function physicalSnapshotEventId(
  archiveLastEventId: string | null,
  source: SnapshotSource | null,
): string {
  const lastEventId = archiveLastEventId ?? source?.lastEventId;
  if (lastEventId === undefined) {
    throw new Error("Chat Event Snapshot has no terminal event ID");
  }
  return lastEventId;
}

function terminalSnapshotCursor(
  archive: {
    readonly lastRetainedEventId: string | null;
    readonly lastRetainedSeqId: number | null;
  },
  prefix: {
    readonly terminalEventId: string | null;
    readonly terminalSeqId: number;
  },
): { readonly eventId: string | null; readonly seqId: number } {
  if (archive.lastRetainedSeqId === null) {
    return {
      eventId: prefix.terminalEventId,
      seqId: prefix.terminalSeqId,
    };
  }
  if (archive.lastRetainedEventId === null) {
    throw new Error("Chat Event Snapshot retained cursor is incomplete");
  }
  return {
    eventId: archive.lastRetainedEventId,
    seqId: archive.lastRetainedSeqId,
  };
}

function isCurrentSnapshotWithoutTail(
  archiveEventCount: number,
  source: SnapshotSource | null,
): boolean {
  return (
    archiveEventCount === 0 &&
    source?.schemaVersion === CURRENT_CHAT_EVENT_SCHEMA_VERSION &&
    isCurrentChatEventSnapshotObjectKey(source.objectKey)
  );
}

interface PreparedSnapshotArchive {
  readonly body: Buffer;
  readonly terminalSeqId: number;
  readonly terminalEventId: string | null;
  readonly normalization: DuplicateEventIdNormalizationStats;
}

function logDuplicateEventIdNormalization(
  chatThreadId: string,
  normalization: DuplicateEventIdNormalizationStats,
): void {
  if (normalization.conflictingEventIds === 0) {
    return;
  }
  log.warn("Normalized duplicate chat event IDs in snapshot", {
    type: "chat_event_snapshot_duplicate_ids_normalized",
    chatThreadId,
    conflictingEventIdCount: normalization.conflictingEventIds,
    remappedEventIdCount: normalization.remappedEventIds,
    remappedReferenceCount: normalization.remappedEventReferences,
  });
}

function prepareSnapshotArchive(
  candidate: SnapshotCandidate,
  prefix: Buffer | null,
  prefixTerminal: {
    readonly terminalSeqId: number;
    readonly terminalEventId: string | null;
  },
  archive: CanonicalEventArchive,
): PreparedSnapshotArchive {
  const terminal = terminalSnapshotCursor(archive, prefixTerminal);
  const prepared =
    prefix === null
      ? {
          body: Buffer.concat(archive.lines),
          normalization: NO_DUPLICATE_EVENT_ID_NORMALIZATION,
        }
      : prepareChatEventArchiveWithNormalizedIds(
          candidate.chatThreadId,
          prefix,
          archive.lines,
        );
  logDuplicateEventIdNormalization(
    candidate.chatThreadId,
    prepared.normalization,
  );
  const preparedRows = decodeChatEventSnapshotBody(prepared.body);
  validateChatEventSnapshotRows(preparedRows);
  const preparedTerminal = preparedRows.at(-1);
  const terminalSeqId = preparedTerminal?.seqId ?? 0;
  if (terminalSeqId !== terminal.seqId) {
    throw new Error("Chat Event Snapshot normalization changed event ordering");
  }
  return {
    ...prepared,
    terminalSeqId,
    terminalEventId: preparedTerminal?.id ?? null,
  };
}

function archivedThreadFromPublication(
  published:
    | { readonly ok: true; readonly value: boolean }
    | { readonly ok: false; readonly error: unknown },
  archiveCount: number,
  normalization: DuplicateEventIdNormalizationStats,
): ArchivedThread {
  if (!published.ok) {
    if (
      !isForeignKeyViolation(published.error) &&
      !isUniqueViolation(published.error)
    ) {
      throw published.error;
    }
    return {
      archivedEvents: null,
      skippedHead: null,
      normalization,
    };
  }
  return {
    archivedEvents: published.value ? archiveCount : null,
    skippedHead: null,
    normalization,
  };
}

/**
 * Coarse archive phase a candidate had reached when its bounded deadline
 * fired. It locates a genuinely stuck head without exposing archive content,
 * object keys or event bodies.
 */
type SnapshotArchiveStage =
  "resolve_prefix" | "read_events" | "compress" | "put_object" | "publish";

interface SnapshotArchiveStageRecorder {
  stage: SnapshotArchiveStage;
}

const archiveThread$ = command(async function archiveThread(
  { get, set },
  args: {
    readonly bucket: string;
    readonly candidate: SnapshotCandidate;
    readonly recorder: SnapshotArchiveStageRecorder;
  },
  signal: AbortSignal,
): Promise<ArchivedThread> {
  const { bucket, candidate, recorder } = args;
  const db = get(db$);
  recorder.stage = "resolve_prefix";
  const resolved = await get(
    resolveArchivePrefix({ bucket, candidate }, signal),
  );
  signal.throwIfAborted();
  if (resolved.kind === "skipped") {
    return skippedArchivedThread(resolved);
  }
  const { source, prefix, terminalSeqId, terminalEventId } = resolved;
  const targetSeqId = Math.max(candidate.indexedSeqId, source?.lastSeqId ?? 0);
  recorder.stage = "read_events";
  const archive = await set(
    readCanonicalEvents$,
    { ...candidate, indexedSeqId: targetSeqId },
    source?.lastSeqId ?? 0,
  );
  signal.throwIfAborted();
  if (isCurrentSnapshotWithoutTail(archive.count, source)) {
    return {
      archivedEvents: null,
      skippedHead: null,
      normalization: NO_DUPLICATE_EVENT_ID_NORMALIZATION,
    };
  }
  if (archive.count === 0 && source === null) {
    // A thread can be deleted after candidate selection but before this read.
    const [thread] = await db
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(eq(chatThreads.id, candidate.chatThreadId))
      .limit(1);
    signal.throwIfAborted();
    if (thread === undefined) {
      return {
        archivedEvents: null,
        skippedHead: null,
        normalization: NO_DUPLICATE_EVENT_ID_NORMALIZATION,
      };
    }
    throw new Error(
      `chat event snapshot rebuild for ${candidate.chatThreadId} contained no events through indexed seq ${candidate.indexedSeqId.toString()}`,
    );
  }
  const lastEventId = physicalSnapshotEventId(
    archive.lastPhysicalEventId,
    source,
  );
  const prepared = prepareSnapshotArchive(
    candidate,
    prefix,
    {
      terminalSeqId,
      terminalEventId,
    },
    archive,
  );
  recorder.stage = "compress";
  const compressed = await gzipAsync(prepared.body);
  signal.throwIfAborted();
  const objectKey = chatEventSnapshotObjectKey(
    candidate.chatThreadId,
    targetSeqId,
    sha256Hex(compressed),
  );
  recorder.stage = "put_object";
  const [existingObjectReference] = await db
    .select({ id: chatEventSnapshots.id })
    .from(chatEventSnapshots)
    .where(eq(chatEventSnapshots.objectKey, objectKey))
    .limit(1);
  signal.throwIfAborted();
  if (
    source?.objectKey !== objectKey &&
    existingObjectReference === undefined
  ) {
    await get(
      putImmutableS3Object(
        bucket,
        objectKey,
        compressed,
        ARCHIVE_CONTENT_TYPE,
        {
          signal,
          contentEncoding: ARCHIVE_CONTENT_ENCODING,
        },
      ),
    );
  }
  signal.throwIfAborted();

  recorder.stage = "publish";
  const published = await settle(
    set(publishSnapshotVersion$, candidate, source, {
      lastSeqId: targetSeqId,
      lastEventId,
      terminalSeqId: prepared.terminalSeqId,
      terminalEventId: prepared.terminalEventId,
      objectKey,
    }),
  );
  signal.throwIfAborted();
  return archivedThreadFromPublication(
    published,
    archive.count,
    prepared.normalization,
  );
});

/** Repair or extend one thread without running the global R2 garbage collector. */
export const refreshChatEventSnapshotThread$ = command(
  async (
    { set },
    chatThreadId: string,
    signal: AbortSignal,
  ): Promise<boolean> => {
    // Preserve primary receiver initialization before the selection preflight.
    set(writeDb$);
    const [candidate] = await set(
      loadSnapshotCandidates$,
      [chatThreadId],
      null,
      null,
      1,
    );
    signal.throwIfAborted();
    if (candidate === undefined) {
      return false;
    }
    const archived = await set(
      archiveThread$,
      {
        bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
        candidate,
        recorder: { stage: "resolve_prefix" },
      },
      signal,
    );
    signal.throwIfAborted();
    return archived.archivedEvents !== null;
  },
);

interface R2GcStats {
  readonly scanned: number;
  readonly measured: number;
  readonly deleted: number;
  readonly bytesMeasured: number;
  readonly bytesDeleted: number;
  readonly shardsScanned: number;
  readonly subpartitionedShards: number;
  readonly pagesScanned: number;
  readonly deferred: boolean;
  readonly failed: boolean;
}

function chatEventSnapshotGcPrefixes(now: Date): readonly string[] {
  const slot = Math.floor(now.getTime() / R2_GC_SLOT_MS);
  const first = (slot * R2_GC_SHARDS_PER_RUN) % R2_GC_SHARD_COUNT;
  // Keep the same time-selected window, but change its starting shard on each
  // rotation so a failing shard cannot always consume its siblings' allowance.
  const startOffset =
    Math.floor(slot / (R2_GC_SHARD_COUNT / R2_GC_SHARDS_PER_RUN)) %
    R2_GC_SHARDS_PER_RUN;
  return Array.from({ length: R2_GC_SHARDS_PER_RUN }, (_, offset) => {
    const shard = first + ((startOffset + offset) % R2_GC_SHARDS_PER_RUN);
    return `chat-events/${shard.toString(16).padStart(3, "0")}`;
  });
}

// Reference reads must follow this page's cancellation before deletion starts.
const findR2SnapshotGarbage$ = command(
  async (
    { get },
    objects: readonly S3Object[],
    olderThan: Date,
    signal: AbortSignal,
  ): Promise<{ readonly keys: readonly string[]; readonly bytes: number }> => {
    signal.throwIfAborted();
    const oldObjects = objects.filter((object) => {
      return (
        object.lastModified < olderThan &&
        /^chat-events\/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\//u.test(
          object.key,
        ) &&
        (isCurrentChatEventSnapshotObjectKey(object.key) ||
          isLegacyChatEventSnapshotObjectKey(object.key))
      );
    });
    if (oldObjects.length === 0) {
      return { keys: [], bytes: 0 };
    }
    const db = get(db$);
    const keys = oldObjects.map((object) => {
      return object.key;
    });
    const references = await db
      .select({ objectKey: chatEventSnapshots.objectKey })
      .from(chatEventSnapshots)
      .where(inArray(chatEventSnapshots.objectKey, keys));
    signal.throwIfAborted();
    const exportReferences = await db
      .selectDistinct({ objectKey: userExportEntries.sourceKey })
      .from(userExportEntries)
      .where(inArray(userExportEntries.sourceKey, keys));
    signal.throwIfAborted();
    const protectedKeys = new Set(
      [...references, ...exportReferences].map((reference) => {
        return reference.objectKey;
      }),
    );
    const garbage = oldObjects.filter((object) => {
      return !protectedKeys.has(object.key);
    });
    return {
      keys: garbage.map((object) => {
        return object.key;
      }),
      bytes: garbage.reduce((total, object) => {
        return total + object.size;
      }, 0),
    };
  },
);

function exactSnapshotGcState(
  bucket: string,
  prefix: string,
  state: {
    readonly cursorObjectKey: string | null;
    readonly cycleId: string;
  },
) {
  return and(
    eq(chatEventSnapshotGcState.bucket, bucket),
    eq(chatEventSnapshotGcState.prefix, prefix),
    eq(chatEventSnapshotGcState.cycleId, state.cycleId),
    state.cursorObjectKey === null
      ? isNull(chatEventSnapshotGcState.cursorObjectKey)
      : eq(chatEventSnapshotGcState.cursorObjectKey, state.cursorObjectKey),
  );
}

const collectR2SnapshotGarbage$ = command(
  async function collectR2SnapshotGarbage(
    { get, set },
    bucket: string,
    signal: AbortSignal,
  ): Promise<R2GcStats> {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const now = nowDate();
    const olderThan = hoursBefore(now, R2_GC_GRACE_HOURS);
    const stats = {
      scanned: 0,
      measured: 0,
      deleted: 0,
      bytesMeasured: 0,
      bytesDeleted: 0,
      deleteAttempts: 0,
      shardsScanned: 0,
      subpartitionedShards: 0,
      pagesScanned: 0,
      deferred: false,
      failed: false,
    };
    const workSignal = AbortSignal.any([
      signal,
      AbortSignal.timeout(R2_GC_WORK_BUDGET_MS),
    ]);
    // One page per selected shard keeps both listing and memory bounded. A
    // truncated shard resumes at its own cursor when the rotation visits it next.
    for (const prefix of chatEventSnapshotGcPrefixes(now)) {
      signal.throwIfAborted();
      const remainingDeleteQuota =
        SNAPSHOT_GC_DELETE_QUOTA - stats.deleteAttempts;
      if (remainingDeleteQuota <= 0 || workSignal.aborted) {
        stats.deferred = true;
        break;
      }
      const pageWork = (async () => {
        workSignal.throwIfAborted();
        await db
          .insert(chatEventSnapshotGcState)
          .values({ bucket, prefix })
          .onConflictDoNothing();
        workSignal.throwIfAborted();
        const [state] = await db
          .select({
            cursorObjectKey: chatEventSnapshotGcState.cursorObjectKey,
            cycleId: chatEventSnapshotGcState.cycleId,
          })
          .from(chatEventSnapshotGcState)
          .where(
            and(
              eq(chatEventSnapshotGcState.bucket, bucket),
              eq(chatEventSnapshotGcState.prefix, prefix),
            ),
          );
        workSignal.throwIfAborted();
        if (!state) {
          throw new Error("Chat Event Snapshot GC progress is missing");
        }
        const page = await get(
          listS3ObjectsPage(
            bucket,
            prefix,
            Math.min(R2_GC_PAGE_SIZE, remainingDeleteQuota),
            state.cursorObjectKey ?? undefined,
            workSignal,
          ),
        );
        workSignal.throwIfAborted();
        stats.shardsScanned++;
        stats.pagesScanned++;
        stats.scanned += page.objects.length;
        const garbage = await set(
          findR2SnapshotGarbage$,
          page.objects,
          olderThan,
          workSignal,
        );
        workSignal.throwIfAborted();
        stats.measured += garbage.keys.length;
        stats.bytesMeasured += garbage.bytes;
        if (garbage.keys.length > 0) {
          // Failed and uncertain provider attempts consume the allowance too.
          stats.deleteAttempts += garbage.keys.length;
          // A failed page leaves only this shard's position replayable.
          await get(deleteS3Objects(bucket, garbage.keys, workSignal));
          workSignal.throwIfAborted();
          stats.deleted += garbage.keys.length;
          stats.bytesDeleted += garbage.bytes;
        }
        const nextCursor = page.isTruncated ? page.objects.at(-1)?.key : null;
        if (nextCursor === undefined) {
          throw new Error("Chat Event Snapshot GC page has no resume position");
        }
        const nextState = {
          cursorObjectKey: nextCursor,
          cycleId: page.isTruncated ? state.cycleId : randomUUID(),
        };
        // Fence only progress publication, not idempotent external deletion.
        const [advanced] = await db
          .update(chatEventSnapshotGcState)
          .set(nextState)
          .where(exactSnapshotGcState(bucket, prefix, state))
          .returning({ bucket: chatEventSnapshotGcState.bucket });
        workSignal.throwIfAborted();
        if (!advanced || page.isTruncated) {
          stats.deferred = true;
        }
      })();
      const attempt = await settleIncludingAbort(pageWork);
      signal.throwIfAborted();
      if (!attempt.ok) {
        stats.deferred = true;
        // A deadline stops owned work; unrelated errors still report failure.
        const deadlineCancellation =
          workSignal.aborted &&
          (attempt.error === workSignal.reason || isAbortError(attempt.error));
        if (!deadlineCancellation) {
          if (!stats.failed) {
            log.error("Failed Chat Event Snapshot garbage collection", {
              type: "chat_event_snapshot_gc_failed",
              prefix,
              error: attempt.error,
            });
          }
          stats.failed = true;
        }
      }
    }
    signal.throwIfAborted();
    return stats;
  },
);

interface SnapshotScanState {
  readonly cursorChatThreadId: string | null;
  readonly cycleUpperBoundLastMessageAt: Date;
}

interface SnapshotCandidatePage {
  readonly candidates: readonly SnapshotCandidate[];
  readonly expectedState: SnapshotScanState;
  readonly scanStartCursorChatThreadId: string | null;
  readonly cycleUpperBoundLastMessageAt: Date;
  readonly wrapped: boolean;
}

function snapshotCandidateAfterCursor(cursorChatThreadId: string | null) {
  return cursorChatThreadId === null
    ? undefined
    : gt(chatThreads.id, cursorChatThreadId);
}

function exactSnapshotScanCursor(cursorChatThreadId: string | null) {
  return cursorChatThreadId === null
    ? isNull(chatEventSnapshotScanState.cursorChatThreadId)
    : eq(chatEventSnapshotScanState.cursorChatThreadId, cursorChatThreadId);
}

function sameSnapshotScanState(
  left: SnapshotScanState,
  right: SnapshotScanState,
): boolean {
  return (
    left.cursorChatThreadId === right.cursorChatThreadId &&
    left.cycleUpperBoundLastMessageAt.getTime() ===
      right.cycleUpperBoundLastMessageAt.getTime()
  );
}

function snapshotRepairCandidateIdsSql(): SQL {
  // These static predicates match the repair partial index. Binding the zero
  // or regex constants would prevent generic plans from proving membership.
  return new QueryBuilder()
    .select({ chatThreadId: chatEventSnapshots.chatThreadId })
    .from(chatEventSnapshots)
    .where(
      and(
        eq(
          chatEventSnapshots.archiveSchemaVersion,
          CURRENT_CHAT_EVENT_SCHEMA_VERSION,
        ),
        sql`(
          ${chatEventSnapshots.lastSeqId} <= 0
          OR ${chatEventSnapshots.terminalSeqId} IS NULL
          OR btrim(${chatEventSnapshots.objectKey}) = ''
          OR NOT (${chatEventSnapshots.objectKey} ~ '-[0-9a-f]{64}[.]ndjson[.]gz$')
          OR ${chatEventSnapshots.objectKey} ~ '^chat-events/[0-9a-f-]{36}/[0-9]+-[0-9a-f]{64}[.]ndjson[.]gz$'
        )`,
      ),
    )
    .getSQL();
}

function snapshotCandidateRowsSql(): SQL {
  return new QueryBuilder()
    .select(snapshotCandidateSelection())
    .from(chatThreads)
    .innerJoin(
      chatEventSearchMessageWatermarks,
      eq(chatEventSearchMessageWatermarks.chatThreadId, chatThreads.id),
    )
    .leftJoin(
      currentSnapshot,
      and(
        eq(currentSnapshot.chatThreadId, chatThreads.id),
        eq(
          currentSnapshot.archiveSchemaVersion,
          CURRENT_CHAT_EVENT_SCHEMA_VERSION,
        ),
      ),
    )
    .leftJoin(
      previousSnapshot,
      and(
        eq(previousSnapshot.chatThreadId, chatThreads.id),
        eq(
          previousSnapshot.archiveSchemaVersion,
          PREVIOUS_CHAT_EVENT_SNAPSHOT_SCHEMA_VERSION,
        ),
      ),
    )
    .getSQL();
}

function globalSnapshotCandidatesSql(
  cursorChatThreadId: string | null,
  cycleUpperBoundLastMessageAt: Date | null,
  limit: number,
): SQL {
  // Partition by source keys, not by eligible candidates. The window is only
  // a read optimization: the durable cursor still follows attempted work.
  const sourceKeys = new QueryBuilder()
    .select({ id: chatThreads.id })
    .from(chatThreads)
    .where(
      and(
        snapshotCandidateAfterCursor(cursorChatThreadId),
        cycleUpperBoundLastMessageAt === null
          ? undefined
          : lte(chatThreads.lastMessageAt, cycleUpperBoundLastMessageAt),
      ),
    )
    .orderBy(asc(chatThreads.id))
    .limit(4 * limit);
  const repairIds = snapshotRepairCandidateIdsSql();
  const candidateRows = snapshotCandidateRowsSql();
  const eligibleSource = sql.join(
    [
      ...(cycleUpperBoundLastMessageAt === null
        ? []
        : [lte(chatThreads.lastMessageAt, cycleUpperBoundLastMessageAt)]),
      sql`${chatEventSearchMessageWatermarks.indexedSeqId} > 0`,
    ],
    sql` AND `,
  );
  const headWhere = and(
    eligibleSource,
    snapshotCandidateAfterCursor(cursorChatThreadId),
    lte(chatThreads.id, sql`(SELECT upper_id FROM bounds)`),
    or(
      isNull(currentSnapshot.id),
      lt(
        currentSnapshot.lastSeqId,
        chatEventSearchMessageWatermarks.indexedSeqId,
      ),
      inArray(currentSnapshot.chatThreadId, sql`(${repairIds})`),
    ),
  );
  const tailJoin = and(
    eq(
      chatEventSnapshots.chatThreadId,
      chatEventSearchMessageWatermarks.chatThreadId,
    ),
    eq(
      chatEventSnapshots.archiveSchemaVersion,
      CURRENT_CHAT_EVENT_SCHEMA_VERSION,
    ),
  );
  const tailCandidateWhere = and(
    sql`${chatEventSearchMessageWatermarks.indexedSeqId} > 0`,
    gt(
      chatEventSearchMessageWatermarks.chatThreadId,
      sql`(SELECT upper_id FROM bounds)`,
    ),
    or(
      isNull(chatEventSnapshots.chatThreadId),
      lt(
        chatEventSnapshots.lastSeqId,
        chatEventSearchMessageWatermarks.indexedSeqId,
      ),
    ),
  );
  const tailWhere = and(
    eligibleSource,
    gt(chatThreads.id, sql`(SELECT upper_id FROM bounds)`),
    sql`${chatThreads.id} = ANY(ARRAY(SELECT chat_thread_id FROM candidate_ids))`,
  );
  // Drizzle's boolean helpers also accept an empty tree. Narrow their SQL
  // result before interpolation; undefined must never enter the envelope.
  if (
    headWhere === undefined ||
    tailJoin === undefined ||
    tailCandidateWhere === undefined ||
    tailWhere === undefined
  ) {
    throw new Error("Snapshot candidate predicates must not be empty");
  }
  return sql`
      WITH bounds AS MATERIALIZED (
        SELECT id AS upper_id FROM (${sourceKeys.getSQL()}) source_keys
        ORDER BY id DESC LIMIT 1
      ), head (
        "chatThreadId", "indexedSeqId", "lastMessageAt", "headId",
        "headLastSeqId", "headLastEventId", "headTerminalSeqId",
        "headTerminalEventId", "headObjectKey", "headArchiveSchemaVersion",
        "previousId", "previousLastSeqId", "previousLastEventId",
        "previousTerminalSeqId", "previousTerminalEventId",
        "previousObjectKey", "previousArchiveSchemaVersion"
      ) AS MATERIALIZED (
        ${candidateRows}
        WHERE ${headWhere}
        ORDER BY ${asc(chatThreads.id)} LIMIT ${limit}
      ), tail (
        "chatThreadId", "indexedSeqId", "lastMessageAt", "headId",
        "headLastSeqId", "headLastEventId", "headTerminalSeqId",
        "headTerminalEventId", "headObjectKey", "headArchiveSchemaVersion",
        "previousId", "previousLastSeqId", "previousLastEventId",
        "previousTerminalSeqId", "previousTerminalEventId",
        "previousObjectKey", "previousArchiveSchemaVersion"
      ) AS MATERIALIZED (
        WITH candidate_ids AS MATERIALIZED (
          SELECT ${chatEventSearchMessageWatermarks.chatThreadId}
          FROM ${chatEventSearchMessageWatermarks}
          LEFT JOIN ${chatEventSnapshots} ON ${tailJoin}
          WHERE ${tailCandidateWhere}
          UNION
          ${repairIds}
          AND ${gt(chatEventSnapshots.chatThreadId, sql`(SELECT upper_id FROM bounds)`)}
        )
        ${candidateRows}
        WHERE ${tailWhere}
        ORDER BY ${asc(chatThreads.id)}
        LIMIT GREATEST(${limit} - (SELECT count(*) FROM head), 0)
      )
      SELECT * FROM head UNION ALL SELECT * FROM tail
      ORDER BY "chatThreadId" ASC LIMIT ${limit}
    `;
}

interface RawSnapshotCandidateRow {
  readonly chatThreadId: string;
  readonly indexedSeqId: number;
  readonly lastMessageAt: Date;
  readonly headId: string | null;
  readonly headLastSeqId: number | null;
  readonly headLastEventId: string | null;
  readonly headTerminalSeqId: number | null;
  readonly headTerminalEventId: string | null;
  readonly headObjectKey: string | null;
  readonly headArchiveSchemaVersion: number | null;
  readonly previousId: string | null;
  readonly previousLastSeqId: number | null;
  readonly previousLastEventId: string | null;
  readonly previousTerminalSeqId: number | null;
  readonly previousTerminalEventId: string | null;
  readonly previousObjectKey: string | null;
  readonly previousArchiveSchemaVersion: number | null;
}

function toSnapshotCandidate(row: RawSnapshotCandidateRow): SnapshotCandidate {
  return {
    chatThreadId: row.chatThreadId,
    indexedSeqId: row.indexedSeqId,
    lastMessageAt: row.lastMessageAt,
    headId: row.headId,
    headLastSeqId: row.headLastSeqId,
    headLastEventId: row.headLastEventId,
    headTerminalSeqId: row.headTerminalSeqId,
    headTerminalEventId: row.headTerminalEventId,
    headObjectKey: row.headObjectKey,
    headArchiveSchemaVersion: row.headArchiveSchemaVersion,
    previous:
      row.previousId === null
        ? null
        : {
            id: row.previousId,
            lastSeqId: row.previousLastSeqId,
            lastEventId: row.previousLastEventId,
            terminalSeqId: row.previousTerminalSeqId,
            terminalEventId: row.previousTerminalEventId,
            objectKey: row.previousObjectKey,
            schemaVersion: row.previousArchiveSchemaVersion,
          },
  };
}

const loadSnapshotCandidates$ = command(
  async (
    { get },
    chatThreadIds: readonly string[] | null,
    cursorChatThreadId: string | null,
    cycleUpperBoundLastMessageAt: Date | null,
    limit: number,
  ): Promise<readonly SnapshotCandidate[]> => {
    if (chatThreadIds === null) {
      const db = get(rawSqlReadDb$);
      const query = globalSnapshotCandidatesSql(
        cursorChatThreadId,
        cycleUpperBoundLastMessageAt,
        limit,
      );
      // Materialized CTEs and a remaining-row LIMIT require a SQL envelope;
      // decode its complete projection rather than asserting execute<Row>.
      const rowSchema = zObject({
        chatThreadId: uuid(),
        indexedSeqId: pgInt8ToSafeIntegerSchema,
        lastMessageAt: pgTimestampWithoutTimezoneToDateSchema,
        headId: uuid().nullable(),
        headLastSeqId: pgInt8ToSafeIntegerSchema.nullable(),
        headLastEventId: uuid().nullable(),
        headTerminalSeqId: pgInt8ToSafeIntegerSchema.nullable(),
        headTerminalEventId: uuid().nullable(),
        headObjectKey: string().nullable(),
        headArchiveSchemaVersion: int().nullable(),
        previousId: uuid().nullable(),
        previousLastSeqId: pgInt8ToSafeIntegerSchema.nullable(),
        previousLastEventId: uuid().nullable(),
        previousTerminalSeqId: pgInt8ToSafeIntegerSchema.nullable(),
        previousTerminalEventId: uuid().nullable(),
        previousObjectKey: string().nullable(),
        previousArchiveSchemaVersion: int().nullable(),
      });
      return parseRawRows(rowSchema, await db.execute(query)).map(
        toSnapshotCandidate,
      );
    }

    const db = get(db$);
    const rows = await db
      .select(snapshotCandidateSelection())
      .from(chatThreads)
      .innerJoin(
        chatEventSearchMessageWatermarks,
        eq(chatEventSearchMessageWatermarks.chatThreadId, chatThreads.id),
      )
      .leftJoin(
        currentSnapshot,
        and(
          eq(currentSnapshot.chatThreadId, chatThreads.id),
          eq(
            currentSnapshot.archiveSchemaVersion,
            CURRENT_CHAT_EVENT_SCHEMA_VERSION,
          ),
        ),
      )
      .leftJoin(
        previousSnapshot,
        and(
          eq(previousSnapshot.chatThreadId, chatThreads.id),
          eq(
            previousSnapshot.archiveSchemaVersion,
            PREVIOUS_CHAT_EVENT_SNAPSHOT_SCHEMA_VERSION,
          ),
        ),
      )
      .where(
        and(
          inArray(chatThreads.id, chatThreadIds),
          snapshotCandidateAfterCursor(cursorChatThreadId),
          cycleUpperBoundLastMessageAt === null
            ? undefined
            : lte(chatThreads.lastMessageAt, cycleUpperBoundLastMessageAt),
          gt(chatEventSearchMessageWatermarks.indexedSeqId, 0),
          or(
            isNull(currentSnapshot.id),
            lt(
              currentSnapshot.lastSeqId,
              chatEventSearchMessageWatermarks.indexedSeqId,
            ),
            lte(currentSnapshot.lastSeqId, 0),
            isNull(currentSnapshot.terminalSeqId),
            sql`btrim(${currentSnapshot.objectKey}) = ''`,
            sql`NOT (${currentSnapshot.objectKey}
            ~ '-[0-9a-f]{64}[.]ndjson[.]gz$')`,
            sql`${currentSnapshot.objectKey}
            ~ ${LEGACY_ARCHIVE_OBJECT_KEY_PATTERN}`,
          ),
        ),
      )
      .orderBy(asc(chatThreads.lastMessageAt), asc(chatThreads.id))
      .limit(limit);

    return rows.map(toSnapshotCandidate);
  },
);

const loadGlobalSnapshotCandidatePage$ = command(
  async ({ get, set }): Promise<SnapshotCandidatePage> => {
    const db = get(db$);
    const state = await (async (): Promise<SnapshotScanState> => {
      const [state] = await db
        .select({
          cursorChatThreadId: chatEventSnapshotScanState.cursorChatThreadId,
          cycleUpperBoundLastMessageAt:
            chatEventSnapshotScanState.cycleUpperBoundLastMessageAt,
        })
        .from(chatEventSnapshotScanState)
        .where(eq(chatEventSnapshotScanState.scope, GLOBAL_SNAPSHOT_SCAN_SCOPE))
        .limit(1);
      if (state === undefined) {
        throw new Error("Global Chat Event Snapshot scan state is missing");
      }
      return state;
    })();
    const limit = chatEventSnapshotThreadBatchSize();
    const candidates = await set(
      loadSnapshotCandidates$,
      null,
      state.cursorChatThreadId,
      state.cycleUpperBoundLastMessageAt,
      limit,
    );
    if (candidates.length > 0) {
      return {
        candidates,
        expectedState: state,
        scanStartCursorChatThreadId: state.cursorChatThreadId,
        cycleUpperBoundLastMessageAt: state.cycleUpperBoundLastMessageAt,
        wrapped: false,
      };
    }
    const cycleUpperBoundLastMessageAt = nowDate();
    return {
      candidates: await set(
        loadSnapshotCandidates$,
        null,
        null,
        cycleUpperBoundLastMessageAt,
        limit,
      ),
      expectedState: state,
      scanStartCursorChatThreadId: null,
      cycleUpperBoundLastMessageAt,
      wrapped: true,
    };
  },
);

type SnapshotCandidateOutcome =
  | { readonly kind: "completed"; readonly archived: ArchivedThread }
  | { readonly kind: "failed" }
  | { readonly kind: "timed_out" };

interface SnapshotCandidateBatch {
  readonly outcomes: readonly SnapshotCandidateOutcome[];
  readonly attemptedCandidates: number;
  readonly deferredCandidates: number;
}

interface SnapshotCandidateOutcomeStats {
  readonly snapshots: number;
  readonly archivedEvents: number;
  readonly unreadableParents: number;
  readonly skippedUnreadableHeads: number;
  readonly skippedUndecodableHeads: number;
  readonly skippedIncompleteHeads: number;
  readonly skippedFailedHeads: number;
  readonly skippedTimedOutHeads: number;
  readonly duplicateEventIdConflictThreads: number;
  readonly duplicateEventIdConflicts: number;
  readonly duplicateEventIdsRemapped: number;
  readonly duplicateEventReferencesRemapped: number;
}

async function processSnapshotCandidate(
  candidate: SnapshotCandidate,
  archive: (
    candidate: SnapshotCandidate,
    recorder: SnapshotArchiveStageRecorder,
    signal: AbortSignal,
  ) => Promise<ArchivedThread>,
  signal: AbortSignal,
): Promise<SnapshotCandidateOutcome> {
  const timeoutSignal = AbortSignal.timeout(SNAPSHOT_THREAD_TIMEOUT_MS);
  const candidateSignal = AbortSignal.any([signal, timeoutSignal]);
  const recorder: SnapshotArchiveStageRecorder = { stage: "resolve_prefix" };
  const startedAt = now();
  const archived = await settleIncludingAbort(
    awaitWithSignal(
      archive(candidate, recorder, candidateSignal),
      candidateSignal,
    ),
  );
  signal.throwIfAborted();
  if (archived.ok) {
    return { kind: "completed", archived: archived.value };
  }
  if (timeoutSignal.aborted) {
    // The per-head deadline is designed backpressure, not a failure: the
    // candidate stays eligible for the next cycle and retention keeps its Raw
    // Events until a Snapshot covers them. `awaitWithSignal` settles this race
    // with the deadline's own reason, so no unrelated failure is absorbed
    // here. `skippedTimedOutHeads` on the terminal event remains the alerting
    // signal.
    log.info("Timed out Chat Event Snapshot candidate", {
      type: "chat_event_snapshot_candidate_timed_out",
      expected: true,
      chatThreadId: candidate.chatThreadId,
      stage: recorder.stage,
      durationMs: now() - startedAt,
      timeoutMs: SNAPSHOT_THREAD_TIMEOUT_MS,
    });
    return { kind: "timed_out" };
  }
  log.error("Failed Chat Event Snapshot candidate", {
    type: "chat_event_snapshot_candidate_failed",
    chatThreadId: candidate.chatThreadId,
    stage: recorder.stage,
    error: archived.error,
  });
  return { kind: "failed" };
}

async function processSnapshotCandidates(
  candidates: readonly SnapshotCandidate[],
  archive: (
    candidate: SnapshotCandidate,
    recorder: SnapshotArchiveStageRecorder,
    signal: AbortSignal,
  ) => Promise<ArchivedThread>,
  signal: AbortSignal,
): Promise<SnapshotCandidateBatch> {
  const startDeadline = now() + SNAPSHOT_THREAD_START_BUDGET_MS;
  const outcomes: (SnapshotCandidateOutcome | undefined)[] = Array.from({
    length: candidates.length,
  });
  let nextIndex = 0;

  async function worker(): Promise<void> {
    for (;;) {
      signal.throwIfAborted();
      if (now() >= startDeadline) {
        return;
      }
      const index = nextIndex;
      const candidate = candidates[index];
      if (candidate === undefined) {
        return;
      }
      nextIndex += 1;
      outcomes[index] = await processSnapshotCandidate(
        candidate,
        archive,
        signal,
      );
    }
  }

  const workerCount = Math.min(SNAPSHOT_THREAD_CONCURRENCY, candidates.length);
  await Promise.all(
    Array.from({ length: workerCount }, async () => {
      await worker();
    }),
  );
  signal.throwIfAborted();

  const attemptedCandidates = nextIndex;
  return {
    outcomes: outcomes.slice(0, attemptedCandidates).map((outcome) => {
      if (outcome === undefined) {
        throw new Error("Missing Chat Event Snapshot candidate outcome");
      }
      return outcome;
    }),
    attemptedCandidates,
    deferredCandidates: candidates.length - attemptedCandidates,
  };
}

function summarizeSnapshotCandidateOutcomes(
  outcomes: readonly SnapshotCandidateOutcome[],
): SnapshotCandidateOutcomeStats {
  const stats = {
    snapshots: 0,
    archivedEvents: 0,
    unreadableParents: 0,
    skippedUnreadableHeads: 0,
    skippedUndecodableHeads: 0,
    skippedIncompleteHeads: 0,
    skippedFailedHeads: 0,
    skippedTimedOutHeads: 0,
    duplicateEventIdConflictThreads: 0,
    duplicateEventIdConflicts: 0,
    duplicateEventIdsRemapped: 0,
    duplicateEventReferencesRemapped: 0,
  };
  for (const outcome of outcomes) {
    if (outcome.kind === "failed") {
      stats.skippedFailedHeads += 1;
      continue;
    }
    if (outcome.kind === "timed_out") {
      stats.skippedTimedOutHeads += 1;
      continue;
    }
    const archived = outcome.archived;
    if (archived.skippedHead === "unreadable") {
      stats.skippedUnreadableHeads += 1;
      stats.unreadableParents += 1;
    } else if (archived.skippedHead === "undecodable") {
      stats.skippedUndecodableHeads += 1;
      stats.unreadableParents += 1;
    } else if (archived.skippedHead === "incomplete") {
      stats.skippedIncompleteHeads += 1;
    }
    if (archived.archivedEvents !== null) {
      stats.snapshots += 1;
      stats.archivedEvents += archived.archivedEvents;
    }
    if (archived.normalization.conflictingEventIds > 0) {
      stats.duplicateEventIdConflictThreads += 1;
    }
    stats.duplicateEventIdConflicts +=
      archived.normalization.conflictingEventIds;
    stats.duplicateEventIdsRemapped += archived.normalization.remappedEventIds;
    stats.duplicateEventReferencesRemapped +=
      archived.normalization.remappedEventReferences;
  }
  return stats;
}

/**
 * Age of the least recently updated selected candidate. Sustained growth is
 * the actionable archive-lag signal; one bounded per-head timeout is not.
 */
function oldestCandidateAgeMs(
  candidates: readonly SnapshotCandidate[],
): number {
  let oldest: number | null = null;
  for (const candidate of candidates) {
    const lastMessageAt = candidate.lastMessageAt.getTime();
    if (oldest === null || lastMessageAt < oldest) {
      oldest = lastMessageAt;
    }
  }
  if (oldest === null) {
    return 0;
  }
  return Math.max(0, Math.round(nowDate().getTime() - oldest));
}

const finalizeGlobalSnapshotScanState$ = command(
  async (
    { set },
    candidatePage: SnapshotCandidatePage,
    attemptedCandidates: number,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const lastAttempted = candidatePage.candidates[attemptedCandidates - 1];
    const nextCursorChatThreadId =
      lastAttempted === undefined
        ? candidatePage.candidates.length === 0
          ? null
          : candidatePage.scanStartCursorChatThreadId
        : lastAttempted.chatThreadId;
    const expected = candidatePage.expectedState;
    const next = {
      cursorChatThreadId: nextCursorChatThreadId,
      cycleUpperBoundLastMessageAt: candidatePage.cycleUpperBoundLastMessageAt,
    };
    const advanced = await (async (): Promise<boolean> => {
      if (sameSnapshotScanState(expected, next)) {
        return false;
      }
      const db = set(writeDb$);
      const [updated] = await db
        .update(chatEventSnapshotScanState)
        .set({
          cursorChatThreadId: next.cursorChatThreadId,
          cycleUpperBoundLastMessageAt: next.cycleUpperBoundLastMessageAt,
        })
        .where(
          and(
            eq(chatEventSnapshotScanState.scope, GLOBAL_SNAPSHOT_SCAN_SCOPE),
            exactSnapshotScanCursor(expected.cursorChatThreadId),
            eq(
              chatEventSnapshotScanState.cycleUpperBoundLastMessageAt,
              expected.cycleUpperBoundLastMessageAt,
            ),
          ),
        )
        .returning({ scope: chatEventSnapshotScanState.scope });
      return updated !== undefined;
    })();
    signal.throwIfAborted();
    return advanced;
  },
);

/**
 * Archives Chat Events into immutable, content-addressed R2 Snapshots. The
 * first Snapshot may bootstrap from the currently available Raw Event prefix,
 * whose sequence positions may start above 1 and contain gaps. Every later
 * refresh must reuse a stored Snapshot prefix and append only the Raw Event
 * tail after its paired cursor. Missing objects and incomplete pointers fail
 * closed because older Raw Events may be reclaimed. Publication uses an exact
 * pointer CAS, so a lost race can only leave a collectable orphan object.
 */
export const snapshotChatEvents$ = command(
  async ({ set }, signal: AbortSignal): Promise<ChatEventSnapshotStats> => {
    // Preserve primary receiver initialization before environment preflight.
    set(writeDb$);
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const globalCandidatePage = await set(loadGlobalSnapshotCandidatePage$);
    signal.throwIfAborted();
    const candidates = globalCandidatePage.candidates;

    const candidateAgeMs = oldestCandidateAgeMs(candidates);
    const processed = await processSnapshotCandidates(
      candidates,
      async (candidate, recorder, candidateSignal) => {
        return await set(
          archiveThread$,
          { bucket, candidate, recorder },
          candidateSignal,
        );
      },
      signal,
    );
    signal.throwIfAborted();

    const outcomeStats = summarizeSnapshotCandidateOutcomes(processed.outcomes);
    // Completed archive progress must not depend on independent GC maintenance.
    const scanCursorAdvanced = await set(
      finalizeGlobalSnapshotScanState$,
      globalCandidatePage,
      processed.attemptedCandidates,
      signal,
    );
    signal.throwIfAborted();
    const r2Gc = await set(collectR2SnapshotGarbage$, bucket, signal);
    signal.throwIfAborted();
    return {
      ...outcomeStats,
      selectedCandidates: candidates.length,
      processedCandidates: processed.attemptedCandidates,
      deferredCandidates: processed.deferredCandidates,
      oldestCandidateAgeMs: candidateAgeMs,
      scanCursorAdvanced,
      scanWrapped: globalCandidatePage.wrapped,
      r2ObjectsScanned: r2Gc.scanned,
      r2ObjectsMeasured: r2Gc.measured,
      r2ObjectsDeleted: r2Gc.deleted,
      r2BytesMeasured: r2Gc.bytesMeasured,
      r2BytesDeleted: r2Gc.bytesDeleted,
      r2GcShardsScanned: r2Gc.shardsScanned,
      r2GcSubpartitionedShards: r2Gc.subpartitionedShards,
      r2GcPagesScanned: r2Gc.pagesScanned,
      r2GcDeferred: r2Gc.deferred,
      r2GcFailed: r2Gc.failed,
    };
  },
);
