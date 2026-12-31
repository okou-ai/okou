import { command } from "ccstate";
import { sql } from "drizzle-orm";
import { array, number, object, record, uuid, type infer as Infer } from "zod";
import {
  remoteDeviceRowSchema,
  type RemoteDevicePage,
} from "@okouai/api-contracts/contracts/remote-device-sync";
import { irohEndpointIdSchema } from "@okouai/api-contracts/contracts/node-tunnel";
import { computerUseHostKindSchema } from "@okouai/api-contracts/validators/computer-use";
import { computerUseHostRealtime } from "../external/realtime";
import { registeredEndpointSql } from "./computer-use-endpoint";
import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDate } from "../../lib/time";
import { rawSqlReadDb$, writeDb$ } from "../external/db";
import type { RemoteDeviceOwner } from "./remote-device-access";

const position = number().int().nonnegative();
const snapshot = object({
  head: position,
  rows: record(uuid(), remoteDeviceRowSchema),
});
const delta = object({
  head: position,
  events: array(
    object({
      seq: position,
      id: uuid(),
      row: remoteDeviceRowSchema.nullable(),
    }),
  ),
});

function head(owner: RemoteDeviceOwner) {
  return sql`coalesce((select last_seq_id from remote_device_event_sequences
    where user_id=${owner.userId} and org_id=${owner.orgId}),0)`;
}

function changes(owner: RemoteDeviceOwner, since: number) {
  const { userId, orgId } = owner;
  return sql`
    select ${head(owner)}::float8 as head,
    coalesce(jsonb_agg(jsonb_build_object('seq',seq_id,'id',device_id,'row',payload)
      order by seq_id),'[]'::jsonb) as events
    from (select seq_id,device_id,payload from remote_device_events
      where user_id=${userId} and org_id=${orgId} and seq_id>${since}
      order by seq_id limit 500) changes`;
}

// "d" is the directory whose sequence and active rows share the SQL snapshot.
const capture = sql`coalesce((select jsonb_object_agg(h.id,public.remote_device_directory_row(h))
  from computer_use_hosts h where h.user_id=d.user_id and h.org_id=d.org_id
  and h.revoked_at is null),'{}'::jsonb)`;

const deviceChanges$ = command(
  async (
    { get },
    owner: RemoteDeviceOwner,
    since: number | undefined,
    signal: AbortSignal,
  ): Promise<RemoteDevicePage | undefined> => {
    const { orgId, userId } = owner;
    const db = get(rawSqlReadDb$);
    if (since !== undefined) {
      const [page] = parseRawRows(
        delta,
        await db.execute(changes(owner, since)),
      );
      signal.throwIfAborted();
      if (!page) {
        throw new Error("Missing device event head");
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
          page.events.map(({ id, row }) => {
            return [id, row];
          }),
        );
        const result: RemoteDevicePage = {
          orgId,
          userId,
          throughSeq,
          reset: false,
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
      }
    }
    return undefined;
  },
);

const agentEndpoint = object({
  id: uuid(),
  hostKind: computerUseHostKindSchema,
  endpointId: irohEndpointIdSchema.nullable(),
});

function agentPresence(
  owner: RemoteDeviceOwner,
  row: Infer<typeof agentEndpoint>,
) {
  if (!row.endpointId) {
    return null;
  }
  return computerUseHostRealtime({
    ...owner,
    deviceId: row.id,
    hostKind: row.hostKind,
    endpointId: row.endpointId,
  });
}

function agentFilter(owner: RemoteDeviceOwner) {
  return sql`user_id=${owner.userId} and org_id=${owner.orgId}
    and revoked_at is null and has_local_agent_session`;
}

const standaloneHost = object({ id: uuid() });

// Standalone hosts have no member namespace. Grant read-only subscriptions
// for the authenticated member's active, non-revoked standalone hosts.
export const agentNodeChannels$ = command(
  async ({ get }, owner: RemoteDeviceOwner, signal: AbortSignal) => {
    const rows = parseRawRows(
      standaloneHost,
      await get(rawSqlReadDb$).execute(sql`
        select id
        from computer_use_hosts
        where user_id=${owner.userId} and org_id=${owner.orgId}
          and revoked_at is null and host_kind='standalone'`),
    );
    signal.throwIfAborted();
    return rows.map((row) => {
      return `computer-use-node:${row.id}:*`;
    });
  },
);

const agentBaseline = object({
  head: position,
  rows: array(
    agentEndpoint.extend({
      displayName: remoteDeviceRowSchema.shape.displayName,
    }),
  ),
});

// Same per-member cursor as Devices. A cold start or compacted cursor uses
// the partial index, never the full directory or its live presence checks.
export const syncAgentHosts$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    since: number | undefined,
    signal: AbortSignal,
  ) => {
    const page = await set(deviceChanges$, owner, since, signal);
    signal.throwIfAborted();
    if (page) {
      const deletes = [...page.deletes];
      const upserts = [];
      for (const row of page.upserts) {
        if (row.hasLocalAgentSession) {
          upserts.push({ id: row.id, displayName: row.displayName });
        } else {
          deletes.push(row.id);
        }
      }
      return {
        throughSeq: page.throughSeq,
        reset: false,
        more: page.more,
        upserts,
        deletes,
      };
    }
    const [baseline] = parseRawRows(
      agentBaseline,
      await get(rawSqlReadDb$).execute(sql`
      select ${head(owner)}::float8 as head,
        coalesce(jsonb_agg(jsonb_build_object('id',id,'displayName',display_name,
          'hostKind',host_kind,'endpointId',${registeredEndpointSql}) order by id),'[]'::jsonb) as rows
      from computer_use_hosts where ${agentFilter(owner)}`),
    );
    signal.throwIfAborted();
    if (!baseline) {
      throw new Error("Missing Agent directory head");
    }
    return {
      throughSeq: baseline.head,
      reset: true,
      more: false,
      upserts: baseline.rows.map((row) => {
        return {
          id: row.id,
          displayName: row.displayName,
          presence: agentPresence(owner, row),
        };
      }),
      deletes: [],
    };
  },
);

export const syncRemoteDevices$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    since: number | undefined,
    signal: AbortSignal,
  ): Promise<RemoteDevicePage> => {
    const { orgId, userId } = owner;
    const db = get(rawSqlReadDb$);
    const page = await set(deviceChanges$, owner, since, signal);
    signal.throwIfAborted();
    if (page) {
      return page;
    }
    // Cold or expired cursor. Only use a checkpoint at the current head.
    const [baseline] = parseRawRows(
      snapshot,
      await db.execute(sql`
      select d.head::float8 as head, coalesce(s.rows,${capture}) as rows
      from (select ${userId}::text as user_id,${orgId}::text as org_id,${head(owner)} as head) d
      left join remote_device_snapshots s on s.user_id=d.user_id and s.org_id=d.org_id
      and s.through_seq=d.head`),
    );
    signal.throwIfAborted();
    if (!baseline) {
      throw new Error("Missing device snapshot");
    }
    return {
      orgId,
      userId,
      reset: true,
      more: false,
      throughSeq: baseline.head,
      upserts: Object.values(baseline.rows),
      deletes: [],
    };
  },
);

// The owner index lets the scheduled checkpoint read only changed directories.
// Keep checkpoints in Postgres for an atomic capture of both rows and head.
export const compactRemoteDevices$ = command(
  async ({ set }, signal: AbortSignal) => {
    const db = set(writeDb$);
    const cutoff = nowDate().toISOString();
    await db.execute(sql`
    with pending as (
      select e.user_id, e.org_id, e.last_seq_id
      from remote_device_event_sequences e
      left join remote_device_snapshots s using(user_id,org_id)
      join remote_device_events first_pending on first_pending.org_id=e.org_id
        and first_pending.user_id=e.user_id and first_pending.seq_id=coalesce(s.through_seq,0)+1
      where first_pending.created_at < ${cutoff}::timestamp - interval '1 day'
      order by first_pending.created_at limit 50
    )
    insert into remote_device_snapshots (user_id,org_id,through_seq,rows)
    select d.user_id,d.org_id,d.last_seq_id,${capture} from pending d
    on conflict (user_id,org_id) do update
    set through_seq=excluded.through_seq,rows=excluded.rows
    where remote_device_snapshots.through_seq < excluded.through_seq`);
    signal.throwIfAborted();
    await db.execute(sql`delete from remote_device_events where (user_id,org_id,seq_id) in (
    select e.user_id,e.org_id,e.seq_id from remote_device_events e
    join remote_device_snapshots s using(user_id,org_id)
    where e.seq_id<=s.through_seq and e.created_at<${cutoff}::timestamp-interval '7 days'
    order by e.created_at limit 5000)`);
    signal.throwIfAborted();
  },
);
