import { enum as zEnum } from "zod";
import { command } from "ccstate";
import { and, eq, inArray, isNull } from "drizzle-orm";
import { files } from "@okouai/db/schema/file";
import {
  MAX_TOTAL_AUDIO_BYTES,
  MAX_VOICE_CLIPS,
} from "@okouai/api-contracts/contracts/voice-clips";
import { badRequestMessage, notFound } from "../../lib/error";
import { db$ } from "../external/db";
import { downloadS3BufferWithMaxBytes$ } from "../external/s3";
import {
  privateArtifactFromRow,
  readPrivateAttachmentRows,
  type PrivateAttachmentRow,
} from "./private-artifact-storage.service";

const audioTypes = zEnum([
  "audio/wav",
  "audio/mpeg",
  "audio/mp3",
  "audio/mp4",
  "audio/m4a",
  "audio/ogg",
  "audio/flac",
  "audio/webm",
  "audio/x-aac",
]);

type PrivateMediaRequest = {
  readonly orgId: string;
  readonly userId: string;
  readonly fileIds: readonly string[];
};

interface PrivateMedia {
  readonly bucket: string;
  readonly key: string;
  readonly size: number;
  readonly mimeType: string;
}

function ownedMedia(
  args: PrivateMediaRequest,
  row: PrivateAttachmentRow | undefined,
): PrivateMedia | null {
  const record =
    row?.userId === args.userId && row.orgId === args.orgId
      ? privateArtifactFromRow(row)
      : null;
  const size = record?.sizeBytes;
  if (
    !record ||
    !record.isReady ||
    !size ||
    size < 0 ||
    !Number.isSafeInteger(size)
  ) {
    return null;
  }
  const mimeType = record.contentType.split(";")[0]?.trim().toLowerCase() ?? "";
  return { bucket: record.bucket, key: record.key, size, mimeType };
}

export function voiceClipRequestError(fileIds: readonly string[]) {
  if (fileIds.length > MAX_VOICE_CLIPS) {
    return badRequestMessage("Too many voice clips");
  }
  return null;
}

export function resolveVoiceClipRecords(
  args: PrivateMediaRequest,
  records: ReadonlyMap<string, PrivateAttachmentRow>,
) {
  const clips: PrivateMedia[] = [];
  let total = 0;
  for (const id of args.fileIds) {
    const row = records.get(id.toLowerCase());
    const clip = ownedMedia(args, row);
    if (!clip) {
      return notFound("Private audio clip not found or upload incomplete");
    }
    if (!audioTypes.safeParse(clip.mimeType).success) {
      return badRequestMessage("Unsupported audio content type");
    }
    total += clip.size;
    if (total > MAX_TOTAL_AUDIO_BYTES) {
      return badRequestMessage("Voice clips exceed 25 MiB in total");
    }
    clips.push(clip);
  }
  return { clips };
}

const readMediaRecords$ = command(
  async ({ get }, args: PrivateMediaRequest, signal: AbortSignal) => {
    signal.throwIfAborted();
    const ids = args.fileIds.map((id) => {
      return id.toLowerCase();
    });
    const rows = await readPrivateAttachmentRows(
      get(db$),
      and(
        eq(files.orgId, args.orgId),
        eq(files.ownerUserId, args.userId),
        isNull(files.deletedAt),
        inArray(files.id, ids),
      ),
    );
    signal.throwIfAborted();
    return new Map(
      rows.map((row) => {
        return [row.id, row];
      }),
    );
  },
);

export const resolveVoiceClips$ = command(
  async ({ set }, args: PrivateMediaRequest, signal: AbortSignal) => {
    signal.throwIfAborted();
    const error = voiceClipRequestError(args.fileIds);
    if (error) {
      return error;
    }
    const records = await set(readMediaRecords$, args, signal);
    return resolveVoiceClipRecords(args, records);
  },
);

export const loadPrivateMedia$ = command(
  async ({ set }, clips: readonly PrivateMedia[], signal: AbortSignal) => {
    const media = [];
    for (const clip of clips) {
      const bytes = await set(
        downloadS3BufferWithMaxBytes$,
        { ...clip, maxBytes: clip.size },
        signal,
      );
      if (bytes.length !== clip.size) {
        throw new Error("Private media size changed");
      }
      media.push({ data: bytes.toString("base64"), mimeType: clip.mimeType });
    }
    signal.throwIfAborted();
    return media;
  },
);

const titleMediaTypes = zEnum([
  ...audioTypes.options,
  "image/jpeg",
  "image/png",
  "image/webp",
  "image/heic",
  "image/heif",
]);

// Keep the same bounded inline payload as a voice message, including mixed uploads.
export const loadTitleMedia$ = command(
  async ({ set }, args: PrivateMediaRequest, signal: AbortSignal) => {
    if (!args.fileIds.length) {
      return [];
    }
    const records = await set(readMediaRecords$, args, signal);
    const media: PrivateMedia[] = [];
    let remaining = MAX_TOTAL_AUDIO_BYTES;
    for (const id of args.fileIds) {
      const item = ownedMedia(args, records.get(id.toLowerCase()));
      if (
        !item ||
        item.size > remaining ||
        !titleMediaTypes.safeParse(item.mimeType).success
      ) {
        continue;
      }
      remaining -= item.size;
      media.push(item);
    }
    return set(loadPrivateMedia$, media, signal);
  },
);
