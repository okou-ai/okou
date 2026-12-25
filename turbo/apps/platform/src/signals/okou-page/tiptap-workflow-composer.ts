import {
  createSocialImageChip,
  socialImageFromNode,
  type SocialImageChip,
} from "./composer-social-image.ts";
import { findSocialImage } from "@okouai/core/social-image-templates";
import {
  createDeviceMentionNode,
  isComputerOnly,
  type DeviceChip,
} from "./composer-device-mention-node.ts";
import {
  createArtifactMentionNode,
  artifactMentionText,
} from "./composer-artifact-mention-node.ts";
import {
  createProjectMentionNode,
  projectMentionText,
} from "./composer-project-mention-node.ts";
import {
  createWorkspaceFileMentionNode,
  workspaceFileMentionText,
} from "./composer-workspace-file-mention-node.ts";
import {
  createWorkspaceSkillMentionNode,
  workspaceSkillMentionText,
} from "./composer-workspace-skill-mention-node.ts";
import {
  suggestionContextSchema,
  type SuggestionContext,
} from "@okouai/api-contracts/contracts/suggestion-context";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { Editor, Extension, Node, type JSONContent } from "@tiptap/core";
import { Document } from "@tiptap/extension-document";
import { HardBreak } from "@tiptap/extension-hard-break";
import { Paragraph } from "@tiptap/extension-paragraph";
import { Text } from "@tiptap/extension-text";
import { Dropcursor, Gapcursor, UndoRedo } from "@tiptap/extensions";
import { GapCursor } from "@tiptap/pm/gapcursor";
import {
  Fragment,
  Slice,
  type Node as ProseMirrorNode,
} from "@tiptap/pm/model";
import {
  Plugin,
  PluginKey,
  NodeSelection,
  Selection,
  TextSelection,
  type EditorState,
  type Transaction,
} from "@tiptap/pm/state";
import { Decoration, DecorationSet, type NodeView } from "@tiptap/pm/view";
import {
  createCompositionGate,
  inlineReferenceVariants,
  isEditableTarget,
  type CompositionGate,
} from "@okouai/ui";
import { generationTemplateRequestSchema } from "@okouai/api-contracts/validators/chat-threads";
import type {
  GenerationTemplateRequest,
  UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { VOICE_IO_TRANSCRIBE_MAX_EDITOR_CONTEXT_CHARS } from "@okouai/api-contracts/validators/voice-io-transcribe";
import type { VoiceIoEditorContext } from "@okouai/api-contracts/contracts/voice-io-transcribe";
import { isMobileTextInputDevice } from "../../lib/visual-viewport-keyboard.ts";
import { splitPlainTextUrls } from "../../lib/plain-text-urls.ts";

import { createRecentWorkflowIds } from "./recent-workflows.ts";
import { detach, onRef, Reason, resetSignal } from "../utils.ts";
import type { DraftInputSyncTarget, DraftSignals } from "./chat-draft.ts";
import {
  formatMediaQuotes,
  mediaQuotes,
  mediaQuoteThumbnailUrl,
  type MediaQuote,
} from "../../lib/media-quote.ts";
import {
  createComposerFeedbackModel,
  formatFeedbackPrompt,
  type ComposerFeedbackModel,
  type ComposerFeedbackSignals,
  type FeedbackItem,
  type FeedbackSource,
} from "./chat-feedback.ts";
import {
  findActiveChatThreadSuggestionRange,
  serializeChatThreadMention,
  splitChatThreadMentionSegments,
  type ChatThreadSuggestionRange,
  type ComposerChatThreadSuggestion,
} from "./chat-thread-suggestion-domain.ts";
import {
  createComposerChatThreadSuggestions,
  type ComposerChatThreadSuggestionResult,
} from "./composer-chat-thread-suggestions.ts";
import {
  hasWorkflowTokenCandidate,
  findActiveSlashWorkflowRange,
  workflowTokenPattern,
  type ComposerSlashWorkflow,
  type SlashWorkflowRange,
} from "./workflow-composer-domain.ts";
import {
  ARTIFACT_MENTION_NODE_NAME,
  DEVICE_MENTION_NODE_NAME,
  PROJECT_MENTION_NODE_NAME,
  WORKSPACE_FILE_MENTION_NODE_NAME,
  WORKSPACE_SKILL_MENTION_NODE_NAME,
  CHAT_THREAD_MENTION_NODE_NAME,
  createEditorDocumentSnapshot,
  draftToEditorDoc,
  feedbackSourceFromNode,
  feedbackSourceToNodeAttributes,
  INLINE_TEMPLATE_NODE_NAME,
  TEMPLATE_ATTACHMENT_NODE_NAME,
  userMessageVoiceClipIds,
  type EditorDocumentSnapshot,
} from "./user-message-document-codec.ts";
import {
  composerWorkflows$,
  syncComposerWorkflowHistory$,
} from "./composer-workflows.ts";
import { reloadWorkflowData$ } from "../workflows-page/workflow-reload.ts";
import { i18n } from "../../i18n/index.ts";

type WorkflowNamesSyncCommand = Command<
  Promise<void>,
  [AbortSignal, AbortSignal]
>;

interface ComposerWorkflowNames {
  readonly sync$: WorkflowNamesSyncCommand;
  readonly syncForInput$: Command<void, [AbortSignal, string?]>;
}

interface MountedWorkflowNamesSync {
  readonly command$: WorkflowNamesSyncCommand;
  readonly mountSignal: AbortSignal;
}

const mountedWorkflowNamesSyncs$ = state<ReadonlySet<MountedWorkflowNamesSync>>(
  new Set(),
);

const registerMountedWorkflowNamesSync$ = command(
  ({ get, set }, mountedWorkflowNamesSync: MountedWorkflowNamesSync): void => {
    const current = get(mountedWorkflowNamesSyncs$);
    if (current.has(mountedWorkflowNamesSync)) {
      return;
    }
    const next = new Set(current);
    next.add(mountedWorkflowNamesSync);
    set(mountedWorkflowNamesSyncs$, next);
  },
);

const unregisterMountedWorkflowNamesSync$ = command(
  ({ get, set }, mountedWorkflowNamesSync: MountedWorkflowNamesSync): void => {
    const current = get(mountedWorkflowNamesSyncs$);
    if (!current.has(mountedWorkflowNamesSync)) {
      return;
    }
    const next = new Set(current);
    next.delete(mountedWorkflowNamesSync);
    set(mountedWorkflowNamesSyncs$, next);
  },
);

const mountWorkflowNamesSync$ = command(
  (
    { set },
    command$: WorkflowNamesSyncCommand,
    mountSignal: AbortSignal,
  ): void => {
    const mountedWorkflowNamesSync = { command$, mountSignal };
    set(registerMountedWorkflowNamesSync$, mountedWorkflowNamesSync);
    mountSignal.addEventListener("abort", () => {
      set(unregisterMountedWorkflowNamesSync$, mountedWorkflowNamesSync);
    });
  },
);

export const reloadMountedComposerWorkflows$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    set(reloadWorkflowData$);
    const pendingSyncs: Promise<void>[] = [];
    for (const mountedWorkflowNamesSync of get(mountedWorkflowNamesSyncs$)) {
      if (mountedWorkflowNamesSync.mountSignal.aborted) {
        continue;
      }
      pendingSyncs.push(
        set(
          mountedWorkflowNamesSync.command$,
          mountedWorkflowNamesSync.mountSignal,
          signal,
        ),
      );
    }
    await Promise.all(pendingSyncs);
    signal.throwIfAborted();
  },
);

const EDITOR_CONTENT_CLASS =
  // Let the editor grow to 40% of the viewport, capped at 320px, then scroll
  // before it crowds out the chat message history.
  "w-full max-h-[min(40vh,320px)] overflow-y-auto whitespace-pre-wrap " +
  "break-words px-4 pt-4 pb-0 text-[0.9375rem] leading-6 text-foreground " +
  "caret-foreground outline-none focus:outline-none [&_p]:m-0 " +
  "selection:bg-primary/20";

const WORKFLOW_HIGHLIGHT_CLASS = "text-brand-text";
function feedbackPlaceholder(
  suggestionContext: SuggestionContext | null,
): string {
  if (suggestionContext) {
    return i18n.t(($) => {
      return $.chat.agentSuggestions.customPlaceholder;
    });
  }
  return i18n.t(($) => {
    return $.chat.feedback.placeholder;
  });
}

/** A suggestion quote asks for its own direction in every composer. */
function composerFeedbackPlaceholder(
  custom: (() => string) | undefined,
): (suggestionContext: SuggestionContext | null) => string {
  return (suggestionContext) => {
    return custom && !suggestionContext
      ? custom()
      : feedbackPlaceholder(suggestionContext);
  };
}

interface WorkflowHighlightStorage {
  workflowNames: readonly string[];
}

export interface WorkflowComposerSubmissionSnapshot {
  readonly prompt: string;
  readonly editorDocument: EditorDocumentSnapshot;
}

export interface WorkflowComposerSignals {
  readonly editor: Editor;
  readonly setContainerRef$: Command<
    (() => void) | undefined,
    [HTMLElement | null]
  >;
  readonly focus$: Command<void, []>;
  readonly hasInput$: Computed<boolean>;
  readonly hasTemplateAttachment$: Computed<boolean>;
  readonly socialChips$: Computed<readonly SocialImageChip[]>;
  readonly deviceChips$: Computed<readonly DeviceChip[]>;
  readonly templateRequests$: Computed<readonly GenerationTemplateRequest[]>;
  readonly activeSlashRange$: Computed<SlashWorkflowRange | null>;
  readonly activeChatThreadSuggestionRange$: Computed<ChatThreadSuggestionRange | null>;
  readonly chatThreadSuggestions$: Computed<
    Promise<ComposerChatThreadSuggestionResult>
  >;
  readonly reloadWorkflows$: Command<Promise<void>, [AbortSignal]>;
  readonly selectedSuggestionIndex$: Computed<number>;
  readonly setSelectedSuggestionIndex$: Command<void, [number]>;
  /** Null while the pointer is not previewing, so keyboard selection leads. */
  readonly previewSuggestionIndex$: Computed<number | null>;
  readonly previewSuggestion$: Command<void, [number | null]>;
  readonly slashWorkflowsExpanded$: Computed<boolean>;
  /** The open menu's inner height when its workflows were revealed. */
  readonly slashWorkflowsExpandedHeight$: Computed<number | null>;
  readonly recentWorkflowIds$: Computed<Promise<readonly string[]>>;
  readonly expandSlashWorkflows$: Command<void, []>;
  /** The composer edge the open slash menu hugs: the half its `/` is in. */
  readonly slashMenuSide$: Computed<SlashMenuSide>;
  /** A ref for the slash menu: measures which half its `/` was typed in. */
  readonly measureSlashMenuSide$: Command<
    (() => void) | undefined,
    [HTMLElement | null]
  >;
  readonly closeSuggestionMenu$: Command<void, [restoreEditorFocus?: boolean]>;
  readonly setSlashHintMenuRef$: Command<
    (() => void) | undefined,
    [HTMLElement | null]
  >;
  readonly setComputerMentionHintMenuRef$: WorkflowComposerSignals["setSlashHintMenuRef$"];
  readonly setArtifactMentionHintMenuRef$: WorkflowComposerSignals["setSlashHintMenuRef$"];
  /** Drops the typed `/token` for a row that does not insert one itself. */
  readonly clearSlashRange$: Command<void, []>;
  readonly insertSlashText$: Command<void, [string]>;
  readonly insertWorkflow$: Command<void, [ComposerSlashWorkflow]>;
  readonly insertChatThread$: Command<void, [ComposerChatThreadSuggestion]>;
  readonly insertPromptMarkdown$: Command<void, [string]>;
  readonly insertUserMessage$: Command<void, [UserMessageDocument]>;
  readonly insertTemplate$: Command<
    void,
    [GenerationTemplateRequest, ComposerTemplateAttachment]
  >;
  readonly insertText$: Command<void, [string]>;
  readonly readVoiceContext$: Command<VoiceIoEditorContext, []>;
  readonly selectOrAppendText$: Command<void, [string, PromptTextOptions?]>;
  /** Rewrites the prompt this composer inserted last instead of stacking. */
  readonly replacePromptText$: Command<void, [string]>;
  /** Restores the draft before injection only while it remains unchanged. */
  readonly clearUnchangedPrompt$: Command<boolean, []>;
  readonly readInputForSubmission$: Command<
    Promise<WorkflowComposerSubmissionSnapshot>,
    [AbortSignal]
  >;
  readonly feedback: ComposerFeedbackSignals;
}

export type ComposerTemplateAttachmentType =
  | "custom"
  | "document"
  | "presentation"
  | "illustration"
  | "workflow"
  | "website";

export interface ComposerTemplateAttachment {
  readonly type: ComposerTemplateAttachmentType;
  readonly title: string;
  readonly category: string;
  readonly previewImageUrl?: string;
}

function createComposerWorkflowNames(
  editor: Editor,
  input$: Computed<string>,
): ComposerWorkflowNames {
  const sync$ = createSyncWorkflowNamesCommand(editor);
  // The editor publishes the new document before the draft changes. A pasted
  // or restored token needs highlighting even if the caret is elsewhere.
  const syncForInput$ = command(
    (
      { get, set },
      mountSignal: AbortSignal,
      input: string = workflowComposerDocToString(editor),
    ): void => {
      if (
        hasWorkflowTokenCandidate(input) &&
        !hasWorkflowTokenCandidate(get(input$))
      ) {
        detach(
          set(sync$, mountSignal, mountSignal),
          Reason.Daemon,
          "composer workflow names",
        );
      }
    },
  );
  return { sync$, syncForInput$ };
}

function connectComposerFeedback(
  feedback: ComposerFeedbackModel,
  editor: Editor,
  runtime: WorkflowComposerRuntime,
): void {
  feedback.connectEditor({
    insertItem(item, thumbnail) {
      insertFeedbackItem(editor, item, runtime, thumbnail);
    },
    removeItem(id) {
      removeFeedbackItem(editor, id);
    },
  });
}

function createReadInputForSubmissionCommand(
  editor: Editor,
  compositionGate: CompositionGate,
) {
  return command((_context, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (
      compositionGate.isComposing() &&
      !editor.isDestroyed &&
      editor.isFocused
    ) {
      // Mobile WebKit taps on Send do not focus the button or blur the
      // contenteditable surface, so explicitly blur to commit active IME text.
      editor.view.dom.blur();
    }
    return compositionGate.runWhenSettled(() => {
      return {
        prompt: workflowComposerDocToString(editor),
        editorDocument: createEditorDocumentSnapshot(editor.state.doc),
      };
    }, signal);
  });
}

const FEEDBACK_ITEM_NODE_NAME = "feedbackItem";
const COMPOSER_INLINE_REFERENCE_CLASS = inlineReferenceVariants({
  interactive: true,
  selectable: true,
  className:
    "max-w-full select-none whitespace-nowrap motion-safe:data-[landed]:animate-reference-landed",
});

/** A selected template is a reference, not a second template browser. */
const INLINE_TEMPLATE_CHIP_CLASS = inlineReferenceVariants({
  selectable: true,
  padding: "none",
  className:
    "max-w-full select-none overflow-hidden whitespace-nowrap transition-colors",
});

const INLINE_TEMPLATE_NAME_ZONE_CLASS =
  "flex h-full min-w-0 items-center gap-1.5 px-2 text-foreground";

interface ChatThreadMentionAttributes {
  readonly threadId: string;
  readonly title: string;
}

function chatThreadMentionAttributes(
  node: ProseMirrorNode,
): ChatThreadMentionAttributes {
  const threadId: unknown = node.attrs.threadId;
  const title: unknown = node.attrs.title;
  if (typeof threadId !== "string" || typeof title !== "string") {
    throw new Error("Chat thread mention node attributes are invalid");
  }
  return { threadId, title };
}

function chatThreadMentionText(node: ProseMirrorNode): string {
  const { threadId, title } = chatThreadMentionAttributes(node);
  return serializeChatThreadMention(threadId, title);
}

interface InlineReferenceNodeViewContent {
  readonly title: string;
  /** Marks the chip's DOM with the same data attribute its renderHTML writes. */
  readonly mark: (dom: HTMLElement) => void;
}

const CHAT_THREAD_ICON_PATHS = [
  "M3 20l1.3 -3.9c-2.324 -3.437 -1.426 -7.872 2.1 -10.374c3.526 -2.501 8.59 -2.296 11.845 .48c3.255 2.777 3.695 7.266 1.029 10.501c-2.666 3.235 -7.615 4.215 -11.574 2.293l-4.7 1",
] as const;
// lucide `package` and `folder`, the icons the @ menu rows use for the same entities.
const ARTIFACT_ICON_PATHS = [
  "M11 21.73a2 2 0 0 0 2 0l7-4A2 2 0 0 0 21 16V8a2 2 0 0 0-1-1.73l-7-4a2 2 0 0 0-2 0l-7 4A2 2 0 0 0 3 8v8a2 2 0 0 0 1 1.73z",
  "M12 22V12",
  "M3.29 7 12 12 20.71 7",
  "m7.5 4.27 9 5.15",
] as const;
const PROJECT_ICON_PATHS = [
  "M20 20a2 2 0 0 0 2-2V8a2 2 0 0 0-2-2h-7.9a2 2 0 0 1-1.69-.9L9.6 3.9A2 2 0 0 0 7.93 3H4a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2Z",
] as const;

/**
 * Chat, artifact and project references share one chip: a type icon, one
 * truncated line, and a visible node selection.
 */
function createInlineReferenceNodeView(
  node: ProseMirrorNode,
  iconPaths: readonly string[],
  content: (node: ProseMirrorNode) => InlineReferenceNodeViewContent,
): NodeView {
  const dom = document.createElement("span");
  dom.className = COMPOSER_INLINE_REFERENCE_CLASS;
  dom.contentEditable = "false";
  dom.style.outline = "none";
  dom.style.userSelect = "none";
  const icon = createComposerIcon(13, 1.7, iconPaths);
  icon.setAttribute("class", "shrink-0 text-selected-foreground");
  const title = document.createElement("span");
  title.className = "min-w-0 select-none truncate";
  dom.append(icon, title);
  // Fork marks the reference it just placed; the highlight plays once.
  dom.addEventListener("animationend", () => {
    delete dom.dataset.landed;
  });

  let currentNode = node;
  function render(nextNode: ProseMirrorNode): void {
    const next = content(nextNode);
    next.mark(dom);
    title.textContent = next.title;
  }
  render(node);

  return {
    dom,
    update(nextNode) {
      if (nextNode.type !== currentNode.type) {
        return false;
      }
      currentNode = nextNode;
      render(nextNode);
      return true;
    },
    selectNode() {
      dom.dataset.selected = "";
    },
    deselectNode() {
      delete dom.dataset.selected;
    },
    ignoreMutation() {
      return true;
    },
  };
}

function createChatThreadMentionNodeView(node: ProseMirrorNode): NodeView {
  return createInlineReferenceNodeView(node, CHAT_THREAD_ICON_PATHS, (next) => {
    const attributes = chatThreadMentionAttributes(next);
    return {
      title: attributes.title,
      mark: (dom) => {
        dom.dataset.chatThreadMention = attributes.threadId;
      },
    };
  });
}

function createComposerArtifactMentionNode() {
  return createArtifactMentionNode().extend({
    addNodeView() {
      return ({ node }) => {
        return createInlineReferenceNodeView(
          node,
          ARTIFACT_ICON_PATHS,
          (next) => {
            const title = artifactMentionText(next);
            return {
              title,
              mark: (dom) => {
                dom.dataset.artifactMention = String(next.attrs.artifactId);
                dom.dataset.artifactTitle = title;
              },
            };
          },
        );
      };
    },
  });
}

function createComposerProjectMentionNode() {
  return createProjectMentionNode().extend({
    addNodeView() {
      return ({ node }) => {
        return createInlineReferenceNodeView(
          node,
          PROJECT_ICON_PATHS,
          (next) => {
            const name = String(next.attrs.name);
            return {
              title: name,
              mark: (dom) => {
                dom.dataset.projectMention = String(next.attrs.projectId);
                dom.dataset.projectName = name;
              },
            };
          },
        );
      };
    },
  });
}

const ChatThreadMentionNode = Node.create({
  name: CHAT_THREAD_MENTION_NODE_NAME,
  group: "inline",
  inline: true,
  atom: true,
  addAttributes() {
    return {
      threadId: { default: "" },
      title: { default: "" },
    };
  },
  parseHTML() {
    return [
      {
        tag: "span[data-chat-thread-mention]",
        getAttrs: (element) => {
          return {
            threadId: element.dataset.chatThreadMention ?? "",
            title: element.textContent ?? "",
          };
        },
      },
    ];
  },
  renderHTML({ node }) {
    const { threadId, title } = chatThreadMentionAttributes(node);
    return [
      "span",
      {
        "data-chat-thread-mention": threadId,
        class: COMPOSER_INLINE_REFERENCE_CLASS,
      },
      title,
    ];
  },
  renderText({ node }) {
    return chatThreadMentionText(node);
  },
  addNodeView() {
    return ({ node }) => {
      return createChatThreadMentionNodeView(node);
    };
  },
});

interface FeedbackItemNodeAttributes {
  readonly feedbackId: number;
  readonly quote: string;
  readonly showDivider: boolean;
  readonly fill: boolean;
  readonly eventId: string | null;
  readonly rangeStart: number | null;
  readonly rangeEnd: number | null;
  readonly source?: FeedbackSource;
  readonly suggestionContext: SuggestionContext | null;
}

interface FeedbackItemLocationAttributes {
  readonly eventId: string | null;
  readonly rangeStart: number | null;
  readonly rangeEnd: number | null;
}

function feedbackItemLocationAttributes(
  node: ProseMirrorNode,
): FeedbackItemLocationAttributes {
  const eventId: unknown = node.attrs.eventId;
  const rangeStart: unknown = node.attrs.rangeStart;
  const rangeEnd: unknown = node.attrs.rangeEnd;
  if (eventId === null && rangeStart === null && rangeEnd === null) {
    return { eventId, rangeStart, rangeEnd };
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
    throw new Error("Feedback item node attributes are invalid");
  }
  return { eventId, rangeStart, rangeEnd };
}

function feedbackItemNodeAttributes(
  node: ProseMirrorNode,
): FeedbackItemNodeAttributes {
  const feedbackId: unknown = node.attrs.feedbackId;
  const quote: unknown = node.attrs.quote;
  const showDivider: unknown = node.attrs.showDivider;
  const fill: unknown = node.attrs.fill;
  const location = feedbackItemLocationAttributes(node);
  const source = feedbackSourceFromNode(node);
  if (
    typeof feedbackId !== "number" ||
    typeof quote !== "string" ||
    typeof showDivider !== "boolean" ||
    typeof fill !== "boolean" ||
    source === null
  ) {
    throw new Error("Feedback item node attributes are invalid");
  }
  return {
    feedbackId,
    quote,
    showDivider,
    fill,
    ...location,
    ...(source ? { source } : {}),
    suggestionContext: suggestionContextSchema
      .nullable()
      .parse(node.attrs.suggestionContext ?? null),
  };
}

const SVG_NAMESPACE = "http://www.w3.org/2000/svg";

function createComposerIcon(
  size: number,
  strokeWidth: number,
  paths: readonly string[],
): SVGSVGElement {
  const icon = document.createElementNS(SVG_NAMESPACE, "svg");
  icon.setAttribute("width", String(size));
  icon.setAttribute("height", String(size));
  icon.setAttribute("viewBox", "0 0 24 24");
  icon.setAttribute("fill", "none");
  icon.setAttribute("stroke", "currentColor");
  icon.setAttribute("stroke-width", String(strokeWidth));
  icon.setAttribute("stroke-linecap", "round");
  icon.setAttribute("stroke-linejoin", "round");
  icon.setAttribute("aria-hidden", "true");
  for (const pathData of paths) {
    const path = document.createElementNS(SVG_NAMESPACE, "path");
    path.setAttribute("d", pathData);
    icon.append(path);
  }
  return icon;
}

function createMediaQuoteIcon(kind: MediaQuote["kind"]): SVGSVGElement {
  if (kind === "site") {
    const icon = createComposerIcon(12, 1.6, [
      "M12 2a10 10 0 1 0 0 20a10 10 0 1 0 0 -20",
      "M2 12h20",
      "M12 2a15.3 15.3 0 0 1 4 10a15.3 15.3 0 0 1 -4 10a15.3 15.3 0 0 1 -4 -10a15.3 15.3 0 0 1 4 -10",
    ]);
    icon.setAttribute("class", "text-muted-foreground");
    return icon;
  }
  const icon = createComposerIcon(12, 1.6, [
    "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-14a2 2 0 0 1 2 -2",
    "M9 9h.01",
    "M21 15l-5 -5l-11 11",
  ]);
  icon.setAttribute("class", "text-muted-foreground");
  return icon;
}

function buildMediaQuoteChrome(
  items: readonly MediaQuote[],
  thumbnails: ReadonlyMap<string, string>,
  onRemove: (url: string) => void,
): HTMLElement {
  const quoteDom = document.createElement("div");
  quoteDom.className = "flex flex-wrap items-center gap-1.5";
  quoteDom.contentEditable = "false";
  const removeLabel = i18n.t(($) => {
    return $.chat.feedback.remove;
  });
  for (const item of items) {
    const quoteChip = document.createElement("div");
    quoteChip.className =
      "inline-flex h-8 max-w-full items-center gap-2 rounded-lg border " +
      "border-border/80 bg-background/90 pl-1.5 pr-1 text-foreground " +
      "shadow-[0_1px_2px_rgba(15,23,42,0.05)]";
    const previewContainer = document.createElement("span");
    previewContainer.className =
      "flex h-5 w-5 shrink-0 items-center justify-center overflow-hidden rounded-md bg-muted";
    const thumb = mediaQuoteThumbnailUrl(item, thumbnails.get(item.url));
    if (thumb) {
      const image = document.createElement("img");
      image.src = thumb;
      image.alt = "";
      image.className = "h-full w-full object-cover";
      image.addEventListener("error", () => {
        previewContainer.replaceChildren(createMediaQuoteIcon(item.kind));
      });
      previewContainer.append(image);
    } else {
      previewContainer.append(createMediaQuoteIcon(item.kind));
    }
    const quoteText = document.createElement("span");
    quoteText.className = "min-w-0 max-w-[200px] truncate text-xs font-medium";
    quoteText.textContent = item.label;
    const removeButton = document.createElement("button");
    removeButton.type = "button";
    removeButton.className =
      "flex h-6 w-6 shrink-0 items-center justify-center rounded-md " +
      "text-muted-foreground/70 transition-colors hover:bg-muted " +
      "hover:text-foreground focus-visible:outline-none focus-visible:ring-2 " +
      "focus-visible:ring-ring";
    removeButton.append(
      createComposerIcon(14, 1.8, ["M18 6l-12 12", "M6 6l12 12"]),
    );
    removeButton.setAttribute("aria-label", `${removeLabel} ${item.label}`);
    removeButton.addEventListener("click", () => {
      onRemove(item.url);
    });
    quoteChip.append(previewContainer, quoteText, removeButton);
    quoteDom.append(quoteChip);
  }
  return quoteDom;
}

function buildFeedbackItemChrome(
  quote: string,
  onRemove?: () => void,
): HTMLElement {
  const quoteDom = document.createElement("div");
  quoteDom.className = "flex";
  quoteDom.contentEditable = "false";
  const quoteChip = document.createElement("div");
  quoteChip.className =
    "inline-flex h-8 max-w-full items-center gap-2 rounded-lg border " +
    "border-border/80 bg-background/90 pl-1.5 text-foreground " +
    "shadow-[0_1px_2px_rgba(15,23,42,0.05)] " +
    (onRemove ? "pr-1" : "pr-2");
  const quoteIconContainer = document.createElement("span");
  quoteIconContainer.className =
    "flex h-5 w-5 shrink-0 items-center justify-center rounded-md bg-muted";
  const quoteIcon = createComposerIcon(12, 1.5, [
    "M10 11h-4a1 1 0 0 1 -1 -1v-3a1 1 0 0 1 1 -1h3a1 1 0 0 1 1 1v6c0 2.667 -1.333 4.333 -4 5",
    "M19 11h-4a1 1 0 0 1 -1 -1v-3a1 1 0 0 1 1 -1h3a1 1 0 0 1 1 1v6c0 2.667 -1.333 4.333 -4 5",
  ]);
  quoteIcon.setAttribute("class", "-scale-x-100 text-muted-foreground");
  quoteIconContainer.append(quoteIcon);
  const quoteText = document.createElement("span");
  quoteText.className = "min-w-0 truncate text-xs font-medium";
  quoteText.textContent = quote;
  quoteChip.append(quoteIconContainer, quoteText);
  if (onRemove) {
    const removeButton = document.createElement("button");
    removeButton.type = "button";
    removeButton.className =
      "flex h-6 w-6 shrink-0 items-center justify-center rounded-md " +
      "text-muted-foreground/70 transition-colors hover:bg-muted " +
      "hover:text-foreground focus-visible:outline-none focus-visible:ring-2 " +
      "focus-visible:ring-ring";
    removeButton.append(
      createComposerIcon(14, 1.8, ["M18 6l-12 12", "M6 6l12 12"]),
    );
    removeButton.setAttribute(
      "aria-label",
      i18n.t(($) => {
        return $.chat.feedback.remove;
      }),
    );
    removeButton.addEventListener("click", onRemove);
    quoteChip.append(removeButton);
  }
  quoteDom.append(quoteChip);
  return quoteDom;
}

/**
 * The quote block's node view dom is the content element, so every
 * mutation anywhere in the block is visible to ProseMirror and its default
 * dirty-node redraw self-heals any damage the browser causes (#27787). The
 * quote chip and the placeholder are not part of this view at all — they are
 * a widget decoration, which ProseMirror renders non-editable, preserves
 * across redraws, and skips when re-parsing the DOM.
 */
function createFeedbackItemNodeView(
  node: ProseMirrorNode,
  runtime: WorkflowComposerRuntime,
): NodeView {
  const dom = document.createElement("div");
  dom.dataset.feedbackItem = "";
  dom.dataset.feedbackNote = "";
  dom.setAttribute("role", "textbox");
  dom.setAttribute("aria-multiline", "true");

  let currentNode = node;
  function localize(): void {
    dom.setAttribute(
      "aria-label",
      runtime.feedbackPlaceholder(
        feedbackItemNodeAttributes(currentNode).suggestionContext,
      ),
    );
  }
  function render(nextNode: ProseMirrorNode): void {
    const { showDivider, fill } = feedbackItemNodeAttributes(nextNode);
    // The chrome widget occupies the first 38px (chip row plus gap), so the
    // note area of a filled item keeps its 96px: 38 + 96 = 134.
    const className =
      "flex flex-col gap-1.5 pb-1.5 text-[0.9375rem] leading-snug " +
      "text-foreground outline-none [&_p]:m-0 [&_p]:px-1 " +
      "[&_p:nth-of-type(1)]:pt-1 [&_p:last-of-type]:pb-1" +
      `${fill ? " min-h-[134px]" : ""}${
        showDivider ? " border-t border-dashed border-border/60 pt-1.5" : ""
      }`;
    if (dom.className !== className) {
      dom.className = className;
    }
  }
  runtime.localizedUi.add(localize);
  localize();
  render(currentNode);

  return {
    dom,
    contentDOM: dom,
    update(nextNode) {
      if (nextNode.type !== currentNode.type) {
        return false;
      }
      currentNode = nextNode;
      render(nextNode);
      localize();
      return true;
    },
    destroy() {
      runtime.localizedUi.delete(localize);
    },
  };
}

// Rendered through ::before so an empty note never gains or loses real DOM
// nodes: the placeholder text lives in an attribute and appears via CSS.
const FEEDBACK_PLACEHOLDER_PARAGRAPH_CLASS =
  "before:pointer-events-none before:float-left before:h-0 " +
  "before:text-muted-foreground/80 " +
  "before:content-[attr(data-placeholder)]";

function buildFeedbackChromeDecorations(
  doc: ProseMirrorNode,
  runtime: WorkflowComposerRuntime,
): DecorationSet {
  const decorations: Decoration[] = [];
  let position = 0;
  for (let index = 0; index < doc.childCount; index++) {
    const child = doc.child(index);
    const childPosition = position;
    position += child.nodeSize;
    if (child.type.name !== FEEDBACK_ITEM_NODE_NAME) {
      continue;
    }
    const { feedbackId, quote, eventId, source, suggestionContext } =
      feedbackItemNodeAttributes(child);
    const media = mediaQuotes({ quote, eventId, source, suggestionContext });
    decorations.push(
      Decoration.widget(
        childPosition + 1,
        () => {
          if (media) {
            return buildMediaQuoteChrome(
              media,
              runtime.mediaThumbnails,
              (url) => {
                runtime.removeMediaQuote(feedbackId, url);
              },
            );
          }
          return buildFeedbackItemChrome(
            suggestionContext?.titleSnapshot ??
              (source?.type === "artifact"
                ? `${i18n.t(
                    ($) => {
                      return $.chat.feedback.sourcePartHeading;
                    },
                    { description: source.filenameSnapshot },
                  )}: ${quote}`
                : quote),
            suggestionContext
              ? undefined
              : () => {
                  runtime.removeFeedback(feedbackId);
                },
          );
        },
        {
          // The key must stay stable while the user types: recreating the
          // widget replaces a contenteditable=false element right next to the
          // caret, and WebKit loses the caret when that happens at an IME
          // composition boundary (typing or backspacing the first character).
          key: `feedback-chrome-${feedbackId}-${media ? quote : ""}-${JSON.stringify(source ?? null)}-${suggestionContext?.contextVersion ?? ""}-${i18n.language}`,
          side: -2,
          ignoreSelection: true,
          stopEvent: () => {
            return true;
          },
        },
      ),
    );
    if (nodeText(child).length === 0) {
      decorations.push(
        Decoration.node(
          childPosition + 1,
          childPosition + 1 + child.child(0).nodeSize,
          {
            class: FEEDBACK_PLACEHOLDER_PARAGRAPH_CLASS,
            "data-placeholder": runtime.feedbackPlaceholder(suggestionContext),
          },
        ),
      );
    }
  }
  return DecorationSet.create(doc, decorations);
}

function createFeedbackChromePlugin(runtime: WorkflowComposerRuntime): Plugin {
  return new Plugin({
    key: new PluginKey("feedbackItemChrome"),
    props: {
      decorations(state) {
        return buildFeedbackChromeDecorations(state.doc, runtime);
      },
    },
  });
}

function createFeedbackTextSelectionPlugin(): Plugin {
  return new Plugin({
    key: new PluginKey("feedbackTextSelection"),
    appendTransaction(_transactions, previous, current) {
      const { selection } = current;
      if (!(selection instanceof GapCursor)) {
        return null;
      }

      const { $head } = selection;
      if ($head.depth !== 0) {
        return null;
      }
      const before = $head.nodeBefore?.type.name;
      const after = $head.nodeAfter?.type.name;
      if (
        before !== FEEDBACK_ITEM_NODE_NAME &&
        after !== FEEDBACK_ITEM_NODE_NAME
      ) {
        return null;
      }

      // Legacy block templates still need their surrounding insertion points.
      if (
        before === TEMPLATE_ATTACHMENT_NODE_NAME ||
        after === TEMPLATE_ATTACHMENT_NODE_NAME
      ) {
        return null;
      }

      // Keep keyboard and pointer navigation on editable feedback text. At
      // either document edge, stay in the nearest existing paragraph.
      const direction = selection.head < previous.selection.head ? -1 : 1;
      const next =
        Selection.findFrom($head, direction, true) ??
        Selection.findFrom($head, -direction, true);
      return next instanceof TextSelection
        ? current.tr.setSelection(next).setMeta("addToHistory", false)
        : null;
    },
  });
}

function templateAttachmentNodeAttributes(
  node: ProseMirrorNode,
): ComposerTemplateAttachment {
  const type: unknown = node.attrs.templateType;
  const title: unknown = node.attrs.title;
  const category: unknown = node.attrs.category;
  const previewImageUrl: unknown = node.attrs.previewImageUrl;
  if (
    (type !== "presentation" &&
      type !== "custom" &&
      type !== "document" &&
      type !== "illustration" &&
      type !== "workflow" &&
      type !== "website") ||
    typeof title !== "string" ||
    typeof category !== "string" ||
    (previewImageUrl !== null && typeof previewImageUrl !== "string")
  ) {
    throw new Error("Template attachment node attributes are invalid");
  }
  return {
    type,
    title,
    category,
    ...(previewImageUrl === null ? {} : { previewImageUrl }),
  };
}

function templateAttachmentRemoveLabel(
  attachment: ComposerTemplateAttachment,
): string {
  if (attachment.type === "workflow") {
    return i18n.t(
      ($) => {
        return $.chat.templates.removeWorkflow;
      },
      {
        title: attachment.title,
      },
    );
  }
  if (attachment.type === "website") {
    return i18n.t(
      ($) => {
        return $.chat.templates.removeWebsite;
      },
      {
        title: attachment.title,
      },
    );
  }
  return i18n.t(
    ($) => {
      return $.chat.templates.removeTemplate;
    },
    {
      title: attachment.title,
    },
  );
}

function templateAttachmentTypeLabel(
  type: ComposerTemplateAttachmentType,
): string {
  if (type === "document") {
    return i18n.t(($) => {
      return $.documentTemplates.title;
    });
  }
  if (type === "presentation") {
    return i18n.t(($) => {
      return $.chat.templates.categories.presentation;
    });
  }
  if (type === "illustration") {
    return i18n.t(($) => {
      return $.chat.templates.categories.illustration;
    });
  }
  if (type === "website") {
    return i18n.t(($) => {
      return $.chat.templates.categories.website;
    });
  }
  if (type === "custom") {
    // One chip type for the whole catalog, the same word the picker tab uses.
    // What a custom template produces lives on its row, and the chip is built
    // from the selection alone.
    return i18n.t(($) => {
      return $.templates.custom;
    });
  }
  return i18n.t(($) => {
    return $.chat.templates.categories.workflow;
  });
}

function createTemplateAttachmentNodeView(
  node: ProseMirrorNode,
  removeTemplate: () => void,
  localizedUi: Set<() => void>,
): NodeView {
  const dom = document.createElement("div");
  dom.dataset.composerTemplateAttachment = "";
  dom.className = "flex pb-1.5";
  dom.contentEditable = "false";

  const chip = document.createElement("div");
  chip.className =
    "inline-flex h-8 max-w-full items-center gap-1 rounded-lg border " +
    "border-border/80 bg-background/90 pl-1 pr-1 text-foreground " +
    "shadow-[0_1px_2px_rgba(15,23,42,0.05)]";
  const name = document.createElement("span");
  name.className = "flex min-w-0 items-center gap-2 px-1 py-1";
  const iconContainer = document.createElement("span");
  iconContainer.className =
    "flex h-5 w-5 shrink-0 items-center justify-center overflow-hidden " +
    "rounded-md bg-muted";
  const typeText = document.createElement("span");
  typeText.className = "shrink-0 text-[11px] font-medium text-muted-foreground";
  const divider = document.createElement("span");
  divider.className = "h-3.5 w-px shrink-0 bg-divider/70";
  const titleText = document.createElement("span");
  titleText.className = "min-w-0 truncate text-xs font-medium";
  name.append(iconContainer, typeText, divider, titleText);

  const removeButton = document.createElement("button");
  removeButton.type = "button";
  removeButton.className =
    "flex h-6 w-6 shrink-0 items-center justify-center rounded-md " +
    "text-muted-foreground/70 transition-colors hover:bg-muted " +
    "hover:text-foreground focus-visible:outline-none focus-visible:ring-2 " +
    "focus-visible:ring-ring";
  removeButton.append(
    createComposerIcon(14, 1.8, ["M18 6l-12 12", "M6 6l12 12"]),
  );
  chip.append(name, removeButton);
  dom.append(chip);

  let currentNode = node;
  function localize(): void {
    const attachment = templateAttachmentNodeAttributes(currentNode);
    const removeLabel = templateAttachmentRemoveLabel(attachment);
    removeButton.setAttribute("aria-label", removeLabel);
    typeText.textContent = templateAttachmentTypeLabel(attachment.type);
  }
  function render(nextNode: ProseMirrorNode): void {
    const attachment = templateAttachmentNodeAttributes(nextNode);
    localize();
    titleText.textContent = attachment.title;
    iconContainer.replaceChildren();
    if (attachment.previewImageUrl) {
      const image = document.createElement("img");
      image.src = attachment.previewImageUrl;
      image.alt = "";
      image.className = "h-full w-full object-cover";
      iconContainer.append(image);
    } else {
      const icon = createComposerIcon(12, 1.5, [
        "M4 4h16v16h-16z",
        "M8 8h8",
        "M8 12h8",
        "M8 16h5",
      ]);
      icon.setAttribute("class", "text-muted-foreground");
      iconContainer.append(icon);
    }
  }
  removeButton.addEventListener("click", removeTemplate);
  localizedUi.add(localize);
  render(currentNode);

  return {
    dom,
    update(nextNode) {
      if (nextNode.type !== currentNode.type) {
        return false;
      }
      currentNode = nextNode;
      render(nextNode);
      return true;
    },
    stopEvent(event) {
      return (
        event.target instanceof globalThis.Node && dom.contains(event.target)
      );
    },
    ignoreMutation() {
      return true;
    },
    destroy() {
      localizedUi.delete(localize);
    },
  };
}

/** A template reference whose selection and deletion belong to the editor. */
function createInlineTemplateNodeView(node: ProseMirrorNode): NodeView {
  const dom = document.createElement("span");
  dom.dataset.composerInlineTemplate = "";
  dom.className = INLINE_TEMPLATE_CHIP_CLASS;
  dom.contentEditable = "false";
  dom.style.outline = "none";
  dom.style.userSelect = "none";

  const name = document.createElement("span");
  name.className = INLINE_TEMPLATE_NAME_ZONE_CLASS;
  // The template was chosen from a grid of covers, so the chip leads with that
  // cover. 18px inside this
  // 28px chip keeps the cover at the proportion the block template-attachment
  // chip above uses: a 20px cover inside its 32px chip.
  const glyph = document.createElement("span");
  glyph.className =
    "flex size-[18px] shrink-0 items-center justify-center overflow-hidden " +
    "rounded-[3px]";
  const cover = document.createElement("img");
  cover.alt = "";
  cover.className = "h-full w-full object-cover";
  // Mirrors the sent-message template chip's SwatchBook when no cover exists.
  const icon = createComposerIcon(13, 1.7, [
    "M11 17a4 4 0 0 1-8 0V5a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2Z",
    "M16.7 13H19a2 2 0 0 1 2 2v4a2 2 0 0 1-2 2H7",
    "M 7 17h.01",
    "m11 8 2.3-2.3a2.4 2.4 0 0 1 3.404.004L18.6 7.6a2.4 2.4 0 0 1 .026 3.434L9.9 19.8",
  ]);
  icon.setAttribute("class", "text-selected-foreground");
  const title = document.createElement("span");
  title.className =
    "min-w-0 select-none truncate text-[13px] font-medium text-foreground";
  name.append(glyph, title);
  dom.append(name);

  let currentNode = node;
  function render(nextNode: ProseMirrorNode): void {
    const attachment = templateAttachmentNodeAttributes(nextNode);
    title.textContent = attachment.title;
    // The cover follows replacements made through the editor selection.
    const coverUrl = attachment.previewImageUrl;
    if (coverUrl === undefined) {
      glyph.replaceChildren(icon);
    } else {
      cover.src = coverUrl;
      glyph.replaceChildren(cover);
    }
  }
  render(currentNode);

  return {
    dom,
    update(nextNode) {
      if (nextNode.type !== currentNode.type || socialImageFromNode(nextNode)) {
        return false;
      }
      currentNode = nextNode;
      render(nextNode);
      return true;
    },
    selectNode() {
      dom.dataset.selected = "";
    },
    deselectNode() {
      delete dom.dataset.selected;
    },
    ignoreMutation() {
      return true;
    },
  };
}

function feedbackNoteContent(note: string): JSONContent[] {
  return note.split("\n").map((line) => {
    return line.length > 0
      ? { type: "paragraph", content: [{ type: "text", text: line }] }
      : { type: "paragraph" };
  });
}

function feedbackNoteFromNode(node: ProseMirrorNode): string {
  return nodeText(node);
}

function feedbackItemFromNode(node: ProseMirrorNode): FeedbackItem {
  const attributes = feedbackItemNodeAttributes(node);
  return {
    id: attributes.feedbackId,
    quote: attributes.quote,
    note: feedbackNoteFromNode(node),
    ...(attributes.suggestionContext
      ? { suggestionContext: attributes.suggestionContext }
      : {}),
    ...(attributes.eventId !== null &&
    attributes.rangeStart !== null &&
    attributes.rangeEnd !== null
      ? {
          eventId: attributes.eventId,
          range: {
            start: attributes.rangeStart,
            end: attributes.rangeEnd,
          },
        }
      : {}),
    ...(attributes.source ? { source: attributes.source } : {}),
  };
}

function feedbackItemNode(
  editor: Editor,
  item: FeedbackItem,
  preservedContent?: Fragment,
): ProseMirrorNode {
  if (preservedContent) {
    const type = editor.schema.nodes[FEEDBACK_ITEM_NODE_NAME];
    if (!type) {
      throw new Error("Feedback item node schema is unavailable");
    }
    return type.create(
      {
        feedbackId: item.id,
        quote: item.quote,
        showDivider: false,
        fill: false,
        eventId: item.eventId ?? null,
        rangeStart: item.range?.start ?? null,
        rangeEnd: item.range?.end ?? null,
        ...feedbackSourceToNodeAttributes(item.source),
        suggestionContext: item.suggestionContext ?? null,
      },
      preservedContent,
    );
  }
  return editor.schema.nodeFromJSON({
    type: FEEDBACK_ITEM_NODE_NAME,
    attrs: {
      feedbackId: item.id,
      quote: item.quote,
      showDivider: false,
      fill: false,
      eventId: item.eventId ?? null,
      rangeStart: item.range?.start ?? null,
      rangeEnd: item.range?.end ?? null,
      ...feedbackSourceToNodeAttributes(item.source),
      suggestionContext: item.suggestionContext ?? null,
    },
    content: feedbackNoteContent(item.note),
  });
}

function withFeedbackItemLayout(transaction: Transaction): Transaction {
  const feedbackNodes: {
    readonly node: ProseMirrorNode;
    readonly position: number;
  }[] = [];
  let position = 0;
  for (let index = 0; index < transaction.doc.childCount; index++) {
    const node = transaction.doc.child(index);
    if (node.type.name === FEEDBACK_ITEM_NODE_NAME) {
      feedbackNodes.push({ node, position });
    }
    position += node.nodeSize;
  }
  for (const [index, feedbackNode] of feedbackNodes.entries()) {
    const { node, position: nodePosition } = feedbackNode;
    const attributes = feedbackItemNodeAttributes(node);
    const showDivider = index > 0;
    const fill = index === feedbackNodes.length - 1;
    if (attributes.showDivider === showDivider && attributes.fill === fill) {
      continue;
    }
    transaction.setNodeMarkup(nodePosition, undefined, {
      ...node.attrs,
      showDivider,
      fill,
    });
  }
  return transaction;
}

function isEmptyComposerDocument(document: ProseMirrorNode): boolean {
  return (
    document.childCount === 1 &&
    document.firstChild?.type.name === "paragraph" &&
    document.firstChild.content.size === 0
  );
}

function isParagraphOnlyDocument(document: ProseMirrorNode): boolean {
  if (document.childCount === 0) {
    return false;
  }
  for (let index = 0; index < document.childCount; index++) {
    if (document.child(index).type.name !== "paragraph") {
      return false;
    }
  }
  return true;
}

function findLastMediaQuoteNode(document: ProseMirrorNode): {
  readonly node: ProseMirrorNode;
  readonly position: number;
  readonly items: readonly MediaQuote[];
} | null {
  let match: {
    readonly node: ProseMirrorNode;
    readonly position: number;
    readonly items: readonly MediaQuote[];
  } | null = null;
  let position = 0;
  for (let index = 0; index < document.childCount; index++) {
    const node = document.child(index);
    if (node.type.name === FEEDBACK_ITEM_NODE_NAME) {
      const items = mediaQuotes(feedbackItemNodeAttributes(node));
      if (items) {
        match = { node, position, items };
      }
    }
    position += node.nodeSize;
  }
  return match;
}

function insertFeedbackItem(
  editor: Editor,
  item: FeedbackItem,
  runtime: WorkflowComposerRuntime,
  thumbnail?: string,
): void {
  const incomingMedia = mediaQuotes(item);
  if (incomingMedia) {
    if (thumbnail && incomingMedia.length === 1 && incomingMedia[0]) {
      runtime.mediaThumbnails.set(incomingMedia[0].url, thumbnail);
    }
    const existing = findLastMediaQuoteNode(editor.state.doc);
    if (existing) {
      const added = incomingMedia.filter((candidate) => {
        return !existing.items.some((current) => {
          return current.url === candidate.url;
        });
      });
      if (added.length > 0) {
        const transaction = editor.state.tr.setNodeMarkup(
          existing.position,
          undefined,
          {
            ...existing.node.attrs,
            quote: formatMediaQuotes([...existing.items, ...added]),
          },
        );
        editor.view.dispatch(
          withFeedbackItemLayout(transaction).scrollIntoView(),
        );
      }
      runtime.replaceFeedbackItems(feedbackItemsFromWorkflowComposer(editor));
      editor.view.focus();
      return;
    }
    if (
      !isEmptyComposerDocument(editor.state.doc) &&
      isParagraphOnlyDocument(editor.state.doc)
    ) {
      const previousSelection = editor.state.selection;
      const wrapped = feedbackItemNode(editor, item, editor.state.doc.content);
      const transaction = withFeedbackItemLayout(
        editor.state.tr.replaceWith(0, editor.state.doc.content.size, wrapped),
      );
      if (previousSelection instanceof TextSelection) {
        const from = Math.min(
          previousSelection.from + 1,
          transaction.doc.content.size,
        );
        const to = Math.min(
          previousSelection.to + 1,
          transaction.doc.content.size,
        );
        transaction.setSelection(
          TextSelection.create(transaction.doc, from, to),
        );
      }
      editor.view.dispatch(transaction.scrollIntoView());
      editor.view.focus();
      return;
    }
  }
  const node = feedbackItemNode(editor, item);
  const transaction = isEmptyComposerDocument(editor.state.doc)
    ? editor.state.tr.replaceWith(0, editor.state.doc.content.size, node)
    : editor.state.tr.insert(editor.state.doc.content.size, node);
  editor.view.dispatch(withFeedbackItemLayout(transaction).scrollIntoView());
  editor.commands.focus("end");
}

function removeMediaQuoteItem(
  editor: Editor,
  id: number,
  url: string,
  runtime: WorkflowComposerRuntime,
): void {
  let position = 0;
  for (let index = 0; index < editor.state.doc.childCount; index++) {
    const node = editor.state.doc.child(index);
    if (node.type.name === FEEDBACK_ITEM_NODE_NAME) {
      const attrs = feedbackItemNodeAttributes(node);
      if (attrs.feedbackId === id) {
        const items = mediaQuotes(attrs);
        if (!items) {
          return;
        }
        const remaining = items.filter((entry) => {
          return entry.url !== url;
        });
        if (remaining.length === 0) {
          runtime.removeFeedback(id);
          return;
        }
        const transaction = editor.state.tr.setNodeMarkup(position, undefined, {
          ...node.attrs,
          quote: formatMediaQuotes(remaining),
        });
        editor.view.dispatch(
          withFeedbackItemLayout(transaction).scrollIntoView(),
        );
        editor.view.focus();
        return;
      }
    }
    position += node.nodeSize;
  }
}

function removeFeedbackItem(editor: Editor, id: number): void {
  let itemPosition: number | null = null;
  let itemSize = 0;
  let preservedNote: ProseMirrorNode | null = null;
  let position = 0;
  for (let index = 0; index < editor.state.doc.childCount; index++) {
    const node = editor.state.doc.child(index);
    if (
      node.type.name === FEEDBACK_ITEM_NODE_NAME &&
      feedbackItemNodeAttributes(node).feedbackId === id
    ) {
      itemPosition = position;
      itemSize = node.nodeSize;
      const attrs = feedbackItemNodeAttributes(node);
      preservedNote =
        attrs.suggestionContext || mediaQuotes(attrs) ? node : null;
      break;
    }
    position += node.nodeSize;
  }
  if (itemPosition === null) {
    return;
  }
  const transaction = preservedNote
    ? editor.state.tr.replaceWith(
        itemPosition,
        itemPosition + itemSize,
        preservedNote.content,
      )
    : editor.state.tr.delete(itemPosition, itemPosition + itemSize);
  if (transaction.doc.childCount === 0) {
    transaction.insert(0, editor.schema.node("paragraph"));
  }
  editor.view.dispatch(withFeedbackItemLayout(transaction).scrollIntoView());
}

function feedbackItemsFromWorkflowComposer(
  editor: Editor,
): readonly FeedbackItem[] {
  const items: FeedbackItem[] = [];
  for (let index = 0; index < editor.state.doc.childCount; index++) {
    const node = editor.state.doc.child(index);
    if (node.type.name !== FEEDBACK_ITEM_NODE_NAME) {
      continue;
    }
    items.push(feedbackItemFromNode(node));
  }
  return items;
}

interface LocatedTemplateAttachment {
  readonly node: ProseMirrorNode;
  readonly position: number;
}

function locateTemplateAttachment(
  document: ProseMirrorNode,
): LocatedTemplateAttachment | null {
  let position = 0;
  for (let index = 0; index < document.childCount; index++) {
    const node = document.child(index);
    if (node.type.name === TEMPLATE_ATTACHMENT_NODE_NAME) {
      return { node, position };
    }
    position += node.nodeSize;
  }
  return null;
}

function removeTemplateAttachmentNode(editor: Editor): void {
  const located = locateTemplateAttachment(editor.state.doc);
  if (!located) {
    return;
  }
  const transaction = editor.state.tr.delete(
    located.position,
    located.position + located.node.nodeSize,
  );
  if (transaction.doc.childCount === 0) {
    transaction.insert(0, editor.schema.node("paragraph"));
  }
  editor.view.dispatch(transaction.scrollIntoView());
}

function composerInlineReferenceContent(line: string): JSONContent[] {
  const content: JSONContent[] = [];
  for (const segment of splitChatThreadMentionSegments(line)) {
    if (segment.type === "text") {
      content.push({
        type: "text",
        text: segment.text,
      });
      continue;
    }
    content.push({
      type: CHAT_THREAD_MENTION_NODE_NAME,
      attrs: { threadId: segment.threadId, title: segment.title },
    });
  }
  return content;
}

function valueToWorkflowComposerDoc(value: string): JSONContent {
  const content: JSONContent[] = value.split("\n").map((line) => {
    return line.length === 0
      ? { type: "paragraph" }
      : { type: "paragraph", content: composerInlineReferenceContent(line) };
  });
  return { type: "doc", content };
}

function composerLeafText(node: ProseMirrorNode): string {
  if (node.type.name === ARTIFACT_MENTION_NODE_NAME) {
    return artifactMentionText(node);
  }
  if (node.type.name === DEVICE_MENTION_NODE_NAME) {
    return `@${String(node.attrs.nameSnapshot)}`;
  }
  if (node.type.name === PROJECT_MENTION_NODE_NAME) {
    return projectMentionText(node);
  }
  if (node.type.name === WORKSPACE_FILE_MENTION_NODE_NAME) {
    return workspaceFileMentionText(node);
  }
  if (node.type.name === WORKSPACE_SKILL_MENTION_NODE_NAME) {
    return workspaceSkillMentionText(node);
  }
  if (node.type.name === CHAT_THREAD_MENTION_NODE_NAME) {
    return chatThreadMentionText(node);
  }
  if (node.type.name === INLINE_TEMPLATE_NODE_NAME) {
    const attachment = templateAttachmentNodeAttributes(node);
    return `Select ${attachment.title} ${attachment.type} template`;
  }
  return node.type.name === "hardBreak" ? "\n" : "";
}

function nodeText(node: ProseMirrorNode): string {
  return node.textBetween(0, node.content.size, "\n", composerLeafText);
}

function workflowComposerClipboardText(slice: Slice): string {
  return slice.content.textBetween(
    0,
    slice.content.size,
    "\n",
    composerLeafText,
  );
}

function workflowComposerDocToString(editor: Editor): string {
  const sections: string[] = [];
  let textBlocks: string[] = [];
  let feedbackItems: FeedbackItem[] = [];
  const flushTextBlocks = () => {
    const text = textBlocks.join("\n");
    if (text.trim().length > 0) {
      sections.push(text);
    }
    textBlocks = [];
  };
  const flushFeedbackItems = () => {
    if (feedbackItems.length > 0) {
      sections.push(formatFeedbackPrompt(feedbackItems));
    }
    feedbackItems = [];
  };

  for (let index = 0; index < editor.state.doc.childCount; index++) {
    const node = editor.state.doc.child(index);
    if (node.type.name === TEMPLATE_ATTACHMENT_NODE_NAME) {
      continue;
    }
    if (node.type.name === FEEDBACK_ITEM_NODE_NAME) {
      flushTextBlocks();
      feedbackItems.push(feedbackItemFromNode(node));
      continue;
    }
    flushFeedbackItems();
    textBlocks.push(nodeText(node));
  }
  flushTextBlocks();
  flushFeedbackItems();
  return sections.join("\n\n");
}

interface ActiveTextblock {
  readonly value: string;
  readonly caretIndex: number;
}

function composerQueryText(
  node: ProseMirrorNode,
  to: number = node.content.size,
): string {
  // Inline atoms occupy one document position. Their display labels are not
  // editable query text and must not activate a mention or slash session.
  return node.textBetween(0, to, "\n", (child) => {
    return child.type.name === "hardBreak" ? "\n" : "\uFFFC";
  });
}

function activeTextblock(editor: Editor): ActiveTextblock | null {
  const { $head } = editor.state.selection;
  if (!$head.parent.isTextblock) {
    return null;
  }
  return {
    value: composerQueryText($head.parent),
    caretIndex: $head.parentOffset,
  };
}

function buildWorkflowDecorations(
  doc: ProseMirrorNode,
  workflowNames: readonly string[],
): DecorationSet {
  const pattern = workflowTokenPattern(workflowNames);
  if (!pattern) {
    return DecorationSet.empty;
  }
  const decorations: Decoration[] = [];
  doc.descendants((node, pos) => {
    const text = node.text;
    if (!node.isText || !text) {
      return;
    }
    for (const match of text.matchAll(pattern)) {
      const matchStart = pos + (match.index ?? 0);
      const workflowStart = match[0].lastIndexOf("/");
      const start = matchStart + workflowStart;
      decorations.push(
        Decoration.inline(start, matchStart + match[0].length, {
          class: WORKFLOW_HIGHLIGHT_CLASS,
        }),
      );
    }
  });
  return DecorationSet.create(doc, decorations);
}

function buildUrlDecorations(doc: ProseMirrorNode): DecorationSet {
  const decorations: Decoration[] = [];
  doc.descendants((node, pos) => {
    if (!node.isText || !node.text) {
      return;
    }
    let offset = pos;
    for (const segment of splitPlainTextUrls(node.text)) {
      const end = offset + segment.value.length;
      if (segment.type === "url") {
        decorations.push(
          Decoration.inline(offset, end, { class: "text-link" }),
        );
      }
      offset = end;
    }
  });
  return DecorationSet.create(doc, decorations);
}

export interface PromptTextOptions {
  /** Mark the appended text once so the person sees where the chip put it. */
  readonly landed?: boolean;
}

/** Transaction meta carrying the range to mark, or `null` to clear it. */
const LANDED_TEXT_META = "landedText";
interface LandedTextRange {
  readonly from: number;
  readonly to: number;
}

/**
 * Text a chip just appended plays one highlight. The mark leaves when the
 * animation ends or as soon as the draft is edited, so a later keystroke never
 * replays it. Under reduced motion the class has no effect.
 */
const LandedText = Extension.create({
  name: "landedText",
  addProseMirrorPlugins() {
    return [
      new Plugin<DecorationSet>({
        key: new PluginKey("landedText"),
        state: {
          init() {
            return DecorationSet.empty;
          },
          apply(transaction, decorations) {
            const meta: unknown = transaction.getMeta(LANDED_TEXT_META);
            if (meta === null || transaction.docChanged) {
              return DecorationSet.empty;
            }
            if (isLandedTextRange(meta)) {
              return DecorationSet.create(transaction.doc, [
                Decoration.inline(meta.from, meta.to, {
                  class: "rounded-[3px] motion-safe:animate-text-landed",
                }),
              ]);
            }
            return decorations;
          },
        },
        props: {
          decorations(state) {
            return this.getState(state);
          },
          handleDOMEvents: {
            animationend(view, event) {
              if (
                event.animationName === "okou-text-landed" &&
                this.getState(view.state) !== DecorationSet.empty
              ) {
                view.dispatch(view.state.tr.setMeta(LANDED_TEXT_META, null));
              }
              return false;
            },
          },
        },
      }),
    ];
  },
});

function isLandedTextRange(value: unknown): value is LandedTextRange {
  return (
    typeof value === "object" &&
    value !== null &&
    "from" in value &&
    "to" in value &&
    typeof value.from === "number" &&
    typeof value.to === "number"
  );
}

// Decorations keep URLs editable as literal text in drafts and sent messages.
const UrlHighlight = Extension.create({
  name: "urlHighlight",
  addProseMirrorPlugins() {
    return [
      new Plugin<DecorationSet>({
        key: new PluginKey("urlHighlight"),
        state: {
          init(_config, state) {
            return buildUrlDecorations(state.doc);
          },
          apply(transaction, decorations) {
            return transaction.docChanged
              ? buildUrlDecorations(transaction.doc)
              : decorations;
          },
        },
        props: {
          decorations(state) {
            return this.getState(state);
          },
        },
      }),
    ];
  },
});

const WorkflowHighlight = Extension.create<
  { workflowNames: readonly string[] },
  WorkflowHighlightStorage
>({
  name: "workflowHighlight",
  addOptions() {
    return { workflowNames: [] };
  },
  addStorage() {
    return { workflowNames: this.options.workflowNames };
  },
  addProseMirrorPlugins() {
    const storage = this.storage;
    return [
      new Plugin({
        key: new PluginKey("workflowHighlight"),
        props: {
          decorations(state: EditorState) {
            return buildWorkflowDecorations(state.doc, storage.workflowNames);
          },
        },
      }),
    ];
  },
});

function createWorkflowComposerBaseExtensions() {
  return [
    Document,
    Dropcursor,
    Gapcursor,
    HardBreak,
    UndoRedo,
    Paragraph,
    Text,
  ];
}

function isWorkflowHighlightStorage(
  value: unknown,
): value is WorkflowHighlightStorage {
  return (
    typeof value === "object" &&
    value !== null &&
    Array.isArray(Reflect.get(value, "workflowNames"))
  );
}

function workflowHighlightStorage(editor: Editor): WorkflowHighlightStorage {
  const storage: unknown = Reflect.get(editor.storage, "workflowHighlight");
  if (!isWorkflowHighlightStorage(storage)) {
    throw new Error("Workflow highlight storage is unavailable");
  }
  return storage;
}

interface WorkflowComposerRuntime {
  trackSocial(chip: SocialImageChip, mounted: boolean): void;
  trackDevice(chip: DeviceChip, mounted: boolean): void;
  update(editor: Editor): void;
  selectionUpdate(editor: Editor): void;
  slashQueryChange(): void;
  suggestionQueryChange(): void;
  focus(editor: Editor): void;
  pointerUp(editor: Editor): void;
  blur(event: FocusEvent): void;
  removeTemplate(): void;
  replaceFeedbackItems(items: readonly FeedbackItem[]): void;
  removeFeedback(id: number): void;
  removeMediaQuote(id: number, url: string): void;
  mediaThumbnails: Map<string, string>;
  localizedUi: Set<() => void>;
  feedbackPlaceholder: (suggestionContext: SuggestionContext | null) => string;
}

function createTemplateAttachmentNode(
  runtime: WorkflowComposerRuntime,
): Node<undefined, unknown> {
  return Node.create({
    name: TEMPLATE_ATTACHMENT_NODE_NAME,
    group: "block",
    atom: true,
    defining: true,
    isolating: true,
    selectable: false,
    addAttributes() {
      return {
        templateType: { default: "presentation" },
        title: { default: "" },
        category: { default: "slides" },
        previewImageUrl: { default: null },
      };
    },
    parseHTML() {
      return [{ tag: "div[data-composer-template-attachment]" }];
    },
    renderHTML({ HTMLAttributes }) {
      return [
        "div",
        { ...HTMLAttributes, "data-composer-template-attachment": "" },
      ];
    },
    addNodeView() {
      return ({ node }) => {
        return createTemplateAttachmentNodeView(
          node,
          () => {
            runtime.removeTemplate();
          },
          runtime.localizedUi,
        );
      };
    },
  });
}

function createInlineTemplateNode(
  runtime: WorkflowComposerRuntime,
): Node<undefined, unknown> {
  let nextKey = 0;
  return Node.create({
    name: INLINE_TEMPLATE_NODE_NAME,
    group: "inline",
    inline: true,
    atom: true,
    selectable: true,
    addAttributes() {
      return {
        templateType: { default: "presentation" },
        template: { default: null },
        title: { default: "" },
        category: { default: "slides" },
        previewImageUrl: { default: null },
      };
    },
    parseHTML() {
      return [{ tag: "span[data-composer-inline-template]" }];
    },
    renderHTML({ HTMLAttributes }) {
      return [
        "span",
        { ...HTMLAttributes, "data-composer-inline-template": "" },
      ];
    },
    renderText({ node }) {
      const attachment = templateAttachmentNodeAttributes(node);
      return `Select ${attachment.title} ${attachment.type} template`;
    },
    addNodeView() {
      return ({ node, editor, getPos }) => {
        const selection = socialImageFromNode(node);
        if (selection) {
          const chip = createSocialImageChip(
            nextKey++,
            selection,
            editor,
            getPos,
          );
          runtime.trackSocial(chip, true);
          return {
            dom: chip.host,
            destroy() {
              runtime.trackSocial(chip, false);
            },
            stopEvent() {
              return true;
            },
            ignoreMutation() {
              return true;
            },
          };
        }
        return createInlineTemplateNodeView(node);
      };
    },
  });
}

function createFeedbackItemNode(
  runtime: WorkflowComposerRuntime,
): Node<undefined, unknown> {
  return Node.create({
    name: FEEDBACK_ITEM_NODE_NAME,
    group: "block",
    content: "paragraph+",
    defining: true,
    isolating: true,
    selectable: false,
    addAttributes() {
      return {
        feedbackId: { default: 0 },
        quote: { default: "" },
        showDivider: { default: false },
        fill: { default: false },
        eventId: { default: null },
        rangeStart: { default: null },
        rangeEnd: { default: null },
        sourceType: { default: null },
        sourceId: { default: null },
        sourceStatus: { default: null },
        sourceSentId: { default: null },
        sourceFileId: { default: null },
        sourceFilenameSnapshot: { default: null },
        sourceArtifactId: { default: null },
        suggestionContext: { default: null, rendered: false },
      };
    },
    parseHTML() {
      return [{ tag: "div[data-feedback-item]" }];
    },
    renderHTML({ HTMLAttributes }) {
      return ["div", { ...HTMLAttributes, "data-feedback-item": "" }, 0];
    },
    addNodeView() {
      return ({ node }) => {
        return createFeedbackItemNodeView(node, runtime);
      };
    },
    addProseMirrorPlugins() {
      return [
        createFeedbackChromePlugin(runtime),
        createFeedbackTextSelectionPlugin(),
      ];
    },
  });
}

function createWorkflowEditor(runtime: WorkflowComposerRuntime): Editor {
  const editor = new Editor({
    element: null,
    extensions: [
      ...createWorkflowComposerBaseExtensions(),
      createTemplateAttachmentNode(runtime),
      createInlineTemplateNode(runtime),
      createFeedbackItemNode(runtime),
      createComposerArtifactMentionNode(),
      createComposerProjectMentionNode(),
      createDeviceMentionNode(runtime),
      createWorkspaceFileMentionNode(),
      createWorkspaceSkillMentionNode(),
      ChatThreadMentionNode,
      WorkflowHighlight,
      UrlHighlight,
      LandedText,
    ],
    content: valueToWorkflowComposerDoc(""),
    editorProps: {
      attributes: {
        "aria-label": i18n.t(($) => {
          return $.chat.composer.message;
        }),
        tabindex: "0",
        class: EDITOR_CONTENT_CLASS,
      },
      handleDOMEvents: {
        pointerup: (_view, event) => {
          if (
            event.target instanceof globalThis.Element &&
            event.target.closest('[contenteditable="false"]') !== null
          ) {
            return false;
          }
          if (editor.isFocused) {
            runtime.pointerUp(editor);
          }
          return false;
        },
      },
    },
    onUpdate: ({ editor }) => {
      runtime.update(editor);
    },
    onSelectionUpdate: ({ editor }) => {
      runtime.selectionUpdate(editor);
    },
    onFocus: ({ editor }) => {
      runtime.focus(editor);
    },
    onBlur: ({ event }) => {
      runtime.blur(event);
    },
  });
  return editor;
}

function setWorkflowComposerDocument(
  editor: Editor,
  nextDocument: ProseMirrorNode,
): boolean {
  if (editor.state.doc.eq(nextDocument)) {
    return false;
  }
  editor.commands.setContent(nextDocument, { emitUpdate: false });
  return true;
}

function workflowComposerDocumentForValue(
  editor: Editor,
  value: string,
): ProseMirrorNode {
  const textDocument = editor.schema.nodeFromJSON(
    valueToWorkflowComposerDoc(value),
  );
  const templateAttachment = locateTemplateAttachment(editor.state.doc)?.node;
  if (!templateAttachment) {
    return textDocument;
  }
  const content = [templateAttachment];
  for (let index = 0; index < textDocument.childCount; index++) {
    content.push(textDocument.child(index));
  }
  return editor.schema.node("doc", undefined, content);
}

function workflowComposerDocumentForUserMessage(
  editor: Editor,
  value: Parameters<DraftInputSyncTarget["syncUserMessage"]>[0],
): ProseMirrorNode | null {
  const document = draftToEditorDoc(value);
  return document ? editor.schema.nodeFromJSON(document) : null;
}

function workflowComposerDocumentForDraft(
  editor: Editor,
  draft: {
    readonly input: string;
    readonly userMessage:
      Parameters<DraftInputSyncTarget["syncUserMessage"]>[0] | null;
    readonly editorDocument: EditorDocumentSnapshot | null;
  },
): ProseMirrorNode {
  if (feedbackItemsFromWorkflowComposer(editor).length > 0) {
    return editor.state.doc;
  }
  const userMessageDocument = draft.userMessage
    ? workflowComposerDocumentForUserMessage(editor, draft.userMessage)
    : null;
  const restoredEditorDocument = draft.editorDocument
    ? editor.schema.nodeFromJSON(draft.editorDocument.toEditorDocument())
    : null;
  return (
    userMessageDocument ??
    restoredEditorDocument ??
    workflowComposerDocumentForValue(editor, draft.input)
  );
}

function configureMountedWorkflowEditor(editor: Editor): void {
  editor.setOptions({
    editorProps: {
      ...editor.options.editorProps,
      clipboardTextSerializer: workflowComposerClipboardText,
      attributes: {
        ...editor.options.editorProps.attributes,
        "aria-label": i18n.t(($) => {
          return $.chat.composer.message;
        }),
        tabindex: "0",
        class: EDITOR_CONTENT_CLASS,
      },
    },
  });
}

function refreshMountedWorkflowEditorLocalization(editor: Editor): void {
  editor.setOptions({
    editorProps: {
      ...editor.options.editorProps,
      attributes: {
        ...editor.options.editorProps.attributes,
        "aria-label": i18n.t(($) => {
          return $.chat.composer.message;
        }),
      },
    },
  });
}

function refreshWorkflowComposerLocalization(
  editor: Editor,
  runtime: WorkflowComposerRuntime,
): void {
  refreshMountedWorkflowEditorLocalization(editor);
  for (const localize of runtime.localizedUi) {
    localize();
  }
  // The feedback chrome widgets carry their language in the decoration key;
  // an empty transaction makes the view re-read decorations in the new one.
  if (editor.isInitialized) {
    editor.view.dispatch(editor.state.tr);
  }
}

function resetMountedWorkflowRuntime(runtime: WorkflowComposerRuntime): void {
  runtime.update = () => {};
  runtime.selectionUpdate = () => {};
  runtime.slashQueryChange = () => {};
  runtime.suggestionQueryChange = () => {};
  runtime.focus = () => {};
  runtime.pointerUp = () => {};
  runtime.blur = () => {};
  runtime.removeTemplate = () => {};
  runtime.replaceFeedbackItems = () => {};
  runtime.removeFeedback = () => {};
  runtime.removeMediaQuote = () => {};
}

function applyWorkflowNames(editor: Editor, names: readonly string[]): void {
  const storage = workflowHighlightStorage(editor);
  const unchanged =
    storage.workflowNames.length === names.length &&
    storage.workflowNames.every((name, index) => {
      return name === names[index];
    });
  if (unchanged) {
    return;
  }
  storage.workflowNames = names;
  // `isInitialized` only turns true a tick after `mount()`; a mounted view
  // must redraw even inside that tick, or a restored draft stays unhighlighted.
  if (!editor.isDestroyed) {
    editor.view.dispatch(editor.state.tr);
  }
}

function createSyncWorkflowNamesCommand(
  editor: Editor,
): WorkflowNamesSyncCommand {
  const resetWorkflowNamesSyncSignal$ = resetSignal();
  return command(
    async (
      { get, set },
      mountSignal: AbortSignal,
      signal: AbortSignal,
    ): Promise<void> => {
      // Programmatic draft changes synchronize the editor before publishing
      // draft.input$, so the mounted document owns this demand check.
      if (
        mountSignal.aborted ||
        !hasWorkflowTokenCandidate(workflowComposerDocToString(editor))
      ) {
        return;
      }
      signal.throwIfAborted();
      const syncSignal = set(
        resetWorkflowNamesSyncSignal$,
        mountSignal,
        signal,
      );
      const workflows = await get(composerWorkflows$);
      signal.throwIfAborted();
      if (syncSignal.aborted) {
        return;
      }
      const workflowNames = workflows.map((workflow) => {
        return workflow.name;
      });
      applyWorkflowNames(editor, workflowNames);
    },
  );
}

interface ComposerCompositionQuery {
  readonly before: string;
  readonly text: string;
}

function mountCompositionListeners(
  editor: Editor,
  compositionGate: CompositionGate,
  updateQuery: (query: ComposerCompositionQuery | null) => void,
  signal: AbortSignal,
): void {
  const key = new PluginKey("composerComposition");
  let before: string | null = null;
  editor.registerPlugin(
    new Plugin({
      key,
      props: {
        handleDOMEvents: {
          compositionstart(view) {
            compositionGate.compositionStart();
            const { $from } = view.state.selection;
            before = $from.parent.isTextblock
              ? composerQueryText($from.parent, $from.parentOffset)
              : null;
            updateQuery(before === null ? null : { before, text: "" });
            return false;
          },
          compositionupdate(_view, event) {
            // The preedit text can arrive before ProseMirror's DOM observer.
            // Publish a query only; the IME retains ownership of the document.
            updateQuery(before === null ? null : { before, text: event.data });
            return false;
          },
          compositionend() {
            before = null;
            updateQuery(null);
            compositionGate.compositionEnd();
            return false;
          },
        },
      },
    }),
  );
  signal.addEventListener("abort", () => {
    editor.unregisterPlugin(key);
    updateQuery(null);
  });
}

function mountLocalizationListener(
  editor: Editor,
  runtime: WorkflowComposerRuntime,
  signal: AbortSignal,
): void {
  const refreshLocalizedUi = () => {
    refreshWorkflowComposerLocalization(editor, runtime);
  };
  i18n.on("languageChanged", refreshLocalizedUi);
  signal.addEventListener("abort", () => {
    i18n.off("languageChanged", refreshLocalizedUi);
  });
}

function createSuggestionMenuBoundary() {
  const elements = new Set<HTMLElement>();
  const ref$ = onRef(
    command((_context, element: HTMLElement, signal: AbortSignal) => {
      elements.add(element);
      signal.addEventListener("abort", () => {
        elements.delete(element);
      });
    }),
  );
  return {
    ref$,
    ownsBlur(target: EventTarget | null): boolean {
      // Suggestion buttons share the editor's interaction lifetime. Their
      // native focus must keep the token available until click activation.
      // Safari buttons can blur the editor without taking focus. In that
      // case the mounted Popover owns outside-press/Escape dismissal. The
      // triggerless editor still owns moves to a known outside focus target.
      return (
        elements.size > 0 &&
        (target === null ||
          (target instanceof globalThis.Node &&
            [...elements].some((menu) => {
              return menu.contains(target);
            })))
      );
    },
    /** The open menu's height inside its border, or null while none is open. */
    innerHeight(): number | null {
      const [menu] = elements;
      return menu ? menu.clientHeight : null;
    },
  };
}

function createSuggestionHintPlugin(
  key: PluginKey<boolean>,
  kind: "slash" | "artifactMention" | "computerMention",
): Plugin<boolean> {
  return new Plugin<boolean>({
    key,
    state: {
      init: () => {
        return false;
      },
      apply(transaction, composing) {
        const next = transaction.getMeta(key);
        return typeof next === "boolean" ? next : composing;
      },
    },
    props: {
      decorations(state) {
        const { doc, selection } = state;
        const { $head } = selection;
        if (
          key.getState(state) ||
          !selection.empty ||
          !$head.parent.isTextblock
        ) {
          return DecorationSet.empty;
        }
        const text = composerQueryText($head.parent);
        const caretIndex = $head.parentOffset;
        const range =
          kind === "slash"
            ? findActiveSlashWorkflowRange(text, caretIndex)
            : findActiveChatThreadSuggestionRange(text, caretIndex);
        // Only text before the caret belongs to the active query; existing text
        // after it must not hide the hint when inserting a trigger.
        if (range?.query !== "") {
          return DecorationSet.empty;
        }
        const hint =
          kind === "slash"
            ? i18n.t(($) => {
                return $.chat.composer.slashPanel.hint;
              })
            : kind === "artifactMention"
              ? i18n.t(($) => {
                  return $.chat.composer.mentionArtifactHint;
                })
              : i18n.t(($) => {
                  return $.chat.composer.mentionComputersHint;
                });
        const attributes = {
          class:
            "after:pointer-events-none after:select-none " +
            "after:text-muted-foreground/80 after:content-[attr(data-composer-query-hint)]",
          "data-composer-query-hint": ` ${hint}`,
        };
        return DecorationSet.create(doc, [
          // Generated content has no extra caret stop and stays out of copied,
          // drafted and sent text. A trigger before existing text needs its own
          // decoration so the hint follows the trigger, not the whole paragraph.
          $head.parentOffset === $head.parent.content.size
            ? Decoration.node($head.before(), $head.after(), attributes)
            : Decoration.inline($head.pos - 1, $head.pos, attributes),
        ]);
      },
      handleDOMEvents: {
        compositionstart(view) {
          view.dispatch(view.state.tr.setMeta(key, true));
          return false;
        },
        compositionend(view) {
          view.dispatch(view.state.tr.setMeta(key, false));
          return false;
        },
      },
    },
  });
}

function createSuggestionHintMenuRef(
  editor: Editor,
  menuRef$: WorkflowComposerSignals["setSlashHintMenuRef$"],
  kind: "slash" | "artifactMention" | "computerMention",
) {
  return onRef(
    command(({ set }, element: HTMLElement, signal: AbortSignal) => {
      const releaseMenu = set(menuRef$, element);
      const key = new PluginKey<boolean>("composerSuggestionHint");
      const plugin = createSuggestionHintPlugin(key, kind);
      // The suggestion menu owns the hint's lifetime, including Escape and outside
      // dismissal. Editor transactions own position.
      editor.registerPlugin(plugin);
      signal.addEventListener("abort", () => {
        editor.unregisterPlugin(key);
        releaseMenu?.();
      });
    }),
  );
}

function createSuggestionMenuRefs(
  editor: Editor,
  menuRef$: WorkflowComposerSignals["setSlashHintMenuRef$"],
) {
  return {
    setSlashHintMenuRef$: createSuggestionHintMenuRef(
      editor,
      menuRef$,
      "slash",
    ),
    setComputerMentionHintMenuRef$: createSuggestionHintMenuRef(
      editor,
      menuRef$,
      "computerMention",
    ),
    setArtifactMentionHintMenuRef$: createSuggestionHintMenuRef(
      editor,
      menuRef$,
      "artifactMention",
    ),
  };
}

interface MountEditorOptions {
  socialChips$: State<readonly SocialImageChip[]>;
  deviceChips$: State<readonly DeviceChip[]>;
  editor: Editor;
  draft: DraftSignals;
  runtime: WorkflowComposerRuntime;
  legacyTemplateAttachment: ReturnType<
    typeof createLegacyTemplateAttachmentControls
  >;
  templateSelection: ReturnType<typeof createTemplateSelectionSignals>;
  caretIndex$: State<number>;
  mountComposition$: Command<void, [AbortSignal]>;
  editorInteractionActiveState$: State<boolean>;
  suggestionMenu: ReturnType<typeof createSuggestionMenuBoundary>;
  selectedSuggestionIndexState$: State<number | null>;
  previewSuggestionIndexState$: State<number | null>;
  feedback: ComposerFeedbackModel;
  compositionGate: CompositionGate;
  workflowNames: ComposerWorkflowNames;
  activeSlashRange$: Computed<SlashWorkflowRange | null>;
  autoFocus: boolean;
  onMentionQueryChange$?: WorkflowComposerOptions["onMentionQueryChange$"];
}

interface WorkflowComposerOptions {
  readonly autoFocus?: boolean;
  readonly feedbackPlaceholder?: () => string;
  readonly onMentionQueryChange$?: Command<
    Promise<void> | void,
    [ChatThreadSuggestionRange | null, AbortSignal]
  >;
}

// A mounting composer never takes focus from a field the member is already
// typing in, such as a sidebar name opened by a double-click whose first click
// opened this page.
function autoFocusMountedEditor(editor: Editor): void {
  if (
    isMobileTextInputDevice() ||
    isEditableTarget(editor.view.dom.ownerDocument.activeElement)
  ) {
    return;
  }
  focusMountedEditorAtEnd(editor);
}

function focusMountedEditorAtEnd(editor: Editor): void {
  editor.view.dispatch(
    editor.state.tr.setSelection(Selection.atEnd(editor.state.doc)),
  );
  editor.view.focus();
  editor.commands.scrollIntoView();
}

interface MountedDraftInputSyncTargetOptions {
  editor: Editor;
  runtime: WorkflowComposerRuntime;
  setEditorDocument(snapshot: EditorDocumentSnapshot): void;
}

function createMountedDraftInputSyncTarget({
  editor,
  runtime,
  setEditorDocument,
}: MountedDraftInputSyncTargetOptions): DraftInputSyncTarget {
  const syncEditorDocument = () => {
    setEditorDocument(createEditorDocumentSnapshot(editor.state.doc));
  };
  return {
    syncInput(value) {
      if (workflowComposerDocToString(editor) === value) {
        return;
      }
      const changed = setWorkflowComposerDocument(
        editor,
        workflowComposerDocumentForValue(editor, value),
      );
      if (changed) {
        runtime.replaceFeedbackItems(feedbackItemsFromWorkflowComposer(editor));
        syncEditorDocument();
      }
    },
    syncUserMessage(value) {
      const document = workflowComposerDocumentForUserMessage(editor, value);
      if (!document) {
        return;
      }
      const changed = setWorkflowComposerDocument(editor, document);
      if (changed) {
        runtime.replaceFeedbackItems(feedbackItemsFromWorkflowComposer(editor));
      }
      syncEditorDocument();
    },
  };
}

function createRemoveFeedbackCommand(
  editor: Editor,
  draft: DraftSignals,
  feedback: ComposerFeedbackModel,
) {
  return command(({ get, set }, id: number) => {
    const context = get(feedback.items$).find((item) => {
      return item.id === id;
    })?.suggestionContext;
    if (context) {
      for (const attachment of get(draft.attachments$)) {
        if (context.attachmentIds.includes(attachment.restoredFileId ?? "")) {
          set(draft.removeAttachment$, attachment);
        }
      }
    }
    set(feedback.signals.remove$, id);
    // The native button held focus and was removed with the quote.
    editor.view.focus();
  });
}

function createMountNodeViews({
  editor,
  draft,
  feedback,
  runtime,
  deviceChips$,
  socialChips$,
}: MountEditorOptions) {
  const removeFeedback$ = createRemoveFeedbackCommand(editor, draft, feedback);
  return command(({ set }) => {
    runtime.trackSocial = (chip, mounted) => {
      set(socialChips$, (list) => {
        return mounted
          ? [...list, chip]
          : list.filter((item) => {
              return item !== chip;
            });
      });
    };
    runtime.trackDevice = (chip, mounted) => {
      set(deviceChips$, (list) => {
        return mounted
          ? [...list, chip]
          : list.filter((item) => {
              return item !== chip;
            });
      });
    };
    runtime.replaceFeedbackItems = (items) => {
      set(feedback.replaceFromEditor$, items);
    };
    runtime.removeFeedback = (id) => {
      set(removeFeedback$, id);
    };
    runtime.removeMediaQuote = (id, url) => {
      removeMediaQuoteItem(editor, id, url, runtime);
    };
  });
}

function createSuggestionQueryMountCommand({
  editor,
  runtime,
  caretIndex$,
  editorInteractionActiveState$,
  activeSlashRange$,
  onMentionQueryChange$,
}: Pick<
  MountEditorOptions,
  | "editor"
  | "runtime"
  | "caretIndex$"
  | "editorInteractionActiveState$"
  | "activeSlashRange$"
  | "onMentionQueryChange$"
>) {
  return command(({ get, set }, signal: AbortSignal) => {
    let slashOpen = false;
    runtime.slashQueryChange = () => {
      if (signal.aborted) {
        return;
      }
      const active = get(activeSlashRange$) !== null;
      if (active && !slashOpen) {
        detach(set(syncComposerWorkflowHistory$), Reason.DomCallback);
      }
      slashOpen = active;
    };
    runtime.suggestionQueryChange = () => {
      runtime.slashQueryChange();
      if (onMentionQueryChange$ && !signal.aborted) {
        const textblock =
          get(caretIndex$) >= 0 && get(editorInteractionActiveState$)
            ? activeTextblock(editor)
            : null;
        const range = textblock
          ? findActiveChatThreadSuggestionRange(
              textblock.value,
              textblock.caretIndex,
            )
          : null;
        detach(set(onMentionQueryChange$, range, signal), Reason.DomCallback);
      }
    };
  });
}

function createMountEditorCommand(options: MountEditorOptions) {
  const {
    editor,
    draft,
    runtime,
    legacyTemplateAttachment,
    templateSelection,
    caretIndex$,
    mountComposition$,
    editorInteractionActiveState$,
    suggestionMenu,
    selectedSuggestionIndexState$,
    previewSuggestionIndexState$,
    feedback,
    compositionGate,
    workflowNames,
    autoFocus,
  } = options;
  const mountNodeViews$ = createMountNodeViews(options);
  const mountSuggestions$ = createSuggestionQueryMountCommand(options);
  return onRef(
    command(async ({ get, set }, element: HTMLElement, signal: AbortSignal) => {
      set(mountSuggestions$, signal);
      set(mountNodeViews$);
      runtime.update = (updatedEditor) => {
        set(legacyTemplateAttachment.sync$);
        set(templateSelection.sync$);
        runtime.replaceFeedbackItems(
          feedbackItemsFromWorkflowComposer(updatedEditor),
        );
        const input = workflowComposerDocToString(updatedEditor);
        set(workflowNames.syncForInput$, signal, input);
        set(draft.setInput$, input);
        set(
          draft.setEditorDocument$,
          createEditorDocumentSnapshot(updatedEditor.state.doc),
        );
        set(selectedSuggestionIndexState$, null);
        set(previewSuggestionIndexState$, null);
        set(caretIndex$, updatedEditor.state.selection.head);
        runtime.suggestionQueryChange();
        compositionGate.notifySettled();
        // Forward TipTap updates through the React-owned DOM boundary.
        element.dispatchEvent(new Event("input", { bubbles: true }));
      };
      runtime.selectionUpdate = (updatedEditor) => {
        set(previewSuggestionIndexState$, null);
        set(caretIndex$, updatedEditor.state.selection.head);
        runtime.suggestionQueryChange();
      };
      runtime.focus = (focusedEditor) => {
        set(selectedSuggestionIndexState$, null);
        set(previewSuggestionIndexState$, null);
        set(editorInteractionActiveState$, true);
        set(caretIndex$, focusedEditor.state.selection.head);
        runtime.suggestionQueryChange();
      };
      runtime.pointerUp = runtime.focus;
      runtime.blur = (event) => {
        if (suggestionMenu.ownsBlur(event.relatedTarget)) {
          return;
        }
        set(previewSuggestionIndexState$, null);
        set(editorInteractionActiveState$, false);
        runtime.suggestionQueryChange();
      };
      runtime.removeTemplate = () => {
        set(legacyTemplateAttachment.remove$);
        editor.view.focus();
      };
      configureMountedWorkflowEditor(editor);
      setWorkflowComposerDocument(
        editor,
        workflowComposerDocumentForDraft(editor, {
          input: get(draft.input$),
          userMessage: set(draft.takeRestoredUserMessage$),
          editorDocument: set(draft.readEditorDocument$),
        }),
      );
      // A draft prepared or restored while no editor was mounted can carry
      // feedback, including suggestion context that requires a note.
      set(
        feedback.replaceFromEditor$,
        feedbackItemsFromWorkflowComposer(editor),
      );
      set(
        draft.setEditorDocument$,
        createEditorDocumentSnapshot(editor.state.doc),
      );
      set(legacyTemplateAttachment.sync$);
      set(templateSelection.sync$);
      editor.mount(element);
      mountLocalizationListener(editor, runtime, signal);
      set(mountComposition$, signal);
      set(
        draft.setInputSyncTarget$,
        createMountedDraftInputSyncTarget({
          editor,
          runtime,
          setEditorDocument(snapshot) {
            set(draft.setEditorDocument$, snapshot);
            set(legacyTemplateAttachment.sync$);
            set(templateSelection.sync$);
            set(workflowNames.syncForInput$, signal);
            set(caretIndex$, editor.state.selection.head);
            runtime.suggestionQueryChange();
          },
        }),
      );
      // Keep workflow decoration sync scoped to real editor mounts.
      set(mountWorkflowNamesSync$, workflowNames.sync$, signal);
      if (autoFocus) {
        autoFocusMountedEditor(editor);
      }
      set(caretIndex$, editor.state.selection.head);
      runtime.suggestionQueryChange();
      signal.addEventListener("abort", () => {
        compositionGate.cancel(signal.reason);
        resetMountedWorkflowRuntime(runtime);
        set(legacyTemplateAttachment.reset$);
        set(draft.setInputSyncTarget$, null);
        set(previewSuggestionIndexState$, null);
        set(editorInteractionActiveState$, false);
        editor.unmount();
      });
      await set(workflowNames.sync$, signal, signal);
    }),
  );
}

function createInsertWorkflowCommand(
  editor: Editor,
  activeSlashRange$: Computed<SlashWorkflowRange | null>,
) {
  return command(({ get }, workflow: ComposerSlashWorkflow) => {
    const slashRange = get(activeSlashRange$);
    if (!slashRange) {
      return;
    }
    const textblock = activeTextblock(editor);
    if (!textblock) {
      return;
    }
    const head = editor.state.selection.head;
    const from = head - (slashRange.end - slashRange.start);
    const needsSpace = !textblock.value.slice(slashRange.end).startsWith(" ");
    if (workflow.workspaceSkill) {
      const content: JSONContent[] = [
        {
          type: WORKSPACE_SKILL_MENTION_NODE_NAME,
          attrs: {
            workspaceId: workflow.workspaceSkill.workspaceId,
            name: workflow.name,
            path: workflow.workspaceSkill.path,
            scope: workflow.workspaceSkill.scope,
          },
        },
      ];
      if (needsSpace) {
        content.push({ type: "text", text: " " });
      }
      editor
        .chain()
        .focus()
        .insertContentAt({ from, to: head }, content)
        .setTextSelection(from + 2)
        .run();
      return;
    }
    const token = `/${workflow.name}`;
    const suffix = needsSpace ? " " : "";
    editor
      .chain()
      .focus()
      .insertContentAt({ from, to: head }, [
        { type: "text", text: `${token}${suffix}` },
      ])
      .setTextSelection(from + token.length + suffix.length)
      .run();
  });
}

/**
 * Removes the `/token` that opened the suggestion menu.
 *
 * The insert commands above consume it by writing over it, so only the rows
 * that put something other than text in its place — a template chip, a create
 * mode — need this. Without it the token stays behind as prose, and the
 * message asks for a workflow nobody named.
 */
function createClearSlashRangeCommand(
  editor: Editor,
  activeSlashRange$: Computed<SlashWorkflowRange | null>,
) {
  return command(({ get }) => {
    const slashRange = get(activeSlashRange$);
    if (!slashRange) {
      return;
    }
    const head = editor.state.selection.head;
    editor.commands.deleteRange({
      from: head - (slashRange.end - slashRange.start),
      to: head,
    });
  });
}

function createInsertChatThreadCommand(
  editor: Editor,
  activeRange$: Computed<ChatThreadSuggestionRange | null>,
) {
  return command(({ get }, chatThread: ComposerChatThreadSuggestion) => {
    const range = get(activeRange$);
    if (!range) {
      return;
    }
    const textblock = activeTextblock(editor);
    if (!textblock) {
      return;
    }
    const head = editor.state.selection.head;
    const from = head - (range.end - range.start);
    const content: JSONContent[] = [
      chatThread.kind === "remote_device"
        ? {
            type: DEVICE_MENTION_NODE_NAME,
            attrs: { deviceId: chatThread.id, nameSnapshot: chatThread.title },
          }
        : chatThread.kind === "workspace_file"
          ? {
              type: WORKSPACE_FILE_MENTION_NODE_NAME,
              attrs: {
                workspaceId: chatThread.workspaceId,
                path: chatThread.path,
                entryKind: chatThread.entryKind,
              },
            }
          : {
              type:
                chatThread.kind === "artifact"
                  ? ARTIFACT_MENTION_NODE_NAME
                  : chatThread.project
                    ? PROJECT_MENTION_NODE_NAME
                    : CHAT_THREAD_MENTION_NODE_NAME,
              attrs:
                chatThread.kind === "artifact"
                  ? { artifactId: chatThread.id, title: chatThread.title }
                  : chatThread.project
                    ? { projectId: chatThread.id, name: chatThread.title }
                    : { threadId: chatThread.id, title: chatThread.title },
            },
    ];
    if (!textblock.value.slice(range.end).startsWith(" ")) {
      content.push({ type: "text", text: " " });
    }
    editor
      .chain()
      .focus()
      .insertContentAt({ from, to: head }, content)
      // The mention node occupies a single document position; place the
      // caret after the node and the following space.
      .setTextSelection(from + 2)
      .run();
  });
}

function createSuggestionInsertionCommands(
  editor: Editor,
  activeSlashRange$: Computed<SlashWorkflowRange | null>,
  activeMentionRange$: Computed<ChatThreadSuggestionRange | null>,
) {
  return {
    clearSlashRange$: createClearSlashRangeCommand(editor, activeSlashRange$),
    insertWorkflow$: createInsertWorkflowCommand(editor, activeSlashRange$),
    insertChatThread$: createInsertChatThreadCommand(
      editor,
      activeMentionRange$,
    ),
  };
}

function createInsertTextCommands(editor: Editor) {
  const readVoiceContext$ = command((): VoiceIoEditorContext => {
    const { doc, selection } = editor.state;
    const { from, to } = selection;
    const limit = VOICE_IO_TRANSCRIBE_MAX_EDITOR_CONTEXT_CHARS;
    const leafText = (node: ProseMirrorNode): string => {
      if (node.type.name === ARTIFACT_MENTION_NODE_NAME) {
        return artifactMentionText(node);
      }
      if (node.type.name === WORKSPACE_FILE_MENTION_NODE_NAME) {
        return workspaceFileMentionText(node);
      }
      if (node.type.name === WORKSPACE_SKILL_MENTION_NODE_NAME) {
        return workspaceSkillMentionText(node);
      }
      if (node.type.name === CHAT_THREAD_MENTION_NODE_NAME) {
        return `@${chatThreadMentionAttributes(node).title}`;
      }
      return node.type.name === "hardBreak" ? "\n" : "";
    };
    return {
      before: doc.textBetween(0, from, "\n", leafText).slice(-limit),
      selected: doc.textBetween(from, to, "\n", leafText).slice(0, limit),
      after: doc
        .textBetween(to, doc.content.size, "\n", leafText)
        .slice(0, limit),
    };
  });
  const insertText$ = command((_context, value: string) => {
    const { from, to } = editor.state.selection;
    const transaction = editor.state.tr.insertText(value, from, to);
    transaction.setSelection(
      TextSelection.create(transaction.doc, from + value.length),
    );
    editor.view.dispatch(transaction.scrollIntoView());
    editor.view.focus();
  });
  const insertPromptMarkdown$ = command((_context, value: string) => {
    const doc = editor.schema.nodeFromJSON(valueToWorkflowComposerDoc(value));
    const slice = Slice.maxOpen(doc.content, true);
    editor
      .chain()
      .focus()
      .command(({ tr }) => {
        tr.replaceSelection(slice);
        return true;
      })
      .scrollIntoView()
      .run();
  });

  return {
    readVoiceContext$,
    insertText$,
    insertPromptMarkdown$,
    ...createPromptTextCommands(editor),
  };
}

function createPromptTextCommands(editor: Editor) {
  const findText = (value: string): { from: number; to: number } | null => {
    const text = value.trim();
    if (!text) {
      return null;
    }

    let textRun = "";
    let textRunStart = -1;
    let textRunEnd = -1;
    let selection: { from: number; to: number } | null = null;
    editor.state.doc.descendants((node, position) => {
      if (selection || !node.isText || !node.text) {
        return;
      }
      if (position === textRunEnd) {
        textRun += node.text;
      } else {
        textRun = node.text;
        textRunStart = position;
      }
      textRunEnd = position + node.nodeSize;

      const matchIndex = textRun.indexOf(text);
      if (matchIndex !== -1) {
        selection = {
          from: textRunStart + matchIndex,
          to: textRunStart + matchIndex + text.length,
        };
      }
    });
    return selection;
  };

  const selectText = (value: string): boolean => {
    const range = findText(value);
    if (!range) {
      return false;
    }

    editor.chain().focus().setTextSelection(range).scrollIntoView().run();
    return true;
  };

  const appendText = (value: string, options?: PromptTextOptions) => {
    const text = value.trim();
    if (!text) {
      return;
    }
    editor.commands.focus("end");
    const textblock = activeTextblock(editor);
    const content = textblock?.value.trimEnd() ? `\n${text}` : text;
    editor.commands.insertContent(content);
    if (options?.landed) {
      const to = editor.state.selection.from;
      const range: LandedTextRange = { from: to - text.length, to };
      editor.commands.command(({ tr }) => {
        tr.setMeta(LANDED_TEXT_META, range);
        return true;
      });
    }
  };

  const selectOrAppendText$ = command(
    (_context, value: string, options?: PromptTextOptions) => {
      if (!selectText(value)) {
        appendText(value, options);
      }
    },
  );

  /**
   * A suggestion row owns one prompt inside the draft, so the prompt it wrote
   * last is the text a later pick rewrites. Anything the person typed is not
   * ours to drop: once that prompt is gone from the draft the pick falls back
   * to selecting or appending.
   */
  const insertedPrompt$ = state("");
  const promptDocuments$ = state<{
    readonly before: ProseMirrorNode;
    readonly after: ProseMirrorNode;
  } | null>(null);
  const replacePromptText$ = command(({ get, set }, value: string) => {
    const text = value.trim();
    if (!text) {
      return;
    }
    const inserted = findText(get(insertedPrompt$));
    const documents = get(promptDocuments$);
    const current = editor.state.doc;
    const before = documents?.after.eq(current)
      ? documents.before
      : inserted
        ? editor.state.tr.delete(inserted.from, inserted.to).doc
        : current;
    if (inserted) {
      editor
        .chain()
        .focus()
        .insertContentAt(inserted, { type: "text", text })
        .scrollIntoView()
        .run();
    } else if (!selectText(text)) {
      appendText(text);
    }
    const after = editor.state.doc;
    if (!current.eq(after)) {
      set(insertedPrompt$, text);
      set(promptDocuments$, { before, after });
    }
  });
  const clearUnchangedPrompt$ = command(({ get, set }) => {
    const documents = get(promptDocuments$);
    set(promptDocuments$, null);
    set(insertedPrompt$, "");
    if (!documents?.after.eq(editor.state.doc)) {
      return false;
    }
    editor.commands.setContent(documents.before);
    return true;
  });

  return {
    selectOrAppendText$,
    replacePromptText$,
    clearUnchangedPrompt$,
  };
}

function createInsertTemplateCommand(editor: Editor) {
  return command(
    (
      _,
      request: GenerationTemplateRequest,
      attachment: ComposerTemplateAttachment,
    ) => {
      const node = editor.schema.nodeFromJSON({
        type: INLINE_TEMPLATE_NODE_NAME,
        attrs: {
          templateType: attachment.type,
          template: request,
          title: attachment.title,
          category: attachment.category,
          previewImageUrl: attachment.previewImageUrl ?? null,
        },
      });
      // A different social design replaces the existing choice without
      // removing text, uploads or other kinds of inline references.
      if (
        request.type === "illustration" &&
        findSocialImage(request.selection.illustrationStyleId)
      ) {
        let existing: number | undefined;
        editor.state.doc.descendants((candidate, pos) => {
          if (
            candidate.type.name === INLINE_TEMPLATE_NODE_NAME &&
            socialImageFromNode(candidate)
          ) {
            existing = pos;
          }
        });
        if (existing !== undefined) {
          editor.view.dispatch(
            editor.state.tr.setNodeMarkup(existing, undefined, node.attrs),
          );
          editor.view.focus();
          return;
        }
      }
      const { selection } = editor.state;
      if (
        selection instanceof NodeSelection &&
        selection.node.type.name === INLINE_TEMPLATE_NODE_NAME
      ) {
        editor.view.dispatch(
          editor.state.tr
            .setNodeMarkup(selection.from, undefined, node.attrs)
            .scrollIntoView(),
        );
        return;
      }
      editor
        .chain()
        .focus()
        .insertContent(node.toJSON())
        .scrollIntoView()
        .run();
    },
  );
}

function createInsertUserMessageCommand(editor: Editor, draft: DraftSignals) {
  return command(({ set }, value: UserMessageDocument) => {
    const voiceClipIds = userMessageVoiceClipIds(value);
    if (voiceClipIds.length > 0) {
      set(draft.appendVoiceClips$, voiceClipIds);
    }
    const insertableParts = value.parts.filter((part) => {
      return (
        part.type === "text" ||
        part.type === "chat_thread" ||
        part.type === "artifact" ||
        part.type === "workspace_file" ||
        part.type === "workspace_skill" ||
        part.type === "feedback" ||
        part.type === "template"
      );
    });
    if (insertableParts.length === 0) {
      return;
    }
    const restored = draftToEditorDoc({
      version: 1,
      parts: insertableParts,
    });
    if (!restored?.content) {
      return;
    }

    let nextFeedbackId = feedbackItemsFromWorkflowComposer(editor).reduce(
      (nextId, item) => {
        return Math.max(nextId, item.id + 1);
      },
      1,
    );
    const content = restored.content.map((node) => {
      if (node.type !== FEEDBACK_ITEM_NODE_NAME) {
        return node;
      }
      const feedbackId = nextFeedbackId;
      nextFeedbackId += 1;
      return {
        ...node,
        attrs: {
          ...node.attrs,
          feedbackId,
        },
      };
    });

    editor
      .chain()
      .focus()
      .insertContent(content)
      .command(({ tr }) => {
        withFeedbackItemLayout(tr);
        return true;
      })
      .scrollIntoView()
      .run();
  });
}

function createWorkflowComposerRuntime(
  resolveFeedbackPlaceholder: (
    suggestionContext: SuggestionContext | null,
  ) => string,
): WorkflowComposerRuntime {
  return {
    trackSocial() {},
    trackDevice() {},
    update(_editor: Editor): void {},
    selectionUpdate(_editor: Editor): void {},
    slashQueryChange(): void {},
    suggestionQueryChange(): void {},
    focus(_editor: Editor): void {},
    pointerUp(_editor: Editor): void {},
    blur(_event: FocusEvent): void {},
    removeTemplate(): void {},
    replaceFeedbackItems(_items: readonly FeedbackItem[]): void {},
    removeFeedback(_id: number): void {},
    removeMediaQuote(_id: number, _url: string): void {},
    mediaThumbnails: new Map(),
    localizedUi: new Set(),
    feedbackPlaceholder: resolveFeedbackPlaceholder,
  };
}

/** Keeps attachment blocks from drafts created before inline templates interactive. */
function createLegacyTemplateAttachmentControls(editor: Editor) {
  const activeState$ = state(false);
  const sync$ = command(({ set }) => {
    set(activeState$, locateTemplateAttachment(editor.state.doc) !== null);
  });
  const remove$ = command(({ set }) => {
    if (locateTemplateAttachment(editor.state.doc) === null) {
      return;
    }
    removeTemplateAttachmentNode(editor);
    set(activeState$, false);
  });
  const reset$ = command(({ set }) => {
    set(activeState$, false);
  });
  const active$ = computed((get) => {
    return get(activeState$);
  });
  return { active$, sync$, remove$, reset$ };
}

/** Track template nodes without publishing a new document on each keystroke. */
function createTemplateSelectionSignals(editor: Editor) {
  const nodes$ = state<readonly ProseMirrorNode[]>([]);
  const sync$ = command(({ get, set }) => {
    const nodes: ProseMirrorNode[] = [];
    editor.state.doc.descendants((node) => {
      if (node.type.name === INLINE_TEMPLATE_NODE_NAME) {
        nodes.push(node);
      }
    });
    const previous = get(nodes$);
    if (
      nodes.length !== previous.length ||
      nodes.some((node, index) => {
        return node !== previous[index];
      })
    ) {
      set(nodes$, nodes);
    }
  });
  const requests$ = computed((get) => {
    return get(nodes$).flatMap((node) => {
      const parsed = generationTemplateRequestSchema.safeParse(
        node.attrs.template,
      );
      return parsed.success ? [parsed.data] : [];
    });
  });
  return { requests$, sync$ };
}

function createActiveSuggestionRange<T>(
  editor: Editor,
  caretIndex$: State<number>,
  editorInteractionActiveState$: State<boolean>,
  input$: Computed<string>,
  findRange: (value: string, caretIndex: number) => T | null,
): Computed<T | null> {
  return computed((get) => {
    // Candidate replacement can change the text without moving the caret.
    get(input$);
    const caretIndex = get(caretIndex$);
    if (caretIndex < 0 || !get(editorInteractionActiveState$)) {
      return null;
    }
    const textblock = activeTextblock(editor);
    return textblock ? findRange(textblock.value, textblock.caretIndex) : null;
  });
}

function composingSlashRange({
  before,
  text,
}: ComposerCompositionQuery): SlashWorkflowRange | null {
  const value = before + text;
  const range = findActiveSlashWorkflowRange(value, value.length);
  if (range || !findActiveSlashWorkflowRange(before, before.length)) {
    return range;
  }
  // Pinyin IMEs can display syllable separators inside an uncommitted token.
  // Normalize only that preedit segment, preserving committed word boundaries
  // and the original offsets used to replace the slash token.
  const normalized =
    before + text.replace(/(?<=[a-z])[\u0020\u00a0'’]+(?=[a-z0-9])/giu, "");
  const normalizedRange = findActiveSlashWorkflowRange(
    normalized,
    normalized.length,
  );
  return normalizedRange ? { ...normalizedRange, end: value.length } : null;
}

function createActiveSlashRange(
  editor: Editor,
  caretIndex$: State<number>,
  interactionActive$: State<boolean>,
  input$: Computed<string>,
  compositionQuery$: State<ComposerCompositionQuery | null>,
): Computed<SlashWorkflowRange | null> {
  const editorRange$ = createActiveSuggestionRange(
    editor,
    caretIndex$,
    interactionActive$,
    input$,
    findActiveSlashWorkflowRange,
  );
  return computed((get) => {
    const composition = get(compositionQuery$);
    if (!composition) {
      return get(editorRange$);
    }
    if (get(caretIndex$) < 0 || !get(interactionActive$)) {
      return null;
    }
    return composingSlashRange(composition);
  });
}

function createTemplateSignals(editor: Editor) {
  const commands = { insertTemplate$: createInsertTemplateCommand(editor) };
  const legacy = createLegacyTemplateAttachmentControls(editor);
  const selection = createTemplateSelectionSignals(editor);
  return { commands, legacy, selection };
}

function createSelectedSuggestionIndex(
  selectedIndexState$: State<number | null>,
  activeSlashRange$: Computed<SlashWorkflowRange | null>,
) {
  return computed((get) => {
    const selectedIndex = get(selectedIndexState$);
    if (selectedIndex !== null) {
      return selectedIndex;
    }
    // Opening the overview only lists choices. A pointer or arrow key must
    // choose a row before it becomes active or opens a template preview.
    return get(activeSlashRange$)?.query === "" ? -1 : 0;
  });
}

function createSuggestionSelectionSignals(
  selectedIndexState$: State<number | null>,
  previewIndexState$: State<number | null>,
  activeSlashRange$: Computed<SlashWorkflowRange | null>,
) {
  return {
    selectedSuggestionIndex$: createSelectedSuggestionIndex(
      selectedIndexState$,
      activeSlashRange$,
    ),
    setSelectedSuggestionIndex$: command(({ set }, index: number) => {
      set(selectedIndexState$, index);
      set(previewIndexState$, null);
    }),
    // Keep pointer preview separate from keyboard selection so the panel can
    // tell which interaction drives its active row.
    previewSuggestionIndex$: computed((get) => {
      return get(previewIndexState$);
    }),
    previewSuggestion$: command(({ set }, index: number | null) => {
      set(previewIndexState$, index);
    }),
  };
}

export type SlashMenuSide = "start" | "end";

/**
 * Which half of the composer the slash token starts in, so a menu narrower
 * than the composer can sit above it. Start when it cannot be measured.
 */
function slashTokenSide(
  editor: Editor,
  range: SlashWorkflowRange,
): SlashMenuSide {
  const card = editor.view.dom.closest('[data-slot="chat-composer-card"]');
  if (!card) {
    return "start";
  }
  const tokenStart = Math.max(
    editor.state.selection.head - (range.end - range.start),
    0,
  );
  const { left } = editor.view.coordsAtPos(tokenStart);
  const rect = card.getBoundingClientRect();
  return left - rect.left > rect.width / 2 ? "end" : "start";
}

function createSlashMenuSideSignals(
  editor: Editor,
  activeSlashRange$: Computed<SlashWorkflowRange | null>,
) {
  // Measured when the menu mounts, for the token it opened for: editing the
  // token or reopening the menu measures again.
  const sideState$ = state<{
    readonly range: SlashWorkflowRange;
    readonly side: SlashMenuSide;
  } | null>(null);
  return {
    slashMenuSide$: computed((get): SlashMenuSide => {
      const range = get(activeSlashRange$);
      const measured = get(sideState$);
      return range !== null && measured?.range === range
        ? measured.side
        : "start";
    }),
    measureSlashMenuSide$: onRef(
      command(({ get, set }) => {
        const range = get(activeSlashRange$);
        if (range !== null) {
          set(sideState$, { range, side: slashTokenSide(editor, range) });
        }
      }),
    ),
  };
}

function createSlashExpansionSignals(
  editor: Editor,
  activeSlashRange$: Computed<SlashWorkflowRange | null>,
  suggestionMenu: ReturnType<typeof createSuggestionMenuBoundary>,
) {
  // Expansion belongs to one open slash interaction. Dismissing the menu or
  // editing its token produces a new range and restores the compact overview.
  const expansionState$ = state<{
    readonly range: SlashWorkflowRange;
    readonly height: number | null;
  } | null>(null);
  const expansion$ = computed((get) => {
    const range = get(activeSlashRange$);
    const expansion = get(expansionState$);
    return range !== null && expansion?.range === range ? expansion : null;
  });
  return {
    ...createSlashMenuSideSignals(editor, activeSlashRange$),
    recentWorkflowIds$: createRecentWorkflowIds(activeSlashRange$),
    slashWorkflowsExpanded$: computed((get) => {
      return get(expansion$) !== null;
    }),
    slashWorkflowsExpandedHeight$: computed((get) => {
      return get(expansion$)?.height ?? null;
    }),
    expandSlashWorkflows$: command(({ get, set }) => {
      // The show-more control leaves the DOM after activation. Return focus to
      // the editor, which owns suggestion keyboard navigation, before removing
      // it.
      editor.view.focus();
      const range = get(activeSlashRange$);
      // Measured before the revealed rows render: the menu keeps the height it
      // opened with rather than growing away from the composer.
      set(
        expansionState$,
        range === null ? null : { range, height: suggestionMenu.innerHeight() },
      );
    }),
  };
}

function createHasInput(
  editor: Editor,
  draft: DraftSignals,
  feedback: ComposerFeedbackModel,
  deviceChips$: State<readonly DeviceChip[]>,
) {
  const onlyComputer$ = computed((get) => {
    if (!get(deviceChips$).length) {
      return false;
    }
    get(draft.input$);
    return Boolean(isComputerOnly(editor.state.doc));
  });
  return computed((get) => {
    return (
      (get(draft.hasInput$) && !get(onlyComputer$)) ||
      get(draft.voiceClipIds$).length > 0 ||
      get(feedback.active$)
    );
  });
}

function referenceChips(
  socialChips$: State<readonly SocialImageChip[]>,
  deviceChips$: State<readonly DeviceChip[]>,
) {
  return {
    socialChips$: computed((get) => {
      return get(socialChips$);
    }),
    deviceChips$: computed((get) => {
      return get(deviceChips$);
    }),
  };
}

function createCloseSuggestionMenuCommand(
  editor: Editor,
  runtime: WorkflowComposerRuntime,
  editorInteractionActiveState$: State<boolean>,
  previewSuggestionIndexState$: State<number | null>,
  caretIndex$: State<number>,
) {
  return command(({ set }, restoreEditorFocus = false) => {
    if (restoreEditorFocus) {
      // Focus synchronously before dismissing the token, so the focus event
      // cannot reopen it on a later animation frame.
      editor.view.focus();
    }
    set(editorInteractionActiveState$, editor.isFocused);
    set(previewSuggestionIndexState$, null);
    set(caretIndex$, -1);
    runtime.suggestionQueryChange();
  });
}

function createInsertSlashTextCommand(
  clearSlashRange$: Command<void, []>,
  closeSuggestionMenu$: Command<void, [restoreEditorFocus?: boolean]>,
  insertText$: Command<void, [string]>,
) {
  return command(({ set }, value: string) => {
    set(clearSlashRange$);
    set(closeSuggestionMenu$);
    set(insertText$, value);
  });
}

export function createWorkflowComposerSignals(
  draft: DraftSignals,
  options: WorkflowComposerOptions = {},
  feedback: ComposerFeedbackModel = createComposerFeedbackModel(),
): WorkflowComposerSignals {
  const caretIndex$ = state(-1);
  const compositionQuery$ = state<ComposerCompositionQuery | null>(null);
  const editorInteractionActiveState$ = state(false);
  const suggestionMenu = createSuggestionMenuBoundary();
  const selectedSuggestionIndexState$ = state<number | null>(null);
  // A pointer preview is independent of keyboard selection. Null means the
  // preview follows the keyboard again, including when the menu reopens.
  const previewSuggestionIndexState$ = state<number | null>(null);
  const runtime = createWorkflowComposerRuntime(
    composerFeedbackPlaceholder(options.feedbackPlaceholder),
  );
  const compositionGate = createCompositionGate();
  const editor = createWorkflowEditor(runtime);
  const mountComposition$ = command(({ set }, signal: AbortSignal) => {
    mountCompositionListeners(
      editor,
      compositionGate,
      (query) => {
        set(compositionQuery$, query);
        // Preedit changes slash matching only. Mentions follow the editor document.
        runtime.slashQueryChange();
        set(selectedSuggestionIndexState$, null);
        set(previewSuggestionIndexState$, null);
      },
      signal,
    );
  });
  connectComposerFeedback(feedback, editor, runtime);
  const templates = createTemplateSignals(editor);
  const activeSlashRange$ = createActiveSlashRange(
    editor,
    caretIndex$,
    editorInteractionActiveState$,
    draft.input$,
    compositionQuery$,
  );
  const activeChatThreadSuggestionRange$ = createActiveSuggestionRange(
    editor,
    caretIndex$,
    editorInteractionActiveState$,
    draft.input$,
    findActiveChatThreadSuggestionRange,
  );
  const chatThreadSuggestions$ = createComposerChatThreadSuggestions(
    activeChatThreadSuggestionRange$,
  );
  const closeSuggestionMenu$ = createCloseSuggestionMenuCommand(
    editor,
    runtime,
    editorInteractionActiveState$,
    previewSuggestionIndexState$,
    caretIndex$,
  );
  const focus$ = command(() => {
    editor.commands.focus("end");
  });
  const socialChips$ = state<readonly SocialImageChip[]>([]);
  const deviceChips$ = state<readonly DeviceChip[]>([]);
  const setContainerRef$ = createMountEditorCommand({
    socialChips$,
    deviceChips$,
    editor,
    draft,
    runtime,
    legacyTemplateAttachment: templates.legacy,
    templateSelection: templates.selection,
    caretIndex$,
    mountComposition$,
    editorInteractionActiveState$,
    suggestionMenu,
    selectedSuggestionIndexState$,
    previewSuggestionIndexState$,
    feedback,
    compositionGate,
    workflowNames: createComposerWorkflowNames(editor, draft.input$),
    activeSlashRange$,
    autoFocus: options.autoFocus ?? false,
    onMentionQueryChange$: options.onMentionQueryChange$,
  });
  const suggestionInsertionCommands = createSuggestionInsertionCommands(
    editor,
    activeSlashRange$,
    activeChatThreadSuggestionRange$,
  );
  const textCommands = createInsertTextCommands(editor);
  const insertUserMessage$ = createInsertUserMessageCommand(editor, draft);
  const readInputForSubmission$ = createReadInputForSubmissionCommand(
    editor,
    compositionGate,
  );
  return {
    editor,
    setContainerRef$,
    focus$,
    hasInput$: createHasInput(editor, draft, feedback, deviceChips$),
    hasTemplateAttachment$: templates.legacy.active$,
    ...referenceChips(socialChips$, deviceChips$),
    templateRequests$: templates.selection.requests$,
    activeSlashRange$,
    activeChatThreadSuggestionRange$,
    chatThreadSuggestions$,
    reloadWorkflows$: reloadMountedComposerWorkflows$,
    ...createSuggestionSelectionSignals(
      selectedSuggestionIndexState$,
      previewSuggestionIndexState$,
      activeSlashRange$,
    ),
    ...createSlashExpansionSignals(editor, activeSlashRange$, suggestionMenu),
    closeSuggestionMenu$,
    ...createSuggestionMenuRefs(editor, suggestionMenu.ref$),
    ...suggestionInsertionCommands,
    insertSlashText$: createInsertSlashTextCommand(
      suggestionInsertionCommands.clearSlashRange$,
      closeSuggestionMenu$,
      textCommands.insertText$,
    ),
    ...textCommands,
    ...templates.commands,
    insertUserMessage$,
    readInputForSubmission$,
    feedback: feedback.signals,
  };
}
