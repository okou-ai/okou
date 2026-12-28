import type { SocialFormat } from "@okouai/core/social-image-templates";
import type { PresentationOutputFormat } from "@okouai/core/presentation-output-format";
import { command, computed, state } from "ccstate";
import { FREE_PRESENTATION_SLIDE_LIMIT } from "@okouai/core/presentation-generation-instructions";
import { isUserPresentationTemplateId } from "@okouai/core/presentation-template-selection";
import { builtinTemplateCatalog$ } from "../external/builtin-template-catalog.ts";
import type { WorkflowComposerSignals } from "./tiptap-workflow-composer.ts";
import type { ComposerUiSignalGroups } from "./chat-composer.ts";
import { resetSignal } from "../utils.ts";
import { isFreeBillingPlan$ } from "./billing.ts";
import { openSettingsBillingPlansDialog$ } from "./settings/settings-dialog.ts";
import { updateUserPreference$ } from "./settings/user-preferences.ts";
import {
  rememberPresentationCheckout$,
  takePresentationCheckoutReturn$,
} from "./presentation-checkout-return.ts";

const COMPOSER_CREATE_MODES = ["presentation", "document", "image"] as const;

export const PRESENTATION_SLIDE_COUNTS = [
  "auto",
  "4-8",
  "8-12",
  "12-16",
  "16-20",
  "20-24",
] as const;

export type PresentationSlideCount = (typeof PRESENTATION_SLIDE_COUNTS)[number];

export function presentationSlideCountRequiresPaidPlan(
  slideCount: PresentationSlideCount,
): boolean {
  return (
    slideCount !== "auto" &&
    Number(slideCount.split("-").at(-1)) > FREE_PRESENTATION_SLIDE_LIMIT
  );
}

export type ComposerCreateMode = (typeof COMPOSER_CREATE_MODES)[number];

function createPresentationSlideCountSignals() {
  const internalPresentationSlideCount$ = state<PresentationSlideCount | null>(
    null,
  );
  const resetSelection$ = resetSignal();
  const presentationSlideCount$ = computed((get) => {
    return get(internalPresentationSlideCount$);
  });
  const setPresentationSlideCount$ = command(
    ({ set }, slideCount: PresentationSlideCount | null) => {
      set(resetSelection$);
      set(internalPresentationSlideCount$, slideCount);
    },
  );
  const selectPresentationSlideCount$ = command(
    async (
      { get, set },
      slideCount: PresentationSlideCount | null,
      pageSignal: AbortSignal,
    ) => {
      const signal = set(resetSelection$, pageSignal);
      if (
        slideCount !== null &&
        presentationSlideCountRequiresPaidPlan(slideCount)
      ) {
        const locked = await get(isFreeBillingPlan$);
        signal.throwIfAborted();
        if (locked) {
          const openPlans = set(
            openSettingsBillingPlansDialog$,
            { entryPoint: "presentation_slide_count", slideCount },
            pageSignal,
          );
          set(rememberPresentationCheckout$, get(presentationSlideCount$));
          await openPlans;
          return;
        }
      }
      set(internalPresentationSlideCount$, slideCount);
    },
  );
  return {
    presentationSlideCount$,
    setPresentationSlideCount$,
    selectPresentationSlideCount$,
  };
}

function createImageSizeSignals() {
  const imageSize$ = state<SocialFormat | null>(null);
  const imagePlatform$ = state<SocialFormat["platform"]>("Instagram");
  return {
    imageSize$: computed((get) => {
      return get(imageSize$);
    }),
    imagePlatform$: computed((get) => {
      return get(imagePlatform$);
    }),
    selectImageSize$: command(({ set }, size: SocialFormat | null) => {
      set(imageSize$, size);
    }),
    selectImagePlatform$: command(
      ({ set }, platform: SocialFormat["platform"]) => {
        set(imagePlatform$, platform);
      },
    ),
  };
}

export function createComposerCreateSignals(
  composer: WorkflowComposerSignals,
  ui: ComposerUiSignalGroups,
) {
  const internalMode$ = state<ComposerCreateMode | null>(null);
  const internalPresentationFormat$ = state<PresentationOutputFormat | null>(
    null,
  );
  const presentationFormat$ = computed((get) => {
    return get(internalPresentationFormat$);
  });
  const presentationFormatLockedToHtml$ = computed(async (get) => {
    const builtInPresentationTemplateIds = get(
      composer.templateRequests$,
    ).flatMap((template) => {
      return template.type === "presentation" &&
        !isUserPresentationTemplateId(template.selection.templateId)
        ? [template.selection.templateId]
        : [];
    });
    if (builtInPresentationTemplateIds.length === 0) {
      return false;
    }
    const catalog = await get(builtinTemplateCatalog$);
    return builtInPresentationTemplateIds.some((templateId) => {
      const supported =
        catalog.findPresentationByTemplateId(templateId)?.supportedFormats;
      return supported !== undefined && !supported.includes("pptx");
    });
  });
  const selectPresentationFormat$ = command(
    async ({ set }, format: PresentationOutputFormat, signal: AbortSignal) => {
      set(internalPresentationFormat$, format);
      await set(updateUserPreference$, { presentationFormat: format }, signal);
    },
  );
  const image = createImageSizeSignals();
  const slideCount = createPresentationSlideCountSignals();
  const mode$ = computed((get) => {
    return get(internalMode$);
  });
  const setMode$ = command(
    ({ set }, mode: ComposerCreateMode | null, focus = true) => {
      set(internalMode$, mode);
      set(composer.closeSuggestionMenu$);
      set(ui.model.setModelPickerOpen$, false);
      if (mode !== "image") {
        set(image.selectImageSize$, null);
      }
      if (mode !== "presentation") {
        set(internalPresentationFormat$, null);
        set(slideCount.setPresentationSlideCount$, null);
      }
      if (focus) {
        set(composer.focus$);
      }
    },
  );
  const selectCommand$ = command(({ set }, mode: ComposerCreateMode) => {
    set(composer.clearSlashRange$);
    set(setMode$, mode);
  });
  const restoreCheckout$ = command(({ set }, forwardComposer: boolean) => {
    if (forwardComposer) {
      return;
    }
    const previous = set(takePresentationCheckoutReturn$);
    if (previous === undefined) {
      return;
    }
    set(setMode$, "presentation", false);
    set(
      slideCount.setPresentationSlideCount$,
      PRESENTATION_SLIDE_COUNTS.find((value) => {
        return value === previous;
      }) ?? null,
    );
  });
  return {
    mode$,
    ...image,
    restoreCheckout$,
    setMode$,
    selectCommand$,
    presentationFormat$,
    presentationFormatLockedToHtml$,
    selectPresentationFormat$,
    ...slideCount,
  };
}

export type ComposerCreateSignals = ReturnType<
  typeof createComposerCreateSignals
>;
