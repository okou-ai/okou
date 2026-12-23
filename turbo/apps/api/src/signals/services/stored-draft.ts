import { readStoredDraftFiles } from "@okouai/api-contracts/contracts/stored-message-parts";
import {
  readStoredDraftMessage,
  persistedAttachmentSchema,
} from "@okouai/api-contracts/validators/chat-threads";
import type { PersistedAttachment } from "@okouai/api-contracts/contracts/chat-threads";
import { apiBackendUrl } from "../../lib/api-backend-url";

export function readStoredDraft(
  draft:
    | {
        readonly draftUserMessage: {
          readonly parts: readonly unknown[];
        } | null;
        readonly draftAttachments?: PersistedAttachment[] | null;
      }
    | undefined,
) {
  const draftUserMessage = readStoredDraftMessage(draft?.draftUserMessage);
  const files = persistedAttachmentSchema
    .array()
    .nullable()
    .parse(draft?.draftAttachments ?? null);
  const parts = draft?.draftUserMessage?.parts;
  if (
    !files?.length ||
    !parts?.some((part) => {
      return (
        typeof part === "object" && part !== null && "annotatedFileId" in part
      );
    })
  ) {
    return { draftUserMessage, draftAttachments: files };
  }
  const byId = new Map(
    files.map((file) => {
      return [file.id, file];
    }),
  );
  return {
    draftUserMessage,
    draftAttachments: readStoredDraftFiles(
      parts,
      (id) => {
        return byId.get(id);
      },
      apiBackendUrl(),
    ),
  };
}
