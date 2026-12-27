import type { ConnectorOAuthBinding } from "@okouai/db/jsonb-contracts/connector-oauth";
import { customConnectorVisibleTo } from "./custom-connector-access";
import { connectorAccountAuditSql } from "./audit-event-sql";
import { builtinConnectorAccountOauthBindings } from "@okouai/db/schema/connector-account-oauth-binding";
import { variables } from "@okouai/db/schema/variable";
import {
  tokenPublicationChainedDeletionClauses,
  tokenPublicationDefaultFirstAccountClauses,
  tokenPublicationUpdateSet,
} from "./builtin-token-connection-metadata";
import {
  connectorConnectionMetadataWritePlan,
  type ConnectorConnectionWriteArgs,
} from "./connector-connection-write.service";
import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { connectorOauthStates } from "@okouai/db/schema/connector-oauth-state";
import { array, boolean, object, string, uuid } from "zod";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";
import { connectors } from "@okouai/db/runtime/connector";
import { secrets } from "@okouai/db/schema/secret";
import { customConnectorAccountOauthBindings } from "@okouai/db/schema/custom-connector-account-oauth-binding";
import { and, eq, exists, ne, notExists, SQL, sql } from "drizzle-orm";
import { PgDialect, QueryBuilder } from "drizzle-orm/pg-core";
import { customConnectorNetworkPublicationCondition } from "./custom-connector-network-publication";

export const customConnectorOAuthStartResultSchema = object({
  contractValid: boolean(),
  accountPresent: boolean(),
  oauthStateId: uuid().nullable(),
});

interface CustomOAuthStart {
  readonly completionBinding?: ConnectorOAuthBinding;
  readonly definitionUpdatedAt: Date;
  readonly orgId: string;
  readonly userId: string;
  readonly connectorId: string;
  readonly storageVersion: number;
  readonly authMode: "oauth" | "automatic";
  readonly allowSiblings: boolean;
  readonly account: ConnectorAccountMutationIntent;
  readonly state: string;
  readonly redirectUri: string;
  readonly authorizationUrl: string;
  readonly oauthRequestedScopes: string | null;
  readonly codeVerifier: string | null;
  readonly oauthContext: string;
  readonly expiresAt: Date;
}

/** Publish an attempt, never an account or credentials. The callback re-admits it. */
export function customConnectorOAuthStartSql(args: CustomOAuthStart) {
  const qb = new QueryBuilder();
  // Retain the existing definition lock through publication. PostgreSQL rechecks
  // these version/mode predicates if a concurrent definition writer wins first.
  const definitionQuery = qb
    .select({
      id: orgCustomConnectors.id,
      storageVersion: orgCustomConnectors.storageVersion,
    })
    .from(orgCustomConnectors)
    .where(
      and(
        eq(orgCustomConnectors.id, args.connectorId),
        eq(orgCustomConnectors.orgId, args.orgId),
        customConnectorVisibleTo(args.userId),
        eq(orgCustomConnectors.authMode, args.authMode),
        eq(orgCustomConnectors.storageVersion, args.storageVersion),
        customConnectorNetworkPublicationCondition(args),
      ),
    )
    .for("update")
    .limit(1);
  const definition = qb.$with("oauth_start_definition").as(definitionQuery);
  const contractValid = exists(qb.select().from(definition));
  const accountQuery = qb
    .select({ id: connectors.id })
    .from(connectors)
    .where(
      and(
        eq(connectors.orgId, args.orgId),
        eq(connectors.userId, args.userId),
        eq(connectors.customConnectorId, args.connectorId),
        args.account.intent === "reconnect"
          ? eq(connectors.id, args.account.connectionId)
          : undefined,
        contractValid,
      ),
    )
    .limit(1);
  const account = qb.$with("oauth_start_account").as(accountQuery);
  const accounts = qb.select().from(account);
  const accountPresent = exists(accounts);
  const admitted =
    args.account.intent === "reconnect"
      ? accountPresent
      : args.allowSiblings
        ? sql`true`
        : notExists(accounts);
  // A start uses this statement's account snapshot. Account deletion/creation
  // during a definition-lock wait is arbitrated again by credential publication.
  // Keep database defaults for the attempt UUID and created_at timestamp.
  return sql`
    WITH oauth_start_definition AS MATERIALIZED (${definitionQuery}),
      oauth_start_account AS MATERIALIZED (${accountQuery}),
      oauth_start_inserted AS (
        INSERT INTO ${connectorOauthStates} (
          state, custom_connector_id, storage_version, auth_method, user_id,
          org_id, redirect_uri, authorization_url,
          oauth_requested_scopes, code_verifier, oauth_context, account_mutation,
          completion_binding, expires_at
        )
        SELECT ${args.state}, ${definition.id}, ${definition.storageVersion}, 'oauth',
          ${args.userId}, ${args.orgId}, ${args.redirectUri}, ${args.authorizationUrl},
          ${args.oauthRequestedScopes ?? null}, ${args.codeVerifier ?? null},
          ${args.oauthContext}, ${JSON.stringify(args.account)}::jsonb,
          ${args.completionBinding ? JSON.stringify(args.completionBinding) : null}::jsonb,
          ${args.expiresAt.toISOString()}::timestamp
        FROM ${definition} WHERE ${admitted}
        RETURNING id
      )
    SELECT ${contractValid} AS "contractValid", ${accountPresent} AS "accountPresent",
      (SELECT id FROM oauth_start_inserted) AS "oauthStateId"
  `;
}

export function customConnectorOAuthStartFromRow(
  oauthState: { readonly id: string } | undefined,
  account: ConnectorAccountMutationIntent,
  expiresAt: Date,
) {
  if (!oauthState) {
    throw new Error("Failed to create connector OAuth state");
  }
  return {
    kind: "ready" as const,
    oauthAttemptId: oauthState.id,
    connectionId: account.intent === "add" ? oauthState.id : null,
    expiresAt,
  };
}

export interface CustomConnectorOAuthConnectionReadIdentity {
  readonly orgId: string;
  readonly userId: string;
  readonly customConnectorId: string;
  readonly memberConnectorId: string;
  readonly storageVersion: number;
  readonly definitionAuthMode: "oauth" | "automatic";
}

const customConnectorOAuthTokenRowsDecoder = zodDriverValueDecoder(
  array(
    object({
      secretName: string(),
      encryptedValue: string(),
    }),
  ),
);

export function customConnectorOAuthConnectionReadPlan(
  args: CustomConnectorOAuthConnectionReadIdentity,
) {
  return {
    columns: {
      id: connectors.id,
      tokenExpiresAt: connectors.tokenExpiresAt,
      needsReconnect: connectors.needsReconnect,
      oauthScopes: connectors.oauthScopes,
      externalId: connectors.externalId,
      externalUsername: connectors.externalUsername,
      externalEmail: connectors.externalEmail,
      tokens:
        sql`COALESCE((SELECT jsonb_agg(jsonb_build_object('secretName', ${secrets.name}, 'encryptedValue', ${secrets.encryptedValue})) FROM ${secrets} WHERE ${secrets.connectorId} = ${connectors.id}), '[]'::jsonb)`.mapWith(
          customConnectorOAuthTokenRowsDecoder,
        ),
    },
    definitionJoin: and(
      eq(orgCustomConnectors.id, connectors.customConnectorId),
      eq(orgCustomConnectors.orgId, connectors.orgId),
      eq(orgCustomConnectors.authMode, args.definitionAuthMode),
      eq(orgCustomConnectors.storageVersion, args.storageVersion),
    ),
    condition: and(
      eq(connectors.id, args.memberConnectorId),
      eq(connectors.customConnectorId, args.customConnectorId),
      eq(connectors.orgId, args.orgId),
      eq(connectors.userId, args.userId),
      eq(connectors.authMethod, "oauth"),
      eq(connectors.storageVersion, args.storageVersion),
    ),
  };
}

/**
 * Refresh publication decides by the refresh token it consumed: any reconnect
 * or concurrent refresh replaces that secret row (KMS ciphertext is never
 * reused), so a stale result or failure cannot overwrite the newer credential.
 */
export function storedRefreshTokenCondition(
  connectorId: string,
  encryptedRefreshToken: string | null,
  refreshTokenSecretName: string,
) {
  const refreshRow = and(
    eq(secrets.connectorId, connectorId),
    eq(secrets.name, refreshTokenSecretName),
  );
  const observed = sql`EXISTS (SELECT 1 FROM ${secrets} WHERE ${refreshRow}`;
  return encryptedRefreshToken === null
    ? sql`NOT ${observed})`
    : sql`${observed} AND ${secrets.encryptedValue} = ${encryptedRefreshToken})`;
}

export function customConnectorRefreshReconnectCondition(
  connectorId: string,
  observedEncryptedRefreshToken: string | null | undefined,
  refreshTokenSecretName: string,
) {
  return and(
    eq(connectors.id, connectorId),
    observedEncryptedRefreshToken === undefined
      ? undefined
      : storedRefreshTokenCondition(
          connectorId,
          observedEncryptedRefreshToken,
          refreshTokenSecretName,
        ),
  );
}

function noAuthCleanupTables() {
  return [
    { table: secrets, parent: secrets.connectorId },
    { table: variables, parent: variables.connectorId },
    {
      table: builtinConnectorAccountOauthBindings,
      parent: builtinConnectorAccountOauthBindings.connectorAccountId,
    },
    {
      table: customConnectorAccountOauthBindings,
      parent: customConnectorAccountOauthBindings.connectorAccountId,
    },
  ];
}

function reconnectedAccountAudit() {
  return connectorAccountAuditSql("account.reconnected").as("audit_event_id");
}

/** The existing definition lock gates both account arbitration and cleanup. */
export function automaticNoAuthPublicationSql(
  args: ConnectorConnectionWriteArgs,
  preserveOAuth: boolean,
  network: {
    readonly definitionUpdatedAt: Date;
  },
): SQL {
  if (args.target.kind !== "custom" || args.authMethod !== "none") {
    throw new Error("Automatic no-auth publication requires a custom target");
  }
  const query = new QueryBuilder();
  const definition = query
    .select({
      authMode: orgCustomConnectors.authMode,
      storageVersion: orgCustomConnectors.storageVersion,
    })
    .from(orgCustomConnectors)
    .where(
      and(
        eq(orgCustomConnectors.id, args.target.customConnectorId),
        eq(orgCustomConnectors.orgId, args.orgId),
        customConnectorVisibleTo(args.userId),
        customConnectorNetworkPublicationCondition(network),
      ),
    )
    .for("update")
    .limit(1)
    .getSQL();
  const admitted = sql`EXISTS (SELECT 1 FROM no_auth_definition
    WHERE auth_mode = 'automatic' AND storage_version = ${args.storageVersion})`;
  const write = connectorConnectionMetadataWritePlan(args);
  const clauses: SQL[] = [];
  if (write.kind === "update") {
    const snapshot = query
      .select({
        id: connectors.id,
        version: sql`${connectors}.xmin::text`.as("row_version"),
      })
      .from(connectors)
      .where(write.where)
      .limit(1)
      .getSQL();
    const update = new PgDialect().buildUpdateQuery({
      table: connectors,
      set: tokenPublicationUpdateSet(connectors, write.values),
      joins: [],
      where: and(
        write.where,
        // Optional public discovery cannot erase OAuth committed in parallel.
        preserveOAuth ? ne(connectors.authMethod, "oauth") : undefined,
        admitted,
        sql`${connectors.id} IN (SELECT id FROM no_auth_account_snapshot)`,
        sql`${connectors}.xmin::text = (SELECT row_version FROM no_auth_account_snapshot)`,
      ),
      returning: [
        { path: ["id"], field: connectors.id },
        {
          path: ["auditEventId"],
          field: reconnectedAccountAudit(),
        },
      ],
    });
    clauses.push(
      sql`no_auth_account_snapshot AS MATERIALIZED (${snapshot})`,
      sql`no_auth_connection AS (${update})`,
    );
  } else {
    clauses.push(
      ...tokenPublicationDefaultFirstAccountClauses({
        prefix: "no_auth",
        write,
        admitted,
        errorMessage: "Automatic no-auth add requires default-first siblings",
      }),
    );
  }
  clauses.push(
    ...tokenPublicationChainedDeletionClauses({
      prefix: "no_auth_removed",
      connectionCteName: "no_auth_connection",
      deletions: noAuthCleanupTables(),
    }).clauses,
  );
  return sql`WITH no_auth_definition AS (${definition}),
    ${sql.join(clauses, sql`,\n`)}
    SELECT ${admitted} AS contract_current,
      (SELECT id FROM no_auth_connection) AS connection_id`;
}
