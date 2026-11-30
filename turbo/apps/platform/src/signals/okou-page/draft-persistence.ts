import type {
  GenerationTemplateRequest,
  ImageAnnotation,
  PersistedAttachment,
  UserMessageInputDocument,
  UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  textToMessageDocument,
  restoredMessageToDraftDocument,
  type EditorDocumentSnapshot,
} from "./user-message-document-codec.ts";

interface DraftAttachmentSnapshot extends PersistedAttachment {
  readonly annotatedFileId?: string;
  readonly annotations?: ImageAnnotation;
}

export interface DraftPersistencePayload {
  readonly userMessage: UserMessageInputDocument | null;
  readonly attachments: PersistedAttachment[] | null;
}

interface DraftPersistenceSource {
  readonly input: string;
  readonly editorDocument: EditorDocumentSnapshot | null;
  readonly restoredUserMessage: UserMessageDocument | null;
  readonly generationTemplate: GenerationTemplateRequest | undefined;
  readonly attachments: readonly DraftAttachmentSnapshot[];
  readonly voiceClipIds: readonly string[];
}

export function buildDraftPersistencePayload(
  source: DraftPersistenceSource,
): DraftPersistencePayload {
  const content = source.input.trim() || null;
  const attachments: PersistedAttachment[] | null =
    source.attachments.length > 0
      ? source.attachments.map((attachment) => {
          return {
            id: attachment.id,
            url: attachment.url,
            filename: attachment.filename,
            contentType: attachment.contentType,
            size: attachment.size,
          };
        })
      : null;
  const hasFallbackUserMessageDraft =
    content !== null ||
    source.generationTemplate !== undefined ||
    attachments !== null ||
    source.voiceClipIds.length > 0;

  let userMessage: UserMessageInputDocument | null = null;
  if (source.editorDocument) {
    const serialized = source.editorDocument.toDraft({
      selectedTemplate: source.generationTemplate,
      attachments: source.attachments,
      voiceClipIds: source.voiceClipIds,
    });
    if (!serialized && hasFallbackUserMessageDraft) {
      throw new Error("Failed to serialize composer draft");
    }
    if (serialized) {
      userMessage = serialized.userMessage;
    }
  } else if (source.restoredUserMessage) {
    userMessage = restoredMessageToDraftDocument(
      source.restoredUserMessage,
      source.attachments,
      source.voiceClipIds,
    );
    if (!userMessage && hasFallbackUserMessageDraft) {
      throw new Error("Failed to serialize restored composer draft");
    }
  } else if (hasFallbackUserMessageDraft) {
    userMessage = textToMessageDocument(
      source.input,
      undefined,
      source.attachments,
      source.voiceClipIds,
    );
    if (!userMessage) {
      throw new Error("Failed to serialize user-message draft");
    }
  }

  const whitespaceOnly = userMessage?.parts.every((part) => {
    return part.type === "text" && part.text.trim().length === 0;
  });
  return {
    userMessage: whitespaceOnly && attachments === null ? null : userMessage,
    attachments,
  };
}
