import {
  count,
  getTableColumns,
  SQL,
  sql,
  type InferInsertModel,
} from "drizzle-orm";
import { PgDialect, type PgColumn, type PgTable } from "drizzle-orm/pg-core";
import {
  canonicalChatEventAppendCtes,
  chatEventRelationInsertCte,
  type PreparedChatEventRow,
  type ChatEventRelationSource,
} from "./chat-event-append.service";

export const normalChatInputWritten = sql`EXISTS (SELECT 1 FROM inserted)`;

/** A write keeps the original predecessor's lock order, including empty results. */
export function normalChatInputWriteGate(previous?: string): SQL {
  return previous === undefined
    ? normalChatInputWritten
    : sql`${normalChatInputWritten} AND (SELECT ${count()} FROM ${sql.identifier(previous)}) >= 0`;
}

type NormalInputInsertValues<T extends PgTable> = {
  readonly [K in keyof InferInsertModel<T>]: InferInsertModel<T>[K] | SQL;
};
type NormalInputWriteValues<T extends PgTable> = Partial<
  NormalInputInsertValues<T>
>;

function insertFields<T extends PgTable>(
  table: T,
  values: NormalInputWriteValues<T>,
) {
  const columns = getTableColumns(table);
  return Object.entries(values).flatMap(([key, value]) => {
    if (value === undefined) {
      return [];
    }
    const column = columns[key];
    if (!column) {
      throw new Error("Chat input write contains an unknown column");
    }
    return [
      {
        key,
        column,
        value: value instanceof SQL ? value : sql.param(value, column),
      },
    ];
  });
}

/** Conditional partial INSERT preserves omitted database defaults and encoders. */
export function normalChatInputInsertSql<T extends PgTable>(
  table: T,
  values: NormalInputInsertValues<T>,
  gate: SQL,
  onConflict: SQL,
  returning: SQL = sql`1`,
): SQL {
  const fields = insertFields(table, values);
  return sql`INSERT INTO ${table} (${sql.join(
    fields.map(({ column }) => {
      return sql.identifier(column.name);
    }),
    sql`, `,
  )})
    SELECT ${sql.join(
      fields.map(({ value }) => {
        return value;
      }),
      sql`, `,
    )} WHERE ${gate}
    ON CONFLICT ${onConflict} RETURNING ${returning}`;
}

export function normalChatInputConflictSql<T extends PgTable>(
  table: T,
  target: readonly PgColumn[],
  values: NormalInputWriteValues<T>,
): SQL {
  const set = normalChatInputUpdateSet(table, values);
  return sql`(${sql.join(
    target.map((column) => {
      return sql.identifier(column.name);
    }),
    sql`, `,
  )}) DO UPDATE SET ${new PgDialect().buildUpdateSet(table, set)}`;
}

export function normalChatInputUpdateSet<T extends PgTable>(
  table: T,
  values: NormalInputWriteValues<T>,
) {
  const columns = getTableColumns(table);
  return Object.fromEntries(
    Object.entries(values).map(([key, value]) => {
      const column = columns[key];
      if (!column || value === undefined) {
        throw new Error("Chat input conflict write contains an invalid column");
      }
      return [key, value instanceof SQL ? value : sql.param(value, column)];
    }),
  );
}

export interface NormalChatInputWrite {
  readonly name: string;
  readonly statement: SQL;
}
export interface NormalChatInputGuard {
  readonly condition: SQL;
  readonly token: string;
}
export interface NormalChatInputPublication {
  readonly userId: string;
  readonly orgId: string;
  readonly newProject?: {
    readonly sequence: SQL;
    readonly row: SQL;
    readonly event: SQL;
  };
  readonly newThread?: SQL;
  readonly row: PreparedChatEventRow;
  readonly relation?: ChatEventRelationSource;
  readonly threadLock?: SQL;
  readonly threadWrite?: SQL;
  readonly enqueuedClaim?: {
    readonly gate: SQL;
    readonly preparation: SQL;
    readonly environment?: SQL;
  };

  readonly writes: readonly NormalChatInputWrite[];
  readonly guards: readonly NormalChatInputGuard[];
}

/** The normal send's existing counters, input and dependent writes commit once. */
export function normalChatInputPublicationSql(
  plan: NormalChatInputPublication,
): SQL {
  const ctes: SQL[] = [];

  if (plan.newProject) {
    // Project mutations acquire the Project sequence before the chat list sequence.
    ctes.push(
      sql`normal_send_project_sequence AS (${plan.newProject.sequence})`,
      sql`normal_send_project AS (${plan.newProject.row})`,
      sql`normal_send_project_event AS (${plan.newProject.event})`,
    );
  }
  if (plan.newThread) {
    ctes.push(plan.newThread);
  }
  const eligible = plan.newThread
    ? sql`EXISTS(SELECT 1 FROM normal_send_list_events)`
    : undefined;
  ctes.push(
    canonicalChatEventAppendCtes(
      [{ ...plan.row, userId: plan.userId, orgId: plan.orgId }],
      "id",
      eligible,
    ),
  );
  if (plan.relation) {
    ctes.push(chatEventRelationInsertCte(plan.relation, sql`id`));
  }
  if (plan.threadLock) {
    ctes.push(sql`normal_send_thread_lock AS (${plan.threadLock})`);
  }
  if (plan.threadWrite) {
    ctes.push(plan.threadWrite);
  }
  ctes.push(
    ...plan.writes.map(({ name, statement }) => {
      return sql`${sql.identifier(name)} AS (${statement})`;
    }),
  );
  if (plan.enqueuedClaim) {
    ctes.push(sql`normal_send_enqueued_claim AS (${plan.enqueuedClaim.gate})`);
  }
  const enqueuedClaimExists = sql`EXISTS (SELECT 1 FROM normal_send_enqueued_claim)`;
  const preparation = plan.enqueuedClaim
    ? sql`CASE WHEN ${enqueuedClaimExists} THEN ${plan.enqueuedClaim.preparation} END`
    : sql`NULL`;
  const environment = plan.enqueuedClaim?.environment
    ? sql`CASE WHEN ${enqueuedClaimExists} THEN ${plan.enqueuedClaim.environment} END`
    : sql`NULL`;
  const guard = plan.guards.length
    ? sql`CASE ${sql.join(
        plan.guards.map(({ condition, token }) => {
          return sql`WHEN ${condition} THEN ${token}`;
        }),
        sql` `,
      )} ELSE '0' END`
    : sql`'0'`;
  return sql`WITH ${sql.join(ctes, sql`,\n`)}
    SELECT (SELECT id FROM inserted) AS id,
      (SELECT seq_id FROM inserted) AS "seqId",
      (SELECT created_at::text FROM inserted) AS "createdAt",
      (SELECT claim_id FROM normal_send_queue) AS "claimId",
      (SELECT claim_expires_at::text FROM normal_send_queue) AS "claimExpiresAt",
      (SELECT queued_at::text FROM normal_send_queue) AS "queuedAt",
      (${preparation}) AS preparation,
      (${environment}) AS environment,
      (${guard})::integer AS "atomicGuard"`;
}
