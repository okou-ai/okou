import { command, computed, state } from "ccstate";
import type { PresentationOutputFormat } from "@okouai/core/presentation-output-format";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { FREE_PRESENTATION_SLIDE_LIMIT } from "@okouai/core/presentation-generation-instructions";
import { i18n } from "../../i18n/index.ts";
import type { WorkflowComposerSignals } from "./tiptap-workflow-composer.ts";
import type { ComposerUiSignalGroups } from "./chat-composer.ts";
import { resetSignal } from "../utils.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { isFreeBillingPlan$ } from "./billing.ts";
import { openSettingsBillingPlansDialog$ } from "./settings/settings-dialog.ts";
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

export const composerPresentationFormatEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[
    FeatureSwitchKey.ComposerPresentationFormat
  ];
});

export const presentationSlideCountPaywallLocked$ = computed(async (get) => {
  const switches = await get(featureSwitches$);
  return (
    switches[FeatureSwitchKey.PresentationSlideCountPaywall] &&
    (await get(isFreeBillingPlan$))
  );
});

export function presentationSlideCountRequiresPaidPlan(
  slideCount: PresentationSlideCount,
): boolean {
  return (
    slideCount !== "auto" &&
    Number(slideCount.split("-").at(-1)) > FREE_PRESENTATION_SLIDE_LIMIT
  );
}

export type ComposerCreateMode = (typeof COMPOSER_CREATE_MODES)[number];

export function composerCreatePlaceholder(mode: ComposerCreateMode): string {
  switch (mode) {
    case "document": {
      return i18n.t(($) => {
        return $.chat.composer.create.documentPlaceholder;
      });
    }
    case "image": {
      return i18n.t(($) => {
        return $.chat.composer.create.imagePlaceholder;
      });
    }
    case "presentation": {
      return i18n.t(($) => {
        return $.chat.composer.create.presentationPlaceholder;
      });
    }
  }
}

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
        const locked = await get(presentationSlideCountPaywallLocked$);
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

export function createComposerCreateSignals(
  composer: WorkflowComposerSignals,
  ui: ComposerUiSignalGroups,
) {
  const modes = COMPOSER_CREATE_MODES;
  const internalMode$ = state<ComposerCreateMode | null>(null);
  const presentationFormat$ = state<PresentationOutputFormat | null>(null);
  const slideCount = createPresentationSlideCountSignals();
  const mode$ = computed((get) => {
    return get(internalMode$);
  });
  const setMode$ = command(
    ({ set }, mode: ComposerCreateMode | null, focus = true) => {
      set(internalMode$, mode);
      set(composer.closeSuggestionMenu$);
      set(ui.model.setModelPickerOpen$, false);
      if (mode !== "presentation") {
        set(presentationFormat$, null);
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
    modes,
    mode$,
    restoreCheckout$,
    setMode$,
    selectCommand$,
    presentationFormat$,
    ...slideCount,
  };
}

export type ComposerCreateSignals = ReturnType<
  typeof createComposerCreateSignals
>;
