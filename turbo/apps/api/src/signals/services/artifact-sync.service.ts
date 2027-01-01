import { nowDate } from "../../lib/time";
import { command } from "ccstate";
import { createHash, randomUUID } from "node:crypto";
import { promisify } from "node:util";
import { gzip, gunzip } from "node:zlib";
import { and, eq, sql } from "drizzle-orm";
import { array, number, object, string, uuid } from "zod";
import {
  artifactDirectoryRowSchema,
  artifactSyncPageSchema,
  type ArtifactSyncPage,
} from "@okouai/api-contracts/contracts/artifact-sync";
import {
  replayArtifactPage,
  type ArtifactDirectory,
} from "@okouai/core/artifact-replay";
import { artifactSnapshots } from "@okouai/db/schema/artifact-event";
import { parseRawRows } from "../../lib/db-raw-rows";
import { env } from "../../lib/env";
import { sharedThreadArtifactAuthorUserId } from "../../lib/shared-thread-artifact";
import { db$, rawSqlReadDb$, writeDb$ } from "../external/db";
import { downloadS3Buffer$, putImmutableS3Object$ } from "../external/s3";

interface Scope {
  userId: string;
  orgId: string;
}
const compress = promisify(gzip);
const decompress = promisify(gunzip);
const position = number().int().nonnegative();
const directory = object({
  userId: string(),
  orgId: string(),
  throughSeq: position,
  rows: array(artifactDirectoryRowSchema),
});
const delta = object({
  head: position,
  events: array(
    object({
      seq: position,
      id: uuid(),
      row: artifactDirectoryRowSchema.nullable(),
    }),
  ),
});

function frontier(scope: Scope) {
  return sql`coalesce((select last_seq_id from artifact_event_sequences
 where user_id=${scope.userId} and org_id=${scope.orgId}),0)`;
}

const capture$ = command(async ({ get }, scope: Scope, signal: AbortSignal) => {
  const { userId, orgId } = scope;
  const [snapshot] = parseRawRows(
    directory,
    await get(rawSqlReadDb$).execute(sql`
    select ${userId}::text as "userId", ${orgId}::text as "orgId",
      ${frontier(scope)}::float8 as "throughSeq",
      coalesce(jsonb_agg(public.artifact_directory_row(a)), '[]'::jsonb) as rows
    from artifacts a where a.org_id=${orgId} and a.deleted_at is null
      and a.author_user_id in (${userId},${sharedThreadArtifactAuthorUserId(userId)})`),
  );
  signal.throwIfAborted();
  if (!snapshot) {
    throw new Error("Missing artifact baseline");
  }
  return snapshot;
});

// Head and page share an MVCC snapshot, including when all events have expired.
const page$ = command(
  async (
    { get },
    scope: Scope,
    since: number,
    signal: AbortSignal,
    limit?: number,
  ): Promise<ArtifactSyncPage | null> => {
    const head = limit === undefined ? frontier(scope) : sql`${limit}::bigint`;
    const [page] = parseRawRows(
      delta,
      await get(rawSqlReadDb$).execute(sql`
    select ${head}::float8 as head,coalesce(jsonb_agg(jsonb_build_object(
      'seq',seq_id,'id',artifact_id,'row',payload) order by seq_id),'[]'::jsonb) as events
    from (select seq_id,artifact_id,payload from artifact_events
      where user_id=${scope.userId} and org_id=${scope.orgId} and seq_id>${since}
      ${limit === undefined ? sql`` : sql`and seq_id<=${limit}`} order by seq_id limit 500) changes`),
    );
    signal.throwIfAborted();
    if (!page) {
      throw new Error("Missing artifact event head");
    }
    const throughSeq = since + page.events.length;
    if (
      throughSeq > page.head ||
      (throughSeq < page.head && page.events.length === 0) ||
      page.events.some((event, i) => {
        return event.seq !== since + i + 1;
      })
    ) {
      return null;
    }
    const latest = new Map(
      page.events.map((event) => {
        return [event.id, event.row];
      }),
    );
    const result: ArtifactSyncPage = {
      userId: scope.userId,
      orgId: scope.orgId,
      reset: false,
      throughSeq,
      more: throughSeq < page.head,
      upserts: [],
      deletes: [],
    };
    for (const [id, row] of latest) {
      if (row) {
        result.upserts.push(row);
      } else {
        result.deletes.push(id);
      }
    }
    return result;
  },
);

function prefix(scope: Scope) {
  const key = createHash("sha256")
    .update(`${scope.userId}\0${scope.orgId}`)
    .digest("hex");
  return `artifact-snapshots/v1/${key}/`;
}

export function isOwnedArtifactSnapshotObjectKey(
  scope: Scope,
  objectKey: string,
): boolean {
  return objectKey.startsWith(prefix(scope));
}

const baseline$ = command(
  async (
    { get, set },
    scope: Scope,
    signal: AbortSignal,
  ): Promise<ArtifactDirectory> => {
    const [saved] = await get(db$)
      .select()
      .from(artifactSnapshots)
      .where(
        and(
          eq(artifactSnapshots.orgId, scope.orgId),
          eq(artifactSnapshots.userId, scope.userId),
        ),
      );
    signal.throwIfAborted();
    if (!saved) {
      return set(capture$, scope, signal);
    }
    if (!saved.objectKey.startsWith(prefix(scope))) {
      throw new Error("Invalid artifact snapshot path");
    }
    const bytes = await set(
      downloadS3Buffer$,
      { bucket: env("R2_USER_STORAGES_BUCKET_NAME"), key: saved.objectKey },
      signal,
    );
    signal.throwIfAborted();
    if (
      createHash("sha256").update(bytes).digest("hex") !== saved.contentDigest
    ) {
      throw new Error("Invalid artifact snapshot digest");
    }
    const decoded = await decompress(bytes);
    signal.throwIfAborted();
    const snapshot = directory.parse(JSON.parse(decoded.toString("utf8")));
    if (
      snapshot.userId !== scope.userId ||
      snapshot.orgId !== scope.orgId ||
      snapshot.throughSeq !== saved.throughSeq
    ) {
      throw new Error("Mismatched artifact snapshot");
    }
    return snapshot;
  },
);

export const syncArtifacts$ = command(
  async (
    { set },
    scope: Scope,
    since: number | undefined,
    signal: AbortSignal,
  ): Promise<ArtifactSyncPage> => {
    if (since !== undefined) {
      const page = await set(page$, scope, since, signal);
      if (page) {
        return page;
      }
    }
    // An expired cursor must get a fresh replacement even if a concurrent
    // compactor has already retired the suffix of an older R2 object.
    let snapshot =
      since === undefined
        ? await set(baseline$, scope, signal)
        : await set(capture$, scope, signal);
    let more = false;
    if (since === undefined) {
      const tail = await set(page$, scope, snapshot.throughSeq, signal);
      if (tail) {
        snapshot = replayArtifactPage(scope, snapshot, tail);
        more = tail.more;
      } else {
        snapshot = await set(capture$, scope, signal);
      }
    }
    return artifactSyncPageSchema.parse({
      ...snapshot,
      reset: true,
      more,
      upserts: snapshot.rows,
      deletes: [],
    });
  },
);

export const compactArtifactSnapshots$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    // Let writes accumulate before paying for another object. In particular,
    // the first checkpoint must not be captured during a rolling deploy while
    // the previous API may still commit unsequenced writes.
    const cutoff = nowDate().toISOString();
    const candidates = parseRawRows(
      object({ userId: string(), orgId: string(), head: position }),
      await get(rawSqlReadDb$).execute(sql`
    select e.user_id as "userId", e.org_id as "orgId",e.last_seq_id::float8 as head
    from artifact_event_sequences e left join artifact_snapshots s using(user_id,org_id)
    join artifact_events first_pending
      on first_pending.user_id=e.user_id and first_pending.org_id=e.org_id
      and first_pending.seq_id=coalesce(s.through_seq,0)+1
    where first_pending.created_at<${cutoff}::timestamp-interval '1 day'
      or (s.through_seq is not null and e.last_seq_id-s.through_seq>=500)
    order by first_pending.created_at limit 50`),
    );
    signal.throwIfAborted();
    const db = set(writeDb$);
    for (const scope of candidates) {
      signal.throwIfAborted();
      let snapshot = await set(baseline$, scope, signal);
      while (snapshot.throughSeq < scope.head) {
        const page = await set(
          page$,
          scope,
          snapshot.throughSeq,
          signal,
          scope.head,
        );
        if (!page) {
          snapshot = await set(capture$, scope, signal);
          break;
        }
        snapshot = replayArtifactPage(scope, snapshot, page);
      }
      const bytes = await compress(JSON.stringify(snapshot));
      signal.throwIfAborted();
      const objectKey = prefix(scope) + randomUUID() + ".json.gz";
      const contentDigest = createHash("sha256").update(bytes).digest("hex");
      await set(
        putImmutableS3Object$,
        {
          bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
          key: objectKey,
          body: bytes,
          contentType: "application/json",
          contentEncoding: "gzip",
        },
        signal,
      );
      signal.throwIfAborted();
      const record = {
        objectKey,
        contentDigest,
        throughSeq: snapshot.throughSeq,
      };
      await db
        .insert(artifactSnapshots)
        .values({ userId: scope.userId, orgId: scope.orgId, ...record })
        .onConflictDoUpdate({
          target: [artifactSnapshots.userId, artifactSnapshots.orgId],
          set: record,
          setWhere: sql`${artifactSnapshots.throughSeq}<${snapshot.throughSeq}`,
        });
    }
    signal.throwIfAborted();
    await db.execute(sql`delete from artifact_events where (user_id,org_id,seq_id) in (
    select e.user_id,e.org_id,e.seq_id from artifact_events e join artifact_snapshots s using(user_id,org_id)
    where e.seq_id<=s.through_seq and e.created_at<${cutoff}::timestamp-interval '7 days'
    order by e.created_at limit 5000)`);
  },
);
