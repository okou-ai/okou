import { getStartedProgressInsert } from "./task-progress";
import { tokenConnectionWalletClauses } from "./connector-publication-wallet";
import { isOneClickConnectorGrantKind } from "@okouai/api-contracts/contracts/connector-catalog";
import type { ConnectorAuthMethodRuntimeConfig } from "@okouai/connectors/connector-config";
import { env } from "../../lib/env";
import { getStartedTaskOAuthEventInsert } from "./get-started-event-publication";
import { builtinConnectorAccountOauthBindings } from "@okouai/db/schema/connector-account-oauth-binding";
import { secrets } from "@okouai/db/schema/secret";
import { variables } from "@okouai/db/schema/variable";
import { and, count, exists, sql, type SQL } from "drizzle-orm";
import { PgDialect } from "drizzle-orm/pg-core";
import { nowDate } from "../../lib/time";
import {
  connectorAccountReconciliationIdentity,
  connectorAccountReconciliationWrites,
} from "./connector-account-state.service";
import { builtinTokenCredentialWrites } from "./connector-credential-storage-write.service";
import {
  tokenConnectionMetadataClauses,
  tokenPublicationChainedDeletionClauses,
  tokenPublicationConditionalInsert,
  tokenPublicationConflictTargetSql,
  tokenPublicationUpdateSet,
  type TokenConnectionMetadataPublication,
} from "./builtin-token-connection-metadata";
import {
  tokenConnectionProjectionClauses,
  type TokenProjectionPublication,
} from "./builtin-token-connection-projection";

interface TokenConnectionPublication extends TokenConnectionMetadataPublication {
  readonly getStartedTaskEventId: string;
  readonly orgId: string;
  readonly grantKind: ConnectorAuthMethodRuntimeConfig["grant"]["kind"];
  readonly credentials: Parameters<typeof builtinTokenCredentialWrites>[1];
  readonly reconciliation: ReturnType<
    typeof connectorAccountReconciliationIdentity
  > | null;
  readonly projection: TokenProjectionPublication;
}

const admitted = exists(sql`(SELECT 1 FROM token_connection)`);
const accountId = sql`(SELECT id FROM token_connection)`;

function tokenReconciliationClauses(args: TokenConnectionPublication): SQL[] {
  if (args.reconciliation === null) {
    return [];
  }
  const clauses: SQL[] = [];
  const dialect = new PgDialect();
  for (const [index, write] of [
    ...connectorAccountReconciliationWrites(args.reconciliation),
  ].entries()) {
    // These two targets also receive the final account projection. Their writes
    // are composed there, so PostgreSQL never modifies the same row twice.
    if (write.kind === "gmail" || write.kind === "notion") {
      continue;
    }
    const statement =
      write.kind === "delete"
        ? dialect.buildDeleteQuery({
            table: write.table,
            where: and(write.where, admitted),
          })
        : dialect.buildUpdateQuery({
            table: write.table,
            set: tokenPublicationUpdateSet(write.table, write.values),
            joins: [],
            where: and(write.where, admitted),
          });
    clauses.push(
      sql`${sql.identifier("token_reconcile_" + index)} AS (${statement} RETURNING 1)`,
    );
  }
  return clauses;
}

function tokenCredentialPublication(args: TokenConnectionPublication) {
  const { clauses, lastName } = tokenPublicationChainedDeletionClauses({
    prefix: "token_removed",
    connectionCteName: "token_connection",
    deletions: [
      { table: secrets, parent: secrets.connectorId },
      { table: variables, parent: variables.connectorId },
      {
        table: builtinConnectorAccountOauthBindings,
        parent: builtinConnectorAccountOauthBindings.connectorAccountId,
      },
    ],
  });
  const checks: SQL[] = [];
  let previous = lastName ?? "token_connection";
  const dialect = new PgDialect();
  const writes = [
    ...builtinTokenCredentialWrites(
      "00000000-0000-4000-8000-000000000000",
      args.credentials,
    ),
  ];
  const latest = new Map<string, (typeof writes)[number]>();
  // Grant outputs may share a declared storage target. Preserve the original
  // sequential last value while modifying each credential key only once.
  for (const write of writes) {
    latest.set(write.kind + ":" + write.values.name, write);
  }
  // The actual returned account replaces this DB-free descriptor's placeholder.
  for (const [index, write] of [...latest.values()].entries()) {
    const update = dialect.buildUpdateSet(
      write.table,
      tokenPublicationUpdateSet(write.table, write.conflict.set),
    );
    const conflict = sql`ON CONFLICT ${tokenPublicationConflictTargetSql({
      target: write.conflict.target,
      where: write.conflict.targetWhere,
    })} DO UPDATE SET ${update}`;
    const name = "token_credential_" + index;
    clauses.push(
      sql`${sql.identifier(name)} AS (${tokenPublicationConditionalInsert(
        write.table,
        { ...write.values, connectorId: accountId },
        sql`${admitted} AND (SELECT ${count()} FROM ${sql.identifier(previous)}) >= 0`,
        conflict,
        sql`id`,
      )})`,
    );
    checks.push(sql`(SELECT ${count()} FROM ${sql.identifier(name)}) = 1`);
    previous = name;
  }
  return { clauses, checks };
}

/** Pure clauses let device completion share the same rollback authority. */
export function builtinTokenConnectionPublicationClauses(
  args: TokenConnectionPublication,
  prerequisite?: SQL,
) {
  const credentials = tokenCredentialPublication(args);
  const projections = tokenConnectionProjectionClauses(args.projection);
  const clauses = [
    ...tokenConnectionWalletClauses(args.orgId),
    ...tokenConnectionMetadataClauses(args, prerequisite),
    ...tokenReconciliationClauses(args),
    ...credentials.clauses,
    ...projections.clauses,
  ];
  if (isOneClickConnectorGrantKind(args.grantKind)) {
    clauses.push(
      sql`reward_source_event AS (${getStartedTaskOAuthEventInsert(
        {
          id: args.getStartedTaskEventId,
          environment: env("ENV"),
          occurredAt: nowDate().toISOString(),
          orgId: args.orgId,
          userId: args.credentials.userId,
          connector: {
            kind: "builtin",
            connectorSlug: args.projection.connectorSlug,
          },
        },
        sql`SELECT id FROM token_connection`,
      )})`,
      sql`reward_progress AS (${getStartedProgressInsert("reward_source_event")})`,
    );
  }
  const checks = [...credentials.checks, ...projections.checks];
  const complete =
    checks.length === 0
      ? sql`true`
      : sql.join(
          checks.map((check) => {
            return sql`(${check})`;
          }),
          sql` AND `,
        );
  return { clauses, complete };
}

/** One rollback authority for account, credentials, cleanup, grant and projection. */
export function builtinTokenConnectionPublicationSql(
  args: TokenConnectionPublication,
): SQL {
  const { clauses, complete } = builtinTokenConnectionPublicationClauses(args);
  return sql`WITH ${sql.join(clauses, sql`,\n`)}
    SELECT (SELECT payload FROM token_connection) AS connector,
      1 / CASE WHEN NOT (${admitted}) OR (${complete}) THEN 1 ELSE 0 END AS complete`;
}
