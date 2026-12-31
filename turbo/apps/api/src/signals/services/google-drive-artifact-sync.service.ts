import { accept, HttpStatusError } from "@okouai/connectors/accept";
import {
  GOOGLE_WORKSPACE_MIME_TYPES,
  googleWorkspaceConversion,
  isGoogleWorkspaceMimeType,
  type GoogleDriveUploadMode,
  type GoogleWorkspaceConversionTarget,
} from "@okouai/core/google-workspace-conversion";
import {
  GOOGLE_IMPORT_TOO_LARGE,
  googleImportMaxBytes,
  prepareGoogleWorkspaceImport,
} from "./google-workspace-import.service";
import type {
  ChatThreadArtifactGoogleDriveRecovery,
  ChatThreadArtifactGoogleDriveSync,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import {
  hostedDeployments,
  privateHostedDeployments,
} from "@okouai/db/runtime/hosted-site";
import { ZipArchive } from "archiver";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import {
  array,
  boolean,
  enum as zEnum,
  record,
  string,
  object as zObject,
  unknown as zUnknown,
  type infer as zInfer,
} from "zod";

import { env, optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { inferMimetype } from "../../lib/mimetype";
import {
  badRequestMessage,
  httpError,
  isBadRequestResponse,
  notFound,
} from "../../lib/error";
import {
  artifactKeyFromShortOkouUrl,
  isArtifactKeyV2,
} from "../../lib/file-url";
import { writeDb$ } from "../external/db";
import {
  downloadHostedSitesS3Buffer,
  downloadS3BufferWithMaxBytes$,
  openS3ObjectStream$,
  S3ObjectSizeLimitError,
  s3ObjectHead$,
  type S3ObjectStreamSource,
} from "../external/s3";
import {
  createDeferredPromise,
  onRejection,
  readBoundedResponseText,
  safeJsonParse,
  safeSync,
  settle,
  tapError,
} from "../utils";
import {
  loadBuiltinConnectorCredentialConnection$,
  loadBuiltinConnectorCredentialValues$,
  refreshBuiltinConnectorCredentialAccess$,
  builtinConnectorCredentialRuntimeValueRef,
  type BuiltinConnectorCredentialConnection,
} from "./builtin-connector-credential-runtime.service";

import { currentCatalogSchema } from "./connector-catalog-columns";
import {
  connectorRuntimeAuthSelectionReadPlan,
  connectorRuntimeAuthSelectionFromRows,
} from "./connector-catalog-slug-source.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import {
  privateArtifactRecord$,
  resolveArtifactFileReference$,
} from "./private-artifact-storage.service";
import { resolveStoredUpload$ } from "./uploaded-artifact.service";
import { uploadFingerprint } from "./google-drive-review.service";
import {
  ownedGoogleDriveArtifact$,
  ownedDriveFileById$,
  chatGoogleDriveAccount$,
  driveActionDenied$,
  matchingDriveOAuth$,
  driveTokenEnvironmentName,
  type DriveConnectorAccountResolution,
  type OwnedGoogleDriveArtifact,
} from "./artifact-google-drive-authorization.service";

import type {
  DriveOAuthReview,
  DriveUploadApproval,
  DriveUploadAnswer,
} from "@okouai/api-contracts/contracts/artifact-google-drive";
import {
  driveMcpStatus,
  saveDriveMcp$,
  type DriveMcpResult,
} from "./google-drive-mcp.service";
import { now } from "../../lib/time";
import { DRIVE_MCP } from "./google-workspace-access";

const log = logger("api:google-drive-artifact-sync");

// Manual saves switch to the member-approved resumable flow independently
// of the CLI's streaming upload budget.
const MAX_INLINE_ARTIFACT_BYTES = 4 * 1024 * 1024;
const GOOGLE_DRIVE_FILES_URL = "https://www.googleapis.com/drive/v3/files";
const GOOGLE_DRIVE_UPLOAD_URL =
  "https://www.googleapis.com/upload/drive/v3/files";
const GOOGLE_DRIVE_FOLDER_MIME_TYPE = "application/vnd.google-apps.folder";
const GOOGLE_DRIVE_ARTIFACT_APP_PROPERTY = "vm0Artifact";
const GOOGLE_DRIVE_THREAD_APP_PROPERTY = "vm0ThreadId";
const GOOGLE_DRIVE_RUN_APP_PROPERTY = "vm0RunId";
const GOOGLE_DRIVE_FILE_APP_PROPERTY = "vm0FileId";
const GOOGLE_DRIVE_CATALOG_ARTIFACT_APP_PROPERTY = "okouArtifactId";
// Unfinished historical imports must not be reported as successful uploads.
const GOOGLE_SLIDES_TEXT_IMPORT_PROPERTY = "okouTextImport";

const driveFileSchema = zObject({
  id: string(),
  name: string(),
  webViewLink: string().nullable().optional(),
  appProperties: record(string(), string()).optional(),
  mimeType: string().optional(),
});
const driveFileListSchema = zObject({ files: array(driveFileSchema) });
const driveErrorDetailSchema = zObject({ reason: zUnknown().optional() });
const workspaceImportErrorResponseSchema = zObject({
  error: zObject({
    errors: array(driveErrorDetailSchema).optional(),
    details: array(driveErrorDetailSchema).optional(),
  }),
});
const conversionErrorResponseSchema = zObject({
  error: zObject({
    errors: array(zObject({ reason: string().optional() })).optional(),
  }),
});
const UNSUPPORTED_CONVERSION_REASON = "conversionUnsupportedConversionPath";

const driveErrorReasonSchema = zEnum([
  "authError",
  "badRequest",
  "invalid",
  "abuse",
  "activeItemCreationLimitExceeded",
  "appNotAuthorizedToFile",
  "cannotAddParent",
  "cannotModifyInheritedPermission",
  "cannotModifyRestrictedFile",
  "dailyLimitExceeded",
  "domainPolicy",
  "fileOwnerNotMemberOfTeamDrive",
  "fileOwnerNotMemberOfWriterDomain",
  "forbidden",
  "insufficientFilePermissions",
  "insufficientParentPermissions",
  "insufficientPermissions",
  "numChildrenInNonRootLimitExceeded",
  "quotaExceeded",
  "rateLimitExceeded",
  "sharingRateLimitExceeded",
  "storageQuotaExceeded",
  "teamDriveFileLimitExceeded",
  "userAccess",
  "userRateLimitExceeded",
  "backendError",
  "notFound",
  UNSUPPORTED_CONVERSION_REASON,
  "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
]);

interface DriveSyncResult {
  readonly id: string;
  readonly name: string;
  readonly webViewLink: string | null;
  readonly mimeType?: string;
}

interface DriveArtifactStatusSource {
  readonly runId: string | null;
  readonly fileId: string;
}

interface DriveSyncStatusResult extends DriveSyncResult {
  readonly originalUploaded: boolean;
  readonly originalWebViewLink?: string | null;
}

type DriveStatusLookup =
  | {
      readonly type: "ready";
      readonly connectionId: string;
      readonly syncedByKey: ReadonlyMap<string, DriveSyncStatusResult>;
    }
  | {
      readonly type: "disconnected";
      readonly recovery: ChatThreadArtifactGoogleDriveRecovery;
    }
  | { readonly type: "unknown"; readonly connectionId: string };

interface ConnectorTokens {
  readonly accessToken: string;
  readonly connection: BuiltinConnectorCredentialConnection;
}

type DriveConnectionLoadResult =
  | { readonly type: "ready"; readonly tokens: ConnectorTokens }
  | {
      readonly type: "disconnected";
      readonly recovery: ChatThreadArtifactGoogleDriveRecovery;
    };

type DriveRefreshResult =
  | { readonly type: "ok"; readonly accessToken: string }
  | { readonly type: "reconnect-required" }
  | { readonly type: "unavailable"; readonly providerStatus?: number };

function artifactKey(runId: string, fileId: string): string {
  return `${runId}:${fileId}`;
}

function escapeQuery(value: string): string {
  return value.replace(/\\/g, String.raw`\\`).replace(/'/g, String.raw`\'`);
}

function googleWorkspaceEditorUrl(
  fileId: string,
  mimeType: string | undefined,
): string | null {
  const editor =
    mimeType === GOOGLE_WORKSPACE_MIME_TYPES.document
      ? "document"
      : mimeType === GOOGLE_WORKSPACE_MIME_TYPES.spreadsheet
        ? "spreadsheets"
        : mimeType === GOOGLE_WORKSPACE_MIME_TYPES.presentation
          ? "presentation"
          : null;
  return editor
    ? `https://docs.google.com/${editor}/d/${encodeURIComponent(fileId)}/edit`
    : null;
}

async function driveFetch(
  url: URL | string,
  init: RequestInit,
  okStatuses: readonly [number, ...number[]] = [200],
): Promise<Response> {
  const accepted = await settle(accept(fetch(url, init), okStatuses));
  if (accepted.ok) {
    return accepted.value;
  }
  if (
    accepted.error instanceof HttpStatusError &&
    accepted.error.status >= 300
  ) {
    return accepted.error.response;
  }
  throw accepted.error;
}

function isDriveScopeInsufficient(
  status: number,
  providerReasons: readonly string[],
): boolean {
  return (
    status === 403 &&
    (providerReasons.includes("insufficientPermissions") ||
      providerReasons.includes("ACCESS_TOKEN_SCOPE_INSUFFICIENT"))
  );
}

type DriveReconnect = Extract<
  ChatThreadArtifactGoogleDriveRecovery,
  { action: "reconnect" }
>;

function driveReconnect(
  connection: BuiltinConnectorCredentialConnection,
): DriveReconnect {
  return {
    action: "reconnect" as const,
    connectionId: connection.connectorId,
    ...(connection.connectorSlug === DRIVE_MCP
      ? { connectorSlug: DRIVE_MCP }
      : {}),
  };
}

const loadDriveConnection$ = command(
  async (
    { set },
    args: {
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly orgId: string;
      readonly userId: string;
      readonly resolution: DriveConnectorAccountResolution;
      readonly download?: boolean;
    },
    signal: AbortSignal,
  ): Promise<DriveConnectionLoadResult> => {
    const { resolution } = args;
    signal.throwIfAborted();
    if (resolution.type !== "resolved") {
      return {
        type: "disconnected",
        recovery:
          resolution.type === "connect" && resolution.connectorSlug
            ? { action: "connect", connectorSlug: resolution.connectorSlug }
            : { action: resolution.type },
      };
    }
    const catalogPlan = connectorRuntimeAuthSelectionReadPlan({
      connectorSlugs: [resolution.connectorSlug],
    });
    const rows = await set(writeDb$)
      .select(catalogPlan.columns)
      .from(connectorCatalog)
      .leftJoin(connectorCatalogEntries, catalogPlan.join)
      .where(currentCatalogSchema);
    signal.throwIfAborted();
    const snapshot = connectorRuntimeAuthSelectionFromRows(
      rows,
      catalogPlan.requestedConnectorSlugs,
      catalogPlan.firewallConnectorSlugs,
    );
    const loaded = await set(loadBuiltinConnectorCredentialConnection$, {
      snapshot,
      orgId: args.orgId,
      userId: args.userId,
      connectorSlug: resolution.connectorSlug,
      connectorId: resolution.connectorId,
    });
    signal.throwIfAborted();
    if (loaded.kind !== "ok") {
      return {
        type: "disconnected",
        recovery: { action: "unavailable" },
      };
    }
    const connection = loaded.connection;
    if (
      connection.needsReconnect ||
      (connection.connectorSlug === DRIVE_MCP &&
        !connection.oauthScopes?.some((scope) => {
          return (
            scope === "https://www.googleapis.com/auth/drive" ||
            (args.download &&
              (scope === "https://www.googleapis.com/auth/drive.readonly" ||
                scope === "https://www.googleapis.com/auth/drive.file"))
          );
        }))
    ) {
      return {
        type: "disconnected",
        recovery: driveReconnect(connection),
      };
    }
    const accessTokenValueRef = builtinConnectorCredentialRuntimeValueRef(
      connection,
      driveTokenEnvironmentName(connection.connectorSlug),
    );
    if (accessTokenValueRef === null) {
      return {
        type: "disconnected",
        recovery: { action: "unavailable" },
      };
    }
    const values = await set(
      loadBuiltinConnectorCredentialValues$,
      {
        connection,
        featureSwitchContext: args.featureSwitchContext,
        valueRefs: [accessTokenValueRef],
      },
      signal,
    );
    const accessToken = values.get(accessTokenValueRef);
    if (!accessToken) {
      return {
        type: "disconnected",
        recovery: { action: "unavailable" },
      };
    }
    return {
      type: "ready",
      tokens: {
        accessToken,
        connection,
      },
    };
  },
);

const refreshDriveAccessToken$ = command(
  async (
    { set },
    args: {
      readonly connection: BuiltinConnectorCredentialConnection;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<DriveRefreshResult> => {
    const refreshed = await set(
      refreshBuiltinConnectorCredentialAccess$,
      {
        connection: args.connection,
        featureSwitchContext: args.featureSwitchContext,
        orgId: args.orgId,
        userId: args.userId,
        runtimeEnvironmentName: driveTokenEnvironmentName(
          args.connection.connectorSlug,
        ),
        persist: {},
      },
      signal,
    );
    if (refreshed.kind === "ok") {
      return { type: "ok", accessToken: refreshed.accessToken };
    }
    return refreshed.kind === "reconnect-required"
      ? { type: "reconnect-required" }
      : { type: "unavailable", providerStatus: refreshed.providerStatus };
  },
);

// Callers first select a permitted MCP account for the chat and check
// access to the specific read operation. Never fall back to another account.
export const loadDriveMcpReadAccess$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly resolution: DriveConnectorAccountResolution;
    },
    signal: AbortSignal,
  ) => {
    const { orgId, userId, resolution, featureSwitchContext } = args;
    const grant = await set(
      loadDriveConnection$,
      { orgId, userId, resolution, featureSwitchContext, download: true },
      signal,
    );
    if (grant.type !== "ready") {
      return;
    }
    const { connection } = grant.tokens;
    if (
      connection.connectorSlug !== DRIVE_MCP ||
      !connection.externalId ||
      !connection.externalEmail
    ) {
      return;
    }
    let accessToken = grant.tokens.accessToken;
    if (
      connection.tokenExpiresAt &&
      connection.tokenExpiresAt.getTime() <= now() + 60_000
    ) {
      const refresh = await set(
        refreshDriveAccessToken$,
        { orgId, userId, connection, featureSwitchContext },
        signal,
      );
      if (refresh.type !== "ok") {
        return;
      }
      accessToken = refresh.accessToken;
    }
    return {
      accessToken,
      subject: connection.externalId,
      email: connection.externalEmail,
      connectionId: connection.connectorId,
    };
  },
);

type DriveListResult =
  | { readonly type: "ok"; readonly files: zInfer<typeof driveFileSchema>[] }
  | { readonly type: "unauthorized" };

async function listArtifactFiles(
  args: {
    readonly connectorSlug: string;
    readonly accessToken: string;
    readonly threadId: string;
    readonly source?: DriveArtifactStatusSource;
  },
  signal: AbortSignal,
): Promise<DriveListResult> {
  const query = [
    `appProperties has { key='${GOOGLE_DRIVE_ARTIFACT_APP_PROPERTY}' and value='true' }`,
    ...(args.source
      ? [
          `appProperties has { key='${GOOGLE_DRIVE_FILE_APP_PROPERTY}' and value='${escapeQuery(args.source.fileId)}' }`,
          ...(args.source.runId
            ? [
                `appProperties has { key='${GOOGLE_DRIVE_RUN_APP_PROPERTY}' and value='${escapeQuery(args.source.runId)}' }`,
              ]
            : []),
        ]
      : [
          `appProperties has { key='${GOOGLE_DRIVE_THREAD_APP_PROPERTY}' and value='${escapeQuery(args.threadId)}' }`,
        ]),
    "trashed = false",
  ].join(" and ");
  if (args.connectorSlug === DRIVE_MCP) {
    return driveMcpStatus(args.accessToken, query, signal);
  }
  const url = new URL(GOOGLE_DRIVE_FILES_URL);
  url.searchParams.set("q", query);
  url.searchParams.set(
    "fields",
    "files(id,name,mimeType,webViewLink,appProperties)",
  );
  url.searchParams.set("pageSize", "1000");

  const response = await driveFetch(url, {
    headers: { Authorization: `Bearer ${args.accessToken}` },
  });
  if (response.status === 401) {
    return { type: "unauthorized" };
  }
  if (!response.ok) {
    throw new Error(
      `Google Drive lookup failed with HTTP ${String(response.status)}`,
    );
  }
  const parsed = driveFileListSchema.parse(await response.json());
  return { type: "ok", files: parsed.files };
}

function buildStatusMap(
  files: readonly zInfer<typeof driveFileSchema>[],
  includeOriginalLink: boolean,
): ReadonlyMap<string, DriveSyncStatusResult> {
  const map = new Map<string, DriveSyncStatusResult>();
  for (const file of files) {
    if (
      file.appProperties?.[GOOGLE_SLIDES_TEXT_IMPORT_PROPERTY] === "pending-v1"
    ) {
      continue;
    }
    const runId = file.appProperties?.[GOOGLE_DRIVE_RUN_APP_PROPERTY];
    const fileId = file.appProperties?.[GOOGLE_DRIVE_FILE_APP_PROPERTY];
    if (!fileId) {
      continue;
    }
    const keys = runId
      ? [artifactKey(runId, fileId), artifactKey("", fileId)]
      : [artifactKey("", fileId)];
    const isNativeWorkspace = isGoogleWorkspaceMimeType(file.mimeType);
    const entry: DriveSyncStatusResult = {
      originalUploaded: !isNativeWorkspace,
      id: file.id,
      name: file.name,
      webViewLink:
        file.webViewLink ?? googleWorkspaceEditorUrl(file.id, file.mimeType),
      ...(file.mimeType ? { mimeType: file.mimeType } : {}),
    };
    for (const key of keys) {
      const existing = map.get(key);
      if (
        existing &&
        isNativeWorkspace !== isGoogleWorkspaceMimeType(existing.mimeType)
      ) {
        // Keep the editor as the primary result in either listing order.
        const editor = isNativeWorkspace ? entry : existing;
        const original = isNativeWorkspace ? existing : entry;
        map.set(key, {
          ...editor,
          originalUploaded: true,
          ...(includeOriginalLink
            ? { originalWebViewLink: original.webViewLink }
            : {}),
        });
      } else if (!existing || !isNativeWorkspace) {
        map.set(key, entry);
      }
    }
  }
  return map;
}

function resolveGoogleDriveArtifactSyncStatus(
  lookup: DriveStatusLookup,
  runId: string,
  fileId: string,
): ChatThreadArtifactGoogleDriveSync {
  if (lookup.type === "disconnected") {
    return { status: "disconnected", recovery: lookup.recovery };
  }
  if (lookup.type === "unknown") {
    return { status: "unknown" };
  }
  const synced = lookup.syncedByKey.get(artifactKey(runId, fileId));
  return synced ? { status: "synced", ...synced } : { status: "not_synced" };
}

export function googleDriveArtifactStatusFields(
  lookup: DriveStatusLookup,
  source: DriveArtifactStatusSource,
) {
  const connectionId =
    lookup.type === "disconnected"
      ? lookup.recovery.action === "reconnect"
        ? lookup.recovery.connectionId
        : undefined
      : lookup.connectionId;
  return {
    ...(connectionId ? { googleDriveConnectionId: connectionId } : {}),
    googleDriveSync: resolveGoogleDriveArtifactSyncStatus(
      lookup,
      source.runId ?? "",
      source.fileId,
    ),
  };
}

/** Read status for one independently owned resource using the current view's account. */
export const googleDriveArtifactDetailStatus$ = command(
  async (
    { set },
    args: {
      readonly artifactId: string;
      readonly threadId: string;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ) => {
    const artifact = await set(
      ownedGoogleDriveArtifact$,
      { ...args, catalogOnly: true },
      signal,
    );
    signal.throwIfAborted();
    if (!artifact) {
      return {};
    }
    // Uploads persist externalId, not the catalog ID or the projection row ID.
    const source = { runId: artifact.runId, fileId: artifact.externalId };
    const lookup = await set(
      googleDriveArtifactStatusLookup$,
      { ...args, source },
      signal,
    );
    signal.throwIfAborted();
    return googleDriveArtifactStatusFields(lookup, source);
  },
);

/**
 * Compute the Drive sync status lookup for a chat thread's artifacts.
 *
 * The lookup persists a successful refresh so later polls use the current
 * access token. A terminal OAuth failure persists reconnect state for the
 * exact credential revision and immediately projects as disconnected.
 */
export const googleDriveArtifactStatusLookup$ = command(
  async (
    { set },
    args: {
      readonly threadId: string;
      readonly orgId: string | undefined;
      readonly userId: string;
      readonly source?: DriveArtifactStatusSource;
    },
    signal: AbortSignal,
  ): Promise<DriveStatusLookup> => {
    if (!args.orgId) {
      return {
        type: "disconnected",
        recovery: { action: "unavailable" },
      };
    }
    const featureSwitchContext = await set(
      loadUserFeatureSwitchContext$,
      args.orgId,
      args.userId,
      signal,
    );
    signal.throwIfAborted();
    const owner = {
      orgId: args.orgId,
      userId: args.userId,
      featureSwitchContext,
    };
    const resolution = await set(
      chatGoogleDriveAccount$,
      { ...owner, threadId: args.threadId },
      signal,
    );
    const connection = await set(
      loadDriveConnection$,
      { ...owner, resolution },
      signal,
    );
    signal.throwIfAborted();
    if (connection.type === "disconnected") {
      return connection;
    }
    const { tokens } = connection;
    if (
      tokens.connection.connectorSlug === DRIVE_MCP &&
      (await set(driveActionDenied$, owner, "status", signal))
    ) {
      return { type: "disconnected", recovery: { action: "unavailable" } };
    }
    // Schema-parse failure or transient network error is an unknown provider
    // outcome rather than a failure of the whole artifacts response.
    let listed = await tapError(
      listArtifactFiles(
        {
          connectorSlug: tokens.connection.connectorSlug,
          accessToken: tokens.accessToken,
          threadId: args.threadId,
          source: args.source,
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    if (listed?.type === "unauthorized") {
      const refreshed = await tapError(
        set(
          refreshDriveAccessToken$,
          {
            connection: tokens.connection,
            featureSwitchContext,
            orgId: args.orgId,
            userId: args.userId,
          },
          signal,
        ),
      );
      signal.throwIfAborted();
      if (refreshed?.type === "reconnect-required") {
        return {
          type: "disconnected",
          recovery: driveReconnect(tokens.connection),
        };
      }
      listed =
        refreshed?.type === "ok"
          ? await tapError(
              listArtifactFiles(
                {
                  connectorSlug: tokens.connection.connectorSlug,
                  accessToken: refreshed.accessToken,
                  threadId: args.threadId,
                  source: args.source,
                },
                signal,
              ),
            )
          : undefined;
      signal.throwIfAborted();
    }
    if (listed?.type !== "ok") {
      return { type: "unknown", connectionId: tokens.connection.connectorId };
    }
    return {
      type: "ready",
      connectionId: tokens.connection.connectorId,
      syncedByKey: buildStatusMap(
        listed.files,
        isFeatureEnabled(
          FeatureSwitchKey.ArtifactOpenInGoogleDrive,
          featureSwitchContext,
        ),
      ),
    };
  },
);

// =====================================================================
// Upload-side: sync a single artifact to the user's Google Drive.
// =====================================================================

const driveFolderSchema = zObject({ id: string(), name: string() });
const driveFolderListSchema = zObject({
  files: array(driveFolderSchema),
});
const driveUploadResponseSchema = zObject({
  id: string().min(1),
  name: string(),
  webViewLink: string().nullable().optional(),
  mimeType: string().optional(),
});

interface ArtifactS3Object {
  readonly bucketName: string;
  readonly key: string;
  readonly revision?: { readonly byteLength: number; readonly etag: string };
}

type DriveFile = Buffer | S3ObjectStreamSource;

interface ResolvedArtifactContent<File = Buffer> {
  readonly contentType: string;
  readonly file: File;
  readonly filename: string;
}

interface HostedArtifactMetadata {
  readonly artifactKind: "hosted-site" | "presentation-html";
  readonly deploymentId: string;
}

interface ZipEntry {
  readonly path: string;
  readonly content: Buffer;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function hostedArtifactMetadata(
  metadata: unknown,
): HostedArtifactMetadata | null {
  if (!isRecord(metadata)) {
    return null;
  }
  if (
    metadata.artifactKind !== "hosted-site" &&
    metadata.artifactKind !== "presentation-html"
  ) {
    return null;
  }
  return typeof metadata.deploymentId === "string"
    ? {
        artifactKind: metadata.artifactKind,
        deploymentId: metadata.deploymentId,
      }
    : null;
}

function hostedSiteFileKey(prefix: string, path: string): string {
  return `${prefix}${path}`;
}

function zipEntryPath(path: string): string {
  const segments = path.split("/").filter((segment) => {
    return segment.length > 0;
  });
  if (
    !path.startsWith("/") ||
    path.startsWith("//") ||
    path.includes("\\") ||
    path.includes("\0") ||
    segments.some((segment) => {
      return segment === "." || segment === "..";
    })
  ) {
    throw new Error(`Invalid hosted-site path: ${path}`);
  }
  return segments.join("/");
}

async function assembleZip(
  entries: readonly ZipEntry[],
  signal: AbortSignal,
): Promise<Buffer> {
  const archive = new ZipArchive({ zlib: { level: 6 } });
  const chunks: Buffer[] = [];
  const done = createDeferredPromise<Buffer>(signal);

  archive.on("data", (chunk: Buffer) => {
    chunks.push(chunk);
  });
  archive.on("end", () => {
    if (!done.settled()) {
      done.resolve(Buffer.concat(chunks));
    }
  });
  archive.on("error", (error) => {
    if (!done.settled()) {
      done.reject(error);
    }
  });

  const appendResult = safeSync(() => {
    for (const entry of entries) {
      archive.append(entry.content, { name: entry.path });
    }
  });
  if ("error" in appendResult) {
    if (!done.settled()) {
      done.reject(appendResult.error);
    }
    return await done.promise;
  }

  const finalized = (async () => {
    await onRejection(archive.finalize(), (error) => {
      if (!done.settled()) {
        done.reject(error);
      }
    });
    signal.throwIfAborted();
    return await done.promise;
  })();
  return await Promise.race([done.promise, finalized]);
}

function resolveArtifactS3ObjectFromKey(
  value: string,
  userId: string,
): ArtifactS3Object | null {
  if (
    value.startsWith(`artifacts/${encodeURIComponent(userId)}/`) ||
    isArtifactKeyV2(value)
  ) {
    return {
      bucketName: env("R2_USER_ARTIFACTS_BUCKET_NAME"),
      key: value,
    };
  }
  if (!value.startsWith(`uploads/${userId}/`)) {
    return null;
  }
  return {
    bucketName: env("R2_USER_STORAGES_BUCKET_NAME"),
    key: value,
  };
}

function resolveArtifactS3ObjectFromUrl(
  value: string,
  userId: string,
): ArtifactS3Object | null {
  if (!URL.canParse(value)) {
    return null;
  }
  const url = new URL(value);
  const key =
    artifactKeyFromShortOkouUrl(url) ?? url.pathname.replace(/^\/+/, "");
  return resolveArtifactS3ObjectFromKey(key, userId);
}

function artifactSourceUrls(
  artifact: OwnedGoogleDriveArtifact,
): readonly string[] {
  const metadataSourceUrl = artifact.metadata.sourceUrl;
  return [
    ...(artifact.url ? [artifact.url] : []),
    ...(typeof metadataSourceUrl === "string" &&
    metadataSourceUrl !== artifact.url
      ? [metadataSourceUrl]
      : []),
  ];
}

const resolveArtifactS3Object$ = command(
  async (
    { set },
    artifact: OwnedGoogleDriveArtifact,
    owner: SyncArtifactArgs,
    signal: AbortSignal,
  ): Promise<ArtifactS3Object | DriveUploadFailure | null> => {
    const { userId, orgId } = owner;
    const reference =
      artifact.source === "private-file"
        ? { id: artifact.externalId }
        : artifact.url
          ? await set(resolveArtifactFileReference$, artifact.url, signal)
          : null;
    signal.throwIfAborted();
    if (reference) {
      const record = await set(privateArtifactRecord$, reference.id, signal);
      signal.throwIfAborted();
      // Never fall back to a public object if a private file disappeared.
      if (!record && artifact.source === "private-file") {
        return null;
      }
      const resolved = await settle(
        set(
          resolveStoredUpload$,
          { id: reference.id, userId, orgId, resolvePrivateUrl: false },
          record,
          signal,
        ),
        signal,
      );
      if (!resolved.ok) {
        return driveUploadFailure(
          owner.mode,
          record ? "object_head" : "object_lookup",
        );
      }
      const object = resolved.value?.object;
      if (!object) {
        return null;
      }
      return {
        bucketName: object.bucket,
        key: object.key,
        ...(object.etag
          ? { revision: { byteLength: object.size, etag: object.etag } }
          : {}),
      };
    }
    const value = artifact.metadata.s3Key;
    if (typeof value === "string") {
      const s3Object = resolveArtifactS3ObjectFromKey(value, userId);
      if (s3Object) {
        return s3Object;
      }
    }

    for (const sourceUrl of artifactSourceUrls(artifact)) {
      const s3Object = resolveArtifactS3ObjectFromUrl(sourceUrl, userId);
      if (s3Object) {
        return s3Object;
      }
    }

    return null;
  },
);

const resolveHostedArtifactContent$ = command(
  async (
    { get, set },
    artifact: OwnedGoogleDriveArtifact,
    owner: { readonly userId: string; readonly orgId: string },
    signal: AbortSignal,
  ): Promise<ResolvedArtifactContent | null> => {
    const db = set(writeDb$);
    const metadata = hostedArtifactMetadata(artifact.metadata);
    if (!metadata) {
      return null;
    }

    const bucket = optionalEnv("R2_HOSTED_SITES_BUCKET_NAME");
    if (!bucket) {
      return null;
    }

    const isPrivate = artifact.metadata.access === "owner-private-v1";
    const deploymentTable = isPrivate
      ? privateHostedDeployments
      : hostedDeployments;
    const [deployment] = await db
      .select({
        entrypoint: deploymentTable.entrypoint,
        manifest: deploymentTable.manifest,
        r2Prefix: deploymentTable.r2Prefix,
      })
      .from(deploymentTable)
      .where(
        and(
          eq(deploymentTable.id, metadata.deploymentId),
          eq(deploymentTable.userId, owner.userId),
          eq(deploymentTable.orgId, owner.orgId),
          eq(deploymentTable.status, "ready"),
        ),
      )
      .limit(1);

    signal.throwIfAborted();
    if (!deployment) {
      return null;
    }

    if (isPrivate && deployment.manifest.access !== "owner-private-v1") {
      throw new Error("Private hosted deployment has an invalid access policy");
    }
    // A publication that references stylesheets, images, fonts or sibling pages
    // loses them if only its entry document is uploaded. A self-contained page
    // has nothing to bundle, so it stays a page Drive can open on its own.
    const files = Object.values(deployment.manifest.files).sort((a, b) => {
      return a.path.localeCompare(b.path);
    });
    if (files.length > 1) {
      const entries: ZipEntry[] = [];
      for (const file of files) {
        const content = await get(
          downloadHostedSitesS3Buffer(
            bucket,
            hostedSiteFileKey(deployment.r2Prefix, file.path),
          ),
        );
        signal.throwIfAborted();
        entries.push({ path: zipEntryPath(file.path), content });
      }
      return {
        contentType: "application/zip",
        file: await assembleZip(entries, signal),
        filename: `${deployment.manifest.publicSlug}.zip`,
      };
    }

    const filename =
      artifact.filename ?? `${deployment.manifest.publicSlug}.html`;
    const manifestFile = deployment.manifest.files[deployment.entrypoint];
    return {
      contentType:
        artifact.contentType ??
        manifestFile?.contentType ??
        inferMimetype(filename),
      file: await get(
        downloadHostedSitesS3Buffer(
          bucket,
          hostedSiteFileKey(deployment.r2Prefix, deployment.entrypoint),
        ),
      ),
      filename,
    };
  },
);

type DriveTokenResult<T> =
  | { readonly type: "ok"; readonly value: T }
  | { readonly type: "unauthorized" };

type DriveUploadResult<T> =
  | DriveTokenResult<T>
  | { readonly type: "scope-required" }
  | BadRequestResponse;

interface DriveUploadResponse {
  readonly response: Response;
  readonly phase: "upload_session" | "upload_content";
  readonly attempt: "initial" | "after_refresh";
}

type DriveArtifactUploadResult =
  | { readonly type: "ok"; readonly value: DriveUploadResponse }
  | { readonly type: "unauthorized"; readonly failure?: DriveUploadResponse }
  | { readonly type: "scope-required" }
  | DriveSyncResponse;

// A lost receipt can follow a committed write. Never replay the content PUT
// or expose the session URL, storage key or provider exception to the caller.
function driveUploadFailure(
  mode: GoogleDriveUploadMode,
  phase:
    | "object_lookup"
    | "object_head"
    | "token_refresh"
    | "conversion_source"
    | "previous_upload"
    | "folder"
    | "upload_session"
    | "source_open"
    | "upload_content"
    | "finalize"
    | "conversion_verify",
  providerStatus?: number,
  providerReasons?: readonly string[],
) {
  const unconfirmed =
    phase === "upload_content" ||
    phase === "finalize" ||
    phase === "conversion_verify";
  const failure = unconfirmed
    ? httpError(
        503,
        "GOOGLE_DRIVE_UPLOAD_UNCONFIRMED",
        "The upload could not be confirmed. Check Google Drive before trying again.",
      )
    : httpError(
        503,
        "GOOGLE_DRIVE_UPLOAD_UNAVAILABLE",
        "Could not prepare the Google Drive upload. Please try again later.",
      );
  log.warn("Google Drive artifact upload interrupted", {
    operation: "artifact_upload",
    mode,
    phase,
    providerStatus,
    providerReasons,
    errorCode: failure.body.error.code,
  });
  return failure;
}

type DriveUploadFailure = ReturnType<typeof driveUploadFailure>;

async function readDriveMetadata(response: Response, signal: AbortSignal) {
  const body = await settle(
    readBoundedResponseText(response, 64 * 1024, signal),
    signal,
  );
  return body.ok && body.value.kind === "text"
    ? safeJsonParse(body.value.text)
    : undefined;
}

async function findDriveFolder(
  args: {
    readonly accessToken: string;
    readonly parentFolderId: string | null;
    readonly name: string;
    readonly attempt: "initial" | "after_refresh";
  },
  signal: AbortSignal,
): Promise<DriveUploadResult<zInfer<typeof driveFolderSchema> | null>> {
  const url = new URL(GOOGLE_DRIVE_FILES_URL);
  url.searchParams.set(
    "q",
    [
      `mimeType = '${GOOGLE_DRIVE_FOLDER_MIME_TYPE}'`,
      `name = '${escapeQuery(args.name)}'`,
      "trashed = false",
      args.parentFolderId
        ? `'${escapeQuery(args.parentFolderId)}' in parents`
        : "'root' in parents",
    ].join(" and "),
  );
  url.searchParams.set("fields", "files(id,name)");
  url.searchParams.set("pageSize", "1");

  const response = await driveFetch(url, {
    headers: { Authorization: `Bearer ${args.accessToken}` },
    signal,
  });
  if (response.status === 401) {
    return { type: "unauthorized" };
  }
  if (!response.ok) {
    const providerReasons = await readDriveErrorReasons(response, signal);
    // A token refresh cannot add consent. Only these explicit scope reasons
    // justify reconnecting; file permissions, policy and quota failures do not.
    if (isDriveScopeInsufficient(response.status, providerReasons)) {
      log.debug("Google Drive folder lookup requires reconnect", {
        phase: "folder_lookup",
        providerStatus: response.status,
        providerReasons,
        attempt: args.attempt,
      });
      return { type: "scope-required" };
    }
    log.warn("Google Drive folder lookup failed", {
      phase: "folder_lookup",
      providerStatus: response.status,
      providerReasons,
      attempt: args.attempt,
    });
    return badRequestMessage(
      `Google Drive folder lookup failed with HTTP ${String(response.status)}`,
    );
  }
  const parsed = driveFolderListSchema.parse(await response.json());
  return { type: "ok", value: parsed.files[0] ?? null };
}

async function createDriveFolder(
  args: {
    readonly accessToken: string;
    readonly parentFolderId: string | null;
    readonly name: string;
  },
  signal: AbortSignal,
): Promise<DriveUploadResult<zInfer<typeof driveFolderSchema>>> {
  const url = new URL(GOOGLE_DRIVE_FILES_URL);
  url.searchParams.set("fields", "id,name");

  const response = await driveFetch(url, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${args.accessToken}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({
      name: args.name,
      mimeType: GOOGLE_DRIVE_FOLDER_MIME_TYPE,
      ...(args.parentFolderId ? { parents: [args.parentFolderId] } : {}),
    }),
    signal,
  });
  if (response.status === 401) {
    return { type: "unauthorized" };
  }
  if (!response.ok) {
    return badRequestMessage(
      `Google Drive folder creation failed with HTTP ${String(response.status)}`,
    );
  }
  return {
    type: "ok",
    value: driveFolderSchema.parse(await response.json()),
  };
}

async function ensureDriveFolder(
  args: {
    readonly accessToken: string;
    readonly parentFolderId: string | null;
    readonly name: string;
    readonly attempt: "initial" | "after_refresh";
  },
  signal: AbortSignal,
): Promise<DriveUploadResult<zInfer<typeof driveFolderSchema>>> {
  const existing = await findDriveFolder(args, signal);
  if (isBadRequestResponse(existing) || existing.type !== "ok") {
    return existing;
  }
  if (existing.value) {
    return { type: "ok", value: existing.value };
  }
  return await createDriveFolder(args, signal);
}

function artifactFolders(threadId: string | null) {
  return threadId ? ["Okou Artifacts", `chat-${threadId}`] : ["Okou Artifacts"];
}

async function ensureArtifactFolder(
  args: {
    readonly accessToken: string;
    readonly threadId: string | null;
    readonly attempt: "initial" | "after_refresh";
  },
  signal: AbortSignal,
): Promise<DriveUploadResult<string>> {
  let parentFolderId: string | null = null;
  const names = artifactFolders(args.threadId);
  for (const name of names) {
    const folder = await ensureDriveFolder(
      {
        accessToken: args.accessToken,
        parentFolderId,
        name,
        attempt: args.attempt,
      },
      signal,
    );
    if (isBadRequestResponse(folder) || folder.type !== "ok") {
      return folder;
    }
    parentFolderId = folder.value.id;
  }
  if (!parentFolderId) {
    return badRequestMessage(
      "Google Drive artifact folder could not be resolved",
    );
  }
  return { type: "ok", value: parentFolderId };
}

interface DriveUpload extends ResolvedArtifactContent<DriveFile> {
  /** Preflight and folder creation were completed via MCP for this upload. */
  readonly mcpFolderId?: string;
  readonly threadId: string | null;
  readonly runId: string | null;
  readonly fileId: string;
  readonly artifactId?: string;
  readonly conversionTarget: GoogleWorkspaceConversionTarget | undefined;
}

function artifactProperties(args: DriveUpload) {
  return {
    [GOOGLE_DRIVE_ARTIFACT_APP_PROPERTY]: "true",
    ...(args.threadId
      ? { [GOOGLE_DRIVE_THREAD_APP_PROPERTY]: args.threadId }
      : {}),
    ...(args.runId ? { [GOOGLE_DRIVE_RUN_APP_PROPERTY]: args.runId } : {}),
    [GOOGLE_DRIVE_FILE_APP_PROPERTY]: args.fileId,
    ...(args.artifactId
      ? { [GOOGLE_DRIVE_CATALOG_ARTIFACT_APP_PROPERTY]: args.artifactId }
      : {}),
  };
}

async function openDriveUploadSession(
  args: DriveUpload,
  parentFolderId: string,
  accessToken: string,
  signal: AbortSignal,
): Promise<Response> {
  const metadata = JSON.stringify({
    name: args.filename,
    // Naming a Google editor type here is what asks Drive to convert; the
    // upload headers below still declare the uploaded bytes' own type.
    mimeType: args.conversionTarget
      ? GOOGLE_WORKSPACE_MIME_TYPES[args.conversionTarget]
      : args.contentType,
    parents: [parentFolderId],
    appProperties: artifactProperties(args),
  });

  const sessionUrl = new URL(GOOGLE_DRIVE_UPLOAD_URL);
  sessionUrl.searchParams.set("uploadType", "resumable");
  if (args.mcpFolderId) {
    sessionUrl.searchParams.set("supportsAllDrives", "true");
  }
  sessionUrl.searchParams.set("fields", "id,name,mimeType,webViewLink");
  return await driveFetch(sessionUrl, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${accessToken}`,
      "Content-Type": "application/json; charset=UTF-8",
      "X-Upload-Content-Type": args.contentType,
      "X-Upload-Content-Length": String(args.file.byteLength),
    },
    body: metadata,
    signal,
  });
}

// Only open the source once Drive has accepted the session. A token refresh
// starts a new session and needs its own stream for the same object revision.
const uploadArtifactWithToken$ = command(
  async (
    { set },
    args: DriveUpload,
    accessToken: string,
    attempt: DriveUploadResponse["attempt"],
    signal: AbortSignal,
  ): Promise<DriveArtifactUploadResult> => {
    const mode = args.conversionTarget ? "google" : "original";
    let parent = args.mcpFolderId;
    if (!parent) {
      // Check before every new session, including one opened after a 401.
      const previous = await reconcileDriveUpload(
        {
          accessToken,
          fileId: args.fileId,
          target: args.conversionTarget,
          attempt,
        },
        signal,
      );
      signal.throwIfAborted();
      if (previous) {
        return previous;
      }

      const resolved = await settle(
        ensureArtifactFolder(
          { accessToken, threadId: args.threadId, attempt },
          signal,
        ),
        signal,
      );
      if (!resolved.ok) {
        return driveUploadFailure(mode, "folder");
      }
      const folder = resolved.value;
      if (isBadRequestResponse(folder) || folder.type !== "ok") {
        return folder;
      }
      parent = folder.value;
    }
    const opened = await settle(
      openDriveUploadSession(args, parent, accessToken, signal),
      signal,
    );
    if (!opened.ok) {
      return driveUploadFailure(mode, "upload_session");
    }
    const session = opened.value;
    if (!session.ok) {
      return driveUploadResult(session, "upload_session", attempt);
    }
    const location = session.headers.get("location");
    if (!location) {
      return driveUploadFailure(mode, "upload_session", session.status);
    }

    const { byteLength } = args.file;
    let body: Buffer | ReadableStream<Uint8Array> | null;
    if (Buffer.isBuffer(args.file)) {
      body = args.file;
    } else {
      const source = await settle(
        set(openS3ObjectStream$, args.file, signal),
        signal,
      );
      if (!source.ok) {
        return driveUploadFailure(mode, "source_open");
      }
      body = source.value;
    }
    if (body === null) {
      return badRequestMessage(
        "The artifact changed during upload. Try again.",
      );
    }
    // Workers derive Content-Length from native R2 streams. Node's fetch
    // needs the length and duplex option for a streamed request body.
    const streamed = !Buffer.isBuffer(body);
    const nodeStream = streamed && !currentRequestRuntime();
    const response = await settle(
      driveFetch(
        location,
        {
          method: "PUT",
          headers: {
            "Content-Type": args.contentType,
            ...(nodeStream ? { "Content-Length": String(byteLength) } : {}),
            ...(byteLength === 0
              ? {}
              : {
                  "Content-Range": `bytes 0-${String(byteLength - 1)}/${String(byteLength)}`,
                }),
          },
          ...(streamed ? { duplex: "half" } : {}),
          body,
          signal,
        },
        [200, 201],
      ),
      signal,
    );
    return response.ok
      ? driveUploadResult(response.value, "upload_content", attempt)
      : driveUploadFailure(mode, "upload_content");
  },
);

function driveUploadResult(
  response: Response,
  phase: DriveUploadResponse["phase"],
  attempt: DriveUploadResponse["attempt"],
): DriveArtifactUploadResult {
  const value = { response, phase, attempt };
  return response.status === 401
    ? { type: "unauthorized", failure: value }
    : { type: "ok", value };
}

function driveFileResult(
  parsed: zInfer<typeof driveUploadResponseSchema>,
): DriveSyncResult {
  return {
    id: parsed.id,
    name: parsed.name,
    webViewLink: parsed.webViewLink ?? null,
    ...(parsed.mimeType ? { mimeType: parsed.mimeType } : {}),
  };
}

/** Returns whether Drive accepted the discard. */
async function trashDriveFile(
  args: {
    readonly accessToken: string;
    readonly fileId: string;
  },
  signal: AbortSignal,
): Promise<boolean> {
  const response = await driveFetch(
    new URL(`${GOOGLE_DRIVE_FILES_URL}/${args.fileId}`),
    {
      method: "PATCH",
      headers: {
        Authorization: `Bearer ${args.accessToken}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({ trashed: true }),
      signal,
    },
  );
  return response.ok;
}

async function readDriveErrorReasons(
  response: Response,
  signal: AbortSignal,
): Promise<readonly string[]> {
  // Diagnostics must not wait indefinitely after Drive has already rejected the lookup.
  const readSignal = AbortSignal.any([signal, AbortSignal.timeout(1000)]);
  const body = await settle(
    readBoundedResponseText(response, 16 * 1024, readSignal),
    signal,
  );
  const parsed = workspaceImportErrorResponseSchema.safeParse(
    body.ok && body.value.kind === "text"
      ? safeJsonParse(body.value.text)
      : undefined,
  );
  if (!parsed.success) {
    return ["unavailable"];
  }

  // Provider messages, locations and unknown reason values can contain secrets.
  const reasons = new Set(
    [
      ...(parsed.data.error.errors ?? []),
      ...(parsed.data.error.details ?? []),
    ].map((detail) => {
      if (detail.reason === undefined) {
        return "unavailable";
      }
      const reason = driveErrorReasonSchema.safeParse(detail.reason);
      return reason.success ? reason.data : "unrecognized";
    }),
  );
  return reasons.size > 0 ? [...reasons] : ["unavailable"];
}

const previousUploadSchema = zObject({
  files: array(
    driveFileSchema.required({ mimeType: true, appProperties: true }),
  ),
  incompleteSearch: boolean().optional(),
  nextPageToken: string().optional(),
});

function matchesDriveUpload(
  file: zInfer<typeof previousUploadSchema>["files"][number],
  fileId: string,
  targetMimeType: string | undefined,
) {
  return (
    file.appProperties[GOOGLE_DRIVE_FILE_APP_PROPERTY] === fileId &&
    file.appProperties[GOOGLE_DRIVE_ARTIFACT_APP_PROPERTY] === "true" &&
    file.appProperties[GOOGLE_SLIDES_TEXT_IMPORT_PROPERTY] !== "pending-v1" &&
    (targetMimeType
      ? file.mimeType === targetMimeType
      : !isGoogleWorkspaceMimeType(file.mimeType))
  );
}

function previousUploadQuery(fileId: string, mimeType: string | undefined) {
  return [
    `appProperties has { key='${GOOGLE_DRIVE_FILE_APP_PROPERTY}' and value='${escapeQuery(fileId)}' }`,
    `appProperties has { key='${GOOGLE_DRIVE_ARTIFACT_APP_PROPERTY}' and value='true' }`,
    ...(mimeType
      ? [`mimeType = '${mimeType}'`]
      : Object.values(GOOGLE_WORKSPACE_MIME_TYPES).map((type) => {
          return `mimeType != '${type}'`;
        })),
    "trashed = false",
  ].join(" and ");
}

/** The selected account, immutable file/deployment ID and export kind identify a copy. */
async function reconcileDriveUpload(
  args: {
    readonly accessToken: string;
    readonly fileId: string;
    readonly target: GoogleWorkspaceConversionTarget | undefined;
    readonly attempt: "initial" | "after_refresh";
  },
  signal: AbortSignal,
): Promise<
  | DriveSyncResponse
  | { readonly type: "unauthorized" }
  | { readonly type: "scope-required" }
  | null
> {
  const mode = args.target ? "google" : "original";
  const mimeType = args.target
    ? GOOGLE_WORKSPACE_MIME_TYPES[args.target]
    : undefined;
  const url = new URL(GOOGLE_DRIVE_FILES_URL);
  url.searchParams.set("q", previousUploadQuery(args.fileId, mimeType));
  url.searchParams.set(
    "fields",
    "incompleteSearch,nextPageToken,files(id,name,mimeType,webViewLink,appProperties)",
  );
  url.searchParams.set("pageSize", "1");
  url.searchParams.set("orderBy", "createdTime desc");
  const lookup = await settle(
    driveFetch(url, {
      headers: { Authorization: `Bearer ${args.accessToken}` },
      signal,
    }),
    signal,
  );
  if (!lookup.ok) {
    return driveUploadFailure(mode, "previous_upload");
  }
  const response = lookup.value;
  if (response.status === 401) {
    return { type: "unauthorized" };
  }
  if (!response.ok) {
    const providerReasons = await readDriveErrorReasons(response, signal);
    if (isDriveScopeInsufficient(response.status, providerReasons)) {
      log.debug("Google Drive previous upload lookup requires reconnect", {
        phase: "previous_upload",
        mode,
        providerStatus: response.status,
        providerReasons,
        attempt: args.attempt,
      });
      return { type: "scope-required" };
    }
    if (!args.target || response.status >= 500) {
      return driveUploadFailure(
        mode,
        "previous_upload",
        response.status,
        providerReasons,
      );
    }
    log.warn("Google Drive previous conversion lookup failed", {
      phase: "previous_upload",
      mode,
      providerStatus: response.status,
      providerReasons,
      attempt: args.attempt,
    });
    return badRequestMessage(
      `Google Drive could not check previous conversions (HTTP ${String(response.status)}). Try again.`,
    );
  }
  const parsed = previousUploadSchema.safeParse(
    await readDriveMetadata(response, signal),
  );
  if (!parsed.success || parsed.data.incompleteSearch) {
    return driveUploadFailure(mode, "previous_upload", response.status);
  }
  const [existing] = parsed.data.files;
  if (!existing) {
    // Drive can return an empty intermediate page even with pageSize=1.
    return parsed.data.nextPageToken
      ? driveUploadFailure(mode, "previous_upload", response.status)
      : null;
  }
  if (!matchesDriveUpload(existing, args.fileId, mimeType)) {
    return driveUploadFailure(mode, "previous_upload", response.status);
  }
  return args.target
    ? verifyWorkspaceImport(
        {
          accessToken: args.accessToken,
          fileId: existing.id,
          target: args.target,
          discardInvalid: false,
        },
        signal,
      )
    : { status: 200, body: driveFileResult(existing) };
}

/** Read the created resource back; an Office attachment is not a native import. */
async function verifyWorkspaceImport(
  args: {
    readonly accessToken: string;
    readonly fileId: string;
    readonly target: GoogleWorkspaceConversionTarget;
    readonly discardInvalid: boolean;
  },
  signal: AbortSignal,
): Promise<DriveSyncResponse> {
  const url = new URL(
    `${GOOGLE_DRIVE_FILES_URL}/${encodeURIComponent(args.fileId)}`,
  );
  url.searchParams.set("fields", "id,name,mimeType,webViewLink,trashed");
  const lookup = await settle(
    driveFetch(url, {
      headers: { Authorization: `Bearer ${args.accessToken}` },
      signal,
    }),
    signal,
  );
  if (!lookup.ok || !lookup.value.ok) {
    return driveUploadFailure(
      "google",
      "conversion_verify",
      lookup.ok ? lookup.value.status : undefined,
    );
  }
  const response = lookup.value;
  const parsed = driveUploadResponseSchema
    .extend({ mimeType: string().min(1), trashed: boolean().optional() })
    .safeParse(await readDriveMetadata(response, signal));
  if (!parsed.success || parsed.data.id !== args.fileId) {
    return driveUploadFailure("google", "conversion_verify", response.status);
  }
  const result = parsed.data;
  if (
    result.mimeType !== GOOGLE_WORKSPACE_MIME_TYPES[args.target] ||
    result.trashed
  ) {
    if (!args.discardInvalid || result.trashed) {
      return badRequestMessage(
        "The previously converted file is unavailable. Refresh and try again.",
      );
    }
    const removed = await settle(
      trashDriveFile(
        { accessToken: args.accessToken, fileId: args.fileId },
        signal,
      ),
      signal,
    );
    if (!removed.ok) {
      return driveUploadFailure("google", "conversion_verify");
    }
    return badRequestMessage(
      removed.value
        ? "Google did not produce the requested editable format; the unsuccessful copy was removed"
        : "Google did not produce the requested editable format; an unsuccessful copy remains in Drive",
    );
  }
  return {
    status: 200,
    body: {
      id: result.id,
      name: result.name,
      mimeType: result.mimeType,
      webViewLink:
        result.webViewLink ??
        googleWorkspaceEditorUrl(result.id, result.mimeType),
    },
  };
}

type SyncArtifactArgs = {
  /** Only the session-owned chat action can supply a reviewed destination. */
  readonly batch?: {
    readonly actionId: string;
    readonly folderId: string;
    readonly revision: string;
    readonly subject: string;
  };
  readonly answer?: DriveUploadAnswer;
  readonly authorizedConnectionId?: string;
  readonly orgId: string;
  readonly userId: string;
  readonly artifactId: string;
  readonly connectionId?: string;
  readonly mode: GoogleDriveUploadMode;
  readonly chatThreadId: string;
  readonly runId?: string;
};

type NotFoundResponse = ReturnType<typeof notFound>;
type BadRequestResponse = ReturnType<typeof badRequestMessage>;

function driveScopeRequired(recovery: DriveReconnect) {
  return {
    status: 403 as const,
    body: {
      error: {
        code: "GOOGLE_DRIVE_SCOPE_REQUIRED",
        message:
          "Reconnect Google Drive and allow Drive access before uploading artifacts. No file was uploaded.",
      },
      recovery,
    },
  };
}

type DriveScopeRequiredResponse = ReturnType<typeof driveScopeRequired>;

function driveStorageFull() {
  return httpError(
    400,
    "GOOGLE_DRIVE_STORAGE_FULL",
    "Your Google Drive storage is full. Free up space or switch to another account, then try again.",
  );
}

function memberReview(
  review: { approval: DriveUploadApproval } | { oauth: DriveOAuthReview },
) {
  return {
    status: 403,
    body: {
      error: {
        code: "GOOGLE_DRIVE_REVIEW_REQUIRED",
        message: "Review this Google Drive action to continue.",
      },
      ...review,
    },
  } as const;
}

type DriveSyncResponse =
  | ReturnType<typeof memberReview>
  | BadRequestResponse
  | DriveUploadFailure
  | DriveScopeRequiredResponse
  | ReturnType<typeof driveStorageFull>
  | { readonly status: 200; readonly body: DriveSyncResult };

export type DriveSaveResponse = NotFoundResponse | DriveSyncResponse;

function eligibleAccount(
  resolution: DriveConnectorAccountResolution,
  args: SyncArtifactArgs,
  context: FeatureSwitchContext,
): resolution is Extract<
  DriveConnectorAccountResolution,
  { type: "resolved" }
> {
  return (
    resolution.type === "resolved" &&
    (!args.batch ||
      (!args.runId &&
        resolution.connectorSlug === DRIVE_MCP &&
        isFeatureEnabled(FeatureSwitchKey.DriveUploadReview, context)))
  );
}

/**
 * Upload an owned artifact to the caller's authorized Google Drive account.
 *
 * Error mapping:
 *  - 404 "Artifact file not found" — no owned, ready artifact for the id.
 *  - 400 "Google Drive account is unavailable in this Chat" — no eligible
 *    account for the Chat or the requested account is no longer selected.
 *  - 400 "Connect Google Drive before syncing artifacts" — the account
 *    needs reconnection or has no usable credentials.
 *  - 400 "This artifact file cannot be synced to Google Drive" — file
 *    location is missing or doesn't match a caller-owned artifact prefix.
 *  - 400 `GOOGLE_DRIVE_STORAGE_FULL` — the destination is out of space.
 *  - 400 "Google Drive upload failed with HTTP <status>" — upload error
 *    after refresh-token retry exhausted.
 *  - 403 `GOOGLE_DRIVE_SCOPE_REQUIRED` — exact-account consent is needed.
 *  - 503 — preparation failed or a possible write could not be confirmed.
 *  - 200 with `{ id, name, webViewLink }`.
 */
export const syncArtifactToGoogleDrive$ = command(
  async (
    { set },
    args: SyncArtifactArgs,
    signal: AbortSignal,
  ): Promise<DriveSaveResponse> => {
    const featureSwitchContext = await set(
      loadUserFeatureSwitchContext$,
      args.orgId,
      args.userId,
      signal,
    );
    signal.throwIfAborted();
    const artifact = args.batch
      ? await set(
          ownedDriveFileById$,
          { ...args, fileId: args.artifactId, threadId: args.chatThreadId },
          signal,
        )
      : await set(ownedGoogleDriveArtifact$, args, signal);
    signal.throwIfAborted();
    if (!artifact) {
      return notFound("Artifact file not found");
    }
    const target =
      args.mode === "google"
        ? googleWorkspaceConversion(artifact.filename ?? "")?.target
        : undefined;
    if (args.mode === "google" && !target) {
      return badRequestMessage(
        "This file cannot be converted to a Google editor format",
      );
    }
    const resolution = await set(
      chatGoogleDriveAccount$,
      { ...args, threadId: args.chatThreadId, featureSwitchContext },
      signal,
    );
    signal.throwIfAborted();
    if (!eligibleAccount(resolution, args, featureSwitchContext)) {
      return badRequestMessage(
        "Google Drive account is unavailable in this Chat",
      );
    }
    if ((args.answer || args.authorizedConnectionId) && !args.connectionId) {
      return badRequestMessage("Choose a Google Drive account to continue.");
    }
    if (resolution.connectorSlug === DRIVE_MCP) {
      if (await set(driveActionDenied$, args, "save", signal)) {
        return badRequestMessage("Google Drive access is disabled");
      }
    } else if (args.answer || args.authorizedConnectionId) {
      return badRequestMessage("This Drive approval is no longer available");
    }
    const connection = await set(
      loadDriveConnection$,
      {
        orgId: args.orgId,
        userId: args.userId,
        resolution,
        featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    if (connection.type === "disconnected") {
      if (
        connection.recovery.action === "reconnect" &&
        connection.recovery.connectorSlug === DRIVE_MCP
      ) {
        return driveScopeRequired(connection.recovery);
      }
      return badRequestMessage("Connect Google Drive before syncing artifacts");
    }

    return await set(
      uploadResolvedArtifact$,
      {
        args,
        artifact,
        target,
        tokens: connection.tokens,
        featureSwitchContext,
      },
      signal,
    );
  },
);

function prepareDriveUpload(
  content: ResolvedArtifactContent,
  target: GoogleWorkspaceConversionTarget | undefined,
): BadRequestResponse | ResolvedArtifactContent {
  if (!target) {
    return content;
  }
  const prepared = prepareGoogleWorkspaceImport(content, target);
  return prepared.ok ? prepared : badRequestMessage(prepared.message);
}

async function logTerminalDriveUploadFailure(
  upload: DriveUploadResponse,
  signal: AbortSignal,
): Promise<void> {
  const providerReasons = await readDriveErrorReasons(upload.response, signal);
  signal.throwIfAborted();
  log.warn("Google Drive artifact upload failed", {
    operation: "artifact_upload",
    phase: upload.phase,
    providerStatus: upload.response.status,
    providerReasons,
    attempt: upload.attempt,
  });
}

async function isUnsupportedConversion(
  response: Response,
  signal: AbortSignal,
): Promise<boolean> {
  // The conversion decision retains its original full-body parser and uses the request lifetime.
  const body = await settle(
    readBoundedResponseText(response, Infinity, signal),
    signal,
  );
  if (!body.ok || body.value.kind !== "text") {
    return false;
  }
  const parsed = conversionErrorResponseSchema.safeParse(
    safeJsonParse(body.value.text),
  );
  return (
    parsed.success &&
    (parsed.data.error.errors ?? []).some((entry) => {
      return entry.reason === UNSUPPORTED_CONVERSION_REASON;
    })
  );
}

async function finishDriveUpload(
  args: {
    readonly upload: DriveUploadResponse;
    readonly accessToken: string;
    readonly recovery: DriveReconnect;
    readonly resumableOnly: boolean;
    readonly conversionTarget: GoogleWorkspaceConversionTarget | undefined;
  },
  signal: AbortSignal,
): Promise<DriveSyncResponse> {
  const { upload, accessToken, recovery, conversionTarget } = args;
  const { response } = upload;
  const mode = conversionTarget ? "google" : "original";
  if (!response.ok) {
    if (response.status >= 500) {
      const providerReasons = await readDriveErrorReasons(response, signal);
      return driveUploadFailure(
        mode,
        upload.phase,
        response.status,
        providerReasons,
      );
    }
    // Conversion owns the original body when it needs the full provider error.
    // Other failures give their only stream to the bounded diagnostics reader.
    const diagnostics = conversionTarget ? response.clone() : response;
    const [unsupportedConversion, providerReasons] = await Promise.all([
      conversionTarget !== undefined &&
        isUnsupportedConversion(response, signal),
      readDriveErrorReasons(diagnostics, signal),
    ]);
    signal.throwIfAborted();
    if (isDriveScopeInsufficient(response.status, providerReasons)) {
      log.debug("Google Drive artifact upload requires reconnect", {
        operation: "artifact_upload",
        mode,
        phase: upload.phase,
        providerStatus: response.status,
        providerReasons,
        attempt: upload.attempt,
      });
      return driveScopeRequired(recovery);
    }
    if (
      response.status === 403 &&
      providerReasons.includes("storageQuotaExceeded")
    ) {
      return driveStorageFull();
    }
    log.warn("Google Drive artifact upload failed", {
      operation: "artifact_upload",
      mode,
      phase: upload.phase,
      providerStatus: response.status,
      providerReasons,
      attempt: upload.attempt,
    });
    if (unsupportedConversion) {
      return badRequestMessage(
        "Google could not convert this document or spreadsheet",
      );
    }
    return badRequestMessage(
      `Google Drive upload failed with HTTP ${String(response.status)}`,
    );
  }
  const receipt = driveUploadResponseSchema.safeParse(
    await readDriveMetadata(response, signal),
  );
  if (!receipt.success) {
    return driveUploadFailure(mode, "finalize", response.status);
  }
  if (conversionTarget && args.resumableOnly) {
    // Verify the type from the final receipt without issuing further writes.
    if (
      receipt.data.mimeType !== GOOGLE_WORKSPACE_MIME_TYPES[conversionTarget]
    ) {
      return driveUploadFailure("google", "conversion_verify");
    }
    return { status: 200, body: driveFileResult(receipt.data) };
  }
  if (conversionTarget) {
    return await verifyWorkspaceImport(
      {
        accessToken,
        fileId: receipt.data.id,
        target: conversionTarget,
        discardInvalid: true,
      },
      signal,
    );
  }
  return { status: 200, body: driveFileResult(receipt.data) };
}

const uploadArtifactWithRefresh$ = command(
  async (
    { set },
    params: {
      readonly tokens: ConnectorTokens;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly orgId: string;
      readonly userId: string;
      readonly upload: DriveUpload;
    },
    signal: AbortSignal,
  ) => {
    const { tokens, featureSwitchContext, orgId, userId, upload } = params;
    let accessToken = tokens.accessToken;
    let result = await set(
      uploadArtifactWithToken$,
      upload,
      accessToken,
      "initial",
      signal,
    );
    signal.throwIfAborted();
    if ("type" in result && result.type === "unauthorized") {
      const refreshed = await set(
        refreshDriveAccessToken$,
        { connection: tokens.connection, featureSwitchContext, orgId, userId },
        signal,
      );
      signal.throwIfAborted();
      if (refreshed.type === "ok") {
        accessToken = refreshed.accessToken;
        result = await set(
          uploadArtifactWithToken$,
          upload,
          accessToken,
          "after_refresh",
          signal,
        );
        signal.throwIfAborted();
      }
    }
    return { accessToken, result };
  },
);

const prepareArtifactUpload$ = command(
  async (
    { set },
    artifact: OwnedGoogleDriveArtifact,
    args: SyncArtifactArgs,
    target: GoogleWorkspaceConversionTarget | undefined,
    signal: AbortSignal,
  ): Promise<
    | ResolvedArtifactContent<DriveFile>
    | BadRequestResponse
    | DriveUploadFailure
    | null
  > => {
    const hostedContent = await set(
      resolveHostedArtifactContent$,
      artifact,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (hostedContent) {
      return prepareDriveUpload(hostedContent, target);
    }
    if (artifact.metadata.access === "owner-private-v1") {
      return null;
    }
    const resolved = await settle(
      set(resolveArtifactS3Object$, artifact, args, signal),
      signal,
    );
    if (!resolved.ok) {
      return driveUploadFailure(args.mode, "object_lookup");
    }
    const s3Object = resolved.value;
    if (!s3Object || "status" in s3Object) {
      return s3Object;
    }
    const filename = artifact.filename ?? artifact.externalId;
    const contentType = artifact.contentType ?? inferMimetype(filename);
    const { bucketName: bucket, key } = s3Object;
    // References already carry the authorized HEAD. Older direct keys need
    // their size and validator before we can declare the Drive session.
    let byteLength = s3Object.revision?.byteLength;
    let etag = s3Object.revision?.etag;
    if (byteLength === undefined) {
      const metadata = await settle(
        set(s3ObjectHead$, bucket, key, signal),
        signal,
      );
      if (!metadata.ok) {
        return driveUploadFailure(args.mode, "object_head");
      }
      const head = metadata.value;
      if (head.kind === "missing") {
        return null;
      }
      byteLength = head.contentLength;
      etag = head.etag;
    }
    if (target) {
      // Conversion requires a buffer. Check the authorized size before GET
      // and enforce the same cap during GET in case the object changed.
      const maxBytes = googleImportMaxBytes(target);
      if (byteLength !== undefined && byteLength > maxBytes) {
        return badRequestMessage(GOOGLE_IMPORT_TOO_LARGE);
      }
      const download = await settle(
        set(downloadS3BufferWithMaxBytes$, { bucket, key, maxBytes }, signal),
        signal,
      );
      if (!download.ok) {
        return download.error instanceof S3ObjectSizeLimitError
          ? badRequestMessage(GOOGLE_IMPORT_TOO_LARGE)
          : driveUploadFailure("google", "conversion_source");
      }
      return prepareDriveUpload(
        { filename, contentType, file: download.value },
        target,
      );
    }
    if (byteLength === undefined || !etag) {
      return null;
    }
    return { filename, contentType, file: { bucket, key, byteLength, etag } };
  },
);

// A batch can only refer to an owned, already uploaded original. HEAD pins
// the object version without reading the contents into the approval record.
function driveFileRevision(content: ResolvedArtifactContent<DriveFile>) {
  if (Buffer.isBuffer(content.file)) {
    return;
  }
  const { bucket, key, byteLength, etag } = content.file;
  return uploadFingerprint(
    [content.filename, content.contentType, bucket, key, byteLength, etag],
    null,
  );
}

export const snapshotDriveFile$ = command(
  async (
    { set },
    args: { orgId: string; userId: string; threadId: string; fileId: string },
    signal: AbortSignal,
  ) => {
    const artifact = await set(ownedDriveFileById$, args, signal);
    if (!artifact) {
      return;
    }
    const content = await set(
      prepareArtifactUpload$,
      artifact,
      {
        orgId: args.orgId,
        userId: args.userId,
        artifactId: args.fileId,
        chatThreadId: args.threadId,
        mode: "original",
      },
      undefined,
      signal,
    );
    if (!content || "status" in content || !content.file.byteLength) {
      return;
    }
    const revision = driveFileRevision(content);
    if (!revision) {
      return;
    }
    return {
      id: args.fileId,
      name: content.filename,
      size: content.file.byteLength,
      revision,
      resumable: content.file.byteLength > MAX_INLINE_ARTIFACT_BYTES,
    };
  },
);

const uploadResolvedArtifact$ = command(
  async (
    { set },
    params: {
      readonly args: SyncArtifactArgs;
      readonly artifact: OwnedGoogleDriveArtifact;
      readonly target: GoogleWorkspaceConversionTarget | undefined;
      readonly tokens: ConnectorTokens;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<DriveSyncResponse> => {
    const { args, artifact, target, tokens, featureSwitchContext } = params;
    const content = await set(
      prepareArtifactUpload$,
      artifact,
      args,
      target,
      signal,
    );
    if (!content) {
      return badRequestMessage(
        "This artifact file cannot be synced to Google Drive",
      );
    }

    if ("status" in content) {
      return content;
    }
    if (
      args.batch &&
      (tokens.connection.externalId !== args.batch.subject ||
        args.batch.revision !== driveFileRevision(content))
    ) {
      return badRequestMessage(
        "The file or Google Drive account changed. Request a new review.",
      );
    }
    const upload = {
      artifactId: args.artifactId,
      threadId: artifact.threadId ?? null,
      runId: artifact.runId,
      fileId: artifact.externalId,
      filename: content.filename,
      contentType: content.contentType,
      conversionTarget: target,
      file: content.file,
    };
    const request = { args, upload, tokens, featureSwitchContext };
    if (tokens.connection.connectorSlug === DRIVE_MCP) {
      return upload.file.byteLength <= MAX_INLINE_ARTIFACT_BYTES
        ? set(uploadMemberMcp$, request, signal)
        : set(uploadLargeCopy$, request, signal);
    }
    return set(uploadMemberRest$, request, signal);
  },
);

interface MemberUpload {
  readonly args: SyncArtifactArgs;
  readonly upload: DriveUpload;
  readonly tokens: ConnectorTokens;
  readonly featureSwitchContext: FeatureSwitchContext;
}

const uploadMemberRest$ = command(
  async (
    { set },
    request: MemberUpload,
    signal: AbortSignal,
  ): Promise<DriveSyncResponse> => {
    const { args, upload, tokens, featureSwitchContext } = request;
    if (tokens.connection.connectorSlug !== "google-drive") {
      return badRequestMessage("A separate Drive connection is required");
    }
    const target = upload.conversionTarget;
    const { accessToken, result } = await set(
      uploadArtifactWithRefresh$,
      {
        tokens,
        featureSwitchContext,
        orgId: args.orgId,
        userId: args.userId,
        upload,
      },
      signal,
    );
    signal.throwIfAborted();

    if ("status" in result) {
      return result;
    }
    if (result.type === "unauthorized") {
      if (result.failure) {
        await logTerminalDriveUploadFailure(result.failure, signal);
      }
      signal.throwIfAborted();
      return badRequestMessage("Google Drive upload failed with HTTP 401");
    }
    if (result.type === "scope-required") {
      return driveScopeRequired(driveReconnect(tokens.connection));
    }

    return await finishDriveUpload(
      {
        upload: result.value,
        accessToken,
        recovery: driveReconnect(tokens.connection),
        resumableOnly: !!upload.mcpFolderId,
        conversionTarget: target,
      },
      signal,
    );
  },
);

// Resumable media is the only member save that needs a second grant.
// Decide from the prepared length, never from a failed or refused MCP call.
const uploadLargeCopy$ = command(
  async (
    { set },
    request: MemberUpload,
    signal: AbortSignal,
  ): Promise<DriveSyncResponse> => {
    const { args, tokens, featureSwitchContext } = request;
    const source = tokens.connection;
    const email = source.externalEmail;
    const unavailable = badRequestMessage(
      "Confirm the same Google Drive account before uploading this file.",
    );
    if (
      !email ||
      !source.externalId ||
      (args.answer && !args.authorizedConnectionId)
    ) {
      return unavailable;
    }
    const match = await set(
      matchingDriveOAuth$,
      args,
      source.connectorId,
      signal,
    );
    if (
      !match ||
      (match.connectionId && !match.allowed) ||
      (args.authorizedConnectionId &&
        args.authorizedConnectionId !== match.connectionId)
    ) {
      return unavailable;
    }
    const connectionId = match.connectionId;
    if (!connectionId) {
      return memberReview({ oauth: { action: "connect", email } });
    }
    const reconnect = memberReview({
      oauth: { action: "reconnect", connectionId, email },
    });
    if (match.needsReconnect) {
      return reconnect;
    }
    if (!args.authorizedConnectionId) {
      return memberReview({
        oauth: { action: "confirm", connectionId, email },
      });
    }
    const grant = await set(
      loadDriveConnection$,
      {
        orgId: args.orgId,
        userId: args.userId,
        featureSwitchContext,
        resolution: {
          type: "resolved",
          connectorSlug: "google-drive",
          connectorId: connectionId,
        },
      },
      signal,
    );
    if (grant.type !== "ready") {
      return reconnect;
    }
    const credential = grant.tokens.connection;
    if (
      credential.externalId !== source.externalId ||
      credential.runtimeMethod.authMethodId !== "oauth"
    ) {
      return unavailable;
    }
    if (
      !credential.oauthScopes?.some((scope) => {
        return scope === "https://www.googleapis.com/auth/drive";
      })
    ) {
      return reconnect;
    }
    // Consent covers the byte transfer. Search and directory creation
    // continue to use Google Drive MCP and its own approval steps.
    return set(
      uploadMemberMcp$,
      { ...request, ordinaryGrant: grant.tokens },
      signal,
    );
  },
);

const driveUploadBytes$ = command(
  async ({ set }, source: DriveFile, signal: AbortSignal) => {
    if (Buffer.isBuffer(source)) {
      return source;
    }
    const stream = await set(openS3ObjectStream$, source, signal);
    if (!stream) {
      return null;
    }
    const bytes = Buffer.alloc(source.byteLength);
    let offset = 0;
    for await (const chunk of stream) {
      signal.throwIfAborted();
      if (chunk.byteLength > bytes.length - offset) {
        return null;
      }
      bytes.set(chunk, offset);
      offset += chunk.byteLength;
    }
    return offset === bytes.length ? bytes : null;
  },
);

const uploadMemberMcp$ = command(
  async (
    { set },
    request: MemberUpload & { readonly ordinaryGrant?: ConnectorTokens },
    signal: AbortSignal,
  ): Promise<DriveSyncResponse> => {
    const { args, upload, tokens, featureSwitchContext } = request;
    const { connection } = tokens;
    const { externalEmail, externalId, connectorId } = connection;
    const { ordinaryGrant } = request;
    if (
      !externalEmail ||
      !externalId ||
      (args.authorizedConnectionId && !ordinaryGrant)
    ) {
      return badRequestMessage("Check the selected Google Drive account.");
    }
    let bytes: Buffer | null = null;
    if (!ordinaryGrant || Buffer.isBuffer(upload.file)) {
      const content = await settle(
        set(driveUploadBytes$, upload.file, signal),
        signal,
      );
      if (!content.ok || !content.value) {
        return driveUploadFailure(args.mode, "source_open");
      }
      bytes = content.value;
    }
    let accessToken = tokens.accessToken;
    if (
      connection.tokenExpiresAt &&
      connection.tokenExpiresAt.getTime() <= now() + 60_000
    ) {
      const refreshed = await set(
        refreshDriveAccessToken$,
        {
          connection,
          featureSwitchContext,
          orgId: args.orgId,
          userId: args.userId,
        },
        signal,
      );
      if (refreshed.type === "reconnect-required") {
        return driveScopeRequired(driveReconnect(connection));
      }
      if (refreshed.type !== "ok") {
        return driveUploadFailure(
          args.mode,
          "token_refresh",
          refreshed.providerStatus,
        );
      }
      accessToken = refreshed.accessToken;
    }
    const targetType = upload.conversionTarget
      ? GOOGLE_WORKSPACE_MIME_TYPES[upload.conversionTarget]
      : undefined;
    const result = await set(
      saveDriveMcp$,
      {
        orgId: args.orgId,
        userId: args.userId,
        chatThreadId: args.chatThreadId,
        connectionId: connectorId,
        email: externalEmail,
        accessToken,
        answer: args.answer,
        bytes,
        metadata: {
          authorizedConnectionId: ordinaryGrant?.connection.connectorId,
          source: Buffer.isBuffer(upload.file) ? undefined : upload.file,
          artifactId: args.artifactId,
          subject: externalId,
          ...(args.batch
            ? {
                destination: {
                  id: args.batch.folderId,
                  actionId: args.batch.actionId,
                },
              }
            : {}),
          folders: artifactFolders(upload.threadId),
          properties: artifactProperties(upload),
          title: upload.filename,
          contentType: upload.contentType,
          targetType,
          query: previousUploadQuery(upload.fileId, targetType),
        },
      },
      signal,
    );
    return set(
      finishMemberMcp$,
      { request, result, targetType, externalEmail },
      signal,
    );
  },
);

const finishMemberMcp$ = command(
  async (
    { set },
    {
      request,
      result,
      targetType,
      externalEmail,
    }: {
      readonly request: MemberUpload & {
        readonly ordinaryGrant?: ConnectorTokens;
      };
      readonly result: DriveMcpResult;
      readonly targetType: string | undefined;
      readonly externalEmail: string;
    },
    signal: AbortSignal,
  ): Promise<DriveSyncResponse> => {
    const {
      upload,
      args,
      ordinaryGrant,
      tokens: { connection },
    } = request;
    switch (result.kind) {
      case "resumable": {
        if (!ordinaryGrant) {
          return badRequestMessage("A separate Drive connection is required");
        }
        const response = await set(
          uploadMemberRest$,
          {
            ...request,
            tokens: ordinaryGrant,
            upload: { ...upload, mcpFolderId: result.parent },
          },
          signal,
        );
        return response.status === 403
          ? memberReview({
              oauth: {
                action: "reconnect",
                email: externalEmail,
                connectionId: ordinaryGrant.connection.connectorId,
              },
            })
          : response;
      }
      case "approval": {
        return memberReview({ approval: result.approval });
      }
      case "stale": {
        return badRequestMessage(
          "This Drive approval no longer matches the current file.",
        );
      }
      case "refused": {
        return badRequestMessage("Google Drive did not allow this action.");
      }
      case "reconnect": {
        return driveScopeRequired(driveReconnect(connection));
      }
      case "unconfirmed": {
        return driveUploadFailure(args.mode, "finalize");
      }
      case "unavailable": {
        return driveUploadFailure(args.mode, "previous_upload");
      }
      case "saved": {
        const saved = result.file;
        if (
          result.existing &&
          !matchesDriveUpload(saved, upload.fileId, targetType)
        ) {
          return driveUploadFailure(args.mode, "previous_upload");
        }
        if (
          targetType
            ? saved.mimeType !== targetType
            : isGoogleWorkspaceMimeType(saved.mimeType)
        ) {
          return badRequestMessage(
            "Google did not return the requested format. Check the copy in Drive.",
          );
        }
        return {
          status: 200,
          body: driveFileResult({
            ...saved,
            webViewLink:
              saved.webViewLink ??
              googleWorkspaceEditorUrl(saved.id, saved.mimeType),
          }),
        };
      }
    }
  },
);
