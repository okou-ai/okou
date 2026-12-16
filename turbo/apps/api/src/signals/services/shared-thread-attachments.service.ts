import { randomUUID } from "node:crypto";
import { command } from "ccstate";
import {
  annotatedImageFilename,
  type UserMessageDocument,
  type UserMessagePart,
} from "@okouai/api-contracts/contracts/chat-threads";
import { CURRENT_LINK_LAYOUT } from "@okouai/api-contracts/contracts/link-layout";
import type { SharedMessageAttachment } from "@okouai/api-contracts/contracts/shared-threads";

import {
  buildFileUrlFromKey,
  sanitizeArtifactFilename,
} from "../../lib/file-url";
import type { PrivateArtifactRecord } from "./private-artifact-storage.service";
import { resolveStoredUpload$ } from "./uploaded-artifact.service";
import { copyPublicArtifactObject$ } from "../external/s3";

export interface SharedThreadAttachmentCopy {
  readonly privateRecord: PrivateArtifactRecord | null;
  readonly bucket: string;
  readonly sourceKey: string;
  readonly key: string;
  readonly attachment: SharedMessageAttachment;
}

const prepareSharedThreadAttachment$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly shareId: string;
      readonly records: ReadonlyMap<string, PrivateArtifactRecord>;
      readonly part: Extract<UserMessagePart, { type: "file" }>;
    },
    signal: AbortSignal,
  ): Promise<SharedThreadAttachmentCopy> => {
    const fileId = args.part.annotatedFileId ?? args.part.fileId;
    const resolved = await set(
      resolveStoredUpload$,
      {
        id: fileId,
        userId: args.userId,
        orgId: args.orgId,
      },
      args.records.get(fileId.toLowerCase()) ?? null,
      signal,
    );
    signal.throwIfAborted();
    if (!resolved) {
      throw new Error(
        `Attachment is unavailable: ${args.part.filenameSnapshot}`,
      );
    }
    const { object, privateRecord } = resolved;
    const filename = args.part.annotatedFileId
      ? annotatedImageFilename(args.part.filenameSnapshot)
      : args.part.filenameSnapshot;
    const key = `artifacts/shared-threads/${args.shareId}/${randomUUID()}-${sanitizeArtifactFilename(filename)}`;
    return {
      privateRecord,
      bucket: object.bucket,
      sourceKey: object.key,
      key,
      attachment: {
        filename,
        contentType: object.contentType,
        size: object.size,
        url: object.isPrivate
          ? object.url
          : buildFileUrlFromKey(key, CURRENT_LINK_LAYOUT),
      },
    };
  },
);

export const prepareSharedThreadMessageAttachments$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly shareId: string;
      readonly records: ReadonlyMap<string, PrivateArtifactRecord>;
      readonly document: UserMessageDocument | null;
      readonly copies: Map<string, SharedThreadAttachmentCopy>;
    },
    signal: AbortSignal,
  ): Promise<SharedMessageAttachment[]> => {
    const attachments: SharedMessageAttachment[] = [];
    if (args.document === null) {
      return attachments;
    }
    for (const part of args.document.parts) {
      if (part.type !== "file") {
        continue;
      }
      const fileId = part.annotatedFileId ?? part.fileId;
      let copy = args.copies.get(fileId);
      if (!copy) {
        copy = await set(
          prepareSharedThreadAttachment$,
          { ...args, part },
          signal,
        );
        args.copies.set(fileId, copy);
      }
      attachments.push(copy.attachment);
    }
    return attachments;
  },
);

export const publishSharedThreadAttachments$ = command(
  async (
    { set },
    copies: Iterable<SharedThreadAttachmentCopy>,
    signal: AbortSignal,
  ) => {
    for (const copy of copies) {
      if (copy.privateRecord) {
        // The shared-thread policy snapshots these bytes in private storage.
        continue;
      }
      await set(
        copyPublicArtifactObject$,
        {
          sourceKey: copy.sourceKey,
          key: copy.key,
          filename: copy.attachment.filename,
          contentType: copy.attachment.contentType,
          size: copy.attachment.size,
        },
        signal,
      );
    }
  },
);
