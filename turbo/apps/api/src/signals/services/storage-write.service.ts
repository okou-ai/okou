import type {
  CommitStorageUploadInput,
  CommitStorageForStorageInput,
  CommitStorageResponse,
  StorageErrorResponse,
  StorageRow,
  StorageVersionRow,
  VerifiedStorageCommit,
} from "./storage-write-protocol";
import {
  computeContentHashFromHashes,
  type FileEntryWithHash,
} from "@okouai/api-contracts/contracts/storage-content-hash";
import { MAX_FILE_SIZE_BYTES } from "@okouai/api-contracts/contracts/storages";
import type { MemoryMergeContext } from "@okouai/api-contracts/contracts/webhooks";
import {
  memberMemories,
  memoryVersions,
  memoryVersionLineage,
} from "@okouai/db/schema/member-memory";
import {
  memberMemoryStorageRecord,
  memberMemoryVersionRecord,
  isMemberMemoryIdentity,
} from "./member-memory-records";
import { MEMORY_ARTIFACT_NAME } from "@okouai/core/storage-names";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";

import { parseRawRows } from "../../lib/db-raw-rows";
import { env } from "../../lib/env";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { nowDate } from "../../lib/time";
import type { SandboxAuth } from "../../types/auth";
import { db$, writeDb$ } from "../external/db";
import {
  generatePresignedGetUrl,
  generatePresignedPutUrl,
  s3ObjectExists,
  s3ObjectHead,
  type S3ObjectHead,
} from "../external/s3";
import {
  memberMemoryMergeVersions,
  memberMemorySnapshotSource,
} from "./member-memory";
import {
  sandboxStorageRunIsActive,
  storageCommitOmittedVersion,
  storageCommitPublicationStatement,
  storageCommitPublicationRow,
  storageCommitPublicationResult,
  terminalStorageCommitPersistedStateMatches,
  totalSize,
} from "./storage-write-publication-plan";

interface PrepareStorageInput {
  readonly files: readonly FileEntryWithHash[];
  readonly auth: SandboxAuth;
  readonly storageId: string;
  readonly includeMemoryMerge?: boolean;
}

interface CommitStorageInput extends CommitStorageUploadInput {
  readonly auth: SandboxAuth;
  readonly storageId: string;
}

interface MountedWritebackStorage {
  readonly runStatus: string | null;
  readonly storage: StorageRow;
  readonly capturedVersionId: string | undefined;
}

type PrepareStorageResponse =
  | {
      readonly status: 200;
      readonly body: {
        readonly versionId: string;
        readonly existing: boolean;
        readonly memoryMerge?: MemoryMergeContext;
        readonly uploads?: {
          readonly archive: {
            readonly key: string;
            readonly presignedUrl: string;
          };
          readonly manifest: {
            readonly key: string;
            readonly presignedUrl: string;
          };
        };
      };
    }
  | StorageErrorResponse;

function payloadTooLarge(message: string): StorageErrorResponse {
  return {
    status: 413,
    body: { error: { message, code: "PAYLOAD_TOO_LARGE" } },
  };
}

function internalError(message: string): StorageErrorResponse {
  return {
    status: 500,
    body: { error: { message, code: "INTERNAL_ERROR" } },
  };
}

function storageServiceNotConfigured(): StorageErrorResponse {
  return internalError("Storage service is not properly configured");
}

const readMountedWritebackStorage$ = command(
  async (
    { get },
    args: { readonly auth: SandboxAuth; readonly storageId: string },
    signal: AbortSignal,
  ): Promise<MountedWritebackStorage | StorageErrorResponse> => {
    // Observe active Run authority and the mounted Memory in one statement.
    const [mounted] = await get(db$)
      .select({
        runStatus: activeAgentRuns.status,
        storageMounts: activeAgentRuns.storageMounts,
        memory: memberMemories,
      })
      .from(activeAgentRuns)
      .leftJoin(
        memberMemories,
        and(
          eq(memberMemories.id, args.storageId),
          sql`EXISTS (SELECT 1 FROM (
          SELECT entry.value FROM jsonb_array_elements(${activeAgentRuns.storageMounts}) WITH ORDINALITY AS entry(value,position)
          WHERE entry.value->>'storageId'=${args.storageId} AND entry.value->'writeback'='true'::jsonb ORDER BY entry.position LIMIT 1
        ) AS mount WHERE mount.value->>'orgId'=${memberMemories.orgId}
          AND mount.value->>'userId'=${memberMemories.userId} AND mount.value->>'name'=${MEMORY_ARTIFACT_NAME})`,
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, args.auth.runId),
          eq(activeAgentRuns.userId, args.auth.userId),
          eq(activeAgentRuns.orgId, args.auth.orgId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!mounted) {
      return notFound("Active agent run not found");
    }
    const mount = mounted.storageMounts?.find((entry) => {
      return entry.storageId === args.storageId && entry.writeback === true;
    });
    if (!mount || !isMemberMemoryIdentity(mount)) {
      return notFound("Writeback storage not found");
    }
    if (!mounted.memory) {
      throw new Error("Accepted member Memory authority is unavailable");
    }
    return {
      runStatus: mounted.runStatus,
      storage: memberMemoryStorageRecord(mounted.memory),
      capturedVersionId: mount.version,
    };
  },
);

const readTerminalReplayWritebackStorage$ = command(
  async (
    { get },
    args: { readonly auth: SandboxAuth; readonly storageId: string },
    signal: AbortSignal,
  ): Promise<StorageRow | null> => {
    const db = get(db$);
    const [terminal] = await db
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.runId, args.auth.runId),
          eq(chatEvents.userId, args.auth.userId),
          eq(chatEvents.orgId, args.auth.orgId),
          chatEventTerminalPredicate(chatEvents.eventType),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!terminal) {
      return null;
    }
    const [memory] = await db
      .select()
      .from(memberMemories)
      .where(
        and(
          eq(memberMemories.id, args.storageId),
          eq(memberMemories.orgId, args.auth.orgId),
          eq(memberMemories.userId, args.auth.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return memory ? memberMemoryStorageRecord(memory) : null;
  },
);

const findStorageVersion$ = command(
  async (
    { get },
    args: {
      readonly storage: StorageRow;
      readonly versionId: string;
    },
    signal: AbortSignal,
  ): Promise<StorageVersionRow | undefined> => {
    const [memory] = await get(db$)
      .select()
      .from(memoryVersions)
      .where(
        and(
          eq(memoryVersions.memoryId, args.storage.id),
          eq(memoryVersions.id, args.versionId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return memory ? memberMemoryVersionRecord(memory) : undefined;
  },
);

/** Refresh the already-authorized owner's row without probing another registry. */
const refreshOwnedStorage$ = command(
  async (
    { get },
    owner: StorageRow,
    signal: AbortSignal,
  ): Promise<StorageRow | undefined> => {
    const db = get(db$);
    const [memory] = await db
      .select()
      .from(memberMemories)
      .where(eq(memberMemories.id, owner.id))
      .limit(1);
    signal.throwIfAborted();
    return memory ? memberMemoryStorageRecord(memory) : undefined;
  },
);

/** Keep Memory's immutable download capabilities inside its existing publication owner. */
const prepareMemoryMergeContext$ = command(
  async (
    { get, set },
    args: { readonly storage: StorageRow; readonly baseVersionId: string },
    signal: AbortSignal,
  ): Promise<MemoryMergeContext> => {
    const versions = memberMemoryMergeVersions(
      args.baseVersionId,
      args.storage.headVersionId,
    );
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const snapshots = await Promise.all(
      versions.map(async (versionId) => {
        const version = await set(
          findStorageVersion$,
          { storage: args.storage, versionId },
          signal,
        );
        const source = memberMemorySnapshotSource({
          objectPrefix: args.storage.s3Prefix,
          versionId,
          revision: version
            ? { objectPrefix: version.s3Key, fileCount: version.fileCount }
            : undefined,
        });
        if (source.empty) {
          return source;
        }
        const [manifestUrl, archiveUrl] = await Promise.all([
          get(
            generatePresignedGetUrl(
              bucket,
              source.manifestKey,
              undefined,
              true,
            ),
          ),
          get(
            generatePresignedGetUrl(bucket, source.archiveKey, undefined, true),
          ),
        ]);
        signal.throwIfAborted();
        return { versionId, empty: false, manifestUrl, archiveUrl };
      }),
    );
    signal.throwIfAborted();
    const [base, head] = snapshots;
    if (!base || !head) {
      throw new Error("Memory merge snapshots are unavailable");
    }
    return { base, head };
  },
);

const createStorageUploadResponse$ = command(
  async (
    { get },
    args: {
      readonly bucket: string;
      readonly storage: StorageRow;
      readonly versionId: string;
    },
    signal: AbortSignal,
  ): Promise<PrepareStorageResponse> => {
    const s3Key = `${args.storage.s3Prefix}/${args.versionId}`;
    const archiveKey = `${s3Key}/archive.tar.gz`;
    const manifestKey = `${s3Key}/manifest.json`;
    const [archiveUrl, manifestUrl] = await Promise.all([
      get(
        generatePresignedPutUrl(
          args.bucket,
          archiveKey,
          "application/gzip",
          { usePublicEndpoint: true },
          signal,
        ),
      ),
      get(
        generatePresignedPutUrl(
          args.bucket,
          manifestKey,
          "application/json",
          { usePublicEndpoint: true },
          signal,
        ),
      ),
    ]);
    signal.throwIfAborted();

    return {
      status: 200,
      body: {
        versionId: args.versionId,
        existing: false,
        uploads: {
          archive: { key: archiveKey, presignedUrl: archiveUrl },
          manifest: { key: manifestKey, presignedUrl: manifestUrl },
        },
      },
    };
  },
);

type ArchiveVerification =
  | { readonly kind: "verified"; readonly archiveSize: number }
  | { readonly kind: "missing-archive" }
  | { readonly kind: "invalid-archive-size" };

type UploadedStorageFilesVerification =
  ArchiveVerification | { readonly kind: "missing-manifest" };

function verifyArchiveHead(
  archiveHead: S3ObjectHead,
  fileCount: number,
): ArchiveVerification {
  if (archiveHead.kind === "missing") {
    return fileCount === 0
      ? { kind: "verified", archiveSize: 0 }
      : { kind: "missing-archive" };
  }

  const archiveSize = archiveHead.contentLength;
  if (
    archiveSize === undefined ||
    !Number.isSafeInteger(archiveSize) ||
    archiveSize <= 0
  ) {
    return { kind: "invalid-archive-size" };
  }
  return { kind: "verified", archiveSize };
}

const verifyUploadedStorageFiles$ = command(
  async (
    { get },
    args: {
      readonly bucket: string;
      readonly s3Key: string;
      readonly fileCount: number;
    },
    signal: AbortSignal,
  ): Promise<UploadedStorageFilesVerification> => {
    const manifestKey = `${args.s3Key}/manifest.json`;
    const archiveKey = `${args.s3Key}/archive.tar.gz`;
    const [manifestExists, archiveHead] = await Promise.all([
      get(s3ObjectExists(args.bucket, manifestKey)),
      get(s3ObjectHead(args.bucket, archiveKey)),
    ]);
    signal.throwIfAborted();

    if (!manifestExists) {
      return { kind: "missing-manifest" };
    }
    return verifyArchiveHead(archiveHead, args.fileCount);
  },
);

const verifyStorageCommit$ = command(
  async (
    { set },
    args: {
      readonly bucket: string;
      readonly storage: StorageRow;
      readonly version: StorageVersionRow | undefined;
      readonly input: CommitStorageUploadInput;
    },
    signal: AbortSignal,
  ): Promise<VerifiedStorageCommit | CommitStorageResponse> => {
    // Registration follows successful upload verification. Reuse its
    // committed metadata without probing the objects again.
    if (args.version) {
      return {
        archiveSize: args.version.archiveSize,
        s3Key: args.version.s3Key,
        registered: true,
      };
    }

    const s3Key = `${args.storage.s3Prefix}/${args.input.versionId}`;
    const verification = await set(
      verifyUploadedStorageFiles$,
      { bucket: args.bucket, s3Key, fileCount: args.input.files.length },
      signal,
    );
    signal.throwIfAborted();

    switch (verification.kind) {
      case "verified": {
        return {
          archiveSize: verification.archiveSize,
          s3Key,
          registered: false,
        };
      }
      // Prepare may have reported the version as existing before version
      // retention removed it. A conflict makes the Guest prepare again, which
      // then issues upload URLs for a fresh copy.
      case "missing-manifest": {
        return conflict(
          `Memory version ${args.input.versionId} has no uploaded manifest; prepare again to upload it.`,
        );
      }
      case "missing-archive": {
        return conflict(
          `Memory version ${args.input.versionId} has no uploaded archive; prepare again to upload it.`,
        );
      }
      case "invalid-archive-size": {
        return badRequestMessage(
          "Archive has invalid or missing content length",
        );
      }
    }
  },
);

/**
 * Read the version again after publication omitted it. A missing or retiring
 * row belongs to version retention; only a live row with another locator is a
 * metadata conflict.
 */
const omittedStorageVersionConflicts$ = command(
  async (
    { get },
    args: {
      readonly input: CommitStorageForStorageInput;
      readonly verification: VerifiedStorageCommit;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const [version] = await get(db$)
      .select({
        memoryId: memoryVersions.memoryId,
        objectPrefix: memoryVersions.objectPrefix,
        retiringAt: memoryVersions.retiringAt,
      })
      .from(memoryVersions)
      .where(eq(memoryVersions.id, args.input.versionId))
      .limit(1);
    signal.throwIfAborted();
    return Boolean(
      version &&
      version.retiringAt === null &&
      (version.memoryId !== args.input.storageId ||
        version.objectPrefix !== args.verification.s3Key),
    );
  },
);

const commitVerifiedStorageVersion$ = command(
  async (
    { set },
    args: {
      readonly input: CommitStorageForStorageInput;
      readonly verification: VerifiedStorageCommit;
    },
    signal: AbortSignal,
  ): Promise<CommitStorageResponse> => {
    const db = set(writeDb$);
    const query = storageCommitPublicationStatement(
      args.input,
      args.verification,
      nowDate(),
    );
    signal.throwIfAborted();
    const [row] = parseRawRows(
      storageCommitPublicationRow,
      await db.execute(query),
    );
    // A submitted statement can commit before cancellation is observed. A SQL
    // error still rolls back every dependent write and remains the primary error.
    signal.throwIfAborted();
    const omittedVersionConflicts = storageCommitOmittedVersion(row)
      ? await set(omittedStorageVersionConflicts$, args, signal)
      : false;
    signal.throwIfAborted();
    return storageCommitPublicationResult(
      row,
      args.input,
      omittedVersionConflicts,
    );
  },
);

const prepareStorageUploadForStorage$ = command(
  async (
    { set },
    files: readonly FileEntryWithHash[],
    owner: StorageRow,
    signal: AbortSignal,
  ): Promise<PrepareStorageResponse> => {
    const declaredSize = totalSize(files);
    if (declaredSize > MAX_FILE_SIZE_BYTES) {
      return payloadTooLarge(
        "Upload rejected: total file size exceeds 100MB limit",
      );
    }

    const storage = await set(refreshOwnedStorage$, owner, signal);
    signal.throwIfAborted();

    if (!storage) {
      return notFound("Storage not found");
    }

    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    if (!bucket) {
      return storageServiceNotConfigured();
    }

    const versionId = computeContentHashFromHashes(storage.id, files);

    const existingVersion = await set(
      findStorageVersion$,
      { storage, versionId },
      signal,
    );
    signal.throwIfAborted();
    if (existingVersion) {
      return { status: 200, body: { versionId, existing: true } };
    }

    return await set(
      createStorageUploadResponse$,
      { bucket, storage, versionId },
      signal,
    );
  },
);

const commitStorageUploadForStorage$ = command(
  async (
    { set },
    args: CommitStorageForStorageInput,
    owner: StorageRow,
    signal: AbortSignal,
  ): Promise<CommitStorageResponse> => {
    const storage = await set(refreshOwnedStorage$, owner, signal);
    signal.throwIfAborted();

    if (!storage) {
      return notFound("Storage not found");
    }

    const computedVersionId = computeContentHashFromHashes(
      storage.id,
      args.files,
    );
    if (computedVersionId !== args.versionId) {
      return badRequestMessage("Version ID mismatch - files may have changed");
    }

    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    if (!bucket) {
      return storageServiceNotConfigured();
    }

    const existingVersion = await set(
      findStorageVersion$,
      { storage, versionId: args.versionId },
      signal,
    );
    signal.throwIfAborted();

    const verification = await set(
      verifyStorageCommit$,
      { bucket, storage, version: existingVersion, input: args },
      signal,
    );
    signal.throwIfAborted();
    if ("status" in verification) {
      return verification;
    }

    return await set(
      commitVerifiedStorageVersion$,
      { input: args, verification },
      signal,
    );
  },
);

/** Prepare a writeback for the member Memory captured by this Run. */
export const prepareMemberMemoryWriteback$ = command(
  async (
    { set },
    args: PrepareStorageInput,
    signal: AbortSignal,
  ): Promise<PrepareStorageResponse> => {
    const mounted = await set(
      readMountedWritebackStorage$,
      { auth: args.auth, storageId: args.storageId },
      signal,
    );
    signal.throwIfAborted();

    if ("status" in mounted) {
      return mounted;
    }
    if (!sandboxStorageRunIsActive(mounted.runStatus)) {
      return notFound("Active agent run not found");
    }

    const response = await set(
      prepareStorageUploadForStorage$,
      args.files,
      mounted.storage,
      signal,
    );
    signal.throwIfAborted();
    if (response.status !== 200) {
      return response;
    }

    let memoryMerge: MemoryMergeContext | undefined;
    if (args.includeMemoryMerge) {
      if (!mounted.capturedVersionId) {
        throw new Error("Memory mount has no captured base version");
      }
      memoryMerge = await set(
        prepareMemoryMergeContext$,
        { storage: mounted.storage, baseVersionId: mounted.capturedVersionId },
        signal,
      );
    }

    // This final observation authorizes only the response. Commit revalidates
    // under its own run/storage authorization before any publication.
    const current = await set(
      readMountedWritebackStorage$,
      { auth: args.auth, storageId: args.storageId },
      signal,
    );
    const admitted = !(
      "status" in current || !sandboxStorageRunIsActive(current.runStatus)
    );
    signal.throwIfAborted();
    return admitted
      ? {
          ...response,
          body: { ...response.body, ...(memoryMerge ? { memoryMerge } : {}) },
        }
      : notFound("Active agent run not found");
  },
);

const readSandboxLineage$ = command(
  async (
    { get },
    input: {
      readonly storage: StorageRow;
      readonly versionId: string;
      readonly parentVersionId: string;
      readonly runId: string;
    },
    signal: AbortSignal,
  ) => {
    const [lineage] = await get(db$)
      .select()
      .from(memoryVersionLineage)
      .where(
        and(
          eq(memoryVersionLineage.memoryId, input.storage.id),
          eq(memoryVersionLineage.versionId, input.versionId),
          eq(memoryVersionLineage.parentVersionId, input.parentVersionId),
          eq(memoryVersionLineage.runId, input.runId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return lineage;
  },
);

export const commitMemberMemoryWriteback$ = command(
  async (
    { set },
    args: CommitStorageInput,
    signal: AbortSignal,
  ): Promise<CommitStorageResponse> => {
    const input: CommitStorageForStorageInput = {
      ...args,
      sandboxAuth: args.auth,
    };
    const mounted = await set(
      readMountedWritebackStorage$,
      { auth: args.auth, storageId: args.storageId },
      signal,
    );
    signal.throwIfAborted();
    let storage: StorageRow;
    let terminalRetry: boolean;
    if ("status" in mounted) {
      const terminalStorage = await set(
        readTerminalReplayWritebackStorage$,
        { auth: args.auth, storageId: args.storageId },
        signal,
      );
      if (!terminalStorage) {
        return mounted;
      }
      storage = terminalStorage;
      terminalRetry = true;
    } else {
      storage = mounted.storage;
      terminalRetry = !sandboxStorageRunIsActive(mounted.runStatus);
    }
    if (terminalRetry) {
      const version = await set(
        findStorageVersion$,
        { storage, versionId: args.versionId },
        signal,
      );
      if (
        !args.parentVersionId ||
        !terminalStorageCommitPersistedStateMatches({
          storage,
          version,
          input,
        })
      ) {
        return notFound("Active agent run not found");
      }
      const lineage = await set(
        readSandboxLineage$,
        {
          storage,
          versionId: args.versionId,
          parentVersionId: args.parentVersionId,
          runId: args.auth.runId,
        },
        signal,
      );
      if (!lineage) {
        return notFound("Active agent run not found");
      }
    }
    const response = await set(
      commitStorageUploadForStorage$,
      input,
      storage,
      signal,
    );
    return terminalRetry && response.status !== 200
      ? notFound("Active agent run not found")
      : response;
  },
);
