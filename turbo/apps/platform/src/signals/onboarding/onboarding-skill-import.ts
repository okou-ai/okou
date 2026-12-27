import { command } from "ccstate";
import {
  captureSourceOnboardingImportPromptShown$,
  captureSourceOnboardingPromptCopied$,
} from "../bootstrap/source-onboarding-telemetry.ts";
import { createSkillImportSignals } from "../skill-import/skill-import.ts";
import {
  sourcesFirstDraft$,
  sourcesFirstUi$,
  updateSourcesFirstUi$,
} from "./onboarding-sources-first-state.ts";

export const onboardingSkillImport = createSkillImportSignals(
  captureSourceOnboardingPromptCopied$,
);

export const watchOnboardingSkillImport$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { provider, skillImportKey } = get(sourcesFirstDraft$);
    if (!provider) {
      return;
    }
    await set(onboardingSkillImport.start$, provider, skillImportKey, signal);
    signal.throwIfAborted();
    if (
      get(onboardingSkillImport.session$) &&
      (!window.matchMedia("(width < 640px)").matches ||
        get(sourcesFirstUi$).importPromptShown)
    ) {
      set(captureSourceOnboardingImportPromptShown$);
    }
  },
);
export const showOnboardingImportPrompt$ = command(
  ({ set }, shown: boolean) => {
    set(updateSourcesFirstUi$, { importPromptShown: shown });
    if (shown) {
      set(captureSourceOnboardingImportPromptShown$);
    }
  },
);
