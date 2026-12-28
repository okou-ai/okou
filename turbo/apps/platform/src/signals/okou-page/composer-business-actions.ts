import { command, type Command } from "ccstate";
import type {
  UserMessageDocument,
  GenerationTemplateRequest,
} from "@okouai/api-contracts/contracts/chat-threads";
import { formatUserPresentationTemplateId } from "@okouai/core/presentation-template-selection";
import type {
  ChatAttachment,
  DraftSignals,
  RestorableAttachment,
} from "./chat-draft.ts";
import { MAX_ATTACHMENT_UPLOAD_BYTES } from "@okouai/core/upload-limits";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
import { pastedTextFile$ } from "../pasted-text.ts";
import { ROUTES } from "../route-paths.ts";
import { detachedNavigateTo$ } from "../route.ts";
import type { ComposerSignals } from "./composer-signals.ts";
import type {
  ComposerTask,
  ComposerTaskChipsSignals,
} from "./composer-task-chips.ts";
import type {
  ComposerTemplateAttachment,
  WorkflowComposerSignals,
} from "./tiptap-workflow-composer.ts";
import type {
  ComposerImagePreview,
  ComposerUiSignalGroups,
} from "./chat-composer.ts";
import { loadCustomTemplateCatalog$ } from "./custom-template-library.ts";

import { withCleanup } from "../utils.ts";

export function createComposerTemplateSelection(
  taskChips: ComposerTaskChipsSignals,
  templates: ComposerUiSignalGroups["template"],
  saveDraft$: Command<Promise<void>, [AbortSignal]>,
) {
  return command(
    async (
      { set },
      value: GenerationTemplateRequest,
      builtInAttachment: ComposerTemplateAttachment | undefined,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      let attachment = builtInAttachment;
      let type: GenerationTemplateRequest["type"] = value.type;
      if (!attachment && value.type === "custom") {
        const catalog = await set(loadCustomTemplateCatalog$, signal);
        const template = catalog.find((entry) => {
          return entry.id === value.selection.userTemplateId;
        });
        if (template) {
          type = template.kind;
          attachment = {
            type: "custom",
            title: template.title,
            category:
              template.kind === "presentation" ? "slides" : template.kind,
            ...(template.coverUrl === null || template.kind === "document"
              ? {}
              : { previewImageUrl: template.coverUrl }),
          };
        }
      } else if (!attachment && value.type === "presentation") {
        const catalog = await set(
          templates.loadImportedPresentationTemplates$,
          signal,
        );
        const template = catalog.find((entry) => {
          return (
            formatUserPresentationTemplateId(entry.id) ===
            value.selection.templateId
          );
        });
        if (template) {
          attachment = {
            type: "presentation",
            title: template.title,
            category: "slides",
            ...(template.coverUrl === null
              ? {}
              : { previewImageUrl: template.coverUrl }),
          };
        }
      }
      signal.throwIfAborted();
      if (!attachment) {
        return;
      }
      set(taskChips.selectTemplate$, value, attachment, type);
      await set(saveDraft$, signal);
    },
  );
}

export function createComposerTemplatePreviewConfirmation({
  editor,
  taskChips,
  templates,
  selectTemplateAndSave$,
}: {
  readonly editor: WorkflowComposerSignals["editor"];
  readonly taskChips: ComposerTaskChipsSignals;
  readonly templates: ComposerUiSignalGroups["template"];
  readonly selectTemplateAndSave$: ReturnType<
    typeof createComposerTemplateSelection
  >;
}) {
  const confirmImageTemplatePreview$ = command(
    async ({ set }, image: ComposerImagePreview, signal: AbortSignal) => {
      set(templates.setTemplatePreviewFinalFocus$, editor.view.dom);
      set(templates.closeTemplatePreview$);
      await set(taskChips.insertTemplateAndSave$, image, signal);
    },
  );
  const confirmTemplatePreviewSelection$ = command(
    async (
      { set },
      value: GenerationTemplateRequest,
      builtInAttachment: ComposerTemplateAttachment | undefined,
      signal: AbortSignal,
    ) => {
      set(templates.setTemplatePreviewFinalFocus$, editor.view.dom);
      const selecting = set(
        selectTemplateAndSave$,
        value,
        builtInAttachment,
        signal,
      );
      set(templates.closeTemplatePreview$);
      await selecting;
    },
  );
  const confirmWebsiteTemplatePreview$ = command(
    async (
      { set },
      confirmation:
        | {
            readonly kind: "template";
            readonly selection: {
              readonly template: GenerationTemplateRequest;
              readonly attachment: ComposerTemplateAttachment;
            };
          }
        | {
            readonly kind: "example";
            readonly selection: {
              readonly template: GenerationTemplateRequest;
              readonly attachment: ComposerTemplateAttachment;
            } | null;
            readonly prompt: string;
            readonly fromPage: boolean;
          },
      signal: AbortSignal,
    ) => {
      set(templates.setTemplatePreviewFinalFocus$, editor.view.dom);
      set(templates.closeTemplatePreview$);
      if (confirmation.kind === "template") {
        await set(
          taskChips.insertTemplateAndSave$,
          confirmation.selection,
          signal,
        );
      } else {
        await set(
          taskChips.websiteExamples.choose$,
          confirmation.selection,
          confirmation.prompt,
          confirmation.fromPage,
          signal,
        );
      }
    },
  );
  return {
    confirmImageTemplatePreview$,
    confirmTemplatePreviewSelection$,
    confirmWebsiteTemplatePreview$,
  };
}

export const leaveSlash$ = command(
  ({ set }, composer: ComposerSignals, restoreEditorFocus?: boolean) => {
    set(composer.suggestion.clearSlashRange$);
    set(composer.suggestion.closeSuggestionMenu$, restoreEditorFocus);
  },
);

export const startCreationFromSlash$ = command(
  async (
    { set },
    composer: ComposerSignals,
    task: ComposerTask,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    set(leaveSlash$, composer, true);
    await set(composer.taskChips.home.openCapability$, task, signal);
  },
);

export const manageWorkflowsFromSlash$ = command(
  ({ set }, composer: ComposerSignals) => {
    // Leave the draft as typed. Navigation cancels its debounced save.
    set(composer.suggestion.closeSuggestionMenu$);
    set(detachedNavigateTo$, ROUTES.workflows);
  },
);

type FileTransfer =
  | { kind: "select" | "drop"; files: readonly File[] }
  | { kind: "paste"; files: readonly File[]; text: string };

function allowUpload(file: File) {
  if (file.size <= MAX_ATTACHMENT_UPLOAD_BYTES) {
    return true;
  }
  toast.error(
    i18n.t(
      ($) => {
        return $.chat.attachments.fileTooLarge;
      },
      { filename: file.name },
    ),
  );
  return false;
}

function createFileTransferCommand(
  draft: DraftSignals,
  editor: WorkflowComposerSignals,
  saveDraft$: Command<Promise<void>, [AbortSignal]>,
) {
  // A synchronous decision lets the DOM preserve native paste and selection
  // when the text is short or cannot be attached.
  return command(
    (
      { set },
      transfer: FileTransfer,
      rootSignal: AbortSignal,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      let files = transfer.files;
      let text = "";
      if (transfer.kind === "drop") {
        set(draft.setDragOver$, false);
      }
      if (transfer.kind === "paste") {
        if (files.length === 0) {
          const file = set(pastedTextFile$, transfer.text, false);
          if (!file) {
            return;
          }
          files = [file];
        } else {
          text = transfer.text;
        }
      }
      if (text) {
        set(editor.insertPromptMarkdown$, text);
      }
      const uploads = files.filter(allowUpload).map((file) => {
        return set(draft.uploadAttachment$, file, rootSignal);
      });
      if (uploads.length === 0 && !text) {
        return;
      }
      // Upload commands insert the chips synchronously. Start one view-owned
      // save for the batch, while each upload keeps its existing root lifetime.
      return Promise.all([...uploads, set(saveDraft$, signal)]);
    },
  );
}

export function createComposerDraftActions(
  draft: DraftSignals,
  editor: WorkflowComposerSignals,
  saveDraft$: Command<Promise<void>, [AbortSignal]>,
) {
  const restorePastedAttachments$ = command(
    async (
      { set },
      attachments: RestorableAttachment[],
      signal: AbortSignal,
    ): Promise<void> => {
      // Insert the placeholders immediately, then persist the reconciled result.
      // In particular, never leave an unavailable pasted attachment in storage.
      // eslint-disable-next-line ccstate/no-with-cleanup -- Legacy 20261022: existing withCleanup only; do not add new usages.
      await withCleanup(
        set(draft.restoreAttachments$, attachments, signal),
        () => {
          // A failed availability read must not lose the text or other draft input
          // already inserted by the paste. Navigation is cancellation, not a new
          // persistence owner: never start a save on an aborted page.
          if (!signal.aborted) {
            return set(saveDraft$, signal);
          }
          return undefined;
        },
      );
    },
  );
  const pasteMessage$ = command(
    async (
      { set },
      payload: {
        append?: boolean;
        userMessage: UserMessageDocument | undefined;
        text: string | undefined;
        attachments: RestorableAttachment[];
      },
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      if (payload.append) {
        set(editor.focus$);
        if (!editor.editor.isEmpty && (payload.text || payload.userMessage)) {
          editor.editor.commands.splitBlock();
        }
      }
      if (payload.userMessage) {
        set(editor.insertUserMessage$, payload.userMessage);
      } else if (payload.text) {
        set(editor.insertPromptMarkdown$, payload.text);
      }
      if (payload.attachments.length > 0) {
        await set(restorePastedAttachments$, payload.attachments, signal);
        return;
      }
      await set(saveDraft$, signal);
    },
  );
  const retryAttachment$ = command(
    async (
      { get, set },
      attachment: ChatAttachment,
      rootSignal: AbortSignal,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      if (
        !attachment.recovery ||
        !get(draft.attachments$).includes(attachment)
      ) {
        return;
      }
      await Promise.all([
        set(attachment.recovery.retry$, rootSignal),
        set(saveDraft$, signal),
      ]);
    },
  );
  const removeAttachment$ = command(
    async ({ set }, attachment: ChatAttachment, signal: AbortSignal) => {
      signal.throwIfAborted();
      set(draft.removeAttachment$, attachment);
      await set(saveDraft$, signal);
    },
  );
  const clearVoiceClips$ = command(async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(draft.clearVoiceClips$);
    await set(saveDraft$, signal);
  });
  return {
    pasteMessage$,
    transferFiles$: createFileTransferCommand(draft, editor, saveDraft$),
    retryAttachment$,
    removeAttachment$,
    clearVoiceClips$,
  };
}
