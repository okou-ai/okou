import { reconcileAccountBoundAutomationWatches$ } from "./automation-event-watch-lifecycle.service";
import { auditEventPayloadSql } from "./audit-event-sql";
import { connectorConnectionPrincipalValue } from "./connector-account-mutation.service";
import { connectEmailFromMailAccount$ } from "./email-connection.service";
import {
  builtinDeletionSqlResultSchema,
  deletionProjectionPreparationRead,
  deletionPreparedProjections,
  deletionPreparedRevocations,
  type BuiltinConnectorDeletionContext,
} from "./connector-account-deletion-queries";
import { randomUUID } from "node:crypto";
import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import { isOneClickConnectorGrantKind } from "@okouai/api-contracts/contracts/connector-catalog";
import {
  connectorSlugSchema,
  type ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import type {
  BuiltinConnectorListResponse,
  BuiltinConnectorResponse,
  ScopeDiffResponse,
} from "@okouai/api-contracts/contracts/connector-schemas";
import type { BuiltinConnectorSearchItem } from "@okouai/api-contracts/contracts/connectors";
import { revokeConnectorAuthMethodAccessTokenWithMethod } from "@okouai/connectors/auth-providers";
import {
  connectorAuthMethodGrantMetadata,
  connectorAuthMethodOwnedSecretNames,
  connectorAuthMethodRuntimeMetadata,
  connectorAuthMethodScopeDiff,
  type ConnectorOutputTarget,
} from "@okouai/connectors/connector-auth-method";
import type { ConnectorAuthMethodRuntimeConfig } from "@okouai/connectors/connector-config";
import {
  getAllFeatureStates,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { connectors } from "@okouai/db/runtime/connector";
import { command, computed, type Computed } from "ccstate";
import { and, eq, isNotNull, sql, type SQL } from "drizzle-orm";
import { array, literal, object, string } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { contextProjectionSchema } from "./context-rowset";
import {
  builtinManualGrantPublicationSql,
  builtinNoAuthPublicationSql,
} from "./builtin-manual-grant-publication";

import { pgTextDecoder } from "../../lib/db-structured-result";
import { optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { createImmutableConnectorRuntimeSelection } from "./connector-catalog-entries.service";
import { nowDate, nowDateSql } from "../../lib/time";
import { db$, writeDb$, type ReadonlyDb } from "../external/db";
import { bestEffort, settle, settleIncludingAbort } from "../utils";
import {
  prepareBuiltinTokenRevoke,
  builtinTokenRevokeFromRows,
  builtinConnectorTokenRevokeReadPlan,
  resolveStoredBuiltinConnectorRuntimeMethod,
} from "./builtin-connector-credential-access.service";
import {
  connectorAccountFieldKeys,
  type PreparedConnectorAccountDeletion,
} from "./connector-account-lifecycle.service";
import {
  builtinAccountStatus,
  builtinAccountCredential,
} from "./connector-account-setup";
import { connectorAccountReconciliationIdentity as connectionIdentity } from "./connector-account-state.service";
import { normalizeManualGrantSubmittedValuesWithMethod } from "./connector-catalog-form-fields.service";
import {
  connectorCatalogSearchFromSnapshot,
  loadAcceptedSearchConnectorCatalogSnapshot$,
} from "./connector-catalog-external-reader.service";
import { isConnectorCatalogUnavailableError } from "./connector-catalog-reader.service";
import type {
  ConnectorRuntimeMethod,
  ConnectorRuntimeLookup,
  ConnectorRuntimeSelection,
} from "./connector-catalog-runtime.service";
import {
  connectorCatalogCurrentWhere,
  connectorRuntimeSlugSelectionFromRows,
  connectorRuntimeSlugSelectionReadPlan,
} from "./connector-catalog-slug-source.service";
import { publishBuiltinConnectorInvalidationAfterCommit } from "./connector-client-invalidation.service";
import {
  resolveConnectorConnectionMutation$,
  type ConnectorConnectionMutationArgs,
  type ConnectorConnectionMutationResolution,
  type StoredConnectorConnectionRow as StoredConnectorRow,
  connectorConnectionMetadataWritePlan as connectionMetadataWritePlan,
  connectorConnectionSelection as connectionSelection,
  type ConnectorConnectionWriteArgs,
} from "./connector-connection-write.service";
import {
  type PreparedBuiltinConnectorTokenState,
  manualGrantConnectionMetadata,
  manualGrantCredentialArgs,
} from "./connector-credential-storage-write.service";
import {
  decryptStoredSecretValue,
  encryptStoredSecretValue,
} from "./crypto.utils";
import {
  userFeatureSwitchContext,
  userFeatureSwitchOverrides,
} from "./feature-switches.service";
import {
  prepareGoogleCalendarWatchStopForConnector$,
  stopPreparedGoogleCalendarWatches,
  type PendingGoogleCalendarWatchStop,
} from "./google-calendar-automation-watch.service";

import {
  prepareGoogleFormsWatchStopForConnector$,
  stopPreparedGoogleFormsWatches,
  type PendingGoogleFormsWatchStop,
} from "./google-forms-automation-watch.service";

import {
  deletePreparedGoogleMeetSubscriptionIfUnadopted$,
  prepareGoogleMeetSubscriptionDeleteForConnector$,
  type PendingGoogleMeetSubscriptionDelete,
} from "./google-meet-automation-watch.service";

import { workflowAutomationOwnerProjectionReadPlan } from "./workflow-automation-account-projection.service";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { builtinTokenConnectionPublicationSql } from "./builtin-token-connection-publication";
import { tokenConnectionWalletClauses } from "./connector-publication-wallet";
import type { TokenAutomationProjection } from "./builtin-token-connection-projection";
import { safeSqlStateCode } from "../../lib/pg-errors";

const log = logger("api:connector-data");
const oauthScopesSchema = array(string());
const DEFAULT_ACCESS_TOKEN_EXPIRES_IN_SECS = 15 * 60;
interface ExternalUserInfo {
  readonly id: string;
  readonly identityNamespace?: string;
  readonly username: string | null;
  readonly email: string | null;
}

interface PreparedManualGrantField {
  readonly name: string;
  readonly value: string;
}

interface BuiltinConnectorTokenOutputMetadata {
  readonly outputTargets: Readonly<Record<string, ConnectorOutputTarget>>;
  readonly requiredOutputNames: readonly string[];
  readonly requiredExtraSecretNames: readonly string[];
  readonly isRefreshable: boolean;
}

type BuiltinConnectorTokenOutputValues = Readonly<
  Record<string, string | null | undefined>
>;

interface PreparedManualGrantConnect {
  readonly secretValues: readonly PreparedManualGrantField[];
  readonly variableValues: readonly PreparedManualGrantField[];
  readonly configuredSecretNames: readonly string[];
  readonly configuredVariableNames: readonly string[];
}
type PreparedManualGrantConnectResult =
  | {
      readonly ok: true;
      readonly prepared: PreparedManualGrantConnect;
    }
  | {
      readonly ok: false;
      readonly message: string;
    };
type ConnectManualGrantConnectorResult =
  | {
      readonly status: "connected";
      readonly connector: BuiltinConnectorResponse;
    }
  | {
      readonly status: "invalid";
      readonly message: string;
    }
  | ConnectorConnectionMutationFailure;

type ConnectNoAuthConnectorResult =
  | {
      readonly status: "connected";
      readonly connector: BuiltinConnectorResponse;
    }
  | ConnectorConnectionMutationFailure;
type ConnectorConnectionMutationFailure =
  | {
      readonly status: "accountNotFound";
    }
  | {
      readonly status: "accountAmbiguous";
    }
  | {
      readonly status: "siblingDisabled";
    };

type ConnectorConnectionWriteFailureStatus =
  ConnectorConnectionMutationFailure["status"] | "identityMismatch";

export function connectorConnectionWriteFailureMessage(
  status: ConnectorConnectionWriteFailureStatus,
): string {
  switch (status) {
    case "accountNotFound": {
      return "Connector account not found";
    }
    case "identityMismatch": {
      return "Authorized account does not match the connector account";
    }
    case "accountAmbiguous": {
      return "Multiple connector accounts require an exact choice";
    }
    case "siblingDisabled": {
      return "This connector does not support additional accounts";
    }
  }
}
export function connectorConnectionWriteRejection(
  status: ConnectorConnectionWriteFailureStatus,
): {
  readonly ok: false;
  readonly message: string;
} {
  return { ok: false, message: connectorConnectionWriteFailureMessage(status) };
}
function connectorConnectionMutationFailure(
  resolution: Exclude<
    ConnectorConnectionMutationResolution,
    {
      readonly kind: "ready";
    }
  >,
): ConnectorConnectionMutationFailure {
  switch (resolution.kind) {
    case "missing": {
      return { status: "accountNotFound" };
    }
    case "ambiguous": {
      return { status: "accountAmbiguous" };
    }
    case "sibling-disabled": {
      return { status: "siblingDisabled" };
    }
  }
}

interface EncryptedManualGrantSecret {
  readonly name: string;
  readonly encryptedValue: string;
}

type EncryptedBuiltinConnectorTokenSecret =
  PreparedBuiltinConnectorTokenState["secrets"][number];

type PreparedBuiltinConnectorTokenVariable =
  PreparedBuiltinConnectorTokenState["variables"][number];

interface BuiltinConnectorTokenOutputRequirements {
  readonly requiredOutputNames: readonly string[];
  readonly requiredExtraSecretNames: readonly string[];
}

interface BuiltinConnectorWithRuntimeMethod {
  readonly response: BuiltinConnectorResponse;
  readonly runtimeMethod: ConnectorRuntimeMethod;
  readonly oauthRequestedScopes: readonly string[] | null;
}

type PendingBuiltinConnectorTokenRevoke = {
  readonly runtimeMethod: ConnectorRuntimeMethod;
  readonly encryptedInputs: Readonly<Record<string, string>>;
  readonly featureSwitchContext: FeatureSwitchContext;
};

async function readConnectorRuntimeSlugSnapshot(
  db: ReadonlyDb,
  connectorSlugs: readonly ConnectorSlug[],
): Promise<ConnectorRuntimeSelection> {
  const plan = connectorRuntimeSlugSelectionReadPlan({ connectorSlugs });
  const rows = await db
    .select(plan.columns)
    .from(connectorCatalog)
    .leftJoin(connectorCatalogEntries, plan.join)
    .where(connectorCatalogCurrentWhere());
  return connectorRuntimeSlugSelectionFromRows(plan.selection, rows);
}

async function settleConnectorCatalogSnapshot(
  promise: Promise<ConnectorRuntimeSelection>,
  signal?: AbortSignal,
): Promise<ConnectorRuntimeSelection | null> {
  const result = await settle(promise, signal);
  signal?.throwIfAborted();
  if (result.ok) {
    return result.value;
  }
  if (!isConnectorCatalogUnavailableError(result.error)) {
    throw result.error;
  }
  log.warn("Connector catalog unavailable while resolving stored connectors", {
    error: result.error,
  });
  return null;
}

/**
 * External catalog availability must not turn persisted connector reads or
 * local cleanup into server failures. Callers use a missing snapshot to skip
 * runtime-dependent presentation and provider revocation only.
 */
export const readStoredBuiltinConnectorRuntimeSnapshot$ = command(
  async (
    { get },
    connectorSlugs: readonly ConnectorSlug[],
    // Account deletion retains its enclosing post-read cancellation check
    // by omitting this optional signal.
    signal?: AbortSignal,
  ): Promise<ConnectorRuntimeSelection | null> => {
    return await settleConnectorCatalogSnapshot(
      readConnectorRuntimeSlugSnapshot(get(db$), connectorSlugs),
      signal,
    );
  },
);

function parseOauthScopes(value: string | null): string[] | null {
  return value ? oauthScopesSchema.parse(JSON.parse(value)) : null;
}

function storedBuiltinConnectorRowToResponse(
  row: StoredConnectorRow,
  runtimeMethod: ConnectorRuntimeMethod,
  now: Date,
  fieldKeys?: readonly string[],
): BuiltinConnectorResponse {
  const { connectionStatus, reconnectReason } =
    fieldKeys === undefined
      ? builtinAccountCredential(row, runtimeMethod, now).credential
      : builtinAccountStatus(row, runtimeMethod, now, new Set(fieldKeys));
  return {
    id: row.id,
    slug: runtimeMethod.connectorSlug,
    authMethod: runtimeMethod.authMethodId,
    externalId: row.externalId,
    externalUsername: row.externalUsername,
    externalEmail: row.externalEmail,
    oauthScopes: parseOauthScopes(row.oauthGrantedScopes),
    connectionStatus,
    reconnectReason,
    tokenExpiresAt: row.tokenExpiresAt?.toISOString() ?? null,
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
  };
}

function storedBuiltinConnectorRowWithRuntimeMethod(args: {
  readonly connectorSlug: string;
  readonly now: Date;
  readonly row: StoredConnectorRow;
  readonly snapshot: ConnectorRuntimeLookup;
  readonly fieldKeys?: readonly string[];
}): BuiltinConnectorWithRuntimeMethod | null {
  const runtimeMethod = resolveStoredBuiltinConnectorRuntimeMethod({
    snapshot: args.snapshot,
    stored: {
      connectorId: args.row.id,
      connectorSlug: args.connectorSlug,
      authMethodId: args.row.authMethod,
    },
  });
  if (runtimeMethod === undefined) {
    return null;
  }
  return {
    response: storedBuiltinConnectorRowToResponse(
      args.row,
      runtimeMethod,
      args.now,
      args.fieldKeys,
    ),
    runtimeMethod,
    oauthRequestedScopes: parseOauthScopes(args.row.oauthScopes),
  };
}

function sanitizeManualGrantValue(value: string): string {
  return value.replace(/\s+/gu, "");
}

/**
 * Normalize a host/domain field value to bare `host[:port]`.
 *
 * Strips the URL scheme, userinfo, path, query, fragment, and any trailing
 * slash, so a user can paste a full backend URL (e.g.
 * `https://my-project.example.app/`) into a field that is templated into a
 * firewall base URL's authority position (`https://${{ vars.X }}`), where the
 * firewall validator rejects values that introduce URL structure.
 */
function normalizeManualGrantHost(value: string): string {
  // Strip a leading scheme (e.g. "https://").
  let host = value.replace(/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//u, "");
  // Keep only the authority: drop path, query, and fragment.
  host = host.split(/[/?#]/u)[0] ?? host;
  // Drop userinfo ("user@host" -> "host").
  const atIndex = host.lastIndexOf("@");
  if (atIndex !== -1) {
    host = host.slice(atIndex + 1);
  }
  return host;
}

function formatManualGrantFieldList(names: readonly string[]): string {
  return [...names].sort().join(", ");
}

function throwCapturedAbort(error: unknown): void {
  if (error !== null) {
    throw error;
  }
}

async function finalizeConnectorStateChangeAfterCommit(
  args: {
    readonly userId: string;
    readonly connectorSlug: ConnectorSlug;
    readonly pendingTokenRevoke: PendingBuiltinConnectorTokenRevoke | null;
    readonly postCommitAbort: unknown;
  },
  signal: AbortSignal,
): Promise<void> {
  let postCommitAbort = args.postCommitAbort;
  if (args.pendingTokenRevoke) {
    const revoked = await settleIncludingAbort(
      revokePendingConnectorToken(
        {
          pending: args.pendingTokenRevoke,
        },
        signal,
      ),
    );
    if (!revoked.ok) {
      postCommitAbort ??= revoked.error;
    }
    if (signal.aborted) {
      postCommitAbort ??= signal.reason;
    }
  }

  await publishBuiltinConnectorInvalidationAfterCommit(
    {
      userId: args.userId,
      connectorSlug: args.connectorSlug,
      ...(postCommitAbort === null
        ? {}
        : { previouslyCapturedAbort: { reason: postCommitAbort } }),
    },
    signal,
  );
}
function prepareManualGrantConnect(
  runtimeMethod: ConnectorRuntimeMethod,
  values: Readonly<Record<string, string>>,
): PreparedManualGrantConnectResult {
  const normalizedValuesResult = normalizeManualGrantSubmittedValuesWithMethod({
    connectorSlug: runtimeMethod.connectorSlug,
    authMethodId: runtimeMethod.authMethodId,
    method: runtimeMethod.method,
    values,
  });
  if (!normalizedValuesResult.ok) {
    return {
      ok: false,
      message: normalizedValuesResult.message,
    };
  }
  const fields =
    runtimeMethod.method.grant.kind === "manual"
      ? runtimeMethod.method.grant.fields
      : null;
  if (!fields) {
    return {
      ok: false,
      message: `${runtimeMethod.connectorSlug} ${runtimeMethod.authMethodId} auth method does not use a manual grant`,
    };
  }
  const sanitizedValues = new Map<string, string>();
  for (const [name, value] of Object.entries(normalizedValuesResult.values)) {
    sanitizedValues.set(name, sanitizeManualGrantValue(value));
  }
  const secretValues: PreparedManualGrantField[] = [];
  const variableValues: PreparedManualGrantField[] = [];
  const configuredSecretNames: string[] = [];
  const configuredVariableNames: string[] = [];
  const missingRequiredNames: string[] = [];
  for (const [name, config] of Object.entries(fields)) {
    const storage = config.storage ?? "secret";
    if (storage === "variable") {
      configuredVariableNames.push(name);
    } else {
      configuredSecretNames.push(name);
    }
    const sanitized = sanitizedValues.get(name) ?? "";
    const value =
      sanitized && config.normalize === "host"
        ? normalizeManualGrantHost(sanitized)
        : sanitized;
    if (!value) {
      if (config.required) {
        missingRequiredNames.push(config.publicId);
      }
      continue;
    }
    const target = storage === "variable" ? variableValues : secretValues;
    target.push({ name, value });
  }
  if (missingRequiredNames.length > 0) {
    return {
      ok: false,
      message: `Missing required manual grant field(s): ${formatManualGrantFieldList(missingRequiredNames)}`,
    };
  }
  return {
    ok: true,
    prepared: {
      secretValues,
      variableValues,
      configuredSecretNames,
      configuredVariableNames,
    },
  };
}

async function encryptManualGrantSecrets(
  args: {
    readonly secretValues: readonly PreparedManualGrantField[];
    readonly featureSwitchContext: FeatureSwitchContext;
  },
  signal: AbortSignal,
): Promise<readonly EncryptedManualGrantSecret[]> {
  const encryptedSecrets: EncryptedManualGrantSecret[] = [];
  for (const field of args.secretValues) {
    encryptedSecrets.push({
      name: field.name,
      encryptedValue: await encryptStoredSecretValue(
        field.value,
        args.featureSwitchContext,
      ),
    });
    signal.throwIfAborted();
  }
  return encryptedSecrets;
}

export function builtinConnectorList(args: {
  readonly orgId: string;
  readonly userId: string;
}): Computed<Promise<BuiltinConnectorListResponse>> {
  const storedRows$ = computed(async (get) => {
    const db = get(db$);
    return await db
      .select({
        ...storedBuiltinConnectorColumns(),
        connectorSlug: sql`${connectors.connectorSlug}`
          .mapWith(pgTextDecoder)
          .as("connector_slug"),
        fieldKeys: connectorAccountFieldKeys(args),
      })
      .from(connectors)
      .where(
        and(
          eq(connectors.orgId, args.orgId),
          eq(connectors.userId, args.userId),
          isNotNull(connectors.connectorSlug),
          eq(connectors.isDefault, true),
        ),
      );
  });
  const catalogInput$ = computed(async (get) => {
    const storedRows = await get(storedRows$);
    const requestedConnectorSlugs = storedRows
      .map((row) => {
        return row.connectorSlug;
      })
      .flatMap((connectorSlug) => {
        const slug = connectorSlugSchema.safeParse(connectorSlug);
        return slug.success ? [slug.data] : [];
      });
    return requestedConnectorSlugs.length === 0
      ? null
      : { requestedConnectorSlugs };
  });
  const snapshot$ = createImmutableConnectorRuntimeSelection(catalogInput$);
  return computed(async (get): Promise<BuiltinConnectorListResponse> => {
    const storedRows = await get(storedRows$);
    const snapshot = await get(snapshot$);
    const now = nowDate();
    return {
      connectors:
        snapshot === null
          ? []
          : storedRows.flatMap((row) => {
              const connector = storedBuiltinConnectorRowWithRuntimeMethod({
                connectorSlug: row.connectorSlug,
                now,
                row,
                snapshot,
                fieldKeys: row.fieldKeys,
              });
              return connector === null ? [] : [connector.response];
            }),
    };
  });
}

function storedBuiltinConnectorColumns() {
  return {
    id: connectors.id,
    authMethod: connectors.authMethod,
    automaticAuthType: connectors.automaticAuthType,
    displayName: connectors.displayName,
    isDefault: connectors.isDefault,
    externalId: connectors.externalId,
    externalUsername: connectors.externalUsername,
    externalEmail: connectors.externalEmail,
    oauthScopes: connectors.oauthScopes,
    oauthGrantedScopes: connectors.oauthGrantedScopes,
    needsReconnect: connectors.needsReconnect,
    reconnectReason: connectors.reconnectReason,
    storageVersion: connectors.storageVersion,
    tokenExpiresAt: connectors.tokenExpiresAt,
    createdAt: connectors.createdAt,
    updatedAt: connectors.updatedAt,
  };
}

async function readStoredBuiltinConnectorWithRuntimeMethod(
  db: ReadonlyDb,
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly connectorSlug: string;
    readonly connectorId: string;
    readonly snapshot: ConnectorRuntimeLookup;
  },
): Promise<BuiltinConnectorWithRuntimeMethod | null> {
  const [row] = await db
    .select(storedBuiltinConnectorColumns())
    .from(connectors)
    .where(
      and(
        eq(connectors.orgId, args.orgId),
        eq(connectors.userId, args.userId),
        eq(connectors.connectorSlug, args.connectorSlug),
        eq(connectors.id, args.connectorId),
      ),
    )
    .limit(1);
  return row
    ? storedBuiltinConnectorRowWithRuntimeMethod({
        connectorSlug: args.connectorSlug,
        now: nowDate(),
        row,
        snapshot: args.snapshot,
      })
    : null;
}

/** Completed-session reads use runtime values and must stop before authorization on abort. */
export const readBuiltinConnectorById$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly connectorSlug: string;
      readonly connectorId: string;
      readonly snapshot: ConnectorRuntimeLookup;
    },
    signal: AbortSignal,
  ): Promise<BuiltinConnectorResponse | null> => {
    // Preserve row projection before the completed session's cancellation check.
    const connector = await readStoredBuiltinConnectorWithRuntimeMethod(
      get(db$),
      args,
    );
    signal.throwIfAborted();
    return connector?.response ?? null;
  },
);

async function decryptConnectorRevokeInputs(args: {
  readonly encryptedInputs: Readonly<Record<string, string>>;
  readonly featureSwitchContext: FeatureSwitchContext;
}): Promise<Readonly<Record<string, string>>> {
  const inputs: Record<string, string> = {};
  for (const [name, encryptedValue] of Object.entries(args.encryptedInputs)) {
    inputs[name] = await decryptStoredSecretValue(
      encryptedValue,
      args.featureSwitchContext,
    );
  }
  return inputs;
}

async function revokePendingConnectorToken(
  args: {
    readonly pending: PendingBuiltinConnectorTokenRevoke;
  },
  signal: AbortSignal,
): Promise<void> {
  // Provider revocation is best-effort; local cleanup still owns visible state.
  await bestEffort(
    revokeConnectorAuthMethodAccessTokenWithMethod(
      {
        connectorSlug: args.pending.runtimeMethod.connectorSlug,
        authMethodId: args.pending.runtimeMethod.authMethodId,
        method: args.pending.runtimeMethod.method,
        readEnv: optionalEnv,
        loadInputs: () => {
          return decryptConnectorRevokeInputs({
            encryptedInputs: args.pending.encryptedInputs,
            featureSwitchContext: args.pending.featureSwitchContext,
          });
        },
      },
      signal,
    ),
  );
}
type DeleteBuiltinConnectorLocalStateResult =
  | "missing"
  | {
      readonly kind: "deleted";
      readonly resolvedSelectionCount: number;
      readonly promotedDefaultConnectionId: string | null;
    };

interface DeleteBuiltinConnectorLocalStateArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly connectorSlug: string;
  readonly sourceId: string;
}

async function stopBestEffortCleanup(
  run: () => Promise<void>,
  signal: AbortSignal,
): Promise<unknown> {
  const stopped = await settleIncludingAbort(bestEffort(run(), signal));
  if (signal.aborted) {
    return signal.reason;
  }
  return stopped.ok ? null : stopped.error;
}

async function stopPendingGoogleCalendarAutomationCleanup(
  pending: PendingGoogleCalendarWatchStop | null,
  signal: AbortSignal,
): Promise<unknown> {
  if (pending === null) {
    return null;
  }
  return await stopBestEffortCleanup(() => {
    return stopPreparedGoogleCalendarWatches(pending);
  }, signal);
}

/**
 * Meet, Calendar, and Forms cleanups are prepared outside the account deletion
 * transaction; remote cleanup is best effort.
 */
const prepareBuiltinConnectorLocalDeletion$ = command(
  async (
    { get, set },
    args: DeleteBuiltinConnectorLocalStateArgs,
    signal: AbortSignal,
  ) => {
    const snapshot = await set(readStoredBuiltinConnectorRuntimeSnapshot$, [
      args.connectorSlug,
    ]);
    signal.throwIfAborted();
    const featureSwitchContext =
      snapshot === null
        ? null
        : await get(userFeatureSwitchContext(args.orgId, args.userId));
    signal.throwIfAborted();
    const watchArgs = {
      orgId: args.orgId,
      userId: args.userId,
      connectorId: args.sourceId,
    };
    const pendingGoogleCalendarWatchStop =
      args.connectorSlug === "google-calendar"
        ? await set(
            prepareGoogleCalendarWatchStopForConnector$,
            watchArgs,
            signal,
          )
        : null;
    const pendingGoogleMeetSubscriptionDelete =
      args.connectorSlug === "google-meet"
        ? await set(
            prepareGoogleMeetSubscriptionDeleteForConnector$,
            watchArgs,
            signal,
          )
        : null;
    const formsCleanup =
      args.connectorSlug === "google-forms"
        ? await set(prepareGoogleFormsWatchStopForConnector$, watchArgs, signal)
        : null;
    return {
      snapshot,
      featureSwitchContext,
      pendingGoogleCalendarWatchStop,
      pendingGoogleMeetSubscriptionDelete,
      formsCleanup,
    };
  },
);

const finalizeBuiltinConnectorLocalDeletion$ = command(
  async (
    { set },
    input: {
      readonly args: DeleteBuiltinConnectorLocalStateArgs;
      readonly deleteResult: {
        readonly pendingTokenRevoke: PendingBuiltinConnectorTokenRevoke | null;
        readonly deletion: Extract<
          PreparedConnectorAccountDeletion,
          { kind: "ready" }
        >;
      };
      readonly pendingGoogleCalendarWatchStop: PendingGoogleCalendarWatchStop | null;
      readonly pendingGoogleMeetSubscriptionDelete: PendingGoogleMeetSubscriptionDelete | null;
      readonly formsCleanup: PendingGoogleFormsWatchStop | null;
      readonly postCommitAbort: unknown;
    },
    signal: AbortSignal,
  ): Promise<DeleteBuiltinConnectorLocalStateResult> => {
    const {
      args,
      deleteResult,
      pendingGoogleCalendarWatchStop,
      pendingGoogleMeetSubscriptionDelete,
      formsCleanup,
    } = input;
    let postCommitAbort = input.postCommitAbort;
    postCommitAbort ??= await stopPendingGoogleCalendarAutomationCleanup(
      pendingGoogleCalendarWatchStop,
      signal,
    );
    if (pendingGoogleMeetSubscriptionDelete !== null) {
      postCommitAbort ??= await stopBestEffortCleanup(() => {
        return set(
          deletePreparedGoogleMeetSubscriptionIfUnadopted$,
          { pending: pendingGoogleMeetSubscriptionDelete },
          signal,
        );
      }, signal);
    }
    if (formsCleanup !== null) {
      postCommitAbort ??= await stopBestEffortCleanup(() => {
        return stopPreparedGoogleFormsWatches(formsCleanup, signal);
      }, signal);
    }
    await finalizeConnectorStateChangeAfterCommit(
      {
        userId: args.userId,
        connectorSlug: args.connectorSlug,
        pendingTokenRevoke: deleteResult.pendingTokenRevoke,
        postCommitAbort,
      },
      signal,
    );
    await set(reconcileAccountBoundAutomationWatches$, args, signal);
    signal.throwIfAborted();
    return {
      kind: "deleted",
      resolvedSelectionCount: deleteResult.deletion.resolvedSelectionCount,
      promotedDefaultConnectionId:
        deleteResult.deletion.promotedDefaultConnectionId,
    };
  },
);

/** Finish the admitted atomic cleanup and return its opaque revocation receipt.
 * The caller captures post-commit cancellation before running existing cleanup. */
const deleteBuiltinConnectorLocalState$ = command(
  async (
    { set },
    args: BuiltinConnectorDeletionContext,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const read = deletionProjectionPreparationRead(args.request);
    const projections = read
      ? deletionPreparedProjections(
          await db.select(read.columns).from(read.from).where(read.where),
          args.request.sourceId,
        )
      : {};
    signal.throwIfAborted();
    const revocations = deletionPreparedRevocations(args);
    const payload = JSON.stringify({
      ...args.request,
      projections,
      revocations: revocations.map(({ preparation, read }) => {
        return {
          authMethod: preparation.access.authMethodId,
          storageVersion: preparation.access.storageVersion,
          anyStorageVersion:
            preparation.access.runtimeMethod.method.grant.kind === "none",
          invalid: read === null,
          names:
            read?.kind === "read"
              ? read.inputEntries.map(([, entry]) => {
                  return entry.secretName;
                })
              : [],
        };
      }),
    });
    const [row] = parseRawRows(
      object({ result: builtinDeletionSqlResultSchema }),
      await db.execute(sql`SELECT public.delete_builtin_connector_local_state(
        ${payload}::jsonb || jsonb_build_object('auditEvent', ${auditEventPayloadSql({ ...args.request, type: "connector", action: "account.disconnected", connectorSlug: args.request.connectorSlug })}), ${nowDateSql(sql`NULL::timestamp`)}
      ) AS result`),
    );
    if (!row) {
      throw new Error("Connector deletion returned no result");
    }
    const result = row.result;
    if (result.kind === "missing") {
      return { kind: "missing" as const, pendingTokenRevoke: null };
    }
    const revoke =
      result.revokeIndex === null ? null : revocations[result.revokeIndex];
    if (revoke === undefined) {
      throw new Error(
        "Connector deletion returned an unknown revocation method",
      );
    }
    let pendingTokenRevoke: PendingBuiltinConnectorTokenRevoke | null = null;
    if (revoke !== null) {
      if (revoke.read === null) {
        throw new Error(
          "Connector deletion returned an invalid revocation method",
        );
      }
      pendingTokenRevoke = builtinTokenRevokeFromRows(
        revoke.preparation,
        revoke.read,
        result.secretRows,
      );
    }
    return {
      kind: "deleted" as const,
      pendingTokenRevoke,
      deletion: {
        kind: "ready" as const,
        resolvedSelectionCount: result.resolvedSelectionCount,
        promotedDefaultConnectionId: result.promotedDefaultConnectionId,
      },
    };
  },
);

export const deleteBuiltinConnectorAccountAndPublish$ = command(
  async (
    { set },
    args: DeleteBuiltinConnectorLocalStateArgs,
    signal: AbortSignal,
  ): Promise<DeleteBuiltinConnectorLocalStateResult> => {
    const {
      snapshot,
      featureSwitchContext,
      pendingGoogleCalendarWatchStop,
      pendingGoogleMeetSubscriptionDelete,
      formsCleanup,
    } = await set(prepareBuiltinConnectorLocalDeletion$, args, signal);
    let postCommitAbort: unknown = null;
    const deleteResult = await set(
      deleteBuiltinConnectorLocalState$,
      { request: args, snapshot, featureSwitchContext },
      signal,
    );
    if (signal.aborted) {
      postCommitAbort ??= signal.reason;
    }
    if (deleteResult.kind !== "deleted") {
      throwCapturedAbort(postCommitAbort);
      return deleteResult.kind;
    }
    return await set(
      finalizeBuiltinConnectorLocalDeletion$,
      {
        args,
        deleteResult,
        pendingGoogleCalendarWatchStop,
        pendingGoogleMeetSubscriptionDelete,
        formsCleanup,
        postCommitAbort,
      },
      signal,
    );
  },
);

interface LocalBuiltinConnectorMutationArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly runtimeMethod: ConnectorRuntimeMethod;
  readonly snapshot: ConnectorRuntimeSelection;
  readonly account: ConnectorAccountMutationIntent;
}

interface CommitManualGrantConnectorArgs extends LocalBuiltinConnectorMutationArgs {
  readonly prepared: PreparedManualGrantConnect;
  readonly encryptedSecrets: readonly EncryptedManualGrantSecret[];
  readonly featureSwitchContext: FeatureSwitchContext;
}

type ManualGrantConnectorCommitResult =
  | {
      readonly status: "connected";
      readonly connectorRow: StoredConnectorRow;
      readonly pendingTokenRevoke: PendingBuiltinConnectorTokenRevoke | null;
    }
  | ConnectorConnectionMutationFailure;

const loadPendingBuiltinTokenRevoke$ = command(
  async (
    { set },
    args: Parameters<typeof prepareBuiltinTokenRevoke>[0],
    signal: AbortSignal,
  ): Promise<PendingBuiltinConnectorTokenRevoke | null> => {
    const preparation = prepareBuiltinTokenRevoke(args);
    if (!preparation) {
      return null;
    }
    const read = builtinConnectorTokenRevokeReadPlan(preparation.access);
    if (read.kind !== "read") {
      return builtinTokenRevokeFromRows(preparation, read, []);
    }
    const rows = await set(writeDb$)
      .select(read.columns)
      .from(read.from)
      .where(read.where);
    signal.throwIfAborted();
    return builtinTokenRevokeFromRows(preparation, read, rows);
  },
);

const prepareLocalBuiltinPublication$ = command(
  async (
    { set },
    args: LocalBuiltinConnectorMutationArgs & {
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ) => {
    const { resolution, accountRevision } = await set(
      resolveConnectorConnectionMutation$,
      {
        orgId: args.orgId,
        userId: args.userId,
        target: {
          kind: "builtin",
          connectorSlug: args.runtimeMethod.connectorSlug,
        },
        mutation: args.account,
        allowSiblings: true,
      },
      signal,
    );
    signal.throwIfAborted();
    if (resolution.kind !== "ready") {
      return {
        kind: "rejected" as const,
        result: connectorConnectionMutationFailure(resolution),
      };
    }

    const pendingTokenRevoke = await set(
      loadPendingBuiltinTokenRevoke$,
      {
        orgId: args.orgId,
        userId: args.userId,
        connectorSlug: args.runtimeMethod.connectorSlug,
        snapshot: args.snapshot,
        featureSwitchContext: args.featureSwitchContext,
        existing:
          resolution.mutation.kind === "update"
            ? resolution.mutation.existing
            : null,
        replacement: "local",
      },
      signal,
    );
    signal.throwIfAborted();
    const accountId =
      resolution.mutation.kind === "update"
        ? resolution.mutation.existing.id
        : randomUUID();
    return {
      kind: "ready" as const,
      resolution,
      accountId,
      accountRevision,
      pendingTokenRevoke,
    };
  },
);

const manualGrantPublicationRow = object({
  connector: contextProjectionSchema(connectionSelection()).nullable(),
}).strict();

const tokenPublicationRow = object({
  connector: contextProjectionSchema(connectionSelection()).nullable(),
  complete: literal(1),
}).strict();

// Finish this finite SQL publication before the caller records post-commit Abort.
const executeBuiltinConnectionPublication$ = command(
  async (
    { set },
    args: {
      readonly label: string;
      readonly query: SQL;
      readonly metadata: ConnectorConnectionWriteArgs;
      readonly rowKind: "local" | "token";
    },
  ): Promise<
    | {
        readonly status: "connected";
        readonly connectorRow: StoredConnectorRow;
      }
    | ConnectorConnectionMutationFailure
  > => {
    const db = set(writeDb$);
    const result = await settle(
      args.rowKind === "token"
        ? (async () => {
            return parseRawRows(
              tokenPublicationRow,
              await db.execute(args.query),
            );
          })()
        : (async () => {
            return parseRawRows(
              manualGrantPublicationRow,
              await db.execute(args.query),
            );
          })(),
    );
    if (!result.ok) {
      if (
        args.rowKind === "token" &&
        safeSqlStateCode(result.error) === "22012"
      ) {
        throw new Error(
          "Connector account or automation changed while connecting; submit the connection again",
          { cause: result.error },
        );
      }
      throw result.error;
    }
    const [row] = result.value;
    if (result.value.length !== 1 || !row) {
      throw new Error(
        `${args.label} connector publication returned an invalid result`,
      );
    }
    if (row.connector === null) {
      const write = connectionMetadataWritePlan(args.metadata);
      if (write.kind !== "update") {
        throw new Error(
          `${args.label} connector publication did not create an account`,
        );
      }
      const [existing] = await db
        .select({ id: connectors.id })
        .from(connectors)
        .where(write.where)
        .limit(1);
      if (!existing) {
        return connectorConnectionMutationFailure({ kind: "missing" });
      }
      throw new Error(
        "Connector account changed while connecting; submit the connection again",
      );
    }
    return { status: "connected", connectorRow: row.connector };
  },
);

const completeLocalBuiltinConnection$ = command(
  async (
    { set },
    args: LocalBuiltinConnectorMutationArgs & {
      readonly label: string;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly buildPublication: (prepared: {
        readonly resolution: Extract<
          ConnectorConnectionMutationResolution,
          { kind: "ready" }
        >;
        readonly accountId: string;
        readonly accountRevision: string | null;
      }) => {
        readonly metadata: ConnectorConnectionWriteArgs;
        readonly query: SQL;
      };
    },
    signal: AbortSignal,
  ): Promise<ConnectNoAuthConnectorResult> => {
    const publication = await set(
      prepareLocalBuiltinPublication$,
      args,
      signal,
    );
    signal.throwIfAborted();
    let postCommitAbort: unknown = null;
    let committed: ManualGrantConnectorCommitResult;
    if (publication.kind === "rejected") {
      committed = publication.result;
    } else {
      const { metadata, query } = args.buildPublication(publication);
      const published = await set(executeBuiltinConnectionPublication$, {
        label: args.label,
        query,
        metadata,
        rowKind: "local",
      });
      if (signal.aborted) {
        postCommitAbort = signal.reason;
      }
      committed =
        published.status === "connected"
          ? {
              status: "connected",
              connectorRow: published.connectorRow,
              pendingTokenRevoke: publication.pendingTokenRevoke,
            }
          : published;
    }
    if (committed.status !== "connected") {
      return committed;
    }
    await finalizeConnectorStateChangeAfterCommit(
      {
        userId: args.userId,
        connectorSlug: args.runtimeMethod.connectorSlug,
        pendingTokenRevoke: committed.pendingTokenRevoke,
        postCommitAbort,
      },
      signal,
    );
    signal.throwIfAborted();
    return {
      status: "connected",
      connector: storedBuiltinConnectorRowToResponse(
        committed.connectorRow,
        args.runtimeMethod,
        nowDate(),
      ),
    };
  },
);

export const connectManualGrantBuiltinConnector$ = command(
  async (
    { get, set },
    args: LocalBuiltinConnectorMutationArgs & {
      readonly values: Readonly<Record<string, string>>;
    },
    signal: AbortSignal,
  ): Promise<ConnectManualGrantConnectorResult> => {
    const preparedResult = prepareManualGrantConnect(
      args.runtimeMethod,
      args.values,
    );
    if (!preparedResult.ok) {
      return { status: "invalid", message: preparedResult.message };
    }

    const featureSwitchContext = await get(
      userFeatureSwitchContext(args.orgId, args.userId),
    );
    signal.throwIfAborted();

    const encryptedSecrets = await encryptManualGrantSecrets(
      {
        secretValues: preparedResult.prepared.secretValues,
        featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();

    const commitArgs: CommitManualGrantConnectorArgs = {
      ...args,
      prepared: preparedResult.prepared,
      encryptedSecrets,
      featureSwitchContext,
    };
    return await set(
      completeLocalBuiltinConnection$,
      {
        ...args,
        label: "Manual",
        featureSwitchContext,
        buildPublication: ({ resolution, accountId, accountRevision }) => {
          const metadata: ConnectorConnectionWriteArgs = {
            ...manualGrantConnectionMetadata(commitArgs),
            resolution: resolution.mutation,
            insertConnectionId: accountId,
          };
          return {
            metadata,
            query: builtinManualGrantPublicationSql({
              metadata,
              accountId,
              accountRevision,
              credentials: manualGrantCredentialArgs(commitArgs, accountId),
              secretCleanup: {
                orgId: args.orgId,
                userId: args.userId,
                names: preparedResult.prepared.configuredSecretNames,
              },
              variableCleanup: {
                orgId: args.orgId,
                userId: args.userId,
                names: preparedResult.prepared.configuredVariableNames,
              },
            }),
          };
        },
      },
      signal,
    );
  },
);

export const connectNoAuthBuiltinConnector$ = command(
  async (
    { get, set },
    args: LocalBuiltinConnectorMutationArgs,
    signal: AbortSignal,
  ): Promise<ConnectNoAuthConnectorResult> => {
    const featureSwitchContext = await get(
      userFeatureSwitchContext(args.orgId, args.userId),
    );
    signal.throwIfAborted();
    return await set(
      completeLocalBuiltinConnection$,
      {
        ...args,
        label: "No-auth",
        featureSwitchContext,
        buildPublication: ({ resolution, accountId, accountRevision }) => {
          const metadata: ConnectorConnectionWriteArgs = {
            orgId: args.orgId,
            userId: args.userId,
            authMethod: args.runtimeMethod.authMethodId,
            storageVersion: args.runtimeMethod.method.storage.version,
            tokenExpiresAt: null,
            target: {
              kind: "builtin",
              connectorSlug: args.runtimeMethod.connectorSlug,
              identity: { kind: "local" },
            },
            resolution: resolution.mutation,
            insertConnectionId: accountId,
          };
          return {
            metadata,
            query: builtinNoAuthPublicationSql({
              metadata,
              accountId,
              accountRevision,
            }),
          };
        },
      },
      signal,
    );
  },
);

async function encryptedConnectorTokenSecret(args: {
  readonly name: string;
  readonly value: string;
  readonly description: string;
  readonly featureSwitchContext: FeatureSwitchContext;
}): Promise<EncryptedBuiltinConnectorTokenSecret> {
  return {
    name: args.name,
    encryptedValue: await encryptStoredSecretValue(
      args.value,
      args.featureSwitchContext,
    ),
    description: args.description,
  };
}

function connectorTokenExpiresAt(args: {
  readonly isRefreshable: boolean;
  readonly expiresIn: number | undefined;
}): Date | null {
  const fallbackSecs = args.isRefreshable
    ? DEFAULT_ACCESS_TOKEN_EXPIRES_IN_SECS
    : null;
  const expiresInSecs = args.expiresIn ?? fallbackSecs;
  return expiresInSecs === null
    ? null
    : new Date(nowDate().getTime() + expiresInSecs * 1000);
}

function connectorTokenOutputMetadataForAuthMethod(args: {
  readonly runtimeMethod: ConnectorRuntimeMethod;
}): BuiltinConnectorTokenOutputMetadata | undefined {
  const method = args.runtimeMethod.method;
  const grantMetadata = connectorAuthMethodGrantMetadata(method);

  switch (method.grant.kind) {
    case "auth-code":
    case "openid-auth":
    case "external-code":
    case "device-auth": {
      const outputTargets = Object.fromEntries(
        Object.entries(grantMetadata.outputs).map(([outputName, output]) => {
          return [outputName, output.target];
        }),
      );
      const outputRequirements = requiredConnectorTokenOutputRequirements({
        method,
        outputTargets,
      });
      return {
        outputTargets,
        requiredOutputNames: outputRequirements.requiredOutputNames,
        requiredExtraSecretNames: outputRequirements.requiredExtraSecretNames,
        isRefreshable: method.access.kind === "refresh-token",
      };
    }

    case "manual":
    case "managed":
    case "none": {
      return undefined;
    }
    case "automatic": {
      return undefined;
    }
  }
}

function requiredConnectorTokenOutputRequirements(args: {
  readonly method: ConnectorAuthMethodRuntimeConfig;
  readonly outputTargets: Readonly<Record<string, ConnectorOutputTarget>>;
}): BuiltinConnectorTokenOutputRequirements {
  const runtimeMetadata = connectorAuthMethodRuntimeMetadata(args.method);

  const outputNameByTargetKey = new Map(
    Object.entries(args.outputTargets).map(([outputName, target]) => {
      return [connectorOutputTargetKey(target), outputName];
    }),
  );
  const requiredOutputNames = new Set<string>();
  const requiredExtraSecretNames = new Set<string>();
  for (const binding of runtimeMetadata.runtimeBindings) {
    if (binding.optional) {
      continue;
    }
    switch (binding.source.kind) {
      case "connector-secret": {
        const outputName = outputNameByTargetKey.get(
          connectorOutputTargetKey(binding.source),
        );
        if (outputName) {
          requiredOutputNames.add(outputName);
        } else {
          requiredExtraSecretNames.add(binding.source.name);
        }
        break;
      }
      case "connector-variable": {
        const outputName = outputNameByTargetKey.get(
          connectorOutputTargetKey(binding.source),
        );
        if (outputName) {
          requiredOutputNames.add(outputName);
        }
        break;
      }
      case "platform-secret": {
        break;
      }
    }
  }
  return {
    requiredOutputNames: [...requiredOutputNames],
    requiredExtraSecretNames: [...requiredExtraSecretNames],
  };
}

function connectorOutputTargetKey(target: ConnectorOutputTarget): string {
  return `${target.kind}:${target.name}`;
}
function validateConnectorTokenOutputRequirements(args: {
  readonly connectorSlug: string;
  readonly outputs: BuiltinConnectorTokenOutputValues;
  readonly requiredOutputNames: readonly string[];
  readonly extraSecrets: readonly (readonly [string, string])[];
  readonly requiredExtraSecretNames: readonly string[];
}): void {
  const missingOutputNames = args.requiredOutputNames.filter((outputName) => {
    return !args.outputs[outputName];
  });
  if (missingOutputNames.length > 0) {
    throw new Error(
      `${args.connectorSlug} connector provider did not return required token output(s): ${formatManualGrantFieldList(missingOutputNames)}`,
    );
  }
  const extraSecretValues = new Map(args.extraSecrets);
  const missingExtraSecretNames = args.requiredExtraSecretNames.filter(
    (secretName) => {
      return !extraSecretValues.get(secretName);
    },
  );
  if (missingExtraSecretNames.length > 0) {
    throw new Error(
      `${args.connectorSlug} connector provider did not return required connector secret(s): ${formatManualGrantFieldList(missingExtraSecretNames)}`,
    );
  }
}

function validateExtraConnectorTokenSecrets(args: {
  readonly connectorSlug: string;
  readonly method: ConnectorAuthMethodRuntimeConfig;
  readonly extraConnectorSecrets: Readonly<Record<string, string>> | undefined;
  readonly outputTargets: Readonly<Record<string, ConnectorOutputTarget>>;
}): readonly (readonly [string, string])[] {
  const extraSecrets = Object.entries(args.extraConnectorSecrets ?? {});
  if (extraSecrets.length === 0) {
    return [];
  }
  const allowedSecretNames = new Set(
    connectorAuthMethodOwnedSecretNames(args.method),
  );
  const primaryOutputSecretNames = new Set(
    Object.values(args.outputTargets).flatMap((target) => {
      return target.kind === "connector-secret" ? [target.name] : [];
    }),
  );
  for (const [name] of extraSecrets) {
    if (primaryOutputSecretNames.has(name)) {
      throw new Error(
        `${args.connectorSlug} connector provider returned mapped token output ${name} in extra connector secrets`,
      );
    }
    if (!allowedSecretNames.has(name)) {
      throw new Error(
        `${args.connectorSlug} connector provider returned unsupported connector secret ${name}`,
      );
    }
  }
  return extraSecrets;
}

async function prepareConnectorTokenState(
  args: {
    readonly connectorSlug: string;
    readonly outputTargets: Readonly<Record<string, ConnectorOutputTarget>>;
    readonly requiredOutputNames: readonly string[];
    readonly requiredExtraSecretNames: readonly string[];
    readonly outputs: BuiltinConnectorTokenOutputValues;
    readonly extraSecrets: readonly (readonly [string, string])[];
    readonly featureSwitchContext: FeatureSwitchContext;
  },
  signal: AbortSignal,
): Promise<PreparedBuiltinConnectorTokenState> {
  validateConnectorTokenOutputRequirements({
    connectorSlug: args.connectorSlug,
    outputs: args.outputs,
    requiredOutputNames: args.requiredOutputNames,
    extraSecrets: args.extraSecrets,
    requiredExtraSecretNames: args.requiredExtraSecretNames,
  });
  const encryptedConnectorTokenSecrets: EncryptedBuiltinConnectorTokenSecret[] =
    [];
  const connectorTokenVariables: PreparedBuiltinConnectorTokenVariable[] = [];
  for (const [outputName, value] of Object.entries(args.outputs)) {
    if (!value) {
      continue;
    }
    const target = args.outputTargets[outputName];
    if (!target) {
      throw new Error(
        `${args.connectorSlug} connector provider returned undeclared token output ${outputName}`,
      );
    }
    if (target.kind === "connector-secret") {
      encryptedConnectorTokenSecrets.push(
        await encryptedConnectorTokenSecret({
          name: target.name,
          value,
          description: `Connector token output for ${args.connectorSlug}: ${target.name}`,
          featureSwitchContext: args.featureSwitchContext,
        }),
      );
    } else {
      connectorTokenVariables.push({ name: target.name, value });
    }
    signal.throwIfAborted();
  }
  for (const [name, value] of args.extraSecrets) {
    encryptedConnectorTokenSecrets.push(
      await encryptedConnectorTokenSecret({
        name,
        value,
        description: `Connector token secret for ${args.connectorSlug}: ${name}`,
        featureSwitchContext: args.featureSwitchContext,
      }),
    );
    signal.throwIfAborted();
  }
  return {
    secrets: encryptedConnectorTokenSecrets,
    variables: connectorTokenVariables,
  };
}

function isExplicitReconnectIdentityMismatch(
  account: ConnectorAccountMutationIntent,
  existing: (StoredConnectorRow & { readonly externalIssuer: string }) | null,
  nextExternalId: string | null,
  nextIdentityNamespace?: string,
): boolean {
  return (
    account.intent === "reconnect" &&
    existing !== null &&
    ((existing.externalId !== null && existing.externalId !== nextExternalId) ||
      (existing.externalIssuer !== "" &&
        existing.externalIssuer !== (nextIdentityNamespace ?? "")))
  );
}

export interface PreparedBuiltinConnectorTokenConnection {
  readonly calendarCleanup: readonly {
    readonly connectorId: string;
    readonly externalId: string | null;
    readonly pending: PendingGoogleCalendarWatchStop | null;
  }[];
  readonly orgId: string;
  readonly userId: string;
  readonly runtimeMethod: ConnectorRuntimeMethod;
  readonly snapshot: ConnectorRuntimeSelection;
  readonly connectorTokenState: PreparedBuiltinConnectorTokenState;
  readonly featureSwitchContext: FeatureSwitchContext;
  readonly userInfo: ExternalUserInfo | null;
  readonly oauthRequestedScopes: readonly string[];
  readonly oauthGrantedScopes: readonly string[];
  readonly tokenExpiresAt: Date | null;
  readonly account: ConnectorAccountMutationIntent;
  readonly insertConnectionId?: string;
}

export interface CommittedBuiltinConnectorTokenConnection {
  readonly status: "connected";
  readonly connectorRow: StoredConnectorRow;
  readonly created: boolean;
  readonly pendingTokenRevoke: PendingBuiltinConnectorTokenRevoke | null;
  readonly pendingGoogleCalendarWatchStop: PendingGoogleCalendarWatchStop | null;
}

type BuiltinConnectorTokenConnectionCommitResult =
  | CommittedBuiltinConnectorTokenConnection
  | ConnectorConnectionMutationFailure
  | { readonly status: "identityMismatch" };

function builtinConnectorTokenConnectionValues(
  connection: PreparedBuiltinConnectorTokenConnection,
) {
  return {
    metadata: {
      orgId: connection.orgId,
      userId: connection.userId,
      authMethod: connection.runtimeMethod.authMethodId,
      storageVersion: connection.runtimeMethod.method.storage.version,
      tokenExpiresAt: connection.tokenExpiresAt,
      target: {
        kind: "builtin" as const,
        connectorSlug: connection.runtimeMethod.connectorSlug,
        identity:
          connection.userInfo === null
            ? {
                kind: "local" as const,
                oauthRequestedScopes: connection.oauthRequestedScopes,
                oauthGrantedScopes: connection.oauthGrantedScopes,
              }
            : {
                kind: "external" as const,
                issuer: connection.userInfo.identityNamespace,
                externalId: connection.userInfo.id,
                externalUsername: connection.userInfo.username,
                externalEmail: connection.userInfo.email,
                oauthRequestedScopes: connection.oauthRequestedScopes,
                oauthGrantedScopes: connection.oauthGrantedScopes,
              },
      },
    },
    credentials: {
      method: connection.runtimeMethod.method,
      orgId: connection.orgId,
      userId: connection.userId,
      state: connection.connectorTokenState,
    },
  };
}

interface BuiltinConnectorTokenConnectionArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly runtimeMethod: ConnectorRuntimeMethod;
  readonly snapshot: ConnectorRuntimeSelection;
  readonly outputs: BuiltinConnectorTokenOutputValues;
  readonly userInfo: ExternalUserInfo | null;
  readonly oauthRequestedScopes: readonly string[];
  readonly oauthGrantedScopes: readonly string[];
  readonly expiresIn?: number;
  readonly extraConnectorSecrets?: Readonly<Record<string, string>>;
  readonly account: ConnectorAccountMutationIntent;
  readonly insertConnectionId?: string;
}

function tokenCleanupResult(
  args: Pick<
    PreparedBuiltinConnectorTokenConnection,
    "calendarCleanup" | "userInfo"
  >,
  existing: StoredConnectorRow | null,
  pendingTokenRevoke: PendingBuiltinConnectorTokenRevoke | null,
) {
  const pendingGoogleCalendarWatchStop =
    existing && existing.externalId !== (args.userInfo?.id ?? null)
      ? (args.calendarCleanup.find((candidate) => {
          return (
            candidate.connectorId === existing.id &&
            candidate.externalId === existing.externalId
          );
        })?.pending ?? null)
      : null;
  return { pendingTokenRevoke, pendingGoogleCalendarWatchStop };
}

export function builtinConnectorTokenMutationValues(
  args: Pick<
    PreparedBuiltinConnectorTokenConnection,
    "orgId" | "userId" | "runtimeMethod" | "account" | "userInfo"
  >,
): ConnectorConnectionMutationArgs {
  return {
    orgId: args.orgId,
    userId: args.userId,
    target: {
      kind: "builtin",
      connectorSlug: args.runtimeMethod.connectorSlug,
    },
    mutation: args.account,
    allowSiblings: true,
    matchExternalPrincipal: connectorConnectionPrincipalValue(
      args.runtimeMethod.connectorSlug,
      args.userInfo?.username ?? null,
    ),
    matchExternalIssuer: args.userInfo?.identityNamespace,
    matchExternalId:
      args.account.intent === "add" ? args.userInfo?.id : undefined,
  };
}
export const prepareBuiltinConnectorTokenConnection$ = command(
  async (
    { get, set },
    args: BuiltinConnectorTokenConnectionArgs,
    signal: AbortSignal,
  ): Promise<PreparedBuiltinConnectorTokenConnection> => {
    if (
      args.userInfo === null &&
      args.runtimeMethod.connectorSlug !== "expensify"
    ) {
      throw new Error("This connector requires an external account identity");
    }
    const outputMetadata = connectorTokenOutputMetadataForAuthMethod({
      runtimeMethod: args.runtimeMethod,
    });
    if (!outputMetadata) {
      throw new Error(
        `${args.runtimeMethod.connectorSlug} connector auth method ${args.runtimeMethod.authMethodId} does not expose token outputs`,
      );
    }
    const tokenExpiresAt = connectorTokenExpiresAt({
      isRefreshable: outputMetadata.isRefreshable,
      expiresIn: args.expiresIn,
    });
    const extraSecrets = validateExtraConnectorTokenSecrets({
      connectorSlug: args.runtimeMethod.connectorSlug,
      method: args.runtimeMethod.method,
      extraConnectorSecrets: args.extraConnectorSecrets,
      outputTargets: outputMetadata.outputTargets,
    });
    const featureSwitchContext = await get(
      userFeatureSwitchContext(args.orgId, args.userId),
    );
    signal.throwIfAborted();
    const connectorTokenState = await prepareConnectorTokenState(
      {
        connectorSlug: args.runtimeMethod.connectorSlug,
        outputTargets: outputMetadata.outputTargets,
        requiredOutputNames: outputMetadata.requiredOutputNames,
        requiredExtraSecretNames: outputMetadata.requiredExtraSecretNames,
        outputs: args.outputs,
        extraSecrets,
        featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    const calendarCleanup: {
      connectorId: string;
      externalId: string | null;
      pending: PendingGoogleCalendarWatchStop | null;
    }[] = [];
    if (args.runtimeMethod.connectorSlug === "google-calendar") {
      const db = set(writeDb$);
      const accounts = await db
        .select({
          connectorId: connectors.id,
          externalId: connectors.externalId,
        })
        .from(connectors)
        .where(
          and(
            eq(connectors.orgId, args.orgId),
            eq(connectors.userId, args.userId),
            eq(connectors.connectorSlug, "google-calendar"),
          ),
        );
      signal.throwIfAborted();
      for (const account of accounts) {
        if (account.externalId === args.userInfo?.id) {
          continue;
        }
        const pending = await set(
          prepareGoogleCalendarWatchStopForConnector$,
          {
            orgId: args.orgId,
            userId: args.userId,
            connectorId: account.connectorId,
          },
          signal,
        );
        calendarCleanup.push({ ...account, pending });
      }
    }
    return {
      calendarCleanup,
      orgId: args.orgId,
      userId: args.userId,
      runtimeMethod: args.runtimeMethod,
      snapshot: args.snapshot,
      connectorTokenState,
      featureSwitchContext,
      userInfo: args.userInfo,
      oauthRequestedScopes: args.oauthRequestedScopes,
      oauthGrantedScopes: args.oauthGrantedScopes,
      tokenExpiresAt,
      account: args.account,
      insertConnectionId: args.insertConnectionId,
    };
  },
);
export const finalizeBuiltinConnectorTokenConnection$ = command(
  async (
    { set },
    args: {
      readonly prepared: PreparedBuiltinConnectorTokenConnection;
      readonly connectionResult: CommittedBuiltinConnectorTokenConnection;
      readonly postCommitAbort: unknown;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly status: "connected";
    readonly connector: BuiltinConnectorResponse;
    readonly created: boolean;
  }> => {
    const { prepared, connectionResult } = args;
    let postCommitAbort = args.postCommitAbort;
    const automationCleanupAbort =
      await stopPendingGoogleCalendarAutomationCleanup(
        connectionResult.pendingGoogleCalendarWatchStop,
        signal,
      );
    postCommitAbort ??= automationCleanupAbort;
    await finalizeConnectorStateChangeAfterCommit(
      {
        userId: prepared.userId,
        connectorSlug: prepared.runtimeMethod.connectorSlug,
        pendingTokenRevoke: connectionResult.pendingTokenRevoke,
        postCommitAbort,
      },
      signal,
    );
    await set(
      reconcileAccountBoundAutomationWatches$,
      {
        orgId: prepared.orgId,
        userId: prepared.userId,
        connectorSlug: prepared.runtimeMethod.connectorSlug,
      },
      signal,
    );
    signal.throwIfAborted();
    await set(
      connectEmailFromMailAccount$,
      {
        orgId: prepared.orgId,
        userId: prepared.userId,
        connectorSlug: prepared.runtimeMethod.connectorSlug,
        email: prepared.userInfo?.email ?? null,
      },
      signal,
    );
    return {
      status: "connected",
      connector: storedBuiltinConnectorRowToResponse(
        connectionResult.connectorRow,
        prepared.runtimeMethod,
        nowDate(),
      ),
      created: connectionResult.created,
    };
  },
);
export interface PreparedBuiltinTokenPublication {
  readonly kind: "ready";
  readonly publication: Parameters<
    typeof builtinTokenConnectionPublicationSql
  >[0];
  readonly existing: StoredConnectorRow | null;
  readonly cleanup: ReturnType<typeof tokenCleanupResult>;
}

const prepareTokenAutomationProjections$ = command(
  async (
    { get },
    args: PreparedBuiltinConnectorTokenConnection,
    signal: AbortSignal,
  ): Promise<readonly TokenAutomationProjection[]> => {
    const plan = workflowAutomationOwnerProjectionReadPlan({
      orgId: args.orgId,
      userId: args.userId,
      target: {
        kind: "builtin",
        connectorSlug: args.runtimeMethod.connectorSlug,
      },
    });
    if (plan === null) {
      return [];
    }
    const db = get(db$);
    const automations = await db
      .select({
        ...plan.columns,
        publicationRevision: sql`${workflowAutomations}.xmin::text`.mapWith(
          pgTextDecoder,
        ),
      })
      .from(workflowAutomations)
      .where(plan.where);
    signal.throwIfAborted();
    return automations.map((automation) => {
      return {
        automation,
        revision: automation.publicationRevision,
      };
    });
  },
);

export const prepareBuiltinConnectorTokenPublication$ = command(
  async (
    { set },
    args: PreparedBuiltinConnectorTokenConnection,
    signal: AbortSignal,
  ) => {
    const mutation = builtinConnectorTokenMutationValues(args);
    const { resolution, accountRevision } = await set(
      resolveConnectorConnectionMutation$,
      mutation,
      signal,
    );
    signal.throwIfAborted();
    if (resolution.kind !== "ready") {
      return {
        kind: "rejected" as const,
        result: connectorConnectionMutationFailure(resolution),
      };
    }
    const existing =
      resolution.mutation.kind === "update"
        ? resolution.mutation.existing
        : null;
    if (
      isExplicitReconnectIdentityMismatch(
        args.account,
        existing,
        args.userInfo?.id ?? null,
        args.userInfo?.identityNamespace,
      )
    ) {
      return {
        kind: "rejected" as const,
        result: { status: "identityMismatch" as const },
      };
    }
    const pendingTokenRevoke = await set(
      loadPendingBuiltinTokenRevoke$,
      {
        orgId: args.orgId,
        userId: args.userId,
        connectorSlug: args.runtimeMethod.connectorSlug,
        snapshot: args.snapshot,
        featureSwitchContext: args.featureSwitchContext,
        existing,
        replacement: "token",
      },
      signal,
    );
    signal.throwIfAborted();
    const projections = await set(
      prepareTokenAutomationProjections$,
      args,
      signal,
    );
    const values = builtinConnectorTokenConnectionValues(args);
    const ready: PreparedBuiltinTokenPublication = {
      kind: "ready",
      existing,
      cleanup: tokenCleanupResult(args, existing, pendingTokenRevoke),
      publication: {
        orgId: args.orgId,
        getStartedTaskEventId: randomUUID(),
        grantKind: args.runtimeMethod.method.grant.kind,
        metadata: {
          ...values.metadata,
          resolution: resolution.mutation,
          insertConnectionId: args.insertConnectionId ?? randomUUID(),
        },
        accountRevision,
        credentials: values.credentials,
        reconciliation:
          existing === null || args.userInfo === null
            ? null
            : connectionIdentity(existing, args.userInfo),
        projection: {
          orgId: args.orgId,
          userId: args.userId,
          connectorSlug: args.runtimeMethod.connectorSlug,
          previousId: existing?.id ?? null,
          principalChanged:
            existing !== null &&
            existing.externalId !== (args.userInfo?.id ?? null),
          projections,
        },
      },
    };
    return ready;
  },
);

/** Finish the finite publication before recording the caller's post-commit abort. */
const publishTokenConnection$ = command(
  async (
    { set },
    prepared: PreparedBuiltinTokenPublication,
  ): Promise<BuiltinConnectorTokenConnectionCommitResult> => {
    const published = await set(executeBuiltinConnectionPublication$, {
      label: "Token",
      query: builtinTokenConnectionPublicationSql(prepared.publication),
      metadata: prepared.publication.metadata,
      rowKind: "token",
    });
    return published.status === "connected"
      ? committedBuiltinTokenConnection(
          published.connectorRow,
          prepared.existing,
          prepared.cleanup,
        )
      : published;
  },
);

export const upsertBuiltinConnectorTokenConnection$ = command(
  async (
    { set },
    args: BuiltinConnectorTokenConnectionArgs,
    signal: AbortSignal,
  ) => {
    const prepared = await set(
      prepareBuiltinConnectorTokenConnection$,
      args,
      signal,
    );
    const publication = await set(
      prepareBuiltinConnectorTokenPublication$,
      prepared,
      signal,
    );
    signal.throwIfAborted();
    let postCommitAbort: unknown = null;
    if (publication.kind === "rejected") {
      const clauses = tokenConnectionWalletClauses(prepared.orgId);
      signal.throwIfAborted();
      await set(writeDb$).execute(
        sql`WITH ${sql.join(clauses, sql`, `)} SELECT org_id FROM token_wallet_entitlement`,
      );
    }
    const connectionResult =
      publication.kind === "rejected"
        ? publication.result
        : await set(publishTokenConnection$, publication);
    if (signal.aborted) {
      postCommitAbort = signal.reason;
    }
    if (connectionResult.status !== "connected") {
      throwCapturedAbort(postCommitAbort);
      return connectionResult;
    }
    const result = await set(
      finalizeBuiltinConnectorTokenConnection$,
      { prepared, connectionResult, postCommitAbort },
      signal,
    );
    return {
      ...result,
      getStartedTaskEventId:
        publication.kind === "ready" &&
        isOneClickConnectorGrantKind(publication.publication.grantKind)
          ? publication.publication.getStartedTaskEventId
          : null,
    };
  },
);

interface BuiltinConnectorScopeDiffScope {
  readonly orgId: string;
  readonly userId: string;
  readonly connectorSlug: string;
  readonly connectorId: string;
}

export function builtinConnectorScopeDiff(
  scope$: Computed<BuiltinConnectorScopeDiffScope>,
): Computed<Promise<ScopeDiffResponse | null>> {
  return computed(async (get): Promise<ScopeDiffResponse | null> => {
    const args = get(scope$);
    const db = get(db$);
    const snapshot = await settleConnectorCatalogSnapshot(
      readConnectorRuntimeSlugSnapshot(db, [args.connectorSlug]),
    );
    if (snapshot === null) {
      return null;
    }
    const connector = await readStoredBuiltinConnectorWithRuntimeMethod(db, {
      ...args,
      snapshot,
    });
    return connector === null
      ? null
      : connectorAuthMethodScopeDiff(
          connector.runtimeMethod.method,
          connector.oauthRequestedScopes,
        );
  });
}

export const builtinConnectorSearch$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string | undefined;
      readonly userId: string;
      readonly keyword: string | undefined;
    },
  ): Promise<BuiltinConnectorSearchItem[]> => {
    const overrides = args.orgId
      ? await get(userFeatureSwitchOverrides(args.orgId, args.userId))
      : {};
    const featureStates = getAllFeatureStates({
      userId: args.userId,
      orgId: args.orgId,
      overrides,
    });
    const catalog = await set(loadAcceptedSearchConnectorCatalogSnapshot$);
    return connectorCatalogSearchFromSnapshot({
      keyword: args.keyword,
      featureStates,
      catalog,
    });
  },
);

export function committedBuiltinTokenConnection(
  connectorRow: StoredConnectorRow,
  existing: StoredConnectorRow | null,
  cleanup: ReturnType<typeof tokenCleanupResult>,
): CommittedBuiltinConnectorTokenConnection {
  return {
    status: "connected",
    connectorRow,
    created: existing === null,
    pendingTokenRevoke: cleanup.pendingTokenRevoke,
    pendingGoogleCalendarWatchStop: cleanup.pendingGoogleCalendarWatchStop,
  };
}
