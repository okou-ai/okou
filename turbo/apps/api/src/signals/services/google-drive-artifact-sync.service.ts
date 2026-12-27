import { accept, HttpStatusError } from "@okouai/connectors/accept";
import {
  GOOGLE_WORKSPACE_MIME_TYPES,
  googleWorkspaceConversion,
  type GoogleDriveUploadMode,
  type GoogleWorkspaceConversionTarget,
} from "@okouai/core/google-workspace-conversion";
import { prepareGoogleWorkspaceImport } from "./google-workspace-import.service";
import type {
  ChatThreadArtifactGoogleDriveRecovery,
  ChatThreadArtifactGoogleDriveSync,
} from "@okouai/api-contracts/contracts/chat-threads";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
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
  downloadS3Buffer,
  openS3ObjectStream$,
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
import { resolveArtifactFileReference$ } from "./private-artifact-storage.service";
import { uploadedArtifactObject$ } from "./uploaded-artifact.service";
import {
  ownedGoogleDriveArtifact$,
  chatGoogleDriveAccount$,
  type DriveConnectorAccountResolution,
} from "./artifact-google-drive-authorization.service";

const log = logger("api:google-drive-artifact-sync");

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
const GOOGLE_DRIVE_ACCESS_TOKEN_ENVIRONMENT_NAME = "GOOGLE_DRIVE_TOKEN";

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
  | { readonly type: "unavailable" };

function artifactKey(runId: string, fileId: string): string {
  return `${runId}:${fileId}`;
}

function escapeQuery(value: string): string {
  return value.replace(/\\/g, String.raw`\\`).replace(/'/g, String.raw`\'`);
}

function isGoogleWorkspaceMimeType(mimeType: string | undefined): boolean {
  return Object.values(GOOGLE_WORKSPACE_MIME_TYPES).some((mime) => {
    return mime === mimeType;
  });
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

const loadDriveConnection$ = command(
  async (
    { set },
    args: {
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly orgId: string;
      readonly userId: string;
    } & ({ readonly threadId: string } | { readonly connectorId: string }),
    signal: AbortSignal,
  ): Promise<DriveConnectionLoadResult> => {
    const resolution: DriveConnectorAccountResolution =
      "connectorId" in args
        ? { type: "resolved", connectorId: args.connectorId }
        : await set(chatGoogleDriveAccount$, args, signal);
    signal.throwIfAborted();
    if (resolution.type !== "resolved") {
      return {
        type: "disconnected",
        recovery: { action: resolution.type },
      };
    }
    const catalogPlan = connectorRuntimeAuthSelectionReadPlan({
      connectorSlugs: ["google-drive"],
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
      connectorSlug: "google-drive",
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
    if (connection.needsReconnect) {
      return {
        type: "disconnected",
        recovery: {
          action: "reconnect",
          connectionId: connection.connectorId,
        },
      };
    }
    const accessTokenValueRef = builtinConnectorCredentialRuntimeValueRef(
      connection,
      GOOGLE_DRIVE_ACCESS_TOKEN_ENVIRONMENT_NAME,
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
        runtimeEnvironmentName: GOOGLE_DRIVE_ACCESS_TOKEN_ENVIRONMENT_NAME,
        persist: {},
      },
      signal,
    );
    if (refreshed.kind === "ok") {
      return { type: "ok", accessToken: refreshed.accessToken };
    }
    return refreshed.kind === "reconnect-required"
      ? { type: "reconnect-required" }
      : { type: "unavailable" };
  },
);

type DriveListResult =
  | { readonly type: "ok"; readonly files: zInfer<typeof driveFileSchema>[] }
  | { readonly type: "unauthorized" };

async function listArtifactFiles(
  args: {
    readonly accessToken: string;
    readonly threadId: string;
    readonly source?: DriveArtifactStatusSource;
  },
  _signal: AbortSignal,
): Promise<DriveListResult> {
  const url = new URL(GOOGLE_DRIVE_FILES_URL);
  url.searchParams.set(
    "q",
    [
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
    ].join(" and "),
  );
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
      const originalUploaded =
        existing?.originalUploaded === true || !isNativeWorkspace;
      // Retain both actions' completion while preferring the native editor link.
      if (existing && isGoogleWorkspaceMimeType(existing.mimeType)) {
        map.set(key, { ...existing, originalUploaded });
        continue;
      }
      map.set(key, { ...entry, originalUploaded });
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
    const connection = await set(
      loadDriveConnection$,
      {
        orgId: args.orgId,
        userId: args.userId,
        threadId: args.threadId,
        featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    if (connection.type === "disconnected") {
      return connection;
    }
    const { tokens } = connection;
    // Schema-parse failure or transient network error is an unknown provider
    // outcome rather than a failure of the whole artifacts response.
    let listed = await tapError(
      listArtifactFiles(
        {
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
          recovery: {
            action: "reconnect",
            connectionId: tokens.connection.connectorId,
          },
        };
      }
      listed =
        refreshed?.type === "ok"
          ? await tapError(
              listArtifactFiles(
                {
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
      syncedByKey: buildStatusMap(listed.files),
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
  id: string(),
  name: string(),
  webViewLink: string().nullable().optional(),
  mimeType: string().optional(),
});

interface ArtifactFileRow {
  readonly runId: string | null;
  readonly threadId?: string | null;
  readonly source: string;
  readonly externalId: string;
  readonly filename: string | null;
  readonly contentType: string | null;
  readonly url: string | null;
  readonly metadata: Record<string, unknown>;
}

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

interface DriveUploadPlan {
  readonly content: ResolvedArtifactContent<DriveFile>;
  readonly conversionTarget?: GoogleWorkspaceConversionTarget;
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

function artifactSourceUrls(artifact: ArtifactFileRow): readonly string[] {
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
    artifact: ArtifactFileRow,
    owner: { readonly userId: string; readonly orgId: string },
    signal: AbortSignal,
  ): Promise<ArtifactS3Object | null> => {
    const { userId, orgId } = owner;
    const reference = artifact.url
      ? await set(resolveArtifactFileReference$, artifact.url, signal)
      : null;
    signal.throwIfAborted();
    if (reference) {
      const object = await set(
        uploadedArtifactObject$,
        { id: reference.id, userId, orgId, resolvePrivateUrl: false },
        signal,
      );
      signal.throwIfAborted();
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
    artifact: ArtifactFileRow,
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
  | BadRequestResponse;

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

async function createDriveFolder(args: {
  readonly accessToken: string;
  readonly parentFolderId: string | null;
  readonly name: string;
}): Promise<DriveUploadResult<zInfer<typeof driveFolderSchema>>> {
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
  return await createDriveFolder(args);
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
  const names = args.threadId
    ? ["Okou Artifacts", `chat-${args.threadId}`]
    : ["Okou Artifacts"];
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
  readonly threadId: string | null;
  readonly runId: string | null;
  readonly fileId: string;
  readonly artifactId?: string;
  readonly targetMimeType?: string | undefined;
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
    mimeType: args.targetMimeType ?? args.contentType,
    parents: [parentFolderId],
    appProperties: {
      [GOOGLE_DRIVE_ARTIFACT_APP_PROPERTY]: "true",
      ...(args.threadId
        ? { [GOOGLE_DRIVE_THREAD_APP_PROPERTY]: args.threadId }
        : {}),
      ...(args.runId ? { [GOOGLE_DRIVE_RUN_APP_PROPERTY]: args.runId } : {}),
      [GOOGLE_DRIVE_FILE_APP_PROPERTY]: args.fileId,
      ...(args.artifactId
        ? { [GOOGLE_DRIVE_CATALOG_ARTIFACT_APP_PROPERTY]: args.artifactId }
        : {}),
    },
  });

  const sessionUrl = new URL(GOOGLE_DRIVE_UPLOAD_URL);
  sessionUrl.searchParams.set("uploadType", "resumable");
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
    const folder = await ensureArtifactFolder(
      { accessToken, threadId: args.threadId, attempt },
      signal,
    );
    if (isBadRequestResponse(folder) || folder.type !== "ok") {
      return folder;
    }
    const session = await openDriveUploadSession(
      args,
      folder.value,
      accessToken,
      signal,
    );
    signal.throwIfAborted();
    if (!session.ok) {
      return driveUploadResult(session, "upload_session", attempt);
    }
    const location = session.headers.get("location");
    if (!location) {
      return badRequestMessage("Google Drive did not open an upload session");
    }

    const { byteLength } = args.file;
    const body = Buffer.isBuffer(args.file)
      ? args.file
      : await set(openS3ObjectStream$, args.file, signal);
    if (body === null) {
      return badRequestMessage(
        "The artifact changed during upload. Try again.",
      );
    }
    // Workers derive Content-Length from native R2 streams. Node's fetch
    // needs the length and duplex option for a streamed request body.
    const nodeStream = !Buffer.isBuffer(body) && !currentRequestRuntime();
    const response = await driveFetch(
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
        ...(nodeStream ? { duplex: "half" } : {}),
        body,
        signal,
      },
      [200, 201],
    );
    return driveUploadResult(response, "upload_content", attempt);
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

async function parseUploadResponse(
  response: Response,
): Promise<DriveSyncResult | BadRequestResponse> {
  if (!response.ok) {
    return badRequestMessage(
      `Google Drive upload failed with HTTP ${String(response.status)}`,
    );
  }
  const parsed = driveUploadResponseSchema.parse(await response.json());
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
  _signal: AbortSignal,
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

/** Reuse an existing editable copy after a retry or a stale preview refresh. */
async function findWorkspaceImport(
  args: {
    readonly accessToken: string;
    readonly fileId: string;
    readonly target: GoogleWorkspaceConversionTarget;
    readonly attempt: "initial" | "after_refresh";
  },
  signal: AbortSignal,
): Promise<
  | DriveTokenResult<zInfer<typeof driveFileSchema> | null>
  | { readonly type: "scope-required" }
  | { readonly type: "unavailable"; readonly httpStatus: number }
> {
  const url = new URL(GOOGLE_DRIVE_FILES_URL);
  url.searchParams.set(
    "q",
    [
      `appProperties has { key='${GOOGLE_DRIVE_FILE_APP_PROPERTY}' and value='${escapeQuery(args.fileId)}' }`,
      `mimeType = '${GOOGLE_WORKSPACE_MIME_TYPES[args.target]}'`,
      "trashed = false",
    ].join(" and "),
  );
  url.searchParams.set(
    "fields",
    "files(id,name,mimeType,webViewLink,appProperties)",
  );
  url.searchParams.set("pageSize", "1");
  url.searchParams.set("orderBy", "createdTime desc");
  const response = await driveFetch(url, {
    headers: { Authorization: `Bearer ${args.accessToken}` },
    signal,
  });
  if (response.status === 401) {
    return { type: "unauthorized" };
  }
  if (!response.ok) {
    const providerReasons = await readDriveErrorReasons(response, signal);
    if (isDriveScopeInsufficient(response.status, providerReasons)) {
      log.debug("Google Drive previous conversion lookup requires reconnect", {
        providerStatus: response.status,
        providerReasons,
        attempt: args.attempt,
      });
      return { type: "scope-required" };
    }
    log.warn("Google Drive previous conversion lookup failed", {
      providerStatus: response.status,
      providerReasons,
      attempt: args.attempt,
    });
    return { type: "unavailable", httpStatus: response.status };
  }
  const files = driveFileListSchema.parse(await response.json()).files;
  const existing = files.find((file) => {
    return file.mimeType === GOOGLE_WORKSPACE_MIME_TYPES[args.target];
  });
  return { type: "ok", value: existing ?? null };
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
): Promise<DriveSyncResult | string> {
  const url = new URL(
    `${GOOGLE_DRIVE_FILES_URL}/${encodeURIComponent(args.fileId)}`,
  );
  url.searchParams.set("fields", "id,name,mimeType,webViewLink,trashed");
  const response = await driveFetch(url, {
    headers: { Authorization: `Bearer ${args.accessToken}` },
  });
  if (!response.ok) {
    return "Google created the file, but its conversion result could not be confirmed. Check Drive before retrying.";
  }
  const parsed = driveUploadResponseSchema
    .extend({ trashed: boolean().optional() })
    .safeParse(await response.json());
  if (!parsed.success || parsed.data.id !== args.fileId) {
    return "Google created the file, but its conversion result could not be confirmed. Check Drive before retrying.";
  }
  const result = parsed.data;
  if (
    result.mimeType !== GOOGLE_WORKSPACE_MIME_TYPES[args.target] ||
    result.trashed
  ) {
    if (!args.discardInvalid) {
      return "The previously converted file is unavailable. Refresh and try again.";
    }
    const removed = await trashDriveFile(
      { accessToken: args.accessToken, fileId: args.fileId },
      signal,
    );
    return removed
      ? "Google did not produce the requested editable format; the unsuccessful copy was removed"
      : "Google did not produce the requested editable format; an unsuccessful copy remains in Drive";
  }
  return {
    id: result.id,
    name: result.name,
    mimeType: result.mimeType,
    webViewLink:
      result.webViewLink ??
      googleWorkspaceEditorUrl(
        result.id,
        GOOGLE_WORKSPACE_MIME_TYPES[args.target],
      ),
  };
}

type SyncArtifactArgs = {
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

function driveScopeRequired(connectionId: string) {
  return {
    status: 403 as const,
    body: {
      error: {
        code: "GOOGLE_DRIVE_SCOPE_REQUIRED",
        message:
          "Reconnect Google Drive and allow Drive access before uploading artifacts. No file was uploaded.",
      },
      recovery: { action: "reconnect" as const, connectionId },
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

type DriveSyncResponse =
  | BadRequestResponse
  | DriveScopeRequiredResponse
  | ReturnType<typeof driveStorageFull>
  | { readonly status: 200; readonly body: DriveSyncResult };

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
 *  - 200 with `{ id, name, webViewLink }`.
 */
export const syncArtifactToGoogleDrive$ = command(
  async (
    { set },
    args: SyncArtifactArgs,
    signal: AbortSignal,
  ): Promise<NotFoundResponse | DriveSyncResponse> => {
    const featureSwitchContext = await set(
      loadUserFeatureSwitchContext$,
      args.orgId,
      args.userId,
      signal,
    );
    signal.throwIfAborted();
    const artifact = await set(ownedGoogleDriveArtifact$, args, signal);
    signal.throwIfAborted();
    if (!artifact) {
      return notFound("Artifact file not found");
    }
    if (args.mode === "google") {
      const target = resolveGoogleConversionTarget(artifact.filename ?? "");
      if (isBadRequestResponse(target)) {
        return target;
      }
    }
    const resolution = await set(
      chatGoogleDriveAccount$,
      { ...args, threadId: args.chatThreadId },
      signal,
    );
    signal.throwIfAborted();
    if (resolution.type !== "resolved") {
      return badRequestMessage(
        "Google Drive account is unavailable in this Chat",
      );
    }
    const connection = await set(
      loadDriveConnection$,
      {
        orgId: args.orgId,
        userId: args.userId,
        connectorId: resolution.connectorId,
        featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    if (connection.type === "disconnected") {
      return badRequestMessage("Connect Google Drive before syncing artifacts");
    }

    return await set(
      uploadResolvedArtifact$,
      { args, artifact, tokens: connection.tokens, featureSwitchContext },
      signal,
    );
  },
);

function resolveGoogleConversionTarget(
  filename: string,
): GoogleWorkspaceConversionTarget | BadRequestResponse {
  const target = googleWorkspaceConversion(filename)?.target;
  if (!target) {
    return badRequestMessage(
      "This file cannot be converted to a Google editor format",
    );
  }
  return target;
}

function prepareDriveUpload(
  content: ResolvedArtifactContent,
  mode: GoogleDriveUploadMode,
): BadRequestResponse | DriveUploadPlan {
  if (mode === "original") {
    return { content };
  }
  const target = resolveGoogleConversionTarget(content.filename);
  if (isBadRequestResponse(target)) {
    return target;
  }
  const prepared = prepareGoogleWorkspaceImport(content, target);
  return prepared.ok
    ? { content: prepared, conversionTarget: target }
    : badRequestMessage(prepared.message);
}

const reuseWorkspaceImport$ = command(
  async (
    { set },
    params: {
      readonly tokens: ConnectorTokens;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly target: GoogleWorkspaceConversionTarget;
      readonly fileId: string;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<
    | BadRequestResponse
    | DriveScopeRequiredResponse
    | {
        readonly tokens: ConnectorTokens;
        readonly existing: DriveSyncResult | null;
      }
  > => {
    const { tokens, featureSwitchContext, target, fileId, orgId, userId } =
      params;
    let accessToken = tokens.accessToken;
    let previous = await findWorkspaceImport(
      { accessToken, fileId, target, attempt: "initial" },
      signal,
    );
    signal.throwIfAborted();
    if (previous.type === "unauthorized") {
      const refreshed = await set(
        refreshDriveAccessToken$,
        { connection: tokens.connection, featureSwitchContext, orgId, userId },
        signal,
      );
      signal.throwIfAborted();
      if (refreshed.type === "ok") {
        accessToken = refreshed.accessToken;
        previous = await findWorkspaceImport(
          { accessToken, fileId, target, attempt: "after_refresh" },
          signal,
        );
        signal.throwIfAborted();
      }
    }
    const uploadTokens = { ...tokens, accessToken };
    if (previous.type === "scope-required") {
      return driveScopeRequired(uploadTokens.connection.connectorId);
    }
    if (previous.type !== "ok") {
      return badRequestMessage(
        previous.type === "unauthorized"
          ? "Reconnect Google Drive before converting this file"
          : `Google Drive could not check previous conversions (HTTP ${String(previous.httpStatus)}). Try again.`,
      );
    }
    if (previous.value) {
      const verified = await verifyWorkspaceImport(
        {
          accessToken: uploadTokens.accessToken,
          fileId: previous.value.id,
          target,
          discardInvalid: false,
        },
        signal,
      );
      signal.throwIfAborted();
      if (typeof verified === "string") {
        return badRequestMessage(verified);
      }
      return { tokens: uploadTokens, existing: verified };
    }

    return { tokens: uploadTokens, existing: null };
  },
);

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
    readonly connectionId: string;
    readonly conversionTarget: GoogleWorkspaceConversionTarget | undefined;
  },
  signal: AbortSignal,
): Promise<DriveSyncResponse> {
  const { upload, accessToken, connectionId, conversionTarget } = args;
  const { response } = upload;
  if (!response.ok) {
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
        phase: upload.phase,
        providerStatus: response.status,
        providerReasons,
        attempt: upload.attempt,
      });
      return driveScopeRequired(connectionId);
    }
    if (
      response.status === 403 &&
      providerReasons.includes("storageQuotaExceeded")
    ) {
      return driveStorageFull();
    }
    log.warn("Google Drive artifact upload failed", {
      operation: "artifact_upload",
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
  }
  let body = await parseUploadResponse(response);
  signal.throwIfAborted();
  if (isBadRequestResponse(body)) {
    return body;
  }
  if (conversionTarget) {
    const verified = await verifyWorkspaceImport(
      {
        accessToken,
        fileId: body.id,
        target: conversionTarget,
        discardInvalid: true,
      },
      signal,
    );
    signal.throwIfAborted();
    if (typeof verified === "string") {
      return badRequestMessage(verified);
    }
    body = verified;
  }
  return { status: 200 as const, body };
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
    { get, set },
    artifact: ArtifactFileRow,
    args: SyncArtifactArgs,
    signal: AbortSignal,
  ): Promise<DriveUploadPlan | BadRequestResponse | null> => {
    const hostedContent = await set(
      resolveHostedArtifactContent$,
      artifact,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (hostedContent) {
      return prepareDriveUpload(hostedContent, args.mode);
    }
    if (artifact.metadata.access === "owner-private-v1") {
      return null;
    }
    const s3Object = await set(
      resolveArtifactS3Object$,
      artifact,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (!s3Object) {
      return null;
    }
    const filename = artifact.filename ?? artifact.externalId;
    const contentType = artifact.contentType ?? inferMimetype(filename);
    const { bucketName: bucket, key } = s3Object;
    if (args.mode === "google") {
      const file = await get(downloadS3Buffer(bucket, key));
      signal.throwIfAborted();
      return prepareDriveUpload({ filename, contentType, file }, args.mode);
    }

    // References already carry the authorized HEAD. Older direct keys need
    // their size and validator before we can declare the Drive session.
    let revision = s3Object.revision;
    if (!revision) {
      const head = await set(s3ObjectHead$, bucket, key, signal);
      if (
        head.kind === "missing" ||
        head.contentLength === undefined ||
        !head.etag
      ) {
        return null;
      }
      revision = { byteLength: head.contentLength, etag: head.etag };
    }
    return {
      content: { filename, contentType, file: { bucket, key, ...revision } },
    };
  },
);

const uploadResolvedArtifact$ = command(
  async (
    { set },
    params: {
      readonly args: SyncArtifactArgs;
      readonly artifact: ArtifactFileRow;
      readonly tokens: ConnectorTokens;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<DriveSyncResponse> => {
    const { args, artifact, tokens, featureSwitchContext } = params;
    const plan = await set(prepareArtifactUpload$, artifact, args, signal);
    if (!plan) {
      return badRequestMessage(
        "This artifact file cannot be synced to Google Drive",
      );
    }

    if (isBadRequestResponse(plan)) {
      return plan;
    }
    const { conversionTarget } = plan;
    const previous = conversionTarget
      ? await set(
          reuseWorkspaceImport$,
          {
            tokens,
            featureSwitchContext,
            target: conversionTarget,
            fileId: artifact.externalId,
            orgId: args.orgId,
            userId: args.userId,
          },
          signal,
        )
      : null;
    signal.throwIfAborted();
    if (previous && "status" in previous) {
      return previous;
    }
    if (previous?.existing) {
      return { status: 200, body: previous.existing };
    }

    const targetMimeType = conversionTarget
      ? GOOGLE_WORKSPACE_MIME_TYPES[conversionTarget]
      : undefined;
    const { accessToken, result } = await set(
      uploadArtifactWithRefresh$,
      {
        tokens: previous?.tokens ?? tokens,
        featureSwitchContext,
        orgId: args.orgId,
        userId: args.userId,
        upload: {
          artifactId: args.artifactId,
          threadId: artifact.threadId ?? null,
          runId: artifact.runId,
          fileId: artifact.externalId,
          filename: plan.content.filename,
          contentType: plan.content.contentType,
          targetMimeType,
          file: plan.content.file,
        },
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
      return driveScopeRequired(tokens.connection.connectorId);
    }

    return await finishDriveUpload(
      {
        upload: result.value,
        accessToken,
        connectionId: tokens.connection.connectorId,
        conversionTarget,
      },
      signal,
    );
  },
);
