import { artifactReferencePath } from "@okouai/api-contracts/contracts/artifact-references";
import { artifacts } from "@okouai/db/schema/artifact";
import { files } from "@okouai/db/schema/file";
import { command } from "ccstate";
import { and, eq, isNull, or } from "drizzle-orm";
import { v5 as uuidv5 } from "uuid";

import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { resolveArtifactPreviewUrl$ } from "./artifact-preview-url.service";
import { writeDb$ } from "../external/db";
import {
  openS3ObjectStream$,
  putImmutableS3Object,
  s3ObjectHead,
} from "../external/s3";
import { canExtractPoster, extractVideoPoster } from "../external/video-poster";
import { notifyArtifactCatalogChanged$ } from "./artifact-catalog.service";
import {
  completePrivateArtifact$,
  fileStorageBucket,
  privateArtifactRecords$,
  privateArtifactRecord$,
  type PrivateArtifactRecord,
  reservePrivateArtifact$,
} from "./private-artifact-storage.service";

const filename = "poster.jpg";
const contentType = "image/jpeg";

// Each immutable file revision has its own derivative, including attachments
// that have no Library row. The reference carries no access credentials.
function posterId(fileId: string) {
  return uuidv5(`${fileId.toLowerCase()}:video-poster:v1`, uuidv5.URL);
}

function posterUrl(id: string) {
  return new URL(artifactReferencePath(id, filename), env("APP_URL")).href;
}

function readyPoster(
  cover: PrivateArtifactRecord | null | undefined,
  owner: { readonly userId: string; readonly orgId: string },
) {
  return (
    cover?.isReady &&
    cover.origin === "system" &&
    cover.contentType === contentType &&
    cover.userId === owner.userId &&
    cover.orgId === owner.orgId
  );
}

// Called only after granting access to the source video. Never sign a URL
// supplied by a caller or a different artifact's private thumbnail.
export const sharedFileCover$ = command(
  async (
    { set },
    file: PrivateArtifactRecord,
    url: string | null | undefined,
    signal: AbortSignal,
  ) => {
    if (
      !url ||
      !file.contentType.startsWith("video/") ||
      url !== posterUrl(posterId(file.id))
    ) {
      return url;
    }
    const cover = await set(privateArtifactRecord$, posterId(file.id), signal);
    if (!cover || !readyPoster(cover, file)) {
      return null;
    }
    const preview = await set(
      resolveArtifactPreviewUrl$,
      { bucket: cover.bucket, key: cover.key, signingDate: nowDate() },
      signal,
    );
    return preview.url;
  },
);

export const videoPosterUrls$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly ids: readonly string[];
    },
    signal: AbortSignal,
  ) => {
    const covers = await set(
      privateArtifactRecords$,
      args.ids.map(posterId),
      signal,
    );
    const result = new Map<string, string>();
    for (const id of args.ids) {
      const cover = covers.get(posterId(id));
      if (cover && readyPoster(cover, args)) {
        result.set(id, posterUrl(cover.id));
      }
    }
    return result;
  },
);

export const consumeVideoUpload$ = command(
  async ({ get, set }, fileId: string, signal: AbortSignal) => {
    const db = set(writeDb$);
    const [file] = await db
      .select()
      .from(files)
      .where(and(eq(files.id, fileId), isNull(files.deletedAt)));
    signal.throwIfAborted();
    if (
      !file?.storageKey ||
      file.origin === "system" ||
      file.sizeBytes === null ||
      !canExtractPoster(file.contentType, file.sizeBytes)
    ) {
      return;
    }
    const owner = { userId: file.ownerUserId, orgId: file.orgId };
    const existing = await set(
      videoPosterUrls$,
      { ...owner, ids: [file.id] },
      signal,
    );
    const id = posterId(file.id);
    if (!existing.has(file.id)) {
      const key = file.storageKey;
      const bucket = fileStorageBucket(key);
      const head = await get(s3ObjectHead(bucket, key, signal));
      signal.throwIfAborted();
      if (
        head.kind === "missing" ||
        !head.etag ||
        head.contentLength !== file.sizeBytes
      ) {
        return;
      }
      const stream = await set(
        openS3ObjectStream$,
        { bucket, key, byteLength: file.sizeBytes, etag: head.etag },
        signal,
      );
      if (!stream) {
        return;
      }
      const jpeg = await extractVideoPoster(stream);
      signal.throwIfAborted();
      const cover = await set(
        reservePrivateArtifact$,
        { ...owner, id, filename, contentType, purpose: "video-poster" },
        signal,
      );
      await get(
        putImmutableS3Object(cover.bucket, cover.key, jpeg, contentType, {
          metadata: cover.metadata,
          signal,
        }),
      );
      signal.throwIfAborted();
      await set(
        completePrivateArtifact$,
        { id, url: null, size: jpeg.length, contentType },
        signal,
      );
      signal.throwIfAborted();
    }

    // A late result must never replace a custom cover or a newer edit.
    const changed = await db
      .update(artifacts)
      .set({ thumbnail: { url: posterUrl(id) } })
      .where(
        and(
          eq(artifacts.orgId, file.orgId),
          eq(artifacts.authorUserId, file.ownerUserId),
          eq(artifacts.kind, "file"),
          isNull(artifacts.deletedAt),
          isNull(artifacts.thumbnail),
          or(
            eq(artifacts.currentFileId, file.id),
            and(
              isNull(artifacts.currentFileId),
              eq(artifacts.entityId, file.id),
            ),
          ),
        ),
      )
      .returning({
        id: artifacts.id,
        orgId: artifacts.orgId,
        authorUserId: artifacts.authorUserId,
        chatThreadId: artifacts.chatThreadId,
      });
    signal.throwIfAborted();
    for (const row of changed) {
      await set(notifyArtifactCatalogChanged$, row);
    }
  },
);
