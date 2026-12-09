import type { BuiltinDocumentTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import { createDocumentTemplateSignals } from "./document-template-preview.ts";
import { command, computed, state } from "ccstate";
import { onRef } from "../utils.ts";
import {
  createPresentationTemplatePreviewSignals,
  type SelectTemplatePreview,
} from "./presentation-template-preview.ts";
import { createImportedPresentationTemplateSignals } from "./presentation-template-library.ts";
import {
  cancelDeleteCustomTemplate$,
  closeCustomTemplate$,
  deleteCustomTemplate$ as deleteCustomTemplateRecord$,
  openCustomTemplate$,
} from "./custom-template-library.ts";

export interface ComposerWebsitePreview {
  readonly title: string;
  readonly previewImageUrl: string;
  readonly previewUrl: string;
  /** Present when the preview can start an editable example brief. */
  readonly example?: { readonly prompt: string; readonly description: string };
}

function createBasicComposerUiSignals() {
  const internalModelPickerOpen$ = state(false);
  const modelPickerOpen$ = computed((get) => {
    return get(internalModelPickerOpen$);
  });
  const setModelPickerOpen$ = command(({ set }, open: boolean) => {
    set(internalModelPickerOpen$, open);
  });
  return { modelPickerOpen$, setModelPickerOpen$ };
}

function createTemplatePreviewReturnFocusSignals() {
  const trigger$ = state<HTMLElement | null>(null);
  const shelf$ = state<HTMLElement | null>(null);
  const capture$ = command(({ set }) => {
    const active = document.activeElement;
    const trigger = active instanceof HTMLElement ? active : null;
    set(trigger$, trigger);
    set(shelf$, trigger?.closest<HTMLElement>("[data-rail-root]") ?? null);
  });
  const setFinalFocus$ = command(({ set }, target: HTMLElement) => {
    set(trigger$, target);
  });
  const finalFocus$ = command(({ get }) => {
    const trigger = get(trigger$);
    if (trigger?.isConnected) {
      return trigger;
    }
    // Deleting a custom template removes its Eye. Restore a surviving shelf
    // control rather than leaving focus on the page body.
    const shelf = get(shelf$);
    return shelf?.isConnected
      ? shelf.querySelector<HTMLElement>(
          'input[type="file"]:not(:disabled), button:not(:disabled)',
        )
      : null;
  });
  return { capture$, setFinalFocus$, finalFocus$ };
}

type TemplatePreviewKind = "presentation" | "document" | "website" | "custom";

function createTemplatePreviewSignals(
  presentation: ReturnType<typeof createPresentationTemplatePreviewSignals>,
  document: ReturnType<typeof createDocumentTemplateSignals>,
) {
  const focus = createTemplatePreviewReturnFocusSignals();
  const kind$ = state<TemplatePreviewKind | null>(null);
  const open$ = state(false);
  const templatePreviewKind$ = computed((get) => {
    return get(kind$);
  });
  const templatePreviewMounted$ = computed((get) => {
    return get(kind$) !== null;
  });
  const templatePreviewOpen$ = computed((get) => {
    return get(open$);
  });
  const websiteItem$ = state<ComposerWebsitePreview | null>(null);
  const websiteLoaded$ = state(false);
  const websiteTemplatePreviewItem$ = computed((get) => {
    return get(websiteItem$);
  });
  const websiteTemplatePreviewLoaded$ = computed((get) => {
    return get(websiteLoaded$);
  });
  const markWebsiteTemplatePreviewLoaded$ = command(({ set }) => {
    set(websiteLoaded$, true);
  });
  const openWebsiteTemplatePreview$ = command(
    ({ set }, item: ComposerWebsitePreview) => {
      set(websiteItem$, item);
      set(websiteLoaded$, false);
    },
  );
  const clearContent$ = command(({ set }) => {
    set(presentation.clearPresentationTemplatePreviews$);
    set(document.closeDocumentPreview$);
    set(closeCustomTemplate$);
    set(cancelDeleteCustomTemplate$);
    set(websiteItem$, null);
    set(websiteLoaded$, false);
  });
  const openTemplatePreview$ = command(({ set }, kind: TemplatePreviewKind) => {
    // Capture before a detail's mounted ref moves focus away from its Eye.
    set(focus.capture$);
    set(clearContent$);
    set(kind$, kind);
    set(open$, true);
  });
  const closeTemplatePreview$ = command(({ set }) => {
    set(open$, false);
  });
  // Escape inside a cross-origin example cannot bubble to the dialog.
  const websiteExampleFrameRef$ = onRef<HTMLIFrameElement>(
    command(({ get, set }, frame: HTMLIFrameElement, signal: AbortSignal) => {
      const item = get(websiteItem$);
      if (!item?.example) {
        return;
      }
      const origin = new URL(item.previewUrl).origin;
      window.addEventListener(
        "message",
        (event: MessageEvent<unknown>) => {
          if (
            event.source === frame.contentWindow &&
            event.origin === origin &&
            event.data === "okou:close-website-example"
          ) {
            set(closeTemplatePreview$);
          }
        },
        { signal },
      );
    }),
  );
  const completeTemplatePreviewClose$ = command(({ get, set }) => {
    if (get(open$)) {
      return;
    }
    // The real detail dialog owns exit completion; keep its content mounted
    // until then, including when it was opened without any gallery behind it.
    set(clearContent$);
    set(kind$, null);
  });
  const deleteCustomTemplate$ = command(
    async ({ set }, templateId: string, signal: AbortSignal) => {
      await set(deleteCustomTemplateRecord$, templateId, signal);
      signal.throwIfAborted();
      set(closeTemplatePreview$);
    },
  );
  const focusTemplatePreviewRef$ = onRef<HTMLDivElement>(
    command((_, element: HTMLDivElement) => {
      element.focus({ preventScroll: true });
    }),
  );
  return {
    templatePreviewKind$,
    templatePreviewMounted$,
    templatePreviewOpen$,
    openTemplatePreview$,
    closeTemplatePreview$,
    completeTemplatePreviewClose$,
    templatePreviewFinalFocus$: focus.finalFocus$,
    setTemplatePreviewFinalFocus$: focus.setFinalFocus$,
    focusTemplatePreviewRef$,
    deleteCustomTemplate$,
    websiteExampleFrameRef$,
    websiteTemplatePreviewItem$,
    websiteTemplatePreviewLoaded$,
    markWebsiteTemplatePreviewLoaded$,
    openWebsiteTemplatePreview$,
  };
}

function createPresentationTemplateThemeSignals() {
  const themes$ = state<Readonly<Record<string, string>>>({});
  return {
    presentationTemplateThemeIdBySlug$: computed((get) => {
      return get(themes$);
    }),
    setPresentationTemplateTheme$: command(
      ({ get, set }, slug: string, themeId: string) => {
        set(themes$, { ...get(themes$), [slug]: themeId });
      },
    ),
  };
}

export function createComposerUiSignals() {
  const internalAddMenuRestoreFocus$ = state(true);
  const splitMenuRow$ = state<HTMLDivElement | null>(null);
  const splitMenuRowRef$ = onRef<HTMLDivElement>(
    command(({ set }, element, signal) => {
      set(splitMenuRow$, element);
      signal.addEventListener(
        "abort",
        () => {
          set(splitMenuRow$, null);
        },
        { once: true },
      );
    }),
  );
  const restoreFocus$ = command(({ get }) => {
    return get(internalAddMenuRestoreFocus$);
  });
  const setRestoreFocus$ = command(({ set }, restoreFocus: boolean) => {
    set(internalAddMenuRestoreFocus$, restoreFocus);
  });
  const presentation = createPresentationTemplatePreviewSignals();
  const document = createDocumentTemplateSignals();
  return {
    model: createBasicComposerUiSignals(),
    addMenu: {
      restoreFocus$,
      setRestoreFocus$,
      splitMenuRow$,
      splitMenuRowRef$,
    },
    template: {
      ...createTemplatePreviewSignals(presentation, document),
      ...document,
      ...presentation,
      ...createPresentationTemplateThemeSignals(),
      ...createImportedPresentationTemplateSignals(),
    },
  };
}

export type ComposerUiSignalGroups = ReturnType<typeof createComposerUiSignals>;

type TemplateRecommendationPreview =
  | {
      readonly type: "presentation";
      readonly selection: SelectTemplatePreview;
    }
  | {
      readonly type: "document";
      readonly item: BuiltinDocumentTemplateItem;
    }
  | {
      readonly type: "website";
      readonly item: ComposerWebsitePreview;
    }
  | {
      readonly type: "custom";
      readonly kind: "presentation" | "document";
      readonly templateId: string;
    };

export function createTemplateRecommendationPreviewCommand(
  template: ComposerUiSignalGroups["template"],
) {
  return command(({ set }, preview: TemplateRecommendationPreview) => {
    set(template.openTemplatePreview$, preview.type);
    switch (preview.type) {
      case "presentation": {
        set(template.openPresentationTemplate$, preview.selection);
        break;
      }
      case "document": {
        set(template.openDocumentPreview$, preview.item);
        break;
      }
      case "website": {
        set(template.openWebsiteTemplatePreview$, preview.item);
        break;
      }
      case "custom": {
        set(openCustomTemplate$, {
          templateId: preview.templateId,
          kind: preview.kind,
        });
        break;
      }
    }
  });
}
