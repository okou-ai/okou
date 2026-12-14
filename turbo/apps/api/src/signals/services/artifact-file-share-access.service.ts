import { command } from "ccstate";
import { and, eq, isNull } from "drizzle-orm";
import { artifacts, imageArtifacts } from "@okouai/db/schema/artifact";
import { artifactShares } from "@okouai/db/schema/artifact-share";
import { db$ } from "../external/db";
import {
  privateArtifactRecord$,
  type PrivateArtifactRecord,
} from "./private-artifact-storage.service";
import { resolveArtifactPreviewUrl$ } from "./artifact-preview-url.service";
import { resolveArtifactDownloadUrl$ } from "./artifact-download-url.service";
import { nowDate } from "../../lib/time";
import { claimArtifactEmailInvitations$ } from "./artifact-email-invitations.service";

const ACTIVE_FILE_ARTIFACT_COLUMNS = {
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
 * Find the active (non-deleted) `artifacts` row backing a stored file ID using
 * single-table unique index lookups (no joins or subqueries).
 */
export const findActiveArtifactByFileId$ = command(
  async ({ get }, fileId: string, signal: AbortSignal) => {
    const database = get(db$);
    const [fileArtifact] = await database
      .select(ACTIVE_FILE_ARTIFACT_COLUMNS)
      .from(artifacts)
      .where(
        and(
          eq(artifacts.kind, "file"),
          eq(artifacts.entityId, fileId),
          isNull(artifacts.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (fileArtifact) {
      return fileArtifact;
    }

    const [image] = await database
      .select({ id: imageArtifacts.id })
      .from(imageArtifacts)
      .where(eq(imageArtifacts.fileId, fileId))
      .limit(1);
    signal.throwIfAborted();
    if (!image) {
      return null;
    }

    const [imageArtifact] = await database
      .select(ACTIVE_FILE_ARTIFACT_COLUMNS)
      .from(artifacts)
      .where(
        and(
          eq(artifacts.kind, "image"),
          eq(artifacts.entityId, image.id),
          isNull(artifacts.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return imageArtifact ?? null;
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
    const preview = await set(
      resolveArtifactPreviewUrl$,
      { bucket: file.bucket, key: file.key, signingDate: nowDate() },
      signal,
    );
    const downloadUrl = await set(resolveArtifactDownloadUrl$, file, signal);
    signal.throwIfAborted();
    const previewImageUrl = artifact.thumbnail?.url ?? null;
    return {
      ...preview,
      downloadUrl,
      filename: file.filename,
      contentType: file.contentType,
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
