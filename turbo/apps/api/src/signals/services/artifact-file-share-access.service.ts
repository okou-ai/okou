import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { artifactEditorAccess } from "./artifact-editor-access";
import { command } from "ccstate";
import { and, eq, inArray, isNull, or, sql } from "drizzle-orm";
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

/**
 * Find the active (non-deleted) `artifacts` row backing a stored file.
 *
 * Principle 3 & 4: a file without an active `artifacts` row (including user
 * attachments, system captures, and Library-deleted artifacts) is strictly
 * owner-only for `(ownerUserId, orgId)`.
 */
export const findActiveArtifactForFile$ = command(
  async (
    { get },
    file: {
      readonly id: string;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ) => {
    const database = get(db$);
    const [artifact] = await database
      .select({
        id: artifacts.id,
        currentFileId: artifacts.currentFileId,
        publicEditor: sql`(${artifactEditorAccess(null)})`.mapWith(
          pgBooleanDecoder,
        ),
        kind: artifacts.kind,
        title: artifacts.title,
        visibility: artifacts.visibility,
        thumbnail: artifacts.thumbnail,
        updatedAt: artifacts.updatedAt,
      })
      .from(artifacts)
      .where(
        and(
          eq(artifacts.orgId, file.orgId),
          eq(artifacts.authorUserId, file.userId),
          isNull(artifacts.deletedAt),
          or(
            and(eq(artifacts.kind, "file"), eq(artifacts.entityId, file.id)),
            and(
              eq(artifacts.kind, "image"),
              inArray(
                artifacts.entityId,
                database
                  .select({ id: imageArtifacts.id })
                  .from(imageArtifacts)
                  .where(eq(imageArtifacts.fileId, file.id)),
              ),
            ),
          ),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return artifact ?? null;
  },
);

/** Grant temporary file credentials when the viewer has an active `artifact_shares` row. */
export const resolveInvitedArtifactFile$ = command(
  async (
    { get, set },
    args: { readonly file: PrivateArtifactRecord; readonly userId: string },
    signal: AbortSignal,
  ) => {
    const file = args.file;
    if (!file.isReady) {
      return null;
    }
    const artifact = await set(findActiveArtifactForFile$, file, signal);
    if (!artifact) {
      return null;
    }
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
export const liveArtifactFile$ = command(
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
      return original;
    }
    const current = await set(
      privateArtifactRecord$,
      artifact.currentFileId,
      signal,
    );
    return current?.isReady &&
      current.orgId === original.orgId &&
      current.userId === original.userId
      ? { ...current, id: original.id }
      : null;
  },
);
