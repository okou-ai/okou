import { artifactMutation } from "./artifact-mutation";
import { artifactReferencePath } from "@okouai/api-contracts/contracts/artifact-references";
import { artifacts } from "@okouai/db/schema/artifact";
import { files } from "@okouai/db/schema/file";
import { command } from "ccstate";
import { and, eq, isNull, or } from "drizzle-orm";
import { v5 as uuidv5 } from "uuid";

import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import {
  artifactPreviewUrlKey,
  resolveArtifactPreviewUrls$,
} from "./artifact-preview-url.service";
import { writeDb$ } from "../external/db";
import {
  openS3ObjectStream$,
  putImmutableS3Object$,
  s3ObjectHead,
} from "../external/s3";
import { canExtractPoster, extractVideoPoster } from "../external/video-poster";
import { notifyArtifactCatalogChanged$ } from "./artifact-catalog.service";
import {
  completePrivateArtifact$,
  fileStorageBucket,
  privateArtifactRecords$,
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

// Only pass files the viewer can already read. A catalog URL alone cannot
// authorize a private object, even when it points to another owner's poster.
export const sharedFileCovers$ = command(
  async (
    { set },
    entries: readonly {
      readonly file: PrivateArtifactRecord;
      readonly cover?: string | null;
    }[],
    signal: AbortSignal,
  ) => {
    const urls = new Map<string, string>();
    const videos = new Map<string, PrivateArtifactRecord>();
    for (const { file, cover } of entries) {
      if (!cover) {
        continue;
      }
      if (file.contentType.startsWith("video/")) {
        const id = posterId(file.revisionId);
        if (cover === posterUrl(id)) {
          videos.set(id, file);
          continue;
        }
      }
      urls.set(file.id, cover);
    }
    if (!videos.size) {
      return urls;
    }
    const covers = await set(
      privateArtifactRecords$,
      [...videos.keys()],
      signal,
    );
    const verified = new Map<string, PrivateArtifactRecord>();
    for (const [id, file] of videos) {
      const cover = covers.get(id);
      if (cover && readyPoster(cover, file)) {
        verified.set(file.id, cover);
      }
    }
    const signed = await set(
      resolveArtifactPreviewUrls$,
      { targets: [...verified.values()], signingDate: nowDate() },
      signal,
    );
    for (const [id, cover] of verified) {
      const preview = signed.get(artifactPreviewUrlKey(cover));
      if (preview) {
        urls.set(id, preview.url);
      }
    }
    return urls;
  },
);

export const sharedFileCover$ = command(
  async (
    { set },
    file: PrivateArtifactRecord,
    cover: string | null | undefined,
    signal: AbortSignal,
  ) => {
    const urls = await set(sharedFileCovers$, [{ file, cover }], signal);
    return urls.get(file.id);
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
      await set(
        putImmutableS3Object$,
        {
          bucket: cover.bucket,
          key: cover.key,
          body: jpeg,
          contentType,
          metadata: cover.metadata,
        },
        signal,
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
        streamSeq: artifactMutation(),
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
