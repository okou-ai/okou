import { isChatRunReference } from "@okouai/api-contracts/contracts/chat-run-reference";
import { withoutPresentationPreferenceContext } from "@okouai/api-contracts/contracts/presentation-preference-context";
import {
  userMessageDocumentSchema,
  userMessageInputDocumentSchema,
  artifactMentionSchema,
  projectMentionSchema,
  workspaceFileMentionSchema,
  workspaceSkillMentionSchema,
  generationTemplateRequestSchema,
} from "@okouai/api-contracts/validators/chat-threads";
import {
  readSuggestionContext,
  suggestionContextPart,
  suggestionContextSchema,
  suggestionFeedbacks,
} from "@okouai/api-contracts/contracts/suggestion-context";
import type { PresentationOutputFormat } from "@okouai/core/presentation-output-format";
import type { JSONContent } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import type {
  FeedbackNotePart,
  GenerationTemplateRequest,
  ImageAnnotation,
  PersistedAttachment,
  UserMessageDocument,
  UserMessageInputDocument,
  UserMessagePart,
} from "@okouai/api-contracts/contracts/chat-threads";

import { i18n } from "../../i18n/index.ts";
import type { RestorableAttachment } from "./chat-draft.ts";
import { formatFeedbackPrompt, type FeedbackSource } from "./chat-feedback.ts";
import { serializeChatThreadMention } from "./chat-thread-suggestion-domain.ts";
import { generationTemplateKind } from "@okouai/core/generation-template-kind";

export const ARTIFACT_MENTION_NODE_NAME = "artifactMention";
export const PROJECT_MENTION_NODE_NAME = "projectMention";
export const WORKSPACE_FILE_MENTION_NODE_NAME = "workspaceFileMention";
export const WORKSPACE_SKILL_MENTION_NODE_NAME = "workspaceSkillMention";
export const CHAT_THREAD_MENTION_NODE_NAME = "chatThreadMention";
export const TEMPLATE_ATTACHMENT_NODE_NAME = "templateAttachment";
export const INLINE_TEMPLATE_NODE_NAME = "inlineTemplate";
const FEEDBACK_ITEM_NODE_NAME = "feedbackItem";

export type MessageDocumentAttachment = PersistedAttachment & {
  readonly annotatedFileId?: string;
  readonly annotations?: ImageAnnotation;
};

export interface EditorDocumentContext {
  readonly selectedTemplate?: GenerationTemplateRequest;
  readonly attachments?: readonly MessageDocumentAttachment[];
  readonly voiceClipIds?: readonly string[];
}

export interface EditorDocumentSnapshot {
  readonly toEditorDocument: () => JSONContent;
  readonly toMessageDocument: (
    context?: EditorDocumentContext,
  ) => UserMessageInputDocument | null;
  readonly toDraft: (
    context?: EditorDocumentContext,
  ) => EditorDraftDocument | null;
}

export interface EditorDraftDocument {
  readonly userMessage: UserMessageInputDocument;
}

export function shouldUseUserMessage(
  document: UserMessageDocument | null | undefined,
): document is UserMessageDocument {
  return document !== null && document !== undefined;
}

/** Identity of an inline reference chip, or null for every other part. */
function inlineReferenceKey(part: UserMessagePart): string | null {
  if (part.type === "chat_thread" && !isChatRunReference(part)) {
    return `chat_thread:${part.threadId}`;
  }
  if (part.type === "artifact") {
    return `artifact:${part.artifactId.toLowerCase()}`;
  }
  if (part.type === "project") {
    return `project:${part.projectId}`;
  }
  if (part.type === "workspace_file") {
    return `workspace_file:${part.workspaceId}:${part.path}`;
  }
  if (part.type === "workspace_skill") {
    return `workspace_skill:${part.workspaceId}:${part.name}:${part.path}`;
  }
  return null;
}

function isReferenceOrBlank(part: UserMessagePart): boolean {
  return (
    inlineReferenceKey(part) !== null ||
    (part.type === "text" && part.text.trim().length === 0)
  );
}

/**
 * A prefix made only of reference chips (Fork, "Use in chat") sits on the line
 * above the current draft instead of a paragraph away, and a reference the
 * draft already holds is not repeated. Prefixes with their own text keep the
 * paragraph break that separates two prompts.
 */
function prependReferences(
  prefix: readonly UserMessagePart[],
  current: UserMessageDocument,
): UserMessageDocument {
  const currentReferences = new Set(
    current.parts.map(inlineReferenceKey).filter((key) => {
      return key !== null;
    }),
  );
  const added = prefix.filter((part) => {
    const key = inlineReferenceKey(part);
    return key === null || !currentReferences.has(key);
  });
  const addsReference = added.some((part) => {
    return inlineReferenceKey(part) !== null;
  });
  return withoutPresentationPreferenceContext(
    userMessageDocumentSchema.parse(
      addsReference
        ? {
            version: 1,
            parts: [...added, { type: "text", text: "\n" }, ...current.parts],
          }
        : current,
    ),
  );
}

/** Preserve editable parts while keeping the current draft's source envelope. */
export function prependMessageDocument(
  prefix: UserMessageDocument,
  current: UserMessageDocument | null,
): UserMessageDocument {
  if (!current) {
    return withoutPresentationPreferenceContext(
      userMessageDocumentSchema.parse(prefix),
    );
  }
  if (prefix.parts.every(isReferenceOrBlank)) {
    return prependReferences(prefix.parts, current);
  }
  const hasCurrentSource = current.parts.some((part) => {
    return (
      part.type === "source" ||
      part.type === "automation" ||
      isChatRunReference(part)
    );
  });
  const parts: UserMessagePart[] = prefix.parts.map((part) => {
    if (
      hasCurrentSource &&
      (part.type === "source" ||
        part.type === "automation" ||
        isChatRunReference(part))
    ) {
      return {
        type: "additional_info",
        text: `Suggested action source context: ${JSON.stringify(part)}`,
      };
    }
    return part;
  });
  return withoutPresentationPreferenceContext(
    userMessageDocumentSchema.parse({
      version: 1,
      parts: [...parts, { type: "text", text: "\n\n" }, ...current.parts],
    }),
  );
}

interface TextMessageTemplateSnapshot {
  readonly titleSnapshot: string;
  readonly template: GenerationTemplateRequest;
}

function appendTextPart(parts: UserMessagePart[], text: string): void {
  if (text.length === 0) {
    return;
  }
  const previous = parts.at(-1);
  if (previous?.type === "text") {
    parts[parts.length - 1] = {
      type: "text",
      text: previous.text + text,
    };
    return;
  }
  parts.push({ type: "text", text });
}

function chatThreadPart(
  node: ProseMirrorNode,
): Extract<UserMessagePart, { type: "chat_thread" }> | null {
  const threadId: unknown = node.attrs.threadId;
  const title: unknown = node.attrs.title;
  if (typeof threadId !== "string" || typeof title !== "string") {
    return null;
  }
  return {
    type: "chat_thread",
    threadId,
    titleSnapshot: title,
  };
}

function selectedTemplatePart(
  node: ProseMirrorNode,
  selectedTemplate: GenerationTemplateRequest | undefined,
): UserMessagePart | null {
  const templateType: unknown = node.attrs.templateType;
  const title: unknown = node.attrs.title;
  if (
    selectedTemplate === undefined ||
    templateType !== templateAttachmentType(selectedTemplate) ||
    typeof title !== "string"
  ) {
    return null;
  }
  return {
    type: "template",
    titleSnapshot: title,
    template: selectedTemplate,
  };
}

function inlineTemplatePart(
  node: ProseMirrorNode,
): Extract<UserMessagePart, { type: "template" }> | null {
  const title: unknown = node.attrs.title;
  const parsedTemplate = generationTemplateRequestSchema.safeParse(
    node.attrs.template,
  );
  if (typeof title !== "string" || !parsedTemplate.success) {
    return null;
  }
  return {
    type: "template",
    titleSnapshot: title,
    template: parsedTemplate.data,
  };
}

function appendParagraphParts(
  paragraph: ProseMirrorNode,
  parts: UserMessagePart[],
): boolean {
  for (let index = 0; index < paragraph.childCount; index++) {
    const node = paragraph.child(index);
    if (node.isText) {
      if (typeof node.text !== "string") {
        return false;
      }
      appendTextPart(parts, node.text);
      continue;
    }
    if (node.type.name === "hardBreak") {
      appendTextPart(parts, "\n");
      continue;
    }
    if (node.type.name === ARTIFACT_MENTION_NODE_NAME) {
      const parsed = artifactMentionSchema.safeParse({
        type: "artifact",
        artifactId: node.attrs.artifactId,
        titleSnapshot: node.attrs.title,
      });
      if (!parsed.success) {
        return false;
      }
      parts.push(parsed.data);
      continue;
    }
    if (node.type.name === PROJECT_MENTION_NODE_NAME) {
      const parsed = projectMentionSchema.safeParse({
        type: "project",
        projectId: node.attrs.projectId,
        nameSnapshot: node.attrs.name,
      });
      if (!parsed.success) {
        return false;
      }
      parts.push(parsed.data);
      continue;
    }
    if (node.type.name === WORKSPACE_FILE_MENTION_NODE_NAME) {
      const parsed = workspaceFileMentionSchema.safeParse({
        type: "workspace_file",
        workspaceId: node.attrs.workspaceId,
        path: node.attrs.path,
        entryKind: node.attrs.entryKind,
      });
      if (!parsed.success) {
        return false;
      }
      parts.push(parsed.data);
      continue;
    }
    if (node.type.name === WORKSPACE_SKILL_MENTION_NODE_NAME) {
      const parsed = workspaceSkillMentionSchema.safeParse({
        type: "workspace_skill",
        workspaceId: node.attrs.workspaceId,
        name: node.attrs.name,
        path: node.attrs.path,
        scope: node.attrs.scope,
      });
      if (!parsed.success) {
        return false;
      }
      parts.push(parsed.data);
      continue;
    }
    if (node.type.name === CHAT_THREAD_MENTION_NODE_NAME) {
      const part = chatThreadPart(node);
      if (!part) {
        return false;
      }
      parts.push(part);
      continue;
    }
    if (node.type.name === INLINE_TEMPLATE_NODE_NAME) {
      const part = inlineTemplatePart(node);
      if (!part) {
        return false;
      }
      parts.push(part);
      continue;
    }
    return false;
  }
  return true;
}

function appendFileParts(
  parts: UserMessagePart[],
  attachments: readonly MessageDocumentAttachment[],
): void {
  for (const attachment of attachments) {
    parts.push({
      type: "file",
      fileId: attachment.id,
      filenameSnapshot: attachment.filename,
      contentType: attachment.contentType,
      ...(attachment.annotatedFileId
        ? { annotatedFileId: attachment.annotatedFileId }
        : {}),
      ...(attachment.annotations
        ? { annotations: attachment.annotations }
        : {}),
    });
  }
}

function appendVoicePart(
  parts: UserMessagePart[],
  voiceClipIds: readonly string[],
): void {
  if (voiceClipIds.length === 0) {
    return;
  }
  parts.push({
    type: "voice",
    clips: voiceClipIds.map((fileId) => {
      return { fileId };
    }),
  });
}

/** Collects every voice clip ID in recording order across all voice parts. */
export function userMessageVoiceClipIds(
  document: UserMessageDocument,
): string[] {
  return document.parts.flatMap((part) => {
    return part.type === "voice"
      ? part.clips.map((clip) => {
          return clip.fileId;
        })
      : [];
  });
}

/** Serialize an unmounted draft using its owned document, voice clips, and current files. */
export function restoredMessageToDraftDocument(
  document: UserMessageDocument,
  attachments: readonly MessageDocumentAttachment[],
  voiceClipIds?: readonly string[],
): UserMessageInputDocument | null {
  const parts: UserMessagePart[] = [];
  appendVoicePart(parts, voiceClipIds ?? userMessageVoiceClipIds(document));
  let filesAppended = false;
  for (const part of document.parts) {
    if (part.type === "voice") {
      continue;
    }
    if (part.type === "file") {
      if (!filesAppended) {
        appendFileParts(parts, attachments);
        filesAppended = true;
      }
      continue;
    }
    parts.push(part);
  }
  if (!filesAppended) {
    appendFileParts(parts, attachments);
  }
  return completedEditorDraft(parts)?.userMessage ?? null;
}

export function feedbackSourceToNodeAttributes(
  source: FeedbackSource | undefined,
) {
  return {
    sourceType: source?.type ?? null,
    sourceId: source?.type === "mail" ? source.id : null,
    sourceStatus: source?.type === "mail" ? source.status : null,
    sourceSentId: source?.type === "mail" ? (source.sentId ?? null) : null,
    sourceFileId: source?.type === "artifact" ? source.fileId : null,
    sourceFilenameSnapshot:
      source?.type === "artifact" ? source.filenameSnapshot : null,
    sourceArtifactId:
      source?.type === "artifact" ? (source.artifactId ?? null) : null,
  };
}

function artifactFeedbackSourceFromNode(
  node: ProseMirrorNode,
): FeedbackSource | null {
  const fileId: unknown = node.attrs.sourceFileId;
  const filenameSnapshot: unknown = node.attrs.sourceFilenameSnapshot;
  const artifactId: unknown = node.attrs.sourceArtifactId;
  if (
    typeof fileId !== "string" ||
    fileId.length === 0 ||
    typeof filenameSnapshot !== "string" ||
    filenameSnapshot.length === 0 ||
    (artifactId !== null &&
      (typeof artifactId !== "string" || artifactId.length === 0)) ||
    node.attrs.sourceId !== null ||
    node.attrs.sourceStatus !== null ||
    node.attrs.sourceSentId !== null
  ) {
    return null;
  }
  return {
    type: "artifact",
    fileId,
    filenameSnapshot,
    ...(typeof artifactId === "string" ? { artifactId } : {}),
  };
}

export function feedbackSourceFromNode(
  node: ProseMirrorNode,
): FeedbackSource | null | undefined {
  const sourceType: unknown = node.attrs.sourceType;
  if (sourceType === "artifact") {
    return artifactFeedbackSourceFromNode(node);
  }
  const sourceId: unknown = node.attrs.sourceId;
  const sourceStatus: unknown = node.attrs.sourceStatus;
  const sourceSentId: unknown = node.attrs.sourceSentId;
  const sourceFileId: unknown = node.attrs.sourceFileId;
  const sourceFilenameSnapshot: unknown = node.attrs.sourceFilenameSnapshot;
  const sourceArtifactId: unknown = node.attrs.sourceArtifactId;
  if (
    sourceFileId !== null ||
    sourceFilenameSnapshot !== null ||
    sourceArtifactId !== null
  ) {
    return null;
  }
  if (
    sourceType === null &&
    sourceId === null &&
    sourceStatus === null &&
    sourceSentId === null
  ) {
    return undefined;
  }
  if (
    sourceType !== "mail" ||
    typeof sourceId !== "string" ||
    (sourceStatus !== "draft" && sourceStatus !== "sent") ||
    (sourceSentId !== null && typeof sourceSentId !== "string")
  ) {
    return null;
  }
  return {
    type: sourceType,
    id: sourceId,
    status: sourceStatus,
    ...(typeof sourceSentId === "string" ? { sentId: sourceSentId } : {}),
  };
}

interface FeedbackLocation {
  readonly eventId: string;
  readonly range: {
    readonly start: number;
    readonly end: number;
  };
}

function feedbackLocation(
  node: ProseMirrorNode,
): FeedbackLocation | null | undefined {
  const eventId: unknown = node.attrs.eventId;
  const rangeStart: unknown = node.attrs.rangeStart;
  const rangeEnd: unknown = node.attrs.rangeEnd;
  if (eventId === null && rangeStart === null && rangeEnd === null) {
    return undefined;
  }
  if (
    typeof eventId !== "string" ||
    eventId.length === 0 ||
    typeof rangeStart !== "number" ||
    !Number.isInteger(rangeStart) ||
    rangeStart < 0 ||
    typeof rangeEnd !== "number" ||
    !Number.isInteger(rangeEnd) ||
    rangeEnd <= rangeStart
  ) {
    return null;
  }
  return { eventId, range: { start: rangeStart, end: rangeEnd } };
}

function feedbackPart(node: ProseMirrorNode): UserMessagePart | null {
  const quote: unknown = node.attrs.quote;
  const source = feedbackSourceFromNode(node);
  const location = feedbackLocation(node);
  if (typeof quote !== "string" || source === null || location === null) {
    return null;
  }
  const note: UserMessagePart[] = [];
  for (let index = 0; index < node.childCount; index++) {
    const paragraph = node.child(index);
    if (paragraph.type.name !== "paragraph") {
      return null;
    }
    if (index > 0) {
      appendTextPart(note, "\n");
    }
    if (!appendParagraphParts(paragraph, note)) {
      return null;
    }
  }
  if (
    !note.every((part): part is FeedbackNotePart => {
      return (
        part.type === "text" ||
        part.type === "chat_thread" ||
        part.type === "artifact" ||
        part.type === "project" ||
        part.type === "workspace_file" ||
        part.type === "workspace_skill" ||
        part.type === "template"
      );
    })
  ) {
    return null;
  }
  return {
    type: "feedback",
    quote,
    note,
    ...location,
    ...(source ? { source } : {}),
  };
}

function selectedTemplateNodeCount(document: ProseMirrorNode): number | null {
  let count = 0;
  for (let index = 0; index < document.childCount; index++) {
    const nodeName = document.child(index).type.name;
    if (nodeName === "paragraph" || nodeName === FEEDBACK_ITEM_NODE_NAME) {
      continue;
    }
    if (nodeName !== TEMPLATE_ATTACHMENT_NODE_NAME) {
      return null;
    }
    count += 1;
  }
  return count <= 1 ? count : null;
}

function appendFeedbackGroup(
  document: ProseMirrorNode,
  startIndex: number,
  parts: UserMessagePart[],
): { readonly nextIndex: number; readonly emitted: boolean } | null {
  const feedbackParts: UserMessagePart[] = [];
  let index = startIndex;
  while (index < document.childCount) {
    const node = document.child(index);
    if (node.type.name !== FEEDBACK_ITEM_NODE_NAME) {
      break;
    }
    const part = feedbackPart(node);
    if (!part || part.type !== "feedback") {
      return null;
    }
    const context = suggestionContextSchema
      .nullable()
      .parse(node.attrs.suggestionContext ?? null);
    if (context) {
      feedbackParts.push(suggestionContextPart(context));
    }
    feedbackParts.push(part);
    index += 1;
  }
  parts.push(...feedbackParts);
  return { nextIndex: index, emitted: feedbackParts.length > 0 };
}

function completedEditorDraft(
  parts: readonly UserMessagePart[],
): EditorDraftDocument | null {
  if (parts.length === 0) {
    return null;
  }
  const parsed = userMessageInputDocumentSchema.safeParse(
    withoutPresentationPreferenceContext({ version: 1, parts }),
  );
  return parsed.success ? { userMessage: parsed.data } : null;
}

function editorDocToDraftDocument(
  document: ProseMirrorNode,
  context: EditorDocumentContext = {},
): EditorDraftDocument | null {
  if (document.type.name !== "doc") {
    return null;
  }

  const parts: UserMessagePart[] = [];
  const attachments = context.attachments ?? [];
  appendVoicePart(parts, context.voiceClipIds ?? []);
  let filesAppended = false;
  const documentTemplateCount = selectedTemplateNodeCount(document);
  if (documentTemplateCount === null) {
    return null;
  }

  let previousPromptSection: "paragraph" | "feedback" | null = null;
  for (let index = 0; index < document.childCount; index++) {
    const node = document.child(index);
    if (node.type.name === TEMPLATE_ATTACHMENT_NODE_NAME) {
      const part = selectedTemplatePart(node, context.selectedTemplate);
      if (!part) {
        return null;
      }
      parts.push(part);
      continue;
    }
    if (!filesAppended) {
      appendFileParts(parts, attachments);
      filesAppended = true;
    }
    if (node.type.name === FEEDBACK_ITEM_NODE_NAME) {
      const feedbackGroup = appendFeedbackGroup(document, index, parts);
      if (feedbackGroup === null) {
        return null;
      }
      index = feedbackGroup.nextIndex - 1;
      if (feedbackGroup.emitted) {
        previousPromptSection = "feedback";
      }
      continue;
    }
    if (previousPromptSection === "paragraph") {
      appendTextPart(parts, "\n");
    }
    if (!appendParagraphParts(node, parts)) {
      return null;
    }
    previousPromptSection = "paragraph";
  }
  if (!filesAppended) {
    appendFileParts(parts, attachments);
  }
  if (documentTemplateCount === 0 && context.selectedTemplate !== undefined) {
    return null;
  }

  return completedEditorDraft(parts);
}

function withTemplateFormat(
  part: Extract<UserMessagePart, { type: "template" }>,
  format: PresentationOutputFormat,
) {
  const template = part.template;
  return template.type === "presentation"
    ? {
        ...part,
        template: {
          ...template,
          selection: { ...template.selection, outputFormat: format },
        },
      }
    : part;
}

function withPresentationFormat(
  parts: UserMessageInputDocument["parts"],
  format: PresentationOutputFormat,
) {
  return parts.map((part) => {
    if (part.type === "template") {
      return withTemplateFormat(part, format);
    }
    if (part.type === "feedback") {
      return {
        ...part,
        note: part.note.map((note) => {
          return note.type === "template"
            ? withTemplateFormat(note, format)
            : note;
        }),
      };
    }
    return part;
  });
}

/**
 * Freezes the immutable ProseMirror document selected for one submission while
 * allowing external attachment ids to be supplied after upload/model filtering
 * settles. The returned value never crosses an API or persistence boundary.
 */
export function createEditorDocumentSnapshot(
  document: ProseMirrorNode,
  additionalInfo?: string,
  defaultVoiceClipIds?: readonly string[],
  presentationFormat?: PresentationOutputFormat | null,
  promptContext?: Extract<UserMessagePart, { type: "additional_info" }>,
): EditorDocumentSnapshot {
  const toDraft = (
    context: EditorDocumentContext = {},
  ): EditorDraftDocument | null => {
    const voiceClipIds = context.voiceClipIds ?? defaultVoiceClipIds;
    const draft = editorDocToDraftDocument(document, {
      ...context,
      ...(voiceClipIds ? { voiceClipIds } : {}),
    });
    if (!draft || (!additionalInfo && !promptContext)) {
      return draft;
    }
    return {
      userMessage: withoutPresentationPreferenceContext({
        ...draft.userMessage,
        parts: [
          ...(promptContext ? [promptContext] : []),
          ...(additionalInfo
            ? [{ type: "additional_info" as const, text: additionalInfo }]
            : []),
          ...(presentationFormat
            ? withPresentationFormat(
                draft.userMessage.parts,
                presentationFormat,
              )
            : draft.userMessage.parts),
        ],
      }),
    };
  };
  return Object.freeze({
    toEditorDocument() {
      return document.toJSON();
    },
    toMessageDocument(context: EditorDocumentContext = {}) {
      return toDraft(context)?.userMessage ?? null;
    },
    toDraft,
  });
}

/**
 * Freezes a prepared business document for a send that has no mounted editor.
 * File parts follow the draft's usable attachments, as an unmounted draft does.
 */
export function createMessageDocumentSnapshot(
  document: UserMessageDocument,
): EditorDocumentSnapshot {
  const normalizedDocument = withoutPresentationPreferenceContext(document);
  const toDraft = (
    context: EditorDocumentContext = {},
  ): EditorDraftDocument | null => {
    const userMessage = restoredMessageToDraftDocument(
      normalizedDocument,
      context.attachments ?? [],
      context.voiceClipIds,
    );
    return userMessage ? { userMessage } : null;
  };
  return Object.freeze({
    toEditorDocument() {
      const editorDocument = draftToEditorDoc(normalizedDocument);
      if (!editorDocument) {
        throw new Error("Invalid prepared message document");
      }
      return editorDocument;
    },
    toMessageDocument(context: EditorDocumentContext = {}) {
      return toDraft(context)?.userMessage ?? null;
    },
    toDraft,
  });
}

/** Creates the business document for sends that do not originate in Tiptap. */
export function textToMessageDocument(
  text: string,
  template?: TextMessageTemplateSnapshot,
  attachments: readonly MessageDocumentAttachment[] = [],
  voiceClipIds: readonly string[] = [],
): UserMessageInputDocument | null {
  const parts: UserMessagePart[] = [];
  appendVoicePart(parts, voiceClipIds);
  if (template) {
    parts.push({
      type: "template",
      titleSnapshot: template.titleSnapshot,
      template: template.template,
    });
  }
  appendFileParts(parts, attachments);
  appendTextPart(parts, text);
  const parsed = userMessageInputDocumentSchema.safeParse({
    version: 1,
    parts,
  });
  return parsed.success ? parsed.data : null;
}

type UserMessageInputPart = UserMessageInputDocument["parts"][number];

function isNonBodyMessagePart(part: UserMessageInputPart): boolean {
  return (
    part.type === "file" ||
    part.type === "voice" ||
    part.type === "additional_info" ||
    part.type === "source" ||
    part.type === "automation" ||
    isChatRunReference(part)
  );
}

function trimBoundaryTextParts<T extends UserMessageInputPart>(
  parts: readonly T[],
  isBodyPart: (part: T) => boolean,
  createTextPart: (text: string) => T,
): T[] {
  const afterLeading: T[] = [];
  let seenLeadingBody = false;
  for (const part of parts) {
    if (!isBodyPart(part)) {
      afterLeading.push(part);
      continue;
    }
    if (!seenLeadingBody && part.type === "text") {
      const trimmed = part.text.trimStart();
      if (trimmed.length === 0) {
        continue;
      }
      seenLeadingBody = true;
      afterLeading.push(trimmed === part.text ? part : createTextPart(trimmed));
      continue;
    }
    seenLeadingBody = true;
    afterLeading.push(part);
  }

  const afterTrailingReversed: T[] = [];
  let seenTrailingBody = false;
  for (let index = afterLeading.length - 1; index >= 0; index--) {
    const part = afterLeading[index];
    if (!part) {
      continue;
    }
    if (!isBodyPart(part)) {
      afterTrailingReversed.push(part);
      continue;
    }
    if (!seenTrailingBody && part.type === "text") {
      const trimmed = part.text.trimEnd();
      if (trimmed.length === 0) {
        continue;
      }
      seenTrailingBody = true;
      afterTrailingReversed.push(
        trimmed === part.text ? part : createTextPart(trimmed),
      );
      continue;
    }
    seenTrailingBody = true;
    afterTrailingReversed.push(part);
  }
  afterTrailingReversed.reverse();
  return afterTrailingReversed;
}

/**
 * Trims leading and trailing whitespace from visible body text parts when a
 * draft is sent, while preserving internal whitespace and saved drafts.
 */
export function trimUserMessageForSend(
  document: UserMessageInputDocument,
): UserMessageInputDocument | null {
  const createInputTextPart = (text: string): UserMessageInputPart => {
    return { type: "text", text };
  };
  const createFeedbackTextPart = (text: string): FeedbackNotePart => {
    return { type: "text", text };
  };
  const trimmedParts = trimBoundaryTextParts(
    document.parts.map((part): UserMessageInputPart => {
      if (part.type !== "feedback") {
        return part;
      }
      return {
        ...part,
        note: trimBoundaryTextParts(
          part.note,
          () => {
            return true;
          },
          createFeedbackTextPart,
        ),
      };
    }),
    (part) => {
      return !isNonBodyMessagePart(part);
    },
    createInputTextPart,
  );
  if (trimmedParts.length === 0) {
    return null;
  }
  return {
    ...document,
    parts: trimmedParts,
  };
}

function templateAttachmentType(template: GenerationTemplateRequest): string {
  return template.type;
}

function templateCategory(template: GenerationTemplateRequest): string {
  const kind = generationTemplateKind(template);
  return kind === "presentation" ? "slides" : kind;
}

function templatePreviewImageUrl(
  template: GenerationTemplateRequest,
): string | null {
  return template.type === "presentation"
    ? (template.selection.previewUrl ?? null)
    : null;
}

function templateNode(part: Extract<UserMessagePart, { type: "template" }>) {
  return {
    type: INLINE_TEMPLATE_NODE_NAME,
    attrs: {
      templateType: templateAttachmentType(part.template),
      template: part.template,
      title: part.titleSnapshot,
      category: templateCategory(part.template),
      previewImageUrl: templatePreviewImageUrl(part.template),
    },
  } satisfies JSONContent;
}

function feedbackNoteToPrompt(note: readonly FeedbackNotePart[]): string {
  return note
    .map((part) => {
      if (part.type === "text") {
        return part.text;
      }
      if (part.type === "chat_thread") {
        return serializeChatThreadMention(part.threadId, part.titleSnapshot);
      }
      if (part.type === "project") {
        return `[${part.nameSnapshot}](/projects/${part.projectId})`;
      }
      if (part.type === "artifact") {
        return part.titleSnapshot;
      }
      if (part.type === "workspace_file") {
        return `@${part.path}`;
      }
      if (part.type === "workspace_skill") {
        return `/${part.name}`;
      }
      return `Select ${part.titleSnapshot} ${part.template.type} template`;
    })
    .join("");
}

function feedbackNoteContent(note: readonly FeedbackNotePart[]): JSONContent[] {
  const content: JSONContent[] = [];
  let paragraphContent: JSONContent[] = [];
  let trailingParagraph = false;
  const flushParagraph = () => {
    content.push(
      paragraphContent.length > 0
        ? { type: "paragraph", content: paragraphContent }
        : { type: "paragraph" },
    );
    paragraphContent = [];
    trailingParagraph = false;
  };

  for (const part of note) {
    if (part.type === "artifact") {
      paragraphContent.push({
        type: ARTIFACT_MENTION_NODE_NAME,
        attrs: { artifactId: part.artifactId, title: part.titleSnapshot },
      });
      trailingParagraph = false;
      continue;
    }
    if (part.type === "project") {
      paragraphContent.push({
        type: PROJECT_MENTION_NODE_NAME,
        attrs: { projectId: part.projectId, name: part.nameSnapshot },
      });
      trailingParagraph = false;
      continue;
    }
    if (part.type === "workspace_file") {
      paragraphContent.push({
        type: WORKSPACE_FILE_MENTION_NODE_NAME,
        attrs: {
          workspaceId: part.workspaceId,
          path: part.path,
          entryKind: part.entryKind,
        },
      });
      trailingParagraph = false;
      continue;
    }
    if (part.type === "workspace_skill") {
      paragraphContent.push({
        type: WORKSPACE_SKILL_MENTION_NODE_NAME,
        attrs: {
          workspaceId: part.workspaceId,
          name: part.name,
          path: part.path,
          scope: part.scope,
        },
      });
      trailingParagraph = false;
      continue;
    }
    if (part.type === "template") {
      paragraphContent.push(templateNode(part));
      trailingParagraph = false;
      continue;
    }
    if (part.type === "chat_thread") {
      paragraphContent.push({
        type: CHAT_THREAD_MENTION_NODE_NAME,
        attrs: {
          threadId: part.threadId,
          title: part.titleSnapshot,
        },
      });
      trailingParagraph = false;
      continue;
    }
    const lines = part.text.split("\n");
    for (const [index, line] of lines.entries()) {
      if (line.length > 0) {
        paragraphContent.push({
          type: "text",
          text: line,
        });
        trailingParagraph = false;
      }
      if (index < lines.length - 1) {
        flushParagraph();
        trailingParagraph = true;
      }
    }
  }

  if (paragraphContent.length > 0 || trailingParagraph) {
    flushParagraph();
  }
  return content.length > 0 ? content : [{ type: "paragraph" }];
}

function formattedFeedbackParts(
  parts: readonly Extract<UserMessagePart, { type: "feedback" }>[],
  chatRunSourceTitle: string | undefined,
): string {
  return formatFeedbackPrompt(
    parts.map((part) => {
      return {
        quote: part.quote,
        note: feedbackNoteToPrompt(part.note),
        ...(part.source ? { source: part.source } : {}),
      };
    }),
    chatRunSourceTitle,
  );
}

function chatRunSourceTitle(
  parts: readonly UserMessagePart[],
): string | undefined {
  return parts.find((part) => {
    return isChatRunReference(part);
  })?.titleSnapshot;
}

interface RestoredEditorState {
  readonly content: JSONContent[];
  paragraphContent: JSONContent[];
  trailingParagraph: boolean;
}

function flushRestoredParagraph(state: RestoredEditorState): void {
  state.content.push(
    state.paragraphContent.length > 0
      ? { type: "paragraph", content: state.paragraphContent }
      : { type: "paragraph" },
  );
  state.paragraphContent = [];
  state.trailingParagraph = false;
}

function flushPendingRestoredParagraph(state: RestoredEditorState): void {
  if (state.paragraphContent.length > 0 || state.trailingParagraph) {
    flushRestoredParagraph(state);
  }
}

function appendRestoredText(state: RestoredEditorState, text: string): void {
  const lines = text.split("\n");
  for (const [index, line] of lines.entries()) {
    if (line.length > 0) {
      state.paragraphContent.push({
        type: "text",
        text: line,
      });
      state.trailingParagraph = false;
    }
    if (index < lines.length - 1) {
      flushRestoredParagraph(state);
      state.trailingParagraph = true;
    }
  }
}

function restoredEditorDoc(userMessage: UserMessageDocument): JSONContent {
  const state: RestoredEditorState = {
    content: [],
    paragraphContent: [],
    trailingParagraph: false,
  };
  let feedbackIndex = 0;
  const parts = userMessage?.parts ?? [];
  const feedbackCount = parts.filter((part) => {
    return part.type === "feedback";
  }).length;

  for (const [partIndex, part] of parts.entries()) {
    if (isChatRunReference(part)) {
      continue;
    }
    if (part.type === "text") {
      appendRestoredText(state, part.text);
      continue;
    }
    if (part.type === "voice") {
      continue;
    }
    if (part.type === "chat_thread") {
      state.paragraphContent.push({
        type: CHAT_THREAD_MENTION_NODE_NAME,
        attrs: {
          threadId: part.threadId,
          title: part.titleSnapshot,
        },
      });
      state.trailingParagraph = false;
      continue;
    }
    if (part.type === "artifact") {
      state.paragraphContent.push({
        type: ARTIFACT_MENTION_NODE_NAME,
        attrs: { artifactId: part.artifactId, title: part.titleSnapshot },
      });
      state.trailingParagraph = false;
      continue;
    }
    if (part.type === "project") {
      state.paragraphContent.push({
        type: PROJECT_MENTION_NODE_NAME,
        attrs: { projectId: part.projectId, name: part.nameSnapshot },
      });
      state.trailingParagraph = false;
      continue;
    }
    if (part.type === "workspace_file") {
      state.paragraphContent.push({
        type: WORKSPACE_FILE_MENTION_NODE_NAME,
        attrs: {
          workspaceId: part.workspaceId,
          path: part.path,
          entryKind: part.entryKind,
        },
      });
      state.trailingParagraph = false;
      continue;
    }
    if (part.type === "workspace_skill") {
      state.paragraphContent.push({
        type: WORKSPACE_SKILL_MENTION_NODE_NAME,
        attrs: {
          workspaceId: part.workspaceId,
          name: part.name,
          path: part.path,
          scope: part.scope,
        },
      });
      state.trailingParagraph = false;
      continue;
    }
    if (part.type === "feedback") {
      flushPendingRestoredParagraph(state);
      state.content.push({
        type: FEEDBACK_ITEM_NODE_NAME,
        attrs: {
          feedbackId: feedbackIndex + 1,
          quote: part.quote,
          suggestionContext: readSuggestionContext(parts[partIndex - 1]),
          showDivider: feedbackIndex > 0,
          fill: feedbackIndex === feedbackCount - 1,
          ...(part.eventId !== undefined && part.range !== undefined
            ? {
                eventId: part.eventId,
                rangeStart: part.range.start,
                rangeEnd: part.range.end,
              }
            : {}),
          ...feedbackSourceToNodeAttributes(part.source),
        },
        content: feedbackNoteContent(part.note),
      });
      feedbackIndex += 1;
      continue;
    }
    if (part.type === "template") {
      state.paragraphContent.push(templateNode(part));
      state.trailingParagraph = false;
    }
  }

  flushPendingRestoredParagraph(state);
  if (state.content.length === 0) {
    state.content.push({ type: "paragraph" });
  }
  return { type: "doc", content: state.content };
}

/**
 * Restores editable draft content from a saved draft or copied message. File
 * parts stay in external attachment state and do not become Tiptap nodes.
 * Newlines are canonically restored as paragraph boundaries.
 * Immutable history keeps its original template parts; an editable document
 * drops retired video and avatar templates while preserving text and
 * attachments. Current clients can copy old messages, so this policy is not
 * rollout-limited.
 */
export function draftToEditorDoc(userMessage: unknown): JSONContent | null {
  const parsedUserMessage = userMessageDocumentSchema.safeParse(userMessage);
  if (!parsedUserMessage.success) {
    return null;
  }
  const normalizedDocument = withoutPresentationPreferenceContext(
    parsedUserMessage.data,
  );
  return restoredEditorDoc({
    ...normalizedDocument,
    parts: normalizedDocument.parts.flatMap((part): UserMessagePart[] => {
      if (part.type === "template") {
        return isRetiredTemplate(part.template) ? [] : [part];
      }
      if (part.type === "feedback") {
        return [
          {
            ...part,
            note: part.note.filter((note) => {
              return (
                note.type !== "template" || !isRetiredTemplate(note.template)
              );
            }),
          },
        ];
      }
      return [part];
    }),
  });
}

function isRetiredTemplate(template: GenerationTemplateRequest): boolean {
  return template.type === "video" || template.type === "intro-video";
}

/** Serializes the business document to the same plain prompt representation. */
export function messageDocumentToPrompt(value: unknown): string | null {
  const parsed = userMessageDocumentSchema.safeParse(value);
  if (!parsed.success) {
    return null;
  }

  const blocks: string[] = [];
  let inlineText = "";
  let feedbackParts: Extract<UserMessagePart, { type: "feedback" }>[] = [];
  const sourceTitle = chatRunSourceTitle(parsed.data.parts);
  const flushInlineText = () => {
    if (inlineText.length > 0) {
      blocks.push(inlineText);
      inlineText = "";
    }
  };
  const flushFeedback = () => {
    if (feedbackParts.length > 0) {
      blocks.push(formattedFeedbackParts(feedbackParts, sourceTitle));
      feedbackParts = [];
    }
  };

  for (const part of parsed.data.parts) {
    if (isChatRunReference(part)) {
      continue;
    }
    if (part.type === "feedback") {
      flushInlineText();
      feedbackParts.push(part);
      continue;
    }
    flushFeedback();
    if (part.type === "text") {
      inlineText += part.text;
    } else if (part.type === "chat_thread") {
      inlineText += serializeChatThreadMention(
        part.threadId,
        part.titleSnapshot,
      );
    } else if (part.type === "artifact") {
      inlineText += part.titleSnapshot;
    } else if (part.type === "project") {
      inlineText += `[${part.nameSnapshot}](/projects/${part.projectId})`;
    } else if (part.type === "workspace_file") {
      inlineText += `@${part.path}`;
    } else if (part.type === "workspace_skill") {
      inlineText += `/${part.name}`;
    } else if (part.type === "template") {
      inlineText += `Select ${part.titleSnapshot} ${part.template.type} template`;
    }
  }
  flushFeedback();
  flushInlineText();
  return blocks.join("\n\n");
}

/** Serializes the business document into a compact human-readable label. */
function nonTextInlinePartDisplay(
  part: Exclude<
    UserMessagePart,
    { type: "text" | "voice" | "feedback" | "file" }
  >,
): string | null {
  if (part.type === "chat_thread") {
    return i18n.t(
      ($) => {
        return $.chat.messageDocument.chatThread;
      },
      { title: part.titleSnapshot },
    );
  }
  if (part.type === "artifact") {
    return part.titleSnapshot;
  }
  if (part.type === "project") {
    return part.nameSnapshot;
  }
  if (part.type === "workspace_file") {
    return `@${part.path}`;
  }
  if (part.type === "workspace_skill") {
    return `/${part.name}`;
  }
  if (part.type === "template") {
    return i18n.t(
      ($) => {
        return $.chat.messageDocument.template;
      },
      { title: part.titleSnapshot },
    );
  }
  return null;
}

export function messageDocumentToDisplayText(value: unknown): string | null {
  const parsed = userMessageDocumentSchema.safeParse(value);
  if (!parsed.success) {
    return null;
  }

  const suggestionContexts = new Map(
    suggestionFeedbacks(parsed.data).map(({ part, context }) => {
      return [part, context];
    }),
  );
  const blocks: string[] = [];
  let inlineText = "";
  let feedbackParts: Extract<UserMessagePart, { type: "feedback" }>[] = [];
  const sourceTitle = chatRunSourceTitle(parsed.data.parts);
  const flushInlineText = () => {
    if (inlineText.length > 0) {
      blocks.push(inlineText);
      inlineText = "";
    }
  };
  const flushFeedback = () => {
    if (feedbackParts.length > 0) {
      blocks.push(formattedFeedbackParts(feedbackParts, sourceTitle));
      feedbackParts = [];
    }
  };

  const hasVoice = parsed.data.parts.some((part) => {
    return part.type === "voice";
  });
  if (hasVoice) {
    blocks.push(
      i18n.t(($) => {
        return $.chat.messageDocument.voice;
      }),
    );
  }

  let droppedVoice = false;
  for (const part of parsed.data.parts) {
    const followsDroppedVoice = droppedVoice;
    droppedVoice = false;
    if (isChatRunReference(part)) {
      continue;
    }
    if (part.type === "voice") {
      droppedVoice = true;
      continue;
    }
    if (part.type === "feedback") {
      flushInlineText();
      const context = suggestionContexts.get(part);
      feedbackParts.push(
        context
          ? {
              ...part,
              quote: `${context.titleSnapshot}\n${context.rationaleSnapshot}`,
            }
          : part,
      );
      continue;
    }
    flushFeedback();
    if (part.type === "text") {
      inlineText +=
        followsDroppedVoice &&
        (inlineText.length === 0 || inlineText.endsWith(" "))
          ? part.text.replace(/^ +/u, "")
          : part.text;
      continue;
    }
    if (part.type === "file") {
      flushInlineText();
      blocks.push(
        i18n.t(
          ($) => {
            return $.chat.messageDocument.file;
          },
          { filename: part.filenameSnapshot },
        ),
      );
      continue;
    }
    const inlineDisplay = nonTextInlinePartDisplay(part);
    if (inlineDisplay !== null) {
      inlineText += inlineDisplay;
    }
  }
  flushFeedback();
  flushInlineText();
  return blocks.join("\n\n");
}

export interface RestoredDraftState {
  readonly content: string;
  readonly userMessage: UserMessageDocument | null;
  readonly attachments: RestorableAttachment[];
}

/** Restorable composer attachments for the file parts a draft document still references. */
export function userMessageDraftAttachments(
  document: UserMessageDocument,
  attachments: readonly PersistedAttachment[],
): RestorableAttachment[] {
  const attachmentById = new Map(
    attachments.map((attachment) => {
      return [attachment.id, attachment] as const;
    }),
  );
  return document.parts.flatMap((part) => {
    if (part.type !== "file") {
      return [];
    }
    const attachment = attachmentById.get(part.fileId);
    return attachment
      ? [
          {
            ...attachment,
            ...(part.annotatedFileId
              ? { annotatedFileId: part.annotatedFileId }
              : {}),
            ...(part.annotations ? { annotations: part.annotations } : {}),
          },
        ]
      : [];
  });
}
