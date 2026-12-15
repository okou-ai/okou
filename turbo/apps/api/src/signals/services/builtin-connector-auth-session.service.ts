import { createHash, randomBytes } from "node:crypto";

import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  connectorAuthMethodIdSchema,
  type ConnectorAuthMethodId,
  type ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import {
  connectorGrantScopes,
  resolveConnectorAuthClient,
  type ConnectorAuthClient,
} from "@okouai/connectors/connector-auth-method";
import { connectors } from "@okouai/db/runtime/connector";
import { command } from "ccstate";
import {
  and,
  eq,
  getTableColumns,
  inArray,
  ne,
  sql,
  type Column,
  type SQLWrapper,
} from "drizzle-orm";
import type { PgTable } from "drizzle-orm/pg-core";
import { object, uuid } from "zod";

import { parseRawRows } from "../../lib/db-raw-rows";
import { optionalEnv } from "../../lib/env";
import { writeDb$ } from "../external/db";
import type {
  ConnectorActionResolver,
  ResolvedConnectorActionMethod,
} from "./connector-action-resolver.service";
import { readBuiltinConnectorById$ } from "./connector-data.service";
import { resolveOAuthRequestedScopeSnapshot } from "./connector-oauth-scope-snapshot.service";

const SUPERSEDED_SESSION_ERROR_CODE = "session_superseded";
const createdAuthSessionSchema = object({ id: uuid() });

export type ResolvedBuiltinConnectorAuthClient = {
  readonly resolvedMethod: ResolvedConnectorActionMethod;
  readonly authClient: ConnectorAuthClient;
};

export function builtinAuthSessionInternalError(message: string) {
  return {
    status: 500 as const,
    body: {
      error: {
        message,
        code: "INTERNAL_SERVER_ERROR",
      },
    },
  };
}

export function builtinConnectorAuthUnavailable(connectorSlug: ConnectorSlug) {
  return {
    status: 403 as const,
    body: {
      error: {
        message: `${connectorSlug} connector is not available`,
        code: "FORBIDDEN",
      },
    },
  };
}

export function hashBuiltinAuthSessionToken(sessionToken: string): string {
  return createHash("sha256").update(sessionToken).digest("hex");
}

export function generateBuiltinAuthSessionToken(): string {
  return randomBytes(32).toString("base64url");
}

export function resolveBuiltinAuthSessionRequestedScopes(
  storedScopes: string | null,
  resolvedMethod: ResolvedConnectorActionMethod,
): readonly string[] {
  return resolveOAuthRequestedScopeSnapshot(
    storedScopes,
    connectorGrantScopes(resolvedMethod.method.grant),
  );
}

export function resolveRequiredBuiltinAuthClient(
  resolvedMethod: ResolvedConnectorActionMethod,
  expectedGrantKind: "device-auth" | "external-code",
):
  | ResolvedBuiltinConnectorAuthClient
  | ReturnType<typeof builtinAuthSessionInternalError> {
  if (
    resolvedMethod.method.grant.kind !== expectedGrantKind ||
    resolvedMethod.method.client === undefined
  ) {
    return builtinAuthSessionInternalError(
      "Connector execution is not configured",
    );
  }
  const authClient = resolveConnectorAuthClient(
    resolvedMethod.method.client,
    optionalEnv,
  );
  if (!authClient) {
    return builtinAuthSessionInternalError(
      `${resolvedMethod.connectorSlug} auth client not configured`,
    );
  }
  return { resolvedMethod, authClient };
}

export function resolveStoredBuiltinAuthSessionMethod(args: {
  readonly resolver: ConnectorActionResolver;
  readonly connectorSlug: ConnectorSlug;
  readonly authMethodId: string;
  readonly expectedGrantKind: "device-auth" | "external-code";
  readonly invalidSessionMessage: string;
}) {
  const storedAuthMethod = connectorAuthMethodIdSchema.safeParse(
    args.authMethodId,
  );
  if (!storedAuthMethod.success) {
    return builtinAuthSessionInternalError(args.invalidSessionMessage);
  }
  const resolved = args.resolver.resolveMethod({
    connectorSlug: args.connectorSlug,
    authMethodId: storedAuthMethod.data,
    expectedGrantKind: args.expectedGrantKind,
  });
  if (!resolved.ok) {
    return builtinConnectorAuthUnavailable(args.connectorSlug);
  }
  return resolved;
}

export const readCompletedBuiltinAuthSessionConnector$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly completedConnectorId: string | null;
      readonly method: ResolvedConnectorActionMethod;
      readonly missingIdMessage: string;
      readonly notFoundMessage: string;
    },
    signal: AbortSignal,
  ) => {
    if (!args.completedConnectorId) {
      throw new Error(args.missingIdMessage);
    }
    const connector = await set(
      readBuiltinConnectorById$,
      {
        orgId: args.orgId,
        userId: args.userId,
        connectorSlug: args.method.connectorSlug,
        connectorId: args.completedConnectorId,
        snapshot: args.method.snapshot,
      },
      signal,
    );
    if (!connector) {
      throw new Error(args.notFoundMessage);
    }
    return connector;
  },
);

interface BuiltinAuthSessionTableColumns {
  readonly id: Column;
  readonly orgId: Column;
  readonly userId: Column;
  readonly connectorSlug: Column;
  readonly authMethod: Column;
  readonly status: Column;
  readonly sessionTokenHash: Column;
  readonly errorCode: Column;
  readonly errorMessage: Column;
  readonly updatedAt: Column;
  readonly completedAt: Column;
}

export function builtinAuthSessionLookupWhere(
  columns: Pick<
    BuiltinAuthSessionTableColumns,
    "id" | "orgId" | "userId" | "connectorSlug" | "sessionTokenHash"
  >,
  args: {
    readonly sessionId: string;
    readonly orgId: string;
    readonly userId: string;
    readonly connectorSlug: ConnectorSlug;
    readonly sessionToken: string;
  },
) {
  return and(
    eq(columns.id, args.sessionId),
    eq(columns.orgId, args.orgId),
    eq(columns.userId, args.userId),
    eq(columns.connectorSlug, args.connectorSlug),
    eq(
      columns.sessionTokenHash,
      hashBuiltinAuthSessionToken(args.sessionToken),
    ),
  );
}

/**
 * Atomically verifies any reconnect target connector, inserts the new session,
 * and supersedes older active sessions in a single SQL statement.
 */
export const createBuiltinAuthSession$ = command(
  async (
    { set },
    args: {
      readonly table: PgTable & BuiltinAuthSessionTableColumns;
      readonly orgId: string;
      readonly userId: string;
      readonly connectorSlug: ConnectorSlug;
      readonly authMethod: ConnectorAuthMethodId;
      readonly account: ConnectorAccountMutationIntent;
      readonly values: Readonly<Record<string, unknown>>;
      readonly supersedableStatuses: readonly string[];
      readonly supersededErrorMessage: string;
      readonly now: Date;
      readonly createErrorMessage: string;
    },
    signal: AbortSignal,
  ) => {
    const writeDb = set(writeDb$);
    signal.throwIfAborted();
    const tableColumns = getTableColumns(args.table);
    const insertColumns: SQLWrapper[] = [];
    const insertValues: SQLWrapper[] = [];
    for (const [key, value] of Object.entries(args.values)) {
      if (value === undefined) {
        continue;
      }
      const column = tableColumns[key];
      if (!column) {
        throw new Error(
          `Builtin auth session write contains unknown column: ${key}`,
        );
      }
      insertColumns.push(sql.identifier(column.name));
      insertValues.push(sql.param(value, column));
    }
    const reconnectGuard =
      args.account.intent === "reconnect"
        ? sql`WHERE EXISTS (
            SELECT 1 FROM ${connectors}
            WHERE ${and(
              eq(connectors.id, args.account.connectionId),
              eq(connectors.orgId, args.orgId),
              eq(connectors.userId, args.userId),
              eq(connectors.connectorSlug, args.connectorSlug),
            )}
          )`
        : sql.empty();
    const supersedeCondition = and(
      eq(args.table.orgId, args.orgId),
      eq(args.table.userId, args.userId),
      eq(args.table.connectorSlug, args.connectorSlug),
      eq(args.table.authMethod, args.authMethod),
      inArray(args.table.status, [...args.supersedableStatuses]),
      sql`EXISTS (SELECT 1 FROM created_builtin_auth_session)`,
      ne(args.table.id, sql`(SELECT id FROM created_builtin_auth_session)`),
    );
    const [session] = parseRawRows(
      createdAuthSessionSchema,
      await writeDb.execute(sql`
        WITH created_builtin_auth_session AS (
          INSERT INTO ${args.table} (${sql.join(insertColumns, sql`, `)})
          SELECT ${sql.join(insertValues, sql`, `)}
          ${reconnectGuard}
          RETURNING ${args.table.id} AS id
        ), superseded_builtin_auth_sessions AS (
          UPDATE ${args.table}
          SET ${sql.identifier(args.table.status.name)} = 'error',
              ${sql.identifier(args.table.errorCode.name)} = ${SUPERSEDED_SESSION_ERROR_CODE},
              ${sql.identifier(args.table.errorMessage.name)} = ${args.supersededErrorMessage},
              ${sql.identifier(args.table.updatedAt.name)} = ${sql.param(args.now, args.table.updatedAt)},
              ${sql.identifier(args.table.completedAt.name)} = ${sql.param(args.now, args.table.completedAt)}
          WHERE ${supersedeCondition}
        )
        SELECT id FROM created_builtin_auth_session
      `),
    );
    signal.throwIfAborted();
    if (!session) {
      if (args.account.intent === "reconnect") {
        return { kind: "missing" as const };
      }
      throw new Error(args.createErrorMessage);
    }
    return { kind: "created" as const, session };
  },
);
