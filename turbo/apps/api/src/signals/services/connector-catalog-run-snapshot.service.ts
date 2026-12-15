import { contentBundleSchema } from "@okouai/api-contracts/contracts/content-bundle";
import {
  CONNECTOR_CATALOG_ACTIVE_KEY,
  SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
} from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import {
  CONNECTOR_CATALOG_ACTIVE_MAX_BYTES,
  parseConnectorCatalogActivePointer,
} from "@okouai/connectors/connector-catalog/artifacts/loader";
import { connectorCatalogEntries } from "@okouai/db/runtime/connector-catalog";
import { connectors } from "@okouai/db/runtime/connector";
import { command } from "ccstate";
import { and, asc, count, desc, eq, isNotNull } from "drizzle-orm";
import { performance } from "node:perf_hooks";
import { setImmediate } from "node:timers/promises";
import { promisify } from "node:util";
import { gzip, gunzip } from "node:zlib";
import {
  array,
  boolean,
  literal,
  object,
  string,
  unknown as zUnknown,
  type infer as Infer,
} from "zod";
import { logger } from "../../lib/log";
import { singleton } from "../../lib/singleton";
import { db$ } from "../external/db";
import {
  checkS3ObjectExists$,
  downloadS3BufferWithMaxBytes$,
  isS3NotFoundError,
  isS3PreconditionFailedError,
  putS3Object$,
} from "../external/s3";
import { settle, settleIncludingAbort } from "../utils";
import {
  connectorCatalogExecutionColumns,
  runCatalogEntrySchema,
  connectorCatalogSkillPublicationColumns,
  hasPreparedConnectorCatalogSkill,
} from "./connector-catalog-columns";
import { toolPolicyCondition } from "./connector-tool-route";
import { connectorCatalogSource } from "./connector-catalog-source";

const MAX_ENTRIES = 320;
const MAX_COMPRESSED_BYTES = 500 * 1024;
const MAX_RAW_BYTES = 4 * 1024 * 1024;
const DECODE_BATCH_SIZE = 16;
const WARMUP_TIMEOUT_MS = 2000;
const WARMUP_RETRY_MS = 60_000;
const log = logger("connector-catalog:run-snapshot");
const compress = promisify(gzip);
const decompress = promisify(gunzip);

const { slug } = runCatalogEntrySchema.shape;
const runCatalogRowSchema = object({
  usesTools: boolean().optional(),
  entry: runCatalogEntrySchema,
  skillPublication: object({
    bundle: contentBundleSchema.nullable(),
    sourceVersionId: string().nullable(),
  }),
});
const envelopeSchema = object({
  schemaVersion: literal([SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION, 5]),
  hash: string().regex(/^sha256:[a-f0-9]{64}$/u),
  entries: array(zUnknown()).max(MAX_ENTRIES),
  absentSlugs: array(slug).max(MAX_ENTRIES).optional(),
});

type RunCatalogRow = Infer<typeof runCatalogRowSchema>;

interface CatalogCapture {
  readonly schemaVersion: number;
  readonly hash: string;
}

export interface RunCatalogSnapshot extends CatalogCapture {
  readonly rows: ReadonlyMap<string, Required<RunCatalogRow>>;
  readonly absentSlugs: ReadonlySet<string>;
  readonly coveredSlugs: readonly string[];
}

interface WarmupState {
  ready?: RunCatalogSnapshot;
  pending: boolean;
  sourceId?: string;
  discoverAfter: number;
  attemptedHash?: string;
  fetchAfter: number;
}

const state = singleton<WarmupState>(() => {
  return { pending: false, discoverAfter: 0, fetchAfter: 0 };
});

function snapshotKey({ schemaVersion, hash }: CatalogCapture): string {
  return `connectors/v${schemaVersion}/run-snapshots/v1/${hash}.json.gz`;
}

function hasPreparedSkill({ entry, skillPublication }: RunCatalogRow): boolean {
  return hasPreparedConnectorCatalogSkill(
    entry.skillSourceVersionId,
    skillPublication,
  );
}

/** Publication is optional. The accepted DB release remains available without it. */
export const publishRunCatalogSnapshot$ = command(
  async ({ get, set }, capture: CatalogCapture, signal: AbortSignal) => {
    const { bucket } = connectorCatalogSource();
    const key = snapshotKey(capture);
    if (await set(checkS3ObjectExists$, bucket, key, signal)) {
      return;
    }
    signal.throwIfAborted();
    const db = get(db$);
    const hotSlugs = db
      .$with("run_catalog_connected_slugs")
      .as(
        db
          .select({ slug: connectors.connectorSlug })
          .from(connectors)
          .where(isNotNull(connectors.connectorSlug))
          .groupBy(connectors.connectorSlug)
          .orderBy(desc(count()), asc(connectors.connectorSlug))
          .limit(MAX_ENTRIES),
      );
    const rows = await db
      .with(hotSlugs)
      .select({
        hotSlug: hotSlugs.slug,
        usesTools: toolPolicyCondition,
        entry: connectorCatalogExecutionColumns,
        bundle: connectorCatalogSkillPublicationColumns.bundle,
        sourceVersionId:
          connectorCatalogSkillPublicationColumns.sourceVersionId,
      })
      .from(hotSlugs)
      .leftJoin(
        connectorCatalogEntries,
        and(
          eq(connectorCatalogEntries.slug, hotSlugs.slug),
          eq(connectorCatalogEntries.hash, capture.hash),
        ),
      );
    signal.throwIfAborted();
    const entries: RunCatalogRow[] = [];
    const absentSlugs: string[] = [];
    for (const { hotSlug, entry, bundle, sourceVersionId, usesTools } of rows) {
      if (entry === null) {
        const parsed = slug.safeParse(hotSlug);
        if (parsed.success) {
          absentSlugs.push(parsed.data);
        }
        continue;
      }
      // An incomplete bundled Skill can be backfilled at this same hash.
      const row = {
        entry,
        ...(capture.schemaVersion === 5 ? { usesTools } : {}),
        skillPublication: { bundle, sourceVersionId },
      };
      if (hasPreparedSkill(row)) {
        entries.push(row);
      }
    }
    const raw = Buffer.from(
      JSON.stringify({
        ...capture,
        entries,
        absentSlugs: absentSlugs.length > 0 ? absentSlugs : undefined,
      }),
    );
    if (raw.byteLength > MAX_RAW_BYTES) {
      log.warn("Run catalog snapshot exceeds raw size limit", {
        hash: capture.hash,
        rawBytes: raw.byteLength,
      });
      return;
    }
    const compressed = await compress(raw);
    signal.throwIfAborted();
    if (compressed.byteLength > MAX_COMPRESSED_BYTES) {
      log.warn("Run catalog snapshot exceeds compressed size limit", {
        hash: capture.hash,
        compressedBytes: compressed.byteLength,
      });
      return;
    }
    const stored = await settle(
      set(
        putS3Object$,
        {
          bucket,
          key,
          body: compressed,
          contentType: "application/gzip",
          ifNoneMatch: "*",
        },
        signal,
      ),
      signal,
    );
    if (!stored.ok) {
      if (isS3PreconditionFailedError(stored.error)) {
        return;
      }
      throw stored.error;
    }
    log.debug("Run catalog snapshot published", {
      hash: capture.hash,
      entryCount: entries.length,
      rawBytes: raw.byteLength,
      compressedBytes: compressed.byteLength,
    });
  },
);

export function readyRunCatalogSnapshot(): RunCatalogSnapshot | undefined {
  const cache = state.peek();
  return cache?.ready !== undefined &&
    cache.sourceId === connectorCatalogSource().sourceId
    ? cache.ready
    : undefined;
}

async function decodeSnapshot(
  compressed: Buffer,
  capture: CatalogCapture,
  signal: AbortSignal,
): Promise<RunCatalogSnapshot> {
  const raw = await decompress(compressed, { maxOutputLength: MAX_RAW_BYTES });
  signal.throwIfAborted();
  const decoded = envelopeSchema.parse(JSON.parse(raw.toString("utf8")));
  if (
    decoded.schemaVersion !== capture.schemaVersion ||
    decoded.hash !== capture.hash
  ) {
    throw new Error("Run catalog snapshot identity mismatch");
  }
  // Older immutable v1 objects only establish coverage for positive entries.
  const absentSlugs = new Set(decoded.absentSlugs);
  if (
    absentSlugs.size !== (decoded.absentSlugs?.length ?? 0) ||
    decoded.entries.length + absentSlugs.size > MAX_ENTRIES
  ) {
    throw new Error("Invalid Run catalog snapshot coverage");
  }
  const rows = new Map<string, Required<RunCatalogRow>>();
  for (const [index, payload] of decoded.entries.entries()) {
    if (index > 0 && index % DECODE_BATCH_SIZE === 0) {
      // Keep validation of unrelated slugs from monopolizing the event loop.
      await setImmediate(undefined, { signal });
    }
    const row = runCatalogRowSchema.parse(payload);
    // #56599 removes the v4 exception. A missing v5 discriminator must
    // invalidate the snapshot before it reaches the shared generation cache.
    const usesTools = decoded.schemaVersion === 4 ? false : row.usesTools;
    if (
      usesTools === undefined ||
      rows.has(row.entry.slug) ||
      absentSlugs.has(row.entry.slug) ||
      !hasPreparedSkill(row)
    ) {
      throw new Error("Invalid Run catalog snapshot entry");
    }
    rows.set(row.entry.slug, { ...row, usesTools });
  }
  return {
    ...capture,
    rows,
    absentSlugs,
    coveredSlugs: [...rows.keys(), ...absentSlugs],
  };
}

/** Return only newly started work. The caller owns its detached lifetime. */
export const warmRunCatalogSnapshot$ = command(
  ({ set }, capture?: CatalogCapture): Promise<void> | undefined => {
    const cache = state();
    if (cache.pending) {
      return undefined;
    }
    const { bucket, sourceId } = connectorCatalogSource();
    if (cache.sourceId !== sourceId) {
      cache.sourceId = sourceId;
      cache.ready = undefined;
      cache.discoverAfter = 0;
      cache.attemptedHash = undefined;
      cache.fetchAfter = 0;
    }
    const ready = cache.ready;
    if (
      ready !== undefined &&
      (capture === undefined ||
        (ready.schemaVersion === capture.schemaVersion &&
          ready.hash === capture.hash))
    ) {
      return undefined;
    }
    const startedAt = performance.now();
    if (capture === undefined && cache.discoverAfter > startedAt) {
      return undefined;
    }
    cache.pending = true;
    const signal = AbortSignal.timeout(WARMUP_TIMEOUT_MS);
    return (async () => {
      const result = await settleIncludingAbort(async () => {
        let identity = capture;
        if (identity === undefined) {
          cache.discoverAfter = startedAt + WARMUP_RETRY_MS;
          const pointer = parseConnectorCatalogActivePointer(
            await set(
              downloadS3BufferWithMaxBytes$,
              {
                bucket,
                key: CONNECTOR_CATALOG_ACTIVE_KEY,
                maxBytes: CONNECTOR_CATALOG_ACTIVE_MAX_BYTES,
              },
              signal,
            ),
          );
          identity = {
            schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
            hash: pointer.catalogDigest,
          };
        }
        if (
          cache.attemptedHash === identity.hash &&
          cache.fetchAfter > startedAt
        ) {
          return;
        }
        cache.attemptedHash = identity.hash;
        cache.fetchAfter = startedAt + WARMUP_RETRY_MS;
        const compressed = await set(
          downloadS3BufferWithMaxBytes$,
          {
            bucket,
            key: snapshotKey(identity),
            maxBytes: MAX_COMPRESSED_BYTES,
          },
          signal,
        );
        cache.ready = await decodeSnapshot(compressed, identity, signal);
        log.debug("Run catalog snapshot warmed", {
          hash: identity.hash,
          entryCount: cache.ready.rows.size,
          durationMs: performance.now() - startedAt,
        });
      });
      cache.pending = false;
      if (!result.ok && !isS3NotFoundError(result.error)) {
        log.warn("Run catalog snapshot unavailable", {
          errorName:
            result.error instanceof Error ? result.error.name : undefined,
        });
      }
    })();
  },
);
