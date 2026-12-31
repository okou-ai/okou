import { connectorMutation } from "./connector-mutation";
import { connectorAccountAuditSql, auditDetailsSql } from "./audit-event-sql";
import {
  isFetchNetworkError,
  isTransientOAuthRefreshFailure,
} from "./oauth-refresh-failure.service";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import type { ConnectorCredentialReconnectReason } from "@okouai/api-contracts/contracts/connector-schemas";
import { refreshConnectorAuthProviderAccessTokenWithMethod } from "@okouai/connectors/auth-providers";
import {
  isOAuthProviderHttpError,
  oauthFailureDiagnostics,
} from "@okouai/connectors/auth-providers/oauth/error";
import {
  isProviderHttpError,
  ProviderConfigurationError,
} from "@okouai/connectors/auth-providers/provider-error";
import {
  isGoogleUserConnector,
  resolveConnectorOAuthClient,
} from "./connector-oauth-request.service";
import { connectors } from "@okouai/db/runtime/connector";
import { secrets } from "@okouai/db/schema/secret";
import { variables } from "@okouai/db/schema/variable";
import {
  and,
  count,
  DrizzleQueryError,
  eq,
  isNotNull,
  min,
  ne,
  sql,
  type SQL,
} from "drizzle-orm";
import { array, int, literal, object, string, union } from "zod";

import { connectorOAuthSettings } from "../../lib/connector-oauth-settings";
import { parseRawRows } from "../../lib/db-raw-rows";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { logger } from "../../lib/log";
import { db$, writeDb$ } from "../external/db";
import { command } from "ccstate";
import { nowDate } from "../../lib/time";
import { settleIncludingAbort } from "../utils";
import type {
  ConnectorRuntimeMethod,
  ConnectorRuntimeAuthLookup,
} from "./connector-catalog-runtime.service";
import {
  builtinConnectorCredentialSecretReadCondition,
  builtinConnectorCredentialVariableReadCondition,
  resolveBuiltinConnectorCredentialAccess,
  type BuiltinConnectorCredentialAccess,
} from "./builtin-connector-credential-access.service";
import {
  decryptStoredSecretValue,
  encryptStoredSecretValue,
} from "./crypto.utils";
import {
  connectorOwnedSecretWrite,
  connectorOwnedVariableWrite,
} from "./connector-credential-storage-write.service";

const log = logger("api:connector-credential-runtime");
const oauthScopesSchema = array(string());

export interface BuiltinConnectorCredentialConnection {
  readonly access: BuiltinConnectorCredentialAccess;
  readonly connectorId: string;
  readonly connectorSlug: string;
  readonly externalEmail: string | null;
  readonly externalId: string | null;
  readonly needsReconnect: boolean;
  readonly oauthClientId: string | null;
  readonly oauthRequestedScopes?: readonly string[];
  readonly oauthScopes: readonly string[] | null;
  readonly runtimeMethod: ConnectorRuntimeMethod;
  readonly stateRevision: string;
  readonly storageVersion: number;
  readonly tokenExpiresAt: Date | null;
}

type ConnectorRefreshPublication = Pick<
  BuiltinConnectorCredentialConnection,
  | "connectorId"
  | "connectorSlug"
  | "runtimeMethod"
  | "stateRevision"
  | "storageVersion"
>;

export type BuiltinConnectorCredentialConnectionResult =
  | { readonly kind: "missing" }
  | { readonly kind: "unavailable" }
  | {
      readonly kind: "ok";
      readonly connection: BuiltinConnectorCredentialConnection;
    };

interface BuiltinConnectorStoredValueRef {
  readonly kind: "secret" | "variable";
  readonly name: string;
}

type PreparedConnectorRefreshOutput =
  | {
      readonly kind: "secret";
      readonly name: string;
      readonly encryptedValue: string;
    }
  | {
      readonly kind: "variable";
      readonly name: string;
      readonly value: string;
    };

export type BuiltinConnectorCredentialRefreshResult =
  | {
      readonly kind: "ok";
      readonly accessToken: string;
      readonly tokenExpiresAt: Date | null;
    }
  | {
      readonly kind:
        | "connection-changed"
        | "configuration-unavailable"
        | "invalid-output"
        | "missing-input"
        | "not-refreshable"
        | "provider-failed"
        | "reconnect-required";
      readonly providerStatus?: number;
    };

interface BuiltinConnectorCredentialRefreshArgs {
  readonly connection: BuiltinConnectorCredentialConnection;
  readonly featureSwitchContext?: FeatureSwitchContext;
  readonly orgId: string;
  readonly persist?: {
    readonly defaultExpiresInMs?: number;
    readonly markNeedsReconnectOnFailure?: boolean;
  };
  readonly runtimeEnvironmentName: string;
  readonly userId: string;
}

type BuiltinConnectorRefreshTokenAccess = Extract<
  ConnectorRuntimeMethod["method"]["access"],
  { readonly kind: "refresh-token" }
>;

interface TerminalOAuthRefreshFailure {
  readonly reconnectReason: ConnectorCredentialReconnectReason | null;
}

function parseOauthScopes(value: string | null): readonly string[] | null {
  return value === null ? null : oauthScopesSchema.parse(JSON.parse(value));
}

function builtinConnectorStoredValueRef(
  valueRef: string,
): BuiltinConnectorStoredValueRef {
  if (valueRef.startsWith("$secrets.")) {
    return {
      kind: "secret",
      name: valueRef.slice("$secrets.".length),
    };
  }
  if (valueRef.startsWith("$vars.")) {
    return {
      kind: "variable",
      name: valueRef.slice("$vars.".length),
    };
  }
  throw new Error("Invalid connector stored value reference");
}

export function builtinConnectorCredentialConnectionColumns() {
  return {
    authMethod: connectors.authMethod,
    automaticAuthType: connectors.automaticAuthType,
    connectorId: connectors.id,
    externalEmail: connectors.externalEmail,
    externalId: connectors.externalId,
    needsReconnect: connectors.needsReconnect,
    oauthClientId: connectors.oauthClientId,
    oauthScopes: connectors.oauthScopes,
    oauthGrantedScopes: connectors.oauthGrantedScopes,
    stateRevision: sql`${connectors.updatedAt}::text`.mapWith(pgTextDecoder),
    storageVersion: connectors.storageVersion,
    tokenExpiresAt: connectors.tokenExpiresAt,
  };
}

export function builtinConnectorCredentialConnectionReadPlan(args: {
  readonly connectorId: string;
  readonly connectorSlug: string;
  readonly orgId: string;
  readonly snapshot: ConnectorRuntimeAuthLookup;
  readonly userId: string;
}) {
  return {
    columns: builtinConnectorCredentialConnectionColumns(),
    condition: and(
      eq(connectors.id, args.connectorId),
      eq(connectors.orgId, args.orgId),
      eq(connectors.userId, args.userId),
      eq(connectors.connectorSlug, args.connectorSlug),
    ),
  };
}

export function builtinConnectorCredentialConnectionFromRow(
  args: {
    readonly connectorId: string;
    readonly connectorSlug: string;
    readonly orgId: string;
    readonly snapshot: ConnectorRuntimeAuthLookup;
    readonly userId: string;
  },
  row:
    | (Pick<
        typeof connectors.$inferSelect,
        | "authMethod"
        | "automaticAuthType"
        | "externalEmail"
        | "externalId"
        | "needsReconnect"
        | "oauthClientId"
        | "oauthScopes"
        | "oauthGrantedScopes"
        | "storageVersion"
        | "tokenExpiresAt"
      > & { readonly connectorId: string; readonly stateRevision: string })
    | undefined,
): BuiltinConnectorCredentialConnectionResult {
  if (!row) {
    return { kind: "missing" };
  }
  const accessResult = resolveBuiltinConnectorCredentialAccess({
    snapshot: args.snapshot,
    stored: {
      authMethodId: row.authMethod,
      automaticAuthType: row.automaticAuthType,
      connectorId: row.connectorId,
      connectorSlug: args.connectorSlug,
      orgId: args.orgId,
      storageVersion: row.storageVersion,
      userId: args.userId,
    },
  });
  if (accessResult.kind !== "ok") {
    return { kind: "unavailable" };
  }
  const { access } = accessResult;
  return {
    kind: "ok",
    connection: {
      access,
      connectorId: row.connectorId,
      connectorSlug: args.connectorSlug,
      externalEmail: row.externalEmail,
      externalId: row.externalId,
      needsReconnect: row.needsReconnect,
      oauthClientId: row.oauthClientId,
      oauthRequestedScopes:
        args.connectorSlug === "microsoft-365"
          ? (parseOauthScopes(row.oauthScopes) ?? undefined)
          : undefined,
      oauthScopes: parseOauthScopes(row.oauthGrantedScopes),
      runtimeMethod: access.runtimeMethod,
      stateRevision: row.stateRevision,
      storageVersion: access.storageVersion,
      tokenExpiresAt: row.tokenExpiresAt,
    },
  };
}

export function builtinConnectorCredentialRuntimeValueRef(
  connection: BuiltinConnectorCredentialConnection,
  environmentName: string,
): string | null {
  const access = connection.runtimeMethod.method.access;
  if (access.kind === "none" || access.kind === "automatic") {
    return null;
  }
  const binding = access.envBindings[environmentName];
  if (binding === undefined) {
    return null;
  }
  return typeof binding === "string" ? binding : binding.valueRef;
}

export function builtinConnectorCredentialValuesReadPlan(args: {
  readonly connection: BuiltinConnectorCredentialConnection;
  readonly featureSwitchContext?: FeatureSwitchContext;
  readonly connectorUpdatedAt?: string;
  readonly valueRefs: readonly string[];
}) {
  const refs = args.valueRefs.map(builtinConnectorStoredValueRef);
  const secretNames = refs.flatMap((ref) => {
    return ref.kind === "secret" ? [ref.name] : [];
  });
  const variableNames = refs.flatMap((ref) => {
    return ref.kind === "variable" ? [ref.name] : [];
  });
  if (secretNames.length === 0 && variableNames.length === 0) {
    return null;
  }
  // Google user connections can change clients during reconnect. Keep the token and the
  // client selected by the caller on the same account revision.
  const connectorUpdatedAt = isGoogleUserConnector(
    args.connection.connectorSlug,
  )
    ? args.connection.stateRevision
    : args.connectorUpdatedAt;
  const readGroup = {
    access: args.connection.access,
    ...(connectorUpdatedAt === undefined ? {} : { connectorUpdatedAt }),
  };
  return {
    secretColumns: {
      kind: sql`'secret'`.mapWith(pgTextDecoder).as("kind"),
      name: secrets.name,
      value: secrets.encryptedValue,
    },
    variableColumns: {
      kind: sql`'variable'`.mapWith(pgTextDecoder).as("kind"),
      name: variables.name,
      value: variables.value,
    },
    secretCondition: builtinConnectorCredentialSecretReadCondition({
      groups: [{ ...readGroup, names: secretNames }],
    }),
    variableCondition: builtinConnectorCredentialVariableReadCondition({
      groups: [{ ...readGroup, names: variableNames }],
    }),
  };
}

export async function builtinConnectorCredentialValuesFromRows(
  args: {
    readonly connection: BuiltinConnectorCredentialConnection;
    readonly featureSwitchContext?: FeatureSwitchContext;
    readonly valueRefs: readonly string[];
  },
  rows: readonly {
    readonly kind: string;
    readonly name: string;
    readonly value: string;
  }[],
): Promise<ReadonlyMap<string, string>> {
  const values = new Map<string, string>();
  for (const row of rows) {
    switch (row.kind) {
      case "secret": {
        values.set(
          `$secrets.${row.name}`,
          await decryptStoredSecretValue(row.value, args.featureSwitchContext),
        );
        break;
      }
      case "variable": {
        values.set(`$vars.${row.name}`, row.value);
        break;
      }
      default: {
        throw new Error("Invalid connector credential value kind");
      }
    }
  }
  return values;
}

function refreshTokenExpiresAt(
  expiresIn: number | undefined,
  defaultExpiresInMs: number | undefined,
): Date | null {
  if (expiresIn !== undefined) {
    return new Date(nowDate().getTime() + expiresIn * 1000);
  }
  return defaultExpiresInMs === undefined
    ? null
    : new Date(nowDate().getTime() + defaultExpiresInMs);
}

async function prepareConnectorRefreshOutputs(
  args: {
    readonly access: BuiltinConnectorRefreshTokenAccess;
    readonly featureSwitchContext?: FeatureSwitchContext;
    readonly outputs: Readonly<Record<string, string | undefined>>;
  },
  signal: AbortSignal,
): Promise<readonly PreparedConnectorRefreshOutput[]> {
  const prepared: PreparedConnectorRefreshOutput[] = [];
  for (const [outputName, value] of Object.entries(args.outputs)) {
    if (value === undefined) {
      continue;
    }
    const valueRef = args.access.outputs[outputName];
    if (valueRef === undefined) {
      throw new Error("Connector refresh returned an undeclared output");
    }
    const target = builtinConnectorStoredValueRef(valueRef);
    prepared.push(
      target.kind === "secret"
        ? {
            kind: "secret",
            name: target.name,
            encryptedValue: await encryptStoredSecretValue(
              value,
              args.featureSwitchContext,
            ),
          }
        : { kind: "variable", name: target.name, value },
    );
    signal.throwIfAborted();
  }
  return prepared;
}

function connectorRefreshRevisionCondition(args: {
  readonly connection: ConnectorRefreshPublication;
  readonly orgId: string;
  readonly userId: string;
}) {
  return and(
    eq(connectors.id, args.connection.connectorId),
    eq(connectors.orgId, args.orgId),
    eq(connectors.userId, args.userId),
    eq(connectors.connectorSlug, args.connection.connectorSlug),
    eq(connectors.authMethod, args.connection.runtimeMethod.authMethodId),
    eq(connectors.storageVersion, args.connection.storageVersion),
    eq(sql`${connectors.updatedAt}::text`, args.connection.stateRevision),
  );
}

interface ConnectorRefreshWriteGroup {
  readonly kind: "secret" | "variable";
  readonly name: string;
  readonly description: string | null;
  value: string;
  updatedAt: Date;
  multiplicity: number;
}

type ConnectorRefreshStorageFailure =
  | {
      readonly kind: "declaration";
      readonly ordinal: number;
      readonly error: Error;
    }
  | { readonly kind: "native-text"; readonly hex: string };

/** Plan only after all encryption, retaining logical failures before folding aliases. */
function planConnectorRefreshStorage(args: {
  readonly connection: ConnectorRefreshPublication;
  readonly orgId: string;
  readonly userId: string;
  readonly prepared: readonly PreparedConnectorRefreshOutput[];
}) {
  const storage = args.connection.runtimeMethod.method.storage;
  const groups: ConnectorRefreshWriteGroup[] = [];
  const byKind = {
    secret: new Map<string, ConnectorRefreshWriteGroup>(),
    variable: new Map<string, ConnectorRefreshWriteGroup>(),
  };
  let failure: ConnectorRefreshStorageFailure | undefined;
  for (const [ordinal, output] of args.prepared.entries()) {
    const identity = {
      connectorId: args.connection.connectorId,
      storage,
      name: output.name,
      orgId: args.orgId,
      userId: args.userId,
    };
    const declared = (
      output.kind === "secret" ? storage.secrets : storage.variables
    ).includes(output.name);
    if (!declared) {
      // Retain the original declaration Error, rather than throwing before the parent.
      failure = {
        kind: "declaration",
        ordinal,
        error: new Error(
          `Connector auth method does not declare ${output.kind} ${output.name}`,
        ),
      };
      break;
    }
    // The ordinary writers own insertion metadata and each logical application sample.
    const logical =
      output.kind === "secret"
        ? connectorOwnedSecretWrite({
            ...identity,
            description: `Connector token output for ${args.connection.connectorSlug}: ${output.name}`,
            encryptedValue: output.encryptedValue,
          })
        : connectorOwnedVariableWrite({
            ...identity,
            description: null,
            value: output.value,
          });
    if (output.kind === "variable" && output.value.includes("\u0000")) {
      // Raw NUL must not reach Bind before the actual parent-zero branch can suppress it.
      failure = {
        kind: "native-text",
        hex: Buffer.from(output.value, "utf8").toString("hex"),
      };
      break;
    }
    const value =
      output.kind === "secret" ? output.encryptedValue : output.value;
    const previous = byKind[output.kind].get(output.name);
    if (previous) {
      previous.value = value;
      previous.updatedAt = logical.conflict.set.updatedAt;
      previous.multiplicity += 1;
    } else {
      const group: ConnectorRefreshWriteGroup = {
        kind: output.kind,
        name: output.name,
        description: logical.values.description,
        value,
        updatedAt: logical.conflict.set.updatedAt,
        multiplicity: 1,
      };
      groups.push(group);
      byKind[output.kind].set(output.name, group);
    }
  }
  return { groups, failure };
}

/** Partial INSERT SELECT keeps native UUID/creation/singleton audit defaults. */
function connectorRefreshChildSql(
  group: ConnectorRefreshWriteGroup,
  index: number,
): SQL {
  const table = group.kind === "secret" ? secrets : variables;
  const valueColumn =
    group.kind === "secret" ? secrets.encryptedValue : variables.value;
  const name = sql.identifier(table.name.name);
  const value = sql.identifier(valueColumn.name);
  const description = sql.identifier(table.description.name);
  const type = sql.identifier(table.type.name);
  const connectorId = sql.identifier(table.connectorId.name);
  const orgId = sql.identifier(table.orgId.name);
  const userId = sql.identifier(table.userId.name);
  const updatedAt = sql.identifier(table.updatedAt.name);
  const id = sql.identifier(table.id.name);
  const write = sql.identifier(`w${index}`);
  const receipt = sql.identifier(`r${index + 1}`);
  const predecessor = sql.identifier(`r${index}`);
  const auditColumn =
    group.multiplicity > 1 ? sql`, ${updatedAt}` : sql.empty();
  const auditValue =
    group.multiplicity > 1
      ? sql`, ${sql.param(group.updatedAt, table.updatedAt)}::timestamp`
      : sql.empty();
  return sql`${write} AS (
    INSERT INTO ${table} (${name}, ${value}, ${description}, ${type}, ${connectorId}, ${orgId}, ${userId}${auditColumn})
    SELECT ${sql.param(group.name, table.name)}, ${sql.param(group.value, valueColumn)},
      ${sql.param(group.description, table.description)}, 'connector',
      parent.id, parent.org_id, parent.user_id${auditValue}
    FROM parent CROSS JOIN ${predecessor}
    WHERE ${eq(sql`${predecessor}.n`, sql`1`)}
    ON CONFLICT (${connectorId}, ${name}) WHERE ${isNotNull(connectorId)}
    DO UPDATE SET ${value} = EXCLUDED.${value},
      ${updatedAt} = ${sql.param(group.updatedAt, table.updatedAt)}::timestamp
    RETURNING ${id}, ${connectorId}, ${orgId}, ${userId}, ${name}, ${type}
  ), ${receipt} AS MATERIALIZED (SELECT ${count()}::int AS n FROM ${write})`;
}

function connectorRefreshReceipts(
  groups: readonly ConnectorRefreshWriteGroup[],
  failure: ConnectorRefreshStorageFailure | undefined,
) {
  const errors = new Map<string, Error>();
  const missingBranches = groups.map((group, index) => {
    const marker = `TX0082_MISS_${index}`;
    errors.set(
      `invalid input syntax for type integer: "${marker}"`,
      new Error(
        `Connector ${group.kind} ${group.name} is owned by another row`,
      ),
    );
    return sql`WHEN ${ne(sql`${sql.identifier(`r${index + 1}`)}.n`, sql`1`)} THEN ${marker}`;
  });
  let finalOutcome = sql`'0'`;
  if (failure?.kind === "declaration") {
    const marker = `TX0082_DECL_${failure.ordinal}`;
    errors.set(
      `invalid input syntax for type integer: "${marker}"`,
      failure.error,
    );
    finalOutcome = sql`${marker}`;
  } else if (failure?.kind === "native-text") {
    // Actual RETURNING data prevents planning-time evaluation of the native 22021 failure.
    finalOutcome = sql`convert_from(decode(${failure.hex}::text || left(r0.parent_id, 0), 'hex'), 'UTF8')`;
  }
  const receipts = groups.map((_, index) => {
    return sql`${sql.identifier(`r${index + 1}`)}`;
  });
  const childCount =
    receipts.length === 0
      ? sql`0`
      : sql.join(
          receipts.map((receipt) => {
            return sql`${receipt}.n`;
          }),
          sql` + `,
        );
  return { errors, missingBranches, finalOutcome, receipts, childCount };
}

function connectorRefreshAssertionError(
  error: unknown,
  errors: ReadonlyMap<string, Error>,
): Error | undefined {
  // db.execute currently wraps the native pg error in DrizzleQueryError.cause.
  const native = error instanceof DrizzleQueryError ? error.cause : error;
  if (
    typeof native !== "object" ||
    native === null ||
    !("code" in native) ||
    native.code !== "22P02" ||
    !("message" in native) ||
    typeof native.message !== "string"
  ) {
    return undefined;
  }
  return errors.get(native.message);
}

export const persistConnectorRefresh$ = command(
  async (
    { set },
    args: {
      readonly connection: ConnectorRefreshPublication;
      readonly defaultExpiresInMs?: number;
      readonly featureSwitchContext?: FeatureSwitchContext;
      readonly orgId: string;
      readonly outputs: Readonly<Record<string, string | undefined>>;
      readonly scopes?: readonly string[];
      readonly userId: string;
      readonly expiresIn: number | undefined;
    },
    signal: AbortSignal,
  ): Promise<
    | { readonly kind: "ok"; readonly tokenExpiresAt: Date | null }
    | { readonly kind: "connection-changed" }
  > => {
    const access = args.connection.runtimeMethod.method.access;
    if (access.kind !== "refresh-token") {
      throw new Error("Connector credential is not refreshable");
    }
    const tokenExpiresAt = refreshTokenExpiresAt(
      args.expiresIn,
      args.defaultExpiresInMs,
    );
    // Encryption may call KMS, so it completes before storage planning and publication.
    const prepared = await prepareConnectorRefreshOutputs(
      {
        access,
        outputs: args.outputs,
        ...(args.featureSwitchContext === undefined
          ? {}
          : { featureSwitchContext: args.featureSwitchContext }),
      },
      signal,
    );
    const { groups, failure } = planConnectorRefreshStorage({
      connection: args.connection,
      orgId: args.orgId,
      userId: args.userId,
      prepared,
    });
    const db = set(writeDb$);
    const parentUpdate = db
      .update(connectors)
      .set({
        ...(args.scopes === undefined
          ? {}
          : { oauthGrantedScopes: JSON.stringify(args.scopes) }),
        tokenExpiresAt,
        needsReconnect: false,
        reconnectReason: null,
        updatedAt: sql`clock_timestamp()`,
      })
      .where(connectorRefreshRevisionCondition(args))
      .returning({
        streamSeq: connectorMutation().as("stream_seq"),
        id: connectors.id,
        orgId: connectors.orgId,
        userId: connectors.userId,
        auditEventId: connectorAccountAuditSql(
          "account.credentials_refreshed",
        ).as("audit_event_id"),
      });
    const stages = groups.map(connectorRefreshChildSql);
    const { errors, missingBranches, finalOutcome, receipts, childCount } =
      connectorRefreshReceipts(groups, failure);
    const statement = sql`WITH parent AS (${parentUpdate.getSQL()}),
      r0 AS MATERIALIZED (SELECT ${count()}::int AS n, ${min(sql`id::text`)} AS parent_id FROM parent)
      ${stages.length === 0 ? sql.empty() : sql`, ${sql.join(stages, sql`, `)}`}
      SELECT r0.n AS parent_count, (${childCount})::int AS child_count,
        (CASE WHEN ${eq(sql`r0.n`, sql`0`)} THEN '0'
          ${sql.join(missingBranches, sql` `)} ELSE ${finalOutcome} END)::integer AS assertion
      FROM r0 ${sql.join(
        receipts.map((receipt) => {
          return sql`CROSS JOIN ${receipt}`;
        }),
        sql` `,
      )}`;
    const receiptSchema = object({
      parent_count: union([literal(0), literal(1)]),
      child_count: int().min(0).max(groups.length),
      assertion: literal(0),
    }).strict();
    // Invoke both local scopes here: no query-executing closure or handle leaves the owner.
    // Decode/translate before the original final Abort observation, including on parent zero.
    const persisted = await (async () => {
      const execution = await settleIncludingAbort(
        (async () => {
          return parseRawRows(receiptSchema, await db.execute(statement));
        })(),
      );
      if (!execution.ok) {
        throw (
          connectorRefreshAssertionError(execution.error, errors) ??
          execution.error
        );
      }
      const [receipt] = execution.value;
      if (
        execution.value.length !== 1 ||
        receipt === undefined ||
        (receipt.parent_count === 0
          ? receipt.child_count !== 0
          : receipt.child_count !== groups.length)
      ) {
        throw new Error("Invalid connector refresh publication receipt");
      }
      return receipt.parent_count === 1;
    })();
    signal.throwIfAborted();
    return persisted
      ? { kind: "ok", tokenExpiresAt }
      : { kind: "connection-changed" };
  },
);

export const markConnectorCredentialNeedsReconnectAfterRefreshFailure$ =
  command(
    async (
      { set },
      args: {
        readonly connection: ConnectorRefreshPublication;
        readonly orgId: string;
        readonly reconnectReason: ConnectorCredentialReconnectReason | null;
        readonly userId: string;
      },
      signal: AbortSignal,
    ): Promise<boolean> => {
      signal.throwIfAborted();
      const [row] = await set(writeDb$)
        .update(connectors)
        .set({
          needsReconnect: true,
          reconnectReason: args.reconnectReason,
          updatedAt: sql`clock_timestamp()`,
        })
        .where(connectorRefreshRevisionCondition(args))
        .returning({
          streamSeq: connectorMutation().as("stream_seq"),
          id: connectors.id,
          auditEventId: connectorAccountAuditSql("account.reconnect_required", {
            details: auditDetailsSql({ reason: args.reconnectReason }),
          }).as("audit_event_id"),
        });
      signal.throwIfAborted();
      return row !== undefined;
    },
  );

function terminalOAuthRefreshFailure(
  error: unknown,
): TerminalOAuthRefreshFailure | null {
  if (
    !isOAuthProviderHttpError(error) ||
    error.oauthError !== "invalid_grant"
  ) {
    return null;
  }
  if (error.oauthErrorSubtype === "invalid_rapt") {
    return { reconnectReason: "provider_session_expired" };
  }
  return {
    reconnectReason: error.oauthErrorSubtype
      ? null
      : "authorization_expired_or_revoked",
  };
}

const terminalConnectorCredentialRefreshFailure$ = command(
  async (
    { set },
    args: BuiltinConnectorCredentialRefreshArgs,
    error: unknown,
    signal: AbortSignal,
  ): Promise<BuiltinConnectorCredentialRefreshResult | null> => {
    const terminalFailure = terminalOAuthRefreshFailure(error);
    if (terminalFailure === null) {
      return null;
    }
    if (!args.persist) {
      return { kind: "reconnect-required" };
    }
    const updated = await set(
      markConnectorCredentialNeedsReconnectAfterRefreshFailure$,
      {
        connection: args.connection,
        orgId: args.orgId,
        reconnectReason: terminalFailure.reconnectReason,
        userId: args.userId,
      },
      signal,
    );
    return { kind: updated ? "reconnect-required" : "connection-changed" };
  },
);

const connectorCredentialRefreshFailure$ = command(
  async (
    { set },
    args: BuiltinConnectorCredentialRefreshArgs,
    kind: "invalid-output" | "missing-input" | "provider-failed",
    signal: AbortSignal,
  ): Promise<BuiltinConnectorCredentialRefreshResult> => {
    if (
      kind !== "invalid-output" &&
      args.persist?.markNeedsReconnectOnFailure === true
    ) {
      const updated = await set(
        markConnectorCredentialNeedsReconnectAfterRefreshFailure$,
        {
          connection: args.connection,
          orgId: args.orgId,
          reconnectReason: null,
          userId: args.userId,
        },
        signal,
      );
      if (!updated) {
        return { kind: "connection-changed" };
      }
    }
    return { kind };
  },
);

const loadConnectorRefreshInputs$ = command(
  async (
    { set },
    args: BuiltinConnectorCredentialRefreshArgs,
    access: BuiltinConnectorRefreshTokenAccess,
    signal: AbortSignal,
  ): Promise<Readonly<Record<string, string>> | null> => {
    const inputValues = await set(
      loadBuiltinConnectorCredentialValues$,
      {
        connection: args.connection,
        valueRefs: Object.values(access.inputs),
        ...(args.persist
          ? { connectorUpdatedAt: args.connection.stateRevision }
          : {}),
        ...(args.featureSwitchContext === undefined
          ? {}
          : { featureSwitchContext: args.featureSwitchContext }),
      },
      signal,
    );
    const inputs: Record<string, string> = {};
    for (const [inputName, valueRef] of Object.entries(access.inputs)) {
      const value = inputValues.get(valueRef);
      if (value === undefined) {
        return null;
      }
      inputs[inputName] = value;
    }
    return inputs;
  },
);

function connectorRefreshAccessToken(args: {
  readonly access: BuiltinConnectorRefreshTokenAccess;
  readonly connection: BuiltinConnectorCredentialConnection;
  readonly outputs: Readonly<Record<string, string | undefined>>;
  readonly runtimeEnvironmentName: string;
}): string | null {
  const accessTokenValueRef = builtinConnectorCredentialRuntimeValueRef(
    args.connection,
    args.runtimeEnvironmentName,
  );
  if (accessTokenValueRef === null) {
    return null;
  }
  const accessTokenOutputName = Object.entries(args.access.outputs).find(
    ([, valueRef]) => {
      return valueRef === accessTokenValueRef;
    },
  )?.[0];
  return accessTokenOutputName === undefined
    ? null
    : (args.outputs[accessTokenOutputName] ?? null);
}

export const refreshBuiltinConnectorCredentialAccess$ = command(
  async (
    { set },
    args: BuiltinConnectorCredentialRefreshArgs,
    signal: AbortSignal,
  ): Promise<BuiltinConnectorCredentialRefreshResult> => {
    const { runtimeMethod, storageVersion, oauthClientId } = args.connection;
    if (storageVersion !== runtimeMethod.method.storage.version) {
      return { kind: "connection-changed" };
    }
    const { access } = runtimeMethod.method;
    if (access.kind !== "refresh-token") {
      return { kind: "not-refreshable" };
    }
    const authClient = resolveConnectorOAuthClient(runtimeMethod, {
      oauthClientId,
    });
    if (runtimeMethod.method.client && !authClient) {
      return { kind: "configuration-unavailable" };
    }
    const inputs = await set(loadConnectorRefreshInputs$, args, access, signal);
    if (inputs === null) {
      return await set(
        connectorCredentialRefreshFailure$,
        args,
        "missing-input",
        signal,
      );
    }
    const refreshed = await settleIncludingAbort(
      refreshConnectorAuthProviderAccessTokenWithMethod(
        {
          oauthSettings: connectorOAuthSettings(),
          requestedScopes: args.connection.oauthRequestedScopes,
          connectorSlug: runtimeMethod.connectorSlug,
          authMethodId: runtimeMethod.authMethodId,
          method: runtimeMethod.method,
          ...(authClient === undefined ? {} : { authClient }),
          inputs,
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    if (!refreshed.ok) {
      if (refreshed.error instanceof ProviderConfigurationError) {
        return { kind: "configuration-unavailable" };
      }
      const terminalFailure = await set(
        terminalConnectorCredentialRefreshFailure$,
        args,
        refreshed.error,
        signal,
      );
      if (terminalFailure !== null) {
        return terminalFailure;
      }
      // A reconnect-required failure is already visible as persisted connection
      // state; only an upstream provider failure writes one warn.
      log.warn("Connector credential refresh failed", {
        connectorSlug: args.connection.connectorSlug,
        authMethodId: runtimeMethod.authMethodId,
        orgId: args.orgId,
        userId: args.userId,
        ...(isFetchNetworkError(refreshed.error)
          ? { failureKind: "network" }
          : oauthFailureDiagnostics(refreshed.error)),
      });
      const failure = isTransientOAuthRefreshFailure(refreshed.error)
        ? { kind: "provider-failed" as const }
        : await set(
            connectorCredentialRefreshFailure$,
            args,
            "provider-failed",
            signal,
          );
      return failure.kind === "provider-failed" &&
        isProviderHttpError(refreshed.error)
        ? { ...failure, providerStatus: refreshed.error.status }
        : failure;
    }
    const accessToken = connectorRefreshAccessToken({
      access,
      connection: args.connection,
      outputs: refreshed.value.outputs,
      runtimeEnvironmentName: args.runtimeEnvironmentName,
    });
    if (accessToken === null) {
      return await set(
        connectorCredentialRefreshFailure$,
        args,
        "invalid-output",
        signal,
      );
    }
    const persisted = args.persist
      ? await set(
          persistConnectorRefresh$,
          {
            connection: args.connection,
            orgId: args.orgId,
            outputs: refreshed.value.outputs,
            userId: args.userId,
            expiresIn: refreshed.value.expiresIn,
            ...(refreshed.value.scopes === undefined
              ? {}
              : { scopes: refreshed.value.scopes }),
            ...(args.persist.defaultExpiresInMs === undefined
              ? {}
              : { defaultExpiresInMs: args.persist.defaultExpiresInMs }),
          },
          signal,
        )
      : {
          kind: "ok" as const,
          tokenExpiresAt: refreshTokenExpiresAt(
            refreshed.value.expiresIn,
            undefined,
          ),
        };
    if (persisted.kind === "connection-changed") {
      return persisted;
    }
    return {
      kind: "ok",
      accessToken,
      tokenExpiresAt: persisted.tokenExpiresAt,
    };
  },
);

export const loadBuiltinConnectorCredentialConnection$ = command(
  async (
    { get },
    args: Parameters<typeof builtinConnectorCredentialConnectionReadPlan>[0],
  ): Promise<BuiltinConnectorCredentialConnectionResult> => {
    const plan = builtinConnectorCredentialConnectionReadPlan(args);
    const [row] = await get(db$)
      .select(plan.columns)
      .from(connectors)
      .where(plan.condition)
      .limit(1);
    return builtinConnectorCredentialConnectionFromRow(args, row);
  },
);
export const loadBuiltinConnectorCredentialValues$ = command(
  async (
    { get },
    args: Parameters<typeof builtinConnectorCredentialValuesReadPlan>[0],
    signal: AbortSignal,
  ): Promise<ReadonlyMap<string, string>> => {
    const plan = builtinConnectorCredentialValuesReadPlan(args);
    if (plan === null) {
      return new Map();
    }
    const db = get(db$);
    const rows = await db
      .select(plan.secretColumns)
      .from(secrets)
      .where(plan.secretCondition)
      .unionAll(
        db
          .select(plan.variableColumns)
          .from(variables)
          .where(plan.variableCondition),
      );
    signal.throwIfAborted();
    const values = await builtinConnectorCredentialValuesFromRows(args, rows);
    signal.throwIfAborted();
    return values;
  },
);
