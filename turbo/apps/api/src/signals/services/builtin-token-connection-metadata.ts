import { connectorMutation } from "./connector-mutation";
import { connectorAccountAuditSql } from "./audit-event-sql";
import { connectorConnectionExternalPrincipal } from "./connector-account-mutation.service";
import { connectors } from "@okouai/db/runtime/connector";
import {
  and,
  count,
  eq,
  getTableColumns,
  notExists,
  SQL,
  sql,
  type Column,
} from "drizzle-orm";
import { PgDialect, type PgTable } from "drizzle-orm/pg-core";
import {
  connectorConnectionMetadataWritePlan,
  connectorConnectionMetadataWriteResult,
  connectorConnectionSelection,
  type ConnectorConnectionWriteArgs,
} from "./connector-connection-write.service";
import { contextJsonProjection } from "./context-rowset";

export interface TokenConnectionMetadataPublication {
  readonly metadata: ConnectorConnectionWriteArgs;
  readonly accountRevision: string | null;
}

/** Keep partial INSERT defaults and each schema column's parameter encoder. */
export function tokenPublicationFields(
  columns: Readonly<Record<string, Column>>,
  values: Readonly<Record<string, unknown>>,
) {
  return Object.entries(values).flatMap(([key, value]) => {
    if (value === undefined) {
      return [];
    }
    const column = columns[key];
    if (!column) {
      throw new Error("Token publication contains an unknown column");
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

export function tokenPublicationUpdateSet(
  table: PgTable,
  values: Readonly<Record<string, unknown>>,
) {
  return Object.fromEntries(
    tokenPublicationFields(getTableColumns(table), values).map(
      ({ key, value }) => {
        return [key, value];
      },
    ),
  );
}

export function tokenPublicationConflictTargetSql(conflict: {
  readonly target: readonly (Column | SQL)[];
  readonly where: SQL;
}): SQL {
  return sql`(${sql.join(
    conflict.target.map((column) => {
      return column instanceof SQL
        ? sql`(${column})`
        : sql.identifier(column.name);
    }),
    sql`, `,
  )}) WHERE ${conflict.where}`;
}

export function tokenPublicationConditionalInsert(
  table: PgTable,
  values: Readonly<Record<string, unknown>>,
  condition: SQL,
  conflict: SQL,
  returning: SQL,
): SQL {
  const fields = tokenPublicationFields(getTableColumns(table), values);
  return sql`INSERT INTO ${table} (${sql.join(
    fields.map(({ column }) => {
      return sql.identifier(column.name);
    }),
    sql`, `,
  )}) SELECT ${sql.join(
    fields.map(({ value }) => {
      return value;
    }),
    sql`, `,
  )} WHERE ${condition} ${conflict} RETURNING ${returning}`;
}

export function tokenPublicationDefaultFirstAccountClauses(args: {
  readonly prefix: string;
  readonly write: Extract<
    ReturnType<typeof connectorConnectionMetadataWritePlan>,
    { kind: "insert" }
  >;
  readonly admitted: SQL;
  readonly requireAccountId?: string;
  readonly errorMessage: string;
}): SQL[] {
  const { prefix, write, admitted, requireAccountId, errorMessage } = args;
  const sibling = connectorConnectionMetadataWriteResult(write);
  if (
    !write.conflict ||
    sibling?.kind !== "insert" ||
    sibling.phase !== "sibling" ||
    (requireAccountId !== undefined &&
      (write.values.id !== requireAccountId ||
        sibling.values.id !== requireAccountId))
  ) {
    throw new Error(errorMessage);
  }
  const defaultCte = sql.identifier(`${prefix}_default`);
  const siblingCte = sql.identifier(`${prefix}_sibling`);
  const connectionCte = sql.identifier(`${prefix}_connection`);
  const returning = sql`id, ${connectorAccountAuditSql("account.connected")} AS audit_event_id, ${connectorMutation()} as stream_seq`;
  const conflict = sql`ON CONFLICT ${tokenPublicationConflictTargetSql(write.conflict)} DO NOTHING`;
  return [
    sql`${defaultCte} AS (${tokenPublicationConditionalInsert(connectors, write.values, admitted, conflict, returning)})`,
    sql`${siblingCte} AS (${tokenPublicationConditionalInsert(
      connectors,
      sibling.values,
      sql`${admitted} AND NOT EXISTS (SELECT 1 FROM ${defaultCte})`,
      sql.empty(),
      returning,
    )})`,
    sql`${connectionCte} AS (SELECT id FROM ${defaultCte} UNION ALL SELECT id FROM ${siblingCte})`,
  ];
}

export function tokenPublicationChainedDeletionClauses(args: {
  readonly prefix: string;
  readonly connectionCteName: string;
  readonly deletions: readonly {
    readonly table: PgTable;
    readonly parent: Column;
  }[];
}): { readonly clauses: SQL[]; readonly lastName: string | undefined } {
  const clauses: SQL[] = [];
  const connectionCte = sql.identifier(args.connectionCteName);
  let previous: string | undefined;
  for (const [index, deletion] of args.deletions.entries()) {
    const name = `${args.prefix}_${index}`;
    const after = previous
      ? sql`AND (SELECT count(*) FROM ${sql.identifier(previous)}) >= 0`
      : sql.empty();
    clauses.push(
      sql`${sql.identifier(name)} AS (DELETE FROM ${deletion.table} WHERE ${deletion.parent} IN (SELECT id FROM ${connectionCte}) ${after} RETURNING 1)`,
    );
    previous = name;
  }
  return { clauses, lastName: previous };
}

function tokenMetadataInsert(
  write: Extract<
    ReturnType<typeof connectorConnectionMetadataWritePlan>,
    { kind: "insert" }
  >,
  eligible: SQL,
) {
  let conflict = sql.empty();
  if (write.conflict) {
    const target = tokenPublicationConflictTargetSql(write.conflict);
    // A same-identity default may have committed while this INSERT waited.
    // RETURNING supplies that actual account to every dependent credential write.
    const identity = write.insert?.matchExternalId;
    conflict =
      identity === null || identity === undefined
        ? sql`ON CONFLICT ${target} DO NOTHING`
        : sql`ON CONFLICT ${target} DO UPDATE SET ${new PgDialect().buildUpdateSet(
            connectors,
            tokenPublicationUpdateSet(
              connectors,
              write.context.replacementValues,
            ),
          )}, updated_at = clock_timestamp()
        WHERE ${and(eq(connectors.externalId, identity), eq(connectors.externalIssuer, write.insert?.matchExternalIssuer ?? ""), eq(connectorConnectionExternalPrincipal(), write.insert?.matchExternalPrincipal ?? ""))}`;
  }
  return tokenPublicationConditionalInsert(
    connectors,
    write.values,
    eligible,
    conflict,
    sql`${connectors.id}, ${contextJsonProjection(connectorConnectionSelection())} AS payload, ${connectorAccountAuditSql(sql`CASE WHEN xmax = 0 THEN 'account.connected' ELSE 'account.reconnected' END`)} AS audit_event_id, ${connectorMutation()} as stream_seq`,
  );
}

/** Finite default/identity/sibling arbitration, with no executor or retry. */
export function tokenConnectionMetadataClauses(
  args: TokenConnectionMetadataPublication,
  prerequisite?: SQL,
): SQL[] {
  const dialect = new PgDialect();
  const clauses: SQL[] = [];
  const names: string[] = [];
  let write = connectorConnectionMetadataWritePlan(args.metadata);
  const original = write;
  const observedId =
    args.metadata.resolution.kind === "update"
      ? args.metadata.resolution.existing.id
      : null;
  for (;;) {
    const name = "token_metadata_" + names.length;
    const earlier =
      names.length === 0
        ? sql`(SELECT ${count()} FROM token_wallet_entitlement) >= 0`
        : notExists(
            sql`(${sql.join(
              names.map((entry) => {
                return sql`SELECT id FROM ${sql.identifier(entry)}`;
              }),
              sql` UNION ALL `,
            )})`,
          );
    // An explicit reconnect retains revision protection. Repeated Add for the
    // same verified identity replaces credentials on the existing account.
    // A vanished matched account may take the ordinary insertion path.
    const fallback =
      observedId !== null && write.phase !== "existing"
        ? notExists(
            sql`(SELECT 1 FROM ${connectors} WHERE ${and(
              original.context.ownerCondition,
              eq(connectors.id, observedId),
            )})`,
          )
        : sql`true`;
    const eligible = prerequisite
      ? sql`${earlier} AND ${fallback} AND ${prerequisite}`
      : sql`${earlier} AND ${fallback}`;
    const statement =
      write.kind === "insert"
        ? tokenMetadataInsert(write, eligible)
        : dialect.buildUpdateQuery({
            table: connectors,
            set: tokenPublicationUpdateSet(connectors, write.values),
            joins: [],
            where: and(
              write.where,
              eligible,
              write.phase === "existing" &&
                args.accountRevision !== null &&
                args.metadata.resolution.kind === "update" &&
                args.metadata.resolution.insertIfMissing === null
                ? eq(sql`${connectors}.xmin::text`, args.accountRevision)
                : undefined,
            ),
            returning: [
              {
                path: ["streamSeq"],
                field: connectorMutation().as("stream_seq"),
              },
              {
                path: ["auditEventId"],
                field: connectorAccountAuditSql("account.reconnected").as(
                  "audit_event_id",
                ),
              },
              { path: ["id"], field: connectors.id },
              {
                path: ["payload"],
                field: contextJsonProjection(connectorConnectionSelection()).as(
                  "payload",
                ),
              },
            ],
          });
    clauses.push(sql`${sql.identifier(name)} AS (${statement})`);
    names.push(name);
    if (write.phase === "sibling") {
      break;
    }
    const next = connectorConnectionMetadataWriteResult(write);
    if (!next) {
      break;
    }
    write = next;
  }
  clauses.push(
    sql`token_connection AS (${sql.join(
      names.map((name) => {
        return sql`SELECT id, payload FROM ${sql.identifier(name)}`;
      }),
      sql` UNION ALL `,
    )})`,
  );
  return clauses;
}
