import { enum as zEnum } from "zod";
import { files } from "@okouai/db/schema/file";
import { command } from "ccstate";
import { and, eq, inArray, isNull } from "drizzle-orm";
import { db$ } from "../external/db";
import { downloadS3BufferWithMaxBytes$ } from "../external/s3";
import { settle } from "../utils";
import {
  completedPrivateAttachmentSize,
  privateArtifactFromRow,
  readPrivateAttachmentRows,
} from "./private-artifact-storage.service";

// Bound the extra work and leave room for base64 encoding in the inline request.
const MAX_MEDIA_BYTES = 10 * 1024 * 1024;
const MAX_MEDIA_PARTS = 4;
const supportedTypes = zEnum([
  "image/jpeg",
  "image/png",
  "image/webp",
  "image/heic",
  "image/heif",
  "application/pdf",
  "audio/wav",
  "audio/mpeg",
  "audio/mp3",
  "audio/mp4",
  "audio/m4a",
  "audio/ogg",
  "audio/flac",
  "audio/webm",
  "audio/aac",
  "video/mp4",
  "video/webm",
  "video/quicktime",
  "video/mpeg",
  "video/3gpp",
]);

export const loadChatTitleMedia$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly fileIds: readonly string[];
    },
    signal: AbortSignal,
  ) => {
    const ids = new Set(
      args.fileIds.map((id) => {
        return id.toLowerCase();
      }),
    );
    const rows = await readPrivateAttachmentRows(
      get(db$),
      and(
        eq(files.orgId, args.orgId),
        eq(files.ownerUserId, args.userId),
        isNull(files.deletedAt),
        inArray(files.id, [...ids]),
      ),
    );
    signal.throwIfAborted();
    const records = new Map(
      rows.map((row) => {
        return [row.id, row] as const;
      }),
    );
    const media = [];
    let remaining = MAX_MEDIA_BYTES;
    let attempts = 0;
    for (const id of ids) {
      const row = records.get(id);
      const file = privateArtifactFromRow(row);
      const size = row && completedPrivateAttachmentSize(row);
      const mimeType = file?.contentType.split(";")[0]?.trim().toLowerCase();
      if (
        !file ||
        !size ||
        size > remaining ||
        !mimeType ||
        !supportedTypes.safeParse(mimeType).success
      ) {
        continue;
      }
      remaining -= size;
      attempts++;
      const bytes = await settle(
        set(
          downloadS3BufferWithMaxBytes$,
          {
            bucket: file.bucket,
            key: file.key,
            maxBytes: size,
          },
          signal,
        ),
        signal,
      );
      if (bytes.ok && bytes.value.length === size) {
        media.push({ mimeType, data: bytes.value.toString("base64") });
      }
      if (attempts === MAX_MEDIA_PARTS || remaining === 0) {
        break;
      }
    }
    return media;
  },
);
