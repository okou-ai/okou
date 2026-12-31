import { command } from "ccstate";
import { sql } from "drizzle-orm";
import { array, number, object, uuid } from "zod";
import {
  userArtifactSchema,
  type UserArtifactPage,
} from "@okouai/api-contracts/contracts/artifact-sync";
import { parseRawRows } from "../../lib/db-raw-rows";
import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { rawSqlReadDb$, writeDb$ } from "../external/db";

interface Member {
  userId: string;
  orgId: string;
}

// #61671: An outgoing API can still commit a favorite without advancing
// its sequence. Start capturing writes first. Remove this check for reads
// and snapshots together after those writers drain in production.
export function canReplayUserArtifacts() {
  return env("ENV") !== "production";
}

const position = number().int().nonnegative();
const snapshot = object({ head: position, rows: array(userArtifactSchema) });
const delta = object({
  head: position,
  events: array(
    object({
      seq: position,
      artifactId: uuid(),
      createdAt: userArtifactSchema.shape.createdAt.nullable(),
    }),
  ),
});

function head({ userId, orgId }: Member) {
  return sql`coalesce((select last_seq_id from user_artifact_event_sequences
    where user_id=${userId} and org_id=${orgId}),0)`;
}

// Read the member's relations even if their targets were shared, revoked or
// physically removed. Never hydrate targets or depend on their visibility.
const capture = sql`coalesce((select jsonb_agg(jsonb_build_object(
  'artifactId',f.artifact_id,'createdAt',to_char(f.created_at,'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')))
  from artifact_favorites f where f.user_id=d.user_id and f.org_id=d.org_id),'[]'::jsonb)`;

export const syncUserArtifacts$ = command(
  async (
    { get },
    member: Member,
    since: number,
    signal: AbortSignal,
  ): Promise<UserArtifactPage> => {
    const { userId, orgId } = member;
    const db = get(rawSqlReadDb$);
    if (since >= 0) {
      const [page] = parseRawRows(
        delta,
        await db.execute(sql`
        select ${head(member)}::float8 as head, coalesce(jsonb_agg(jsonb_build_object(
          'seq',seq_id,'artifactId',artifact_id,
          'createdAt',to_char(favorited_at,'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'))
          order by seq_id),'[]'::jsonb) as events
        from (select seq_id,artifact_id,favorited_at from user_artifact_events
          where user_id=${userId} and org_id=${orgId} and seq_id>${since}
          order by seq_id limit 500) changes`),
      );
      signal.throwIfAborted();
      if (!page) {
        throw new Error("Missing favorite event head");
      }
      const throughSeq = since + page.events.length;
      if (
        throughSeq <= page.head &&
        (page.events.length > 0 || since === page.head) &&
        page.events.every((event, i) => {
          return event.seq === since + i + 1;
        })
      ) {
        const latest = new Map(
          page.events.map(({ artifactId, createdAt }) => {
            return [artifactId, createdAt];
          }),
        );
        const result: UserArtifactPage = {
          throughSeq,
          reset: false,
          more: throughSeq < page.head,
          upserts: [],
          deletes: [],
        };
        for (const [artifactId, createdAt] of latest) {
          if (createdAt) {
            result.upserts.push({ artifactId, createdAt });
          } else {
            result.deletes.push(artifactId);
          }
        }
        return result;
      }
    }
    // Same MVCC snapshot for rows and head, including pre-stream members at zero.
    const [baseline] = parseRawRows(
      snapshot,
      await db.execute(sql`
      select d.head::float8 as head, coalesce(s.rows,${capture}) as rows
      from (select ${userId}::text as user_id,${orgId}::text as org_id,${head(member)} as head) d
      left join user_artifact_snapshots s on s.user_id=d.user_id and s.org_id=d.org_id
        and s.through_seq=d.head`),
    );
    signal.throwIfAborted();
    if (!baseline) {
      throw new Error("Missing favorite snapshot");
    }
    return {
      reset: true,
      more: false,
      throughSeq: baseline.head,
      upserts: baseline.rows,
      deletes: [],
    };
  },
);

export const compactUserArtifacts$ = command(
  async ({ set }, signal: AbortSignal) => {
    if (!canReplayUserArtifacts()) {
      return;
    }
    const db = set(writeDb$);
    const cutoff = nowDate().toISOString();
    await db.execute(sql`
    with pending as (
      select e.user_id, e.org_id, e.last_seq_id
      from user_artifact_event_sequences e
      left join user_artifact_snapshots s using(user_id,org_id)
      join user_artifact_events first_pending on first_pending.org_id=e.org_id
        and first_pending.user_id=e.user_id and first_pending.seq_id=coalesce(s.through_seq,0)+1
      where first_pending.created_at < ${cutoff}::timestamp - interval '1 day'
      order by first_pending.created_at limit 50
    )
    insert into user_artifact_snapshots (user_id,org_id,through_seq,rows)
    select d.user_id,d.org_id,d.last_seq_id,${capture} from pending d
    on conflict (user_id,org_id) do update
    set through_seq=excluded.through_seq,rows=excluded.rows
    where user_artifact_snapshots.through_seq < excluded.through_seq`);
    signal.throwIfAborted();
    await db.execute(sql`delete from user_artifact_events where (user_id,org_id,seq_id) in (
    select e.user_id,e.org_id,e.seq_id from user_artifact_events e
    join user_artifact_snapshots s using(user_id,org_id)
    where e.seq_id<=s.through_seq and e.created_at<${cutoff}::timestamp-interval '7 days'
    order by e.created_at limit 5000)`);
    signal.throwIfAborted();
  },
);
