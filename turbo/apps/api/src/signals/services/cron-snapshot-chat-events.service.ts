import {
  rawChatEventRowFromDbRow,
  ARCHIVE_ROW_CONTRACT_REVISION,
  LEGACY_ARCHIVE_OBJECT_KEY_PATTERN,
  isCurrentChatEventSnapshotObjectKey,
  isLegacyChatEventSnapshotObjectKey,
  snapshotArchivePageReadPlan,
  snapshotCandidateHead as currentSnapshot,
  snapshotCandidateSelection,
} from "./chat-event-row-read.service";
import { createHash, randomUUID } from "node:crypto";
import { promisify } from "node:util";
import { gunzip, gzip } from "node:zlib";

import { CURRENT_CHAT_EVENT_SCHEMA_VERSION } from "@okouai/api-contracts/contracts/chat-event-schema-version";
import type { SnapshotDownloadFailureClass } from "@okouai/api-contracts/contracts/cron";
import { command, computed, type Computed } from "ccstate";
import {
  and,
  asc,
  eq,
  exists,
  gt,
  inArray,
  isNotNull,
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

const log = logger("api:cron:snapshot-chat-events");

interface ChatEventSnapshotStats extends SnapshotCandidateOutcomeStats {
  readonly selectedCandidates: number;
  readonly processedCandidates: number;
  readonly deferredCandidates: number;
  readonly oldestCandidateAgeMs: number;
  readonly scanCursorAdvanced: boolean;
  readonly scanWrapped: boolean;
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
const SNAPSHOT_THREAD_CONCURRENCY = 1;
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

function encodeArchiveLine(row: ArchiveEventRow): Buffer {
  return Buffer.from(`${JSON.stringify(rawChatEventRowFromDbRow(row))}\n`);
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
  readonly lastEventId: string | null;
  readonly lastSeqId: number | null;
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
    let lastEventId: string | null = null;
    let lastSeqId: number | null = null;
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
        lines.push(encodeArchiveLine(row));
      }
      count += rows.length;
      const lastRow = rows.at(-1);
      if (lastRow !== undefined) {
        cursor = lastRow.seqId;
        lastEventId = lastRow.id;
        lastSeqId = lastRow.seqId;
      }
      if (rows.length < EVENT_PAGE_SIZE) {
        return { lines, count, lastEventId, lastSeqId };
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

type SnapshotDecodeFailureClass =
  "checksum" | "gzip" | "raw_row" | "projection" | "prefix" | "terminal";

type SnapshotLocalResourceErrorCode = "EBUSY" | "EMFILE";

interface SnapshotDownloadFailure {
  readonly failureClass: SnapshotDownloadFailureClass;
  readonly failureCode?:
    SnapshotLocalResourceErrorCode | keyof typeof R2_GET_FAILURE_CLASSES;
  readonly downloadBackend?: S3DownloadFailureDiagnostics["backend"];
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

function candidateHeadResolution(
  candidate: SnapshotCandidate,
): SnapshotSourceResolution {
  if (candidate.headId === null) {
    return { kind: "initial" };
  }
  const {
    headId: id,
    headLastSeqId: lastSeqId,
    headLastEventId: lastEventId,
    headTerminalSeqId: terminalSeqId,
    headTerminalEventId: terminalEventId,
    headObjectKey: objectKey,
    headArchiveSchemaVersion: schemaVersion,
  } = candidate;
  if (
    lastSeqId === null ||
    lastSeqId <= 0 ||
    lastEventId === null ||
    objectKey === null ||
    objectKey.trim().length === 0 ||
    schemaVersion === null ||
    !(
      (terminalSeqId === 0 && terminalEventId === null) ||
      (terminalSeqId !== null &&
        terminalSeqId > 0 &&
        terminalSeqId <= lastSeqId &&
        terminalEventId !== null)
    )
  ) {
    return { kind: "skipped", reason: "incomplete" };
  }
  return {
    kind: "reusable",
    source: {
      id,
      lastSeqId,
      lastEventId,
      terminalSeqId,
      terminalEventId,
      objectKey,
      schemaVersion,
    },
  };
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
  const decodedRows = await decodeSnapshotStage("raw_row", () => {
    return decodeChatEventSnapshotBody(decompressed);
  });
  await decodeSnapshotStage("projection", () => {
    validateChatEventSnapshotRows(decodedRows);
  });
  await decodeSnapshotStage("prefix", () => {
    for (const [index, row] of decodedRows.entries()) {
      if (
        row.chatThreadId !== args.chatThreadId ||
        row.seqId > args.source.lastSeqId ||
        (index > 0 && row.seqId <= (decodedRows[index - 1]?.seqId ?? 0))
      ) {
        throw new Error("Chat Event Snapshot body violates prefix ordering");
      }
    }
  });
  const terminal = decodedRows.at(-1);
  const terminalSeqId = terminal?.seqId ?? 0;
  const terminalEventId = terminal?.id ?? null;
  await decodeSnapshotStage("terminal", () => {
    if (
      args.source.terminalSeqId !== terminalSeqId ||
      args.source.terminalEventId !== terminalEventId
    ) {
      throw new Error(
        "Chat Event Snapshot body does not match its terminal cursor",
      );
    }
  });
  return {
    // Preserve stored bytes; terminal presentation belongs to the read projection.
    body: decompressed,
    terminalSeqId,
    terminalEventId,
  };
}

// Workers return null for a missing key. Other R2 failures can be plain
// Errors ending in a v4 code (https://developers.cloudflare.com/r2/api/error-codes/).
const R2_GET_FAILURE_CLASSES = {
  "10001": "upstream",
  "10002": "access_denied",
  "10003": "access_denied",
  "10006": "bucket_not_found",
  "10020": "invalid_key",
  "10042": "access_denied",
  "10043": "upstream",
  "10054": "transport",
  "10058": "throttled",
} as const satisfies Record<string, SnapshotDownloadFailureClass>;

function isR2GetFailureCode(
  code: string,
): code is keyof typeof R2_GET_FAILURE_CLASSES {
  return Object.hasOwn(R2_GET_FAILURE_CLASSES, code);
}

function nativeR2GetFailure(
  error: unknown,
): SnapshotDownloadFailure | undefined {
  if (!(error instanceof Error) || typeof error.message !== "string") {
    return undefined;
  }
  if (
    error.message === "Network connection lost." ||
    error.message === "Network connection lost"
  ) {
    return { failureClass: "transport" };
  }
  if (!error.message.startsWith("get: ")) {
    return undefined;
  }
  const code = / \((\d{5})\)$/u.exec(error.message.slice(-8))?.[1];
  if (code !== undefined && isR2GetFailureCode(code)) {
    return { failureClass: R2_GET_FAILURE_CLASSES[code], failureCode: code };
  }
  return undefined;
}

const DOWNLOAD_ERROR_NAME_CLASSES: Readonly<
  Partial<Record<string, SnapshotDownloadFailureClass>>
> = Object.freeze({
  NoSuchKey: "not_found",
  NotFound: "not_found",
  AccessDenied: "access_denied",
  InvalidAccessKeyId: "access_denied",
  SignatureDoesNotMatch: "access_denied",
  ExpiredToken: "access_denied",
  InvalidToken: "access_denied",
  SlowDown: "throttled",
  Throttling: "throttled",
  ThrottlingException: "throttled",
  TimeoutError: "timeout",
  RequestTimeout: "timeout",
  RequestTimeoutException: "timeout",
});

const DOWNLOAD_ERROR_CODE_CLASSES: Readonly<
  Partial<Record<string, SnapshotDownloadFailureClass>>
> = Object.freeze({
  ETIMEDOUT: "timeout",
  ECONNRESET: "transport",
  ECONNREFUSED: "transport",
  ENOTFOUND: "transport",
  EAI_AGAIN: "transport",
  EPIPE: "transport",
  UND_ERR_SOCKET: "transport",
});

function errorStringProperty(
  error: unknown,
  key: "name" | "code",
): string | undefined {
  if (typeof error !== "object" || error === null) {
    return undefined;
  }
  const value =
    key === "name"
      ? "name" in error
        ? error.name
        : undefined
      : "code" in error
        ? error.code
        : undefined;
  return typeof value === "string" ? value : undefined;
}

function providerStatusFailureClass(
  providerStatus: number | undefined,
): SnapshotDownloadFailureClass | undefined {
  if (providerStatus === 404) {
    return "not_found";
  }
  if (providerStatus === 401 || providerStatus === 403) {
    return "access_denied";
  }
  if (providerStatus === 429) {
    return "throttled";
  }
  if (providerStatus !== undefined && providerStatus >= 500) {
    return "upstream";
  }
  return undefined;
}

function snapshotDownloadFailureClass(
  error: unknown,
  stage: S3DownloadFailureDiagnostics["stage"] | undefined,
  providerStatus: number | undefined,
): SnapshotDownloadFailureClass {
  const statusClass = providerStatusFailureClass(providerStatus);
  const name = errorStringProperty(error, "name");
  const code = errorStringProperty(error, "code");
  if (
    name === "NoSuchBucket" &&
    (providerStatus === 404 || providerStatus === undefined)
  ) {
    return "bucket_not_found";
  }
  const nameClass =
    name !== undefined && Object.hasOwn(DOWNLOAD_ERROR_NAME_CLASSES, name)
      ? DOWNLOAD_ERROR_NAME_CLASSES[name]
      : undefined;
  // Preserve historical precedence: HTTP status/name checks for 404/401/403/429
  // precede 5xx upstream, which precedes timeout/transport error names and codes.
  if (
    statusClass === "not_found" ||
    statusClass === "access_denied" ||
    statusClass === "throttled"
  ) {
    return statusClass;
  }
  if (
    nameClass === "not_found" ||
    nameClass === "access_denied" ||
    nameClass === "throttled"
  ) {
    return nameClass;
  }
  if (statusClass !== undefined) {
    return statusClass;
  }
  if (nameClass !== undefined) {
    return nameClass;
  }
  const codeClass =
    code !== undefined && Object.hasOwn(DOWNLOAD_ERROR_CODE_CLASSES, code)
      ? DOWNLOAD_ERROR_CODE_CLASSES[code]
      : undefined;
  return codeClass ?? (stage === "read_body" ? "body" : "unknown");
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

function boundedProviderInteger(
  value: number | undefined,
  min: number,
  max: number,
): number | undefined {
  return value !== undefined &&
    Number.isInteger(value) &&
    value >= min &&
    value <= max
    ? value
    : undefined;
}

function snapshotDownloadFailure(
  error: unknown,
  diagnostics: S3DownloadFailureDiagnostics | undefined,
): SnapshotDownloadFailure {
  const source =
    diagnostics === undefined
      ? {}
      : {
          downloadBackend: diagnostics.backend,
          downloadStage: diagnostics.stage,
        };
  if (
    diagnostics?.backend === "native_r2" &&
    diagnostics.stage === "get_object"
  ) {
    const nativeFailure = nativeR2GetFailure(error);
    if (nativeFailure) {
      return { ...source, ...nativeFailure };
    }
  }
  const providerStatus = boundedProviderInteger(
    diagnostics?.providerStatus,
    100,
    599,
  );
  // Bound diagnostic cardinality without inventing an exact count for outliers.
  const providerAttempts = boundedProviderInteger(
    diagnostics?.providerAttempts,
    1,
    100,
  );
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
    ...source,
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
  if (source !== null) {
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
      .where(exactSnapshotPointer(source));
    return (updated.rowCount ?? 0) > 0;
  }

  const inserted = await db.insert(chatEventSnapshots).values({
    chatThreadId: candidate.chatThreadId,
    lastSeqId,
    lastEventId,
    terminalSeqId,
    terminalEventId,
    archiveSchemaVersion: CURRENT_CHAT_EVENT_SCHEMA_VERSION,
    objectKey,
  });
  return Boolean(inserted.rowCount);
});

interface ArchivedThread {
  readonly archivedEvents: number | null;
  readonly skippedHead: SnapshotSkippedResolution | null;
  readonly normalization: DuplicateEventIdNormalizationStats;
}

function emptyArchivedThread(
  normalization: DuplicateEventIdNormalizationStats = NO_DUPLICATE_EVENT_ID_NORMALIZATION,
): ArchivedThread {
  return { archivedEvents: null, skippedHead: null, normalization };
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
    skippedHead: resolution,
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
    const sourceResolution = candidateHeadResolution(args.candidate);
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

function prepareSnapshotArchive(
  candidate: SnapshotCandidate,
  prefix: Buffer | null,
  prefixTerminalSeqId: number,
  archive: CanonicalEventArchive,
): {
  readonly body: Buffer;
  readonly terminalSeqId: number;
  readonly terminalEventId: string | null;
  readonly normalization: DuplicateEventIdNormalizationStats;
} {
  const expectedTerminalSeqId = archive.lastSeqId ?? prefixTerminalSeqId;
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
  if (prepared.normalization.conflictingEventIds > 0) {
    log.warn("Normalized duplicate chat event IDs in snapshot", {
      type: "chat_event_snapshot_duplicate_ids_normalized",
      chatThreadId: candidate.chatThreadId,
      conflictingEventIdCount: prepared.normalization.conflictingEventIds,
      remappedEventIdCount: prepared.normalization.remappedEventIds,
      remappedReferenceCount: prepared.normalization.remappedEventReferences,
    });
  }
  const preparedRows = decodeChatEventSnapshotBody(prepared.body);
  validateChatEventSnapshotRows(preparedRows);
  const preparedTerminal = preparedRows.at(-1);
  const terminalSeqId = preparedTerminal?.seqId ?? 0;
  if (terminalSeqId !== expectedTerminalSeqId) {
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
    return emptyArchivedThread(normalization);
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
  const { source, prefix, terminalSeqId } = resolved;
  const targetSeqId = Math.max(candidate.indexedSeqId, source?.lastSeqId ?? 0);
  recorder.stage = "read_events";
  const archive = await set(
    readCanonicalEvents$,
    { ...candidate, indexedSeqId: targetSeqId },
    source?.lastSeqId ?? 0,
  );
  signal.throwIfAborted();
  if (
    archive.count === 0 &&
    source?.schemaVersion === CURRENT_CHAT_EVENT_SCHEMA_VERSION &&
    isCurrentChatEventSnapshotObjectKey(source.objectKey)
  ) {
    return emptyArchivedThread();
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
      return emptyArchivedThread();
    }
    throw new Error(
      `chat event snapshot rebuild for ${candidate.chatThreadId} contained no events through indexed seq ${candidate.indexedSeqId.toString()}`,
    );
  }
  const lastEventId = archive.lastEventId ?? source?.lastEventId;
  if (lastEventId === undefined) {
    throw new Error("Chat Event Snapshot has no terminal event ID");
  }
  const prepared = prepareSnapshotArchive(
    candidate,
    prefix,
    terminalSeqId,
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
  async ({ set }, chatThreadId: string, signal: AbortSignal): Promise<void> => {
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
      return;
    }
    await set(
      archiveThread$,
      {
        bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
        candidate,
        recorder: { stage: "resolve_prefix" },
      },
      signal,
    );
    signal.throwIfAborted();
  },
);

type R2GcStats = Pick<
  ChatEventSnapshotStats,
  | "r2ObjectsScanned"
  | "r2ObjectsMeasured"
  | "r2ObjectsDeleted"
  | "r2BytesMeasured"
  | "r2BytesDeleted"
  | "r2GcShardsScanned"
  | "r2GcSubpartitionedShards"
  | "r2GcPagesScanned"
  | "r2GcDeferred"
  | "r2GcFailed"
>;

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
      .where(inArray(chatEventSnapshots.objectKey, keys))
      .union(
        db
          .select({ objectKey: userExportEntries.sourceKey })
          .from(userExportEntries)
          .where(inArray(userExportEntries.sourceKey, keys)),
      );
    signal.throwIfAborted();
    const protectedKeys = new Set(
      references.map((reference) => {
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
      r2ObjectsScanned: 0,
      r2ObjectsMeasured: 0,
      r2ObjectsDeleted: 0,
      r2BytesMeasured: 0,
      r2BytesDeleted: 0,
      r2GcShardsScanned: 0,
      r2GcSubpartitionedShards: 0,
      r2GcPagesScanned: 0,
      r2GcDeferred: false,
      r2GcFailed: false,
    };
    let deleteAttempts = 0;
    const workSignal = AbortSignal.any([
      signal,
      AbortSignal.timeout(R2_GC_WORK_BUDGET_MS),
    ]);
    // One page per selected shard keeps both listing and memory bounded. A
    // truncated shard resumes at its own cursor when the rotation visits it next.
    for (const prefix of chatEventSnapshotGcPrefixes(now)) {
      signal.throwIfAborted();
      const remainingDeleteQuota = SNAPSHOT_GC_DELETE_QUOTA - deleteAttempts;
      if (remainingDeleteQuota <= 0 || workSignal.aborted) {
        stats.r2GcDeferred = true;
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
        stats.r2GcShardsScanned++;
        stats.r2GcPagesScanned++;
        stats.r2ObjectsScanned += page.objects.length;
        const garbage = await set(
          findR2SnapshotGarbage$,
          page.objects,
          olderThan,
          workSignal,
        );
        workSignal.throwIfAborted();
        stats.r2ObjectsMeasured += garbage.keys.length;
        stats.r2BytesMeasured += garbage.bytes;
        if (garbage.keys.length > 0) {
          // Failed and uncertain provider attempts consume the allowance too.
          deleteAttempts += garbage.keys.length;
          // A failed page leaves only this shard's position replayable.
          await get(deleteS3Objects(bucket, garbage.keys, workSignal));
          workSignal.throwIfAborted();
          stats.r2ObjectsDeleted += garbage.keys.length;
          stats.r2BytesDeleted += garbage.bytes;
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
        const advanced = await db
          .update(chatEventSnapshotGcState)
          .set(nextState)
          .where(exactSnapshotGcState(bucket, prefix, state));
        workSignal.throwIfAborted();
        if (!advanced.rowCount || page.isTruncated) {
          stats.r2GcDeferred = true;
        }
      })();
      const attempt = await settleIncludingAbort(pageWork);
      signal.throwIfAborted();
      if (!attempt.ok) {
        stats.r2GcDeferred = true;
        // A deadline stops owned work; unrelated errors still report failure.
        const deadlineCancellation =
          workSignal.aborted &&
          (attempt.error === workSignal.reason || isAbortError(attempt.error));
        if (!deadlineCancellation) {
          if (!stats.r2GcFailed) {
            log.error("Failed Chat Event Snapshot garbage collection", {
              type: "chat_event_snapshot_gc_failed",
              prefix,
              error: attempt.error,
            });
          }
          stats.r2GcFailed = true;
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

// A deduplicated append can reserve a sequence without inserting a row.
// Search advances across those gaps. Only bootstrap from a physical event in
// the indexed range; existing heads still require prefix validation and repair.
function hasSnapshotSource() {
  return or(
    isNotNull(currentSnapshot.id),
    exists(
      new QueryBuilder()
        .select({ seqId: chatEvents.seqId })
        .from(chatEvents)
        .where(
          and(
            eq(chatEvents.chatThreadId, chatThreads.id),
            gt(chatEvents.seqId, 0),
            lte(
              chatEvents.seqId,
              chatEventSearchMessageWatermarks.indexedSeqId,
            ),
          ),
        ),
    ),
  );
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
  const eligibleSource = and(
    cycleUpperBoundLastMessageAt === null
      ? undefined
      : lte(chatThreads.lastMessageAt, cycleUpperBoundLastMessageAt),
    sql`${chatEventSearchMessageWatermarks.indexedSeqId} > 0`,
    hasSnapshotSource(),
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
        "headTerminalEventId", "headObjectKey", "headArchiveSchemaVersion"
      ) AS MATERIALIZED (
        ${candidateRows}
        WHERE ${headWhere}
        ORDER BY ${asc(chatThreads.id)} LIMIT ${limit}
      ), tail (
        "chatThreadId", "indexedSeqId", "lastMessageAt", "headId",
        "headLastSeqId", "headLastEventId", "headTerminalSeqId",
        "headTerminalEventId", "headObjectKey", "headArchiveSchemaVersion"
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
      });
      return parseRawRows(rowSchema, await db.execute(query));
    }

    return await get(db$)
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
      .where(
        and(
          inArray(chatThreads.id, chatThreadIds),
          snapshotCandidateAfterCursor(cursorChatThreadId),
          cycleUpperBoundLastMessageAt === null
            ? undefined
            : lte(chatThreads.lastMessageAt, cycleUpperBoundLastMessageAt),
          gt(chatEventSearchMessageWatermarks.indexedSeqId, 0),
          hasSnapshotSource(),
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
  },
);

const loadGlobalSnapshotCandidatePage$ = command(
  async ({ get, set }): Promise<SnapshotCandidatePage> => {
    const [state] = await get(db$)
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
  readonly downloadFailureCounts: Partial<
    Record<SnapshotDownloadFailureClass, number>
  >;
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
  const downloadFailureCounts: Partial<
    Record<SnapshotDownloadFailureClass, number>
  > = {};
  const stats = {
    snapshots: 0,
    archivedEvents: 0,
    unreadableParents: 0,
    skippedUnreadableHeads: 0,
    downloadFailureCounts,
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
    if (archived.skippedHead?.reason === "unreadable") {
      const { failureClass } = archived.skippedHead.downloadFailure;
      downloadFailureCounts[failureClass] =
        (downloadFailureCounts[failureClass] ?? 0) + 1;
      stats.skippedUnreadableHeads += 1;
      stats.unreadableParents += 1;
    } else if (archived.skippedHead?.reason === "undecodable") {
      stats.skippedUndecodableHeads += 1;
      stats.unreadableParents += 1;
    } else if (archived.skippedHead?.reason === "incomplete") {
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
  if (candidates.length === 0) {
    return 0;
  }
  const oldest = candidates.reduce((min, candidate) => {
    return Math.min(min, candidate.lastMessageAt.getTime());
  }, Number.POSITIVE_INFINITY);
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
    if (sameSnapshotScanState(expected, next)) {
      signal.throwIfAborted();
      return false;
    }
    const updated = await set(writeDb$)
      .update(chatEventSnapshotScanState)
      .set(next)
      .where(
        and(
          eq(chatEventSnapshotScanState.scope, GLOBAL_SNAPSHOT_SCAN_SCOPE),
          exactSnapshotScanCursor(expected.cursorChatThreadId),
          eq(
            chatEventSnapshotScanState.cycleUpperBoundLastMessageAt,
            expected.cycleUpperBoundLastMessageAt,
          ),
        ),
      );
    signal.throwIfAborted();
    return Boolean(updated.rowCount);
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
      ...r2Gc,
      selectedCandidates: candidates.length,
      processedCandidates: processed.attemptedCandidates,
      deferredCandidates: processed.deferredCandidates,
      oldestCandidateAgeMs: candidateAgeMs,
      scanCursorAdvanced,
      scanWrapped: globalCandidatePage.wrapped,
    };
  },
);
