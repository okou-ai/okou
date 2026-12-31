import { command, computed, type Computed } from "ccstate";
import { sql } from "drizzle-orm";
import { connectorSyncPageSchema } from "@okouai/api-contracts/contracts/connector-sync";
import { connectors } from "@okouai/db/runtime/connector";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import {
  connectorEvents,
  connectorSnapshots,
  connectorEventSequences,
  connectorPermissionEvents,
  connectorPermissionSnapshots,
  connectorPermissionEventSequences,
} from "@okouai/db/schema/connector-event";
import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDate } from "../../lib/time";
import { rawSqlReadDb$, writeDb$ } from "../external/db";

const accounts = Object.freeze({
  table: connectors,
  events: connectorEvents,
  sequences: connectorEventSequences,
  snapshots: connectorSnapshots,
  row: sql`public.connector_directory_row(r)`,
});
const permissions = Object.freeze({
  table: connectorPermissionGrants,
  events: connectorPermissionEvents,
  sequences: connectorPermissionEventSequences,
  snapshots: connectorPermissionSnapshots,
  row: sql`public.connector_permission_directory_row(r)`,
});
type Stream = typeof accounts | typeof permissions;
interface Member {
  userId: string;
  orgId: string;
}

// The checkpoint and its suffix share a statement snapshot. Collapse repeated
// edits on the server, so intermediate account states never reach the UI.
function page(stream: Stream, owner: Member, cursor?: number) {
  const owned = sql`user_id=${owner.userId} and org_id=${owner.orgId}`;
  const since = cursor ?? -1;
  return sql`(with frontier as (
    select coalesce((select last_seq_id from ${stream.sequences} where ${owned}),0) as head,
      coalesce((select through_seq from ${stream.snapshots} where ${owned}),0) as checkpoint
  ), bounds as (
    select head, checkpoint, ${since}::bigint not between checkpoint and head as reset from frontier
  ), changes as (
    select distinct on (row_id) row_id, payload from ${stream.events}, bounds
    where ${owned} and (not reset or checkpoint>0) and seq_id > case when reset then checkpoint else ${since}::bigint end
    order by row_id, seq_id desc
  ), baseline as (
    select case when checkpoint=0 then
      (select coalesce(jsonb_agg(${stream.row}),'[]'::jsonb) from ${stream.table} r
        where ${owned} and connector_slug is not null)
    else (select rows from ${stream.snapshots} where ${owned}) end as rows
    from bounds where reset
  ), upserts as (
    select payload from changes where payload is not null
    union all
    select item from baseline, jsonb_array_elements(rows) item
    where not exists (select 1 from changes where row_id=(item->>'id')::uuid)
  )
  select jsonb_build_object(
    'throughSeq',head,'reset',reset,
    'upserts',coalesce((select jsonb_agg(payload) from upserts),'[]'::jsonb),
    'deletes',case when reset then '[]'::jsonb else coalesce(
      (select jsonb_agg(row_id) from changes where payload is null),'[]'::jsonb) end
  ) from bounds)`;
}

export function connectorSync(
  owner$: Computed<Member>,
  query$: Computed<{ accountsSince?: number; permissionsSince?: number }>,
) {
  return computed(async (get) => {
    const owner = get(owner$);
    const query = get(query$);
    const [result] = parseRawRows(
      connectorSyncPageSchema,
      await get(rawSqlReadDb$).execute(sql`
   select ${owner.userId}::text as "userId", ${owner.orgId}::text as "orgId",
   ${page(accounts, owner, query.accountsSince)} as accounts,
   ${page(permissions, owner, query.permissionsSince)} as permissions`),
    );
    if (!result) {
      throw new Error("Missing connector sync result");
    }
    return result;
  });
}

// Member directories are small. Capture the row projection and head together,
// then retire only the events covered by the checkpoint we actually published.
function compact(stream: Stream) {
  return sql`with pending as (
   select e.user_id,e.org_id,e.last_seq_id from ${stream.sequences} e
   left join ${stream.snapshots} s using(user_id,org_id)
   join ${stream.events} first_pending on first_pending.user_id=e.user_id and first_pending.org_id=e.org_id
     and first_pending.seq_id=coalesce(s.through_seq,0)+1
   where first_pending.created_at < ${nowDate().toISOString()}::timestamp - interval '1 day'
     or (s.through_seq is not null and e.last_seq_id-s.through_seq>=500)
   order by first_pending.created_at,e.user_id,e.org_id limit 50
 ), published as (
   insert into ${stream.snapshots} as saved (user_id,org_id,through_seq,rows)
   select p.user_id,p.org_id,p.last_seq_id,
    (select coalesce(jsonb_agg(${stream.row}),'[]'::jsonb) from ${stream.table} r
     where r.user_id=p.user_id and r.org_id=p.org_id and r.connector_slug is not null)
   from pending p
   on conflict(user_id,org_id) do update set through_seq=excluded.through_seq,rows=excluded.rows
     where saved.through_seq<excluded.through_seq
   returning user_id,org_id,through_seq
 )
 delete from ${stream.events} e using published p
 where e.user_id=p.user_id and e.org_id=p.org_id and e.seq_id<=p.through_seq`;
}

export const compactConnectorSnapshots$ = command(
  async ({ set }, signal: AbortSignal) => {
    const db = set(writeDb$);
    await db.execute(compact(accounts));
    signal.throwIfAborted();
    await db.execute(compact(permissions));
    signal.throwIfAborted();
  },
);
