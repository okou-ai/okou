import { createAmbientPreview } from "./ambient-preview.ts";
import { stopAllAmbientClips$ } from "./website-motion-preview.ts";
import type {
  BuiltinDocumentTemplateItem,
  BuiltinWebsiteTemplateItem,
} from "@okouai/api-contracts/contracts/builtin-templates";
import { createDocumentTemplateSignals } from "./document-template-preview.ts";
import { command, computed, state } from "ccstate";
import { record, string } from "zod";
import { presentationColorThemeSync$ } from "../external/feature-switch.ts";
import { localStorageSignals } from "../external/local-storage.ts";
import { jsonParseOr, onRef } from "../utils.ts";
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

import type { GenerationTemplateRequest } from "@okouai/api-contracts/contracts/chat-threads";
import type { ComposerTemplateAttachment } from "./tiptap-workflow-composer.ts";

type SwipePoint = Pick<Touch, "identifier" | "clientX" | "clientY">;

export interface ComposerImagePreview {
  readonly pages?: readonly string[] | undefined;
  readonly url: string | null;
  readonly template: GenerationTemplateRequest;
  readonly attachment: ComposerTemplateAttachment;
}

export interface ComposerHolidayWebsitePreview {
  readonly title: string;
  readonly previewUrl: string;
  readonly previewImageUrl: string;
  readonly examplePrompt: string;
  readonly referencePrompt: string;
  readonly iframeAllow?: string;
  readonly fromPage?: boolean;
}

export type ComposerWebsitePreview =
  | (BuiltinWebsiteTemplateItem & {
      readonly examplePrompt?: string;
      readonly fromPage?: boolean;
    })
  | ComposerHolidayWebsitePreview;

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
    set(
      shelf$,
      trigger?.closest<HTMLElement>(
        "[data-rail-root], [data-slot=template-page-grid]",
      ) ?? null,
    );
  });
  const setFinalFocus$ = command(({ set }, target: HTMLElement) => {
    set(trigger$, target);
  });
  const finalFocus$ = command(({ get }) => {
    const trigger = get(trigger$);
    if (trigger?.isConnected) {
      return trigger;
    }
    // Deleting a custom template removes its Eye, or its cover on the template
    // page. Restore a surviving shelf control rather than leaving focus on the
    // page body.
    const shelf = get(shelf$);
    return shelf?.isConnected
      ? shelf.querySelector<HTMLElement>(
          'input[type="file"]:not(:disabled), button:not(:disabled)',
        )
      : null;
  });
  return { capture$, setFinalFocus$, finalFocus$ };
}

function createImageTemplatePreviewSignals() {
  const imagePreview$ = state<ComposerImagePreview | null>(null);
  const imagePage$ = state(0);
  const swipeStart$ = state<SwipePoint | null>(null);
  const openImageTemplatePreview$ = command(
    ({ set }, image: ComposerImagePreview) => {
      set(imagePage$, 0);
      set(imagePreview$, image);
    },
  );
  const selectImagePage$ = command(({ set }, page: number) => {
    set(imagePage$, page);
  });
  const beginImageSwipe$ = command(({ set }, start: SwipePoint | null) => {
    set(swipeStart$, start);
  });
  const swipeImagePage$ = command(({ get, set }, end: SwipePoint | null) => {
    const start = get(swipeStart$);
    set(swipeStart$, null);
    const pages = get(imagePreview$)?.pages;
    if (!start || !end || !pages || start.identifier !== end.identifier) {
      return;
    }
    const dx = end.clientX - start.clientX;
    const dy = end.clientY - start.clientY;
    if (Math.abs(dx) > Math.max(36, Math.abs(dy) * 1.5)) {
      set(
        imagePage$,
        Math.max(
          0,
          Math.min(pages.length - 1, get(imagePage$) + (dx < 0 ? 1 : -1)),
        ),
      );
    }
  });
  const clearImagePreview$ = command(({ set }) => {
    set(imagePreview$, null);
    set(swipeStart$, null);
  });
  return {
    imagePreview$: computed((get) => {
      return get(imagePreview$);
    }),
    imagePage$: computed((get) => {
      return get(imagePage$);
    }),
    openImageTemplatePreview$,
    selectImagePage$,
    beginImageSwipe$,
    swipeImagePage$,
    clearImagePreview$,
  };
}

type TemplatePreviewKind =
  "image" | "presentation" | "document" | "website" | "custom";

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
  const { clearImagePreview$, ...image } = createImageTemplatePreviewSignals();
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
    set(clearImagePreview$);
    set(websiteItem$, null);
    set(websiteLoaded$, false);
  });
  const openTemplatePreview$ = command(({ set }, kind: TemplatePreviewKind) => {
    // Capture before a detail's mounted ref moves focus away from its Eye.
    set(focus.capture$);
    set(stopAllAmbientClips$);
    set(clearContent$);
    set(kind$, kind);
    set(open$, true);
  });
  const closeTemplatePreview$ = command(({ set }) => {
    set(open$, false);
  });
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
    ambient: createAmbientPreview(closeTemplatePreview$),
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
    ...image,
    websiteTemplatePreviewItem$,
    websiteTemplatePreviewLoaded$,
    markWebsiteTemplatePreviewLoaded$,
    openWebsiteTemplatePreview$,
  };
}

const presentationTemplateThemesSchema = record(string(), string());
const EMPTY_PRESENTATION_TEMPLATE_THEMES: Readonly<Record<string, string>> =
  Object.freeze({});
const presentationTemplateThemesStorage = localStorageSignals(
  "presentation-template-themes",
);

function readPresentationTemplateThemes(
  raw: string | null,
): Readonly<Record<string, string>> {
  if (!raw) {
    return EMPTY_PRESENTATION_TEMPLATE_THEMES;
  }
  const parsed = presentationTemplateThemesSchema.safeParse(
    jsonParseOr<unknown>(raw, null),
  );
  return parsed.success ? parsed.data : EMPTY_PRESENTATION_TEMPLATE_THEMES;
}

function createPresentationTemplateThemeSignals() {
  const sessionThemes$ = state<Readonly<Record<string, string>>>({});
  const presentationTemplateThemeIdBySlug$ = computed((get) => {
    if (!get(presentationColorThemeSync$)) {
      return get(sessionThemes$);
    }
    return readPresentationTemplateThemes(
      get(presentationTemplateThemesStorage.get$),
    );
  });
  const setPresentationTemplateTheme$ = command(
    ({ get, set }, slug: string, themeId: string) => {
      if (!get(presentationColorThemeSync$)) {
        if (get(sessionThemes$)[slug] === themeId) {
          return;
        }
        set(sessionThemes$, { ...get(sessionThemes$), [slug]: themeId });
        return;
      }
      const current = readPresentationTemplateThemes(
        set(presentationTemplateThemesStorage.readFresh$),
      );
      if (
        current[slug] === themeId &&
        get(presentationTemplateThemeIdBySlug$)[slug] === themeId
      ) {
        return;
      }
      set(
        presentationTemplateThemesStorage.set$,
        JSON.stringify({ ...current, [slug]: themeId }),
      );
    },
  );
  return {
    presentationTemplateThemeIdBySlug$,
    setPresentationTemplateTheme$,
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
      splitMenuRow$: computed((get) => {
        return get(splitMenuRow$);
      }),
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
  | { readonly type: "image"; readonly item: ComposerImagePreview }
  | {
      readonly type: "presentation";
      readonly select: (
        themeIdBySlug: Readonly<Record<string, string>>,
      ) => SelectTemplatePreview;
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
  return command(({ get, set }, preview: TemplateRecommendationPreview) => {
    set(template.openTemplatePreview$, preview.type);
    switch (preview.type) {
      case "image": {
        set(template.openImageTemplatePreview$, preview.item);
        break;
      }
      case "presentation": {
        set(
          template.openPresentationTemplate$,
          preview.select(get(template.presentationTemplateThemeIdBySlug$)),
        );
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
