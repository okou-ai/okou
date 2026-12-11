import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  memberMemories,
  memoryVersionLineage,
  memoryVersions,
} from "@okouai/db/schema/member-memory";
import { command } from "ccstate";
import {
  and,
  asc,
  eq,
  exists,
  gte,
  inArray,
  isNotNull,
  isNull,
  lt,
  notExists,
  or,
  sql,
} from "drizzle-orm";
import { QueryBuilder, type PgColumn } from "drizzle-orm/pg-core";

import { env } from "../../lib/env";
import { API_INVOCATION_MAX_DURATION_SECONDS } from "../../lib/invocation-budget";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { deleteS3Objects } from "../external/s3";

const L = logger("MemoryVersionRetention");

/** A non-HEAD version stays available for one day after its last use. */
const MEMORY_VERSION_RETENTION_MS = 24 * 60 * 60 * 1000;
/**
 * A fence older than this belongs to an invocation that has already ended, so
 * none of its object deletions can still be in flight.
 */
const RETIREMENT_LEASE_MS = 3 * API_INVOCATION_MAX_DURATION_SECONDS * 1000;
const RETIREMENT_BATCH_SIZE = 200;
const MAX_RETIREMENT_BATCHES = 5;

function headOfItsMemory() {
  return new QueryBuilder()
    .select({ id: memberMemories.id })
    .from(memberMemories)
    .where(
      and(
        eq(memberMemories.id, memoryVersions.memoryId),
        eq(memberMemories.headVersionId, memoryVersions.id),
      ),
    );
}

/** Lineage that used the version as its publication or its parent since the cutoff. */
function lineageSince(column: PgColumn, cutoff: Date) {
  return new QueryBuilder()
    .select({ id: memoryVersionLineage.id })
    .from(memoryVersionLineage)
    .where(
      and(
        eq(memoryVersionLineage.memoryId, memoryVersions.memoryId),
        eq(column, memoryVersions.id),
        gte(memoryVersionLineage.createdAt, cutoff),
      ),
    );
}

/** A pending or running Run may still mount or merge from its captured version. */
function capturedByActiveRun() {
  const mounts = sql`CASE WHEN jsonb_typeof(${activeAgentRuns.storageMounts}) = 'array' THEN ${activeAgentRuns.storageMounts} ELSE '[]'::jsonb END`;
  // Raw SQL is not parenthesized by NOT EXISTS, unlike a query builder.
  return sql`(SELECT 1 FROM ${activeAgentRuns}
    CROSS JOIN LATERAL jsonb_array_elements(${mounts}) AS mount(value)
    WHERE ${inArray(activeAgentRuns.status, ["pending", "running"])}
    AND mount.value->>'storageId' = ${memoryVersions.memoryId}::text
    AND mount.value->>'version' = ${memoryVersions.id})`;
}

interface FencedVersion {
  readonly id: string;
  readonly objectPrefix: string;
}

/**
 * Fence a batch so publication can no longer reuse or re-register it. A
 * candidate left HEAD, and every Run that could use it, at least a day ago.
 * Expired fences are claimed again to finish an interrupted retirement.
 */
const fenceRetiringVersions$ = command(
  async (
    { set },
    fencedAt: Date,
    signal: AbortSignal,
  ): Promise<readonly FencedVersion[]> => {
    const db = set(writeDb$);
    const cutoff = new Date(fencedAt.getTime() - MEMORY_VERSION_RETENTION_MS);
    const leaseExpired = new Date(fencedAt.getTime() - RETIREMENT_LEASE_MS);
    const candidate = db.$with("candidate").as(
      db
        .select({ id: memoryVersions.id })
        .from(memoryVersions)
        .where(
          and(
            notExists(headOfItsMemory()),
            or(
              and(
                isNull(memoryVersions.retiringAt),
                lt(memoryVersions.createdAt, cutoff),
                notExists(lineageSince(memoryVersionLineage.versionId, cutoff)),
                notExists(
                  lineageSince(memoryVersionLineage.parentVersionId, cutoff),
                ),
                notExists(capturedByActiveRun()),
              ),
              lt(memoryVersions.retiringAt, leaseExpired),
            ),
          ),
        )
        .orderBy(asc(memoryVersions.createdAt), asc(memoryVersions.id))
        .limit(RETIREMENT_BATCH_SIZE)
        // A version locked by an in-flight publication waits for a later sweep.
        .for("update", { skipLocked: true }),
    );
    const fenced = await db
      .with(candidate)
      .update(memoryVersions)
      .set({ retiringAt: fencedAt })
      .where(
        inArray(
          memoryVersions.id,
          db.select({ id: candidate.id }).from(candidate),
        ),
      )
      .returning({
        id: memoryVersions.id,
        objectPrefix: memoryVersions.objectPrefix,
      });
    signal.throwIfAborted();
    return fenced;
  },
);

/**
 * A publication that locked a candidate before the fence can still make it
 * HEAD. Once the fence commits, no publication can select it again, so this
 * fresh read decides HEAD for good. Releasing every fenced HEAD also repairs
 * an invocation that ended between these statements.
 */
const releaseFencedHeads$ = command(
  async ({ set }, signal: AbortSignal): Promise<ReadonlySet<string>> => {
    const released = await set(writeDb$)
      .update(memoryVersions)
      .set({ retiringAt: null })
      .where(
        and(isNotNull(memoryVersions.retiringAt), exists(headOfItsMemory())),
      )
      .returning({ id: memoryVersions.id });
    signal.throwIfAborted();
    return new Set(
      released.map((version) => {
        return version.id;
      }),
    );
  },
);

const deleteRetiredVersions$ = command(
  async (
    { set },
    ids: readonly string[],
    signal: AbortSignal,
  ): Promise<number> => {
    const deleted = await set(writeDb$)
      .delete(memoryVersions)
      .where(
        and(
          inArray(memoryVersions.id, [...ids]),
          isNotNull(memoryVersions.retiringAt),
          notExists(headOfItsMemory()),
        ),
      )
      .returning({ id: memoryVersions.id });
    signal.throwIfAborted();
    return deleted.length;
  },
);

/**
 * Delete non-HEAD Memory versions one day after their last use. Objects go
 * before rows, so an interrupted batch stays fenced and is resumed after its
 * lease expires. Lineage rows are provenance and remain.
 */
export const retireMemoryVersions$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<number> => {
    signal.throwIfAborted();
    // Emergency kill switch: set to "false" to keep every version.
    if (env("MEMORY_VERSION_RETENTION_ENABLED") !== "true") {
      return 0;
    }
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    let retired = 0;
    for (let batch = 0; batch < MAX_RETIREMENT_BATCHES; batch += 1) {
      const fenced = await set(fenceRetiringVersions$, nowDate(), signal);
      if (fenced.length === 0) {
        break;
      }
      const released = await set(releaseFencedHeads$, signal);
      const retiring = fenced.filter((version) => {
        return !released.has(version.id);
      });
      if (retiring.length > 0) {
        await get(
          deleteS3Objects(
            bucket,
            retiring.flatMap((version) => {
              return [
                `${version.objectPrefix}/archive.tar.gz`,
                `${version.objectPrefix}/manifest.json`,
              ];
            }),
            signal,
          ),
        );
        signal.throwIfAborted();
        retired += await set(
          deleteRetiredVersions$,
          retiring.map((version) => {
            return version.id;
          }),
          signal,
        );
      }
      if (released.size > 0) {
        L.debug("Released fenced Memory HEAD versions", {
          released: released.size,
        });
      }
      if (fenced.length < RETIREMENT_BATCH_SIZE) {
        break;
      }
    }
    if (retired > 0) {
      L.debug("Retired Memory versions", { retired });
    }
    return retired;
  },
);
