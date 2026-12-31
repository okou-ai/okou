import { command } from "ccstate";
import { and, eq, inArray, isNull, or, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  artifacts,
  imageArtifacts,
  presentationArtifacts,
} from "@okouai/db/schema/artifact";
import { files } from "@okouai/db/schema/file";
import { artifactShares } from "@okouai/db/schema/artifact-share";
import { db$ } from "../external/db";
import {
  completedPrivateAttachmentSize,
  privateArtifactFromRow,
  privateArtifactRecord$,
  type PrivateArtifactRecord,
} from "./private-artifact-storage.service";
import { sharedFileCover$ } from "./video-poster.service";
import { resolveArtifactPreviewUrl$ } from "./artifact-preview-url.service";
import { resolveArtifactDownloadUrl$ } from "./artifact-download-url.service";
import { nowDate } from "../../lib/time";
import { claimArtifactEmailInvitations$ } from "./artifact-email-invitations.service";

export const resolveCatalogSiteId$ = command(
  async (
    { get },
    kind: string,
    entityId: string,
    signal: AbortSignal,
  ): Promise<string | null> => {
    if (kind === "hosted-site") {
      return entityId;
    }
    if (kind !== "presentation") {
      return null;
    }
    const [presentation] = await get(db$)
      .select({ hostedSiteId: presentationArtifacts.hostedSiteId })
      .from(presentationArtifacts)
      .where(eq(presentationArtifacts.id, entityId))
      .limit(1);
    signal.throwIfAborted();
    return presentation?.hostedSiteId ?? null;
  },
);

export const resolveCatalogFileId$ = command(
  async (
    { get },
    kind: string,
    entityId: string,
    signal: AbortSignal,
  ): Promise<string | null> => {
    if (kind === "file") {
      return entityId;
    }
    if (kind !== "image") {
      return null;
    }
    const [image] = await get(db$)
      .select({ fileId: imageArtifacts.fileId })
      .from(imageArtifacts)
      .where(eq(imageArtifacts.id, entityId))
      .limit(1);
    signal.throwIfAborted();
    return image?.fileId ?? null;
  },
);

export function fileOrImageArtifactPredicate(fileId: string) {
  return or(
    and(eq(artifacts.kind, "file"), eq(artifacts.entityId, fileId)),
    and(
      eq(artifacts.kind, "image"),
      inArray(
        artifacts.entityId,
        new QueryBuilder()
          .select({ id: imageArtifacts.id })
          .from(imageArtifacts)
          .where(eq(imageArtifacts.fileId, fileId)),
      ),
    ),
  )!;
}

export const ACTIVE_FILE_ARTIFACT_COLUMNS = {
  id: artifacts.id,
  orgId: artifacts.orgId,
  authorUserId: artifacts.authorUserId,
  logicalKey: artifacts.logicalKey,
  currentFileId: artifacts.currentFileId,
  kind: artifacts.kind,
  title: artifacts.title,
  visibility: artifacts.visibility,
  organizationRole: artifacts.organizationRole,
  publicRole: artifacts.publicRole,
  thumbnail: artifacts.thumbnail,
  updatedAt: artifacts.updatedAt,
} as const;

/**
 * Find the active (non-deleted) `artifacts` row backing a stored file ID,
 * preferring direct `file` artifacts over `image` artifacts.
 */
export const findActiveArtifactByFileId$ = command(
  async ({ get }, fileId: string, signal: AbortSignal) => {
    const [artifact] = await get(db$)
      .select(ACTIVE_FILE_ARTIFACT_COLUMNS)
      .from(artifacts)
      .where(
        and(fileOrImageArtifactPredicate(fileId), isNull(artifacts.deletedAt)),
      )
      .orderBy(sql`CASE WHEN ${artifacts.kind} = 'file' THEN 0 ELSE 1 END`)
      .limit(1);
    signal.throwIfAborted();
    return artifact ?? null;
  },
);

interface ActiveFileArtifact {
  readonly id: string;
  readonly currentFileId: string | null;
  readonly publicEditor: boolean;
  readonly kind: (typeof artifacts.$inferSelect)["kind"];
  readonly title: string;
  readonly visibility: (typeof artifacts.$inferSelect)["visibility"];
  readonly thumbnail: (typeof artifacts.$inferSelect)["thumbnail"];
  readonly updatedAt: Date;
}

/**
 * Find the active (non-deleted) `artifacts` row backing a stored file.
 *
 * Principle 3 & 4: a file without an active `artifacts` row (including user
 * attachments, system captures, and Library-deleted artifacts) is strictly
 * owner-only for `(ownerUserId, orgId)`.
 */
export const findActiveArtifactForFile$ = command(
  async (
    { set },
    file: {
      readonly id: string;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<ActiveFileArtifact | null> => {
    const artifact = await set(findActiveArtifactByFileId$, file.id, signal);
    if (
      !artifact ||
      artifact.orgId !== file.orgId ||
      artifact.authorUserId !== file.userId
    ) {
      return null;
    }
    return {
      id: artifact.id,
      currentFileId: artifact.currentFileId,
      publicEditor:
        artifact.visibility === "public" &&
        artifact.publicRole === "editor" &&
        !artifact.logicalKey.startsWith("shared-thread:"),
      kind: artifact.kind,
      title: artifact.title,
      visibility: artifact.visibility,
      thumbnail: artifact.thumbnail,
      updatedAt: artifact.updatedAt,
    };
  },
);

export const signArtifactFileUrls$ = command(
  async (
    { set },
    file: {
      readonly bucket: string;
      readonly key: string;
      readonly filename: string;
    },
    signal: AbortSignal,
  ) => {
    const signingDate = nowDate();
    const [preview, downloadUrl] = await Promise.all([
      set(
        resolveArtifactPreviewUrl$,
        { bucket: file.bucket, key: file.key, signingDate },
        signal,
      ),
      set(resolveArtifactDownloadUrl$, file, signal),
    ]);
    signal.throwIfAborted();
    return { ...preview, downloadUrl };
  },
);

/** Grant temporary file credentials when the viewer has an active `artifact_shares` row. */
export const resolveInvitedArtifactFile$ = command(
  async (
    { get, set },
    args: {
      readonly file: PrivateArtifactRecord;
      readonly userId: string;
      readonly artifact?: ActiveFileArtifact | null;
    },
    signal: AbortSignal,
  ) => {
    const file = args.file;
    if (!file.isReady) {
      return null;
    }
    const artifact =
      args.artifact !== undefined
        ? args.artifact
        : await set(findActiveArtifactForFile$, file, signal);
    if (!artifact) {
      return null;
    }
    await set(
      claimArtifactEmailInvitations$,
      {
        artifactId: artifact.id,
        orgId: file.orgId,
        userId: args.userId,
      },
      signal,
    );
    const [share] = await get(db$)
      .select({ userId: artifactShares.userId })
      .from(artifactShares)
      .where(
        and(
          eq(artifactShares.artifactId, artifact.id),
          eq(artifactShares.orgId, file.orgId),
          eq(artifactShares.userId, args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!share) {
      return null;
    }
    const signed = await set(signArtifactFileUrls$, file, signal);
    const previewImageUrl = await set(
      sharedFileCover$,
      file,
      artifact.thumbnail?.url,
      signal,
    );
    const sizeBytes = completedPrivateAttachmentSize(file);
    return {
      ...signed,
      title: artifact.title,
      filename: file.filename,
      contentType: file.contentType,
      ...(sizeBytes !== null ? { sizeBytes } : {}),
      ...(previewImageUrl ? { previewImageUrl } : {}),
      target: { kind: "file" as const, id: file.id },
    };
  },
);

/** Live references follow content revisions while retaining the original access identity.
 * Snapshot readers keep using their recorded immutable object keys. */
export const resolveLiveArtifactFile$ = command(
  async (
    { set },
    source: string | PrivateArtifactRecord,
    signal: AbortSignal,
  ) => {
    const original =
      typeof source === "string"
        ? await set(privateArtifactRecord$, source, signal)
        : source;
    if (!original) {
      return null;
    }
    const artifact = await set(findActiveArtifactForFile$, original, signal);
    if (!artifact?.currentFileId) {
      return { file: original, artifact };
    }
    const current = await set(
      privateArtifactRecord$,
      artifact.currentFileId,
      signal,
    );
    return current?.isReady &&
      current.orgId === original.orgId &&
      current.userId === original.userId
      ? { file: { ...current, id: original.id }, artifact }
      : null;
  },
);

export const liveArtifactFile$ = command(
  async (
    { set },
    source: string | PrivateArtifactRecord,
    signal: AbortSignal,
  ) => {
    const resolved = await set(resolveLiveArtifactFile$, source, signal);
    return resolved?.file ?? null;
  },
);

// Match findActiveArtifactByFileId$: a direct file takes precedence over
// an image of the same bytes, even when the direct row fails ownership.
export const readLiveArtifactFiles$ = command(
  async (
    { get },
    originals: readonly PrivateArtifactRecord[],
    signal: AbortSignal,
  ) => {
    const ids = [
      ...new Set(
        originals.map((file) => {
          return file.id;
        }),
      ),
    ];
    const resolved = new Map<
      string,
      {
        file: PrivateArtifactRecord;
        artifact: Pick<
          typeof artifacts.$inferSelect,
          "visibility" | "thumbnail"
        > | null;
      }
    >();
    if (!ids.length) {
      return resolved;
    }
    // Keep each side indexable by (kind, entity_id) or image.file_id.
    const db = get(db$);
    const columns = {
      kind: artifacts.kind,
      orgId: artifacts.orgId,
      authorUserId: artifacts.authorUserId,
      visibility: artifacts.visibility,
      thumbnail: artifacts.thumbnail,
      currentFileId: artifacts.currentFileId,
      current: files,
    };
    const direct = db
      .select({ fileId: artifacts.entityId, ...columns })
      .from(artifacts)
      .leftJoin(files, eq(files.id, artifacts.currentFileId))
      .where(
        and(
          isNull(artifacts.deletedAt),
          eq(artifacts.kind, "file"),
          inArray(artifacts.entityId, ids),
        ),
      );
    const images = db
      .select({ fileId: imageArtifacts.fileId, ...columns })
      .from(imageArtifacts)
      .innerJoin(
        artifacts,
        and(
          eq(artifacts.kind, "image"),
          eq(artifacts.entityId, imageArtifacts.id),
        ),
      )
      .leftJoin(files, eq(files.id, artifacts.currentFileId))
      .where(
        and(isNull(artifacts.deletedAt), inArray(imageArtifacts.fileId, ids)),
      );
    const rows = await direct.unionAll(images);
    signal.throwIfAborted();
    const byFile = new Map<string, (typeof rows)[number]>();
    for (const row of rows) {
      if (row.kind === "file" || !byFile.has(row.fileId)) {
        byFile.set(row.fileId, row);
      }
    }
    for (const original of originals) {
      const row = byFile.get(original.id);
      const artifact =
        row &&
        row.orgId === original.orgId &&
        row.authorUserId === original.userId
          ? row
          : null;
      if (!artifact?.currentFileId) {
        resolved.set(original.id, { file: original, artifact });
        continue;
      }
      const current = privateArtifactFromRow(artifact.current ?? undefined);
      if (
        current?.isReady &&
        current.orgId === original.orgId &&
        current.userId === original.userId
      ) {
        resolved.set(original.id, {
          file: { ...current, id: original.id },
          artifact,
        });
      }
    }
    return resolved;
  },
);
