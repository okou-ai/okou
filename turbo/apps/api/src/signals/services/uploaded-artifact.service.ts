import { createHash } from "node:crypto";
import { command } from "ccstate";
import { and, desc, eq, inArray, isNotNull, isNull, or } from "drizzle-orm";
import { uuid } from "zod";
import { MAX_TOTAL_AUDIO_BYTES } from "@okouai/api-contracts/contracts/voice-clips";
import { artifacts, imageArtifacts } from "@okouai/db/schema/artifact";

import { env } from "../../lib/env";
import { sanitizeArtifactFilename } from "../../lib/file-url";
import { logger } from "../../lib/log";
import {
  generatePresignedPutUrl,
  s3MetadataHeaders,
  s3ObjectHead,
  tryListMultipartS3Parts,
} from "../external/s3";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  allocateArtifactObject$,
  resolvedArtifactObject$,
  resolveArtifactMultipartUpload$,
} from "./artifact-storage.service";
import {
  allocatePrivateArtifact$,
  artifactFileReference,
  completePrivateArtifact$,
  type PrivateArtifactRecord,
  privateArtifactRecord$,
  resolvePrivateArtifactUrl$,
} from "./private-artifact-storage.service";
import { resolveArtifactPreviewUrl$ } from "./artifact-preview-url.service";
import { videoPosterUrls$ } from "./video-poster.service";

const log = logger("uploaded-artifact");

// The voice worker validates the final 16 kHz sample count against the Opus
// packets before publishing. Read it from the existing object HEAD.
function voiceDurationSeconds(metadata: Readonly<Record<string, string>>) {
  const samples = Number(metadata["voice-samples"]);
  if (
    metadata["voice-sha256"] &&
    Number.isSafeInteger(samples) &&
    samples > 0 &&
    samples <= (MAX_TOTAL_AUDIO_BYTES - 44) / 2
  ) {
    return samples / 16_000;
  }
  return undefined;
}

export const allocateUploadedArtifact$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string | undefined;
      readonly runId?: string;
      readonly filename: string;
      readonly contentType: string;
      readonly size: number;
      readonly purpose?: "artifact";
      readonly id?: string;
      readonly variant?: string;
    },
    signal: AbortSignal,
  ) => {
    if (args.orgId) {
      return await set(
        allocatePrivateArtifact$,
        { ...args, orgId: args.orgId },
        signal,
      );
    }
    const artifact = await set(allocateArtifactObject$, args, signal);
    return {
      ...artifact,
      bucket: env("R2_USER_ARTIFACTS_BUCKET_NAME"),
    };
  },
);

export const preparePresignedUploadedArtifact$ = command(
  async (
    { get, set },
    args: {
      readonly userId: string;
      readonly orgId: string | undefined;
      readonly filename: string;
      readonly contentType: string;
      readonly size: number;
    },
    signal: AbortSignal,
  ) => {
    const filename = sanitizeArtifactFilename(args.filename);
    const artifact = await set(allocateUploadedArtifact$, args, signal);
    const uploadHeaders = s3MetadataHeaders(artifact.metadata);
    const uploadUrl = await get(
      generatePresignedPutUrl(
        artifact.bucket,
        artifact.key,
        args.contentType,
        {
          metadata: artifact.metadata,
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        uploadId: artifact.id,
        uploadUrl,
        fileUrl: artifact.url,
        filename,
        contentType: args.contentType,
        size: args.size,
        ...(uploadHeaders ? { uploadHeaders } : {}),
      },
    };
  },
);

interface UploadedArtifactIdentity {
  readonly id: string;
  readonly userId: string;
  readonly orgId: string | undefined;
  readonly filenameHint?: string;
  readonly variant?: string;
  readonly runId?: string;
  readonly resolvePrivateUrl?: boolean;
}

interface PreviewFile {
  readonly id: string;
  readonly revisionId: string;
  readonly contentType: string | undefined;
}

function videoRevision(file: PreviewFile | undefined) {
  return file?.contentType?.startsWith("video/") ? file.revisionId : undefined;
}

// The catalog may identify the image itself by its share URL or immutable file
// reference. Only a separate cover belongs in previewImageUrl.
function separateCoverUrl(
  row: Pick<
    typeof artifacts.$inferSelect,
    "sourceUrl" | "thumbnail" | "currentFileId"
  >,
  fileId: string,
) {
  const url = row.thumbnail?.url;
  if (!url || url === row.sourceUrl) {
    return null;
  }
  return artifactFileReference(url)?.id === (row.currentFileId ?? fileId)
    ? null
    : url;
}

/** Match the thumbnail to the bytes, keeping the caller's stable file ID as the key. */
export const uploadedArtifactPreviewImageUrls$ = command(
  async (
    { get, set },
    args: {
      readonly files: readonly PreviewFile[];
      readonly userId: string;
      readonly orgId: string | undefined;
    },
    signal: AbortSignal,
  ): Promise<ReadonlyMap<string, string | null>> => {
    const result = new Map<string, string | null>();
    if (!args.orgId) {
      return result;
    }
    const files = new Map<string, PreviewFile>();
    for (const file of args.files) {
      if (uuid().safeParse(file.id).success) {
        files.set(file.id, file);
      }
    }
    const validIds = [...files.keys()];
    if (validIds.length === 0) {
      return result;
    }
    const db = get(db$);
    const rows = await db
      .select({
        kind: artifacts.kind,
        entityId: artifacts.entityId,
        currentFileId: artifacts.currentFileId,
        imageFileId: imageArtifacts.fileId,
        thumbnail: artifacts.thumbnail,
        sourceUrl: artifacts.sourceUrl,
      })
      .from(artifacts)
      .leftJoin(
        imageArtifacts,
        and(
          eq(artifacts.kind, "image"),
          eq(imageArtifacts.id, artifacts.entityId),
        ),
      )
      .where(
        and(
          eq(artifacts.authorUserId, args.userId),
          eq(artifacts.orgId, args.orgId),
          isNull(artifacts.deletedAt),
          isNotNull(artifacts.thumbnail),
          or(
            and(
              eq(artifacts.kind, "file"),
              inArray(artifacts.entityId, validIds),
            ),
            and(
              eq(artifacts.kind, "image"),
              inArray(imageArtifacts.fileId, validIds),
            ),
          ),
        ),
      )
      .orderBy(desc(artifacts.updatedAt));
    signal.throwIfAborted();
    for (const row of rows) {
      const fileId = row.kind === "file" ? row.entityId : row.imageFileId;
      if (!fileId || result.has(fileId)) {
        continue;
      }
      const revision = videoRevision(files.get(fileId));
      if (revision && (row.currentFileId ?? fileId) !== revision) {
        continue;
      }
      result.set(fileId, separateCoverUrl(row, fileId));
    }
    // Ordinary uploads have no catalog publication. Batch-load only missing
    // video derivatives, keeping non-video resolution on the original query.
    const missing = [...files.values()].filter((file) => {
      return videoRevision(file) && !result.has(file.id);
    });
    if (missing.length > 0) {
      const ids = missing.map((file) => {
        return file.revisionId;
      });
      const posters = await set(
        videoPosterUrls$,
        { ids, userId: args.userId, orgId: args.orgId },
        signal,
      );
      for (const file of missing) {
        result.set(file.id, posters.get(file.revisionId) ?? null);
      }
    }
    return result;
  },
);

export const uploadedArtifactPreviewImageUrl$ = command(
  async (
    { set },
    args: Pick<UploadedArtifactIdentity, "userId" | "orgId"> & PreviewFile,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const covers = await set(
      uploadedArtifactPreviewImageUrls$,
      {
        files: [args],
        userId: args.userId,
        orgId: args.orgId,
      },
      signal,
    );
    return covers.get(args.id) ?? null;
  },
);

export const resolveUploadedArtifact$ = command(
  async ({ set }, args: UploadedArtifactIdentity, signal: AbortSignal) => {
    const record = await set(privateArtifactRecord$, args.id, signal);
    return set(resolveStoredUpload$, args, record, signal);
  },
);

export const resolveStoredUpload$ = command(
  async (
    { get, set },
    args: UploadedArtifactIdentity,
    record: PrivateArtifactRecord | null,
    signal: AbortSignal,
  ) => {
    if (record) {
      // A private ID must pass ownership checks before any storage access.
      if (
        record.id !== args.id.toLowerCase() ||
        record.userId !== args.userId ||
        record.orgId !== args.orgId
      ) {
        return null;
      }
      const head = await get(s3ObjectHead(record.bucket, record.key));
      signal.throwIfAborted();
      if (head.kind === "missing") {
        return null;
      }
      if (head.contentLength === undefined) {
        throw new Error(`Private artifact ${args.id} has no content length`);
      }
      const url =
        args.resolvePrivateUrl === false
          ? ""
          : await set(
              resolvePrivateArtifactUrl$,
              { id: record.id, filename: record.filename },
              signal,
            );
      return {
        privateRecord: record,
        object: {
          key: record.key,
          bucket: record.bucket,
          url,
          layout: record.layout,
          filename: record.filename,
          contentType: record.contentType,
          size: head.contentLength,
          voiceDurationSeconds:
            record.contentType === "audio/ogg"
              ? voiceDurationSeconds(head.metadata)
              : undefined,
          etag: head.etag,
          lastModified: head.lastModified,
          isPrivate: true,
        },
      };
    }
    // Historical public objects remain readable without rewriting their URLs.
    const object = await set(resolvedArtifactObject$, args, signal);
    return object
      ? {
          privateRecord: null,
          object: {
            ...object,
            bucket: env("R2_USER_ARTIFACTS_BUCKET_NAME"),
            isPrivate: false,
          },
        }
      : null;
  },
);

export const uploadedArtifactObject$ = command(
  async ({ set }, args: UploadedArtifactIdentity, signal: AbortSignal) => {
    const resolved = await set(resolveUploadedArtifact$, args, signal);
    signal.throwIfAborted();
    return resolved?.object ?? null;
  },
);

/** Finalize verified bytes before an integration publishes or transfers them. */
export const materializeUploadedArtifact$ = command(
  async ({ set }, args: UploadedArtifactIdentity, signal: AbortSignal) => {
    const object = await set(uploadedArtifactObject$, args, signal);
    signal.throwIfAborted();
    if (object?.isPrivate) {
      await set(
        completePrivateArtifact$,
        {
          id: args.id,
          url: object.url,
          contentType: object.contentType ?? "application/octet-stream",
          size: object.size,
          runId: args.runId,
        },
        signal,
      );
    }
    return object;
  },
);

/** Provider fetch URLs expire; callers persist object.url instead. */
export const uploadedArtifactFetchUrl$ = command(
  async (
    { set },
    object: {
      readonly isPrivate: boolean;
      readonly bucket: string;
      readonly key: string;
      readonly url: string;
    },
    signal: AbortSignal,
  ): Promise<string> => {
    if (!object.isPrivate) {
      return object.url;
    }
    const signed = await set(
      resolveArtifactPreviewUrl$,
      { bucket: object.bucket, key: object.key, signingDate: nowDate() },
      signal,
    );
    return signed.url;
  },
);

export const resolveUploadedMultipart$ = command(
  async (
    { get, set },
    args: UploadedArtifactIdentity & {
      readonly filename: string;
      readonly uploadId: string;
      readonly operation: "complete" | "abort";
    },
    signal: AbortSignal,
  ) => {
    const record = await set(privateArtifactRecord$, args.id, signal);
    signal.throwIfAborted();
    if (record) {
      const logMeta = {
        operation: args.operation,
        uploadCorrelation: createHash("sha256")
          .update(args.uploadId)
          .digest("hex"),
        allocationAgeMs: nowDate().getTime() - record.createdAt.getTime(),
      };
      if (
        record.userId !== args.userId ||
        record.orgId !== args.orgId ||
        record.filename !== args.filename
      ) {
        log.warn("Multipart upload resolution failed", {
          ...logMeta,
          stage: "ownership",
          reason: "identity_mismatch",
          userMatches: record.userId === args.userId,
          orgMatches: record.orgId === args.orgId,
          filenameMatches: record.filename === args.filename,
        });
        return null;
      }
      const result = await get(
        tryListMultipartS3Parts(record.bucket, record.key, args.uploadId),
      );
      signal.throwIfAborted();
      if (result.parts === null) {
        log.warn("Multipart upload resolution failed", {
          ...logMeta,
          stage: "list_parts",
          reason: "storage_not_found",
          providerError: result.providerError,
          providerStatus: result.providerStatus,
          providerAttempts: result.providerAttempts,
        });
        return null;
      }
      return { key: record.key, bucket: record.bucket, parts: result.parts };
    }
    const upload = await set(resolveArtifactMultipartUpload$, args, signal);
    if (!upload) {
      // Keep the existing public route's error contract. Private misses above
      // return null so their routes can deny access without revealing ownership.
      throw new Error("R2 multipart upload was not found");
    }
    return { ...upload, bucket: env("R2_USER_ARTIFACTS_BUCKET_NAME") };
  },
);
